import contextlib
from contextlib import closing
import hmac
import json
import secrets
import sys
import time
from types import ModuleType, SimpleNamespace

import pytest

from test_connect_info import set_public_url
from test_mobile import harness, load_private, phone
from test_owner_claim import _native_profiles, _use_real_settings, _write_config


LINK = "/api/plugins/beacon/devices/link"
DEVICES = "/api/plugins/beacon/devices"
TARGETS = "/api/plugins/beacon/mobile/notifications/targets"
EVENTS = "/api/plugins/beacon/mobile/notifications/events"


def link(client, name="Pixel", **extra):
    return client.post(LINK, json={"device_name": name, **extra})


def test_link_creates_a_device_for_the_signed_in_owner_without_a_code(harness):
    api, client, cfg, _, _ = harness
    cfg["profiles"] = ["default", "work"]

    response = link(client)

    assert response.status_code == 200, response.text
    assert response.headers["cache-control"] == "no-store"
    result = response.json()
    assert set(result) == {"device_id", "name", "profiles"}
    assert result["name"] == "Pixel" and result["profiles"] == ["default", "work"]
    assert api.mobile.DEVICE_ID.fullmatch(result["device_id"])
    devices = client.get(DEVICES).json()["devices"]
    assert [(device["device_id"], device["name"]) for device in devices] == [(result["device_id"], "Pixel")]
    assert devices[0]["created_at"] <= devices[0]["last_seen"]
    with closing(api.mobile.connect()) as conn:
        tables = {row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    assert not {"device_pairings", "pairing_attempts"} & tables


def test_link_without_a_name_uses_the_default_label(harness):
    _, client, _, _, _ = harness

    response = client.post(LINK, json={})

    assert response.status_code == 200, response.text
    assert response.json()["name"] == "Beacon phone"


def test_link_reuses_the_owners_own_device_and_refreshes_it(harness):
    api, client, _, _, _ = harness
    first = link(client).json()
    with api.mobile.connect() as conn:
        conn.execute("UPDATE beacon_devices SET last_seen=1 WHERE id=?", (first["device_id"],))

    again = link(client, "Pixel 9", device_id=first["device_id"])

    assert again.status_code == 200, again.text
    assert again.json()["device_id"] == first["device_id"] and again.json()["name"] == "Pixel 9"
    devices = client.get(DEVICES).json()["devices"]
    assert len(devices) == 1 and devices[0]["name"] == "Pixel 9" and devices[0]["last_seen"] > 1


def test_link_never_adopts_another_owners_or_providers_device(harness):
    api, client, _, _, _ = harness
    mobile = api.mobile
    theirs = mobile.link_device("someone-else", "basic", "Their phone")
    other_provider = mobile.link_device("owner", "other-provider", "Other provider")

    for foreign in (theirs, other_provider):
        result = link(client, "Mine", device_id=foreign["device_id"])
        assert result.status_code == 200, result.text
        assert result.json()["device_id"] != foreign["device_id"]

    with mobile.connect() as conn:
        rows = conn.execute("SELECT id,name FROM beacon_devices WHERE id IN (?,?)",
                            (theirs["device_id"], other_provider["device_id"])).fetchall()
    assert {row["id"]: row["name"] for row in rows} == {
        theirs["device_id"]: "Their phone", other_provider["device_id"]: "Other provider"}


def test_link_never_reuses_a_removed_device(harness):
    _, client, _, _, _ = harness
    removed = link(client).json()["device_id"]
    assert client.delete(f"{DEVICES}/{removed}").status_code == 200

    fresh = link(client, device_id=removed)

    assert fresh.status_code == 200, fresh.text
    assert fresh.json()["device_id"] != removed
    assert [device["device_id"] for device in client.get(DEVICES).json()["devices"]] == [fresh.json()["device_id"]]


def test_removing_a_linked_device_revokes_push_and_blocks_its_next_request(harness):
    api, client, cfg, _, _ = harness
    device_id = link(client).json()["device_id"]
    target = client.post(TARGETS, json={"id": device_id, "token": "f" * 40}, headers={"x-beacon-device-id": device_id})
    assert target.status_code == 200, target.text

    assert client.delete(f"{DEVICES}/{device_id}").status_code == 200

    with api.mobile.connect() as conn:
        assert conn.execute("SELECT 1 FROM targets WHERE id=?", (device_id,)).fetchone() is None
    cfg["profiles"] = ["default", "work"]
    blocked = client.get("/api/plugins/beacon/mobile/bootstrap", headers={"X-Beacon-Device-ID": device_id})
    assert blocked.status_code == 403
    assert blocked.json() == {"detail": "device_removed"}


def test_removing_one_phone_keeps_the_owners_other_phone_and_refuses_a_non_owner(harness):
    api, client, _, _, _ = harness
    removed = api.mobile.link_device("owner", "basic", "Removed phone")
    kept = api.mobile.link_device("owner", "basic", "Kept phone")
    foreign = api.mobile.link_device("someone-else", "basic", "Their phone")

    assert client.delete(f"{DEVICES}/{removed['device_id']}").status_code == 200

    blocked = client.get("/api/plugins/beacon/mobile/bootstrap", headers={"X-Beacon-Device-ID": removed["device_id"]})
    assert blocked.status_code == 403
    assert blocked.json() == {"detail": "device_removed"}
    permitted = client.get("/api/plugins/beacon/mobile/bootstrap", headers={"X-Beacon-Device-ID": kept["device_id"]})
    assert permitted.status_code == 200, permitted.text

    non_owner = client.get("/api/plugins/beacon/mobile/bootstrap", headers={
        "X-Beacon-Device-ID": foreign["device_id"],
        "X-Fixture-Bearer": "intruder",
        "X-Fixture-Display-Name": "Intruder",
    })
    assert non_owner.status_code == 403
    assert non_owner.json() == {"detail": "Owner not authorized"}


def test_a_linked_phone_works_on_every_profile_and_only_removal_refuses_it(harness):
    mobile = harness[0].mobile
    device = mobile.link_device("owner", "basic", "Pixel")
    mobile.touch_device("owner", "basic", "work", device["device_id"])
    # An ID this Hermes never linked (for example after its plugin data was reset) is ignored, not a lockout.
    mobile.touch_device("owner", "basic", "default", "f" * 32)
    assert mobile.remove_device("owner", device["device_id"])
    with pytest.raises(LookupError, match="device_removed"):
        mobile.touch_device("owner", "basic", "work", device["device_id"])


def test_link_stops_at_32_active_phones_and_a_removal_frees_a_slot(harness):
    api, client, _, _, _ = harness
    mobile = api.mobile
    assert mobile.MAX_DEVICES == 32
    ids = [mobile.link_device("owner", "basic", f"Phone {number}")["device_id"] for number in range(mobile.MAX_DEVICES)]

    full = link(client, "One too many")

    assert full.status_code == 409
    assert full.json() == {"detail": "Too many phones. Remove one in Devices."}
    assert len(client.get(DEVICES).json()["devices"]) == 32
    assert link(client, "Renamed", device_id=ids[0]).json()["device_id"] == ids[0]
    assert mobile.link_device("someone-else", "basic", "Their phone")
    assert client.delete(f"{DEVICES}/{ids[1]}").status_code == 200
    assert link(client, "Fits now").status_code == 200


@pytest.mark.parametrize("payload", [
    {"device_name": "Pixel", "profile": "default"},
    {"device_name": "Pixel", "link_ticket": "x" * 40},
    {"device_name": "Pixel", "code": "ABC-723"},
    {"device_name": "Pixel", "device_id": "bad id!"},
    {"device_name": "Pixel", "device_id": "a" * 129},
    {"device_name": "Pixel", "device_id": ""},
    {"device_name": "Pixel", "device_id": 7},
    {"device_name": ""},
    {"device_name": "   "},
    {"device_name": "x" * 81},
    {"device_name": "Pi\nxel"},
    {"device_name": 5},
    ["device_name"],
])
def test_link_rejects_unknown_fields_and_invalid_values(harness, payload):
    _, client, _, _, _ = harness

    assert client.post(LINK, json=payload).status_code == 400
    assert client.get(DEVICES).json()["devices"] == []


def test_link_needs_the_owners_hermes_sign_in(harness):
    api, client, cfg, _, _ = harness
    del client.headers["x-fixture-owner"]
    assert link(client).status_code == 401
    client.headers["x-fixture-owner"] = "foreign"
    assert link(client).status_code == 403
    client.headers["x-fixture-owner"] = "owner"
    cfg["owner_provider"] = "other-provider"
    assert link(client).status_code == 403

    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM beacon_devices").fetchone()[0] == 0


def no_auth_dashboard(client, cfg, app, monkeypatch):
    """A Hermes dashboard without browser sign-in, where only its loopback session token authorizes. Returns that token."""
    cfg.update(owner_id="local", owner_provider="loopback")
    app.state.auth_required = False
    del client.headers["x-fixture-owner"]
    set_public_url(monkeypatch, "https://hermes.example.test")
    token = secrets.token_urlsafe(32)
    server = ModuleType("hermes_cli.web_server")
    server._has_valid_session_token = lambda request: hmac.compare_digest(request.headers.get("x-hermes-session-token", ""), token)
    monkeypatch.setitem(sys.modules, "hermes_cli.web_server", server)
    return token


def test_a_no_auth_dashboard_lists_and_removes_the_phones_it_links(harness, monkeypatch):
    # Strix 1c4f37e vuln-0010: linking took the loopback session but listing and removing refused it.
    _, client, cfg, _, app = harness
    token = no_auth_dashboard(client, cfg, app, monkeypatch)

    for refused in ({}, {"authorization": "Bearer phone-token"}, {"x-hermes-session-token": "wrong"}):
        assert client.get(DEVICES, headers=refused).status_code == 401
        assert client.delete(f"{DEVICES}/{'f' * 32}", headers=refused).status_code == 401
    client.headers["x-hermes-session-token"] = token
    device_id = link(client).json()["device_id"]

    listed = client.get(DEVICES)
    assert listed.status_code == 200 and [device["device_id"] for device in listed.json()["devices"]] == [device_id]
    assert client.delete(f"{DEVICES}/{'f' * 32}").status_code == 404
    assert client.delete(f"{DEVICES}/{device_id}").json() == {"removed": True, "device_id": device_id}
    assert client.get(DEVICES).json()["devices"] == []
    cfg["owner_id"] = "different-owner"
    assert client.get(DEVICES).status_code == 403
    assert client.delete(f"{DEVICES}/{device_id}").status_code == 403


def test_link_on_a_no_auth_dashboard_needs_its_loopback_session(harness, monkeypatch):
    api, client, cfg, _, app = harness
    token = no_auth_dashboard(client, cfg, app, monkeypatch)

    assert link(client).status_code == 401
    client.headers["x-hermes-session-token"] = token
    response = link(client)

    assert response.status_code == 200, response.text
    assert response.json()["profiles"] == ["default"]
    cfg["owner_id"] = "different-owner"
    assert link(client).status_code == 403


def test_first_link_on_a_fresh_install_binds_the_signed_in_owner(harness, monkeypatch):
    api, client, _, home, _ = harness
    _write_config(home, {})
    _use_real_settings(api, monkeypatch)
    _native_profiles(monkeypatch, ["default", "work"])
    assert not api.mobile.settings().get("owner_id")

    response = link(client)

    assert response.status_code == 200, response.text
    assert response.json()["profiles"] == ["default", "work"]
    assert api.mobile.settings()["owner_id"] == "owner"
    assert api.mobile.settings()["owner_provider"] == "basic"


@pytest.mark.parametrize("path", ["/pairing", "/pairing/redeem"])
def test_code_pairing_routes_are_gone(harness, path):
    _, client, _, _, _ = harness

    response = client.post("/api/plugins/beacon" + path, json={"code": "ABC-723", "device_name": "Pixel", "profile": "default"})

    assert response.status_code in (404, 405)


def test_plugin_registers_no_pairing_cli_or_slash_command(harness):
    plugin = load_private("__init__")
    registered = []
    ctx = SimpleNamespace(
        register_tool=lambda **kwargs: None,
        register_hook=lambda *args: None,
        register_cli_command=lambda **kwargs: registered.append(kwargs),
        register_command=lambda *args, **kwargs: registered.append((args, kwargs)),
    )

    plugin.register(ctx)

    assert registered == []
    assert not hasattr(plugin, "_pairing_block")


def test_removing_a_phone_still_revokes_when_another_target_payload_is_unreadable(harness):
    # Strix afd1b07 S6: one malformed payload used to abort the whole revocation.
    api, client, _, _, _ = harness
    device_id = link(client).json()["device_id"]
    registered = client.post(TARGETS, json={"id": device_id, "token": "t" * 40}, headers={"x-beacon-device-id": device_id})
    assert registered.status_code == 200, registered.text
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO targets VALUES(?,?,?,?,?,?)", ("legacy", "owner", "default", "l" * 40, time.time() + 3600, "not json"))

    assert client.delete(f"{DEVICES}/{device_id}").status_code == 200

    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM targets").fetchone()[0] == 0
    assert client.get(DEVICES).json()["devices"] == []


def test_removing_a_removed_phone_again_revokes_push_rows_that_name_no_device(harness):
    # Strix afd1b07 S7: push rows from before registration required a linked phone name none; removal still sweeps them.
    api, client, _, _, _ = harness
    device_id = link(client).json()["device_id"]
    assert client.delete(f"{DEVICES}/{device_id}").status_code == 200
    with api.mobile.connect() as conn:
        conn.execute("INSERT INTO targets VALUES(?,?,?,?,?,?)", ("lost-phone-push", "owner", "default", "r" * 40, time.time() + 3600, "{}"))

    assert client.delete(f"{DEVICES}/{device_id}").status_code == 200

    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM targets").fetchone()[0] == 0
    assert client.delete(f"{DEVICES}/{'f' * 32}").status_code == 404


def test_push_registration_needs_a_linked_phone_of_the_owner(harness):
    # Strix 1c4f37e vuln-0009: an unbound target kept receiving the owner's notifications after the phone was removed.
    api, client, _, _, _ = harness
    foreign = api.mobile.link_device("someone-else", "basic", "Their phone")["device_id"]
    other_provider = api.mobile.link_device("owner", "other-provider", "Other provider")["device_id"]
    removed = link(client).json()["device_id"]
    assert client.delete(f"{DEVICES}/{removed}").status_code == 200

    for header in (None, "f" * 32, "bad id!", foreign, other_provider):
        refused = client.post(TARGETS, json={"token": "t" * 40}, headers={} if header is None else {"x-beacon-device-id": header})
        assert refused.status_code == 403 and refused.json() == {"detail": "device_required"}, header
    gone = client.post(TARGETS, json={"token": "t" * 40}, headers={"x-beacon-device-id": removed})
    assert gone.status_code == 403 and gone.json() == {"detail": "device_removed"}
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM targets").fetchone()[0] == 0

    linked = link(client).json()["device_id"]
    ok = client.post(TARGETS, json={"token": "t" * 40}, headers={"x-beacon-device-id": linked})
    assert ok.status_code == 200, ok.text
    with api.mobile.connect() as conn:
        assert json.loads(conn.execute("SELECT payload FROM targets").fetchone()[0])["device_id"] == linked


def test_a_new_phone_tells_the_owners_other_phones_and_never_itself(harness):
    # 264: a phone that signs in for the first time is announced to the phones the owner already has, once, and the
    # phone that joined is never told about itself.
    api, client, _, _, _ = harness
    api.mobile.settings()  # the owner's config exists before the first link
    first = link(client, "Old phone").json()["device_id"]

    # The owner's first phone has nobody to tell, so nothing is queued and it reads nothing.
    assert client.get(EVENTS, headers={"x-beacon-device-id": first}).json()["events"] == []
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='device_linked'").fetchone()[0] == 0

    second = link(client, "New phone").json()["device_id"]

    # The phone already there hears about the new one, once, and the notice is a feed entry: it takes no alert push.
    events = client.get(EVENTS, headers={"x-beacon-device-id": first}).json()["events"]
    added = [event for event in events if event["kind"] == "device_linked"]
    assert len(added) == 1
    assert added[0]["reason"] == "New phone"
    # The phone builds the named line from its own translated template, so Hermes' line names no phone and says "Phones",
    # the page the app calls Phones (the review's must).
    assert (added[0]["title"], added[0]["body"]) == ("New phone added", "A phone signed in to your Hermes. Open Phones to review it.")
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT push FROM notices WHERE kind='device_linked'").fetchone()[0] == "none"
    # The phone that joined is never told about itself, and is not told about the phone that was already there either.
    assert client.get(EVENTS, headers={"x-beacon-device-id": second}).json()["events"] == []
    # Remove on the notice takes the phone that joined, also when two phones share a name.
    assert added[0]["linked_device"] == second
    assert all("linked_device" not in event for event in events if event["kind"] != "device_linked")
    # Neither phone is told which device a notice is not for: that column is the plugin's own.
    for event in events:
        assert "not_device" not in event
    # Linking a phone that is already there announces nothing.
    assert link(client, "New phone", device_id=second).status_code == 200
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='device_linked'").fetchone()[0] == 1


def test_a_profile_the_owner_does_not_have_still_writes_where_every_phone_polls(harness):
    # The review's nice-to-have: `beacon_profile` from the query string would write the notice into a profile no phone
    # polls, and nothing would report it. A real profile is still honoured.
    api, client, cfg, _, _ = harness
    cfg["profiles"] = ["default", "work"]
    api.mobile.settings()
    first = link(client, "Old phone").json()["device_id"]

    client.post(f"{LINK}?beacon_profile=nowhere", json={"device_name": "New phone"})
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT profile FROM notices WHERE kind='device_linked'").fetchone()[0] == "default"
    # The phone already there reads it: its feed polls every authorized profile.
    # Two profiles authorized, so the feed names the one it reads, as the app's own poll does.
    response = client.get(EVENTS, params={"profile": "default"}, headers={"x-beacon-device-id": first})
    assert response.status_code == 200, response.text
    events = response.json()["events"]
    assert [event["kind"] for event in events] == ["device_linked"]

    third = client.post(f"{LINK}?beacon_profile=work", json={"device_name": "Third phone"}).json()["device_id"]
    assert api.mobile.DEVICE_ID.fullmatch(third)
    with api.mobile.connect() as conn:
        assert sorted(row[0] for row in conn.execute("SELECT profile FROM notices WHERE kind='device_linked'")) == ["default", "work"]


def test_remove_all_other_phones_keeps_the_callers_phone(harness):
    """265: after a loss or a sale the owner removes phones one by one; one call removes the rest and keeps this one."""
    api, client, _, _, _ = harness
    kept = phone(client, "This phone")
    caller = {"x-beacon-device-id": kept["x-beacon-device-id"]}
    for name in ("Old phone", "Sold phone", "Spare"):
        assert link(client, name).status_code == 200
    assert len(client.get(DEVICES).json()["devices"]) == 4

    response = client.delete(DEVICES, headers=caller)

    assert response.status_code == 200, response.text
    assert response.json() == {"removed": 3}
    devices = client.get(DEVICES, headers=caller).json()["devices"]
    assert [device["device_id"] for device in devices] == [kept["x-beacon-device-id"]]
    assert client.get(DEVICES, headers=caller).json()["devices"][0]["name"] == "This phone"


def test_remove_all_other_phones_keeps_its_own_push_target_and_drops_theirs(harness):
    api, client, _, _, _ = harness
    kept = phone(client, "This phone")["x-beacon-device-id"]
    caller = {"x-beacon-device-id": kept}
    other = link(client, "Old phone").json()["device_id"]
    for device in (kept, other):
        assert client.post(TARGETS, json={"id": device, "token": device[-8:] * 5}, headers={"x-beacon-device-id": device}).status_code == 200

    assert client.delete(DEVICES, headers=caller).status_code == 200

    with api.mobile.connect() as conn:
        remaining = [row[0] for row in conn.execute("SELECT id FROM targets ORDER BY id")]
    assert remaining == [kept], "the phone that asked lost its calls and alerts, or a removed phone kept them"


def test_remove_all_other_phones_with_no_other_phone_removes_nothing(harness):
    _, client, _, _, _ = harness
    kept = phone(client, "This phone")["x-beacon-device-id"]

    response = client.delete(DEVICES, headers={"x-beacon-device-id": kept})

    assert response.status_code == 200, response.text
    assert response.json() == {"removed": 0}
    assert [device["device_id"] for device in client.get(DEVICES).json()["devices"]] == [kept]


def test_remove_all_other_phones_is_one_transaction(harness, monkeypatch):
    """A failure after the phone rows were marked removed leaves every phone in place, which only one transaction can do."""
    api, client, _, _, _ = harness
    kept = phone(client, "This phone")["x-beacon-device-id"]
    other = link(client, "Old phone").json()["device_id"]
    before = client.get(DEVICES).json()["devices"]
    real = api.mobile.connect

    @contextlib.contextmanager
    def failing():
        with real() as conn:
            execute_many = conn.executemany
            def explode(sql, rows):
                if sql.startswith("DELETE FROM targets"): raise RuntimeError("fixture: the second half of the removal failed")
                return execute_many(sql, rows)
            conn.executemany = explode
            yield conn

    monkeypatch.setattr(api.mobile, "connect", failing)
    with pytest.raises(RuntimeError):
        api.mobile.remove_other_devices("owner", kept)
    monkeypatch.setattr(api.mobile, "connect", real)

    assert client.get(DEVICES).json()["devices"] == before, "a half-applied removal left a phone removed and the rest listed"


def test_remove_all_other_phones_needs_the_phones_own_id(harness):
    _, client, _, _, _ = harness
    assert link(client, "Old phone").status_code == 200

    # The browser dashboard has no phone to keep, so it cannot ask for the others' removal.
    assert client.delete(DEVICES).status_code == 400
    removed = link(client, "Gone phone").json()["device_id"]
    assert client.delete(f"{DEVICES}/{removed}").status_code == 200
    # A phone Hermes already removed cannot keep itself.
    assert client.delete(DEVICES, headers={"x-beacon-device-id": removed}).status_code == 403
    assert len(client.get(DEVICES).json()["devices"]) == 1
