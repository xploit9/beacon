"""PAR-PLUGIN: plugin requests do not wait for unrelated ones, and chats changed elsewhere reach the phone.

Each case fails on the base of the lane: the store's one RLock serialized every connect(), register_assistant_conversation
ran inline on the event loop, feature() refused the fifth lookup at once, and bot rooms/files shared one lock."""
import asyncio
import importlib.util
import os
from pathlib import Path
import sqlite3
import sys
import threading
import time

import httpx
import pytest

from test_mobile import harness  # noqa: F401  (a fixture)


async def longest_pause(seconds):
    """The longest time the loop did not run a 10 ms timer, over `seconds`."""
    longest, last = 0.0, time.monotonic()
    end = last + seconds
    while time.monotonic() < end:
        await asyncio.sleep(0.01)
        now = time.monotonic()
        longest, last = max(longest, now - last), now
    return longest


def test_a_settings_read_never_waits_for_the_store_lock(harness, monkeypatch):
    # The owner claim is cached, so identity() reads no SQLite row and takes no lock; before, every connect() waited on the one RLock.
    api, _, _, _, _ = harness
    mobile = api.mobile
    settings = api._beacon_original_mobile_settings
    monkeypatch.setattr(mobile, '_yaml_settings', lambda: {})
    assert mobile.claim_owner('owner', 'basic')
    assert settings()['owner_id'] == 'owner'  # the cache is warm
    held = threading.Event()

    def hold():
        with mobile.LOCK:
            held.set()
            time.sleep(0.6)

    thread = threading.Thread(target=hold, daemon=True)
    thread.start()
    assert held.wait(5)
    started = time.monotonic()
    assert settings()['owner_id'] == 'owner'
    took = time.monotonic() - started
    thread.join(5)
    assert took < 0.2, 'settings() waited %.2f s for a lock a cached claim does not need' % took


def test_writing_the_owner_claim_clears_the_cached_copy(harness, monkeypatch):
    api, _, _, _, _ = harness
    mobile = api.mobile
    settings = api._beacon_original_mobile_settings  # the harness replaces mobile.settings with its cfg fixture
    monkeypatch.setattr(mobile, '_yaml_settings', lambda: {})
    assert mobile.claim_owner('owner', 'basic')
    assert 'scheduled_callback_conversation_id' not in settings('default')

    def missing(*args):
        raise LookupError('no stored chat')

    assert mobile.register_assistant_conversation('owner', 'basic', 'default', 'chat-1', missing) == 'chat-1'
    # The next read is served from the cleared cache, not the five-second copy from before the write.
    assert settings('default')['scheduled_callback_conversation_id'] == 'chat-1'


def test_a_thread_reuses_its_store_connection_and_another_thread_gets_its_own(harness):
    api = harness[0]
    mobile = api.mobile
    seen, errors = {}, []

    def grab(name):
        try:
            with mobile.connect() as first:
                one = id(first)
            with mobile.connect() as second:
                two = id(second)
            seen[name] = (one, two)
        except Exception as error:  # a failure in a thread must reach the assertion
            errors.append(error)

    threads = [threading.Thread(target=grab, args=(name,)) for name in ('a', 'b')]
    for thread in threads: thread.start()
    for thread in threads: thread.join(10)
    assert not errors and len(seen) == 2
    assert seen['a'][0] == seen['a'][1] and seen['b'][0] == seen['b'][1]
    assert seen['a'][0] != seen['b'][0]


def test_registering_a_conversation_runs_off_the_event_loop(harness, monkeypatch):
    api, _, _, _, app = harness

    def slow(*args, **kwargs):
        time.sleep(0.5)
        return 'assistant-chat'

    monkeypatch.setattr(api.mobile, 'register_assistant_conversation', slow)

    async def scenario():
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url='http://testserver', headers={'x-fixture-owner': 'owner'}) as client:
            request = asyncio.ensure_future(client.put('/api/plugins/beacon/mobile/assistant-conversation',
                                                       json={'profile': 'default', 'session_id': 'native-stored'}))
            pause = await longest_pause(0.7)
            response = await asyncio.wait_for(request, 10)
        return pause, response

    pause, response = asyncio.run(scenario())
    assert response.status_code == 200, response.text
    assert pause < 0.25, 'the dashboard loop stopped %.2f s during the store write' % pause


def test_a_fifth_lookup_waits_briefly_for_a_place_instead_of_refusing_at_once(harness):
    api = harness[0]

    async def run():
        taken = 0
        for _ in range(api._FEATURE_WAITING):
            assert api._feature_live.acquire(blocking=False)
            taken += 1
        try:
            waiting = asyncio.ensure_future(api.feature(lambda: 'ok'))
            await asyncio.sleep(0.2)
            assert not waiting.done(), 'the fifth lookup was refused at once'
            api._feature_live.release()
            taken -= 1
            assert await asyncio.wait_for(waiting, 5) == 'ok'
        finally:
            for _ in range(taken):
                api._feature_live.release()

    asyncio.run(run())


def test_a_chat_open_reads_its_voice_history_in_one_lookup_place(harness, monkeypatch):
    api, client, _, _, _ = harness
    calls = []
    real = api.feature

    async def spy(fn, *args, **kwargs):
        calls.append(getattr(fn, '__name__', '?'))
        return await real(fn, *args, **kwargs)

    monkeypatch.setattr(api, 'feature', spy)
    response = client.get('/api/plugins/beacon/mobile/sessions/native-stored/voice-history')
    assert response.status_code == 200, response.text
    assert calls == ['history'], calls


def test_bot_room_locks_are_per_room():
    api = sys.modules['beacon_bot_mode_api']

    async def run():
        async with api.CHAT_LOCKS.hold('room-a'):
            entered = asyncio.Event()

            async def other():
                async with api.CHAT_LOCKS.hold('room-b'):
                    entered.set()

            task = asyncio.ensure_future(other())
            await asyncio.wait_for(entered.wait(), 1)
            same = asyncio.Event()

            async def same_room():
                async with api.CHAT_LOCKS.hold('room-a'):
                    same.set()

            second = asyncio.ensure_future(same_room())
            await asyncio.sleep(0.05)
            assert not same.is_set(), 'two renames of one room overlapped'
            second.cancel()
            with pytest.raises(asyncio.CancelledError):
                await second
            task.cancel()
            await task

    asyncio.run(run())


def test_file_save_locks_are_per_path():
    if 'beacon_bot_mode_api' not in sys.modules:
        spec = importlib.util.spec_from_file_location('beacon_bot_mode_api', Path(__file__).parents[1] / 'bot_mode_api.py')
        module = importlib.util.module_from_spec(spec)
        sys.modules['beacon_bot_mode_api'] = module
        spec.loader.exec_module(module)
    async def run():
        locks = sys.modules['beacon_bot_mode_api']._KeyedLocks
        first, second = locks(), locks()
        async with first.hold('a.txt'):
            entered = asyncio.Event()

            async def other():
                async with first.hold('b.txt'):
                    entered.set()

            task = asyncio.ensure_future(other())
            await asyncio.wait_for(entered.wait(), 1)
            await task
        # The helper itself is what both routers use; a second helper must not share a key with the first.
        async with second.hold('a.txt'):
            pass

    asyncio.run(run())


def _state_db(home, *sessions):
    """A profile's session index as Hermes writes it (persistence/sqlite/_schema_ddl.py:189), of the columns the watcher reads."""
    database = home / 'state.db'
    conn = sqlite3.connect(database)
    conn.execute('CREATE TABLE IF NOT EXISTS sessions(id TEXT PRIMARY KEY, source TEXT NOT NULL, created_source TEXT, '
                 'parent_session_id TEXT, started_at REAL, last_activity_at REAL)')
    for session, source, parent in sessions or (('chat-1', 'cli', None),):
        conn.execute("INSERT OR REPLACE INTO sessions VALUES(?,?,?,?,1,1)", (session, source, source, parent))
    conn.commit()
    conn.close()
    return database


def _moved(api, database, *sessions, at=10):
    """Move those chats and open the profile's next minute, so the watcher scans on the next call."""
    conn = sqlite3.connect(database)
    for session in sessions:
        conn.execute("UPDATE sessions SET last_activity_at=? WHERE id=?", (at, session))
    conn.commit()
    conn.close()
    api._chat_watch[('owner', 'default')][2] = 0


def _chat_changed(api):
    with api.mobile.connect() as conn:
        return [dict(row) for row in conn.execute("SELECT kind,conversation FROM notices WHERE kind='chat_changed'")]


def test_the_chat_watcher_emits_one_notice_for_a_real_change_and_none_when_unchanged(harness, monkeypatch):
    api, _, _, home, _ = harness
    database = _state_db(home)
    from hermes_cli import profiles
    monkeypatch.setattr(profiles, 'get_profile_dir', lambda profile: home)
    api._chat_watch.clear()

    api._watch_chats('owner', 'default')  # the first look only records where the profile is
    assert _chat_changed(api) == []
    conn = sqlite3.connect(database)
    conn.execute("UPDATE sessions SET last_activity_at=10 WHERE id='chat-1'")
    conn.commit()
    conn.close()
    api._chat_watch[('owner', 'default')][2] = 0  # the profile's next minute
    api._watch_chats('owner', 'default')
    assert [row['conversation'] for row in _chat_changed(api)] == ['chat-1']
    # No new change: the signature is unchanged, so there is no scan and no notice.
    api._watch_chats('owner', 'default')
    assert len(_chat_changed(api)) == 1
    # A touched index with no changed chat is a scan but not a notice.
    os.utime(database, None)
    api._chat_watch[('owner', 'default')][2] = 0
    api._watch_chats('owner', 'default')
    assert len(_chat_changed(api)) == 1


def test_hidden_source_and_child_chats_never_wake_the_phone(harness, monkeypatch):
    """168: the phone's list never shows these, so a chat_changed for one made it read a chat it hides."""
    api, _, _, home, _ = harness
    database = _state_db(home, ('chat-1', 'cli', None), ('nightly', 'cron', None), ('helper-run', 'subagent', None),
                         ('board-run', 'kanban', None), ('worker', 'subagent', 'helper-run'))
    from hermes_cli import profiles
    monkeypatch.setattr(profiles, 'get_profile_dir', lambda profile: home)
    api._chat_watch.clear()

    api._watch_chats('owner', 'default')  # the first look only records where the profile is
    _moved(api, database, 'chat-1', 'nightly', 'helper-run', 'board-run', 'worker')
    api._watch_chats('owner', 'default')
    # A chat the drawer shows still reaches the phone; a cron run, a helper and a Kanban worker, and a helper's own child never do.
    assert [row['conversation'] for row in _chat_changed(api)] == ['chat-1']


def test_a_compressed_chat_still_reaches_the_phone_through_its_continuation(harness, monkeypatch):
    """168 (corrected 15 Dec): Hermes continues a compressed chat in a child that carries the parent's own source
    (agent/conversation_compression.py:3125 `_compression_child_source`), so a parent id says nothing about what the phone shows."""
    api, _, _, home, _ = harness
    database = _state_db(home, ('beacon-chat', 'cli', None), ('beacon-continued', 'cli', 'beacon-chat'),
                         ('telegram-chat', 'telegram', 'telegram-old'), ('telegram-old', 'telegram', None),
                         ('helper-run', 'subagent', None), ('helper-child', 'subagent', 'helper-run'))
    from hermes_cli import profiles
    monkeypatch.setattr(profiles, 'get_profile_dir', lambda profile: home)
    api._chat_watch.clear()

    api._watch_chats('owner', 'default')  # the first look only records where the profile is
    _moved(api, database, 'beacon-continued', 'telegram-chat', 'telegram-old', 'helper-child', 'helper-run')
    api._watch_chats('owner', 'default')
    # A continuation of the owner's own chat is the same conversation: it reaches the phone. A helper's child carries `subagent`.
    assert sorted(row['conversation'] for row in _chat_changed(api)) == ['beacon-continued', 'telegram-chat', 'telegram-old']


def test_a_chat_whose_turn_still_runs_gets_no_chat_changed(harness, monkeypatch):
    """309: the turn's own completion refreshes the chat, so the minute-by-minute notice was a full read per minute for nothing."""
    api, _, _, home, _ = harness
    database = _state_db(home)
    from hermes_cli import profiles
    monkeypatch.setattr(profiles, 'get_profile_dir', lambda profile: home)
    api._chat_watch.clear()
    api._watch_chats('owner', 'default')
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('working-chat-1', 'owner', 'default', 'working', 'chat-1', now, now + 3600))

    _moved(api, database, 'chat-1')
    api._watch_chats('owner', 'default')
    assert _chat_changed(api) == []
    # The turn ended (activity.sync settles its notice), and the next change reaches the phone as before.
    with api.mobile.connect() as conn:
        conn.execute("UPDATE notices SET state='settled' WHERE id='working-chat-1'")
    _moved(api, database, 'chat-1', at=20)
    api._watch_chats('owner', 'default')
    assert [row['conversation'] for row in _chat_changed(api)] == ['chat-1']


def test_a_chat_changed_notice_is_visible_without_a_voice_claim(harness):
    api = harness[0]
    row = {'conversation': 'cli-chat', 'kind': 'chat_changed', 'principal': '', 'state': 'pending', 'expires': time.time() + 60}
    assert api._visible_notice(row, 'owner', 'basic', 'default', None) is True
    assert api.notice_preview('chat_changed') == ('Chat updated', 'Open Beacon to see the new messages.')
