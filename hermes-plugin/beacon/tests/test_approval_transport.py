"""Row 291: phone decisions ride the ordinary approval notice and stay bound to Hermes' exact request and digest."""
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace

import pytest
from test_mobile import harness  # noqa: F401 - pytest fixture


def _request(surface="cli", timeout=2.0, allow_session=True, allow_permanent=False,
             command="synthetic safe command", description="Synthetic approval request"):
    from hermes_cli.approval_transport import ApprovalRequest
    return ApprovalRequest.create(
        command=command, description=description, pattern_key="synthetic",
        pattern_keys=("synthetic",), session_key="synthetic-session", surface=surface,
        allow_session=allow_session, allow_permanent=allow_permanent, timeout_seconds=timeout,
    )


def _transport():
    return sys.modules["beacon_canonical_transport"]


def _wait_notice(api, request_id, timeout=2.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        with api.mobile.connect() as conn:
            row = conn.execute("SELECT * FROM notices WHERE id=?", ("transport-" + request_id,)).fetchone()
        if row is not None:
            return dict(row)
        time.sleep(0.01)
    raise AssertionError("transport did not create an approval notice")


def _notice(api, notice_id):
    with api.mobile.connect() as conn:
        row = conn.execute("SELECT * FROM notices WHERE id=?", (notice_id,)).fetchone()
    return dict(row) if row else None


def _start(api, request, ex, surface="cli"):
    from hermes_cli.approval_transport import invoke_approval_transport
    return ex.submit(
        invoke_approval_transport,
        lambda current: _transport().present_approval_transport(current, "default"),
        request, timeout_seconds=request.timeout_seconds + 1, poll_interval=0.02,
    )


@pytest.mark.parametrize("surface", ["cli", "gateway", "tui"])
def test_every_surface_presents_through_the_phone_notice_and_returns_its_correlated_answer(harness, surface):
    api, client, _, _, _ = harness
    request = _request(surface)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex, surface)
        row = _wait_notice(api, request.request_id)
        assert row["activity_key"] == row["id"] == "transport-" + request.request_id
        frame = _transport().approval_transport_pending(row)
        assert frame["id"] == request.request_id and frame["method"] == "approval"
        assert frame["params"] == {
            "request_id": request.request_id, "command": request.command, "description": request.description,
            "choices": list(request.allowed_choices),
        }
        assert _transport().approval_transport_answer(api.mobile, row, "once") is True
        result = future.result(timeout=2)
    assert result.choice == "once" and result.failure is None
    with api.mobile.connect() as conn:
        answered = dict(conn.execute("SELECT * FROM notices WHERE id=?", (row["id"],)).fetchone())
        ended = dict(conn.execute("SELECT * FROM notices WHERE id=?", ("settled-" + row["id"],)).fetchone())
    assert answered["state"] == "answered"
    assert ended["kind"] == "activity_end" and ended["activity_key"] == row["activity_key"]
    # A phone retry still gets the same settled answer without changing the choice.
    assert _transport().approval_transport_answer(api.mobile, row, "once") is True


def test_wrong_id_and_disallowed_choice_cannot_answer_the_request(harness):
    api, _, _, _, _ = harness
    request = _request(allow_session=True, allow_permanent=False)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex)
        row = _wait_notice(api, request.request_id)
        with pytest.raises(ValueError, match="expired or settled"):
            _transport().approval_transport_answer(api.mobile, {**row, "request_id": "f" * 32}, "once")
        with pytest.raises(ValueError, match="not offered"):
            _transport().approval_transport_answer(api.mobile, row, "always")
        assert future.done() is False
        assert _transport().approval_transport_answer(api.mobile, row, "deny") is True
        result = future.result(timeout=2)
    assert result.choice == "deny" and result.failure is None


def test_the_existing_notification_detail_and_answer_routes_handle_a_transport_approval(harness):
    api, client, _, _, _ = harness
    request = _request(timeout=2)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex)
        row = _wait_notice(api, request.request_id)
        route = "/api/plugins/beacon/mobile/notifications/events/" + row["id"]
        detail = client.get(route)
        assert detail.status_code == 200, detail.text
        body = detail.json()
        assert body["kind"] == "approval" and body["state"] == "pending"
        assert body["request_id"] == request.request_id
        assert [action["value"] for action in body["actions"]] == list(request.allowed_choices)
        assert "synthetic safe command" in body["preview"]["body"]
        wrong = client.post(route + "/answer", json={"answer": "once", "request_id": "f" * 32})
        assert wrong.status_code == 409
        assert future.done() is False
        answered = client.post(route + "/answer", json={"answer": "session", "request_id": request.request_id})
        assert answered.status_code == 200, answered.text
        result = future.result(timeout=2)
    assert result.choice == "session" and result.failure is None


def test_timeout_expires_the_notice_and_reports_failure(harness):
    api, _, _, _, _ = harness
    request = _request(timeout=0.05)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex)
        row = _wait_notice(api, request.request_id)
        result = future.result(timeout=2)
    assert result.choice == "deny" and result.failure in ("error", "timeout")
    assert _notice(api, row["id"])["state"] == "expired"
    ended = _notice(api, "settled-" + row["id"])
    assert ended["kind"] == "activity_end" and ended["activity_key"] == row["id"]
    kept = _transport()._approval_transport_load(api.mobile, request.request_id)
    assert kept["state"] == "expired" and not {"command", "description"} & set(kept)


@pytest.mark.parametrize("field", ["owner_id", "scheduled_callback_conversation_id"])
def test_missing_transport_setup_reports_failure_not_a_user_denial(harness, field):
    api, _, cfg, _, _ = harness
    cfg[field] = ""
    request = _request(timeout=0.2)
    from hermes_cli.approval_transport import invoke_approval_transport
    result = invoke_approval_transport(
        lambda current: _transport().present_approval_transport(current, "default"),
        request, timeout_seconds=1, poll_interval=0.02,
    )
    assert result.choice == "deny" and result.failure is not None
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices").fetchone()[0] == 0


def test_host_interrupt_denies_without_answering():
    from hermes_cli.approval_transport import invoke_approval_transport
    result = invoke_approval_transport(lambda request: None, _request(), timeout_seconds=1,
                                       is_interrupted=lambda: True, poll_interval=0.01)
    assert result.choice == "deny" and result.failure == "interrupted"


def test_a_new_request_never_reuses_an_old_answer(harness):
    api, _, _, _, _ = harness
    first = _request()
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, first, ex)
        row = _wait_notice(api, first.request_id)
        assert _transport().approval_transport_answer(api.mobile, row, "deny") is True
        assert future.result(timeout=2).choice == "deny"
    second = _request()
    assert second.request_id != first.request_id
    assert _transport().approval_transport_pending(row) is None
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, second, ex)
        row = _wait_notice(api, second.request_id)
        assert row["id"] != "transport-" + first.request_id
        assert _transport().approval_transport_pending(row) is not None
        assert _transport().approval_transport_answer(api.mobile, row, "deny") is True
        assert future.result(timeout=2).choice == "deny"


def test_registration_is_guarded_on_older_hermes(harness):
    api, _, _, _, _ = harness  # load the shared transport module
    registration = _transport()
    seen = []
    hooks = []
    ctx = SimpleNamespace(profile_name="default", register_approval_transport=lambda name, present: seen.append((name, present)),
                          register_hook=lambda name, callback: hooks.append((name, callback)))
    assert registration.register_approval_transport(ctx) is True
    assert seen[0][0] == "beacon" and callable(seen[0][1])
    assert hooks[0][0] == "post_approval_response" and callable(hooks[0][1])
    assert registration.register_approval_transport(SimpleNamespace()) is False


def test_an_empty_captured_profile_reports_failure_instead_of_falling_back(harness):
    api, _, _, _, _ = harness
    with pytest.raises(RuntimeError, match="Hermes profile is unavailable"):
        _transport().present_approval_transport(_request(timeout=0.05), "")
    with api.mobile.connect() as conn:
        assert conn.execute("SELECT COUNT(*) FROM notices").fetchone()[0] == 0


def test_a_host_interrupt_hook_ends_a_pending_wait_and_posts_the_ended_notice(harness):
    api, _, _, _, _ = harness
    from hermes_cli.approval_transport import invoke_approval_transport
    seen, hooks = {}, {}
    ctx = SimpleNamespace(
        profile_name="default",
        register_approval_transport=lambda name, present: seen.setdefault(name, present),
        register_hook=lambda name, callback: hooks.setdefault(name, callback),
    )
    assert _transport().register_approval_transport(ctx) is True
    assert callable(hooks.get("post_approval_response"))
    request = _request(timeout=3.0)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = ex.submit(invoke_approval_transport, seen["beacon"], request, timeout_seconds=4, poll_interval=0.02)
        row = _wait_notice(api, request.request_id)
        hooks["post_approval_response"](surface="cli", choice="transport_interrupted", request_id=request.request_id)
        hooks["post_approval_response"](surface="transport:beacon", choice="once", request_id=request.request_id)
        assert _notice(api, row["id"])["state"] == "pending"
        started = time.monotonic()
        hooks["post_approval_response"](surface="transport:beacon", choice="transport_interrupted", request_id=request.request_id)
        result = future.result(timeout=2)
        assert time.monotonic() - started < 2
    assert result.choice == "deny" and result.failure is not None
    assert _notice(api, row["id"])["state"] == "expired"
    ended = _notice(api, "settled-" + row["id"])
    assert ended["kind"] == "activity_end" and ended["activity_key"] == row["id"]


def test_an_answer_just_before_expiry_is_sent_instead_of_reported_expired(harness):
    api, _, _, _, _ = harness
    request = _request(timeout=2.4)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex)
        row = _wait_notice(api, request.request_id)
        while time.time() < row["expires"] - 0.35:
            time.sleep(0.01)
        assert _transport().approval_transport_answer(api.mobile, row, "once") is True
        result = future.result(timeout=3)
    assert result.choice == "once" and result.failure is None
    assert _notice(api, row["id"])["state"] == "answered"


def test_registered_transport_keeps_its_profile_on_a_fresh_thread(harness, monkeypatch, tmp_path):
    api, _, cfg, _, _ = harness
    cfg["profiles"] = ["default", "work"]
    monkeypatch.setenv("HERMES_HOME", str(tmp_path))
    seen = {}
    ctx = SimpleNamespace(profile_name="work", register_approval_transport=lambda name, present: seen.setdefault(name, present))
    assert _transport().register_approval_transport(ctx) is True
    ctx.profile_name = "default"
    request = _request(timeout=0.2)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = ex.submit(seen["beacon"], request)
        row = _wait_notice(api, request.request_id)
        assert row["profile"] == "work"
        assert _transport().approval_transport_answer(api.mobile, row, "deny") is True
        decision = future.result(timeout=2)
    assert decision.choice == "deny" and decision.request_id == request.request_id


def test_a_command_over_the_preview_bound_has_a_full_review_path(harness):
    api, client, _, _, _ = harness
    command = "echo " + "x" * 700
    request = _request(timeout=2, command=command)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex)
        row = _wait_notice(api, request.request_id)
        route = "/api/plugins/beacon/mobile/notifications/events/" + row["id"]
        detail = client.get(route).json()
        assert detail["preview"]["complete"] is False
        assert [action["value"] for action in detail["actions"]] == ["deny"]
        pending = client.get("/api/plugins/beacon/mobile/transport-approvals", params={"session_id": row["conversation"]})
        assert pending.status_code == 200, pending.text
        shown = pending.json()["pending"]
        assert shown["approval_id"] == request.request_id and shown["command"] == command
        assert shown["choices"] == list(request.allowed_choices)
        answered = client.post(route + "/answer", json={"answer": "once", "request_id": request.request_id})
        assert answered.status_code == 200, answered.text
        result = future.result(timeout=2)
    assert result.choice == "once" and result.failure is None


def test_text_changed_by_redaction_is_shown_redacted_in_full_and_answered(harness, monkeypatch):
    api, client, _, _, _ = harness
    command = "curl https://synthetic-user:synthetic-pass@example.com/path"
    monkeypatch.setattr(sys.modules["agent.redact"], "redact_sensitive_text", lambda value, **kwargs: value.replace("synthetic-pass", "***"))
    request = _request(timeout=2, command=command)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex)
        row = _wait_notice(api, request.request_id)
        route = "/api/plugins/beacon/mobile/notifications/events/" + row["id"]
        detail = client.get(route).json()
        assert detail["preview"]["complete"] is False
        pending = client.get("/api/plugins/beacon/mobile/transport-approvals", params={"session_id": row["conversation"]})
        assert pending.status_code == 200, pending.text
        shown = pending.json()["pending"]
        assert "synthetic-pass" not in shown["command"] and shown["command"] != command
        assert "example.com/path" in shown["command"]
        answered = client.post(route + "/answer", json={"answer": "once", "request_id": request.request_id})
        assert answered.status_code == 200, answered.text
        result = future.result(timeout=2)
    assert result.choice == "once" and result.failure is None


def test_the_public_answer_route_accepts_the_same_transport_answer_twice(harness):
    api, client, _, _, _ = harness
    request = _request(timeout=2)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex)
        row = _wait_notice(api, request.request_id)
        route = "/api/plugins/beacon/mobile/notifications/events/" + row["id"]
        body = {"answer": "once", "request_id": request.request_id}
        first = client.post(route + "/answer", json=body)
        assert first.status_code == 200, first.text
        second = client.post(route + "/answer", json=body)
        assert second.status_code == 200, second.text
        assert second.json()["status"] == "answered"
        conflict = client.post(route + "/answer", json={"answer": "deny", "request_id": request.request_id})
        assert conflict.status_code == 409
        result = future.result(timeout=2)
    assert result.choice == "once" and result.failure is None


def test_settle_expired_ends_a_transport_notice_left_behind_by_a_restart(harness):
    api, _, _, _, _ = harness
    observers = sys.modules["beacon_observers"]
    request = _request(timeout=0.25)
    with ThreadPoolExecutor(max_workers=1) as ex:
        future = _start(api, request, ex)
        row = _wait_notice(api, request.request_id)
        with api.mobile.connect() as conn:
            conn.execute("UPDATE notices SET expires=? WHERE id=?", (time.time() - 1, row["id"]))
        observers.settle_expired(api.mobile, "owner", "default")
        assert _notice(api, row["id"])["state"] == "settled"
        ended = _notice(api, "settled-" + row["id"])
        assert ended["kind"] == "activity_end" and ended["activity_key"] == row["id"]
        result = future.result(timeout=2)
    assert result.choice == "deny" and result.failure in ("error", "timeout")


def test_a_beacon_viewer_transport_approval_posts_only_one_phone_notice(harness, monkeypatch):
    api, _, cfg, _, _ = harness
    observers = sys.modules["beacon_observers"]
    principal = 'auth:v1:["basic","https://issuer.example","owner"]'
    monkeypatch.setattr(api.native, "current_principal", lambda *args, **kwargs: principal)
    monkeypatch.setattr(api.native, "profile_fingerprint", lambda profile: "f" * 64)
    monkeypatch.setattr(api.mobile, "native_conversation", lambda *args, **kwargs: {"kind": "canonical", "principal": principal})
    from gateway.session_ingress import viewer_turn

    class Stream:
        execution = {"authority_epoch": 1, "execution_generation": 1, "admission_id": "synthetic"}
        lock = threading.Lock()

    live = SimpleNamespace(event_stream=Stream(), controls=SimpleNamespace(snapshot=lambda session, generation: ()))
    # Long enough that a loaded PC cannot expire it before the test answers deny itself.
    request = _request(timeout=5)
    token = viewer_turn.set(live)
    try:
        with ThreadPoolExecutor(max_workers=1) as ex:
            future = _start(api, request, ex)
            row = _wait_notice(api, request.request_id)
            observers.human_input(api.mobile, api.native, cfg, "default", kind="approval",
                                  request_id=request.request_id, session_id=row["conversation"])
            with api.mobile.connect() as conn:
                ids = [r[0] for r in conn.execute("SELECT id FROM notices ORDER BY seq")]
            assert ids == [row["id"]]
            observers.human_input_resolved(api.mobile, cfg, "default", request_id=request.request_id)
            assert _transport().approval_transport_answer(api.mobile, row, "deny") is True
            result = future.result(timeout=2)
    finally:
        viewer_turn.reset(token)
    assert result.choice == "deny" and result.failure is None
