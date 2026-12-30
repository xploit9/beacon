from datetime import datetime, timedelta
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
import importlib.util
import json
import sqlite3
from pathlib import Path
import sys
import threading
import time
from types import ModuleType, SimpleNamespace
from zoneinfo import ZoneInfo

import pytest
from test_mobile import harness, reserve


EVENTS = '/api/plugins/beacon/mobile/notifications/events'
ROOT = Path(__file__).resolve().parents[1]


def call_user_tool(api, cfg, tmp_path, monkeypatch):
    cfg['callback_tool_enabled'] = True
    db = SimpleNamespace(get_session=lambda session_id: {
        'id': session_id, 'user_id': 'basic:owner', 'title': 'Owner requested callback',
    })
    server = SimpleNamespace(
        _profile_home=lambda profile: tmp_path,
        _profile_db=lambda options: nullcontext(db),
        _sessions_lock=threading.RLock(),
        _sessions={},
    )
    tui_gateway = ModuleType('tui_gateway')
    tui_gateway.server = server
    tui_gateway.server_requests = SimpleNamespace(open_requests=lambda session_id: [])
    constants = ModuleType('hermes_constants')
    constants.get_hermes_home = lambda: tmp_path
    monkeypatch.setitem(sys.modules, 'tui_gateway', tui_gateway)
    monkeypatch.setitem(sys.modules, 'hermes_constants', constants)
    spec = importlib.util.spec_from_file_location('beacon_test_call_user', ROOT / '__init__.py')
    plugin = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(plugin)
    return plugin.call_user


def test_event_wait_returns_early_when_beacon_call_user_creates_invitation(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    started = time.monotonic()
    with ThreadPoolExecutor(max_workers=1) as pool:
        pending = pool.submit(lambda: client.get(EVENTS, params={'wait': 3}))
        time.sleep(0.2)
        invitation = json.loads(call_user({'reason': 'Please call me'}, session_id='native-stored'))
        response = pending.result(timeout=2)

    assert response.status_code == 200 and invitation['status'] == 'ringing' and 'event_id' not in invitation
    assert any(row['kind'] == 'incoming_call' for row in response.json()['events'])
    assert time.monotonic() - started < 3


def test_the_poll_answer_carries_a_profiles_revision_that_follows_the_list(harness, monkeypatch):
    """193: Keep connected re-read Hermes' profile list every five minutes; the poll answer now says when it changed."""
    api, client, cfg, _, _ = harness
    listed = [SimpleNamespace(name='default', display_name='Personal'), SimpleNamespace(name='work', display_name='Work')]
    monkeypatch.setattr(api.mobile, 'profile_rows', lambda: listed)
    api._profiles_revision_held[:] = [0.0, '']

    first = client.get(EVENTS).json()['profiles_revision']
    assert len(first) == 16 and first.isalnum()
    # A second answer with the same list says the same thing, so the phone keeps the names it has.
    assert client.get(EVENTS).json()['profiles_revision'] == first
    # A renamed profile changes it: the phone reads the list again.
    listed[0].display_name = 'Mine'
    api._profiles_revision_held[:] = [0.0, '']
    assert client.get(EVENTS).json()['profiles_revision'] != first
    # The stamp is held for a minute, so two phones asking do not each walk the profile list.
    assert api._profiles_revision_held[0] > time.monotonic()


def test_deferred_call_user_invitation_appears_after_active_call_closes(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    active_call = reserve(client)
    invitation = json.loads(call_user({'reason': 'Call after this session'}, session_id='native-stored'))
    assert client.get(EVENTS).json()['events'] == []
    # The model is told the truth: another call is open, so nothing rings yet.
    assert invitation['status'] == 'waiting' and 'event_id' not in invitation and 'not rung' in invitation['message']

    assert client.delete(f'/api/plugins/beacon/mobile/calls/{active_call}').status_code == 200
    response = client.get(EVENTS)

    assert any(row['kind'] == 'incoming_call' for row in response.json()['events'])


def _fake_clock(monkeypatch):
    clock = [time.time()]
    monkeypatch.setattr(time, 'time', lambda: clock[0])
    return clock


def _device(api, at):
    device = api.mobile.link_device('owner', 'basic', 'Pixel')['device_id']
    touch_device(api, device, at)
    return device


def touch_device(api, device, at):
    with api.mobile.connect() as conn:
        conn.execute('UPDATE beacon_devices SET last_seen=? WHERE id=?', (at, device))


def _call_row(api):
    with api.mobile.connect() as conn:
        return dict(conn.execute('SELECT closed,status FROM calls').fetchone())


def test_relaunched_app_rings_at_once_over_its_old_call(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    device = _device(api, clock[0] - 5)
    reserve(client)
    clock[0] += 61
    touch_device(api, device, clock[0])  # the app is back and talking to the plugin, the old call is not
    result = json.loads(call_user({'reason': 'Gone'}, session_id='native-stored'))
    assert result['status'] == 'ringing' and 'event_id' not in result
    assert _call_row(api) == {'closed': 1, 'status': 'failed'}


def test_a_silent_phone_keeps_its_call_open_and_its_tools(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    _device(api, clock[0] - 5)
    reserve(client)
    clock[0] += 90  # the link dropped: nothing reached the plugin, so nothing says the call ended
    assert json.loads(call_user({'reason': 'Live'}, session_id='native-stored'))['status'] == 'waiting'
    assert _call_row(api) == {'closed': 0, 'status': 'pending'}
    clock[0] += 211  # past the 300 s window the call is closed as before
    assert json.loads(call_user({'reason': 'Later'}, session_id='native-stored'))['status'] in ('waiting', 'ringing')
    assert _call_row(api)['closed'] == 1


def test_two_recently_active_phones_keep_a_quiet_call_until_300_seconds(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    _device(api, clock[0] - 5)
    other = api.mobile.link_device('owner', 'basic', 'Tablet')['device_id']
    reserve(client)
    clock[0] += 90
    touch_device(api, other, clock[0])  # the other phone is active; which one held the call is unknown
    assert json.loads(call_user({'reason': 'Live'}, session_id='native-stored'))['status'] == 'waiting'
    assert _call_row(api)['closed'] == 0


def test_removed_or_long_unseen_phones_do_not_count_as_active(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    start = clock[0]
    phone = _device(api, start - 5)
    removed = api.mobile.link_device('owner', 'basic', 'Old')['device_id']
    idle = api.mobile.link_device('owner', 'basic', 'Idle')['device_id']
    touch_device(api, idle, start - 400)
    reserve(client)
    clock[0] += 90
    touch_device(api, phone, clock[0])
    touch_device(api, removed, clock[0])
    api.mobile.remove_device('owner', removed)  # removed, though it was seen after the call
    result = json.loads(call_user({'reason': 'Gone'}, session_id='native-stored'))
    assert result['status'] == 'ringing' and _call_row(api)['closed'] == 1


def test_another_owners_phone_does_not_close_the_call(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    reserve(client)
    other = api.mobile.link_device('other-owner', 'basic', 'Other')['device_id']
    clock[0] += 90
    touch_device(api, other, clock[0])
    assert json.loads(call_user({'reason': 'Live'}, session_id='native-stored'))['status'] == 'waiting'
    assert _call_row(api)['closed'] == 0


def test_a_missed_report_ends_the_notice_and_the_next_call_rings_again(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    first = json.loads(call_user({'reason': 'Ring'}, session_id='native-stored'))
    assert first == {'status': 'ringing', 'message': 'The phone is ringing now.'}
    with api.mobile.connect() as conn:
        notice = conn.execute("SELECT id,expires-created AS window FROM notices WHERE kind='incoming_call'").fetchone()
    assert notice['window'] == 120  # a late push on a phone with background limits still rings
    clock[0] += 25
    response = client.post(f"/api/plugins/beacon/mobile/callbacks/{notice['id']}/missed", json={})
    assert response.status_code == 200 and response.json()['state'] == 'missed', response.text
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT state FROM call_log WHERE id=?', (notice['id'],)).fetchone()[0] == 'missed'
    assert [e['state'] for e in client.get(EVENTS).json()['events']] == ['missed']
    assert client.post(f"/api/plugins/beacon/mobile/callbacks/{notice['id']}/missed", json={}).status_code == 409
    again = json.loads(call_user({'reason': 'Ring again'}, session_id='native-stored'))
    assert again['status'] == 'ringing'
    with api.mobile.connect() as conn:
        rows = conn.execute("SELECT id,state FROM notices WHERE kind='incoming_call' ORDER BY created,rowid").fetchall()
    assert [r['state'] for r in rows] == ['missed', 'pending'] and rows[0]['id'] != rows[1]['id']


def _ring(api, call_user):
    json.loads(call_user({'reason': 'Ring'}, session_id='native-stored'))
    with api.mobile.connect() as conn:
        return conn.execute("SELECT id FROM notices WHERE kind='incoming_call'").fetchone()['id']


def _notice_state(api, notice):
    with api.mobile.connect() as conn:
        return conn.execute('SELECT state FROM notices WHERE id=?', (notice,)).fetchone()[0]


def test_a_missed_report_with_two_active_phones_leaves_the_other_ringing(harness, monkeypatch):
    """R2 review: phone A's ring timed out, but phone B's push may come late (the 120 s window). A's report must not end B's ring."""
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    _device(api, clock[0] - 5)
    other = api.mobile.link_device('owner', 'basic', 'Tablet')['device_id']
    touch_device(api, other, clock[0] - 5)
    notice = _ring(api, call_user)
    clock[0] += 50
    response = client.post(f'/api/plugins/beacon/mobile/callbacks/{notice}/missed', json={})
    assert response.status_code == 200 and response.json()['missed'] is False, response.text
    assert _notice_state(api, notice) == 'pending'
    assert client.post(f'/api/plugins/beacon/mobile/callbacks/{notice}/decline', json={}).status_code == 200  # B can still act on it


def test_a_missed_report_with_an_idle_second_phone_keeps_the_call_pending(harness, monkeypatch):
    """R3 review: an idle phone (Keep connected off, or frozen by the system) is the one whose push comes late, so it still counts."""
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    _device(api, clock[0] - 5)
    idle = api.mobile.link_device('owner', 'basic', 'Drawer')['device_id']
    touch_device(api, idle, clock[0] - 600)
    notice = _ring(api, call_user)
    clock[0] += 50
    response = client.post(f'/api/plugins/beacon/mobile/callbacks/{notice}/missed', json={})
    assert response.status_code == 200 and response.json()['missed'] is False, response.text
    assert _notice_state(api, notice) == 'pending'


def test_a_missed_report_with_the_other_phone_removed_still_ends_the_ring(harness, monkeypatch):
    api, client, cfg, tmp_path, _ = harness
    call_user = call_user_tool(api, cfg, tmp_path, monkeypatch)
    clock = _fake_clock(monkeypatch)
    _device(api, clock[0] - 5)
    old = api.mobile.link_device('owner', 'basic', 'Old')['device_id']
    api.mobile.remove_device('owner', old)
    notice = _ring(api, call_user)
    clock[0] += 50
    response = client.post(f'/api/plugins/beacon/mobile/callbacks/{notice}/missed', json={})
    assert response.status_code == 200 and response.json()['missed'] is True, response.text
    assert _notice_state(api, notice) == 'missed'


REQUEST_ID = 'a' * 32


def _replay_deferred_proactive_call(api, client, cfg, monkeypatch, night):
    monkeypatch.setattr(api, 'watch', lambda *args: None)
    cfg.update(callback_tool_enabled=True, scheduled_callbacks_enabled=True,
               scheduled_callback_conversation_id='native-stored')
    setup = api.proactive.default_setup()
    api.proactive._meta_set(api.mobile, api.proactive._key('owner', 'default', 'setup'), json.dumps(setup))
    api.proactive._meta_set(api.mobile, api.proactive._key('owner', 'default', 'enabled'), '1')
    api.proactive._meta_set(api.mobile, api.proactive._key('owner', 'default', 'setup_complete'), '1')
    rule = {'id': REQUEST_ID, 'text': 'Client review moved', 'action': 'call', 'night': night,
            'enabled': True, 'signal': 'email'}
    monkeypatch.setattr(api.proactive, 'list_requests', lambda *args: [rule])
    active_call = reserve(client)
    now = datetime(2026, 10, 20, 12, 0, tzinfo=ZoneInfo('America/Los_Angeles'))
    observers = api.sys.modules['beacon_observers']
    monkeypatch.setattr(observers, 'time', SimpleNamespace(time=lambda: now.timestamp()))
    assert observers.source_observed(api.mobile, cfg, 'default', 'watch-run', 'mcp__mail__read_email',
                                     {'id': 'message-1'}, 'ok')
    alert = observers.event_notice(api.mobile, api.native, cfg, 'default', 'watch-run', {
        'source': 'email', 'request_id': REQUEST_ID, 'item_id': 'message-1', 'reason': 'An urgent update',
    }, now)
    invitation = alert['event_id']
    with api.mobile.connect() as conn:
        reason = conn.execute('SELECT reason FROM deferred WHERE id=?', (invitation,)).fetchone()['reason']
    quiet_now = datetime(2026, 10, 20, 23, 0, tzinfo=ZoneInfo('America/Los_Angeles'))
    monkeypatch.setattr(api.proactive, '_setup', lambda *args: {'quiet_start': '22:00', 'quiet_end': '07:00'})
    monkeypatch.setattr(api.proactive, 'profile_now', lambda profile: quiet_now)
    assert client.delete(f'/api/plugins/beacon/mobile/calls/{active_call}').status_code == 200
    api.activate('owner', 'default')
    return invitation, reason


def test_deferred_proactive_call_replays_as_notice_inside_quiet_hours(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    invitation, reason = _replay_deferred_proactive_call(api, client, cfg, monkeypatch, night=False)

    with api.mobile.connect() as conn:
        notice = conn.execute('SELECT kind,reason FROM notices WHERE id!=? AND conversation=? ORDER BY seq DESC LIMIT 1',
                              (invitation, 'native-stored')).fetchone()
        assert notice['kind'] == 'task_result' and notice['reason'] == reason
        assert conn.execute('SELECT 1 FROM deferred WHERE id=?', (invitation,)).fetchone() is None


def test_deferred_night_request_still_rings_inside_quiet_hours(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    invitation, _ = _replay_deferred_proactive_call(api, client, cfg, monkeypatch, night=True)

    with api.mobile.connect() as conn:
        assert conn.execute("SELECT kind FROM notices WHERE id=?", (invitation,)).fetchone()['kind'] == 'incoming_call'


def test_missed_scheduled_callback_posts_notice_before_delete(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    cfg['scheduled_callbacks_enabled'] = True
    target = datetime(2026, 10, 20, 12, 0, tzinfo=ZoneInfo('America/Los_Angeles'))
    event = 'c' * 64
    key = 'scheduled-callback:' + event
    record = {
        'owner': 'owner', 'provider': 'basic', 'profile': 'default', 'conversation': 'native-stored',
        'scheduled_at': target.isoformat(), 'reason': 'Client moved the review',
        'request_id': 'request', 'status': 'scheduled',
    }
    with api.mobile.connect() as conn:
        conn.execute('INSERT INTO meta(key,value) VALUES(?,?)', (key, json.dumps(record).encode()))
    active_call = reserve(client)
    callbacks = api.sys.modules['beacon_callbacks']
    delivered = callbacks.deliver(api.mobile, api.native, key, target)
    assert delivered['status'] == 'pending'
    event = delivered['event_id']
    activate = api.activate
    monkeypatch.setattr(api, 'activate', lambda *args: None)
    assert client.delete(f'/api/plugins/beacon/mobile/calls/{active_call}').status_code == 200
    missed_at = target + timedelta(seconds=callbacks.CALLBACK_WINDOW_SECONDS + 1)
    monkeypatch.setattr(api, 'datetime', SimpleNamespace(now=lambda tz: missed_at))
    notices = []
    observers = callbacks.observers
    create_notice = observers._notice

    def observe_notice(*args, **kwargs):
        with api.mobile.connect() as conn:
            assert conn.execute('SELECT 1 FROM deferred WHERE id=?', (event,)).fetchone()
        notices.append(args[4])
        return create_notice(*args, **kwargs)

    monkeypatch.setattr(observers, '_notice', observe_notice)

    activate('owner', 'default')

    assert notices == ['Missed scheduled callback: Client moved the review']
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT 1 FROM deferred WHERE id=?', (event,)).fetchone() is None
        notice = conn.execute('SELECT kind,reason FROM notices WHERE reason LIKE ?',
                              ('Missed scheduled callback:%',)).fetchone()
        assert notice['kind'] == 'task_result'
        assert notice['reason'] == notices[0]


def test_event_poll_recovers_skipped_callback_in_its_original_profile(harness,monkeypatch):
    from datetime import timezone
    api,client,cfg,_,_=harness
    cfg.update(scheduled_callbacks_enabled=True,profiles=['default','work'])
    target=datetime.now(timezone.utc)-timedelta(seconds=180)
    record={'owner':'owner','provider':'basic','profile':'work','conversation':'work-owned-chat',
            'scheduled_at':target.isoformat(),'reason':'Requested reminder','status':'scheduled'}
    with api.mobile.connect() as conn:
        conn.execute('INSERT INTO meta(key,value) VALUES(?,?)',('scheduled-callback:'+'e'*64,json.dumps(record).encode()))
    verified=[]
    monkeypatch.setattr(api.native,'verify',lambda *args:verified.append(args) or {})
    monkeypatch.setattr(api,'watch',lambda *args:None)

    default=client.get(EVENTS,params={'profile':'default'})
    work=client.get(EVENTS,params={'profile':'work'})

    assert default.status_code==work.status_code==200
    assert default.json()['events']==[]
    notices=work.json()['events']
    assert len(notices)==1 and notices[0]['kind']=='task_result'
    assert (notices[0]['owner_id'],notices[0]['profile'],notices[0]['conversation_id'])==('owner','work','work-owned-chat')
    assert notices[0]['body']=='Missed scheduled callback: Requested reminder'
    # Creation and delivery each recheck the same conversation's ownership.
    assert verified==[('owner','basic','work','work-owned-chat')]*2


def test_event_long_poll_does_not_rescan_native_activity(harness, monkeypatch):
    api, client, _, _, _ = harness
    api._maintained_until.clear()
    watch_calls, history_prunes, callback_prunes, after_calls, disconnect_calls = [], [], [], [], []
    monkeypatch.setattr(api, 'watch', lambda *args: watch_calls.append(args))
    monkeypatch.setattr(api.mobile, 'prune_history', lambda owner: history_prunes.append(owner))
    callbacks = api.sys.modules['beacon_callbacks']
    monkeypatch.setattr(callbacks, 'prune_expired', lambda *args: callback_prunes.append(args))
    original_after = api._notices_after
    monkeypatch.setattr(api, '_notices_after', lambda *args: after_calls.append(args) or original_after(*args))
    original_sleep = api.asyncio.sleep

    async def quick_sleep(delay):
        await original_sleep(min(delay, 0.01))

    async def disconnected(request):
        disconnect_calls.append(True)
        return True

    monkeypatch.setattr(api.asyncio, 'sleep', quick_sleep)
    monkeypatch.setattr(api.Request, 'is_disconnected', disconnected)

    response = client.get(EVENTS, params={'wait': 0.08})

    assert response.status_code == 200 and response.json()['events'] == []
    assert len(watch_calls) == len(history_prunes) == len(callback_prunes) == 1
    assert len(after_calls) == 2 and len(disconnect_calls) == 1


def test_event_page_reads_reference_key_once(harness, monkeypatch):
    api, client, _, _, _ = harness
    monkeypatch.setattr(api, 'watch', lambda *args: None)
    monkeypatch.setattr(api.mobile, 'prune_history', lambda owner: 0)
    monkeypatch.setattr(api.sys.modules['beacon_callbacks'], 'prune_expired', lambda *args: 0)
    rows = [
        {'id': f'event-{index}', 'owner': 'owner', 'profile': 'default', 'kind': 'incoming_call',
         'conversation': f'chat-{index}', 'created': time.time(), 'expires': time.time() + 120,
         'state': 'pending', 'reason': '', 'seq': index}
        for index in (1, 2)
    ]
    monkeypatch.setattr(api, '_notices_after', lambda *args: (rows, False, 2))
    original_connect = api.mobile.connect
    connections = []

    def counted_connect(*args, **kwargs):
        connections.append(True)
        return original_connect(*args, **kwargs)

    monkeypatch.setattr(api.mobile, 'connect', counted_connect)

    response = client.get(EVENTS)

    assert response.status_code == 200
    events = response.json()['events']
    assert len(events) == 2 and events[0]['source_ref'] == events[1]['source_ref']
    assert events[0]['conversation_ref'] != events[1]['conversation_ref']
    assert len(connections) == 1


def test_notices_hold_rows_that_post_nothing(harness, monkeypatch):
    """181: a working or chat_changed row posts nothing, so waking the phone out of a held poll for one cost a radio wake like a reply."""
    api, client, _, _, _ = harness
    monkeypatch.setattr(api, 'watch', lambda *args: None)  # the upkeep pass must not settle this fixture's running turn
    now = time.time()
    with api.mobile.connect() as conn:
        for event, kind in (('silent-working', 'working'), ('silent-chat', 'chat_changed')):
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,push) VALUES(?,?,?,?,?,?,?,'none')",
                         (event, 'owner', 'default', kind, 'native-stored', now, now + 300))

    started = time.monotonic()
    held = client.get(EVENTS, params={'wait': 0.4})
    waited_for = time.monotonic() - started
    assert held.status_code == 200
    # The hold ran to its own end, and the silent rows came with that answer, never with a wake of their own.
    assert 0.3 <= waited_for < 2, waited_for
    assert [event['event_id'] for event in held.json()['events']] == ['silent-working', 'silent-chat']

    # One completion ends the hold at once, and the silent rows that waited behind it go with it.
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,push) VALUES(?,?,?,?,?,?,?,'none')",
                     ('quiet-row', 'owner', 'default', 'chat_changed', 'native-stored', now + 1, now + 300))
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('reply', 'owner', 'default', 'completion', 'native-stored', now + 2, now + 300))
    started = time.monotonic()
    answered = client.get(EVENTS, params={'after': held.json()['next_cursor'], 'wait': 2})
    took = time.monotonic() - started
    assert answered.status_code == 200
    assert took < 1, took
    assert [event['event_id'] for event in answered.json()['events']] == ['quiet-row', 'reply']


def test_event_wait_times_out_empty_and_absent_wait_stays_immediate(harness):
    _, client, _, _, _ = harness
    started = time.monotonic()
    waited = client.get(EVENTS, params={'wait': 0.15})
    waited_for = time.monotonic() - started
    immediate = client.get(EVENTS)

    assert waited.status_code == 200
    # 193: every answer carries Hermes' profile-list revision; the rest of the shape is unchanged.
    waited_body, immediate_body = waited.json(), immediate.json()
    assert isinstance(waited_body.pop('profiles_revision'), str)
    assert isinstance(immediate_body.pop('profiles_revision'), str)
    assert waited_body == {'events': [], 'next_cursor': 0}
    assert 0.1 <= waited_for < 1
    assert immediate.status_code == 200 and immediate_body == {'events': [], 'next_cursor': 0}


def test_outbox_sequence_reset_replays_events_from_zero(harness):
    api, client, _, _, _ = harness
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute(
            "INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,reason) VALUES(?,?,?,?,?,?,?,?)",
            ('reset-task-result', 'owner', 'default', 'task_result', 'native-stored', now, now + 300, 'fixture result'),
        )
        seq = conn.execute("SELECT seq FROM notices WHERE id='reset-task-result'").fetchone()[0]

    response = client.get(EVENTS, params={'after': seq + 10})

    assert response.status_code == 200
    page = response.json()
    assert page['reset'] is True
    assert [event['event_id'] for event in page['events']] == ['reset-task-result']
    assert page['next_cursor'] == seq


def test_event_wait_is_clamped_to_zero_through_fifteen_minutes(harness, monkeypatch):
    # 192: a steady link steps its hold to 900 s, so the cap moved from four minutes to fifteen.
    api, _, _, _, _ = harness
    assert api._bounded_event_wait(-1) == 0
    assert api._bounded_event_wait(0) == 0
    assert api._bounded_event_wait(30) == 30
    assert api._bounded_event_wait(240) == 240
    assert api._bounded_event_wait(480) == 480
    assert api._bounded_event_wait(900) == 900
    assert api._bounded_event_wait(901) == 900
    assert api._bounded_event_wait(float('nan')) == 0


def test_multi_profile_poll_returns_each_profiles_notices_and_its_cursor(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    cfg['profiles'] = ['default', 'work']
    monkeypatch.setattr(api, 'watch', lambda *args: None)
    now = time.time()
    with api.mobile.connect() as conn:
        for index, profile in enumerate(('default', 'work')):
            conn.execute(
                "INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,reason) VALUES(?,?,?,?,?,?,?,?)",
                (f'multi-{profile}', 'owner', profile, 'task_result', 'native-stored', now + index, now + 300, f'{profile} result'),
            )
        seqs = {row['profile']: row['seq'] for row in conn.execute("SELECT profile,seq FROM notices")}

    response = client.get(EVENTS, params={'profiles': 'default,work', 'after': '0,0'})

    assert response.status_code == 200, response.text
    page = response.json()
    assert page['multi_profile'] is True
    assert [row['profile'] for row in page['events']] == ['default', 'work']
    assert page['cursors'] == {'default': seqs['default'], 'work': seqs['work']}
    # An old phone still asks per profile, and a profile the owner does not have is refused.
    assert client.get(EVENTS, params={'profiles': 'default,other', 'after': '0,0'}).status_code == 403
    assert 'cursors' not in client.get(EVENTS, params={'profile': 'default'}).json()


def test_event_upkeep_runs_at_most_once_a_minute(harness, monkeypatch):
    api, client, _, _, _ = harness
    api._maintained_until.clear()
    calls = []
    monkeypatch.setattr(api, 'watch', lambda *args: calls.append(args))
    monkeypatch.setattr(api.mobile, 'prune_history', lambda owner: 0)
    monkeypatch.setattr(api.sys.modules['beacon_callbacks'], 'prune_expired', lambda *args: 0)

    assert client.get(EVENTS, params={'wait': 0.02}).status_code == 200
    assert client.get(EVENTS, params={'wait': 0.02}).status_code == 200

    assert len(calls) == 1


def test_a_steady_link_may_hold_the_poll_for_fifteen_minutes(harness):
    """192: the phone steps its hold 240 -> 480 -> 900 s after three clean ones each, so the cap has to allow the longest of them.

    An older app still asks for 240 s and is answered exactly as before."""
    api = harness[0]
    assert api._bounded_event_wait(240) == 240.0
    assert api._bounded_event_wait(480) == 480.0
    assert api._bounded_event_wait(900) == 900.0
    assert api.MAX_EVENT_WAIT_SECONDS == 900.0
    assert api._bounded_event_wait(4_000) == 900.0
    assert api._bounded_event_wait(-5) == 0.0


def _hold(api, seen):
    """One held poll: waits from [seen] on its own thread and records the moment it woke and what woke it."""
    woke = []

    def wait():
        woke.append((time.monotonic(), api.mobile.wait_for_notice(seen, 5)))
    thread = threading.Thread(target=wait)
    thread.start()
    return thread, woke


def _approval(api, event, key=''):
    """The approval and question notices are written INSERT OR IGNORE (observers.py:291), the shape a prefix check missed."""
    with api.mobile.connect() as conn:
        conn.execute("INSERT OR IGNORE INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,principal) "
                     "VALUES(?,?,?,?,?,?,?,?,?)",
                     (event, 'owner', 'default', 'approval', 'native-stored', time.time(), time.time() + 300, key or event, ''))


def test_an_insert_or_ignore_approval_wakes_the_held_poll_at_once(harness):
    """207: an approval in a Beacon chat waited for the next version check, because only statements starting `INSERT INTO notices` woke."""
    api = harness[0]
    seen = api.mobile.notice_writes()
    thread, woke = _hold(api, seen)
    time.sleep(0.05)  # the poll is inside its wait
    written = time.monotonic()
    _approval(api, 'e' * 32)
    thread.join(2)

    assert woke and woke[0][1] is not None
    assert woke[0][0] - written < 0.1, 'an approval written here wakes the held poll within 100 ms'


@pytest.mark.parametrize('event, key', [('prompt-' + 'e' * 64, ''), ('human-request-1', ''), ('transport-request-1', ''),
                                        ('native-frame-1', 'a' * 64 + '-frame-1')])
def test_an_answered_request_takes_its_notice_off_the_phone_at_once(harness, monkeypatch, event, key):
    """25 Dec: "Schedule this job?" was answered in the chat and its notice stayed until the next alert, 83 s later."""
    api, client, _, _, _ = harness
    monkeypatch.setattr(api, 'watch', lambda *args: None)
    _approval(api, event, key)
    cursor = client.get(EVENTS, params={'wait': 0}).json()['next_cursor']
    with ThreadPoolExecutor(max_workers=1) as pool:
        started = time.monotonic()
        pending = pool.submit(lambda: client.get(EVENTS, params={'after': cursor, 'wait': 3}))
        time.sleep(0.2)
        with api.mobile.connect() as conn:
            row = dict(conn.execute('SELECT * FROM notices WHERE id=?', (event,)).fetchone())
            sys.modules['beacon_observers'].ended(api.mobile, conn, row, time.time())
        answered = pending.result(timeout=5)
    assert [row['event_id'] for row in answered.json()['events']] == ['settled-' + event]
    assert time.monotonic() - started < 2


def test_two_held_polls_both_wake_on_one_insert(harness):
    """207: one shared event cleared by whichever poll woke first left the other phone waiting out its check."""
    api = harness[0]
    seen = api.mobile.notice_writes()
    first, first_woke = _hold(api, seen)
    second, second_woke = _hold(api, seen)
    time.sleep(0.05)
    _insert(api, 'ab' * 16, 'completion')

    first.join(2)
    second.join(2)
    assert [value for _, value in first_woke + second_woke] == [seen + 1, seen + 1]


def test_the_wake_is_each_polls_own_count(harness):
    """207: a poll that answered a write has seen it; the same count does not answer that poll a second time."""
    api = harness[0]
    seen = api.mobile.notice_writes()
    _insert(api, 'cd' * 16, 'completion')
    # One committed notice insert, one count: that is what the held poll compares, and what another process's write cannot raise.
    assert api.mobile.notice_writes() == seen + 1
    assert api.mobile.wait_for_notice(seen, 0.1) == seen + 1
    assert api.mobile.wait_for_notice(seen + 1, 0.01) is None


def test_a_cross_process_insert_is_seen_by_the_next_check(harness):
    """207: another process's write cannot raise this process's count; the version check the held poll runs finds it instead."""
    api = harness[0]
    seen = api.mobile.notice_writes()
    with api.mobile.connect() as held:
        path = held.execute('PRAGMA database_list').fetchone()[2]
    conn = sqlite3.connect(path, timeout=15)
    try:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     ('f' * 32, 'owner', 'default', 'completion', 'native-stored', time.time(), time.time() + 300))
        conn.commit()
    finally:
        conn.close()
    assert api.mobile.wait_for_notice(seen, 0.1) is None, "no in-process wake for another process's write"
    with api.mobile.connect() as held:
        assert held.execute("SELECT COUNT(*) FROM notices WHERE id=?", ('f' * 32,)).fetchone()[0] == 1


def test_the_held_poll_answers_an_in_process_insert_before_the_next_version_check(harness):
    api, client, _, _, _ = harness
    with ThreadPoolExecutor(max_workers=1) as pool:
        pending = pool.submit(lambda: client.get(EVENTS, params={'wait': 20}))
        time.sleep(0.4)
        _insert(api, 'a1' * 16, 'completion')
        noticed = time.monotonic()
        response = pending.result(timeout=3)
    assert [row for row in response.json()['events'] if row['event_id'] == 'a1' * 16]
    # Well inside the one-second version check another process's write waits for.
    assert time.monotonic() - noticed < 0.9


def _insert(api, event, kind):
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                     (event, 'owner', 'default', kind, 'native-stored', time.time(), time.time() + 300))


def test_a_held_poll_waits_on_its_own_threads_not_the_shared_ones(harness, monkeypatch):
    api, client, _, _, _ = harness
    names = []
    monkeypatch.setattr(api.mobile, 'wait_for_notice', lambda seen, seconds: names.append(threading.current_thread().name) or time.sleep(seconds))
    assert client.get(EVENTS, params={'wait': 0.05}).status_code == 200
    assert names and all(name.startswith('beacon-poll') for name in names), names
