import asyncio
import contextlib
import logging
import re
import socket as ip_socket
import sys
import threading
import time
from types import SimpleNamespace

import pytest
import uvicorn
from fastapi import FastAPI, Request, WebSocket
from fastapi.testclient import TestClient
from fastapi.responses import JSONResponse
from starlette.websockets import WebSocketDisconnect

from test_mobile import harness  # noqa: F401  (the fixture)

PREFIX = '/api/plugins/beacon'
SUBPROTOCOL = 'beacon-host-terminal-v1'
TICKET_PATH = PREFIX + '/mobile/host-terminal/ticket'
SOCKET_PATH = PREFIX + '/host-terminal/ws'
UNSUPPORTED = 'Webapp host-terminal tickets are unavailable on this surface'
OPENING_META = '\x00HERMES_TERMINAL_META:{"terminalId":"' + 'A' * 43 + '","reconnected":false}'


@pytest.fixture
def relay(harness, upstream, monkeypatch):  # noqa: F811
    from hermes_cli.dashboard_auth.base import Session

    api, _, cfg, tmp, _ = harness
    cfg['profiles'] = ['default', 'other']
    module = sys.modules['beacon_host_terminal_api']

    def session_for(seconds, owner='owner', provider='basic'):
        return Session(user_id=owner, provider=provider, issuer='', email='', display_name='', org_id='',
                       expires_at=int(time.time()) + seconds, access_token='synthetic-native-access', refresh_token='')

    current = {'session': session_for(600)}

    def client_for():
        app = FastAPI()
        app.state.auth_required = True

        @app.middleware('http')
        async def authenticated(request, call_next):
            request.state.session = current['session']
            return await call_next(request)

        app.include_router(module.build_router(api.mobile, api.dashboard_identity, api.enforce_request_policy,
                                               api._native_profile_names, api._check_device_request, api.body), prefix=PREFIX)
        return TestClient(app)

    client = client_for()
    device = api.mobile.link_device('owner', 'basic', 'Synthetic terminal phone')['device_id']
    other_device = api.mobile.link_device('owner', 'basic', 'Other synthetic phone')['device_id']
    client.headers['x-beacon-device-id'] = device
    ct = sys.modules['beacon_canonical_transport']
    homes = []

    def native_policy(profile):
        home = tmp / ('profile-' + profile)
        homes.append(('policy', profile, home))
        return home

    def discover(home):
        homes.append(('discover', home))
        return SimpleNamespace(api_origin=f'http://127.0.0.1:{upstream.port}')

    monkeypatch.setattr(ct, 'native_policy', native_policy)
    monkeypatch.setattr(ct, 'discover', discover)
    return SimpleNamespace(api=api, module=module, cfg=cfg, tmp=tmp, current=current, session_for=session_for,
                           client_for=client_for, client=client, device=device, other_device=other_device,
                           upstream=upstream, homes=homes)


@pytest.fixture
def upstream():
    state = SimpleNamespace(mints=[], dials=[], received=[], disconnects=[], port=None,
                            frames=[], expect_frames=0, close_code=1000, close_reason='',
                            mint_status=200, mint_detail='', exchange_status=200, exchange_detail='Unauthorized',
                            exchanges=[])
    app = FastAPI()

    @app.post('/api/plugins/beacon/mobile/canonical-admission')
    async def exchange(request: Request):
        state.exchanges.append({'path': request.url.path, 'query': dict(request.query_params),
                                'authorization': request.headers.get('authorization')})
        if state.exchange_status != 200:
            return JSONResponse({'detail': state.exchange_detail}, status_code=state.exchange_status)
        return {}

    @app.post('/api/webapp/socket-ticket')
    async def mint(request: Request):
        number = len(state.mints) + 1
        ticket = f'synthetic-upstream-ticket-{number:04d}'
        state.mints.append({'ticket': ticket, 'path': request.url.path, 'query': dict(request.query_params),
                            'authorization': request.headers.get('authorization')})
        if state.mint_status != 200:
            return JSONResponse({'detail': state.mint_detail}, status_code=state.mint_status)
        return {'ticket': ticket, 'ttl_seconds': 30}

    @app.websocket('/api/host-terminal')
    async def dial(socket: WebSocket):
        ticket = socket.query_params.get('ticket', '')
        state.dials.append({'path': socket.url.path, 'query': dict(socket.query_params),
                            'authorization': socket.headers.get('authorization'),
                            'subprotocol': socket.headers.get('sec-websocket-protocol')})
        await socket.accept()
        if hasattr(state, 'terminal'):
            await state.terminal(socket)
            return
        for kind, data in state.frames:
            if kind == 'text':
                await socket.send_text(data)
            else:
                await socket.send_bytes(data)
        for _ in range(state.expect_frames):
            message = await asyncio.wait_for(socket.receive(), 5)
            if message['type'] == 'websocket.disconnect':
                state.disconnects.append((message.get('code'), message.get('reason') or ''))
                break
            if message.get('text') is not None:
                state.received.append(('text', message['text']))
            elif message.get('bytes') is not None:
                state.received.append(('bytes', message['bytes']))
        with contextlib.suppress(RuntimeError, OSError):
            await socket.close(code=state.close_code, reason=state.close_reason)

    server = uvicorn.Server(uvicorn.Config(app, host='127.0.0.1', port=0, log_level='critical',
                                           access_log=False, lifespan='off', ws='websockets-sansio'))
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    deadline = time.monotonic() + 10
    while not server.started and time.monotonic() < deadline:
        time.sleep(0.01)
    if not server.started:
        server.should_exit = True
        thread.join(10)
        raise RuntimeError('synthetic Webapp did not start')
    state.port = server.servers[0].sockets[0].getsockname()[1]
    try:
        yield state
    finally:
        server.should_exit = True
        thread.join(10)
        assert not thread.is_alive()


def phone_socket(relay, body, client=None):
    client = relay.client if client is None else client
    return client.websocket_connect(SOCKET_PATH, subprotocols=protocols(body['ticket']),
                                    headers={'x-beacon-device-id': relay.device})


def close_message(socket):
    while True:
        message = socket.receive()
        if message['type'] == 'websocket.close':
            return message


def issue(relay, payload=None, profile='default', device=None):
    device = relay.device if device is None else device
    return relay.client.post(TICKET_PATH + '?beacon_profile=' + profile, json={} if payload is None else payload,
                             headers={'x-beacon-device-id': device})


def issued(relay, payload=None, profile='default'):
    response = issue(relay, payload, profile=profile)
    assert response.status_code == 200, response.text
    return response.json()


def test_plugin_api_mounts_the_host_terminal_routes(harness):  # noqa: F811
    *_, app = harness
    paths = {getattr(route, 'path', '') for route in app.routes}
    assert TICKET_PATH in paths
    assert SOCKET_PATH in paths


def test_ticket_response_is_the_phone_contract_without_an_upstream_credential(relay):
    response = issue(relay)
    assert response.status_code == 200, response.text
    body = response.json()
    assert set(body) == {'ticket', 'hermes_ticket', 'path', 'subprotocol', 'expires_in', 'profile'}
    assert re.fullmatch(r'[A-Za-z0-9_-]{20,256}', body['ticket'])
    assert body['path'] == SOCKET_PATH
    assert body['subprotocol'] == SUBPROTOCOL
    assert body['profile'] == 'default'
    assert 0 < body['expires_in'] <= 30
    assert response.headers['cache-control'] == 'no-store'
    assert 'http://' not in response.text and 'ws://' not in response.text and 'Bearer ' not in response.text
    assert len(relay.upstream.mints) == 1
    mint = relay.upstream.mints[0]
    assert mint['path'] == '/api/webapp/socket-ticket'
    assert mint['query'] == {'socket': 'host-terminal'}
    assert mint['authorization'] == 'Bearer synthetic-native-access'
    assert mint['ticket'] not in response.text
    assert 'synthetic-native-access' not in response.text


def test_ticket_requires_the_owner_a_valid_profile_and_a_linked_device(relay):
    relay.current['session'] = relay.session_for(600, owner='admin')
    assert issue(relay).status_code == 403
    relay.current['session'] = relay.session_for(600)
    relay.homes.clear()
    assert issue(relay, profile='other').status_code == 200
    assert relay.homes == [
        ('policy', 'other', relay.tmp / 'profile-other'),
        ('discover', relay.tmp / 'profile-other'),
    ]
    downstream = relay.upstream.dials
    with phone_socket(relay, issued(relay, profile='other')) as phone:
        assert phone.accepted_subprotocol == SUBPROTOCOL
    assert downstream[-1]['query']['profile'] == 'other'
    assert issue(relay, profile='missing').status_code == 403
    assert relay.client.post(TICKET_PATH, json={}).status_code == 403
    assert issue(relay, device='').status_code == 403
    assert issue(relay, device='a' * 32).status_code == 403
    assert issue(relay, device=relay.other_device).status_code == 200
    relay.api.mobile.remove_device('owner', relay.other_device)
    assert issue(relay, device=relay.other_device).status_code == 403


@pytest.mark.parametrize('host, status', [
    ('100.101.102.103:9119', 200), ('[fd7a:115c:a1e0::1]:9119', 200), ('127.0.0.1:9119', 200), ('192.168.1.20', 200),
    ('desktop:9119', 200), ('desktop.tail1234.ts.net', 200), ('Desktop.Tail1234.ts.net.:443', 200),
    ('hermes.example.com', 403), ('hermes.example.com.', 403), ('8.8.8.8:9119', 403), ('[2606:4700::1111]', 403),
    ('desktop.tail1234.ts.net.example.com', 403),
])
def test_ticket_is_never_given_out_under_a_public_name(relay, host, status):
    relay.client.headers.update({'host': host, 'tailscale-user-login': 'owner@example.com'})
    response = issue(relay)
    assert response.status_code == status
    if status == 403:
        assert response.json()['detail'] == 'Use Tailscale or your home network.'


@pytest.mark.parametrize('payload', [
    {'cols': 1}, {'cols': 2001}, {'cols': True}, {'cols': 80.0},
    {'rows': 1}, {'rows': 1001}, {'rows': False}, {'rows': 24.0},
    {'attach': 'A' * 42}, {'attach': 'A' * 44}, {'attach': 123},
    {'action': 'close'}, {'action': 'open', 'attach': 'A' * 43},
    {'action': 'close', 'attach': 'A' * 43, 'extra': True}, {'unknown': True},
])
def test_ticket_rejects_invalid_dimensions_attach_and_action(relay, payload):
    assert issue(relay, payload).status_code == 400


def test_ticket_accepts_boundaries_and_close_with_attach(relay):
    assert issue(relay, {'cols': 2, 'rows': 2}).status_code == 200
    assert issue(relay, {'cols': 2000, 'rows': 1000, 'attach': 'A' * 43}).status_code == 200
    assert issue(relay, {'attach': 'B' * 43, 'action': 'close'}).status_code == 200


def protocols(ticket):
    return [SUBPROTOCOL, 'beacon-ticket.' + ticket]


def refusal(relay, ticket, offered=None, path=SOCKET_PATH, device=None, client=None):
    client = relay.client if client is None else client
    device = relay.device if device is None else device
    with pytest.raises(WebSocketDisconnect) as closed:
        with client.websocket_connect(path, subprotocols=protocols(ticket) if offered is None else offered,
                                      headers={'x-beacon-device-id': device}):
            pass
    return closed.value


@pytest.mark.parametrize('offered', [
    lambda ticket: ['beacon-ticket.' + ticket],
    lambda ticket: [SUBPROTOCOL],
    lambda ticket: [SUBPROTOCOL, 'beacon-ticket.' + ticket, 'extra'],
    lambda ticket: ['beacon-canonical-v1', 'beacon-ticket.' + ticket],
    lambda ticket: [SUBPROTOCOL, 'beacon-ticket.' + ticket, 'beacon-ticket.' + ticket],
    lambda ticket: [SUBPROTOCOL, 'beacon-ticket.' + 'X' * 43],
])
def test_socket_rejects_wrong_protocols_and_tickets(relay, offered):
    body = issued(relay)
    assert refusal(relay, body['ticket'], offered(body['ticket'])).code == 1008


def test_a_ticket_taken_privately_opens_nothing_under_a_public_name(relay):
    body = issued(relay)
    relay.client.headers['host'] = 'hermes.example.com'
    assert refusal(relay, body['ticket']).code == 1008


@pytest.mark.parametrize('suffix', ['local', 'localdomain'])
def test_a_configured_local_host_opens_the_terminal(relay, upstream, suffix):
    relay.client.app.state.bound_host = 'desktop.' + suffix
    authority = f'desktop.{suffix}:9119'
    relay.client.headers.update({'host': authority, 'origin': 'http://' + authority})
    with phone_socket(relay, issued(relay)) as phone:
        assert close_message(phone)['code'] == 1000
    assert len(upstream.dials) == 1

    for host in ('evil.local.example.com', 'evil.localdomain.example.com', 'desktop.lan'):
        body = issued(relay)
        relay.client.headers['host'] = host
        assert issue(relay).status_code == 403
        assert refusal(relay, body['ticket']).code == 1008
        relay.client.headers['host'] = authority

    body = issued(relay)
    relay.client.headers['origin'] = 'http://other.local:9119'
    assert refusal(relay, body['ticket']).code == 1008
    assert len(upstream.dials) == 1


def test_socket_rejects_query_parameters_and_consumes_a_ticket_once(relay):
    body = issued(relay)
    assert refusal(relay, body['ticket'], path=SOCKET_PATH + '?beacon_profile=default').code == 1008
    body = issued(relay)
    assert refusal(relay, body['ticket'], device=relay.other_device).code == 1008
    assert refusal(relay, body['ticket']).code == 1008


def test_socket_revalidates_profile_and_linked_device(relay):
    body = issued(relay)
    relay.cfg['profiles'] = ['other']
    assert refusal(relay, body['ticket']).code == 1008
    relay.cfg['profiles'] = ['default', 'other']
    body = issued(relay)
    relay.api.mobile.remove_device('owner', relay.device)
    assert refusal(relay, body['ticket']).code == 1008


def test_socket_refuses_an_expired_cache_ticket(relay, monkeypatch):
    ct = sys.modules['beacon_canonical_transport']
    real = ct.TicketCache
    now = [1000.0]

    def factory(*args, **kwargs):
        return real(*args, **kwargs, clock=lambda: now[0])

    monkeypatch.setattr(ct, 'TicketCache', factory)
    client = relay.client_for()
    client.headers['x-beacon-device-id'] = relay.device
    response = client.post(TICKET_PATH + '?beacon_profile=default', json={})
    assert response.status_code == 200
    body = response.json()
    now[0] += 31
    assert refusal(relay, body['ticket'], client=client).code == 1008


def test_socket_refuses_an_expired_native_session(relay):
    # Pre-existing flake fix (approved ctx_cc88ae3a60b9 msg_1489d2f69045): session_for(2) left a 0-1 s
    # issue window (int(time.time())+2 truncation), so a slow request 401'd before the sleep. Five seconds
    # widens the window to 3-4 s; the intent (a ticket bound to a short session is refused after expiry) is unchanged.
    relay.current['session'] = relay.session_for(5)
    body = issued(relay)
    time.sleep(5.1)
    assert refusal(relay, body['ticket']).code == 1008


@pytest.mark.parametrize('check', ['ws_client_reason', 'ws_host_origin_reason'])
def test_socket_runs_hermes_boundary_checks(relay, monkeypatch, check):
    import hermes_cli.web_server_boundary as boundary

    monkeypatch.setattr(boundary, check, lambda socket, state: 'synthetic_refusal')
    body = issued(relay)
    assert refusal(relay, body['ticket']).code == 1008


def test_upstream_wire_relays_frames_and_mints_with_the_phone_access_token(relay, upstream, caplog):
    caplog.set_level(logging.DEBUG)
    metadata = '\x00HERMES_TERMINAL_META:{"shell":"synthetic"}'
    output = b'synthetic-output'
    upstream.frames = [('text', metadata), ('bytes', output)]
    upstream.expect_frames = 2
    upstream.close_code, upstream.close_reason = 4410, 'Process exited'
    response = issue(relay, {'cols': 120, 'rows': 40})
    assert response.status_code == 200
    body = response.json()
    with phone_socket(relay, body) as phone:
        assert phone.accepted_subprotocol == SUBPROTOCOL
        first = phone.receive()
        assert first.get('text') == metadata
        second = phone.receive()
        assert second.get('bytes') == output
        phone.send_text('whoami\r')
        phone.send_bytes(b'resize-binary')
        closed = close_message(phone)
    assert closed['code'] == 4410
    assert closed.get('reason') == 'Process exited'
    assert len(upstream.mints) == 1
    mint = upstream.mints[0]
    assert mint['path'] == '/api/webapp/socket-ticket'
    assert mint['query'] == {'socket': 'host-terminal'}
    assert mint['authorization'] == 'Bearer synthetic-native-access'
    assert len(upstream.dials) == 1
    dial = upstream.dials[0]
    assert dial['path'] == '/api/host-terminal'
    assert dial['query'] == {'ticket': mint['ticket'], 'cols': '120', 'rows': '40', 'profile': 'default'}
    assert dial['authorization'] is None and dial['subprotocol'] is None
    assert upstream.received == [('text', 'whoami\r'), ('bytes', b'resize-binary')]
    assert 'synthetic-native-access' not in response.text and mint['ticket'] not in response.text
    assert 'synthetic-native-access' not in caplog.text and mint['ticket'] not in caplog.text


@pytest.mark.parametrize('code,reason', [
    (4401, 'auth: expired'), (4410, 'Process exited'), (4410, 'expired'), (1000, ''), (1011, 'upstream failed'),
])
def test_upstream_close_code_and_reason_reach_the_phone(relay, upstream, code, reason):
    upstream.close_code, upstream.close_reason = code, reason
    body = issued(relay)
    with phone_socket(relay, body) as phone:
        assert phone.accepted_subprotocol == SUBPROTOCOL
        closed = close_message(phone)
    assert closed['code'] == code
    assert (closed.get('reason') or '') == reason
    assert len(upstream.mints) == 1


def test_each_phone_ticket_mints_a_fresh_upstream_ticket_and_replays_are_refused(relay, upstream):
    first = issued(relay)
    with phone_socket(relay, first) as phone:
        assert close_message(phone)['code'] == 1000
    assert refusal(relay, first['ticket']).code == 1008
    second = issued(relay)
    with phone_socket(relay, second) as phone:
        assert close_message(phone)['code'] == 1000
    assert len(upstream.mints) == 2 and len(upstream.dials) == 2
    assert upstream.mints[0]['ticket'] != upstream.mints[1]['ticket']
    assert upstream.dials[0]['query']['ticket'] == upstream.mints[0]['ticket']
    assert upstream.dials[1]['query']['ticket'] == upstream.mints[1]['ticket']


def test_upstream_attach_and_close_action_are_forwarded(relay, upstream):
    body = issued(relay, {'attach': 'A' * 43, 'action': 'close'})
    with phone_socket(relay, body) as phone:
        assert close_message(phone)['code'] == 1000
    query = upstream.dials[0]['query']
    assert query['attach'] == 'A' * 43
    assert query['action'] == 'close'
    assert query['cols'] == '80' and query['rows'] == '24' and query['profile'] == 'default'


@pytest.mark.parametrize('failure', ['status', 'away'])
def test_an_unavailable_gateway_is_an_ordinary_refusal_without_leaking_the_credential(relay, monkeypatch, caplog, failure):
    caplog.set_level(logging.DEBUG)
    relay.current['session'] = relay.session_for(600)
    if failure == 'status':
        relay.upstream.mint_status = 503
        relay.upstream.mint_detail = 'synthetic-native-access synthetic-upstream-ticket-0001'
    else:
        with ip_socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        ct = sys.modules['beacon_canonical_transport']
        monkeypatch.setattr(ct, 'discover', lambda home: SimpleNamespace(api_origin=f'http://127.0.0.1:{port}'))
    response = issue(relay)
    assert response.status_code == 503
    assert response.json()['detail'] == 'Host terminal unavailable'
    assert 'synthetic-native-access' not in response.text and 'synthetic-upstream-ticket-0001' not in response.text
    assert 'synthetic-native-access' not in caplog.text and 'synthetic-upstream-ticket-0001' not in caplog.text


@pytest.mark.parametrize(('upstream_status', 'detail'), [(401, 'Verified native session required'),
                                                          (403, 'Host terminal unavailable')])
def test_upstream_sign_in_and_access_refusals_keep_only_their_own_status(relay, caplog, upstream_status, detail):
    caplog.set_level(logging.DEBUG)
    relay.upstream.mint_status = upstream_status
    relay.upstream.mint_detail = 'synthetic-secret-upstream-detail'
    response = issue(relay)
    assert response.status_code == upstream_status
    assert response.json()['detail'] == detail
    assert 'synthetic-secret-upstream-detail' not in response.text and 'synthetic-secret-upstream-detail' not in caplog.text


def test_old_hermes_404_surface_detail_reaches_the_phone_word_for_word(relay):
    relay.upstream.mint_status = 404
    relay.upstream.mint_detail = UNSUPPORTED
    response = issue(relay)
    assert response.status_code == 404
    assert response.json()['detail'] == UNSUPPORTED


def test_gateway_discovery_failure_does_not_leak_exception_text(relay, monkeypatch, caplog):
    caplog.set_level(logging.DEBUG)
    ct = sys.modules['beacon_canonical_transport']

    def unavailable(home):
        raise OSError('synthetic-native-access synthetic-upstream-ticket-0001')

    monkeypatch.setattr(ct, 'discover', unavailable)
    response = issue(relay)
    assert response.status_code == 503
    assert response.json()['detail'] == 'Host terminal unavailable'
    assert 'synthetic-native-access' not in caplog.text and 'synthetic-upstream-ticket-0001' not in caplog.text


def test_ticket_binding_repr_and_fields_hide_the_access_token(relay, monkeypatch):
    ct = sys.modules['beacon_canonical_transport']
    real = ct.TicketCache.replace
    bindings = []

    def capture(cache, ticket, value):
        bindings.append(dict(value))
        return real(cache, ticket, value)

    monkeypatch.setattr(ct.TicketCache, 'replace', capture)
    issued(relay)
    binding = bindings[-1]
    assert binding['upstream_ticket'] == relay.upstream.mints[-1]['ticket']
    assert binding['ws_origin'] == f'ws://127.0.0.1:{relay.upstream.port}'
    assert 'access_token' not in binding and 'synthetic-native-access' not in repr(binding)


@pytest.mark.parametrize('end', ['deadline', 'device', 'owner', 'shutdown', 'profile'])
def test_phone_disconnect_holds_until_release(relay, upstream, monkeypatch, end):
    monkeypatch.setattr(relay.module, 'CHECK_SECONDS', 0.05)
    if end == 'deadline':
        monkeypatch.setattr(relay.module, 'HOLD_SECONDS', 0.5)
    upstream.frames = [('text', OPENING_META)]
    upstream.expect_frames = 2
    with relay.client:
        with phone_socket(relay, issued(relay, profile='other')) as phone:
            assert phone.receive_text() == OPENING_META
            phone.send_text('one')
            open_until(upstream, 1)
        time.sleep(0.2)
        assert not upstream.disconnects
        if end == 'device':
            relay.api.mobile.remove_device('owner', relay.device)
        elif end == 'owner':
            relay.cfg['owner_id'] = 'another-owner'
        elif end == 'profile':
            relay.cfg['profiles'] = ['default']
        if end != 'shutdown':
            wait_disconnect(upstream)
    wait_disconnect(upstream)


def wait_disconnect(upstream):
    deadline = time.monotonic() + 5
    while not upstream.disconnects and time.monotonic() < deadline:
        time.sleep(0.01)
    assert len(upstream.disconnects) == 1


@pytest.mark.parametrize('drop', ['before_metadata', 'during_send'])
def test_a_new_shell_without_metadata_on_the_phone_is_closed(relay, upstream, monkeypatch, drop):
    import os
    from hermes_cli import web_host_terminal
    from hermes_cli import web_host_terminal_sessions as sessions

    monkeypatch.setattr(sessions, '_request_home', lambda profile: relay.tmp)
    argv = ['cmd.exe', '/d'] if sys.platform == 'win32' else ['/bin/sh', '-i']
    monkeypatch.setattr(web_host_terminal, 'resolve_argv', lambda **kw: (argv, str(relay.tmp), os.environ.copy(), 'shell'))
    registry = sessions.HostTerminalRegistry()
    opening, allow_metadata, closed, phone_left = (threading.Event() for _ in range(4))
    real_send = WebSocket.send_text
    real_receive = WebSocket.receive
    loop = None

    async def send_text(ws, data):
        if data.startswith(web_host_terminal.META_PREFIX) and ws.query_params.get('action') != 'close':
            if ws.url.path == '/api/host-terminal' and drop == 'before_metadata':
                opening.set()
                await asyncio.to_thread(allow_metadata.wait, 5)
            if ws.url.path == SOCKET_PATH and drop == 'during_send':
                opening.set()
                raise OSError('Synthetic phone disconnected during metadata send')
        await real_send(ws, data)

    async def receive(ws):
        message = await real_receive(ws)
        if ws.url.path == SOCKET_PATH and message['type'] == 'websocket.disconnect':
            phone_left.set()
        return message

    async def serve(ws):
        nonlocal loop
        loop = asyncio.get_running_loop()
        ws._hermes_auth_identity = dict(user_id='owner', provider='basic')
        ws.app.state.host_terminals = registry
        await sessions.host_terminal(ws)
        if ws.query_params.get('action') == 'close':
            closed.set()

    monkeypatch.setattr(WebSocket, 'send_text', send_text)
    monkeypatch.setattr(WebSocket, 'receive', receive)
    upstream.terminal = serve
    with relay.client:
        try:
            with phone_socket(relay, issued(relay)) as phone:
                assert opening.wait(5) and registry._sessions
                if drop == 'before_metadata':
                    phone.close()
                    assert phone_left.wait(2)
                    allow_metadata.set()
            assert closed.wait(6) and not registry._sessions
        finally:
            allow_metadata.set()
            if loop is not None:
                asyncio.run_coroutine_threadsafe(registry.close_all(), loop).result(timeout=10)


def test_real_shell_keeps_running_and_replays_output_past_retention(relay, upstream, monkeypatch):
    import json
    import os
    sessions = pytest.importorskip('hermes_cli.web_host_terminal_sessions')
    from hermes_cli import web_host_terminal
    from hermes_cli.pty_session import run_reaper

    monkeypatch.setattr(sessions, 'RETENTION_SECONDS', 0.2)
    monkeypatch.setattr(sessions, '_request_home', lambda profile: relay.tmp)
    windows = sys.platform == 'win32'
    argv = ['cmd.exe', '/d'] if windows else ['/bin/sh', '-i']
    monkeypatch.setattr(web_host_terminal, 'resolve_argv', lambda **kw: (argv, str(relay.tmp), os.environ.copy(), 'shell'))
    registry = sessions.HostTerminalRegistry()
    ended = threading.Event()

    async def serve(ws):
        ws._hermes_auth_identity = dict(user_id='owner', provider='basic')
        ws.app.state.host_terminals = registry
        reaper = asyncio.create_task(run_reaper(registry, interval=0.05))
        try:
            await sessions.host_terminal(ws)
        finally:
            reaper.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await reaper
            if ws.query_params.get('action') == 'close' or not registry.owners:
                await registry.close_all()
                ended.set()

    upstream.terminal = serve
    with relay.client:
        with phone_socket(relay, issued(relay)) as phone:
            meta = json.loads(phone.receive_text().split(':', 1)[1])
            token = meta['terminalId']
            phone.receive_bytes()
            phone.send_text(('set BEACON_TEST=still_here' if windows else 'BEACON_TEST=still_here') + '\r')
            phone.send_text(('ping -n 2 127.0.0.1 >nul & echo while_%BEACON_TEST%' if windows
                             else 'sleep 1; echo while_$BEACON_TEST') + '\r')
            deadline = time.monotonic() + 5
            shell = registry._sessions[token]
            while b'while_' not in shell.buffer.snapshot() and time.monotonic() < deadline:
                time.sleep(0.01)
            assert b'while_' in shell.buffer.snapshot() and b'while_still_here' not in shell.buffer.snapshot()
        deadline = time.monotonic() + 6
        while b'while_still_here' not in shell.buffer.snapshot() and time.monotonic() < deadline:
            time.sleep(0.02)
        assert shell.attached and b'while_still_here' in shell.buffer.snapshot()
        with phone_socket(relay, issued(relay, {'attach': token})) as phone:
            assert json.loads(phone.receive_text().split(':', 1)[1])['reconnected']
            assert b'while_still_here' in phone.receive_bytes()
            phone.send_text(('echo again_%BEACON_TEST%' if windows else 'echo again_$BEACON_TEST') + '\r')
            deadline = time.monotonic() + 5
            while b'again_still_here' not in shell.buffer.snapshot() and time.monotonic() < deadline:
                time.sleep(0.01)
            assert b'again_still_here' in shell.buffer.snapshot()
        with phone_socket(relay, issued(relay, {'attach': token, 'action': 'close'})) as phone:
            assert close_message(phone)['code'] == 1000
        assert ended.wait(5)


def open_until(upstream, count):
    deadline = time.monotonic() + 5
    while len(upstream.received) < count and time.monotonic() < deadline:
        time.sleep(0.01)
    assert len(upstream.received) == count


@pytest.mark.parametrize('change', ['device', 'owner', 'profile'])
def test_an_open_terminal_closes_once_its_phone_may_no_longer_hold_it(relay, upstream, monkeypatch, change):
    monkeypatch.setattr(relay.module, 'CHECK_SECONDS', 0.05)
    upstream.frames = [('text', OPENING_META)]
    upstream.expect_frames = 2
    with phone_socket(relay, issued(relay, profile='other')) as phone:
        assert phone.receive_text() == OPENING_META
        time.sleep(0.3)  # several checks pass while the phone is linked
        phone.send_text('whoami\r')
        open_until(upstream, 1)
        if change == 'device':
            relay.api.mobile.remove_device('owner', relay.device)
        elif change == 'owner':
            relay.cfg['owner_id'] = 'another-owner'
        else:
            relay.cfg['profiles'] = ['default']
        closed = close_message(phone)
    assert closed['code'] == (4403 if change == 'profile' else 4401)
    deadline = time.monotonic() + 5
    while not upstream.disconnects and time.monotonic() < deadline:
        time.sleep(0.01)
    assert len(upstream.disconnects) == 1 and upstream.received == [('text', 'whoami\r')]


@pytest.mark.parametrize('failure', ['database', 'config', 'bad-profile-list'])
def test_a_check_that_fails_leaves_the_open_terminal_alone(relay, upstream, monkeypatch, failure):
    import sqlite3
    monkeypatch.setattr(relay.module, 'CHECK_SECONDS', 0.05)
    upstream.expect_frames = 2
    body, checks = issued(relay), []
    with phone_socket(relay, body) as phone:
        phone.send_text('one')
        open_until(upstream, 1)
        if failure == 'database':
            def busy(*args, **kwargs):
                checks.append(True)
                raise sqlite3.OperationalError('database is locked')
            monkeypatch.setattr(relay.api.mobile, 'touch_device', busy)
        elif failure == 'config':  # config.yaml while Hermes writes it
            monkeypatch.setattr(relay.api.mobile, 'settings', lambda profile=None: checks.append(True) or {})
        else:
            settings = relay.api.mobile.settings
            relay.cfg['profiles'] = [None]
            monkeypatch.setattr(relay.api.mobile, 'settings', lambda profile=None: checks.append(True) or settings(profile))
        deadline = time.monotonic() + 5
        while len(checks) < 3 and time.monotonic() < deadline:
            time.sleep(0.01)
        assert len(checks) >= 3
        phone.send_text('two')
        open_until(upstream, 2)
        assert close_message(phone)['code'] == 1000  # the shell's own end


@pytest.fixture
def real_gateway(relay):
    """Hermes' real socket-ticket handler and surface policy on a loopback gateway listener."""
    from hermes_cli.web_routers.webapp import issue_socket_ticket
    from hermes_cli.web_server_surface import POLICIES

    app = FastAPI()
    app.state.ui_surface = 'gateway'
    app.state.auth_required = True
    calls = []

    @app.middleware('http')
    async def authenticate(request, call_next):
        calls.append((request.url.path, dict(request.query_params), request.headers.get('authorization')))
        if request.headers.get('authorization') == 'Bearer ' + relay.current['session'].access_token:
            request.state.session = relay.current['session']
        return await call_next(request)

    app.add_api_route('/api/webapp/socket-ticket', issue_socket_ticket, methods=['POST'])
    server = uvicorn.Server(uvicorn.Config(app, host='127.0.0.1', port=0, log_level='critical',
                                           access_log=False, lifespan='off'))
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    deadline = time.monotonic() + 10
    while not server.started and time.monotonic() < deadline:
        time.sleep(0.01)
    assert server.started
    port = server.servers[0].sockets[0].getsockname()[1]
    try:
        yield SimpleNamespace(origin=f'http://127.0.0.1:{port}', calls=calls,
                              supported=POLICIES['gateway'].host_terminal)
    finally:
        server.should_exit = True
        thread.join(10)
        assert not thread.is_alive()


def test_real_hermes_gateway_socket_ticket_route_matches_its_policy(relay, real_gateway, monkeypatch):
    ct = sys.modules['beacon_canonical_transport']
    monkeypatch.setattr(ct, 'discover', lambda home: SimpleNamespace(api_origin=real_gateway.origin))
    response = issue(relay)
    assert len(real_gateway.calls) == 1
    assert real_gateway.calls[0] == ('/api/webapp/socket-ticket', {'socket': 'host-terminal'},
                                     'Bearer synthetic-native-access')
    if real_gateway.supported:
        assert response.status_code == 200, response.text
        assert re.fullmatch(r'[A-Za-z0-9_-]{20,256}', response.json()['ticket'])
    else:
        assert response.status_code == 404
        assert response.json()['detail'] == UNSUPPORTED


def web_access(relay, *, enabled=True, host=None, public_url=None):
    home = relay.tmp / 'profile-default'
    home.mkdir(exist_ok=True)
    lines = ['webapp:', '  enabled: ' + ('true' if enabled else 'false')]
    if public_url:
        lines.append('  public_url: ' + public_url)
    if host:
        lines.append('  host: ' + host)
    (home / 'config.yaml').write_text('\n'.join(lines) + '\n', encoding='utf-8')


def gateway_client(relay):
    app = FastAPI()
    app.state.auth_required = True

    @app.middleware('http')
    async def authenticated(request, call_next):
        request.state.session = relay.current['session']
        return await call_next(request)

    ct = sys.modules['beacon_canonical_transport']
    app.include_router(ct.build_router(relay.api.mobile, relay.api.dashboard_identity, relay.api.enforce_request_policy,
                                       relay.api._native_profile_names, relay.api._check_device_request, relay.api.body,
                                       lambda: relay.api.admin.update_in_progress()), prefix=PREFIX)
    client = TestClient(app)
    client.headers['x-beacon-device-id'] = relay.device
    return client


WEB_ACCESS_CONFIGS = [
    {},
    {'public_url': 'https://hermes.example'},
    {'host': '192.168.1.20'},
]


@pytest.mark.parametrize('config', WEB_ACCESS_CONFIGS)
def test_host_terminal_401_reports_web_access_on_when_enabled(relay, config):
    web_access(relay, public_url=config.get('public_url'), host=config.get('host'))
    relay.upstream.mint_status = 401
    relay.upstream.mint_detail = 'Unauthorized'
    host_terminal = issue(relay)
    assert host_terminal.status_code == 401, host_terminal.text
    assert host_terminal.json()['detail'] == 'web_access_on', host_terminal.text


@pytest.mark.parametrize('config', WEB_ACCESS_CONFIGS)
def test_chat_401_reports_web_access_on_when_enabled(relay, config):
    web_access(relay, public_url=config.get('public_url'), host=config.get('host'))
    relay.upstream.exchange_status = 401
    chat = gateway_client(relay).post('/api/plugins/beacon/mobile/gateway-ticket?beacon_profile=default', json={})
    assert chat.status_code == 503, chat.text
    assert chat.json()['detail'] == 'web_access_on', chat.text


@pytest.mark.parametrize('config', [None, 'webapp:\n  enabled: false\n'])
def test_a_401_with_web_access_off_keeps_normal_sign_in_and_gateway_refusal(relay, config):
    if config is not None:
        home = relay.tmp / 'profile-default'
        home.mkdir(exist_ok=True)
        (home / 'config.yaml').write_text(config, encoding='utf-8')
    relay.upstream.mint_status = 401
    host_terminal = issue(relay)
    assert host_terminal.status_code == 401, host_terminal.text
    assert host_terminal.json()['detail'] == 'Verified native session required', host_terminal.text
    relay.upstream.exchange_status = 401
    chat = gateway_client(relay).post('/api/plugins/beacon/mobile/gateway-ticket?beacon_profile=default', json={})
    assert chat.status_code == 503, chat.text
    assert chat.json()['detail'] == 'Canonical gateway unavailable', chat.text


@pytest.mark.parametrize('failure', ['raises', 'missing'])
def test_web_access_config_failure_keeps_todays_answers(relay, monkeypatch, failure):
    if failure == 'missing':
        monkeypatch.setitem(sys.modules, 'gateway.webapp_listener', None)
    else:
        from gateway import webapp_listener
        monkeypatch.setattr(webapp_listener, 'webapp_settings', lambda home: (_ for _ in ()).throw(RuntimeError('unreadable')))
    relay.upstream.mint_status = 401
    host_terminal = issue(relay)
    assert host_terminal.status_code == 401, host_terminal.text
    assert host_terminal.json()['detail'] == 'Verified native session required', host_terminal.text
    relay.upstream.exchange_status = 401
    chat = gateway_client(relay).post('/api/plugins/beacon/mobile/gateway-ticket?beacon_profile=default', json={})
    assert chat.status_code == 503, chat.text
    assert chat.json()['detail'] == 'Canonical gateway unavailable', chat.text


def test_web_access_is_not_read_unless_an_exchange_answered_401(relay, monkeypatch):
    ct = sys.modules['beacon_canonical_transport']
    reads = []
    monkeypatch.setattr(ct, 'web_access_on', lambda home: reads.append(home) or True, raising=False)
    assert issue(relay).status_code == 200
    relay.upstream.mint_status = 403
    assert issue(relay).status_code == 403
    assert reads == []
    relay.upstream.exchange_status = 403
    chat = gateway_client(relay)
    response = chat.post('/api/plugins/beacon/mobile/gateway-ticket?beacon_profile=default', json={})
    assert response.status_code == 503 and response.json()['detail'] == 'Canonical gateway unavailable', response.text
    relay.upstream.exchange_status = 200
    response = chat.post('/api/plugins/beacon/mobile/gateway-ticket?beacon_profile=default', json={})
    assert response.status_code == 503, response.text
    assert reads == []
