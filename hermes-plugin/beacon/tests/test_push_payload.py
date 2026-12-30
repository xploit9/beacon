"""310: a Firebase push names no owner and no profile in clear, and still carries what a 1.2.10 app reads.

The phone routes a push by `source_ref`, the HMAC it registered its target against (mobile.refs), so the account needs no name in
the payload. Everything else here is the fail-open half: a 1.2.10 app reads only these keys, so a phone from the previous release
keeps receiving every push this plugin sends.
"""
import json
import sys
import time
from types import SimpleNamespace

from test_mobile import harness, phone

# The keys Beacon 1.2.10 reads from an FCM data payload: `receivePush` and `keepConnectedPushData` of that release, and every call
# site that unpacks one. None of them is owner_id or profile.
LEGACY_READS = ("source_ref", "event_id", "conversation_ref", "kind", "activity_ref", "expires_at")


def register(harness, extra_profile=None):
    """A linked phone with a push target, and Firebase stubbed where the plugin sends."""
    api, client, cfg, _, _ = harness
    cfg["firebase_credentials"] = "fixture-private-file"
    profiles = ["default"] + ([extra_profile] if extra_profile else [])
    cfg["profiles"] = profiles
    for profile in profiles:
        assert client.post("/api/plugins/beacon/mobile/notifications/targets",
                           json={"id": "device-" + profile, "token": "fixture-synthetic-token-" + profile + "x" * 20,
                                 "profile": profile},
                           headers=phone(client)).status_code == 200
    return api, client


def push(api, monkeypatch, sent, owner="owner", profile="default"):
    messaging = SimpleNamespace(Message=lambda **kwargs: kwargs, AndroidConfig=lambda **kwargs: kwargs,
                                send=lambda message, app=None: sent.append(message))
    monkeypatch.setitem(sys.modules, "firebase_admin", SimpleNamespace(
        get_app=lambda name: object(), credentials=SimpleNamespace(), messaging=messaging))
    api.push(owner, profile)


def test_two_phones_get_one_preview_and_one_final_receipt_read(harness, monkeypatch):
    api, client = register(harness)
    assert client.post("/api/plugins/beacon/mobile/notifications/targets",
                       json={"id": "other", "token": "other-synthetic-" + "x" * 30},
                       headers=phone(client, "Other")).status_code == 200
    notice = api.mobile.invitation("owner", "default", "native-stored")
    previews, reads, sent = [], [], []
    preview = api.notice_preview
    monkeypatch.setattr(api, "notice_preview", lambda *args: previews.append(args) or preview(*args))
    with api.mobile.connect() as conn:
        conn.set_trace_callback(lambda sql: reads.append(1) if sql.startswith("SELECT") and "notice_deliveries" in sql else None)
        try:
            push(api, monkeypatch, sent)
        finally:
            conn.set_trace_callback(None)
        assert conn.execute("SELECT push FROM notices WHERE id=?", (notice,)).fetchone()[0] == "sent"
    assert len(sent) == 2 and sent[0]["data"] == sent[1]["data"]
    assert (len(previews), len(reads)) == (1, 3)  # one current receipt per phone, one final read


def test_replacing_a_target_during_send_leaves_the_notice_for_the_new_target(harness, monkeypatch):
    api, _ = register(harness)
    notice = api.mobile.invitation("owner", "default", "native-stored")
    def replace(message):
        with api.mobile.connect() as conn:
            conn.execute("UPDATE targets SET token=? WHERE token=?", ("new-synthetic-" + "x" * 30, message["token"]))
    push(api, monkeypatch, SimpleNamespace(append=replace))
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT push FROM notices WHERE id=?", (notice,)).fetchone()[0] == "pending"
        assert not conn.execute("SELECT 1 FROM notice_deliveries WHERE event=?", (notice,)).fetchone()
    sent = []
    push(api, monkeypatch, sent)
    assert [item["data"]["event_id"] for item in sent] == [notice]


def test_the_data_payload_carries_no_owner_and_no_profile(harness, monkeypatch):
    api, _ = register(harness)
    api.mobile.invitation("owner", "default", "native-stored")
    sent = []
    push(api, monkeypatch, sent)

    assert len(sent) == 1, "the push did not leave"
    data = sent[0]["data"]
    assert "owner_id" not in data and "profile" not in data
    # Google's servers carry the words, so neither the owner nor the profile may be among them in any field.
    carried = json.dumps(data)
    assert "owner" not in carried and "default" not in carried


def test_the_phone_routes_a_push_by_its_opaque_source_ref(harness, monkeypatch):
    api, _ = register(harness)
    api.mobile.invitation("owner", "default", "native-stored")
    sent = []
    push(api, monkeypatch, sent)

    data = sent[0]["data"]
    refs = api.mobile.refs("owner", "default", "native-stored")
    # The account is in the payload as the HMAC the phone registered its target against: the same value, so it maps back.
    assert data["source_ref"] == refs["source_ref"] and data["conversation_ref"] == refs["conversation_ref"]
    assert all(set(data[key]) <= set("0123456789abcdef") for key in ("source_ref", "conversation_ref"))


def test_a_1210_app_reads_every_key_it_needs(harness, monkeypatch):
    api, _ = register(harness)
    notice = api.mobile.invitation("owner", "default", "native-stored")
    sent = []
    push(api, monkeypatch, sent)

    data = sent[0]["data"]
    # Every key a 1.2.10 app unpacks is there; `activity_ref` is empty for an alert with no live card, as it always was.
    assert [key for key in LEGACY_READS if key not in data] == []
    assert data["activity_ref"] == ""
    assert data["event_id"] == notice and int(data["expires_at"]) > 0


def test_two_profiles_are_told_apart_without_their_names(harness, monkeypatch):
    api, _ = register(harness, extra_profile="work")
    now = api.time.time()
    with api.mobile.connect() as conn:
        for index, profile in enumerate(("default", "work")):
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires) VALUES(?,?,?,?,?,?,?)",
                         ("fixture-notice-" + str(index), "owner", profile, "clarify", "fixture-chat", now, now + 300))
    sent = []
    push(api, monkeypatch, sent, profile="default")
    push(api, monkeypatch, sent, profile="work")

    assert len(sent) == 2
    first, second = sent[0]["data"], sent[1]["data"]
    assert first["source_ref"] != second["source_ref"], "the phone cannot tell the profiles apart"
    carried = json.dumps(second)
    assert "work" not in carried and "default" not in carried


def test_routine_tick_completions_use_normal_priority_and_alerts_stay_high(harness, monkeypatch):
    api, _ = register(harness)
    now = time.time()
    cases = [
        ("fixture-loop", "completion", "loop", "normal", "loop"),
        ("fixture-heartbeat", "completion", "heartbeat", "normal", "heartbeat"),
        ("fixture-loop-complete", "completion", "loop_complete", "high", "loop_complete"),
        ("fixture-final", "completion", "", "high", None),
        ("fixture-tick-failure", "failure", "tick_failure", "high", "tick_failure"),
        ("fixture-failure", "failure", "", "high", None),
        ("fixture-approval", "approval", "", "high", None),
        ("fixture-clarify", "clarify", "", "high", None),
        ("fixture-result", "task_result", "Synthetic result", "high", None),
        ("fixture-working", "working", "", "normal", None),
        ("fixture-ended", "activity_end", "done", "normal", None),
    ]
    with api.mobile.connect() as conn:
        for event_id, kind, reason, _, _ in cases:
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,reason) VALUES(?,?,?,?,?,?,?,?)",
                         (event_id, "owner", "default", kind, "fixture-chat", now, now + 300, reason))
    sent = []
    push(api, monkeypatch, sent)
    by_event = {message["data"]["event_id"]: message for message in sent}
    assert set(by_event) == {case[0] for case in cases}
    for event_id, kind, reason, priority, tick in cases:
        message = by_event[event_id]
        assert message["android"]["priority"] == priority, event_id
        assert message["data"].get("tick") == tick, event_id


def test_a_push_checks_right_before_it_leaves_that_the_chat_is_still_the_owners(harness, monkeypatch):
    api, _ = register(harness)
    now = time.time()
    with api.mobile.connect() as conn:
        for name in ("first", "second"):
            conn.execute("INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,push) VALUES(?,'owner','default','failure','native-stored',?,?,'pending')",
                         (name, now, now + 900))
    sent = []
    def verify(*args):
        if sent: raise LookupError("not owned")
        return {}
    monkeypatch.setattr(api.native, "verify", verify)
    push(api, monkeypatch, sent)
    assert [message["data"]["event_id"] for message in sent] == ["first"]
