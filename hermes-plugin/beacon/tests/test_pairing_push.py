"""469: a pairing push carries only the safe request identity the phone may act on."""
import hashlib
import json
import sys
import time
from types import SimpleNamespace

from test_mobile import harness, phone


def pending(api, platform, entries):
    directory = api.mobile.home() / "platforms" / "pairing"
    directory.mkdir(parents=True, exist_ok=True)
    (directory / (platform + "-pending.json")).write_text(json.dumps(dict(entries)), encoding="utf-8")


def entry(request_id, user_id, user_name="Fixture Person"):
    return request_id, {
        "user_id": user_id,
        "user_name": user_name,
        "created_at": time.time(),
        "salt": "00" * 16,
        "hash": hashlib.sha256(b"fixture-salt" + b"ABCDEFGH").hexdigest(),
    }


def pushes(api, monkeypatch):
    sent = []
    messaging = SimpleNamespace(Message=lambda **kwargs: kwargs, AndroidConfig=lambda **kwargs: kwargs,
                                send=lambda message, app=None: sent.append(message))
    monkeypatch.setitem(sys.modules, "firebase_admin", SimpleNamespace(
        get_app=lambda name: object(), credentials=SimpleNamespace(), messaging=messaging))
    api.push("owner", "default")
    return [message["data"] for message in sent]


def test_same_platform_requests_stay_distinct_and_carry_only_the_safe_identity(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    cfg["firebase_credentials"] = "fixture-private-file"
    assert client.post("/api/plugins/beacon/mobile/notifications/targets",
                       json={"id": "device", "token": "fixture-synthetic-token-" + "x" * 24},
                       headers=phone(client)).status_code == 200
    first, second = "0123456789abcdef", "fedcba9876543210"
    pending(api, "telegram", [entry(first, "fixture-one"), entry(second, "fixture-two")])

    api.watch("owner", "basic", "default")
    requests = api.pairing_requests("default")
    assert {(row["platform"], row["request_id"]) for row in requests} == {("telegram", first), ("telegram", second)}

    data = pushes(api, monkeypatch)
    assert len(data) == 2
    assert {row["pairing_request_id"] for row in data} == {first, second}
    assert {row["pairing_platform"] for row in data} == {"telegram"}
    payload = json.dumps(data)
    assert "fixture-one" not in payload and "fixture-two" not in payload and "Fixture Person" not in payload
    assert "salt" not in payload.lower() and "hash" not in payload.lower() and "ABCDEFGH" not in payload

    # The same two pending requests announce nothing again.
    api.watch("owner", "basic", "default")
    assert len(pushes(api, monkeypatch)) == 0


def test_notice_detail_exposes_the_same_safe_identity_and_never_a_code(harness):
    api, _, _, _, _ = harness
    request_id = "abcdef0123456789"
    pending(api, "discord", [entry(request_id, "fixture-discord")])
    api.watch("owner", "basic", "default")
    with api.mobile.connect() as conn:
        row = dict(conn.execute("SELECT * FROM notices WHERE kind='pairing_request'").fetchone())
    wire = api.notice_wire(row, "owner")
    assert wire["pairing_platform"] == "discord"
    assert wire["pairing_request_id"] == request_id
    assert "fixture-discord" not in json.dumps(wire) and "salt" not in json.dumps(wire).lower()


def test_a_legacy_pending_row_fails_open_without_a_push(harness, monkeypatch):
    api, _, cfg, _, _ = harness
    cfg["firebase_credentials"] = "fixture-private-file"
    legacy = "1234567890abcdef", {"user_id": "fixture-legacy", "user_name": "Legacy", "created_at": time.time()}
    pending(api, "telegram", [legacy])

    assert api.pairing_requests("default") == []
    api.watch("owner", "basic", "default")
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices WHERE kind='pairing_request'").fetchone()[0] == 0
    assert pushes(api, monkeypatch) == []
