"""Hermes' own gate in front of Beacon's sockets: since v1.1.0 it asks for a Hermes credential before the plugin's route runs."""
from types import SimpleNamespace

import pytest
from starlette.websockets import WebSocketDisconnect

from test_agent_phone_api import phone_api  # noqa: F401  (the fixture)
from test_canonical_transport import admission_harness, transport  # noqa: F401  (the fixtures)
from test_host_terminal_api import relay, upstream  # noqa: F401  (the fixtures)
from test_mobile import harness  # noqa: F401  (the fixture)

MOBILE = '/api/plugins/beacon/mobile/'
SOCKETS = {
    'chat': ('admission_harness', 'gateway-ticket', {}, 'beacon-canonical-v1'),
    'file': ('admission_harness', 'gateway-ticket', {'purpose': 'file', 'request_id': 'one-file'}, 'beacon-canonical-v1'),
    'phone view': ('phone_api', 'agent-phone/view-ticket', {}, 'beacon-agent-phone-v1'),
    'terminal': ('relay', 'host-terminal/ticket', {}, 'beacon-host-terminal-v1'),
}


@pytest.fixture(params=SOCKETS)
def gated(request, monkeypatch):
    """One of Beacon's sockets behind Hermes' real gate, on a dashboard with sign-in."""
    from hermes_cli import web_server, web_server_dashboard as dashboard
    fixture, route, asked, protocol = SOCKETS[request.param]
    made = request.getfixturevalue(fixture)
    client, device = (made[1], made[5]) if fixture == 'admission_harness' else (made.client, made.device)
    monkeypatch.setattr(web_server, '_get_dashboard_plugins', lambda *a, **k: [{'name': 'beacon', 'source': 'user'}])
    monkeypatch.setattr(dashboard, '_plugin_consent_withheld', lambda plugin: False)
    monkeypatch.setattr(web_server.app.state, 'auth_required', True, raising=False)
    client.app.add_middleware(dashboard.PluginApiWebSocketGate)
    headers = {'x-beacon-device-id': device}

    def ticket():
        response = client.post(MOBILE + route + '?beacon_profile=default', json=asked, headers=headers)
        assert response.status_code == 200, response.text
        return response.json()

    def dial(issued, **query):
        """As the app dials: Beacon's ticket in the protocols, Hermes' in the address when the plugin gave one."""
        query = query or ({'ticket': issued['hermes_ticket']} if 'hermes_ticket' in issued else {})
        return client.websocket_connect(issued['path'] + ''.join(f'?{k}={v}' for k, v in query.items()),
                                        subprotocols=[protocol, 'beacon-ticket.' + issued['ticket']], headers=headers)
    return SimpleNamespace(client=client, ticket=ticket, dial=dial, protocol=protocol)


def asks_for_a_hermes_ticket():
    from hermes_cli import web_session_sockets
    return hasattr(web_session_sockets, 'GATE_PRINCIPAL')


def test_the_socket_opens_behind_hermes_own_gate(gated):
    with gated.dial(gated.ticket()) as socket:
        assert socket.accepted_subprotocol == gated.protocol


def test_hermes_ticket_opens_nothing_twice_and_nothing_without_beacons_own(gated):
    issued = gated.ticket()
    with gated.dial(issued):
        pass
    with pytest.raises(WebSocketDisconnect):
        with gated.dial(issued): pass
    with pytest.raises(WebSocketDisconnect):
        with gated.dial({**gated.ticket(), 'ticket': 'X' * 43}): pass


def test_the_ticket_names_the_signed_in_person_and_the_sign_in(gated):
    """The person and the browser sign-in come from Hermes' request, so signing out closes the socket."""
    from hermes_cli.dashboard_auth.ws_tickets import consume_ticket
    from hermes_cli.webapp_sign_in import sign_in_of

    @gated.client.app.middleware('http')
    async def signed_in(request, call_next):
        request.state.webapp_sign_in = 'synthetic-sign-in'
        assert sign_in_of(request) == 'synthetic-sign-in'  # where Hermes itself keeps it
        return await call_next(request)
    info = consume_ticket(gated.ticket()['hermes_ticket'])
    assert (info['user_id'], info['provider'], info['sign_in']) == ('owner', 'basic', 'synthetic-sign-in')


def test_signing_out_closes_the_open_socket(gated, monkeypatch):
    if not asks_for_a_hermes_ticket(): pytest.skip('this Hermes does not track a plugin socket')
    from hermes_cli import web_session_sockets
    monkeypatch.setattr(web_session_sockets, '_admission_current', lambda generation: True)

    @gated.client.app.middleware('http')
    async def signed_in(request, call_next):
        request.state.webapp_sign_in = 'synthetic-sign-in'
        return await call_next(request)
    with gated.dial(gated.ticket()) as socket:
        assert web_session_sockets.close_all() == 1
        while (message := socket.receive())['type'] != 'websocket.close': pass
    assert message['code'] == 4401


def test_a_socket_without_a_hermes_ticket_is_hermes_to_refuse(gated):
    """The app before 1.2.11: as before on the Hermes that does not ask, refused by the one that does."""
    issued = {k: v for k, v in gated.ticket().items() if k != 'hermes_ticket'}
    if not asks_for_a_hermes_ticket():
        with gated.dial(issued) as socket: assert socket.accepted_subprotocol == gated.protocol
        return
    with pytest.raises(WebSocketDisconnect) as refused:
        with gated.dial(issued): pass
    assert refused.value.code == 4401


def test_any_other_word_in_the_address_is_still_refused(gated):
    if asks_for_a_hermes_ticket(): pytest.skip("Hermes' gate refuses it first")
    with pytest.raises(WebSocketDisconnect):
        with gated.dial(gated.ticket(), token='x'): pass
