"""Background terminal and helper jobs: real Hermes hook shapes, stored ids, and owner-visible rows."""
import contextvars
from concurrent.futures import ThreadPoolExecutor
import json
import os
import sys
import threading
import time
import types
from contextlib import contextmanager
from types import SimpleNamespace

import pytest

from test_mobile import harness
from test_parallel_plugin import _chat_changed, _moved, _state_db


BASE = '/api/plugins/beacon/mobile/notifications/events'


@pytest.fixture
def jobs(harness, monkeypatch):
    api, client, cfg, tmp, _ = harness
    monkeypatch.setattr(api.activity, '_start_job_thread', lambda key: None)
    api.activity._jobs.clear()
    api.activity._finished_jobs.clear()
    api.activity._job_errors_logged.clear()

    class DB:
        lineages = {'runtime-child': ['native-stored', 'runtime-child']}
        sessions = {
            'native-stored': {'id': 'native-stored', 'user_id': 'basic:owner', 'source': 'desktop'},
            'runtime-child': {'id': 'runtime-child', 'user_id': 'basic:owner', 'source': 'desktop'},
            'original-root': {'id': 'original-root', 'user_id': 'basic:owner', 'source': 'android'},
            'branch-chat': {'id': 'branch-chat', 'user_id': 'basic:owner', 'source': 'android'},
            'outer-helper': {'id': 'outer-helper', 'user_id': 'basic:owner', 'source': 'subagent', 'parent_session_id': 'native-stored'},
        }

        def get_session(self, session):
            return self.sessions.get(session)

        def get_conversation_root(self, session):
            return {'runtime-child': 'native-stored', 'branch-chat': 'original-root'}.get(session, session)

        def resume_lineage(self, session):
            return list(self.lineages.get(session, [session]))

        def get_compression_chain(self, session):
            return ['native-stored', 'runtime-child'] if session == 'runtime-child' else [session]

        def get_messages(self, session, **kwargs):
            return []

        def get_messages_as_conversation(self, session, **kwargs):
            return []

    db = DB()

    @contextmanager
    def profile_db(_):
        yield db

    def verify(owner, provider, profile, stored, runtime=None, history=True, principal=None):
        row = db.get_session(stored)
        if row is None: raise LookupError('Native stored conversation not owned')
        if principal and row.get('user_id') != principal: raise LookupError('Native stored conversation not owned')
        return row

    monkeypatch.setattr(api.native, 'profile_db', profile_db, raising=False)
    monkeypatch.setattr(api.native, 'verify', verify)
    monkeypatch.setattr(api.native, 'saved_login', lambda *args: '')
    yield api, client, cfg, tmp, db
    api.activity._jobs.clear()
    api.activity._finished_jobs.clear()


def rows(api):
    with api.mobile.connect() as conn:
        return [dict(row) for row in conn.execute('SELECT * FROM notices ORDER BY seq')]


def process(started, **changes):
    value = SimpleNamespace(started_at=started, parent_session_id='native-stored', exited=False,
                            exit_code=None, completion_reason='exited')
    value.__dict__.update(changes)
    return value


def start_terminal(api, cfg, *, now=None, process_id='proc_abc123', session_id='runtime-child',
                   conversation_id='native-stored', notify=True, result=None):
    payload = {'output': 'Background process started', 'session_id': process_id, 'pid': 42,
               'exit_code': 0, 'error': None, 'notify_on_complete': notify}
    if result is not None: payload = result
    started = api.activity.terminal_job(api.mobile, api.native, cfg, 'default', tool_name='terminal',
        result=json.dumps(payload), session_id=session_id, conversation_id=conversation_id,
        turn_id='turn-1', tool_call_id='call-1', status='ok', now=now)
    assert started
    return ('terminal', process_id)


def open_terminal(api, cfg, monkeypatch, *, now=None, **changes):
    now = time.time() if now is None else now
    key = start_terminal(api, cfg, now=now, **changes)
    proc = process(now, **{k: v for k, v in changes.items() if k in ('parent_session_id', 'exit_code', 'completion_reason', 'exited')})
    api.activity._job_step(key, now=now + 61, process=proc)
    return key, now, proc


def helper_key(api, child_session_id):
    return next(key for key in api.activity._jobs if key[0] == 'helper' and key[1] == child_session_id)


def test_gateway_terminal_job_waits_sixty_seconds_and_uses_stored_chat_start(jobs):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key = start_terminal(api, cfg, now=now, session_id='runtime-child', conversation_id='native-stored')
    running = process(now, parent_session_id='')
    api.activity._job_step(key, now=now + 59, process=running)
    assert rows(api) == []
    api.activity._job_step(key, now=now + 60, process=running)
    working = [row for row in rows(api) if row['kind'] == 'working']
    assert len(working) == 1
    assert working[0]['conversation'] == 'native-stored'
    assert working[0]['created'] == pytest.approx(now)
    assert working[0]['activity_key'].startswith('bg-')
    assert working[0]['runtime'].startswith(str(os.getpid()) + ':')
    api.activity._job_step(key, now=now + 61, process=running)
    assert len([row for row in rows(api) if row['kind'] == 'working']) == 1
    running.exited, running.exit_code, running.completion_reason = True, 0, 'exited'
    api.activity._job_step(key, now=now + 120, process=running)
    ended = [row for row in rows(api) if row['kind'] == 'activity_end']
    assert len(ended) == 1
    assert ended[0]['reason'] == 'done' and ended[0]['created'] == pytest.approx(now)
    assert ended[0]['ended_at'] == pytest.approx(now + 120)
    assert ended[0]['expires'] == pytest.approx(now + 120 + 86400)


@pytest.mark.parametrize('reason,code,completion,expected', [
    ('exited', 0, 'exited', 'done'), ('exited', 1, 'exited', 'failed'),
    ('killed', None, 'killed', 'stopped'), ('lost', None, 'lost', 'stopped'),
    ('exited', None, 'exited', 'ended'),
])
def test_process_outcomes_are_the_jobs_own(jobs, reason, code, completion, expected):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key, _, running = open_terminal(api, cfg, None, now=now)
    running.exited, running.exit_code, running.completion_reason = True, code, completion
    api.activity._job_step(key, now=now + 90, process=running)
    ended = next(row for row in rows(api) if row['kind'] == 'activity_end')
    assert ended['reason'] == expected


def test_missing_process_after_an_open_row_is_ended(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key, _, _ = open_terminal(api, cfg, None, now=now)
    monkeypatch.setattr(api.activity, '_lookup_process', lambda process_id: None)
    api.activity._job_step(key, now=now + 90)
    assert next(row for row in rows(api) if row['kind'] == 'activity_end')['reason'] == 'ended'


def test_notify_flag_and_under_sixty_seconds_create_no_notice(jobs):
    api, _, cfg, _, _ = jobs
    now = time.time()
    assert not api.activity.terminal_job(api.mobile, api.native, cfg, 'default', tool_name='terminal',
        result=json.dumps({'session_id': 'proc_abc123', 'notify_on_complete': False}), session_id='runtime-child', now=now)
    key = start_terminal(api, cfg, now=now)
    running = process(now)
    running.exited, running.exit_code = True, 1
    api.activity._job_step(key, now=now + 59, process=running)
    assert rows(api) == []


def test_large_foreground_terminal_output_is_not_json_parsed(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    monkeypatch.setattr(api.activity.json, 'loads', lambda _: (_ for _ in ()).throw(AssertionError('foreground JSON was parsed')))
    assert not api.activity.terminal_job(api.mobile, api.native, cfg, 'default', tool_name='terminal',
        result='{"output":"' + 'x' * 70_000 + '"}', session_id='runtime-child')


def test_second_message_and_heartbeat_leave_the_job_row_and_start_alone(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key, start, running = open_terminal(api, cfg, None, now=now)
    before = [row for row in rows(api) if row['kind'] == 'working'][0]
    work = [{'key': 'reply-key', 'stored': 'native-stored', 'runtime': 'runtime', 'requests': [], 'tick': False}]
    monkeypatch.setattr(api.activity, 'snapshot', lambda *args: work)
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    assert [row for row in rows(api) if row['kind'] == 'working' and row['activity_key'].startswith('bg-')] == [before]
    work[0]['tick'] = True
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    assert [row for row in rows(api) if row['kind'] == 'working' and row['activity_key'].startswith('bg-')] == [before]
    monkeypatch.setattr(api.activity, 'snapshot', lambda *args: [])
    api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')
    live = [row for row in rows(api) if row['kind'] == 'working' and row['activity_key'].startswith('bg-')]
    assert live == [before] and live[0]['state'] == 'pending'


def test_compressed_chat_and_desktop_reply_resolve_to_the_stored_chat(jobs):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key = start_terminal(api, cfg, now=now, session_id='runtime-child', conversation_id='runtime-child')
    running = process(now, parent_session_id='')
    api.activity._job_step(key, now=now + 61, process=running)
    assert next(row for row in rows(api) if row['kind'] == 'working')['conversation'] == 'native-stored'


def test_branched_chat_job_uses_the_branch_the_resume_lineage_starts_at(jobs):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key = start_terminal(api, cfg, now=now, session_id='runtime-child', conversation_id='branch-chat')
    api.activity._job_step(key, now=now + 61, process=process(now, parent_session_id=''))
    assert next(row for row in rows(api) if row['kind'] == 'working')['conversation'] == 'branch-chat'


def test_helper_inside_a_hidden_helper_resolves_to_the_owner_chat(jobs):
    api, _, cfg, _, _ = jobs
    now = time.time()
    assert api.activity.subagent_start(api.mobile, api.native, cfg, 'default',
        parent_session_id='outer-helper', child_session_id='nested-helper', child_role='builder', now=now)
    key = helper_key(api, 'nested-helper')
    api.activity._job_step(key, now=now + 61)
    assert next(row for row in rows(api) if row['kind'] == 'working')['conversation'] == 'native-stored'


def test_restart_closes_only_rows_whose_process_is_gone(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    now = time.time()
    monkeypatch.setattr(api.activity, '_process_start_time', lambda pid: 1234.0, raising=False)
    with api.mobile.connect() as conn:
        for name, runtime, start in (('dead', '999999:1.0:gone', now - 300), ('live', f'{os.getpid()}:1234.0:alive', now - 300)):
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,runtime,push) VALUES(?,?,?,?,?,?,?,?,?,?)",
                         ('bg-' + name, 'owner', 'default', 'working', 'native-stored', start, now + 14400, 'bg-' + name, runtime, 'pending'))
    monkeypatch.setattr(api.activity, '_pid_alive', lambda pid: pid == os.getpid())
    assert api.activity.recover_jobs(api.mobile, 'owner', now=now) == 1
    by_id = {row['id']: row for row in rows(api)}
    assert by_id['bg-dead']['state'] == 'settled' and by_id['bg-live']['state'] == 'pending'
    ended = next(row for row in rows(api) if row['kind'] == 'activity_end')
    assert ended['reason'] == 'ended' and ended['created'] == pytest.approx(now - 300)
    assert ended['expires'] == pytest.approx(now + 86400)


def test_restart_closes_a_reused_process_number_when_its_start_time_changed(jobs, monkeypatch):
    api, _, _, _, _ = jobs
    now = time.time()
    monkeypatch.setattr(api.activity, '_pid_alive', lambda pid: pid == os.getpid())
    monkeypatch.setattr(api.activity, '_process_start_time', lambda pid: 2234.0, raising=False)
    with api.mobile.connect() as conn:
        for name, birth in (('reused', 1234.0), ('live', 2234.0)):
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,runtime,push) VALUES(?,?,?,?,?,?,?,?,?,?)",
                         ('bg-' + name, 'owner', 'default', 'working', 'native-stored', now - 300, now + 14400,
                          'bg-' + name, f'{os.getpid()}:{birth}:token', 'pending'))
    assert api.activity.recover_jobs(api.mobile, 'owner', now=now) == 1
    by_id = {row['id']: row for row in rows(api)}
    assert by_id['bg-reused']['state'] == 'settled' and by_id['bg-live']['state'] == 'pending'
    assert next(row for row in rows(api) if row['kind'] == 'activity_end')['reason'] == 'ended'


def test_muting_during_a_job_still_ends_the_clock_silently(jobs, monkeypatch):
    api, client, cfg, tmp, _ = jobs
    now = time.time()
    key, start, running = open_terminal(api, cfg, None, now=now)
    assert client.put('/api/plugins/beacon/mobile/chats/mute', json={'profile': 'default', 'conversation_id': 'native-stored', 'duration': 'until_on'}).status_code == 200
    running.exited, running.exit_code, running.completion_reason = True, 1, 'exited'
    api.activity._job_step(key, now=now + 90, process=running)
    ended = next(row for row in rows(api) if row['kind'] == 'activity_end')
    assert ended['reason'] == 'failed'
    with api.mobile.connect() as conn:
        assert api.chat_mutes.visible_rows(conn, [ended]) == [ended]
    detail = client.get(BASE + '/' + ended['id'])
    assert detail.status_code == 200 and detail.json()['outcome'] == 'failed'


def test_muted_chat_before_a_job_creates_no_clock_or_result(jobs):
    api, _, cfg, _, _ = jobs
    api.chat_mutes.set_mute(api.mobile, 'owner', 'default', 'native-stored', None)
    now = time.time()
    key = start_terminal(api, cfg, now=now)
    api.activity._job_step(key, now=now + 61, process=process(now, parent_session_id=''))
    assert rows(api) == [] and key not in api.activity._jobs


def test_job_end_push_carries_start_and_end_but_never_the_title(jobs, monkeypatch):
    from test_push_payload import push, register
    api, client, cfg, tmp, _ = jobs
    now = time.time()
    key, start, running = open_terminal(api, cfg, None, now=now)
    running.exited, running.exit_code, running.completion_reason = True, 1, 'exited'
    api.activity._job_step(key, now=now + 90, process=running)
    ended = next(row for row in rows(api) if row['kind'] == 'activity_end')
    register((api, client, cfg, tmp, None))
    sent = []
    push(api, monkeypatch, sent)
    message = next(message for message in sent if message['data']['event_id'] == ended['id'])
    data = message['data']
    assert data['outcome'] == 'failed'
    assert data['created_at'] == str(int(start)) and data['ended_at'] == str(int(now + 90))
    assert 'chat_title' not in data and 'native-stored' not in json.dumps(data)


@pytest.mark.parametrize('kind', ['working', 'activity_end'])
def test_authenticated_detail_reads_the_job_title_and_only_the_newest_page(jobs, monkeypatch, kind):
    api, client, _, _, _ = jobs
    now = time.time()
    event = f'job-title-{kind}'
    reason = 'failed' if kind == 'activity_end' else None
    ended_at = now if kind == 'activity_end' else None
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,reason,push,ended_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                     (event, 'owner', 'default', kind, 'native-stored', now - 300, now + 86400, 'bg-title', reason, 'pending', ended_at))
    calls = []
    def snapshot(*args, **kwargs):
        calls.append(args)
        return {'title': 'Synthetic build chat', 'source': 'local', 'created_source': 'cron'}
    monkeypatch.setattr(api.native, 'conversation_snapshot', snapshot)
    result = client.get(BASE + '/' + event)
    assert result.status_code == 200 and result.json()['chat_title'] == 'Synthetic build chat'
    assert result.json()['chat_source'] == 'local' and result.json()['created_source'] == 'cron'
    assert calls and calls[0][-1] is True and len(calls[0]) == 6
    assert 'chat_title' not in api.notice_wire(next(row for row in rows(api) if row['id'] == event), 'owner')


def test_chat_changed_still_goes_out_while_a_job_row_is_open(jobs, monkeypatch):
    api, _, _, home, _ = jobs
    database = _state_db(home)
    from hermes_cli import profiles
    monkeypatch.setattr(profiles, 'get_profile_dir', lambda profile: home)
    api._chat_watch.clear()
    api._watch_chats('owner', 'default')
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,state) VALUES(?,?,?,?,?,?,?,?,?)",
                     ('bg-chat', 'owner', 'default', 'working', 'chat-1', now, now + 14400, 'bg-chat', 'pending'))
    _moved(api, database, 'chat-1')
    api._watch_chats('owner', 'default')
    assert [row['conversation'] for row in _chat_changed(api)] == ['chat-1']


def test_only_a_job_end_wakes_a_held_poll(jobs, monkeypatch):
    api, client, _, _, _ = jobs
    monkeypatch.setattr(api, 'watch', lambda *args: None)
    now = time.time()
    with ThreadPoolExecutor(max_workers=1) as pool:
        started = time.monotonic()
        pending = pool.submit(lambda: client.get(BASE, params={'wait': 0.6}))
        time.sleep(0.2)
        with api.mobile.connect() as conn:
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,push) VALUES(?,?,?,?,?,?,?,?,?)",
                         ('bg-held-work', 'owner', 'default', 'working', 'native-stored', now, now + 3600, 'bg-held-work', 'pending'))
        time.sleep(0.12)
        assert not pending.done(), 'a Working clock must not wake a held poll'
        held = pending.result(timeout=2)
    assert held.status_code == 200 and time.monotonic() - started >= 0.45
    assert [row['event_id'] for row in held.json()['events']] == ['bg-held-work']
    cursor = held.json()['next_cursor']
    with ThreadPoolExecutor(max_workers=1) as pool:
        started = time.monotonic()
        pending = pool.submit(lambda: client.get(BASE, params={'after': cursor, 'wait': 2}))
        time.sleep(0.2)
        with api.mobile.connect() as conn:
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,reason,push,ended_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                         ('bg-held-end', 'owner', 'default', 'activity_end', 'native-stored', now - 60, now + 86400,
                          'bg-held-work', 'done', 'pending', now))
        answered = pending.result(timeout=2)
    assert answered.status_code == 200 and time.monotonic() - started < 1.2
    assert [row['event_id'] for row in answered.json()['events']] == ['bg-held-end']


@pytest.mark.parametrize('during_step', [False, True])
def test_helper_start_stop_uses_the_real_hook_fields_and_keeps_private_text_out(jobs, monkeypatch, during_step):
    api, _, cfg, _, _ = jobs
    now = time.time()
    assert api.activity.subagent_start(api.mobile, api.native, cfg, 'default',
        parent_session_id='native-stored', parent_turn_id='turn-1', parent_subagent_id='parent-1',
        child_session_id='helper-child', child_subagent_id='child-1', child_role='builder',
        child_goal='private build goal', now=now)
    key = helper_key(api, 'helper-child')
    api.activity._job_step(key, now=now + 59)
    assert rows(api) == []
    api.activity._job_step(key, now=now + 60)
    working = next(row for row in rows(api) if row['kind'] == 'working')
    assert working['conversation'] == 'native-stored' and working['created'] == pytest.approx(now)
    def stop():
        assert api.activity.subagent_stop(api.mobile, api.native, cfg, 'default',
            parent_session_id='native-stored', parent_turn_id='turn-1', child_session_id='helper-child',
            child_role='builder', child_summary='private summary', child_status='completed',
            tool_call_history=[{'name': 'terminal'}], duration_ms=90000, now=now + 90)

    if during_step:
        lock = api.activity._job_lock

        class StopBetweenLocks:
            first = True

            def __enter__(self): lock.acquire()

            def __exit__(self, *_):
                lock.release()
                if self.first:
                    self.first = False
                    stop()

        monkeypatch.setattr(api.activity, '_job_lock', StopBetweenLocks())
    else:
        stop()
    assert api.activity._job_step(key, now=now + 90)
    assert not api.activity._job_step(key, now=now + 91)
    ended = next(row for row in rows(api) if row['kind'] == 'activity_end')
    assert ended['reason'] == 'done'
    stored = json.dumps(rows(api))
    assert 'private build goal' not in stored and 'private summary' not in stored


@pytest.mark.parametrize('status,expected', [('failed', 'failed'), ('interrupted', 'stopped'), ('unknown', 'ended')])
def test_helper_status_maps_to_the_jobs_own_outcome(jobs, status, expected):
    api, _, cfg, _, _ = jobs
    now = time.time()
    api.activity.subagent_start(api.mobile, api.native, cfg, 'default', parent_session_id='native-stored',
        child_session_id='helper-child', child_role='worker', now=now)
    api.activity.subagent_stop(api.mobile, api.native, cfg, 'default', parent_session_id='native-stored',
        child_session_id='helper-child', child_status=status, duration_ms=61000, now=now + 61)
    api.activity._job_step(helper_key(api, 'helper-child'), now=now + 61)
    assert next(row for row in rows(api) if row['kind'] == 'activity_end')['reason'] == expected


def test_grouped_helpers_keep_their_own_durations(jobs):
    api, _, cfg, _, _ = jobs
    now = time.time()
    stopped = now + 20 * 60
    for child, duration in (('short-helper', 2 * 60_000), ('long-helper', 20 * 60_000)):
        assert api.activity.subagent_start(api.mobile, api.native, cfg, 'default',
            parent_session_id='native-stored', child_session_id=child, child_role='builder', now=now)
        keys = {key[1]: key for key in api.activity._jobs if key[0] == 'helper'}
        assert api.activity.subagent_stop(api.mobile, api.native, cfg, 'default',
            parent_session_id='native-stored', child_session_id=child, child_status='completed', duration_ms=duration, now=stopped)
        api.activity._job_step(keys[child], now=stopped)
    ended = [row for row in rows(api) if row['kind'] == 'activity_end']
    assert sorted(row['ended_at'] - now for row in ended) == pytest.approx([120, 1200], abs=0.001)


def test_a_continued_helper_under_the_same_id_gets_a_second_result(jobs):
    api, _, cfg, _, _ = jobs
    now = time.time()
    for attempt, (start, duration) in enumerate(((now, 90_000), (now + 200, 60_000)), 1):
        assert api.activity.subagent_start(api.mobile, api.native, cfg, 'default',
            parent_session_id='native-stored', child_session_id='continued-helper', child_role='builder', now=start)
        key = helper_key(api, 'continued-helper')
        stop = start + duration / 1000
        assert api.activity.subagent_stop(api.mobile, api.native, cfg, 'default',
            parent_session_id='native-stored', child_session_id='continued-helper', child_status='completed', duration_ms=duration, now=stop)
        api.activity._job_step(key, now=stop)
    ended = [row for row in rows(api) if row['kind'] == 'activity_end']
    assert len(ended) == 2 and sorted(row['ended_at'] - now for row in ended) == pytest.approx([90, 260], abs=0.001)


def test_a_transient_store_error_during_opening_keeps_the_job_for_the_next_try(jobs, monkeypatch):
    api, _, cfg, _, db = jobs
    now = time.time()
    original = db.resume_lineage
    calls = []
    def flaky(session):
        calls.append(session)
        if len(calls) == 1:
            raise RuntimeError('store unavailable')
        return original(session)
    monkeypatch.setattr(db, 'resume_lineage', flaky)
    key = start_terminal(api, cfg, now=now)
    with pytest.raises(RuntimeError):
        api.activity._job_step(key, now=now + 61, process=process(now, parent_session_id=''))
    assert rows(api) == [] and key in api.activity._jobs
    running = process(now, parent_session_id='')
    api.activity._job_step(key, now=now + 64, process=running)
    assert next(row for row in rows(api) if row['kind'] == 'working')['created'] == pytest.approx(now, abs=0.001)
    running.exited, running.exit_code, running.completion_reason = True, 0, 'exited'
    api.activity._job_step(key, now=now + 90, process=running)
    assert next(row for row in rows(api) if row['kind'] == 'activity_end')['reason'] == 'done'


def test_a_result_written_late_keeps_the_time_the_job_ended(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key, _, running = open_terminal(api, cfg, None, now=now)
    running.exited, running.exit_code = True, 0
    finish = api.activity._finish_job_row
    monkeypatch.setattr(api.activity, '_finish_job_row', lambda *args: (_ for _ in ()).throw(RuntimeError('store unavailable')))
    with pytest.raises(RuntimeError):
        api.activity._job_step(key, now=now + 90, process=running)
    monkeypatch.setattr(api.activity, '_finish_job_row', finish)
    api.activity._job_step(key, now=now + 300, process=running)
    assert next(row for row in rows(api) if row['kind'] == 'activity_end')['ended_at'] == pytest.approx(now + 90)


def test_a_job_whose_store_never_answers_is_given_up(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    monkeypatch.setattr(api.activity, '_JOB_POLL_SECONDS', 0.01)
    monkeypatch.setattr(api.activity, '_JOB_GIVE_UP_SECONDS', 0.05)
    monkeypatch.setattr(api.activity, '_job_step', lambda key: (_ for _ in ()).throw(RuntimeError('store unavailable')))
    key = start_terminal(api, cfg)
    worker = threading.Thread(target=api.activity._job_worker, args=(key,), daemon=True)
    worker.start()
    worker.join(5)
    assert not worker.is_alive()
    assert key not in api.activity._jobs and key in api.activity._finished_jobs


def test_real_worker_loop_waits_after_a_helper_stop_error_and_then_ends(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    monkeypatch.setattr(api.activity, '_JOB_POLL_SECONDS', 0.03)
    monkeypatch.setattr(api.activity, '_JOB_LONG_SECONDS', 0.0)
    original = api.activity._job_step
    calls = []
    first_done = threading.Event()
    failed = threading.Event()
    allow = threading.Event()
    def controlled(key, now=None, process=None):
        calls.append(time.monotonic())
        if len(calls) == 1:
            result = original(key, now=now, process=process)
            first_done.set()
            return result
        if len(calls) == 2:
            failed.set()
            raise RuntimeError('store unavailable')
        if len(calls) > 2 and not allow.is_set():
            raise RuntimeError('store unavailable')
        return original(key, now=now, process=process)
    monkeypatch.setattr(api.activity, '_job_step', controlled)
    api.activity.subagent_start(api.mobile, api.native, cfg, 'default',
        parent_session_id='native-stored', child_session_id='loop-helper', child_role='builder', now=time.time())
    key = helper_key(api, 'loop-helper')
    worker = threading.Thread(target=api.activity._job_worker, args=(key,), daemon=True)
    worker.start()
    assert first_done.wait(2)
    api.activity.subagent_stop(api.mobile, api.native, cfg, 'default',
        parent_session_id='native-stored', child_session_id='loop-helper', child_status='completed', now=time.time())
    assert failed.wait(2)
    time.sleep(0.16)
    attempts_while_blocked = len(calls)
    allow.set()
    worker.join(2)
    assert not worker.is_alive()
    assert attempts_while_blocked <= 8, attempts_while_blocked
    assert next(row for row in rows(api) if row['kind'] == 'activity_end')['reason'] == 'done'


def test_process_end_lookup_reads_only_that_one_id_and_never_lists_sessions(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key = start_terminal(api, cfg, now=now)
    calls = []
    proc = process(now)
    class Registry:
        def get(self, process_id):
            calls.append(process_id)
            return proc
        def list_sessions(self):
            raise AssertionError('background watcher must never enumerate sessions')
    module = types.ModuleType('terminal_backends.process_registry')
    module.process_registry = Registry()
    package = types.ModuleType('terminal_backends')
    package.__path__ = []
    monkeypatch.setitem(sys.modules, 'terminal_backends', package)
    monkeypatch.setitem(sys.modules, 'terminal_backends.process_registry', module)
    api.activity._job_step(key, now=now + 61)
    api.activity._job_step(key, now=now + 64)
    assert calls == ['proc_abc123', 'proc_abc123']


def test_process_lookup_keeps_the_hooks_hosted_scope_context(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    now = time.time()
    marker = contextvars.ContextVar('beacon_test_scope', default='')
    token = marker.set('hosted-agent')
    try:
        key = start_terminal(api, cfg, now=now)
    finally:
        marker.reset(token)
    seen = []
    class Registry:
        def get(self, process_id):
            seen.append(marker.get())
            return process(now) if marker.get() == 'hosted-agent' else None
    module = types.ModuleType('terminal_backends.process_registry')
    module.process_registry = Registry()
    package = types.ModuleType('terminal_backends')
    package.__path__ = []
    monkeypatch.setitem(sys.modules, 'terminal_backends', package)
    monkeypatch.setitem(sys.modules, 'terminal_backends.process_registry', module)
    api.activity._job_step(key, now=now + 61)
    assert seen == ['hosted-agent']
    assert next(row for row in rows(api) if row['kind'] == 'working')['conversation'] == 'native-stored'


def test_hook_registration_does_not_touch_the_store_or_wait(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    monkeypatch.setattr(api.native, 'verify', lambda *args: (_ for _ in ()).throw(AssertionError('hook touched ownership')))
    started = time.perf_counter()
    assert api.activity.terminal_job(api.mobile, api.native, cfg, 'default', tool_name='terminal',
        result=json.dumps({'output': 'Background process started', 'session_id': 'proc_abc123', 'notify_on_complete': True}),
        session_id='runtime-child', conversation_id='native-stored', now=time.time())
    assert time.perf_counter() - started < 0.5
    assert rows(api) == []


def test_yielded_foreground_result_with_large_output_still_tracks_its_process(jobs):
    api, _, cfg, _, _ = jobs
    now = time.time()
    payload = {'output': 'x' * 70_000, 'exit_code': None, 'error': None, 'status': 'yielded_to_background',
               'session_id': 'proc_yield1', 'pid': 42, 'notify_on_complete': True}
    assert api.activity.terminal_job(api.mobile, api.native, cfg, 'default', tool_name='terminal',
        result=json.dumps(payload), session_id='runtime-child', conversation_id='native-stored', now=now)
    key = ('terminal', 'proc_yield1')
    api.activity._job_step(key, now=now + 61, process=process(now, parent_session_id=''))
    working = next(row for row in rows(api) if row['kind'] == 'working')
    assert working['created'] == pytest.approx(now)


def test_end_row_is_still_there_after_ten_minutes(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    now = time.time()
    key, _, running = open_terminal(api, cfg, None, now=now)
    running.exited, running.exit_code, running.completion_reason = True, 0, 'exited'
    api.activity._job_step(key, now=now + 90, process=running)
    ended = next(row for row in rows(api) if row['kind'] == 'activity_end')
    monkeypatch.setattr(api.mobile, 'time', SimpleNamespace(time=lambda: now + 90 + 600))
    with api.mobile.connect() as conn:
        api.mobile.prune_notices(conn)
        assert conn.execute('SELECT 1 FROM notices WHERE id=?', (ended['id'],)).fetchone() is not None


def test_phone_created_chat_job_is_kept_under_its_saved_login(jobs, monkeypatch):
    api, _, cfg, _, db = jobs
    db.sessions['native-stored'] = {'id': 'native-stored', 'user_id': 'phone-login'}
    original = api.native.verify
    monkeypatch.setattr(api.native, 'saved_login', lambda *args: 'phone-login')
    monkeypatch.setattr(api.native, 'verify', lambda owner, provider, profile, stored, runtime=None, history=True, principal=None:
        original(owner, provider, profile, stored, runtime, history, principal) if principal == 'phone-login'
        else (_ for _ in ()).throw(LookupError('not owned without its login')))
    now = time.time()
    api.activity._job_step(start_terminal(api, cfg, now=now), now=now + 61, process=process(now))
    working = next(row for row in rows(api) if row['kind'] == 'working')
    assert working['conversation'] == 'native-stored' and working['principal'] == 'phone-login'


def test_foreign_chat_job_makes_no_row_and_retires(jobs, monkeypatch):
    api, _, cfg, _, _ = jobs
    monkeypatch.setattr(api.native, 'saved_login', lambda *args: '')
    monkeypatch.setattr(api.native, 'verify', lambda *args, **kwargs: (_ for _ in ()).throw(LookupError('foreign chat')))
    now = time.time()
    key = start_terminal(api, cfg, now=now)
    api.activity._job_step(key, now=now + 61, process=process(now))
    assert rows(api) == [] and key not in api.activity._jobs
