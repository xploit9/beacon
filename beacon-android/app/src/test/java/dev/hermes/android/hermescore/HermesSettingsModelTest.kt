package dev.hermes.android.hermescore

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.HERMES_SETTINGS_CACHE_KEY
import dev.hermes.android.data.HERMES_SETTINGS_PATH
import dev.hermes.android.data.NativeHermesSettings
import dev.hermes.android.data.hermesModelTasks
import dev.hermes.android.data.hermesWritableSettingKeys
import dev.hermes.android.data.ScreenCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesSettingsModelTest {
    private fun safeInitial(): Array<Pair<String, Any?>> = arrayOf(
        "model.provider" to "openrouter",
        "model.default" to "main-model",
        "model.context_length" to 0,
        "auxiliary.vision.provider" to "auto",
        "auxiliary.vision.model" to "",
        "auxiliary.vision.reasoning_effort" to JSONObject.NULL,
        "auxiliary.title_generation.enabled" to true,
        "agent.reasoning_effort" to "",
        "display.personality" to "",
        "moa.default_preset" to "default",
        "moa.save_traces" to false,
        "moa.privacy_filter" to "",
        "tts.provider" to "openai",
        "tts.voice" to "alloy",
        "tts.model" to "gpt-4o-mini-tts",
        "memory.write_approval" to false,
        "auxiliary.goal_judge" to JSONObject().put("provider", "auto").put("model", "").put("enabled", true),
    )

    @Test fun readUsesTheProfileBoundPluginRouteAndProjectsTheEnvelope() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.enqueue(code = 200, body = JSONObject()
                .put("profile", "work")
                .put("settings", JSONObject()
                    .put("model.provider", "openrouter").put("model.default", "main-model")
                    .put("auxiliary.vision.provider", "openai").put("auxiliary.vision.model", "vision")
                    .put("auxiliary.vision.base_url", "https://secret-base.invalid")
                    .put("auxiliary.vision.api_key", "synthetic-secret-key")
                    .put("unknown.setting", "drop")
                    .put("moa.trace_dir", "C:/private-traces"))
                .put("api_key", "synthetic-secret-key")
                .put("base_url", "https://secret-base.invalid")
                .put("extra", "drop"))
            val loaded = f.model.load(force = true)
            val request = f.take()
            assertEquals("GET", request.method)
            assertEquals(HERMES_SETTINGS_PATH, request.requestUrl!!.encodedPath)
            assertEquals("work", request.requestUrl!!.queryParameter("beacon_profile"))
            assertNull(request.requestUrl!!.queryParameter("profile"))
            assertNotNull(loaded)
            assertEquals(setOf("profile", "settings"), loaded!!.keys().asSequence().toSet())
            val state = f.model.state.value
            assertEquals("work", state.profile)
            assertTrue(state.loaded)
            assertFalse(state.unavailable)
            assertEquals("openai", state.settings.getString("auxiliary.vision.provider"))
            assertFalse(state.settings.has("unknown.setting"))
            assertFalse(state.settings.toString().contains("secret"))
            assertFalse(state.settings.toString().contains("private-traces"))
        }
    }

    @Test fun anotherProfileClientReadsOnlyThatProfileAndRejectsUnknownWritesBeforeTransport() = runBlocking {
        HermesSettingsFixture("work").use { first ->
            HermesSettingsFixture("personal").use { second ->
                first.load("model.default" to "work-model")
                second.load("model.default" to "personal-model")
                second.enqueue(body = envelope("personal", "model.default" to "personal-model"))
                assertNotNull(second.model.load(force = true))
                val request = second.take()
                assertEquals("personal", request.requestUrl!!.queryParameter("beacon_profile"))
                assertEquals("personal-model", second.model.state.value.settings.getString("model.default"))
                assertEquals("work-model", first.model.state.value.settings.getString("model.default"))

                val before = first.server.requestCount + second.server.requestCount
                assertTrue(runCatching { first.model.set("unknown.setting", true) }.isFailure)
                assertTrue(runCatching { first.model.set("auxiliary.vision.provider", JSONObject().put("api_key", "synthetic-secret-key")) }.isFailure)
                assertTrue(runCatching { first.model.set("tts.openai.voice", "x") }.isFailure)
                assertEquals(before, first.server.requestCount + second.server.requestCount)
            }
        }
    }

    @Test fun unavailable404ClearsCachedSettingsAndDoesNotRenderStaleValues() = runBlocking {
        var stored: String? = null
        val cacheJobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val screens = ScreenCache({ stored }, { _, value -> stored = value }, { stored = null }, cacheJobs, quietMs = 10)
        try {
            HermesSettingsFixture("work").use { f ->
                val scope = f.client.scope
                screens.open(scope)
                screens.put(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH, 10L,
                    envelope("work", "model.default" to "cached-model", "timezone" to "Cached Zone"))
                val model = NativeHermesSettings(f.client, screens = screens, rpc = { _, params ->
                    JSONObject().put("ok", true).put("value", params.opt("value"))
                })
                f.enqueue(code = 404, body = JSONObject().put("detail", "Not Found"))
                assertNull(model.load(force = false))
                f.take()
                val state = model.state.value
                assertTrue(state.unavailable)
                assertFalse(state.loaded)
                assertEquals(0, state.settings.length())
                assertFalse(state.settings.has("model.default"))
                assertNull(screens.get(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH))
            }
        } finally {
            cacheJobs.cancel()
        }
    }

    @Test fun auxiliaryWritesUseModelSetExactBodiesAndRetryExpensiveModelsWithoutDialog() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load(*safeInitial())
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.setModel("vision", "openai", ""))
            f.take().let { request ->
                assertEquals("POST", request.method)
                assertEquals("/api/model/set", request.requestUrl!!.encodedPath)
                assertNull(request.requestUrl!!.encodedQuery)
                val body = f.bodyOf(request)
                assertEquals(setOf("scope", "task", "provider", "model", "profile"), body.keys().asSequence().toSet())
                assertEquals("auxiliary", body.getString("scope"))
                assertEquals("vision", body.getString("task"))
                assertEquals("openai", body.getString("provider"))
                assertEquals("", body.getString("model"))
                assertEquals("work", body.getString("profile"))
                assertFalse(body.has("reasoning_effort"))
            }
            assertEquals("openai", f.model.state.value.settings.getString("auxiliary.vision.provider"))

            f.enqueue(body = JSONObject().put("ok", false).put("confirm_required", true)
                .put("confirm_message", "This model uses a large context."))
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.setModel("vision", "openai", "expensive-model"))
            val first = f.take()
            val second = f.take()
            val firstBody = f.bodyOf(first)
            val secondBody = f.bodyOf(second)
            assertEquals(setOf("scope", "task", "provider", "model", "profile"), firstBody.keys().asSequence().toSet())
            assertEquals(setOf("scope", "task", "provider", "model", "profile", "confirm_expensive_model"), secondBody.keys().asSequence().toSet())
            assertEquals("expensive-model", firstBody.getString("model"))
            assertFalse(firstBody.has("confirm_expensive_model"))
            assertTrue(secondBody.getBoolean("confirm_expensive_model"))
            val retryExpected = JSONObject(firstBody.toString()).put("confirm_expensive_model", true)
            for (key in setOf("scope", "task", "provider", "model", "profile", "confirm_expensive_model")) {
                assertEquals(key, retryExpected.opt(key), secondBody.opt(key))
            }
            assertEquals("expensive-model", f.model.state.value.settings.getString("auxiliary.vision.model"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("auxiliary.vision.reasoning_effort", "high"))
            val reasoning = f.bodyOf(f.take())
            assertEquals("openai", reasoning.getString("provider"))
            assertEquals("expensive-model", reasoning.getString("model"))
            assertEquals("high", reasoning.getString("reasoning_effort"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("auxiliary.vision.reasoning_effort", null))
            val cleared = f.bodyOf(f.take())
            assertTrue(cleared.has("reasoning_effort") && cleared.isNull("reasoning_effort"))
            assertTrue(f.model.state.value.settings.isNull("auxiliary.vision.reasoning_effort"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.resetAuxiliary())
            val reset = f.bodyOf(f.take())
            assertEquals(setOf("scope", "task", "provider", "model", "profile"), reset.keys().asSequence().toSet())
            assertEquals("__reset__", reset.getString("task"))
            assertEquals("", reset.getString("provider"))
            assertEquals("", reset.getString("model"))
            assertEquals("work", reset.getString("profile"))
            val after = f.model.state.value.settings
            for (task in HERMES_AUX_TASKS) {
                assertEquals("auto", after.getString("auxiliary.$task.provider"))
                assertEquals("", after.getString("auxiliary.$task.model"))
                assertTrue(after.isNull("auxiliary.$task.reasoning_effort"))
            }
        }
    }

    /** Hermes' own reset knows eleven helpers; "Goal check" and "Schedules" stand beside the row and kept their model. */
    @Test fun useMainModelForAllAlsoResetsTheHelpersHermesLeavesOutAndUndoBringsThemBack() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load(*safeInitial())
            fun ok() = f.enqueue(body = JSONObject().put("ok", true))
            repeat(2) { ok() }
            assertTrue(f.model.setModel("goal_judge", "openai", "judge")); f.take()
            assertTrue(f.model.setModel("cron", "openai", "clock")); f.take()
            val before = JSONObject(f.model.state.value.settings.toString())

            repeat(3) { ok() }
            assertTrue(f.model.resetAuxiliary())
            assertEquals("__reset__", f.bodyOf(f.take()).getString("task"))
            assertEquals("auto", f.bodyOf(f.take()).getJSONObject("config").getJSONObject("auxiliary").getJSONObject("goal_judge").getString("provider"))
            assertEquals("", f.bodyOf(f.take()).getJSONObject("config").getJSONObject("cron").getString("model_provider"))
            f.model.state.value.settings.let { after ->
                assertEquals("", after.getJSONObject("auxiliary.goal_judge").getString("model"))
                assertEquals("", after.getString("cron.model"))
            }

            repeat(2) { ok() }
            val restored = mutableListOf<String>()
            assertTrue(f.model.restoreAuxiliary(before, restored::add) { true })
            assertEquals(listOf("goal_judge", "cron"), restored)
            f.model.state.value.settings.let { after ->
                assertEquals("judge", after.getJSONObject("auxiliary.goal_judge").getString("model"))
                assertEquals("clock", after.getString("cron.model"))
            }
        }
    }

    @Test fun expensiveModelThatStillAsksIsRefusedAndRestoresTheStoredValue() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load(*safeInitial())
            f.enqueue(body = JSONObject().put("ok", false).put("confirm_required", true))
            f.enqueue(body = JSONObject().put("ok", false).put("confirm_required", true))
            assertFalse(f.model.setModel("vision", "auto", "guarded"))
            f.take(); f.take()
            val state = f.model.state.value
            assertEquals("", state.settings.getString("auxiliary.vision.model"))
            assertEquals("auxiliary.vision.provider", state.errorKey)
            assertEquals(409, state.errorStatus)
            assertTrue(state.errorDetail.isNotBlank())
        }
    }

    @Test fun globalReasoningPersonalityAndConfigWritesUseThePinnedRoutes() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load(*safeInitial())
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("agent.reasoning_effort", "high"))
            f.take().let { request ->
                assertEquals("PUT", request.method)
                assertEquals("/api/config", request.requestUrl!!.encodedPath)
                val body = f.bodyOf(request)
                assertEquals("work", body.getString("profile"))
                assertEquals("high", body.getJSONObject("config").getJSONObject("agent").getString("reasoning_effort"))
            }
            assertTrue(f.rpcCalls.isEmpty())
            assertEquals("high", f.model.state.value.settings.getString("agent.reasoning_effort"))

            f.enqueue(body = JSONObject().put("config", JSONObject().put("api_key", "synthetic-secret-key")))
            assertTrue(f.model.set("agent.reasoning_effort", ""))
            f.take().let { request ->
                assertEquals("PUT", request.method)
                assertEquals("/api/config", request.requestUrl!!.encodedPath)
                assertNull(request.requestUrl!!.encodedQuery)
                val body = f.bodyOf(request)
                assertEquals(setOf("config", "profile"), body.keys().asSequence().toSet())
                assertEquals("work", body.getString("profile"))
                val config = body.getJSONObject("config")
                assertEquals(setOf("agent"), config.keys().asSequence().toSet())
                assertEquals(setOf("reasoning_effort"), config.getJSONObject("agent").keys().asSequence().toSet())
                assertEquals("", config.getJSONObject("agent").getString("reasoning_effort"))
            }
            assertFalse(f.model.state.value.settings.toString().contains("synthetic-secret-key"))

            assertTrue(f.model.set("display.personality", "pirate"))
            val (method, personality) = f.rpcCalls.single()
            assertEquals("config.set", method)
            assertEquals(setOf("key", "value"), personality.keys().asSequence().toSet())
            assertEquals("personality", personality.getString("key"))
            assertEquals("pirate", personality.getString("value"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("auxiliary.title_generation.enabled", false))
            f.take().let { request ->
                val body = f.bodyOf(request)
                val config = body.getJSONObject("config")
                assertEquals(setOf("auxiliary"), config.keys().asSequence().toSet())
                val auxiliary = config.getJSONObject("auxiliary")
                assertEquals(setOf("title_generation"), auxiliary.keys().asSequence().toSet())
                val title = auxiliary.getJSONObject("title_generation")
                assertEquals(setOf("enabled"), title.keys().asSequence().toSet())
                assertFalse(title.getBoolean("enabled"))
            }

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("model.context_length", 16384))
            // The dashboard's scalar form: Hermes' own _denormalize upgrades a scalar "model: x" to a dict, so the
            // model id survives the write instead of the nested model.context_length replacing it.
            val context = f.bodyOf(f.take()).getJSONObject("config")
            assertEquals(setOf("model_context_length"), context.keys().asSequence().toSet())
            assertEquals(16384, context.getInt("model_context_length"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("moa.save_traces", true))
            val moa = f.bodyOf(f.take()).getJSONObject("config")
            assertTrue(moa.getJSONObject("moa").getBoolean("save_traces"))

            f.enqueue(body = JSONObject().put("ok", true))
            val helper = JSONObject().put("provider", "openai").put("model", "judge")
                .put("reasoning_effort", "low").put("enabled", true)
            assertTrue(f.model.set("auxiliary.goal_judge", helper))
            val goal = f.bodyOf(f.take()).getJSONObject("config").getJSONObject("auxiliary").getJSONObject("goal_judge")
            assertEquals(helper.toString(), goal.toString())

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("fallback_providers",
                jsonArray(JSONObject().put("provider", "openrouter").put("model", "fallback"))))
            val fallback = f.bodyOf(f.take()).getJSONObject("config")
            assertEquals("fallback", fallback.getJSONArray("fallback_providers").getJSONObject(0).getString("model"))

            val refused = JSONObject().put("detail", "Set by your admin")
            f.enqueue(code = 409, body = refused)
            assertFalse(f.model.set("memory.write_approval", true))
            f.take()
            val state = f.model.state.value
            assertFalse(state.settings.getBoolean("memory.write_approval"))
            assertEquals("memory.write_approval", state.errorKey)
            assertEquals(409, state.errorStatus)
            assertTrue(state.errorDetail.contains("Set by your admin"))
            assertFalse(state.busy)

            val before = f.server.requestCount
            assertTrue(runCatching { f.model.set("moa.presets", JSONObject()) }.isFailure)
            assertTrue(runCatching { f.model.set("auxiliary.goal_judge",
                JSONObject().put("provider", "openai").put("api_key", "synthetic-secret-key")) }.isFailure)
            assertTrue(runCatching { f.model.set("fallback_providers",
                jsonArray(JSONObject().put("provider", "openai").put("base_url", "https://secret-base.invalid"))) }.isFailure)
            assertEquals(before, f.server.requestCount)
        }
    }

    @Test fun ttsWritesResolveTheSelectedProviderFromValidatedReadState() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load(
                "tts.provider" to "openai",
                "tts.voice" to "alloy",
                "tts.model" to "gpt-4o-mini-tts",
            )
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("tts.voice", "nova"))
            val voiceBody = f.bodyOf(f.take())
            assertEquals(setOf("config", "profile"), voiceBody.keys().asSequence().toSet())
            assertEquals(setOf("openai"), voiceBody.getJSONObject("config").getJSONObject("tts").keys().asSequence().toSet())
            assertEquals("nova", voiceBody.getJSONObject("config").getJSONObject("tts").getJSONObject("openai").getString("voice"))
            assertEquals("nova", f.model.state.value.settings.getString("tts.voice"))

            val before = f.server.requestCount
            assertTrue(runCatching { f.model.set("tts.model_id", "eleven-id") }.isFailure)
            assertEquals(before, f.server.requestCount)

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("tts.provider", "elevenlabs"))
            val providerBody = f.bodyOf(f.take())
            assertEquals("elevenlabs", providerBody.getJSONObject("config").getJSONObject("tts").getString("provider"))
            assertFalse(f.model.state.value.settings.has("tts.voice"))
            assertFalse(f.model.state.value.settings.has("tts.model"))

            f.enqueue(body = envelope("work", "tts.provider" to "elevenlabs",
                "tts.voice_id" to "voice-id", "tts.model_id" to "model-id"))
            assertNotNull(f.model.load(force = true))
            f.take()
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("tts.voice_id", "new-voice"))
            val eleven = f.bodyOf(f.take()).getJSONObject("config").getJSONObject("tts").getJSONObject("elevenlabs")
            assertEquals("new-voice", eleven.getString("voice_id"))
            assertEquals("new-voice", f.model.state.value.settings.getString("tts.voice_id"))
        }
    }

    @Test fun cacheInvalidationRunsAfterSuccessfulWrites() = runBlocking {
        var stored: String? = null
        val cacheJobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val screens = ScreenCache({ stored }, { _, value -> stored = value }, { stored = null }, cacheJobs, quietMs = 10)
        try {
            HermesSettingsFixture("work").use { f ->
                val scope = f.client.scope
                screens.open(scope)
                screens.put(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH, 10L,
                    envelope("work", "memory.write_approval" to false))
                assertNotNull(screens.get(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH))
                val model = NativeHermesSettings(f.client, screens = screens, rpc = { _, params ->
                    JSONObject().put("ok", true).put("value", params.opt("value"))
                })
                f.enqueue(body = envelope("work", "memory.write_approval" to false))
                model.load(force = true)
                f.take()
                f.enqueue(body = JSONObject().put("ok", true))
                assertTrue(model.set("memory.write_approval", true))
                f.take()
                assertNull(screens.get(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH))
            }
        } finally {
            cacheJobs.cancel()
        }
    }

    @Test fun humanDelayWritesUseTheValuesHermesHonorsAndKeepLegacyReads() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load("human_delay.mode" to "typing")
            assertEquals("typing", f.model.state.value.settings.getString("human_delay.mode"))
            val before = f.server.requestCount
            for (mode in listOf("typing", "fixed")) {
                assertTrue(runCatching { f.model.set("human_delay.mode", mode) }.isFailure)
            }
            assertEquals(before, f.server.requestCount)
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("human_delay.mode", "custom"))
            val body = f.bodyOf(f.take()).getJSONObject("config").getJSONObject("human_delay")
            assertEquals("custom", body.getString("mode"))
        }
    }

    @Test fun securitySettingsSurviveProjectionAndUseTheNarrowConfigWrite() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load(
                "security.redact_secrets" to false,
                "security.website_blocklist" to JSONObject().put("enabled", false)
                    .put("domains", JSONArray().put("blocked.example")).put("shared_files", JSONArray().put("C:/private")),
            )
            val loaded = f.model.state.value.settings
            assertFalse(loaded.getBoolean("security.redact_secrets"))
            assertEquals(
                JSONObject().put("enabled", false).put("domains", JSONArray().put("blocked.example")).toString(),
                loaded.getJSONObject("security.website_blocklist").toString(),
            )

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("security.redact_secrets", true))
            assertEquals("true", f.bodyOf(f.take()).getJSONObject("config")
                .getJSONObject("security").get("redact_secrets").toString())

            val blocklist = JSONObject().put("enabled", true).put("domains", JSONArray().put("blocked.example"))
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("security.website_blocklist", blocklist))
            assertEquals(blocklist.toString(), f.bodyOf(f.take()).getJSONObject("config")
                .getJSONObject("security").getJSONObject("website_blocklist").toString())

            val before = f.server.requestCount
            assertTrue(runCatching { f.model.set("security.website_blocklist",
                JSONObject().put("shared_files", JSONArray().put("C:/private"))) }.isFailure)
            assertTrue(runCatching { f.model.set("security.website_blocklist",
                JSONArray().put("not-an-object")) }.isFailure)
            assertEquals(before, f.server.requestCount)
        }
    }

    @Test fun modelPickersWriteProviderAndModelOnceForAuxiliaryAndConfigHelpers() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            val initial = safeInitial() + arrayOf(
                "delegation.provider" to "", "delegation.model" to "",
                "cron.model_provider" to "", "cron.model" to "",
                "auxiliary.background_review.provider" to "", "auxiliary.background_review.model" to "",
            )
            f.load(*initial)

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.setModel("vision", "openrouter", "vision-model"))
            val visionRequest = f.take()
            val auxiliary = f.bodyOf(visionRequest)
            assertEquals("POST", visionRequest.method)
            assertEquals("/api/model/set", visionRequest.requestUrl!!.encodedPath)
            assertEquals("openrouter", auxiliary.getString("provider"))
            assertEquals("vision-model", auxiliary.getString("model"))
            assertEquals("openrouter", f.model.state.value.settings.getString("auxiliary.vision.provider"))
            assertEquals("vision-model", f.model.state.value.settings.getString("auxiliary.vision.model"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.setModel("delegation", "openrouter", "delegate-model"))
            val delegation = f.bodyOf(f.take()).getJSONObject("config").getJSONObject("delegation")
            assertEquals("openrouter", delegation.getString("provider"))
            assertEquals("delegate-model", delegation.getString("model"))
            assertEquals("openrouter", f.model.state.value.settings.getString("delegation.provider"))
            assertEquals("delegate-model", f.model.state.value.settings.getString("delegation.model"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.setModel("cron", "openrouter", "schedule-model"))
            val cron = f.bodyOf(f.take()).getJSONObject("config").getJSONObject("cron")
            assertEquals("openrouter", cron.getString("model_provider"))
            assertEquals("schedule-model", cron.getString("model"))
            assertEquals("schedule-model", f.model.state.value.settings.getString("cron.model"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.setModel("background_review", "openrouter", "background-model"))
            val background = f.bodyOf(f.take()).getJSONObject("config")
                .getJSONObject("auxiliary").getJSONObject("background_review")
            assertEquals("openrouter", background.getString("provider"))
            assertEquals("background-model", background.getString("model"))

            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.setModel("goal_judge", "openrouter", "judge-model"))
            val judge = f.bodyOf(f.take()).getJSONObject("config")
                .getJSONObject("auxiliary").getJSONObject("goal_judge")
            assertEquals(setOf("provider", "model"), judge.keys().asSequence().toSet())
            val savedJudge = f.model.state.value.settings.getJSONObject("auxiliary.goal_judge")
            assertEquals("openrouter", savedJudge.getString("provider"))
            assertEquals("judge-model", savedJudge.getString("model"))
            assertTrue(savedJudge.getBoolean("enabled"))
            assertTrue("delegation" in hermesModelTasks)
        }
    }

    @Test fun mainModelIsOwnedByTheProfileRouteAndNeverWrittenThroughSettings() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load("model.provider" to "openrouter", "model.default" to "main-model")
            val before = f.server.requestCount
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(runCatching { f.model.set("model.default", "another-model") }.isFailure)
            assertTrue(runCatching { f.model.set("model.provider", "openai") }.isFailure)
            assertEquals(before, f.server.requestCount)
            assertFalse("model.default" in hermesWritableSettingKeys)
            assertFalse("model.provider" in hermesWritableSettingKeys)
        }
    }

    @Test fun promptSuggestionsIsWrittenOnlyOnceHermesNamesItsKey() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load(*safeInitial())
            val before = f.server.requestCount
            assertTrue(runCatching { f.model.set("display.prompt_suggestions", false) }.isFailure)
            assertEquals(before, f.server.requestCount)
            f.enqueue(body = envelope("work", *safeInitial(), "display.prompt_suggestions" to true))
            assertNotNull(f.model.load(force = true)); f.take()
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("display.prompt_suggestions", false))
            assertTrue(f.bodyOf(f.take()).getJSONObject("config").getJSONObject("display").has("prompt_suggestions"))
        }
    }

    @Test fun aBackupModelHermesFillsBeyondProviderAndModelCannotBeWrittenBack() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.enqueue(body = envelope("work", "fallback_providers" to jsonArray(
                JSONObject().put("provider", "custom").put("model", "llama").put("custom", true),
                JSONObject().put("provider", "openrouter").put("model", "backup"),
            )))
            assertNotNull(f.model.load(force = true))
            f.take()
            val items = f.model.state.value.settings.getJSONArray("fallback_providers")
            // Remove and the picker are hidden for this list; the write check refuses it even if a caller tries.
            val before = f.server.requestCount
            assertTrue(runCatching { f.model.set("fallback_providers", items) }.isFailure)
            val appended = JSONArray(items.toString())
                .put(JSONObject().put("provider", "openai").put("model", "new-backup"))
            assertTrue(runCatching { f.model.set("fallback_providers", appended) }.isFailure)
            assertEquals(before, f.server.requestCount)
        }
    }

    @Test fun moaDefaultPresetUsesHermesNamesAndOnlySelectsAProjectedPreset() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            val presets = JSONObject().put("default", JSONObject()).put("Secret sauce", JSONObject())
            f.load("moa.default_preset" to "default", "moa.presets" to presets)
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("moa.default_preset", "Secret sauce"))
            assertEquals("Secret sauce", f.bodyOf(f.take()).getJSONObject("config")
                .getJSONObject("moa").getString("default_preset"))
            assertEquals("Secret sauce", f.model.state.value.settings.getString("moa.default_preset"))
            val before = f.server.requestCount
            assertTrue(runCatching { f.model.set("moa.default_preset", "Missing preset") }.isFailure)
            assertTrue(runCatching { f.model.set("moa.default_preset", " padded ") }.isFailure)
            assertEquals(before, f.server.requestCount)
        }
    }
}
