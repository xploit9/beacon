"""The Bots page opening a Bot Chat that was made on the Computer.

A tap on a bot posts ``/mobile/bot-mode/chat``; the plugin finds the exact title "Bot Chat" through Hermes' own
``session.list`` and then must prove the row is this login's. A chat the Desktop made is stamped with the machine
owner's own subject (``sid:<host>``) and Beacon holds no record of it, so the page answered 409 "This Bot Chat can't
be opened right now." with a Retry that never helped, while Hermes itself listed and resumed that chat for the same
login. Hermes' own answer now decides: the row it names for this login under the exact title is this login's.
"""
import asyncio
import importlib.util
import json
import sqlite3
from pathlib import Path
from types import SimpleNamespace

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient
from tui_gateway.session_transports import _transport_auth_user_id

from test_mobile import harness  # noqa: F401  (fixture used by `bound`)
from test_native_owner_compat import bound  # noqa: F401

spec = importlib.util.spec_from_file_location('bot_chat_desktop_test', Path(__file__).parents[1] / 'bot_mode_api.py')
api = importlib.util.module_from_spec(spec)
spec.loader.exec_module(api)

LOGIN = SimpleNamespace(user_id='owner', provider='basic', issuer='https://one.synthetic')
# A login Hermes does not treat as the machine owner: every bundled sign-in is the owner's own subject.
SOMEONE_ELSE = SimpleNamespace(user_id='owner', provider='password', issuer='https://two.synthetic')
STORED_TURNS = ['Synthetic turn 0', 'Synthetic turn 1', 'Synthetic turn 2', 'Synthetic turn 3']


@pytest.fixture
def desktop(bound):
    """A Bot Chat made on the Computer: Hermes' own Desktop creation, hidden, used, and orphaned by the socket."""
    b = bound
    import gateway.run as gateway_run
    from gateway.config import GatewayConfig
    from gateway.session import SessionStore
    from gateway.session_controls import AuthorityConnection
    from gateway.session_local import stage_local_session
    from gateway.session_policy import LocalSessionPolicy
    from store_fixtures import begin_runtime_epoch, commit_local_session, session_authority
    # Trusted policies bypass model resolution; keep importing the turn runner out of this contract.
    b.monkeypatch.setattr(gateway_run, '_resolve_gateway_model',
                          lambda config: pytest.fail('Creation unexpectedly resolved a model'))
    # Hermes' own store resolves its persistence from the home it serves.
    b.monkeypatch.setenv('HERMES_HOME', str(b.home))
    store = SessionStore(b.home, GatewayConfig())
    epoch = begin_runtime_epoch(b.db, instance_id='synthetic-instance')
    runner = SimpleNamespace(config=SimpleNamespace(multiplex_profiles=False), _draining=False,
        session_store=store, adapters={}, _cached_agent_for=lambda route: SimpleNamespace(interrupted=False),
        session_runtime_descriptor={'state': 'ready', 'instance_id': 'synthetic-instance', 'authority_epoch': epoch})
    authority = session_authority(runner, profile_id=str(b.home), instance_id='synthetic-instance', db=b.db, epoch=epoch)
    runner.session_authority = authority
    runner._adapter_for_source = lambda source: runner.adapters.get(getattr(source, 'platform', source))
    identity = b.native.login_identity('owner', 'basic', b.login)
    connection = AuthorityConnection(authority, SimpleNamespace(auth_identity=identity), identity, operator=True)
    policy = LocalSessionPolicy(source='gui', platform='desktop', cwd=str(b.home), model='gpt-6-luna',
        toolsets=(), config_json='{}', request_json='{}', terminal_json=json.dumps({'TERMINAL_CWD': str(b.home)}))
    staged = stage_local_session(authority, connection.actor, {'request_id': 'desktop-bot-chat'}, trusted_policy=policy)
    stored = commit_local_session(b.db, epoch=epoch, receipt=staged)['session_id']
    b.db.set_session_title(stored, 'Bot Chat')
    for index, text in enumerate(STORED_TURNS):
        b.db.append_message(stored, 'user' if index % 2 == 0 else 'assistant', text)
    b.db._execute_write(lambda conn: conn.execute('UPDATE sessions SET hidden=1 WHERE id=?', (stored,)))
    b.db.end_session(stored, 'ws_orphan_reap')
    return SimpleNamespace(authority=authority, identity=identity, stored=stored)


def ask(authority, identity, method, **params):
    """Hermes' own answer to a connection of *identity*: the real handler, never a stand-in."""
    from gateway.session_controls import AuthorityConnection
    connection = AuthorityConnection(authority, SimpleNamespace(auth_identity=identity), identity, operator=True)
    frame = {'jsonrpc': '2.0', 'id': 'ask', 'method': method, 'params': {'profile': 'default', **params}}
    return asyncio.run(connection.dispatch(frame))


def serve(b, authority, session=LOGIN):
    """The plugin's own route over a SessionDB; only the native dispatcher is replaced, and `session.list` is Hermes'."""
    from gateway.session_controls import AuthorityConnection
    calls = []
    b.server._transport_auth_user_id = _transport_auth_user_id
    b.server._session_transport_contains = lambda record, transport: record.get('transport') is transport

    def dispatch(frame, transport):
        method = frame['method']
        calls.append(method)
        if method == 'session.list':
            # As the plugin's own login: the answer the real server would give that identity.
            return asyncio.run(AuthorityConnection(authority, transport, transport.auth_identity).dispatch(frame))
        if method == 'profiles.list':
            return {'id': frame['id'], 'result': {'profiles': [{'name': 'default', 'display_name': 'Personal',
                                                                 'ui_meta': {'hermes-bots': {'title': 'Personal'}}}]}}
        raise AssertionError('unexpected native call ' + method)

    b.server.dispatch = dispatch
    app = FastAPI()

    @app.middleware('http')
    async def login(request, call_next):
        request.state.session = session
        return await call_next(request)

    def identity(request, profile=None):
        return session.user_id, session.provider, profile or 'default', {'profiles': ['default']}

    async def body(request, limit): return await request.json()
    app.include_router(api.build_router(identity, body, b.native, b.api.voice_principal))
    return TestClient(app), calls


def recorded_login(b, stored):
    return b.api.mobile.native_conversation('owner', 'basic', 'default', b.native.home_fingerprint(b.home), stored, b.login)


def test_hermes_itself_lists_and_opens_the_bot_chat_the_computer_made(desktop):
    listed = ask(desktop.authority, desktop.identity, 'session.list', title='Bot Chat', include_hidden=True, limit=200)
    (row,) = listed['result']['sessions']
    assert (row['id'], row['resolved_id'], row['title'], row['root_title']) == (
        desktop.stored, desktop.stored, 'Bot Chat', 'Bot Chat')
    assert row['message_count'] == len(STORED_TURNS) and row['source'] == 'gui'
    opened = ask(desktop.authority, desktop.identity, 'session.resume', title='Bot Chat')
    assert opened['result']['stored_session_id'] == desktop.stored
    assert [message['content'] for message in opened['result']['messages']] == STORED_TURNS


def test_bots_page_opens_the_bot_chat_the_computer_made(desktop, bound):
    b = bound
    client, calls = serve(b, desktop.authority)
    reply = client.post('/mobile/bot-mode/chat', json={'bot': 'default'})
    assert reply.status_code == 200, reply.text
    assert reply.json() == {'profile': 'default', 'stored_session_id': desktop.stored, 'title': 'Bot Chat'}
    # The row is this login's from now on, and the next tap opens it without asking Hermes to make one.
    assert recorded_login(b, desktop.stored)['principal'] == b.login
    again = client.post('/mobile/bot-mode/chat', json={'bot': 'default'})
    assert again.status_code == 200 and again.json()['stored_session_id'] == desktop.stored
    assert 'session.create' not in calls


def test_another_login_never_gets_that_bot_chat(desktop, bound):
    b = bound
    client, calls = serve(b, desktop.authority, session=SOMEONE_ELSE)
    assert client.post('/mobile/bot-mode/chat', json={'bot': 'default'}).status_code == 409
    assert 'session.list' in calls and 'session.create' not in calls
    assert recorded_login(b, desktop.stored) is None
    # Hermes itself confirms no other principal's titles: that login gets nothing for the exact title.
    identity = {'provider': SOMEONE_ELSE.provider, 'issuer': SOMEONE_ELSE.issuer, 'user_id': SOMEONE_ELSE.user_id}
    refused = ask(desktop.authority, identity, 'session.list', title='Bot Chat', include_hidden=True)
    assert 'sessions' not in refused


def test_an_adoption_recorded_as_legacy_heals_at_the_next_open(desktop, bound):
    """1.2.10 adopted this chat, while empty, as a runtime-less legacy one: no phone is ever told its waits."""
    b = bound
    stored = desktop.stored
    assert b.native.bind_conversation(b.api.mobile, 'owner', 'basic', 'default', stored, b.login, b.execution,
                                      'legacy', 'adopt:' + stored)
    assert recorded_login(b, stored)['kind'] == 'legacy'
    client, calls = serve(b, desktop.authority)
    assert client.post('/mobile/bot-mode/chat', json={'bot': 'default'}).status_code == 200
    assert recorded_login(b, stored)['kind'] == 'canonical'
    assert 'session.create' not in calls


def test_a_store_held_by_another_writer_does_not_close_a_recorded_bot_chat(desktop, bound):
    b = bound
    client, _calls = serve(b, desktop.authority)
    assert client.post('/mobile/bot-mode/chat', json={'bot': 'default'}).status_code == 200
    def held(*_args): raise sqlite3.OperationalError('database is locked')
    b.monkeypatch.setattr(b.native, 'adopt_host_stamped', held)
    assert client.post('/mobile/bot-mode/chat', json={'bot': 'default'}).status_code == 200
