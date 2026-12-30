import functools
import importlib.util
import inspect
import json
from contextlib import nullcontext
from pathlib import Path
from types import SimpleNamespace
import sys


SPEC = importlib.util.spec_from_file_location("lists_b2_admin_api", Path(__file__).resolve().parents[1] / "admin_api.py")
api = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(api)


def install_modules(monkeypatch, runtime, definition, rows=None):
    monkeypatch.setitem(
        sys.modules,
        "hermes_cli.web_server_profiles",
        SimpleNamespace(_config_profile_scope=lambda profile: nullcontext()),
    )
    monkeypatch.setitem(
        sys.modules,
        "hermes_cli.runtime_provider",
        SimpleNamespace(resolve_runtime_provider=lambda **values: runtime),
    )
    monkeypatch.setitem(
        sys.modules,
        "providers",
        SimpleNamespace(get_provider_profile=lambda provider: definition),
    )
    payload = json.dumps({"data": rows or []}).encode()

    class Stream:
        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def raise_for_status(self):
            return None

        def iter_bytes(self):
            yield payload

    class Client:
        def __init__(self, **kwargs):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def stream(self, method, url, headers):
            return Stream()

    monkeypatch.setitem(sys.modules, "httpx", SimpleNamespace(HTTPError=Exception, Client=Client))


def test_provider_declared_efforts_are_canonical_and_declared_true(monkeypatch):
    definition = SimpleNamespace(supported_reasoning_efforts=lambda model: ["ultra", "low", "medium", "max", "high", "xhigh", "minimal"])
    install_modules(monkeypatch, {"provider": "fixture", "base_url": ""}, definition)
    result = api.model_capabilities("default", "", "fixture-model")
    assert result == {
        "model": "fixture-model",
        "provider": "fixture",
        "reasoning_options": ["minimal", "low", "medium", "high", "xhigh", "max", "ultra"],
        "reasoning_known": True,
        "reasoning_efforts_declared": True,
        "can_disable_reasoning": None,
    }


def test_live_capability_preserves_false_and_null_disable_facts(monkeypatch):
    rows = [
        {"id": "fixture-row", "capabilities": {"reasoning_effort": ["low", "high"], "can_disable_reasoning": False}},
        {"id": "fixture-absent", "capabilities": {"reasoning_effort": ["medium"]}},
    ]
    install_modules(monkeypatch, {"provider": "fixture", "base_url": "https://catalog.example/v1"}, None, rows)
    disabled = api.model_capabilities("default", "", "fixture-row")
    assert disabled["reasoning_options"] == ["low", "high"]
    assert disabled["reasoning_known"] is True
    assert disabled["reasoning_efforts_declared"] is True
    assert disabled["can_disable_reasoning"] is False
    absent = api.model_capabilities("default", "", "fixture-absent")
    assert absent["reasoning_efforts_declared"] is True
    assert absent["can_disable_reasoning"] is None


def test_unsupported_unknown_and_old_provider_fail_open(monkeypatch):
    install_modules(monkeypatch, {"provider": "fixture", "base_url": ""}, SimpleNamespace())
    old = api.model_capabilities("default", "", "fixture-model")
    assert old["reasoning_options"] == []
    assert old["reasoning_known"] is False
    assert old["reasoning_efforts_declared"] is False
    assert old["can_disable_reasoning"] is None

    definition = SimpleNamespace(supported_reasoning_efforts=lambda model: None if model == "unknown" else ["low"])
    install_modules(monkeypatch, {"provider": "fixture", "base_url": ""}, definition)
    unknown = api.model_capabilities("default", "", "unknown")
    assert unknown["reasoning_options"] == []
    assert unknown["reasoning_known"] is False
    assert unknown["reasoning_efforts_declared"] is False

    rows = [{"id": "fixture-row", "supports_reasoning_effort": False, "capabilities": {"can_disable_reasoning": True}}]
    install_modules(monkeypatch, {"provider": "fixture", "base_url": "https://catalog.example/v1"}, None, rows)
    unsupported = api.model_capabilities("default", "", "fixture-row")
    assert unsupported["reasoning_options"] == []
    assert unsupported["reasoning_known"] is True
    assert unsupported["reasoning_efforts_declared"] is False
    assert unsupported["can_disable_reasoning"] is True

def test_fallback_uses_the_effective_route_ladder(monkeypatch):
    runtime = {"provider": "openai-codex", "api_mode": "codex_responses", "base_url": ""}
    install_modules(monkeypatch, runtime, SimpleNamespace())
    def accepted(provider, model, mode, base):
        assert (provider, model, mode, base) == ("openai-codex", "fixture-model", "codex_responses", "")
        return ("low", "medium", "high", "xhigh", "max", "persistent")

    monkeypatch.setitem(sys.modules, "agent.reasoning_effort", SimpleNamespace(
        OPENAI_COMPAT_WIRE_EFFORTS=("low", "medium", "high", "minimal"),
        route_supported_efforts=accepted,
        offered_effort_levels=lambda *args: ("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent"),
    ))
    result = api.model_capabilities("default", "named-fixture", "fixture-model")
    assert result["reasoning_options"] == ["none", "low", "medium", "high", "xhigh", "max", "persistent"]
    assert result["reasoning_known"] and result["reasoning_efforts_declared"]


def test_effective_api_mode_reaches_the_real_offer_function(monkeypatch):
    from agent import reasoning_effort

    provider, model, mode = "openai-codex", "gpt-5.3-codex", "codex_app_server"
    install_modules(monkeypatch, {"provider": provider, "api_mode": mode, "base_url": ""}, SimpleNamespace())
    monkeypatch.setattr(reasoning_effort, "explicit_route_efforts", lambda *args: ())
    real_offer = reasoning_effort.offered_effort_levels
    supports_mode = "api_mode" in inspect.signature(real_offer).parameters
    calls = []

    @functools.wraps(real_offer)
    def offered(*args, **kwargs):
        calls.append(inspect.signature(real_offer).bind(*args, **kwargs).arguments)
        return real_offer(*args, **kwargs)

    monkeypatch.setattr(reasoning_effort, "offered_effort_levels", offered)
    facts = api.model_capabilities("default", provider, model)
    expected = real_offer(provider, model, "", **({"api_mode": mode} if supports_mode else {}))
    accepted = set(reasoning_effort.route_supported_efforts(provider, model, mode, ""))
    assert facts["reasoning_options"] == [level for level in expected if level == "none" or level in accepted - {"ultra"}]
    assert [call.get("api_mode") for call in calls] == [mode if supports_mode else None]
