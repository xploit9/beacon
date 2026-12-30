"""Row 141: a proactive alert carries the id of the rule that actually matched, never a default placeholder."""
import json
import sys
import time
from datetime import datetime, timezone
from types import SimpleNamespace

from test_mobile import harness  # noqa: F401 - pytest fixture


def _insert_alert(api, notice_id, conversation, rule):
    now = time.time()
    with api.mobile.connect() as conn:
        conn.execute(
            "INSERT INTO notices(id,owner,profile,kind,conversation,created,expires,reason) VALUES(?,?,?,?,?,?,?,?)",
            (notice_id, "owner", "default", "task_result", conversation, now, now + 300, "Synthetic alert"),
        )
        conn.execute("INSERT INTO meta(key,value) VALUES(?,?)",
                     (api.proactive.EMAIL_NOTICE_PREFIX + notice_id, str(now).encode()))
        if rule is not None:
            conn.execute("INSERT INTO meta(key,value) VALUES(?,?)",
                         (api.proactive.EMAIL_RULE_PREFIX + notice_id, json.dumps(rule).encode()))


def test_email_alerts_exposes_only_a_real_matched_rule_id(harness):
    api, _, _, _, _ = harness
    matched = "a" * 32
    _insert_alert(api, "b" * 32, "assistant-chat", {"created": 1, "source": "github", "rule_id": matched})
    _insert_alert(api, "c" * 32, "assistant-chat", {"created": 1, "source": "email", "rule_id": "default"})
    _insert_alert(api, "d" * 32, "assistant-chat", {"created": 1, "source": "email"})

    alerts = {alert["notice_id"]: alert for alert in api.proactive.email_alerts(
        api.mobile, "owner", "default", "assistant-chat")["alerts"]}
    assert alerts["b" * 32]["rule_id"] == matched
    assert "rule_id" not in alerts["c" * 32]
    assert "rule_id" not in alerts["d" * 32]


def test_a_notify_alert_stores_and_returns_its_matching_rule_id(harness, monkeypatch):
    api, _, cfg, _, _ = harness
    proactive, observers = api.proactive, sys.modules["beacon_observers"]
    setup = {**proactive.default_setup(), "quiet_start": "00:00", "quiet_end": "00:00"}
    for key, value in (("setup", json.dumps(setup)), ("enabled", "1"), ("setup_complete", "1")):
        proactive._meta_set(api.mobile, proactive._key("owner", "default", key), value)
    rule = {"id": "a" * 32, "text": "Release needs a decision", "action": "notify", "signal": "github",
            "night": False, "enabled": True, "created_at": time.time()}
    proactive._meta_set(api.mobile, proactive._key("owner", "default", "requests"), json.dumps([rule]))
    now = datetime(2026, 10, 20, 12, tzinfo=timezone.utc)
    monkeypatch.setattr(observers, "time", SimpleNamespace(time=lambda: now.timestamp()))
    assert observers.source_observed(api.mobile, cfg, "default", "watch-run", "mcp__github__get_issue",
                                     {"id": "issue-1"}, "ok")
    result = observers.event_notice(api.mobile, api.native, cfg, "default", "watch-run", {
        "source": "github", "item_id": "issue-1", "reason": "Release needs a decision", "request_id": rule["id"],
    }, now)
    assert result["status"] == "notified"
    with api.mobile.connect() as conn:
        stored = json.loads(conn.execute(
            "SELECT value FROM meta WHERE key=?", (proactive.EMAIL_RULE_PREFIX + result["event_id"],)).fetchone()[0])
    assert stored["rule_id"] == rule["id"]
    alerts = proactive.email_alerts(api.mobile, "owner", "default", "assistant-chat")["alerts"]
    assert alerts[0]["notice_id"] == result["event_id"]
    assert alerts[0]["rule_id"] == rule["id"]
