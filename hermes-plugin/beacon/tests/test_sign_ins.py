"""266: the last 50 sign-in lines from Hermes' own audit log, failures marked, no token fields.

Hermes writes `$HERMES_HOME/logs/dashboard-auth.log`, one JSON object per line, and strips token-like fields before the line
reaches disk (`hermes_cli/dashboard_auth/audit.py:1-4`, `:35-38`, path at `:63`). The plugin reads that file only, and drops
anything token-like a second time before it leaves.
"""
import json
from pathlib import Path

from test_mobile import harness  # noqa: F401  (the API harness fixture lives with the mobile tests)

ROUTE = "/api/plugins/beacon/security/sign-ins"


def write_log(home, lines):
    path = Path(home) / "logs" / "dashboard-auth.log"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(json.dumps(line) for line in lines) + "\n", encoding="utf-8")
    return path


def audit(index, event="login_success", **fields):
    return {"ts": f"2026-12-14T09:{index:02d}:00+00:00", "event": event, **fields}


def test_the_last_fifty_lines_come_back_with_failures_marked(harness):
    _, client, _, home, _ = harness
    lines = [audit(index, "login_failure" if index % 5 == 0 else "login_success", username=f"user{index}", ip="100.64.0.9")
             for index in range(60)]
    write_log(home, lines)

    sign_ins = client.get(ROUTE).json()["sign_ins"]

    assert len(sign_ins) == 50
    assert [entry["who"] for entry in sign_ins] == [f"user{index}" for index in range(10, 60)]
    assert sign_ins[0]["at"] == "2026-12-14T09:10:00+00:00"
    assert [entry["failed"] for entry in sign_ins] == [index % 5 == 0 for index in range(10, 60)]
    assert sign_ins[0]["detail"] == {"ip": "100.64.0.9"}


def test_no_token_field_survives_even_when_a_line_carries_one(harness):
    _, client, _, home, _ = harness
    write_log(home, [
        audit(1, "token_auth_success", access_token="secret-access", refresh_token="secret-refresh", cookie="sid=1",
              state="st", code="c", ticket="t", provider="basic", ip="100.64.0.10"),
        audit(2, "token_auth_failure", reason="expired", ip="100.64.0.11"),
    ])

    body = client.get(ROUTE).text
    for secret in ("secret-access", "secret-refresh", "sid=1", '"st"', '"c"', '"t"'):
        assert secret not in body
    entries = client.get(ROUTE).json()["sign_ins"]
    assert entries == [
        {"at": "2026-12-14T09:01:00+00:00", "event": "token_auth_success", "failed": False, "who": "",
         "detail": {"provider": "basic", "ip": "100.64.0.10"}},
        {"at": "2026-12-14T09:02:00+00:00", "event": "token_auth_failure", "failed": True, "who": "",
         "detail": {"reason": "expired", "ip": "100.64.0.11"}},
    ]


def test_a_missing_or_unreadable_log_is_an_empty_list(harness):
    _, client, _, home, _ = harness
    assert client.get(ROUTE).json() == {"sign_ins": []}
    path = Path(home) / "logs" / "dashboard-auth.log"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("not json\n{\"event\":\"logout\"}\n", encoding="utf-8")
    assert client.get(ROUTE).json() == {"sign_ins": [
        {"at": "", "event": "logout", "failed": False, "who": "", "detail": {}}]}
