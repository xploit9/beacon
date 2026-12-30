"""243: "Someone new wants to talk to your Hermes."

Hermes holds a pending pairing request for every stranger who writes to the bot on Telegram, Discord and their like
(`gateway/pairing.py:507` `generate_code`, `:588` `list_pending`); only its dashboard or CLI can approve it. The plugin reads those
pending files, in the directory Hermes' own resolver names (`hermes_constants.py:557`), and raises one notice per new request id.
A request already announced, or one Hermes itself would not approve, says nothing. The DM'd code is never in those files.
"""
import hashlib
import json
import re
import sys
import time
from types import SimpleNamespace

from test_mobile import harness, phone


def pending(api, platform, entries=None):
    """One platform's pending file, written where Hermes keeps it (`gateway/pairing.py:364` `_pending_path`)."""
    directory = api.mobile.home() / "platforms" / "pairing"
    directory.mkdir(parents=True, exist_ok=True)
    (directory / (platform + "-pending.json")).write_text(json.dumps(entries if entries is not None else {}), encoding="utf-8")
    return directory


def entry(api, request_id="0123456789abcdef", created=None, user_id="fixture-stranger", user_name="Fixture Person", hashed=True):
    row = {"user_id": user_id, "user_name": user_name, "created_at": time.time() if created is None else created}
    if hashed:
        row["salt"] = "00" * 16
        row["hash"] = hashlib.sha256(b"fixture-salt" + b"ABCDEFGH").hexdigest()
    return request_id, row


def notices_of(api, kind="pairing_request"):
    with api.mobile.connect() as conn:
        return [dict(row) for row in conn.execute("SELECT * FROM notices WHERE kind=? ORDER BY seq", (kind,))]


def send_push(api, monkeypatch):
    sent = []
    messaging = SimpleNamespace(Message=lambda **kwargs: kwargs, AndroidConfig=lambda **kwargs: kwargs,
                                send=lambda message, app=None: sent.append(message))
    monkeypatch.setitem(sys.modules, "firebase_admin", SimpleNamespace(
        get_app=lambda name: object(), credentials=SimpleNamespace(), messaging=messaging))
    api.push("owner", "default")
    assert len(sent) == 1
    return sent[0]["data"]


def test_a_new_pending_pairing_request_sends_one_push(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    cfg["firebase_credentials"] = "fixture-private-file"
    assert client.post("/api/plugins/beacon/mobile/notifications/targets",
                       json={"id": "device", "token": "fixture-synthetic-token-" + "x" * 24},
                       headers=phone(client)).status_code == 200
    pending(api, "telegram", dict([entry(api)]))

    api.watch("owner", "basic", "default")

    rows = notices_of(api)
    assert len(rows) == 1 and rows[0]["push"] == "pending"
    assert rows[0]["reason"] == "telegram", "the notice says which platform, and nothing about the stranger"
    assert rows[0]["conversation"] == ""

    data = send_push(api, monkeypatch)
    assert data["kind"] == "pairing_request" and data["event_id"] == rows[0]["id"]
    # The alert names no stranger and carries no code.
    assert "fixture-stranger" not in json.dumps(data) and "Fixture Person" not in json.dumps(data)


def test_a_chat_less_pairing_push_is_routed_by_a_ref_of_its_own(harness, monkeypatch):
    """Must 1 (review 16 Dec): the push and the detail read must carry one ref the phone can route.

    A pairing request is about no chat, so its ref is the notice's own id. Before this, both sides sent no `conversation_ref`
    at all and the phone dropped the push (`pushRoute` refuses an empty ref), so the owner never heard the request."""
    api, client, cfg, _, _ = harness
    cfg["firebase_credentials"] = "fixture-private-file"
    assert client.post("/api/plugins/beacon/mobile/notifications/targets",
                       json={"id": "device", "token": "fixture-synthetic-token-" + "x" * 24},
                       headers=phone(client)).status_code == 200
    pending(api, "telegram", dict([entry(api)]))
    api.watch("owner", "basic", "default")
    row = notices_of(api)[0]

    push_ref = send_push(api, monkeypatch).get("conversation_ref", "")
    read_ref = api.notice_wire(row, "owner").get("conversation_ref", "")
    assert re.fullmatch(r"[0-9a-f]{64}", push_ref or ""), f"the push carries no routable ref ({push_ref!r})"
    assert push_ref == read_ref, "the push and its detail read disagree about which notice this is"


def test_a_new_phone_notice_is_routed_by_a_ref_of_its_own(harness):
    api, client, _, _, _ = harness
    first = phone(client, "Old phone")
    second = phone(client, "New phone")
    endpoint = "/api/plugins/beacon/mobile/notifications/events"

    event, = client.get(endpoint, headers=first).json()["events"]
    assert event["kind"] == "device_linked" and event["conversation_id"] == ""
    ref = event.get("conversation_ref", "")
    assert re.fullmatch(r"[0-9a-f]{64}", ref), "the new-phone event carries no routable ref"
    assert client.get(f"{endpoint}/{event['event_id']}", headers=first).json()["conversation_ref"] == ref
    assert client.get(endpoint, headers=second).json()["events"] == []


def test_the_same_pairing_request_announces_nothing_the_second_time(harness):
    api, _, _, _, _ = harness
    pending(api, "telegram", dict([entry(api)]))

    assert len(api.mobile.note_pairing_requests("owner", "default", api.pairing_requests())) == 1
    assert api.mobile.note_pairing_requests("owner", "default", api.pairing_requests()) == []
    assert len(notices_of(api)) == 1

    # A second stranger on the same platform is a new request, and says so once.
    pending(api, "telegram", dict([entry(api), entry(api, request_id="fedcba9876543210", user_id="fixture-other")]))
    assert len(api.mobile.note_pairing_requests("owner", "default", api.pairing_requests())) == 1
    assert len(notices_of(api)) == 2


def test_a_request_hermes_would_not_approve_says_nothing(harness):
    api, _, _, _, _ = harness
    old = entry(api, request_id="1111111111111111", created=time.time() - 2 * 3600)[1]
    legacy = {"user_id": "fixture-legacy", "user_name": "Legacy", "created_at": time.time()}
    pending(api, "telegram", {"2222222222222222": old, "3333333333333333": legacy})

    assert api.pairing_requests() == []
    assert api.mobile.note_pairing_requests("owner", "default", []) == []
    assert notices_of(api) == []


def test_a_hermes_without_the_pairing_store_says_nothing(harness):
    api, _, _, _, _ = harness

    # Nothing has ever written to the bot: no directory, no requests, and nothing is created by reading it.
    assert api.pairing_requests() == []
    assert not (api.mobile.home() / "platforms" / "pairing").exists(), "reading Hermes' pairing store must not create it"
    api.watch("owner", "basic", "default")
    assert notices_of(api) == []


def test_the_working_pairing_directory_is_read_too(harness):
    """An install whose data still sits in the older `pairing/` folder (`get_hermes_dir` keeps a populated legacy folder)."""
    api, _, _, _, _ = harness
    legacy = api.mobile.home() / "pairing"
    legacy.mkdir(parents=True, exist_ok=True)
    (legacy / "discord-pending.json").write_text(json.dumps(dict([entry(api)])), encoding="utf-8")

    assert [request["platform"] for request in api.pairing_requests()] == ["discord"]

def profile_pending(api, profile, platform, entries):
    """A profile gateway's own store: `PairingStore(profile=…)` resolves its home through `get_profile_dir`."""
    directory = api.mobile.home() / "profiles" / profile / "platforms" / "pairing"
    directory.mkdir(parents=True, exist_ok=True)
    (directory / (platform + "-pending.json")).write_text(json.dumps(entries), encoding="utf-8")
    return directory


def test_a_profiles_own_gateway_is_read_and_filed_under_that_profile(harness):
    """Should 11: Hermes keeps a profile gateway's requests in that profile's home (`gateway/pairing.py:344-351`). Reading only the
    launch home's store announced nothing for an owner whose gateways run per profile, and filed it under the wrong profile."""
    api, _, _, _, _ = harness
    profile_pending(api, "work", "telegram", dict([entry(api)]))
    # The launch home's store says nothing about this profile's gateway, so it must not be announced twice or under "work".
    pending(api, "discord", dict([entry(api, request_id="aaaabbbbccccdddd")]))

    assert api.pairing_requests("work") == [{"platform": "telegram", "request_id": "0123456789abcdef", "key": "telegram:0123456789abcdef"}]

    api.watch("owner", "basic", "work")

    rows = notices_of(api)
    assert [(row["profile"], row["reason"]) for row in rows] == [("work", "telegram")], rows
    # A request the launch store holds stays the launch profile's business.
    assert api.pairing_requests("default") == [{"key": "discord:aaaabbbbccccdddd", "platform": "discord", "request_id": "aaaabbbbccccdddd"}]
