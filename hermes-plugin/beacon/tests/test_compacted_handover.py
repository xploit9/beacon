"""Work asked for in a call from a chat Hermes has compacted, against Hermes' own store, session authority and socket verbs."""
import asyncio
from contextlib import contextmanager, nullcontext
from dataclasses import replace
import json
import sys
import time
from types import SimpleNamespace

import pytest
from store_fixtures import claim_session_input, list_session_admissions, settle_session_input
from test_calls_v3 import FakeUpstream
from test_mobile import harness
from test_native_owner_compat import bound, migration_client

BASE = '/api/plugins/beacon/mobile/calls'


@pytest.fixture
def chat(bound, request):
    b = bound
    client = migration_client(b)
    # As Hermes' own tests/gateway/test_local_resume_compression_child.py builds it: real store, real authority, real compression publish.
    from gateway import run
    from gateway.config import GatewayConfig
    from gateway.session import SessionStore
    from gateway.session_authority import SessionAuthority, initialize_session_authority
    from gateway.session_controls import AuthorityConnection
    from gateway.session_local import create_local_session
    b.monkeypatch.setattr(run, '_load_gateway_config', lambda: {'platform_toolsets': {'cli': []}})
    b.monkeypatch.setattr(SessionAuthority, '_schedule', lambda *args, **kwargs: None)  # no model turn: a case settles the work itself
    store = SessionStore(b.home / 'sessions', GatewayConfig())
    runner = SimpleNamespace(session_store=store, _session_db=store.persistence, adapters={}, _draining=False, config=GatewayConfig(),
                             _cached_agent_for=lambda route: None,
                             _voice_key_for_source=lambda source: 'synthetic', _voice_mode={})
    runner._adapter_for_source = lambda source: runner.adapters.get(source.platform)
    authority = asyncio.run(initialize_session_authority(runner, profile_id=str(b.home), instance_id='synthetic-instance'))
    runner.session_authority = authority
    runner.session_runtime_descriptor = {'state': 'ready', 'instance_id': authority.instance_id, 'authority_epoch': authority.epoch}
    identity = b.native.login_identity('owner', 'basic', b.login)
    connection = AuthorityConnection(authority, SimpleNamespace(auth_identity=identity), identity, operator=True)
    options = dict(getattr(request, 'param', {}))
    login_stamp = options.pop('login_stamp', False)
    creator = replace(connection.actor, subject=b.login) if login_stamp else connection.actor
    pending = b.native.prepare_created(b.api.mobile, {'owner': 'owner', 'provider': 'basic', 'principal': b.login,
        'home': b.native.home_fingerprint(b.home), 'epoch': authority.epoch}, 'default', 'create-exact') if not login_stamp else None
    first = create_local_session(authority, creator, {'request_id': 'create-exact', 'source': 'gui', 'cwd': str(b.home),
                                                     'model': 'synthetic-model', 'toolsets': [], **options}).session_id
    if login_stamp:
        assert b.native.bind_conversation(b.api.mobile, 'owner', 'basic', 'default', first, b.login,
                                          b.execution, 'canonical', 'create-exact')
    else:
        assert b.native.confirm_created(b.api.mobile, pending, {'session_id': first, 'stored_session_id': first,
                                                                'authority_epoch': authority.epoch})
    b.monkeypatch.setitem(sys.modules, 'gateway.run_api', SimpleNamespace(_ACTIVE_RUNNER=runner))
    transport = sys.modules['beacon_canonical_transport']
    endpoint = SimpleNamespace(instance_id=authority.instance_id, authority_epoch=authority.epoch, api_origin='http://127.0.0.1:9', profile_id=str(b.home))
    # A busy PC is no fault of the hand-over.
    b.monkeypatch.setattr(transport, 'HANDOVER_SECONDS', 60)
    b.monkeypatch.setattr(transport, 'HANDOVER_RPC_SECONDS', 30)
    b.monkeypatch.setattr(transport, 'native_policy', lambda profile: b.home)
    b.monkeypatch.setattr(transport, 'discover', lambda home: endpoint)
    b.monkeypatch.setattr(b.api.admin, 'update_in_progress', lambda: False)
    b.monkeypatch.setattr(b.api, 'start_watch', lambda *args: None)
    b.monkeypatch.setattr(b.api, 'activate', lambda *args: None)
    # Catalogue warming belongs to its own tests and would populate their shared profile cache.
    b.monkeypatch.setattr(b.api.voice_context, 'CALL_READ', {})
    b.monkeypatch.setattr(b.api.voice_context, 'prefetch_tools', lambda profile: False)
    b.server._session_profile_runtime_scope = lambda *args, **kwargs: nullcontext()
    session = SimpleNamespace(user_id='owner', provider='basic', issuer='https://one.synthetic')
    asked = SimpleNamespace(app=SimpleNamespace(state=SimpleNamespace(gateway_runner=runner, session_authority=authority)),
                            state=SimpleNamespace(session=session))

    def exchange(endpoint, profile, token, nonce, stored=None, runtime=None, authority_only=False, timeout=5):
        if stored is not None: return transport.canonical_live_proof(asked, profile, b.home, stored, runtime, nonce)
        return {**transport.canonical_binding(asked, profile, b.home, nonce), 'ticket': 'synthetic-ticket'}
    b.monkeypatch.setattr(transport, 'exchange', exchange)
    sockets = []

    async def answer(method, params):
        frame = await connection.dispatch({'id': 1, 'method': method, 'params': params})
        return {key: value for key, value in frame.items() if key in ('result', 'error')}

    async def connect(url, **kwargs):
        sockets.append(FakeUpstream(answer))
        return sockets[-1]
    b.monkeypatch.setattr(transport, 'no_redirect_connect', connect)

    def compact(parent, child):
        from persistence.conversation.lineage import CompressionChild
        from persistence.conversation.messages import NewMessage
        live, held = authority.sessions[first], authority.persistence
        store._record_gateway_session_peer(parent, live.route, live.source)
        assert held.coordination.try_acquire_compression_lock(session_id=parent, holder='case')
        held.lineage.publish_compression_child(parent, CompressionChild(session_id=child, source='local'),
                                               [NewMessage(role='user', content='Synthetic summary')], compression_lock_holder='case')
        held.coordination.release_compression_lock(session_id=parent, holder='case')
        store._record_gateway_session_peer(child, live.route, live.source)
        return child

    def call(conversation, path=BASE, **more):
        return client.post(path, json={'profile': 'default', 'voice_provider': 'gemini', 'client_key': True,
                                       'conversation_id': conversation, **more})

    def ask(call_id, request='work-1', **more):
        return client.post(f'{BASE}/{call_id}/handover', headers={'x-beacon-call-contract': '3'},
                           json={'request_id': request, 'text': 'Find three synthetic flights.', **more}).json()
    yield SimpleNamespace(b=b, client=client, authority=authority, connection=connection, first=first, sockets=sockets,
                          compact=compact, call=call, ask=ask)


def job_row(c, job):
    with c.b.api.mobile.connect() as conn: return dict(conn.execute('SELECT * FROM jobs WHERE id=?', (job,)).fetchone())


def test_a_call_from_the_first_id_hands_over_before_and_after_compactions(chat):
    c = chat
    call = c.call(c.first)
    assert call.status_code == 200, call.text
    before = c.ask(call.json()['call_id'], 'before')
    c.compact(c.compact(c.first, 'synthetic-second'), 'synthetic-third')
    after = c.ask(call.json()['call_id'], 'after')
    again = c.ask(call.json()['call_id'], 'after')
    assert (before['status'], after['status']) == ('queued', 'queued'), (before, after)
    assert again['admission_id'] == after['admission_id'] and again['job_id'] == after['job_id']
    assert [row['request_id'] for row in list_session_admissions(c.b.db, session_id=c.first)] == ['before', 'after']
    assert {frame['params']['session_id'] for socket in c.sockets for frame in socket.sent} == {c.first}


@pytest.mark.parametrize('times', [1, 2])
def test_a_call_and_its_work_start_from_the_newest_id_of_a_compacted_chat(chat, times):
    c, newest = chat, chat.first
    for number in range(times): newest = c.compact(newest, f'synthetic-part-{number}')
    call = c.call(newest)
    assert call.status_code == 200, call.text
    # The phone refuses a grant that names another chat than the one it asked for (BeaconCallService.kt:782).
    assert call.json()['conversation_id'] == newest
    asked = c.ask(call.json()['call_id'])
    assert asked['status'] == 'queued', asked
    held, = list_session_admissions(c.b.db, session_id=c.first)
    assert held['admission_id'] == asked['admission_id'] == job_row(c, asked['job_id'])['admission']


def transcript(c, call_id, text):
    response = c.client.post(f'{BASE}/{call_id}/events', json={'events': [
        {'type': 'transcript', 'event_id': 'spoken', 'turn_id': '1', 'role': 'user',
         'text': text, 'final': True, 'at_ms': 1}]})
    assert response.status_code == 200, response.text


@pytest.mark.parametrize('chat', [{'login_stamp': True}], indirect=True)
def test_login_stamped_chat_keeps_lines_from_old_and_new_plugin_calls(chat):
    c = chat
    middle = c.compact(c.first, 'synthetic-second')
    assert c.b.db.get_session(middle)['user_id'] == c.b.login
    with c.b.api.mobile.connect() as conn:
        conn.execute('DELETE FROM native_conversations WHERE session=?', (c.first,))
    old = c.b.api.mobile.reserve('owner', 'default', middle, principal=c.b.login)['call_id']
    transcript(c, old, 'Old call line')
    newest = c.compact(middle, 'synthetic-third')
    call = c.call(newest)
    context = c.client.get('/api/plugins/beacon/mobile/voice/context', params={'profile': 'default', 'session': newest})
    history_url = f'/api/plugins/beacon/mobile/sessions/{newest}/voice-history'
    history = c.client.get(history_url)
    assert (call.status_code, context.status_code, history.status_code) == (200, 200, 200), (
        call.text, context.text, history.text)
    assert call.json()['conversation_id'] == context.json()['selected_session_id'] == newest
    first_history = c.client.get(f'/api/plugins/beacon/mobile/sessions/{c.first}/voice-history')
    assert first_history.status_code == 200, first_history.text
    assert [[line['text'] for line in reply.json()['events']] for reply in (history, first_history)] == [
        ['Old call line'], ['Old call line']]
    call_id = call.json()['call_id']
    asked = c.ask(call_id)
    assert asked['status'] == 'queued' and asked['stored_session_id'] == c.first, asked
    transcript(c, call_id, 'New call line')
    lines = c.client.get(history_url)
    assert lines.status_code == 200, lines.text
    assert lines.json()['session_id'] == newest
    assert [line['text'] for line in lines.json()['events']] == ['Old call line', 'New call line']


def test_an_uncompacted_chat_uses_the_original_number_of_native_reads(chat):
    c = chat
    native = c.b.native
    profile_db = native.profile_db
    with profile_db({'profile': 'default'}) as db:
        cls = type(db)
    get_session = cls.get_session
    counts = [0, 0]

    @contextmanager
    def counted_db(*args, **kwargs):
        counts[0] += 1
        with profile_db(*args, **kwargs) as db:
            yield db

    def counted_row(db, stored):
        counts[1] += 1
        return get_session(db, stored)

    c.b.monkeypatch.setattr(native, 'profile_db', counted_db)
    c.b.monkeypatch.setattr(cls, 'get_session', counted_row)
    measured = {}
    context = c.client.get('/api/plugins/beacon/mobile/voice/context', params={'profile': 'default', 'session': c.first})
    assert context.status_code == 200, context.text
    measured['context'] = tuple(counts)
    counts[:] = [0, 0]
    history = c.client.get(f'/api/plugins/beacon/mobile/sessions/{c.first}/voice-history')
    assert history.status_code == 200, history.text
    measured['history'] = tuple(counts)
    counts[:] = [0, 0]
    grant = c.call(c.first)
    assert grant.status_code == 200, grant.text
    measured['grant'] = tuple(counts)
    assert measured == {'context': (4, 2), 'history': (1, 1), 'grant': (4, 3)}


def test_compaction_during_rejoined_call_keeps_one_grant_and_settles_work(chat):
    c = chat
    newest = c.compact(c.first, 'synthetic-second')
    request_id = '0' * 31 + '1'
    started = c.call(newest, client_request_id=request_id)
    assert started.status_code == 200, started.text
    call_id = started.json()['call_id']
    cut = c.client.request('DELETE', f'{BASE}/{call_id}', json={'failed': True})
    assert cut.status_code == 200, cut.text
    for path in ('/api/plugins/beacon/mobile/hedged-calls', BASE):
        again = c.call(newest, path, client_request_id=request_id)
        assert again.status_code == 200, again.text
        assert (again.json()['call_id'], again.json()['conversation_id']) == (call_id, newest)
    c.compact(newest, 'synthetic-third')
    first = c.ask(call_id, 'first-work')
    tip = c.compact('synthetic-third', 'synthetic-fourth')
    second = c.ask(call_id, 'second-work', callback=True)
    repeated = c.ask(call_id, 'second-work', callback=True)
    assert (first['status'], second['status'], repeated['status']) == ('queued', 'queued', 'queued')
    assert repeated['admission_id'] == second['admission_id'] and repeated['job_id'] == second['job_id']
    assert second['callback_consent'] == 'requested'
    frame = asyncio.run(c.connection.dispatch({'id': 1, 'method': 'session.resume', 'params': {'session_id': tip}}))
    assert frame.get('result', {}).get('session_id') == c.first, frame
    legacy = c.client.post(f'{BASE}/{call_id}/work', json={'stored_session_id': tip, 'runtime_session_id': c.first,
                                                         'request_id': 'legacy-work', 'text': 'Older phone body'})
    assert legacy.status_code == 200 and legacy.json()['submit'] is True, legacy.text
    assert job_row(c, legacy.json()['job_id'])['stored'] == c.first
    transcript(c, call_id, 'Rejoined call line')
    answer = 'Synthetic committed result'
    for job in (first, second):
        held = claim_session_input(c.b.db, epoch=c.authority.epoch, session_id=c.first)
        assert held['admission_id'] == job['admission_id']
        settle_session_input(c.b.db, epoch=c.authority.epoch, admission_id=held['admission_id'],
                             generation=held['generation'], outcome='completed',
                             result={'result': {'completed': True, 'final_response': answer}, 'usage': {}})
    closed = c.client.request('DELETE', f'{BASE}/{call_id}', json={})
    assert closed.status_code == 200, closed.text
    c.b.api.watch('owner', 'basic', 'default')
    updates = c.client.get(f'{BASE}/{call_id}/updates', params={'wait_ms': 0})
    assert updates.status_code == 200, updates.text
    done = [e for e in updates.json()['events'] if e['type'] == 'job' and e['job_id'] == second['job_id']][-1]
    assert (done['status'], done['result'], done['stored_session_id']) == ('done', answer, c.first)
    with c.b.api.mobile.connect() as conn:
        notices = conn.execute("SELECT conversation FROM notices WHERE job_id=? AND kind='incoming_call'",
                               (second['job_id'],)).fetchall()
    assert [row['conversation'] for row in notices] == [c.first]
    saved = c.client.get(BASE)
    assert saved.status_code == 200, saved.text
    row = next(row for row in saved.json()['calls'] if row['id'] == call_id)
    assert row['conversation_id'] == c.first and row['has_transcript']
    with c.b.native.profile_db({'profile': 'default'}) as db:
        assert db.resolve_resume_session_id(c.first) == tip


def test_existing_first_id_call_from_old_plugin_keeps_working(chat):
    c = chat
    old = c.b.api.mobile.reserve('owner', 'default', c.first, principal=c.b.login)['call_id']
    c.compact(c.first, 'synthetic-after-upgrade')
    admitted = c.ask(old)
    assert admitted['status'] == 'queued' and admitted['stored_session_id'] == c.first, admitted


def test_the_context_of_a_compacted_chat_is_read_before_the_tap(chat):
    c = chat
    newest = c.compact(c.first, 'synthetic-second')
    read = c.client.get('/api/plugins/beacon/mobile/voice/context', params={'profile': 'default', 'session': newest})
    assert read.status_code == 200, read.text
    assert read.json()['selected_session_id'] == newest  # DirectVoice.kt:448


@pytest.mark.parametrize('chat', [{'ignore_rules': True, 'client': {'name': 'beacon'}}], indirect=True)
def test_every_later_part_of_a_private_chat_is_named_private(chat):
    c = chat
    second = c.compact(c.first, 'synthetic-second')
    third = c.compact(second, 'synthetic-third')
    private = c.b.api.activity.private_chats
    for part in (c.first, second, third): assert part in private(c.b.native, 'default', [part])
    assert {c.first, second, third} <= set(private(c.b.native, 'default'))
    first = c.call(c.first)
    later = c.call(third)
    assert (first.status_code, later.status_code) == (200, 200), (first.text, later.text)
    with c.b.api.mobile.connect() as conn:
        for response in (first, later):
            call = c.b.api.mobile.owned(conn, response.json()['call_id'], 'owner')
            assert call['private'] == 1


@pytest.mark.parametrize('case', ['from-first', 'from-newest', 'outside-chain'])
def test_follow_receipt_is_written_once_to_the_owned_tip_after_compaction(chat, case):
    c = chat
    selected = c.compact(c.first, 'synthetic-before-call') if case == 'from-newest' else c.first
    call = c.call(selected)
    assert call.status_code == 200, call.text
    call_id = call.json()['call_id']
    frame = asyncio.run(c.connection.dispatch({'id': 1, 'method': 'session.resume',
                                                'params': {'session_id': c.first}}))
    assert 'result' in frame, frame
    gateway = sys.modules['beacon_gateway_tools']
    receipt = {'request_id': 'original', 'tool_id': 'a' * 64, 'tool_name': 'synthetic_action', 'status': 'running',
               '_principal': c.b.login, '_session_id': c.first, '_boot': gateway.BOOT, '_started': time.time(),
               '_expires': time.time() + 120, '_arguments': {}, '_read_only': False}
    with c.b.api.mobile.connect() as conn:
        conn.execute('INSERT INTO tool_receipts VALUES(?,?,?,?,?,?,?,?)',
                     ('owner', 'basic', 'default', call_id, 'original', 'b' * 64, json.dumps(receipt), time.time()))
    work = c.client.post(f'{BASE}/{call_id}/work', json={'stored_session_id': selected, 'runtime_session_id': c.first,
                                                       'request_id': 'follow-once', 'tool_request_id': 'original'})
    assert work.status_code == 200, work.text
    tip = c.compact(selected, 'synthetic-after-work')
    if case == 'outside-chain':
        tip = 'synthetic-unrelated'
        c.b.db.create_session(tip, 'local', user_id=c.b.execution)
        with c.b.native.profile_db({'profile': 'default'}) as db:
            c.b.monkeypatch.setattr(type(db), 'resolve_resume_session_id', lambda db, session: tip)
    receipt.update(status='completed', result={'draft': 'Synthetic completed draft'})
    with c.b.api.mobile.connect() as conn:
        conn.execute('UPDATE tool_receipts SET payload=? WHERE request_id=?', (json.dumps(receipt), 'original'))
    for _ in range(2):
        c.b.api.watch('owner', 'basic', 'default')
    assert job_row(c, work.json()['job_id'])['status'] == ('unknown' if case == 'outside-chain' else 'completed')
    with c.b.db._read_ctx() as conn:
        written = conn.execute("SELECT session_id,content FROM messages WHERE display_kind='voice_work_receipt'").fetchall()
    assert [row[0] for row in written] == ([] if case == 'outside-chain' else [tip])
    if written:
        assert 'Synthetic completed draft' in written[0][1]


@pytest.mark.parametrize('case', ['foreign-login', 'cut-chain', 'read-failed'])
def test_compacted_call_requires_the_exact_root_link_and_complete_chain(chat, case):
    c = chat
    middle = c.compact(c.first, 'synthetic-middle')
    tip = c.compact(middle, 'synthetic-tip')
    if case == 'foreign-login':
        from gateway.session_identity import authenticated_subject
        foreign = authenticated_subject({'provider': 'basic', 'issuer': 'https://two.synthetic', 'user_id': 'owner'})
        c.b.monkeypatch.setattr(c.b.api, 'voice_principal', lambda *args: foreign)
    elif case == 'cut-chain':
        c.b.db._execute_write(lambda db: db.execute('UPDATE sessions SET end_reason=? WHERE id=?', ('synthetic-cut', middle)))
    else:
        def failed(*args):
            raise RuntimeError('Synthetic store unavailable')
        with c.b.native.profile_db({'profile': 'default'}) as db:
            c.b.monkeypatch.setattr(type(db), 'get_compression_chain', failed)
    assert c.call(tip).status_code == 404
    with c.b.api.mobile.connect() as conn:
        assert conn.execute('SELECT COUNT(*) FROM calls').fetchone()[0] == 0


@pytest.mark.parametrize('principal', [True, False], ids=['exact-login', 'legacy-owner'])
def test_unproved_alias_preserves_independent_access_to_the_selected_id(chat, principal):
    c = chat
    newest = c.compact(c.first, 'synthetic-second')
    with c.b.api.mobile.connect() as conn:
        conn.execute('DELETE FROM native_conversations WHERE session=?', (c.first,))
    stamp = c.b.login if principal else 'basic:owner'
    c.b.db._execute_write(lambda db: db.execute('UPDATE sessions SET user_id=? WHERE id=?', (stamp, newest)))
    if not principal:
        c.b.monkeypatch.setattr(c.b.api, 'voice_principal', lambda *args: None)
    started = c.call(newest)
    assert started.status_code == 200, started.text
    call_id = started.json()['call_id']
    with c.b.api.mobile.connect() as conn:
        row = c.b.api.mobile.owned(conn, call_id, 'owner')
    assert row['conversation'] == newest
    transcript(c, call_id, 'Independently linked call line')
    context = c.client.get('/api/plugins/beacon/mobile/voice/context', params={'profile': 'default', 'session': newest})
    assert context.status_code == 200 and context.json()['selected_session_id'] == newest, context.text
    history = c.client.get(f'/api/plugins/beacon/mobile/sessions/{newest}/voice-history')
    assert history.status_code == 200, history.text
    assert [line['text'] for line in history.json()['events']] == ['Independently linked call line']


@pytest.mark.parametrize('chat', [{}, {'ignore_rules': True, 'client': {'name': 'beacon'}}],
                         ids=['ordinary', 'private'], indirect=True)
def test_unlinked_host_stamped_chat_cannot_start_a_call_from_a_later_part(chat):
    c = chat
    newest = c.compact(c.first, 'synthetic-second')
    with c.b.api.mobile.connect() as conn:
        conn.execute('DELETE FROM native_conversations WHERE session=?', (c.first,))
    assert c.call(newest).status_code == 404


def test_a_branch_helper_messenger_and_reset_row_do_not_borrow_the_root_link(chat):
    c = chat
    c.compact(c.first, 'synthetic-second')
    c.b.db.create_session('synthetic-branch', 'local', user_id=c.b.execution,
                          parent_session_id=c.first, chat_id=c.first)
    c.b.db.create_session('synthetic-helper', 'subagent', user_id=c.b.execution, parent_session_id=c.first,
                          chat_id=c.first, model_config={'_delegate_from': c.first})
    c.b.db.create_session('synthetic-messenger', 'telegram', user_id=c.b.execution, chat_id='synthetic-channel')
    c.b.db.create_session('synthetic-reset', 'local', user_id=c.b.execution, parent_session_id=c.first,
                          chat_id=c.first, model_config={'_reset_from': c.first})
    for other in ('synthetic-branch', 'synthetic-helper', 'synthetic-messenger', 'synthetic-reset'):
        assert c.call(other).status_code == 404
        context = c.client.get('/api/plugins/beacon/mobile/voice/context',
                               params={'profile': 'default', 'session': other})
        history = c.client.get(f'/api/plugins/beacon/mobile/sessions/{other}/voice-history')
        assert (context.status_code, history.status_code) == (404, 404), (
            other, context.text, history.text)
    assert c.call(c.first, profile='other').status_code == 403


def test_a_running_call_task_keeps_its_callback_guard_after_compaction(chat):
    from gateway.session_contract import SessionRef
    from gateway.session_ingress import executing_admission, viewer_turn

    c = chat
    mobile = c.b.api.mobile
    continuation = sys.modules['beacon_voice_continuation']
    call = c.call(c.first)
    assert call.status_code == 200, call.text
    asked = c.ask(call.json()['call_id'], callback=True)
    assert asked['status'] == 'queued', asked
    held = claim_session_input(c.b.db, epoch=c.authority.epoch, session_id=c.first)
    assert held['admission_id'] == asked['admission_id']
    generation = held['generation']
    assert c.b.native.confirm_remote_start(mobile, asked['admission_id'], 'default', c.first, c.authority.epoch, generation)
    live = c.authority.sessions[c.first]
    ref = SessionRef(c.authority.profile_id, c.first)
    c.authority._stamp_claim(ref, live, held)
    turn = viewer_turn.set(live)
    executing = executing_admission.set(True)
    try:
        expected = {'block': 'The completion callback is managed after this exact task has a verified committed result.'}
        assert continuation.guard(mobile, tool_name='beacon_call_user', session_id=c.first) == expected
        newest = c.compact(c.first, 'synthetic-during-turn')
        c.b.db.create_session('synthetic-helper', 'subagent', user_id=c.b.execution, parent_session_id=c.first)
        assert continuation.guard(mobile, tool_name='beacon_call_user', session_id='synthetic-helper') is None
        assert continuation.guard(mobile, tool_name='beacon_call_user', session_id=newest) == expected
        assert 'callback consent requested' in continuation.callback_context(mobile, session_id=newest)['context']

        settle_session_input(c.b.db, epoch=c.authority.epoch, admission_id=held['admission_id'],
                             generation=generation, outcome='completed',
                             result={'result': {'completed': True, 'final_response': 'Synthetic answer'}, 'usage': {}})
        resumed = asyncio.run(c.connection.dispatch({'id': 2, 'method': 'session.resume', 'params': {'session_id': newest}}))
        assert resumed.get('result', {}).get('session_id') == c.first, resumed
        submitted = asyncio.run(c.connection.dispatch({'id': 3, 'method': 'prompt.submit', 'params': {
            'session_id': c.first, 'submission_id': 'ordinary-chat', 'text': 'Synthetic ordinary prompt', 'queued': True}}))
        ordinary = claim_session_input(c.b.db, epoch=c.authority.epoch, session_id=c.first)
        assert ordinary['admission_id'] == submitted['result']['admission_id']
        c.authority._stamp_claim(ref, live, ordinary)
        with c.b.monkeypatch.context() as patch:
            patch.setattr(c.b.native, 'profile_db', lambda *args, **kwargs: pytest.fail('Ordinary turn read the native store'))
            assert continuation.guard(mobile, tool_name='beacon_call_user', session_id=newest) is None
            assert continuation.callback_context(mobile, session_id=newest) is None
    finally:
        executing_admission.reset(executing)
        viewer_turn.reset(turn)


def test_a_running_call_task_without_a_stored_job_admission_still_blocks_callback(chat):
    from gateway.session_contract import SessionRef
    from gateway.session_ingress import executing_admission, viewer_turn

    c = chat
    mobile = c.b.api.mobile
    continuation = sys.modules['beacon_voice_continuation']
    call = c.call(c.first)
    assert call.status_code == 200, call.text
    asked = c.ask(call.json()['call_id'], callback=True)
    assert asked['status'] == 'queued', asked
    held = claim_session_input(c.b.db, epoch=c.authority.epoch, session_id=c.first)
    assert held['admission_id'] == asked['admission_id']
    with mobile.connect() as conn:
        conn.execute("UPDATE jobs SET admission='' WHERE id=?", (asked['job_id'],))
    assert c.b.native.confirm_remote_start(mobile, asked['admission_id'], 'default', c.first,
                                           c.authority.epoch, held['generation'])
    live = c.authority.sessions[c.first]
    c.authority._stamp_claim(SessionRef(c.authority.profile_id, c.first), live, held)
    turn = viewer_turn.set(live)
    executing = executing_admission.set(True)
    try:
        expected = {'block': 'The completion callback is managed after this exact task has a verified committed result.'}
        assert continuation.guard(mobile, tool_name='beacon_call_user', session_id=c.first) == expected
    finally:
        executing_admission.reset(executing)
        viewer_turn.reset(turn)


def _transferred_turn(c):
    from gateway.session_contract import SessionRef
    from store_fixtures import admit_session_input
    from test_gateway_tools import Backend
    from tools.registry import registry

    mobile = c.b.api.mobile
    continuation = sys.modules['beacon_voice_continuation']
    call = c.call(c.first)
    assert call.status_code == 200, call.text
    call_id = call.json()['call_id']
    live = c.authority.sessions[c.first]
    actor = c.connection.actor
    live.subscribers[actor.transport_id] = actor
    backend = Backend()
    backend.read_only = False
    dispatcher = sys.modules['beacon_gateway_tools'].Gateway(
        mobile, lambda profile, fn: fn(c.b.home), backend)
    c.b.monkeypatch.setattr(continuation, 'gateway', lambda mobile: dispatcher)
    continuation.register(SimpleNamespace(
        register_tool=lambda **kw: registry.register(scope=str(mobile.home()), **kw),
        register_hook=lambda *args: None), mobile, c.b.native)
    receipt = dispatcher.invoke(('owner', 'basic', 'default', call_id), {
        'request_id': 'inline-original', 'tool_id': 'a' * 64,
        'arguments': {'query': 'synthetic'}, 'approval': 'ask'}, c.first, principal=c.b.login)
    assert receipt['status'] == 'needs_approval', receipt
    response = c.client.post(f'{BASE}/{call_id}/work', json={
        'stored_session_id': c.first, 'runtime_session_id': c.first,
        'request_id': 'follow-once', 'tool_request_id': 'inline-original', 'callback': False})
    assert response.status_code == 200, response.text
    prepared = response.json()
    assert prepared['native_transfer'] is True, prepared
    admitted = admit_session_input(c.b.db, epoch=c.authority.epoch, principal_id=actor.subject,
                                   session_id=c.first, request_id=prepared['request_id'],
                                   payload={'text': prepared['text']})
    claimed = claim_session_input(c.b.db, epoch=c.authority.epoch, session_id=c.first)
    assert claimed['admission_id'] == admitted['admission_id']
    c.authority._stamp_claim(SessionRef(c.authority.profile_id, c.first), live, claimed)
    return SimpleNamespace(c=c, module=continuation, mobile=mobile, actor=actor, live=live,
                           backend=backend, receipt=receipt, prepared=prepared, claimed=claimed)


def test_a_transferred_action_is_approved_once_after_compaction_and_stays_bound(chat):
    import contextvars
    import threading
    from gateway.session_contract import SessionRef
    from gateway.session_ingress import executing_admission, viewer_turn

    t = _transferred_turn(chat)
    c = t.c
    newest = c.compact(c.first, 'synthetic-during-transfer')
    turn = viewer_turn.set(t.live)
    executing = executing_admission.set(True)
    thread = threading.Thread()
    result = []
    try:
        blocked = {'block': 'This native continuation may only settle its exact original call receipt; no other tool is authorized.'}
        assert t.module.guard(t.mobile, tool_name='terminal', args={'command': 'synthetic'},
                             session_id=newest) == blocked
        assert t.module.guard(t.mobile, tool_name='beacon_continue_call_work',
                             args={'job_id': t.prepared['job_id']}, session_id=newest) is None
        context = contextvars.copy_context()
        thread = threading.Thread(target=context.run, args=(
            lambda: result.append(json.loads(t.module.continue_tool(
                t.mobile, c.b.native, {'job_id': t.prepared['job_id']}, newest))),), daemon=True)
        thread.start()
        deadline = time.time() + 5
        while thread.is_alive() and not t.live.controls.pending and time.time() < deadline:
            time.sleep(.01)
        assert t.live.controls.pending, result
        pending = t.live.controls.snapshot(c.first, t.claimed['generation'])
        prompt = t.receipt['proposal']['id']
        assert pending[0]['prompt_id'] == prompt and pending[0]['choices'] == ['once', 'deny'], pending
        response = asyncio.run(c.authority.respond(
            t.actor, SessionRef(c.authority.profile_id, c.first), t.claimed['generation'], prompt,
            {'choice': 'once'}))
        assert response['status'] == 'resolved', response
        thread.join(5)
        assert not thread.is_alive() and len(t.backend.calls) == 1, result
        assert t.module.guard(t.mobile, tool_name='terminal', args={'command': 'second'},
                              session_id=newest) == blocked
        again = asyncio.run(c.authority.respond(
            t.actor, SessionRef(c.authority.profile_id, c.first), t.claimed['generation'], prompt,
            {'choice': 'once'}))
        assert again['status'] == 'already_resolved' and len(t.backend.calls) == 1, again
    finally:
        if thread.ident is not None and thread.is_alive():
            thread.join(6)
        executing_admission.reset(executing)
        viewer_turn.reset(turn)


def test_a_helper_id_cannot_inherit_a_compacted_transfer(chat):
    from gateway.session_ingress import executing_admission, viewer_turn

    t = _transferred_turn(chat)
    c = t.c
    c.compact(c.first, 'synthetic-during-helper')
    c.b.db.create_session('synthetic-helper', 'subagent', user_id=c.b.execution,
                          parent_session_id=c.first, model_config={'_delegate_from': c.first})
    turn = viewer_turn.set(t.live)
    executing = executing_admission.set(True)
    try:
        assert t.module.guard(t.mobile, tool_name='beacon_continue_call_work',
                              args={'job_id': t.prepared['job_id']},
                              session_id='synthetic-helper') == {'block': 'No matching native continuation claim.'}
        result = json.loads(t.module.continue_tool(
            t.mobile, c.b.native, {'job_id': t.prepared['job_id']}, 'synthetic-helper'))
        assert result['status'] == 'failed' and not t.live.controls.pending and not t.backend.calls, result
    finally:
        executing_admission.reset(executing)
        viewer_turn.reset(turn)
