"""Row 255: a reply the owner asked for from the phone gets one clock and one end, on that phone alone."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
import sys
import time
import types

import pytest

from test_mobile import harness

BASE = '/api/plugins/beacon/mobile/notifications/events'
PHONE, OTHER = 'phone-one', 'phone-two'


@pytest.fixture
def chat(harness, monkeypatch):
    api, client, cfg, tmp, _ = harness
    activity, native = api.activity, api.native
    for name, seconds in (('_JOB_POLL_SECONDS', 0.05), ('_REPLY_ADMISSION_SECONDS', 1.0), ('_REPLY_ROW_SECONDS', 1.0), ('_REPLY_CLOCK_SECONDS', 0.0)):
        monkeypatch.setattr(activity, name, seconds)
    activity._replies.clear()
    state = types.SimpleNamespace(rows=[], admission={'status': 'started', 'outcome': None}, admissions={}, chain=['chat-1'], created=None, profile='default')

    class DB:
        def get_compression_chain(self, session): return state.chain
        def get_messages(self, session, **kwargs): return list(state.rows) if session == state.chain[-1] else []

    @contextmanager
    def profile_db(_): yield DB()

    monkeypatch.setattr(activity, 'private_chat', api._beacon_original_private_chat)
    monkeypatch.setattr(native, 'profile_db', profile_db, raising=False)
    monkeypatch.setattr(native, 'profile_fingerprint', lambda profile: 'a' * 64)
    monkeypatch.setattr(native, 'verify', lambda *args, **kwargs: {'id': 'chat-1'})
    monkeypatch.setattr(native, 'continues_chat', lambda profile, stored, session: stored == 'chat-1' and session in state.chain)
    monkeypatch.setattr(native, 'session_store', lambda: types.SimpleNamespace(get_admission=lambda db, value: dict(state.admissions.get(value, state.admission)),
        has_creation_receipt=lambda db, session: state.created is not None,
        local_receipt=lambda db, session: {'policy': {'request_json': json.dumps(state.created)}}))
    monkeypatch.setattr(api, 'watch', lambda *args: None)
    monkeypatch.setattr(api, 'voice_principal', lambda *args: 'login-one')

    def admit(request='send-1', device=PHONE):
        assert api.mobile.confirm_remote_admission({'admission_id': 'admission-' + request, 'owner': 'owner', 'provider': 'basic', 'profile': state.profile,
            'home': 'a' * 64, 'session': 'chat-1', 'request': request, 'principal': 'login-one', 'epoch': 1,
            'wire_digest': 'b' * 64, 'payload_digest': 'c' * 64}, device)

    def completion(**kwargs):
        """Beacon's on_session_end step (__init__.native_completion) for the fixture's owner."""
        sys.modules['beacon_observers'].completion(api.mobile, native, cfg, state.profile, **kwargs)

    def start(turn='turn-1', submission='send-1', row=41, session='chat-1'):
        message = {'role': 'user', 'content': 'Synthetic question', 'display_metadata': {'submission_id': submission} if submission else {}}
        if row: state.rows.append({**message, 'id': row, 'display_metadata': json.dumps(message['display_metadata'])})
        activity.reply_started(api.mobile, native, lambda: (cfg, state.profile), completion, session_id=session, turn_id=turn,
                               conversation_history=[{'role': 'assistant', 'content': 'Earlier'}, message])

    state.api, state.client, state.cfg, state.admit, state.start, state.completion = api, client, cfg, admit, start, completion
    state.end = lambda turn='turn-1', **flags: activity.reply_ended(turn_id=turn, **{'completed': False, 'failed': False, 'interrupted': False, **flags})
    state.idle = lambda: until(lambda: not activity._replies)
    yield state
    for reply in list(activity._replies.values()): reply['ended'].set()
    state.idle()


def until(ready, seconds=5):
    deadline = time.monotonic() + seconds
    while not ready():
        assert time.monotonic() < deadline, 'timed out'
        time.sleep(0.02)


def rows(api):
    with api.mobile.connect() as conn: return [dict(row) for row in conn.execute('SELECT * FROM notices ORDER BY seq')]


def feed(chat, device, **params):
    answer = chat.client.get(BASE, params=params, headers={'X-Beacon-Device-Id': device})
    assert answer.status_code == 200
    return answer.json()


@pytest.mark.parametrize('flags,outcome', [({'completed': True}, 'done'), ({'interrupted': True}, 'stopped'), ({'failed': True}, 'failed'), ({}, 'ended')])
def test_a_phone_send_gives_one_clock_and_one_end(chat, flags, outcome):
    chat.admit(); chat.start()
    until(lambda: rows(chat.api))
    clock, = rows(chat.api)
    # The phone's own check (isOwnNotificationTurn): its login, the row's runtime and the id Hermes saved its message under.
    assert clock['activity_key'] == hashlib.sha256('\0'.join(('owner', 'default', clock['runtime'], '41')).encode()).hexdigest()
    assert (clock['kind'], clock['conversation'], clock['principal'], clock['only_device']) == ('working', 'chat-1', 'login-one', PHONE)
    chat.end(**flags); chat.end(**flags); chat.idle()
    clock, end = rows(chat.api)
    assert clock['state'] == 'settled' and (end['kind'], end['reason'], end['activity_key']) == ('activity_end', outcome, clock['activity_key'])
    assert end['expires'] >= clock['expires'], 'a phone that slept still learns that its clock ended'
    event, = feed(chat, PHONE)['events']
    assert event['outcome'] == outcome and 'only_device' not in event
    late = chat.client.get(BASE + '/' + clock['id'], headers={'X-Beacon-Device-Id': PHONE}).json()
    assert (late['state'], late['outcome']) == ('settled', outcome), 'a late read of the clock says how the reply ended'


@pytest.mark.parametrize('submission', ['desk-send', None])
def test_a_message_from_elsewhere_gets_nothing_and_one_line(chat, caplog, submission):
    caplog.set_level('INFO')
    chat.start(submission=submission); chat.idle()
    assert rows(chat.api) == []
    assert len([line for line in caplog.messages if 'no clock' in line]) == (1 if submission else 0)
    assert 'desk-send' not in caplog.text


def test_a_send_whose_phone_is_unknown_gets_no_clock(chat):
    chat.admit(device=None); chat.start(); chat.idle()
    assert rows(chat.api) == []


def test_a_confirmation_seen_twice_keeps_its_phone(chat):
    chat.admit(); chat.admit(device=None)
    with chat.api.mobile.connect() as conn:
        assert [row[0] for row in conn.execute('SELECT device FROM remote_admissions')] == [PHONE]


def test_a_late_admission_and_a_late_saved_row_still_get_their_clock(chat):
    chat.start(row=None)
    time.sleep(0.2); assert rows(chat.api) == []
    chat.admit()
    time.sleep(0.6); assert rows(chat.api) == []
    # Hermes compacted the chat first, so the message is saved under the chat's next session.
    chat.chain.append('chat-1-next')
    chat.rows.append({'id': 77, 'role': 'user', 'display_metadata': {'submission_id': 'send-1'}})
    until(lambda: rows(chat.api))
    assert rows(chat.api)[0]['turn_id'] == '77' and rows(chat.api)[0]['conversation'] == 'chat-1'


def test_a_joined_row_names_each_of_its_submissions_and_ends_on_its_own_admission(chat):
    joined = ['send-1', 'send-2', 'send-3']
    for submission in joined:
        chat.admit(submission)
        chat.admissions['admission-' + submission] = {'status': 'started', 'outcome': None}
    metadata = {'submission_id': 'send-1', 'submission_ids': joined}
    chat.rows.append({'id': 41, 'role': 'user', 'content': 'Synthetic joined message', 'platform_message_id': 'admission-send-1',
                      'display_metadata': json.dumps(metadata)})
    last = {'role': 'user', 'content': 'Synthetic later member', 'display_metadata': {'submission_id': 'send-2'}}
    chat.api.activity.reply_started(chat.api.mobile, chat.api.native, lambda: (chat.cfg, chat.profile), chat.completion,
                                    session_id='chat-1', turn_id='turn-joined', conversation_history=[{'role': 'assistant', 'content': 'Earlier'}, last])
    until(lambda: rows(chat.api))
    assert rows(chat.api)[0]['turn_id'] == '41'
    chat.admissions['admission-send-2'] = {'status': 'terminal', 'outcome': 'completed'}
    chat.idle()
    assert [(row['kind'], row['reason']) for row in rows(chat.api)[1:]] == [('activity_end', 'done')]


def test_a_reply_that_ended_first_opens_no_clock(chat):
    chat.start(); chat.end(completed=True); chat.admit(); chat.idle()
    assert rows(chat.api) == []


@pytest.mark.parametrize('settled,outcome', [('interrupted', 'stopped'), ('failed', 'failed'), ('completed', 'done'), ('rejected', 'ended')])
def test_a_reply_stopped_at_the_desk_ends_without_the_session_hook(chat, settled, outcome):
    chat.admit(); chat.start()
    until(lambda: rows(chat.api))
    chat.admission.update(status='terminal', outcome=settled)
    chat.idle()
    assert [row['reason'] for row in rows(chat.api)][1:] == [outcome]


def test_only_the_sending_phone_is_woken_by_the_clock_and_its_end(chat):
    def held(device, after=0):
        started = time.monotonic()
        return feed(chat, device, after=after, wait=2.5), time.monotonic() - started
    with ThreadPoolExecutor(max_workers=2) as pool:
        mine, other = pool.submit(held, PHONE), pool.submit(held, OTHER)
        time.sleep(0.3); chat.admit(); chat.start()
        answer, waited = mine.result(timeout=6)
        assert [event['kind'] for event in answer['events']] == ['working'] and waited < 2
        again = pool.submit(held, PHONE, answer['next_cursor'])
        time.sleep(0.2); chat.end(interrupted=True)
        answer, waited = again.result(timeout=6)
        assert [event['outcome'] for event in answer['events']] == ['stopped'] and waited < 2
        answer, waited = other.result(timeout=6)
        assert answer['events'] == [] and waited >= 2.3
    event = rows(chat.api)[0]['id']
    assert chat.client.get(BASE + '/' + event, headers={'X-Beacon-Device-Id': PHONE}).status_code == 200
    assert chat.client.get(BASE + '/' + event, headers={'X-Beacon-Device-Id': OTHER}).status_code == 404


def test_firebase_sends_the_clock_to_the_sending_phone_alone(chat, harness, monkeypatch):
    from test_push_payload import push, register
    api = chat.api
    chat.admit(); chat.start()
    until(lambda: rows(api))
    register(harness)
    with api.mobile.connect() as conn:
        target = dict(conn.execute('SELECT * FROM targets').fetchone())
        for device in (PHONE, OTHER):
            conn.execute('INSERT INTO beacon_devices(id,owner,provider,profile,name,created,last_seen) VALUES(?,?,?,?,?,?,?)', (device, 'owner', 'basic', 'default', device, 1, 1))
            conn.execute('INSERT INTO targets VALUES(?,?,?,?,?,?)', (device, 'owner', 'default', 'synthetic-token-of-' + device, target['expires'],
                         json.dumps({**json.loads(target['payload']), 'device_id': device, 'principal': 'login-one'})))
        conn.execute('DELETE FROM targets WHERE id=?', (target['id'],))
    sent = []
    push(api, monkeypatch, sent)
    assert [message['token'] for message in sent if message['data']['kind'] == 'working'] == ['synthetic-token-of-' + PHONE]


def test_mute_blocks_a_new_clock_but_never_the_end_of_a_shown_one(chat):
    api = chat.api
    chat.admit(); chat.start()
    until(lambda: rows(api))
    with api.mobile.connect() as conn: conn.execute("INSERT INTO chat_mutes VALUES('owner','default','chat-1',NULL)")
    chat.end(completed=True); chat.idle()
    assert [event['kind'] for event in feed(chat, PHONE)['events']] == ['activity_end']
    chat.admit('send-2'); chat.start('turn-2', 'send-2', 42); time.sleep(0.3)
    assert len(rows(api)) == 2


def test_a_restart_closes_the_clock_as_ended(chat):
    api = chat.api
    chat.admit(); chat.start()
    until(lambda: rows(api))
    assert api.activity.recover_jobs(api.mobile, 'owner') == 0, 'its Hermes still runs'
    with api.mobile.connect() as conn: conn.execute("UPDATE notices SET runtime='999999999:1:gone'")
    assert api.activity.recover_jobs(api.mobile, 'owner') == 1
    assert [row['reason'] for row in rows(api)][1:] == ['ended']


@pytest.mark.parametrize('history', [None, [], ['text'], [{'role': 'user'}], [{'role': 'user', 'display_metadata': 'not json'}],
                                     [{'role': 'user', 'display_metadata': {'submission_id': 7}}]])
def test_another_hermes_shape_starts_nothing(chat, history):
    chat.api.activity.reply_started(chat.api.mobile, chat.api.native, lambda: pytest.fail('read'), None, session_id='chat-1', turn_id='turn-1', conversation_history=history)
    chat.end(turn=None)
    assert not chat.api.activity._replies


@pytest.mark.parametrize('settled', ['completed', 'interrupted'])
@pytest.mark.parametrize('hook', [True, False])
def test_a_short_reply_leaves_no_row(chat, monkeypatch, settled, hook):
    monkeypatch.setattr(chat.api.activity, '_REPLY_CLOCK_SECONDS', 1.5)
    chat.admit(); chat.start(); time.sleep(0.6)
    if hook: chat.end(**{settled: True})
    else: chat.admission.update(status='terminal', outcome=settled)
    chat.idle()
    assert rows(chat.api) == [], 'its own alert tells it'


def test_a_longer_reply_counts_from_its_start(chat, monkeypatch):
    monkeypatch.setattr(chat.api.activity, '_REPLY_CLOCK_SECONDS', 1.0)
    started = time.time()
    chat.admit(); chat.start(); time.sleep(0.6)
    assert rows(chat.api) == []
    until(lambda: rows(chat.api))
    assert rows(chat.api)[0]['created'] - started < 0.5
    chat.end(interrupted=True); chat.idle()
    assert [row['kind'] for row in rows(chat.api)] == ['working', 'activity_end']


@pytest.mark.parametrize('hook', ['never', 'after', 'before'])
def test_a_fast_failure_is_told_once(chat, monkeypatch, hook):
    """A refused key fails the turn before Hermes' finalizer, so on_session_end never comes."""
    monkeypatch.setattr(chat.api.activity, '_REPLY_CLOCK_SECONDS', 5.0)
    chat.admit(); chat.start(); time.sleep(0.3)
    failed = {'session_id': 'chat-1', 'turn_id': 'turn-1', 'failed': True}
    if hook == 'before': chat.completion(**failed)
    chat.admission.update(status='terminal', outcome='failed')
    chat.idle()
    if hook == 'after': chat.completion(**failed)
    notice, = rows(chat.api)
    assert (notice['kind'], notice['conversation'], notice['only_device']) == ('failure', 'chat-1', '')
    assert hook == 'before' or notice['principal'] == 'login-one'


@pytest.mark.parametrize('quiet', ["INSERT INTO chat_mutes VALUES('owner','default','chat-1',NULL)",
                                   "INSERT INTO calls(id,owner,profile,conversation,created,closed) VALUES('call','owner','default','chat-1',9e9,0)"])
def test_a_fast_failure_keeps_the_ordinary_rules(chat, monkeypatch, quiet):
    monkeypatch.setattr(chat.api.activity, '_REPLY_CLOCK_SECONDS', 5.0)
    with chat.api.mobile.connect() as conn: conn.execute(quiet)
    chat.admission.update(status='terminal', outcome='failed')
    chat.admit(); chat.start(); chat.idle()
    assert rows(chat.api) == []


def test_a_failure_the_clock_already_shows_has_no_second_notice(chat):
    chat.admit(); chat.start()
    until(lambda: rows(chat.api))
    chat.admission.update(status='terminal', outcome='failed'); chat.idle()
    assert [(row['kind'], row['reason']) for row in rows(chat.api)][1:] == [('activity_end', 'failed')]


@pytest.mark.parametrize('created,clocks', [
    ({'ignore_rules': True, 'client': {'name': 'beacon', 'kind': 'mobile'}}, 0),
    ({'client': {'name': 'beacon', 'kind': 'mobile'}}, 1),
    ({'ignore_rules': True, 'safe_mode': True}, 1),  # hermes chat --safe-mode
    ('another shape', 0), (None, 1)])
def test_only_a_private_chat_gets_no_clock(chat, created, clocks):
    chat.created = created
    chat.admit(); chat.start()
    if clocks: until(lambda: rows(chat.api))
    else: time.sleep(0.5)
    assert [row['kind'] for row in rows(chat.api)] == ['working'] * clocks


def test_another_profiles_reply_stays_in_that_profile(chat, harness):
    harness[2]['profiles'] = ['default', 'work']
    chat.profile = 'work'
    chat.admit(); chat.start()
    until(lambda: rows(chat.api))
    assert rows(chat.api)[0]['profile'] == 'work'
    assert feed(chat, PHONE, profile='default')['events'] == []
    assert [event['kind'] for event in feed(chat, PHONE, profile='work')['events']] == ['working']


def test_clocks_of_a_phone_without_a_target_hold_back_no_other_alert(chat, harness, monkeypatch):
    from test_push_payload import push, register
    api = chat.api
    register(harness)
    now = time.time()
    with api.mobile.connect() as conn:
        target = dict(conn.execute('SELECT * FROM targets').fetchone())
        conn.execute('UPDATE targets SET payload=?', (json.dumps({**json.loads(target['payload']), 'principal': 'login-one'}),))
        conn.executemany("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,activity_key,principal,only_device) VALUES(?,'owner','default','working','chat-1',?,?,?,'login-one',?)",
                         [('reply-%d' % index, now, now + 600, 'key-%d' % index, PHONE) for index in range(64)])
        conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,principal) VALUES('answer','owner','default','completion','chat-1',?,?,'login-one')", (now, now + 600))
    sent = []
    push(api, monkeypatch, sent); push(api, monkeypatch, sent)
    assert [message['data']['kind'] for message in sent] == ['completion']


def test_the_hook_itself_reads_no_store(chat, monkeypatch):
    main = []
    import threading
    here = threading.get_ident()
    connect = chat.api.mobile.connect
    monkeypatch.setattr(chat.api.mobile, 'connect', lambda *args: (main.append(1) if threading.get_ident() == here else None, connect(*args))[1])
    chat.start(); chat.end(completed=True)
    assert main == []
