"""Canonical notices use actual native admission/ingress with a deterministic handler, never a model."""
import ast
import asyncio
from contextlib import contextmanager
from contextvars import ContextVar
import importlib.util
import json
from pathlib import Path
import sqlite3
import sys
import threading
import time
from types import SimpleNamespace

import pytest
from store_fixtures import session_authority
from test_mobile import harness
from test_canonical_same_chat import canonical_call, subject
from test_native_owner_compat import filed_inbox


@pytest.fixture
def native_notice(canonical_call, monkeypatch, tmp_path, request):
    import hermes_constants
    from hermes_cli import profiles
    from store_fixtures import native_handle, open_db
    from store_fixtures import runtime_error, admit_session_input, begin_runtime_epoch, claim_session_input, recover_session_inputs, settle_session_input
    RuntimeStoreError = runtime_error()
    from gateway.config import Platform
    from gateway.session import SessionSource
    from gateway.session_authority import LiveSession, SessionAuthority
    from gateway.session_contract import SessionRef
    from gateway.session_controls import AuthorityConnection
    from gateway import session_automation, session_completion_notes, session_ingress
    from gateway.platforms.event import MessageEvent
    from gateway.session_ingress import execute_admission
    from gateway.session_results import execution_result

    api, client, cfg, sessions, make_session, _, server = canonical_call
    observer = sys.modules['beacon_observers']
    transport = sys.modules['beacon_canonical_transport']
    db = open_db(tmp_path / 'state.db')
    mode = getattr(request, 'param', None)
    execution = api.native.execution_subject('owner', 'basic', subject())
    stamp = 'cron-owner' if mode == 'inbox' else execution if mode else subject()
    sid = 'same-chat'
    epoch = begin_runtime_epoch(db, instance_id='notice-instance')
    runner = SimpleNamespace(config=SimpleNamespace(multiplex_profiles=False), _draining=False,
                             _voice_key_for_source=lambda source: 'test-route', _adapter_for_source=lambda source: None,
                             session_runtime_descriptor={'state': 'ready', 'instance_id': 'notice-instance', 'authority_epoch': epoch})
    authority = session_authority(runner, profile_id=str(tmp_path), instance_id='notice-instance', db=db, epoch=epoch)
    runner.session_authority = authority
    # Run Hermes' launch scope in the fixture's stubbed tui_gateway package.
    import agent.turn_finalizer
    launch_path = Path(agent.turn_finalizer.__file__).parents[1] / 'tui_gateway/launch_profile_policy.py'
    spec = importlib.util.spec_from_file_location('tui_gateway.launch_profile_policy', launch_path)
    launch_policy = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(launch_policy)
    monkeypatch.setitem(sys.modules, spec.name, launch_policy)
    if mode == 'inbox':
        ref, _ = asyncio.run(filed_inbox(db, tmp_path, monkeypatch, authority))
        sid = ref.session_id
    else:
        db.create_session(sid, 'local', user_id=stamp)
        authority.sessions[sid] = LiveSession(SessionSource(platform=Platform.LOCAL, chat_id=sid, user_id=stamp, chat_type='dm'), 'test-route')
    transcript = sid
    if mode == 'compressed':
        transcript = 'compacted-tip'
        db.end_session(sid, 'compression')
        db.create_session(transcript, 'local', user_id=stamp, parent_session_id=sid)
    live = authority.sessions[sid]
    identity = {'provider': 'basic', 'issuer': sessions[0].issuer, 'user_id': 'owner'}
    connection = AuthorityConnection(authority, SimpleNamespace(auth_identity=identity), identity, operator=mode == 'inbox')
    if mode != 'inbox':
        assert 'session:operator' not in connection.actor.capabilities and not connection.native_owner
    connection.subscriptions[sid] = 'notice-subscription'
    live.subscribers['notice-subscription'] = connection.actor
    monkeypatch.setattr(authority, '_schedule_admitted', lambda *args: None)
    monkeypatch.setitem(sys.modules, 'gateway.run_api', SimpleNamespace(_ACTIVE_RUNNER=runner))
    monkeypatch.setattr(server, '_profile_home', lambda profile: tmp_path)
    @contextmanager
    def profile_db(params, **kwargs):
        assert params['profile'] == 'default'
        yield native_handle(db)
    monkeypatch.setattr(server, '_profile_db', profile_db)
    monkeypatch.setattr(hermes_constants, 'get_hermes_home', lambda: tmp_path)
    monkeypatch.setattr(profiles, 'profile_matches_home', lambda profile, home: profile == 'default' and home == tmp_path)
    if mode == 'desktop':
        # What a tap on the bot did: Beacon's record of the chat Hermes listed for this login under the exact title.
        assert api.native.adopt_host_stamped('owner', 'basic', 'default', 'same-chat', subject())

    # Load the production hook and observer under this fixture's private configuration.
    plugin_path = Path(observer.__file__).with_name('__init__.py')
    spec=importlib.util.spec_from_file_location('native_notice_production_hook',plugin_path)
    entry=importlib.util.module_from_spec(spec);spec.loader.exec_module(entry)
    monkeypatch.setattr(entry,'current_profile',lambda settings:'default')
    # Run precisely the pinned finalizer's emitted hook call, under real execute_admission context.
    finalizer_path = Path(agent.turn_finalizer.__file__)
    finalizer_tree = ast.parse(finalizer_path.read_text(encoding='utf-8'))
    hook_call = next(node for node in ast.walk(finalizer_tree)
                     if isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
                     and node.func.id == '_invoke_hook_safely' and node.args
                     and isinstance(node.args[0], ast.Constant) and node.args[0].value == 'on_session_end')
    emitted_hook = compile(ast.Expression(body=hook_call), str(finalizer_path), 'eval')
    # The call's own names: the finalizer imports some inside the function that emits it
    # (turn_conversation_id, turn_failure_fields), so run those imports as it does rather than
    # naming them here.
    hook_names = {}
    holder = min((node for node in ast.walk(finalizer_tree)
                  if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef))
                  and any(inner is hook_call for inner in ast.walk(node))),
                 key=lambda node: len(list(ast.walk(node))))
    for node in ast.walk(holder):
        if isinstance(node, (ast.Import, ast.ImportFrom)):
            exec(compile(ast.Module(body=[node], type_ignores=[]), str(finalizer_path), 'exec'), hook_names)
    seen = []
    # Hermes' own wait on a person (tools/human_input_hooks.py), reaching whatever hooks the plugin registers, as Hermes' dispatch would.
    import hermes_cli.lifecycle
    from tools import approval_context
    from tools.human_input_hooks import human_input_request
    registered = {}
    entry.register(SimpleNamespace(register_tool=lambda **kwargs: None,
                                   register_hook=lambda name, callback: registered.setdefault(name, []).append(callback)))
    fired = []
    def invoke_hook(name, **kwargs):
        fired.append(name)
        return [callback(**kwargs) for callback in registered.get(name, [])]
    monkeypatch.setattr(hermes_cli.lifecycle, 'invoke_hook', invoke_hook)
    waits = []

    def ask(kind, claimed):
        """A tool in this turn waits for the owner, the way clarify or a gateway approval does; the notices are read during the wait."""
        tokens = approval_context.set_current_observability_context(turn_id=claimed['admission_id'], tool_call_id='synthetic-call', session_id=transcript)
        try:
            with human_input_request(kind, prompt='Synthetic question?', **({'session_key': 'synthetic-key'} if kind == 'approval' else {})) as human:
                if drive.publish:
                    stamp = {'authority_epoch': epoch, 'admission_id': claimed['admission_id'], 'execution_generation': claimed['generation']}
                    # The native claim normally stamps the stream before the hook. Tests claim their own row.
                    assert live.event_stream.execution == stamp
                    entry = SimpleNamespace(clarify_id='canonical-card', question='Synthetic question?', choices=['Blue'],
                                            multi_select=False, event=threading.Event())
                    monkeypatch.setitem(sys.modules, 'gateway.run', SimpleNamespace(_redact_approval_command=lambda text: text))
                    live.controls.register_clarify(sid, claimed['generation'], entry)
                    deadline = time.monotonic() + 2
                    while not notice_rows(api) and time.monotonic() < deadline: time.sleep(0.01)
                    with api.mobile.connect() as conn:
                        drive.projected = [dict(r) for r in conn.execute('SELECT * FROM notices')]
                    entry.event.set()  # another native surface settled the underlying waiter
                waits.append(notice_rows(api))
                api.activity.sync(api.mobile, api.native, 'owner', 'basic', 'default')  # the dashboard watcher's pass meanwhile
                waits.append(notice_rows(api))
                human.outcome = 'answered'
        finally:
            approval_context.reset_current_observability_context(tokens)

    async def drive(*, proven=True, foreign_binding=False, foreign_actor=False, failed=False,
                    interrupted=False, execute=True, live_call=False, stale_generation=False, asks=None,
                    envelope=None, draining=False, restarted=False, own=None, exit_reason='completed', submit=None,
                    during_reply=None):
        nonlocal epoch
        if own: envelope = 'local_automation_v1'
        ref = SessionRef(str(tmp_path), sid)
        submitting=connection
        if foreign_actor:
            other = dict(identity, issuer='https://other.example')
            actor = AuthorityConnection(authority, SimpleNamespace(auth_identity=other), other)
            if actor.actor.subject!=connection.actor.subject:
                with pytest.raises(RuntimeStoreError, match='permission_denied'):
                    await actor.submit(ref, {'submission_id': 'foreign-request', 'text': 'Synthetic text'})
                return None
            submitting=actor  # Current native shares execution identity; Beacon must still refuse this issuer.
            actor.subscriptions[sid]='foreign-subscription'
            live.subscribers['foreign-subscription']=actor.actor
        if live_call:
            api.mobile.reserve('owner', 'default', sid, principal=subject())
        binding = {'owner': 'owner', 'provider': 'basic', 'principal': subject('https://other.example') if foreign_binding or foreign_actor else subject(),
                   'home': transport.home_digest(tmp_path)}
        params = {'profile': 'default', 'session_id': sid, 'submission_id': 'notice-request',
                  'text': 'Synthetic text task', **(submit or {})}
        if params.get('attachments') == 'staged-photo':
            from gateway.session_images import attach_bytes
            attachments = launch_path.with_name('prompt_attachments.py')
            spec = importlib.util.spec_from_file_location('tui_gateway.prompt_attachments', attachments)
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            monkeypatch.setitem(sys.modules, spec.name, module)
            staged = await attach_bytes(connection, ref, {'content_base64': 'iVBORw0KGgo=', 'filename': 'synthetic.png'})
            params['attachments'] = [{'path': staged['path'], 'mime': staged['mime']}]
        wire = json.dumps({'jsonrpc': '2.0', 'id': 17, 'method': 'prompt.submit', 'params': params})
        sent = []
        outgoing, incoming, received = asyncio.Queue(), asyncio.Queue(), asyncio.Queue()
        class Client:
            async def receive(self): return await outgoing.get()
            async def send_text(self, raw): await received.put(raw)
        class Upstream:
            async def recv(self): return await incoming.get()
            async def send(self, raw):
                assert raw == wire
                params = dict(json.loads(raw)['params'])
                params.pop('profile')
                sent.append(params)
                from hermes_constants import reset_hermes_home_override, set_hermes_home_override
                token = set_hermes_home_override(str(tmp_path))
                try:
                    receipt = await submitting.submit(ref, params)
                finally:
                    reset_hermes_home_override(token)
                await incoming.put(json.dumps({'jsonrpc': '2.0', 'id': 17 if proven else 99, 'result': receipt}))
        relay = asyncio.create_task(transport.relay_sockets(Client(), Upstream(), 'default', api.mobile, binding))
        try:
            if envelope:  # not a client's prompt: a messaging app's, or Hermes' own; its event is restored without that route
                admit_session_input(db, epoch=epoch, principal_id='synthetic-producer', session_id=sid, request_id=json.dumps(own) if own else 'synthetic',
                                    payload={'text': 'Synthetic text task', envelope: {'identity': json.dumps(own) if own else 'synthetic'}})
                restored = MessageEvent(text='Synthetic text task', source=live.source, message_id='synthetic', internal=True)
                monkeypatch.setattr(session_ingress, 'restore_native', lambda *args: restored)
                monkeypatch.setattr(session_automation, 'restore_local_automation', lambda *args: restored)
                async def still_open(*args): pass  # this chat was never closed, and has no creation receipt to look at
                monkeypatch.setattr(session_completion_notes, 'reopen_for_turn', still_open)
            else:
                await outgoing.put({'type': 'websocket.receive', 'text': wire})
                await asyncio.wait_for(received.get(), 5)
                assert len(sent) == 1
            if restarted:  # still waiting in the queue: the next Hermes takes it over
                epoch = authority.epoch = begin_runtime_epoch(db, instance_id='after-the-restart')
                recover_session_inputs(db, epoch=epoch)
                authority.instance_id = 'after-the-restart'
                runner.session_runtime_descriptor.update(instance_id=authority.instance_id, authority_epoch=epoch)
            claimed = claim_session_input(db, epoch=epoch, session_id=sid)
            assert claimed and (envelope or claimed['principal_id'] == api.native.execution_subject('owner','basic',subject()))
            authority.executing[sid] = claimed['generation']
            start = {'method': 'event', 'params': {'type': 'message.start', 'session_id': sid,
                     'admission_id': claimed['admission_id'], 'authority_epoch': epoch,
                     'execution_generation': claimed['generation'], 'payload': {}}}
            if not envelope and not restarted:
                await incoming.put(json.dumps(start))
                assert json.loads(await asyncio.wait_for(received.get(), 5)) == start
            if stale_generation:
                authority.executing[sid] += 1
            def emit():
                if draining:  # gateway.run_runtime.drain_gateway_runtime: the turns that run may finish
                    runner._draining = True
                    runner.session_runtime_descriptor.update(state='draining', capabilities=[])
                seen.append(api.native.current_principal('owner', 'basic', 'default', sid))
                agent = SimpleNamespace(session_id=transcript, model='synthetic')
                turn = {'completed': not failed, 'failed': failed, 'interrupted': interrupted,
                        'final_response': 'Synthetic task result'}
                values = dict(hook_names, result=turn,
                              agent=agent, logger=None, effective_task_id=None, turn_id=claimed['admission_id'],
                              completed=not failed, failed=failed, interrupted=interrupted,
                              _turn_exit_reason='error' if failed else exit_reason, _platform='local',
                              _invoke_hook_safely=lambda name, logger, **kwargs: entry.native_completion(**kwargs))
                eval(emitted_hook, values)
            async def handle(event):
                assert event.source.user_id == stamp and event.text == 'Synthetic text task'
                if asks:
                    if drive.publish:
                        live.event_stream.execution = {'authority_epoch': epoch, 'admission_id': claimed['admission_id'],
                                                       'execution_generation': claimed['generation']}
                    ask(asks, claimed)
                else:
                    if during_reply:
                        entry.native_reply_start(session_id=transcript, turn_id=claimed['admission_id'])
                        during_reply()
                    emit()
                    emit()  # A duplicate hook for this native turn must not duplicate the outbox row.
                execution_result.get()['terminal_result'] = {'completed': not failed, 'failed': failed,
                                                            'final_response': 'Synthetic task result'}
                return 'Synthetic task result'
            runner._handle_message = handle
            if execute:
                await execute_admission(authority, ref, claimed)
            elif asks:
                ask(asks, claimed)  # A real receipt and a viewer alone do not create executing-turn proof.
            else:
                emit()  # A real receipt and a viewer alone do not create executing-turn proof.
            result = authority.pending_results.get(claimed['admission_id'], {'result': {'completed': True}})
            settle_session_input(db, epoch=epoch, admission_id=claimed['admission_id'], generation=claimed['generation'],
                                 outcome='failed' if failed else 'completed', result=result)
            return claimed
        finally:
            relay.cancel()
            await asyncio.gather(relay, return_exceptions=True)
            authority.executing.pop(sid, None)
    drive.sid = sid
    drive.waits = waits
    drive.publish = False
    drive.store = native_handle(db)
    drive.entry = entry
    drive.home = tmp_path
    try:
        yield api, client, sessions, make_session, seen, drive
    finally:
        db.close()


def notice_rows(api):
    with api.mobile.connect() as conn:
        return [(row['id'], row['kind'], row['state'], row['principal'], row['conversation'], row['activity_key'])
                for row in conn.execute('SELECT * FROM notices ORDER BY seq')]


def test_hook_uuid_is_independent_of_the_canonical_notice_and_external_settlement(native_notice):
    api, _, _, _, _, drive = native_notice
    drive.publish = True
    asyncio.run(drive(asks='clarify'))
    row, = drive.projected
    assert (row['request_id'], row['conversation'], row['runtime'], row['principal']) == ('canonical-card', 'same-chat', 'same-chat', subject())
    deadline = time.monotonic() + 2
    while len(notice_rows(api)) < 2 and time.monotonic() < deadline: time.sleep(.01)
    assert [(r[1], r[2], r[5]) for r in notice_rows(api)] == [
        ('clarify', 'settled', row['id']), ('activity_end', 'pending', row['id'])]


@pytest.mark.parametrize('live_call', [False, True])  # the call screen cannot show it, so a question in the call's chat alerts too
@pytest.mark.parametrize('kind', ['clarify', 'approval'])
def test_a_question_or_approval_in_an_app_chat_alerts_the_phone_once_until_it_is_answered(native_notice, kind, live_call):
    api, client, sessions, make_session, seen, drive = native_notice
    asyncio.run(drive(asks=kind, live_call=live_call))
    waits = drive.waits
    # While Hermes waits: exactly one pending notice of that kind, bound to the chat's login. The dashboard's own pass keeps it.
    assert len(waits) == 2 and waits[0] == waits[1]
    (event, wait_kind, state, principal, conversation, ref), = waits[0]
    assert (wait_kind, state, principal, conversation) == (kind, 'pending', subject(), 'same-chat') and ref == event
    # Answered: the notice is settled and its activity ended, so the phone takes the alert down.
    rows = notice_rows(api)
    assert [(r[1], r[2], r[3], r[5]) for r in rows] == [(kind, 'settled', subject(), event), ('activity_end', 'pending', subject(), event)]
    # Only the chat's own login sees it; no request text is stored or served.
    detail = client.get('/api/plugins/beacon/mobile/notifications/events/' + event)
    assert detail.status_code == 200 and detail.json()['kind'] == kind and 'Synthetic question' not in detail.text
    assert {e['event_id'] for e in client.get('/api/plugins/beacon/mobile/notifications/events').json()['events']} == {r[0] for r in rows}
    sessions[0] = make_session('https://other.example')
    assert client.get('/api/plugins/beacon/mobile/notifications/events/' + event).status_code == 404
    assert client.get('/api/plugins/beacon/mobile/notifications/events').json()['events'] == []


@pytest.mark.parametrize('native_notice', ['unbound', 'inbox', 'compressed'], indirect=True)
@pytest.mark.parametrize('options,kind', [({'asks': 'clarify'}, 'clarify'), ({'asks': 'approval'}, 'approval'),
                                          ({}, 'completion'), ({'failed': True}, 'failure')])
def test_first_phone_reply_in_hermes_chat_alerts_only_its_login(native_notice, options, kind):
    api, client, sessions, make_session, _, drive = native_notice
    assert api.mobile.native_conversation('owner', 'basic', 'default', api.native.home_fingerprint(drive.home),
                                          drive.sid, subject()) is None
    drive.publish = kind == 'clarify'
    asyncio.run(drive(**options))
    notices = drive.waits[0] if 'asks' in options else notice_rows(api)
    assert [(notice[1], notice[3], notice[4]) for notice in notices] == [(kind, subject(), drive.sid)]
    notice, = notices
    url = '/api/plugins/beacon/mobile/notifications/events/' + notice[0]
    assert client.get(url).status_code == 200
    sessions[0] = make_session('https://other.example')
    assert client.get(url).status_code == 404
    assert api.mobile.native_conversation('owner', 'basic', 'default', api.native.home_fingerprint(drive.home),
                                          'compacted-tip', subject()) is None


@pytest.mark.parametrize('native_notice', ['unbound'], indirect=True)
@pytest.mark.parametrize('submit,proven', [({'attachments': 'staged-photo'}, True),
                                          ({'attachments': 'staged-photo'}, False),
                                          ({'goal_resume': 'synthetic-resume'}, True)])
def test_the_original_phone_photo_or_goal_submit_can_link_the_chat(native_notice, submit, proven):
    from gateway.session_cli_turn import submit_cli_turn_fields
    if 'goal_resume' in submit and not submit_cli_turn_fields(submit):
        pytest.skip('This Hermes cannot admit goal_resume')
    api, _, _, _, _, drive = native_notice
    claimed = asyncio.run(drive(submit=submit, proven=proven))
    if 'attachments' in submit:
        assert claimed['payload']['attachments_v1']['media_types'] == ['image/png']
    else:
        assert claimed['payload']['cli_turn_v1']['goal_resume'] == 'synthetic-resume'
    binding = api.mobile.native_conversation('owner', 'basic', 'default', api.native.home_fingerprint(drive.home),
                                             'same-chat', subject())
    assert bool(binding) is proven
    assert bool(api.mobile.remote_admission(claimed['admission_id'])) is proven


@pytest.mark.parametrize('native_notice', ['desktop'], indirect=True)
def test_a_turn_waiting_in_the_bot_chat_made_on_the_computer_alerts_the_phone(native_notice):
    """The chat the Desktop made is the host's own row, and Beacon's page adopts it: its wait still reaches this login."""
    api, client, sessions, make_session, seen, drive = native_notice
    asyncio.run(drive(asks='approval'))
    waits = drive.waits
    assert len(waits) == 2 and waits[0] == waits[1]
    (event, kind, state, principal, conversation, ref), = waits[0]
    assert (kind, state, principal, conversation) == ('approval', 'pending', subject(), 'same-chat') and ref == event
    # Answered: the same two rows the app's own chat gets, so the phone takes the alert down.
    assert [(r[1], r[2], r[3], r[5]) for r in notice_rows(api)] == [
        ('approval', 'settled', subject(), event), ('activity_end', 'pending', subject(), event)]


@pytest.mark.parametrize('native_notice', ['desktop'], indirect=True)
def test_another_login_is_never_told_that_the_computers_bot_chat_waits(native_notice, monkeypatch):
    """Beacon's record of that chat names one login: a wait it would send to any other is not sent.

    Hermes' own admission cannot name a second login (one host subject for every sign-in), so the login a running turn
    belongs to stands in here; the record, the ownership rule, the proof and the alert are the real ones.
    """
    api, client, sessions, make_session, seen, drive = native_notice
    other = subject('https://other.example')
    monkeypatch.setattr(api.native, 'current_principal', lambda *args, **kwargs: other)
    drive.entry.native_human_input(kind='approval', request_id='a' * 32, session_id='same-chat', prompt='Synthetic question?')
    assert notice_rows(api) == []
    with pytest.raises(LookupError):
        api.native.verify('owner', 'basic', 'default', 'same-chat', None, True, other)


@pytest.mark.parametrize('options', [{'foreign_binding': True}, {'execute': False}, {'proven': False}])
def test_a_wait_outside_a_proven_owner_turn_makes_no_notice(native_notice, options):
    api, _, _, _, _, drive = native_notice
    asyncio.run(drive(asks='clarify', **options))
    assert notice_rows(api) == [] and drive.waits == [[], []]


@pytest.mark.parametrize('failed,kind', [(False, 'completion'), (True, 'failure')])
def test_native_completed_input_creates_one_principal_bound_notice(native_notice, failed, kind):
    api, client, sessions, make_session, seen, drive = native_notice
    asyncio.run(drive(failed=failed))
    assert seen == [subject(), subject()]
    with api.mobile.connect() as conn:
        rows = [dict(row) for row in conn.execute('SELECT * FROM notices')]
    assert [(row['kind'], row['principal'], row['conversation']) for row in rows] == [(kind, subject(), 'same-chat')]
    # Real route filtering, not an invented transport event: only the original issuer sees this outbox row.
    event = rows[0]['id']
    assert client.get('/api/plugins/beacon/mobile/notifications/events/' + event).status_code == 200
    assert [row['event_id'] for row in client.get('/api/plugins/beacon/mobile/notifications/events').json()['events']] == [event]
    sessions[0] = make_session('https://other.example')
    assert client.get('/api/plugins/beacon/mobile/notifications/events/' + event).status_code == 404
    assert client.get('/api/plugins/beacon/mobile/notifications/events').json()['events'] == []


@pytest.mark.parametrize('options', [{'proven': False}, {'foreign_binding': True}, {'foreign_actor': True},
                                     {'execute': False}, {'stale_generation': True}, {'interrupted': True}, {'live_call': True}])
def test_native_notice_refuses_unproven_foreign_or_inapplicable_turns(native_notice, options):
    api, _, _, _, seen, drive = native_notice
    asyncio.run(drive(**options))
    if options.keys() & {'proven', 'foreign_binding', 'execute', 'stale_generation'}:
        assert seen and all(value is None for value in seen)
    with api.mobile.connect() as conn:
        assert conn.execute('SELECT COUNT(*) FROM notices').fetchone()[0] == 0


def _saved_under_its_login(api):
    """A chat made in the app: Beacon knows the one login it is saved under."""
    api.mobile.bind_native_conversation({'home': api.native.profile_fingerprint('default'), 'profile': 'default', 'session': 'same-chat', 'owner': 'owner',
        'provider': 'basic', 'principal': subject(), 'execution': api.native.execution_subject('owner', 'basic', subject()), 'kind': 'canonical',
        'request': 'synthetic-create', 'runtime': ''})


@pytest.mark.parametrize('turn,alerts', [
    pytest.param({'proven': False}, 0, id='typed at the PC'),
    pytest.param({'proven': False, 'draining': True}, 0, id='typed at the PC, finished while Hermes shuts down'),
    pytest.param({'envelope': 'native_text_v1'}, 0, id='Telegram'),
    pytest.param({'envelope': 'local_automation_v1', 'execute': False}, 0, id='a schedule, which Hermes runs beside its queue'),
    pytest.param({'draining': True}, 1, id='sent from the phone, finished while Hermes shuts down'),
    pytest.param({'draining': True, 'failed': True}, 1, id='sent from the phone, failed while Hermes shuts down'),
    pytest.param({'restarted': True}, 1, id='sent from the phone, still waiting at the restart'),
    pytest.param({'draining': True, 'interrupted': True}, 0, id='sent from the phone, cut off by the restart'),
    pytest.param({'envelope': 'local_automation_v1'}, 1, id='Hermes goes on by itself'),
    pytest.param({'envelope': 'local_automation_v1', 'draining': True}, 1, id='Hermes goes on by itself while it shuts down'),
    pytest.param({'envelope': 'local_automation_v1', 'stale_generation': True}, 0, id='a turn Hermes gave up on'),
])
def test_a_reply_in_an_app_chat_alerts_the_phone_unless_it_was_typed_elsewhere(native_notice, turn, alerts):
    """467: Hermes names a login for a phone's turn alone, and none any more once it shuts down."""
    api, client, _, _, seen, drive = native_notice
    _saved_under_its_login(api)
    asyncio.run(drive(**turn))
    assert set(seen) == {subject() if 'restarted' in turn else None}, 'what a tool may do is decided as before'
    rows = notice_rows(api)
    assert [(row[1], row[3], row[4]) for row in rows] == [('failure' if turn.get('failed') else 'completion', subject(), 'same-chat')] * alerts
    assert [event['event_id'] for event in client.get('/api/plugins/beacon/mobile/notifications/events').json()['events']] == [row[0] for row in rows]


GOAL_STEP = ['goal-continuation', 'test-route', 'one-step']


def _made_at_the_pc(tmp_path):
    with sqlite3.connect(tmp_path / 'state.db') as conn:
        assert conn.execute("UPDATE sessions SET user_id='basic:owner' WHERE id='same-chat'").rowcount == 1


@pytest.mark.parametrize('at_the_pc', [False, True], ids=['app chat', 'PC chat'])
@pytest.mark.parametrize('turn,kinds', [
    pytest.param({'own': GOAL_STEP}, [], id='a step of a goal'),
    pytest.param({'own': GOAL_STEP, 'failed': True}, ['failure'], id='a step that failed: Hermes leaves the goal there'),
    pytest.param({'own': GOAL_STEP, 'exit_reason': 'notification_no_reply'}, ['failure'], id='a step with an empty answer: Hermes leaves the goal there'),
    pytest.param({'own': ['heartbeat', 'synthetic-job', '7']}, [], id='a running job, still alive'),
    pytest.param({'own': ['heartbeat', 'synthetic-job', '7'], 'failed': True}, [], id='a running job, still alive, no model'),
    pytest.param({'own': ['completion', 'synthetic-job', 1.5], 'exit_reason': 'notification_no_reply'}, [], id='a job ended, nothing to add'),
    pytest.param({'own': ['completion', 'synthetic-job', 1.5]}, ['completion'], id='a job ended'),
    pytest.param({'own': ['heartbeat', 'same-chat', 1.5, 3]}, ['completion'], id='the /heartbeat the owner set'),
])
def test_a_turn_hermes_started_alerts_only_when_there_is_something_to_read(native_notice, tmp_path, turn, kinds, at_the_pc):
    api, _, _, _, _, drive = native_notice
    if at_the_pc: _made_at_the_pc(tmp_path)
    else: _saved_under_its_login(api)
    asyncio.run(drive(**turn))
    assert [(row[1], row[3]) for row in notice_rows(api)] == [(kind, '' if at_the_pc else subject()) for kind in kinds]


TYPED = {'role': 'user', 'content': 'Synthetic question?'}
STEER = {'role': 'user', 'content': '[OUT-OF-BAND USER MESSAGE] Synthetic question?', 'display_kind': 'steer'}
WAKE = {'role': 'user', 'content': 'Synthetic wake', 'display_kind': 'internal_notification'}  # how Hermes saves what it starts a turn with
REPLY = {'role': 'assistant', 'content': 'Synthetic reply'}
COMPACTED = 'Hermes compacts the chat'


def _write(store, rows):
    from agent.message_metadata import mark_inflight_restatement
    from persistence.conversation.messages import NewMessage
    from session_rules.turns import TODO_INJECTION_HEADER, _INFLIGHT_TASK_REPLAY_HEADER
    for row in rows:
        if row != COMPACTED:
            store.messages.append('same-chat', NewMessage.from_live(row))
            continue
        # The newest request a person typed is put back at the end, then the to-do list, both as typed rows.
        saved = [row.as_wire_row() for row in store.messages.read_transcript('same-chat')]
        request = next(row for row in reversed(saved) if row['role'] == 'user' and row.get('display_kind') != WAKE['display_kind'])
        request = {key: request[key] for key in ('role', 'content', 'display_kind', 'message_uid')}
        request['content'] = _INFLIGHT_TASK_REPLAY_HEADER + '\n' + request['content']
        mark_inflight_restatement(request)
        store.messages.compact('same-chat', [NewMessage.from_live(row) for row in (
            request, {'role': 'user', 'content': TODO_INJECTION_HEADER + '\n- [ ] Synthetic task'})])


@pytest.mark.parametrize('at_the_pc', [False, True], ids=['app chat', 'PC chat'])
@pytest.mark.parametrize('own', [GOAL_STEP, ['heartbeat', 'synthetic-job', '7']], ids=['goal step', 'sign of life'])
@pytest.mark.parametrize('rows,alerts', [
    pytest.param([WAKE, REPLY, STEER, REPLY], 1, id='typed into the turn'),
    pytest.param([WAKE, REPLY, TYPED, REPLY], 1, id='typed at its end, so answered right after it'),
    pytest.param([WAKE, STEER, COMPACTED, REPLY], 1, id='typed into the turn before a compaction'),
    pytest.param([TYPED, REPLY, WAKE, REPLY], 0, id='typed before the turn'),
    pytest.param([TYPED, REPLY, WAKE, COMPACTED, REPLY], 0, id='typed before the turn, with a compaction in it'),
])
def test_words_typed_while_hermes_works_by_itself_alert_when_they_are_answered(native_notice, tmp_path, own, rows, alerts, at_the_pc):
    api, _, _, _, _, drive = native_notice
    if at_the_pc: _made_at_the_pc(tmp_path)
    else: _saved_under_its_login(api)
    _write(drive.store, rows)
    asyncio.run(drive(own=own))
    assert [(row[1], row[3]) for row in notice_rows(api)] == [('completion', '' if at_the_pc else subject())] * alerts


def test_a_hermes_without_its_check_for_typed_words_keeps_the_steps_silent(native_notice, monkeypatch):
    from session_rules import turns
    api, _, _, _, _, drive = native_notice
    _saved_under_its_login(api)
    _write(drive.store, [WAKE, STEER, REPLY])
    monkeypatch.delattr(turns, 'user_originated_turn_view')
    asyncio.run(drive(own=GOAL_STEP))
    assert notice_rows(api) == []


@pytest.fixture
def goal(native_notice, monkeypatch):
    """Hermes' own goal in the test chat, after the reply the owner typed for. Only the judge's model call is replaced."""
    from hermes_cli import goals
    observer = sys.modules['beacon_observers']
    monkeypatch.setattr(observer, 'GOAL_SETTLE_SECONDS', 5, raising=False)
    monkeypatch.setattr(observer, 'GOAL_SETTLE_POLL_SECONDS', 0.01, raising=False)
    of_the_turn = ContextVar('of_the_turn', default=False)
    of_the_turn.set(True)  # Hermes keeps a turn's profile in its context, and a new thread starts without one
    # 1.1.0 moved the manager into hermes_cli/goals/; its module reads these two as its own globals,
    # so patch where the manager lives rather than the package that only re-exports it.
    goals_code = sys.modules[goals.GoalManager.__module__]
    monkeypatch.setattr(goals_code, '_get_session_db', lambda: native_notice[-1].store if of_the_turn.get() else None)
    says = {}
    monkeypatch.setattr(goals_code, 'judge_goal', lambda *args, **kwargs: (
        says['verdict'], 'Synthetic reason', False, {'seconds': 60} if says['verdict'] == 'wait' else None, says.get('unreachable', False)))
    def judge(verdict, **more):
        says.clear()
        says.update(more, verdict=verdict)
        hermes = goals.GoalManager('same-chat')
        for name in ('max_turns', 'consecutive_transport_failures'):
            if name in more: setattr(hermes.state, name, more[name])
        return hermes.evaluate_after_turn('Synthetic reply')
    goals.GoalManager('same-chat').set('Synthetic goal')
    judge('continue')
    return SimpleNamespace(judge=judge, hermes=lambda: goals.GoalManager('same-chat'))


def _still_waiting(seconds):
    """The steps whose verdict is still awaited after [seconds]."""
    deadline = time.monotonic() + seconds
    while True:
        waiting = [thread for thread in threading.enumerate() if thread.name == 'beacon-goal-end']
        if not waiting or time.monotonic() >= deadline: return len(waiting)
        time.sleep(0.01)


@pytest.mark.parametrize('at_the_pc', [False, True], ids=['app chat', 'PC chat'])
@pytest.mark.parametrize('end,status,alerts', [
    pytest.param(lambda goal: goal.judge('done'), 'done', 1, id='reached'),
    pytest.param(lambda goal: goal.judge('blocked'), 'paused', 1, id='judged impossible'),
    pytest.param(lambda goal: goal.judge('continue', max_turns=2), 'paused', 1, id='all turns used'),
    pytest.param(lambda goal: goal.judge('continue', unreachable=True, consecutive_transport_failures=4), 'paused', 1, id='no judge to reach'),
    pytest.param(lambda goal: goal.hermes().pause(), 'paused', 0, id='paused by the owner'),
    pytest.param(lambda goal: goal.hermes().pause('user-interrupted (Ctrl+C)'), 'paused', 0, id='stopped by the owner'),
    pytest.param(lambda goal: goal.hermes().pause('Interrupted by user. Use /goal resume to continue.'),
                 'paused', 0, id='interrupted from another surface'),
    pytest.param(lambda goal: goal.hermes().clear(), 'cleared', 0, id='cleared by the owner'),
])
def test_a_goal_alerts_once_when_it_ends_unless_the_owner_ended_it(native_notice, tmp_path, goal, end, status, alerts, at_the_pc):
    """504: its steps are silent, so its last reply comes as any finished reply does."""
    api, _, _, _, _, drive = native_notice
    if at_the_pc: _made_at_the_pc(tmp_path)
    else: _saved_under_its_login(api)
    step = asyncio.run(drive(own=GOAL_STEP))
    assert notice_rows(api) == [], 'Hermes has not judged this step yet'
    end(goal)
    assert goal.hermes().state.status == status and _still_waiting(5) == 0
    asyncio.run(drive(own=[*GOAL_STEP[:2], 'the same step again after a restart']))
    assert _still_waiting(5) == 0
    with api.mobile.connect() as conn:
        rows = conn.execute('SELECT kind,reason,activity_key,principal,conversation FROM notices').fetchall()
        turns = [key for key, in conn.execute("SELECT key FROM meta WHERE key LIKE 'completion:%'")]
    assert [tuple(row) for row in rows] == [('completion', '', '', '' if at_the_pc else subject(), 'same-chat')] * alerts
    assert [turn.endswith(':' + step['admission_id']) for turn in turns] == [True] * alerts


def test_a_goal_that_goes_on_or_waits_stays_silent_until_its_last_step(native_notice, goal):
    api, _, _, _, _, drive = native_notice
    _saved_under_its_login(api)
    for index, verdict in enumerate(['continue', 'wait', 'done']):
        asyncio.run(drive(own=[*GOAL_STEP[:2], f'step-{index}']))
        goal.hermes().stop_waiting()
        assert goal.judge(verdict)['verdict'] == verdict
        waiting = _still_waiting(0.2 if verdict != 'done' else 5)
        assert len(notice_rows(api)) == (verdict == 'done')
        assert waiting == (0 if verdict == 'done' else 2), 'this step alone, which the test hook reports twice'
    goal.hermes().set('Another synthetic goal')
    assert goal.judge('done')['verdict'] == 'done' and _still_waiting(0.1) == 0 and len(notice_rows(api)) == 1


@pytest.mark.parametrize('verdict', ['done', 'blocked'])
def test_the_reply_to_the_words_that_set_a_goal_waits_for_the_verdict_too(native_notice, goal, verdict):
    api, _, _, _, _, drive = native_notice
    _saved_under_its_login(api)
    goal.hermes().set('Another synthetic goal')
    asyncio.run(drive())
    assert notice_rows(api) == [], 'the goal goes on, so nothing is ready yet'
    goal.judge(verdict)
    assert _still_waiting(5) == 0 and [row[1] for row in notice_rows(api)] == ['completion']


def test_an_ordinary_reply_started_before_a_goal_alerts_at_once(native_notice, goal):
    api, _, _, _, _, drive = native_notice
    _saved_under_its_login(api)
    asyncio.run(drive(during_reply=lambda: goal.hermes().set('Synthetic goal created during this reply')))
    assert [row[1] for row in notice_rows(api)] == ['completion']


def test_an_ordinary_reply_after_a_goal_has_ended_alerts_at_once(native_notice, goal):
    api, _, _, _, _, drive = native_notice
    _saved_under_its_login(api)
    goal.hermes().set('Another synthetic goal')
    goal.judge('done')
    asyncio.run(drive())
    assert [row[1] for row in notice_rows(api)] == ['completion'] and _still_waiting(0) == 0


def test_a_goal_set_anew_ends_the_wait_for_the_old_one(native_notice, goal):
    api, _, _, _, _, drive = native_notice
    _saved_under_its_login(api)
    goal.hermes().set('Synthetic goal first round')
    asyncio.run(drive(own=GOAL_STEP))
    goal.hermes().set('Synthetic goal first round')  # same text and counter, different persisted identity
    asyncio.run(drive(own=[*GOAL_STEP[:2], 'new round']))
    assert goal.judge('done')['verdict'] == 'done'
    assert _still_waiting(2) == 0 and [row[1] for row in notice_rows(api)] == ['completion']


def test_words_answered_right_after_the_goals_last_step_alert_at_once_and_the_end_alerts_by_itself(native_notice, goal):
    api, _, _, _, _, drive = native_notice
    _saved_under_its_login(api)
    _write(drive.store, [WAKE, REPLY])
    asyncio.run(drive(own=GOAL_STEP))
    _write(drive.store, [TYPED, REPLY])
    asyncio.run(drive(own=[*GOAL_STEP[:2], 'the same step, its next turn']))  # Hermes judges the goal after both
    assert len(notice_rows(api)) == 1
    goal.judge('done')
    assert _still_waiting(5) == 0 and [row[1] for row in notice_rows(api)] == ['completion'] * 2
