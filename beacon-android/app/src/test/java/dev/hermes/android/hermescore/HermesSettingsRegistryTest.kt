package dev.hermes.android.hermescore

import dev.hermes.android.data.NativeHermesSettings
import dev.hermes.android.data.hermesSettingKeys
import dev.hermes.android.data.hermesWritableSettingKeys
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesSettingsRegistryTest {
    private fun expectedKeys(): Set<String> {
        val keys = mutableSetOf(
            "model.default", "model.provider", "model.context_length",
            "auxiliary.background_review.enabled", "auxiliary.background_review.provider", "auxiliary.background_review.model",
            "auxiliary.goal_judge", "auxiliary.memory_query_rewrite", "auxiliary.tts_audio_tags",
            "auxiliary.group_router", "auxiliary.monitor", "auxiliary.moa_reference", "auxiliary.moa_aggregator",
            "delegation.model", "delegation.provider", "delegation.reasoning_effort",
            "delegation.max_concurrent_children", "delegation.max_spawn_depth", "delegation.subagent_auto_approve",
            "fallback_providers", "cron.model", "cron.model_provider", "cron.catch_up_missed", "cron.allow_agent_scheduling",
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
            "auxiliary.title_generation.enabled", "auxiliary.title_generation.model_upgrade_enabled",
            "auxiliary.title_generation.language", "auxiliary.title_generation.prefer_fast_model",
        )
        for (task in HERMES_AUX_TASKS) {
            keys += setOf("auxiliary.$task.provider", "auxiliary.$task.model", "auxiliary.$task.reasoning_effort")
        }
        return keys
    }

    @Test fun registryIsTheClosedAuditRowsMinusNativeAndProfileIdentityPaths() {
        assertEquals(expectedKeys(), hermesSettingKeys)
        assertFalse("moa.presets is a read projection", "moa.presets" in hermesWritableSettingKeys)
        assertFalse("the profile model route owns the main model", "model.default" in hermesWritableSettingKeys)
        assertFalse("the profile model route owns the main model", "model.provider" in hermesWritableSettingKeys)
        for (excluded in listOf(
            "toolsets", "mcp_servers", "approvals.mode", "auxiliary.__reset__", "description", "SOUL.md",
            "moa.active_preset", "moa.trace_dir", "model_context_length", "auxiliary.vision.base_url",
            "auxiliary.vision.api_key", "tts.openai.voice",
        )) assertFalse(excluded, excluded in hermesSettingKeys)
        assertTrue("auxiliary.__reset__ is an action", NativeHermesSettings.resetBody("work").getString("task") == "__reset__")
    }

    @Test fun projectionReturnsExactEnvelopeClosedKeysAndSafeSubobjects() {
        val raw = JSONObject()
            .put("profile", "work")
            .put("settings", JSONObject().apply {
                put("model.default", "main-model")
                put("model.provider", "openrouter")
                put("model.context_length", 8192)
                put("human_delay.mode", "typing")
                put("auxiliary.vision.provider", "openai")
                put("auxiliary.vision.model", "vision-model")
                put("auxiliary.vision.reasoning_effort", "high")
                put("auxiliary.goal_judge", JSONObject().put("provider", "openai").put("model", "judge")
                    .put("reasoning_effort", "low").put("enabled", true).put("timeout", 90)
                    .put("base_url", "https://secret-base.invalid").put("api_key", "synthetic-secret-key"))
                put("almost-valid.helper", JSONObject().put("provider", "fixture").put("model", "fixture"))
                put("moa.default_preset", "default")
                put("moa.active_preset", "hidden")
                put("moa.save_traces", true)
                put("moa.privacy_filter", "display")
                put("moa.trace_dir", "C:/private-traces")
                put("moa.presets", JSONObject()
                    .put("default", JSONObject()
                        .put("enabled", true)
                        .put("reference_models", JSONArray()
                            .put(JSONObject().put("provider", "openai").put("model", "a").put("reasoning_effort", "high")
                                .put("enabled", false).put("base_url", "https://secret-base.invalid").put("api_key", "synthetic-secret-key"))
                            .put(JSONObject().put("provider", "openrouter").put("model", "b")))
                        .put("aggregator", JSONObject().put("provider", "openrouter").put("model", "agg")
                            .put("base_url", "https://secret-base.invalid"))
                        .put("reference_timeout", 900).put("fanout", "per_iteration")
                        .put("trace_dir", "C:/private-traces"))
                    .put("Secret sauce", JSONObject().put("enabled", false)
                        .put("reference_models", JSONArray().put(JSONObject().put("provider", "openrouter").put("model", "c")))
                        .put("aggregator", JSONObject().put("provider", "openrouter").put("model", "agg-c"))))
                put("tts.provider", "openai")
                put("tts.voice", "alloy")
                put("tts.model", "gpt-4o-mini-tts")
                put("tts.voice_id", "not-an-openai-field")
                put("tts.model_id", "not-an-openai-field")
                put("tts.edge.voice", "edge-voice")
                put("tts.openai.voice", "nested-not-allowed")
                put("fallback_providers", JSONArray()
                    .put(JSONObject().put("provider", "openrouter").put("model", "fallback")
                        .put("base_url", "https://secret-base.invalid").put("api_key", "synthetic-secret-key")))
                put("personalities", JSONObject().put("pirate", "Speak like a pirate.")
                    .put("secretary", "Take clear notes.")
                    .put("structured", JSONObject().put("prompt", "Be concise.").put("api_key", "synthetic-secret-key")
                        .put("clientSecret", "synthetic-secret-key")))
                put("security.redact_secrets", true)
                put("security.website_blocklist", JSONObject().put("enabled", true)
                    .put("domains", JSONArray().put("blocked.example"))
                    .put("shared_files", JSONArray().put("C:/private-blocklist"))
                    .put("api_key", "synthetic-secret-key"))
                put("unknown.setting", "drop me")
                put("auxiliary.vision", JSONObject().put("base_url", "https://secret-base.invalid").put("api_key", "synthetic-secret-key"))
            })
            .put("api_key", "synthetic-secret-key")
            .put("base_url", "https://secret-base.invalid")
            .put("extra", "drop me")

        val projected = NativeHermesSettings.project(raw, "work")
        assertNotNull(projected)
        assertEquals(setOf("profile", "settings"), projected!!.keys().asSequence().toSet())
        val settings = projected.getJSONObject("settings")
        assertTrue(settings.keys().asSequence().all { it in hermesSettingKeys })
        assertFalse(settings.has("unknown.setting"))
        assertFalse(settings.has("almost-valid.helper"))
        assertFalse(settings.has("moa.active_preset"))
        assertFalse(settings.has("moa.trace_dir"))
        assertFalse(settings.has("auxiliary.vision"))
        assertFalse(settings.has("tts.voice_id"))
        assertFalse(settings.has("tts.model_id"))
        assertFalse(settings.has("tts.edge.voice"))
        assertFalse(settings.has("tts.openai.voice"))
        assertEquals("typing", settings.getString("human_delay.mode"))

        assertEquals(
            JSONObject().put("provider", "openai").put("model", "judge")
                .put("reasoning_effort", "low").put("enabled", true).toString(),
            settings.getJSONObject("auxiliary.goal_judge").toString(),
        )
        assertEquals(
            JSONObject()
                .put("enabled", true)
                .put("reference_models", JSONArray()
                    .put(JSONObject().put("provider", "openai").put("model", "a").put("reasoning_effort", "high"))
                    .put(JSONObject().put("provider", "openrouter").put("model", "b")))
                .put("aggregator", JSONObject().put("provider", "openrouter").put("model", "agg")).toString(),
            settings.getJSONObject("moa.presets").getJSONObject("default").toString(),
        )
        assertEquals(
            JSONObject().put("enabled", false)
                .put("reference_models", JSONArray().put(JSONObject().put("provider", "openrouter").put("model", "c")))
                .put("aggregator", JSONObject().put("provider", "openrouter").put("model", "agg-c")).toString(),
            settings.getJSONObject("moa.presets").getJSONObject("Secret sauce").toString(),
        )
        assertEquals("openai", settings.getString("tts.provider"))
        assertEquals("alloy", settings.getString("tts.voice"))
        assertEquals("gpt-4o-mini-tts", settings.getString("tts.model"))
        assertEquals("fallback", settings.getJSONArray("fallback_providers").getJSONObject(0).getString("model"))
        assertEquals("Take clear notes.", settings.getJSONObject("personalities").getString("secretary"))
        assertFalse(settings.getJSONObject("personalities").getJSONObject("structured").has("api_key"))
        assertFalse(settings.getJSONObject("personalities").getJSONObject("structured").has("clientSecret"))
        assertTrue(settings.getBoolean("security.redact_secrets"))
        assertEquals(
            JSONObject().put("enabled", true).put("domains", JSONArray().put("blocked.example")).toString(),
            settings.getJSONObject("security.website_blocklist").toString(),
        )

        val all = settings.toString()
        for (forbidden in listOf("synthetic-secret-key", "secret-base.invalid", "private-traces", "private-blocklist",
            "timeout", "fanout", "api_key", "base_url", "trace_dir", "shared_files", "clientSecret")) {
            assertFalse(forbidden, all.contains(forbidden))
        }
        assertNull(NativeHermesSettings.project(raw, "personal"))
    }

    @Test fun aFallbackEntryWithAHiddenUrlOrKeyKeepsItsCustomMarkThroughProjection() {
        val answer = envelope("work", "fallback_providers" to jsonArray(
            JSONObject().put("provider", "custom").put("model", "llama")
                .put("base_url", "https://lan.invalid:8080/v1").put("api_key", "synthetic-secret-key")
                .put("api_mode", "chat"),
            JSONObject().put("provider", "openrouter").put("model", "backup"),
        ))
        val settings = requireNotNull(NativeHermesSettings.project(answer, "work")).getJSONObject("settings")
        val rows = settings.getJSONArray("fallback_providers")
        // Custom marks what this projection cannot round-trip; a plain entry stays writable.
        assertEquals(JSONObject().put("provider", "custom").put("model", "llama").put("custom", true).toString(),
            rows.getJSONObject(0).toString())
        assertEquals(JSONObject().put("provider", "openrouter").put("model", "backup").toString(),
            rows.getJSONObject(1).toString())
        assertFalse(settings.toString().contains("lan.invalid"))
        assertFalse(settings.toString().contains("synthetic-secret-key"))
    }

    @Test fun projectionRejectsOtherProfilesAndProjectsMalformedRows() {
        val answer = envelope("work", "model.default" to "main-model", "tts.provider" to "elevenlabs",
            "tts.voice_id" to "voice", "tts.model_id" to "model", "tts.voice" to "invalid-for-elevenlabs",
            "auxiliary.goal_judge" to JSONObject().put("provider", "openai").put("base_url", "https://secret-base.invalid"))
        answer.put("api_key", "synthetic-secret-key")
        val cached = NativeHermesSettings.project(answer, "work")
        assertNotNull(cached)
        assertEquals(setOf("profile", "settings"), cached!!.keys().asSequence().toSet())
        val settings = cached.getJSONObject("settings")
        assertEquals("elevenlabs", settings.getString("tts.provider"))
        assertEquals("voice", settings.getString("tts.voice_id"))
        assertEquals("model", settings.getString("tts.model_id"))
        assertFalse(settings.has("tts.voice"))
        assertFalse(cached.toString().contains("secret"))
        assertNull(NativeHermesSettings.project(answer, "personal"))
        assertNull(NativeHermesSettings.project(JSONObject().put("profile", "work"), "work"))
    }
}
