package dev.hermes.android.hermesprofileui

import dev.hermes.android.data.NativeHermesSettingsState
import dev.hermes.android.hermescore.envelope
import dev.hermes.android.hermescore.HermesSettingsFixture
import dev.hermes.android.hermescore.jsonArray
import dev.hermes.android.ui.ProfileHermesModelErrorKeys
import dev.hermes.android.ui.profileHermesIsManagedConfig
import dev.hermes.android.ui.profileFallbacksAreCustom
import dev.hermes.android.ui.profileHelperEffort
import dev.hermes.android.ui.profileHermesManaged
import dev.hermes.android.ui.profileHermesModelBinding
import dev.hermes.android.ui.profileModelErrorKey
import dev.hermes.android.ui.setTtsProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The UI's model bindings and managed-config rule, exercised against the profile-scoped model reads and writes. */
class ProfileHermesWriteIntegrationTest {
    private val tasks = listOf("vision", "title_generation", "approval", "delegation", "cron", "background_review", "goal_judge", "moa_reference", "moa_aggregator")

    private suspend fun HermesSettingsFixture.loadBindings() = load(
        "auxiliary.vision.provider" to "auto", "auxiliary.vision.model" to "",
        "auxiliary.title_generation.provider" to "auto", "auxiliary.title_generation.model" to "",
        "auxiliary.approval.provider" to "auto", "auxiliary.approval.model" to "",
        "delegation.provider" to "", "delegation.model" to "",
        "cron.model_provider" to "", "cron.model" to "",
        "auxiliary.background_review.provider" to "auto", "auxiliary.background_review.model" to "",
        "auxiliary.goal_judge" to JSONObject().put("provider", "auto").put("model", ""),
    )

    @Test fun uiModelBindingsWriteOneProfileScopedPairRequestEach() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.loadBindings()
            tasks.forEach { task ->
                val binding = requireNotNull(profileHermesModelBinding(task)) { task }
                val before = f.server.requestCount
                f.enqueue(body = JSONObject().put("ok", true))
                assertTrue(task, f.model.setModel(binding.task, "openrouter", "picked-$task"))
                assertEquals("$task makes one request", before + 1, f.server.requestCount)
                val request = f.take()
                assertNull(request.requestUrl!!.query)
                val body = f.bodyOf(request)
                assertEquals("work", body.getString("profile"))
                if (binding.aux) {
                    assertEquals("POST", request.method)
                    assertEquals("/api/model/set", request.requestUrl!!.encodedPath)
                    assertEquals(task, body.getString("task"))
                    assertEquals("openrouter", body.getString("provider"))
                    assertEquals("picked-$task", body.getString("model"))
                } else {
                    assertEquals("PUT", request.method)
                    assertEquals("/api/config", request.requestUrl!!.encodedPath)
                    val config = body.getJSONObject("config")
                    when (task) {
                        "delegation" -> {
                            val block = config.getJSONObject("delegation")
                            assertEquals("openrouter", block.getString("provider"))
                            assertEquals("picked-$task", block.getString("model"))
                        }
                        "cron" -> {
                            val block = config.getJSONObject("cron")
                            assertEquals("openrouter", block.getString("model_provider"))
                            assertEquals("picked-$task", block.getString("model"))
                        }
                        else -> {
                            val block = config.getJSONObject("auxiliary").getJSONObject(task)
                            assertEquals(setOf("provider", "model"), block.keys().asSequence().toSet())
                            assertEquals("openrouter", block.getString("provider"))
                            assertEquals("picked-$task", block.getString("model"))
                        }
                    }
                }
                val settings = f.model.state.value.settings
                when (task) {
                    "delegation" -> {
                        assertEquals("openrouter", settings.getString("delegation.provider"))
                        assertEquals("picked-$task", settings.getString("delegation.model"))
                    }
                    "cron" -> {
                        assertEquals("openrouter", settings.getString("cron.model_provider"))
                        assertEquals("picked-$task", settings.getString("cron.model"))
                    }
                    "background_review" -> {
                        assertEquals("openrouter", settings.getString("auxiliary.background_review.provider"))
                        assertEquals("picked-$task", settings.getString("auxiliary.background_review.model"))
                    }
                    "goal_judge", "moa_reference", "moa_aggregator" -> {
                        val block = settings.getJSONObject("auxiliary.$task")
                        assertEquals("openrouter", block.getString("provider"))
                        assertEquals("picked-$task", block.getString("model"))
                    }
                    else -> {
                        assertEquals("openrouter", settings.getString("auxiliary.$task.provider"))
                        assertEquals("picked-$task", settings.getString("auxiliary.$task.model"))
                    }
                }
            }
        }
    }

    @Test fun modelsDefaultEffortWritesAnExplicitNullSoHermesReplacesTheOldEffort() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load("auxiliary.goal_judge" to JSONObject().put("provider", "openai").put("model", "judge")
                .put("reasoning_effort", "high").put("enabled", true))
            val block = profileHelperEffort(f.model.state.value.settings.getJSONObject("auxiliary.goal_judge"), "")
            // Hermes deep-merges dicts, so dropping the key would keep "high"; null is what means the provider default.
            assertTrue("the block keeps the key", block.has("reasoning_effort"))
            assertTrue("the block sends null", block.isNull("reasoning_effort"))
            assertEquals("openai", block.getString("provider"))
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.set("auxiliary.goal_judge", block))
            val written = f.bodyOf(f.take()).getJSONObject("config").getJSONObject("auxiliary").getJSONObject("goal_judge")
            assertTrue(written.has("reasoning_effort") && written.isNull("reasoning_effort"))
            assertEquals("judge", written.getString("model"))
            assertEquals("the picked effort is written back", "medium",
                profileHelperEffort(block, "medium").getString("reasoning_effort"))
        }
    }

    @Test fun aBackupModelHermesFillsBeyondProviderAndModelKeepsTheSheetReadOnly() {
        val plain = jsonArray(
            JSONObject().put("provider", "openrouter").put("model", "backup"),
            JSONObject().put("provider", "openai").put("model", "second"),
        )
        assertFalse(profileFallbacksAreCustom(plain))
        assertFalse(profileFallbacksAreCustom(null))
        assertFalse(profileFallbacksAreCustom(jsonArray()))
        assertTrue(profileFallbacksAreCustom(JSONArray(plain.toString())
            .put(JSONObject().put("provider", "custom").put("model", "llama").put("custom", true))))
    }

    @Test fun expensiveConfirmationRetriesWithoutDialogAndRefusalRestoresTheSavedPick() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.loadBindings()
            val binding = requireNotNull(profileHermesModelBinding("title_generation"))
            f.enqueue(body = JSONObject().put("ok", false).put("confirm_required", true).put("confirm_message", "Synthetic expensive model"))
            f.enqueue(body = JSONObject().put("ok", true))
            assertTrue(f.model.setModel(binding.task, "openrouter", "expensive-model"))
            val first = f.bodyOf(f.take())
            val retry = f.bodyOf(f.take())
            assertFalse(first.has("confirm_expensive_model"))
            assertTrue(retry.getBoolean("confirm_expensive_model"))
            assertEquals("expensive-model", f.model.state.value.settings.getString("auxiliary.title_generation.model"))
            assertTrue(f.model.state.value.errorKey.isBlank())

            f.enqueue(body = JSONObject().put("ok", false).put("confirm_required", true))
            f.enqueue(body = JSONObject().put("ok", false).put("confirm_required", true))
            assertFalse(f.model.setModel(binding.task, "openrouter", "guarded-model"))
            f.take(); f.take()
            val state = f.model.state.value
            assertEquals("openrouter", state.settings.getString("auxiliary.title_generation.provider"))
            assertEquals("expensive-model", state.settings.getString("auxiliary.title_generation.model"))
            assertEquals(profileModelErrorKey(binding), state.errorKey)
            assertEquals(409, state.errorStatus)
            assertTrue(state.errorDetail.isNotBlank())
            assertFalse("model 409 is a refusal, not a managed config", profileHermesManaged(state))
        }
    }

    @Test fun managedConfigDetectionSeparatesConfig409FromEveryModelTaskAndReset() {
        assertTrue(profileHermesIsManagedConfig(409, "memory.write_approval"))
        assertFalse(profileHermesIsManagedConfig(400, "memory.write_approval"))
        ProfileHermesModelErrorKeys.forEach { key -> assertFalse(key, profileHermesIsManagedConfig(409, key)) }
        assertFalse(profileHermesIsManagedConfig(409, "__reset__"))
        assertFalse(profileHermesIsManagedConfig(409, "auxiliary.vision.reasoning_effort"))
        assertTrue(profileHermesIsManagedConfig(409, "delegation.reasoning_effort"))
        assertTrue(profileHermesManaged(NativeHermesSettingsState(errorKey = "display.personality", errorStatus = 409)))
    }

    @Test fun configRefusalRestoresTheStoredValueAndFlagsManagedConfig() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load("memory.write_approval" to false)
            f.enqueue(code = 409, body = JSONObject().put("detail", "Set by your admin"))
            assertFalse(f.model.set("memory.write_approval", true))
            val state = f.model.state.value
            assertFalse(state.settings.getBoolean("memory.write_approval"))
            assertEquals("memory.write_approval", state.errorKey)
            assertEquals(409, state.errorStatus)
            assertTrue(state.errorDetail.contains("Set by your admin"))
            assertTrue(profileHermesManaged(state))
        }
    }

    @Test fun switchingVoiceServiceWritesOnceThenReloadsTheNewProvidersFields() = runBlocking {
        HermesSettingsFixture("work").use { f ->
            f.load("tts.provider" to "openai", "tts.voice" to "alloy")
            f.enqueue(body = JSONObject().put("ok", true))
            f.enqueue(body = envelope("work", "tts.provider" to "elevenlabs", "tts.voice_id" to "voice-id", "tts.model_id" to "model-id"))
            assertTrue(f.model.setTtsProvider("elevenlabs"))
            val write = f.take()
            val reload = f.take()
            assertEquals("PUT", write.method)
            assertEquals("/api/config", write.requestUrl!!.encodedPath)
            assertEquals("elevenlabs", f.bodyOf(write).getJSONObject("config").getJSONObject("tts").getString("provider"))
            assertEquals("GET", reload.method)
            assertEquals("/api/plugins/beacon/mobile/hermes-settings", reload.requestUrl!!.encodedPath)
            val settings = f.model.state.value.settings
            assertEquals("elevenlabs", settings.getString("tts.provider"))
            assertEquals("voice-id", settings.getString("tts.voice_id"))
            assertEquals("model-id", settings.getString("tts.model_id"))
            assertFalse(settings.has("tts.voice"))
            assertFalse(f.model.state.value.busy)
        }
    }

    @Test fun twoProfilesReadAndWriteTheirOwnSettingsOnly() = runBlocking {
        HermesSettingsFixture("work").use { work ->
            HermesSettingsFixture("personal").use { personal ->
                work.load("auxiliary.title_generation.provider" to "auto", "auxiliary.title_generation.model" to "")
                personal.load("auxiliary.title_generation.provider" to "auto", "auxiliary.title_generation.model" to "")
                val before = personal.server.requestCount
                work.enqueue(body = JSONObject().put("ok", true))
                assertTrue(work.model.setModel("title_generation", "openrouter", "work-model"))
                assertEquals("work", work.bodyOf(work.take()).getString("profile"))
                assertEquals("work-model", work.model.state.value.settings.getString("auxiliary.title_generation.model"))
                assertEquals("auto", personal.model.state.value.settings.getString("auxiliary.title_generation.provider"))
                assertEquals("", personal.model.state.value.settings.getString("auxiliary.title_generation.model"))
                assertEquals("personal profile untouched", before, personal.server.requestCount)

                personal.enqueue(body = JSONObject().put("ok", true))
                assertTrue(personal.model.setModel("title_generation", "anthropic", "personal-model"))
                assertEquals("personal", personal.bodyOf(personal.take()).getString("profile"))
                assertEquals("personal-model", personal.model.state.value.settings.getString("auxiliary.title_generation.model"))
                assertEquals("work-model", work.model.state.value.settings.getString("auxiliary.title_generation.model"))
            }
        }
    }
}
