"""Owner-only Hermes settings read: closed keys, profile scope and fail-open behavior."""
import asyncio
import json
import os
import sys
from copy import deepcopy
from pathlib import Path

import pytest

from test_mobile import harness

PATH = "/api/plugins/beacon/mobile/hermes-settings"

AUX = (
    "vision", "compression", "approval", "mcp", "title_generation", "review", "voice_chat",
    "triage_specifier", "kanban_decomposer", "profile_describer", "curator",
)
HELPERS = (
    "auxiliary.goal_judge", "auxiliary.memory_query_rewrite", "auxiliary.tts_audio_tags",
    "auxiliary.group_router", "auxiliary.monitor", "auxiliary.moa_reference", "auxiliary.moa_aggregator",
)


def expected_keys():
    keys = {
        "model.default", "model.provider", "model.context_length",
        "auxiliary.background_review.enabled", "auxiliary.background_review.provider", "auxiliary.background_review.model",
        "delegation.model", "delegation.provider", "delegation.reasoning_effort",
        "delegation.max_concurrent_children", "delegation.max_spawn_depth", "delegation.subagent_auto_approve",
        "fallback_providers",
        "cron.model", "cron.model_provider", "cron.catch_up_missed", "cron.allow_agent_scheduling",
        "agent.service_tier", "agent.reasoning_effort", "agent.max_turns", "agent.text_verbosity",
        "agent.image_input_mode", "agent.clarify_timeout", "image_gen.model", "video_gen.model",
        "moa.default_preset", "moa.save_traces", "moa.privacy_filter", "moa.presets",
        "display.personality", "display.memory_notifications", "display.show_reasoning", "display.busy_input_mode",
        "display.prompt_suggestions",
        "display.interim_assistant_messages", "display.background_process_notifications", "display.show_cost",
        "timezone", "goals.max_turns", "personalities", "human_delay.mode",
        "memory.memory_enabled", "memory.user_profile_enabled", "memory.write_approval",
        "memory.memory_char_limit", "memory.user_char_limit", "memory.provider", "memory.nudge_interval",
        "compression.enabled", "compression.threshold", "compression.target_ratio", "compression.protect_last_n",
        "compression.tail_mode", "compression.idle_compact_after_seconds", "prompt_caching.cache_ttl",
        "web.search_backend", "web.extract_backend", "skills.write_approval", "checkpoints.enabled",
        "tools.tool_search.enabled", "terminal.backend", "curator.interval_hours", "curator.stale_after_days",
        "curator.archive_after_days", "approvals.timeout", "approvals.cron_mode", "approvals.smart_policy",
        "command_allowlist", "approvals.deny", "approvals.unattended_mode", "approvals.single_query_mode",
        "streaming.enabled", "tts.provider", "tts.voice", "tts.voice_id", "tts.model", "tts.model_id",
        "stt.enabled", "stt.provider", "stt.local.model", "stt.language", "voice.auto_tts",
        "privacy.redact_pii", "security.redact_secrets", "security.redact_phone_numbers",
        "security.allow_private_urls", "security.website_blocklist", "telemetry.shared_metrics.enabled",
        "sessions.auto_archive", "sessions.auto_archive_days", "sessions.auto_prune", "sessions.retention_days",
        "sessions.show_subagents",
    } | set(HELPERS)
    for task in AUX:
        keys |= {f"auxiliary.{task}.provider", f"auxiliary.{task}.model", f"auxiliary.{task}.reasoning_effort"}
    keys |= {
        "auxiliary.title_generation.enabled", "auxiliary.title_generation.model_upgrade_enabled",
        "auxiliary.title_generation.language", "auxiliary.title_generation.prefer_fast_model",
    }
    return keys


def put_nested(root, key, value):
    parts = key.split(".")
    node = root
    for part in parts[:-1]:
        node = node.setdefault(part, {})
    node[parts[-1]] = value
    return root


def fixture():
    cfg = {
        "model_context_length": 8192,
        "model": "main-model-from-config",
        "auxiliary": {
            "title_generation": {
                "enabled": True, "model_upgrade_enabled": True, "language": "English",
                "prefer_fast_model": False, "base_url": "https://secret-base.invalid", "api_key": "synthetic-secret-key",
            },
            "background_review": {
                "enabled": True, "provider": "openrouter", "model": "background-model",
                "base_url": "https://secret-base.invalid", "api_key": "synthetic-secret-key",
            },
        },
        "moa": {
            "default_preset": "default", "active_preset": "active-secret", "save_traces": True, "privacy_filter": "display",
            "trace_dir": "C:/private-traces", "base_url": "https://secret-base.invalid", "api_key": "synthetic-secret-key",
            "presets": {
                "default": {
                    "enabled": True,
                    "reference_models": [
                        {"provider": "openai", "model": "reference-a", "reasoning_effort": "high", "enabled": False,
                         "base_url": "https://secret-base.invalid", "api_key": "synthetic-secret-key"},
                        {"provider": "openrouter", "model": "reference-b"},
                    ],
                    "aggregator": {"provider": "openrouter", "model": "aggregate", "reasoning_effort": "low",
                                   "base_url": "https://secret-base.invalid", "api_key": "synthetic-secret-key"},
                    "reference_timeout": 900, "reference_temperature": 0.4, "fanout": "per_iteration",
                    "degraded_reference_policy": "loud",
                },
                "Secret sauce": {
                    "enabled": False,
                    "reference_models": [{"provider": "openrouter", "model": "reference-c"}],
                    "aggregator": {"provider": "openrouter", "model": "aggregate-c"},
                },
            },
        },
        "tts": {
            "provider": "openai",
            "edge": {"voice": "edge-voice"},
            "elevenlabs": {"voice_id": "eleven-voice", "model_id": "eleven-model"},
            "openai": {"voice": "alloy", "model": "gpt-4o-mini-tts", "api_key": "synthetic-secret-key",
                       "base_url": "https://secret-base.invalid", "consent_attestation": "synthetic-secret-key"},
            "gemini": {"voice": "Kore", "model": "gemini-tts", "persona_prompt_file": "C:/private-persona"},
        },
        "fallback_providers": [
            {"provider": "openrouter", "model": "fallback-a", "api_key": "synthetic-secret-key",
             "base_url": "https://secret-base.invalid"},
            {"provider": "openai", "model": "fallback-b"},
        ],
        "personalities": {
            "pirate": "Speak like a pirate.",
            "secretary": "Take clear notes.",
            "structured": {"prompt": "Be concise.", "api_key": "synthetic-secret-key",
                           "clientSecret": "synthetic-secret-key"},
        },
    }
    for key in expected_keys() - set(HELPERS) - {
        "model.default", "model.provider", "model.context_length", "tts.provider", "tts.voice",
        "tts.voice_id", "tts.model", "tts.model_id", "moa.default_preset", "moa.save_traces",
        "moa.privacy_filter", "moa.presets", "fallback_providers", "personalities", "security.website_blocklist",
        "auxiliary.background_review.enabled", "auxiliary.background_review.provider", "auxiliary.background_review.model",
        "auxiliary.title_generation.enabled", "auxiliary.title_generation.model_upgrade_enabled",
        "auxiliary.title_generation.language", "auxiliary.title_generation.prefer_fast_model",
    }:
        if key.startswith("auxiliary.") and key.split(".")[1] in AUX:
            continue
        value = True if key.endswith(("enabled", "auto_tts", "redact_pii", "redact_secrets", "allow_private_urls", "show_subagents",
                                      "write_approval", "allow_agent_scheduling", "catch_up_missed",
                                      "auto_archive", "auto_prune", "show_reasoning", "show_cost", "prompt_suggestions",
                                      "interim_assistant_messages", "subagent_auto_approve")) else "fixture"
        if key in {"command_allowlist", "approvals.deny"}:
            value = ["fixture-entry"]
        put_nested(cfg, key, value)
    cfg['security']['website_blocklist'] = {
        'enabled': True,
        'domains': ['blocked.example'],
        'shared_files': ['C:/private-blocklist'],
        'api_key': 'synthetic-secret-key',
        'base_url': 'https://secret-base.invalid',
    }
    for name in HELPERS:
        block = {
            "provider": "openai", "model": f"{name}-model", "reasoning_effort": "medium", "enabled": True,
            "timeout": 321, "extra_body": {"api_key": "synthetic-secret-key"},
            "base_url": "https://secret-base.invalid", "api_key": "synthetic-secret-key",
        }
        cfg = put_nested(cfg, name, block)
    aux = {
        "main": {"provider": "openrouter", "model": "main-model", "base_url": "https://secret-base.invalid"},
        "tasks": [
            {"task": task, "provider": "auto" if task == "vision" else "openrouter",
             "model": "" if task == "vision" else f"{task}-model",
             "reasoning_effort": None if task == "compression" else "high",
             "base_url": "https://secret-base.invalid", "api_key": "synthetic-secret-key",
             "local_endpoint": False}
            for task in AUX
        ] + [{"task": "plugin_extra", "provider": "fixture", "model": "extra", "base_url": "https://secret-base.invalid"}],
    }
    return cfg, aux


def all_keys(value):
    if isinstance(value, dict):
        for key, item in value.items():
            yield key
            yield from all_keys(item)
    elif isinstance(value, list):
        for item in value:
            yield from all_keys(item)


@pytest.fixture
def settings(harness, monkeypatch):
    api, client, cfg, _, _ = harness
    module = sys.modules.get("beacon_hermes_settings_api")
    assert module is not None, "the plugin must load hermes_settings_api"
    raw_cfg, raw_aux = fixture()

    async def read(profile):
        assert profile in cfg["profiles"]
        if profile == "personal":
            personal_cfg, personal_aux = fixture()
            personal_cfg["timezone"] = "Asia/Tokyo"
            personal_aux["main"]["model"] = "personal-model"
            return personal_cfg, personal_aux
        return deepcopy(raw_cfg), deepcopy(raw_aux)

    monkeypatch.setattr(module, "_read_hermes", read)
    cfg["profiles"] = ["default", "work", "personal"]
    return api, client, cfg, module, raw_cfg, raw_aux


def test_settings_read_is_owner_only_and_requires_a_nonblank_owned_profile(settings):
    _, client, _, _, _, _ = settings
    assert client.get(PATH, headers={"x-fixture-owner": ""}).status_code == 401
    assert client.get(PATH, headers={"x-fixture-owner": "foreign"}).status_code == 403
    assert client.get(PATH).status_code == 403
    assert client.get(PATH + "?profile=").status_code == 403
    assert client.get(PATH + "?profile=not-owned").status_code == 403
    assert client.get(PATH + "?profile=work&beacon_profile=personal").status_code == 403


def test_settings_read_has_exact_envelope_closed_keys_and_profile_scope(settings, monkeypatch):
    _, client, _, module, raw_cfg, raw_aux = settings
    reads = []
    original = module._read_hermes

    async def record(profile):
        reads.append(profile)
        return await original(profile)

    monkeypatch.setattr(module, "_read_hermes", record)
    response = client.get(PATH + "?profile=work")
    assert response.status_code == 200, response.text
    value = response.json()
    assert list(value) == ["profile", "settings"]
    assert value["profile"] == "work"
    expected = expected_keys() - {"tts.voice_id", "tts.model_id"}
    assert set(value["settings"]) == expected
    assert set(module.SETTING_KEYS) == expected_keys()
    assert reads == ["work"]
    assert value["settings"]["model.provider"] == "openrouter"
    assert value["settings"]["model.default"] == "main-model"
    assert value["settings"]["model.context_length"] == 8192
    assert value["settings"]["auxiliary.vision.provider"] == "auto"
    assert value["settings"]["auxiliary.vision.model"] == ""
    assert value["settings"]["auxiliary.vision.reasoning_effort"] == "high"
    assert value["settings"]["auxiliary.compression.reasoning_effort"] is None
    assert "auxiliary.__reset__" not in value["settings"]
    assert "toolsets" not in value["settings"] and "mcp_servers" not in value["settings"]
    assert "approvals.mode" not in value["settings"]
    assert "description" not in value["settings"] and "SOUL.md" not in value["settings"]

    assert value["settings"]["moa.default_preset"] == "default"
    assert value["settings"]["moa.save_traces"] is True
    assert value["settings"]["moa.privacy_filter"] == "display"
    assert value["settings"]["moa.presets"] == {
        "default": {
            "enabled": True,
            "reference_models": [
                {"provider": "openai", "model": "reference-a", "reasoning_effort": "high"},
                {"provider": "openrouter", "model": "reference-b"},
            ],
            "aggregator": {"provider": "openrouter", "model": "aggregate", "reasoning_effort": "low"},
        },
        "Secret sauce": {
            "enabled": False,
            "reference_models": [{"provider": "openrouter", "model": "reference-c"}],
            "aggregator": {"provider": "openrouter", "model": "aggregate-c"},
        },
    }
    assert "moa.active_preset" not in value["settings"]
    assert not any(key.startswith("moa.presets.default.") and key not in {"moa.presets"} for key in value["settings"])
    assert value["settings"]["auxiliary.goal_judge"] == {
        "provider": "openai", "model": "auxiliary.goal_judge-model", "reasoning_effort": "medium", "enabled": True,
    }
    assert value["settings"]["auxiliary.moa_reference"] == {
        "provider": "openai", "model": "auxiliary.moa_reference-model", "reasoning_effort": "medium", "enabled": True,
    }
    assert value["settings"]["fallback_providers"] == [
        # fallback-a carries a key and a URL the projection drops, so the phone may not write the list back.
        {"provider": "openrouter", "model": "fallback-a", "custom": True},
        {"provider": "openai", "model": "fallback-b"},
    ]
    assert value["settings"]["personalities"]["pirate"] == "Speak like a pirate."
    assert value["settings"]["personalities"]["secretary"] == "Take clear notes."
    assert value["settings"]["personalities"]["structured"] == {"prompt": "Be concise."}
    assert value["settings"]["security.redact_secrets"] is True
    assert value["settings"]["security.website_blocklist"] == {
        "enabled": True, "domains": ["blocked.example"],
    }
    assert value["settings"]["tts.provider"] == "openai"
    assert value["settings"]["tts.voice"] == "alloy"
    assert value["settings"]["tts.model"] == "gpt-4o-mini-tts"
    assert not any(key in value["settings"] for key in ("tts.voice_id", "tts.model_id"))
    assert "tts.openai.voice" not in value["settings"] and "tts.edge.voice" not in value["settings"]

    keys = list(all_keys(value))
    assert not any(name in keys for name in ("api_key", "base_url", "trace_dir", "active_preset", "timeout", "extra_body",
                                             "not_owned", "secret_section", "consent_attestation", "clientSecret",
                                             "shared_files"))
    text = json.dumps(value)
    for secret in ("synthetic-secret-key", "secret-base.invalid", "private-traces", "private-persona",
                   "private-blocklist"):
        assert secret not in text
    assert "plugin_extra" not in text


def test_other_profile_reads_only_its_own_settings(settings):
    _, client, _, _, _, _ = settings
    value = client.get(PATH + "?profile=personal").json()
    assert value["profile"] == "personal"
    assert value["settings"]["model.default"] == "personal-model"
    assert value["settings"]["timezone"] == "Asia/Tokyo"
    value = client.get(PATH + "?beacon_profile=work").json()
    assert value["profile"] == "work"
    assert value["settings"]["model.default"] == "main-model"
    assert value["settings"]["timezone"] != "Asia/Tokyo"


def test_wrong_method_is_not_a_settings_read(settings):
    _, client, _, _, _, _ = settings
    assert client.post(PATH + "?profile=work", json={}).status_code == 405
    assert client.put(PATH + "?profile=work", json={}).status_code == 405


def test_missing_hermes_read_surface_fails_open_without_partial_config(settings, monkeypatch):
    _, client, _, module, _, _ = settings
    async def missing(profile):
        module._load_surfaces()
    monkeypatch.setattr(module, "_read_hermes", missing)
    monkeypatch.setattr(module, "_load_surfaces", lambda: (_ for _ in ()).throw(ImportError("old Hermes")))
    response = client.get(PATH + "?profile=work")
    assert response.status_code == 404
    assert response.json().get("detail") == "Hermes settings are unavailable"
    assert "main-model" not in response.text and "fixture" not in response.text


def test_a_fallback_entry_the_projection_cannot_round_trip_is_marked_custom(settings):
    """Root review finding 1: the phone sees provider and model only, so writing the list back whole would delete a
    local backup model's base_url, key or api_mode. One such row keeps the sheet read-only."""
    _, _, _, module, _, _ = settings
    assert module._safe_fallback({"provider": "custom", "model": "llama",
                                  "base_url": "https://lan.invalid:8080/v1", "api_key": "synthetic-secret-key"}) == {
        "provider": "custom", "model": "llama", "custom": True}
    assert module._safe_fallback({"provider": "openai", "model": "backup", "api_mode": "chat"}) == {
        "provider": "openai", "model": "backup", "custom": True}
    assert module._safe_fallback({"provider": "openrouter", "model": "backup"}) == {
        "provider": "openrouter", "model": "backup"}
    assert module._safe_fallback("not-a-row") is None


@pytest.fixture
def hermes_write_path(monkeypatch):
    """Hermes' own config write path from HERMES_AGENT_SOURCE, with the on-disk config supplied by the test."""
    source = os.environ.get("HERMES_AGENT_SOURCE")
    if not source or not (Path(source) / "hermes_cli" / "web_server_config.py").is_file():
        pytest.skip("Set HERMES_AGENT_SOURCE to a Hermes source tree to exercise its own write path")
    monkeypatch.syspath_prepend(source)
    from hermes_cli import config as hermes_config
    from hermes_cli import web_server_config
    monkeypatch.setattr(hermes_config, "load_config", lambda *args, **kwargs: {"model": "scalar-model"})
    return hermes_config, web_server_config


def test_a_context_size_write_keeps_a_scalar_model_id_through_hermes_own_denormalize(hermes_write_path):
    """Root review finding 2: the dashboard's model_context_length upgrades a scalar model: x to a dict holding the
    same id; the phone's nested model.context_length replaced it and left the profile with no main model."""
    hermes_config, web = hermes_write_path
    sent = web._denormalize_config_from_web({"model_context_length": 4096})
    assert sent["model"] == {"default": "scalar-model", "context_length": 4096}
    assert hermes_config._deep_merge({"model": "scalar-model"}, sent)["model"] == {
        "default": "scalar-model", "context_length": 4096}
    # The form the phone sent before this fix: Hermes' deep merge replaces the scalar and the model id is gone.
    assert hermes_config._deep_merge({"model": "scalar-model"}, {"model": {"context_length": 4096}})["model"] == {
        "context_length": 4096}
    # 0 means auto-detect, so Hermes removes the key rather than storing a 0 override.
    cleared = web._denormalize_config_from_web({"model_context_length": 0})
    assert "model" not in cleared
    assert hermes_config._deep_merge({"model": "scalar-model"}, cleared) == {"model": "scalar-model"}


def test_prompt_suggestions_is_answered_only_when_hermes_knows_it(settings, monkeypatch, hermes_write_path):
    """Older Hermes lacks display.prompt_suggestions in its defaults: the answer omits it, and Hermes' own key
    validation treats it as unknown, just like any other unknown display key."""
    _, client, _, module, raw_cfg, raw_aux = settings
    hermes_config, _ = hermes_write_path
    known = hermes_config._validate_config_key("display.prompt_suggestions")[0]

    async def read(profile):
        return deepcopy(raw_cfg), deepcopy(raw_aux)

    monkeypatch.setattr(module, "_read_hermes", read)
    if not known:
        raw_cfg["display"].pop("prompt_suggestions", None)
    answer = client.get(PATH + "?profile=work").json()["settings"]
    assert ("display.prompt_suggestions" in answer) is known
    if known:
        assert answer["display.prompt_suggestions"] is True
    else:
        assert hermes_config._validate_config_key("display.prompt_suggestions") == \
            hermes_config._validate_config_key("display.not_a_real_hermes_key")
