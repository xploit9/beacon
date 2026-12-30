"""268: a `*.ts.net` name is answered only over the tailnet, never through Funnel.

The rule's two inputs are read from Hermes and Tailscale, not guessed: serve adds `Tailscale-User-Login` for tailnet users
and never for Funnel traffic, and Hermes takes the peer from X-Forwarded-For only through a trusted loopback proxy
(hermes_cli/web_server.py:1136-1140, web_server_lifecycle.py:490-520). The demo's own URL is a ts.net name served through
`tailscale serve` (demo-fixture.py asserts the handler), so this rule is live for it too.
"""
from types import SimpleNamespace

import pytest
from fastapi import HTTPException

from test_mobile import harness  # noqa: F401  (the API harness fixture lives with the mobile tests)

TAILNET = "dashboard.tail1234.ts.net"
REFUSAL = "Beacon works only over Tailscale"


def request(host, peer="127.0.0.1", login=None, method="GET"):
    headers = {"host": host}
    if login is not None:
        headers["tailscale-user-login"] = login
    return SimpleNamespace(headers=headers, method=method, client=SimpleNamespace(host=peer) if peer else None)


def refused(api, **kwargs):
    with pytest.raises(HTTPException) as raised:
        api.enforce_request_policy(request(**kwargs))
    assert raised.value.status_code == 403 and raised.value.detail == REFUSAL
    return raised.value


def test_serve_without_the_identity_header_is_funnel(harness):
    api, *_ = harness
    refused(api, host=TAILNET, peer="127.0.0.1")
    refused(api, host=TAILNET, peer="::1")
    # A test client or a socket with no readable address is treated as the local proxy, and still needs the header.
    refused(api, host=TAILNET, peer="")


def test_a_tailnet_request_through_serve_is_allowed(harness):
    api, *_ = harness
    api.enforce_request_policy(request(TAILNET, "127.0.0.1", login="owner@example.com"))
    api.enforce_request_policy(request(TAILNET, "::1", login="owner@example.com"))


def test_a_direct_tailnet_peer_needs_no_header(harness):
    api, *_ = harness
    api.enforce_request_policy(request(TAILNET, "100.101.102.103"))
    api.enforce_request_policy(request(TAILNET, "fd7a:115c:a1e0::1", login=None))
    # X-Forwarded-For can arrive as a v4-mapped v6 address.
    api.enforce_request_policy(request(TAILNET, "::ffff:100.101.102.103", login=None))


def test_a_public_peer_on_the_tailnet_name_is_refused_even_with_a_header(harness):
    api, *_ = harness
    for peer in ("203.0.113.7", "2001:db8::1", "::ffff:203.0.113.7"):
        refused(api, host=TAILNET, peer=peer, login="owner@example.com")


def test_every_other_host_is_untouched(harness):
    api, *_ = harness
    for host in ("127.0.0.1:8446", "localhost:8446", "beacon.lan", "dashboard.tail1234.ts.net.example.com"):
        api.enforce_request_policy(request(host, "127.0.0.1"))


def test_the_devices_route_itself_refuses_funnel_traffic(harness):
    _, client, *_ = harness
    announcement = client.get("/api/plugins/beacon/devices", headers={"host": TAILNET})
    assert announcement.status_code == 403 and announcement.json() == {"detail": REFUSAL}
    # The same route over the tailnet (serve marked it) still answers.
    allowed = client.get("/api/plugins/beacon/devices", headers={"host": TAILNET, "tailscale-user-login": "owner@example.com"})
    assert allowed.status_code == 200 and allowed.json() == {"devices": [], "profiles": ["default"], "former_names": {}}
