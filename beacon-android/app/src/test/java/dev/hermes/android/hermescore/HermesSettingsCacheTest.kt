package dev.hermes.android.hermescore

import dev.hermes.android.core.Scope
import dev.hermes.android.data.HERMES_SETTINGS_CACHE_KEY
import dev.hermes.android.data.HERMES_SETTINGS_PATH
import dev.hermes.android.data.NativeHermesSettings
import dev.hermes.android.data.ScreenCache
import dev.hermes.android.data.screenReadCacheable
import dev.hermes.android.data.screenReadIdentity
import dev.hermes.android.data.screenRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HermesSettingsCacheTest {
    @Test fun settingsReadIsCacheableOnlyForItsProfileScopeAndAccountKey() {
        val request = screenRequest(HERMES_SETTINGS_PATH, emptyMap())
        assertEquals(HERMES_SETTINGS_PATH, request)
        assertTrue(screenReadCacheable(HERMES_SETTINGS_PATH, emptyMap(), "work"))
        assertTrue(screenReadCacheable(HERMES_SETTINGS_PATH, mapOf("profile" to "work"), "work"))
        assertFalse(screenReadCacheable(HERMES_SETTINGS_PATH, mapOf("profile" to "work"), "personal"))
        assertFalse(screenReadCacheable(HERMES_SETTINGS_PATH, mapOf("path" to "extra"), "work"))
        assertFalse(screenReadCacheable(HERMES_SETTINGS_PATH, emptyMap(), ""))

        val aWork = Scope("https://a.example", "owner-a", "work", nativeProvider = "fixture")
        val aPersonal = aWork.copy(profile = "personal")
        val bWork = Scope("https://b.example", "owner-b", "work", nativeProvider = "fixture")
        val identities = setOf(
            screenReadIdentity(aWork, HERMES_SETTINGS_PATH, emptyMap(), 1),
            screenReadIdentity(aPersonal, HERMES_SETTINGS_PATH, emptyMap(), 1),
            screenReadIdentity(bWork, HERMES_SETTINGS_PATH, emptyMap(), 1),
        )
        assertEquals(3, identities.size)
    }

    @Test fun cachePutAndDiskParseProjectEveryRowAndNeverLeakSecrets() = runBlocking {
        val storage = HashMap<String, String>()
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val screens = ScreenCache(
            { scope -> storage[scope.key] },
            { scope, value -> storage[scope.key] = value },
            { scope -> storage.remove(scope.key) },
            jobs,
            quietMs = 60_000,
        )
        try {
            val aWork = Scope("https://a.example", "owner-a", "work", nativeProvider = "fixture")
            val aPersonal = aWork.copy(profile = "personal")
            val bWork = Scope("https://b.example", "owner-b", "work", nativeProvider = "fixture")
            val scopes = listOf(aWork, aPersonal, bWork)
            val names = listOf("a-work", "a-personal", "b-work")
            for ((index, scope) in scopes.withIndex()) {
                screens.open(scope)
                val answer = JSONObject()
                    .put("profile", scope.profile)
                    .put("settings", JSONObject()
                        .put("model.default", names[index])
                        .put("auxiliary.vision.provider", "openai")
                        .put("auxiliary.vision.base_url", "https://secret-base.invalid")
                        .put("auxiliary.vision.api_key", "synthetic-secret-key")
                        .put("tts.provider", "openai")
                        .put("tts.voice", "alloy")
                        .put("tts.model", "gpt-4o-mini-tts")
                        .put("tts.voice_id", "not-openai")
                        .put("unknown.setting", "drop")
                        .put("moa.trace_dir", "C:/private-traces"))
                    .put("api_key", "synthetic-secret-key")
                screens.put(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH, 10L + index, answer)
                val saved = screens.get(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH)
                assertNotNull(saved)
                assertEquals(setOf("profile", "settings"), saved!!.keys().asSequence().toSet())
                assertEquals(scope.profile, saved.getString("profile"))
                assertEquals(names[index], saved.getJSONObject("settings").getString("model.default"))
                assertEquals("alloy", saved.getJSONObject("settings").getString("tts.voice"))
                assertFalse(saved.getJSONObject("settings").has("tts.voice_id"))
                assertFalse(saved.getJSONObject("settings").has("unknown.setting"))
                val text = saved.toString()
                for (secret in listOf("synthetic-secret-key", "secret-base.invalid", "private-traces", "api_key", "base_url")) {
                    assertFalse(secret, text.contains(secret))
                }
            }
            assertEquals("a-work", screens.get(aWork, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH)!!.getJSONObject("settings").getString("model.default"))
            assertEquals("a-personal", screens.get(aPersonal, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH)!!.getJSONObject("settings").getString("model.default"))
            assertEquals("b-work", screens.get(bWork, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH)!!.getJSONObject("settings").getString("model.default"))
            assertNotNull(screens.sameRequest(aWork, HERMES_SETTINGS_PATH))
            assertEquals("work", screens.sameRequest(aWork, HERMES_SETTINGS_PATH)!!.profile)
            assertNull(screens.sameRequest(aWork.copy(owner = "other"), HERMES_SETTINGS_PATH))

            screens.flush(aWork)
            val disk = storage[aWork.copy(profile = "", session = "").key]
            assertNotNull(disk)
            for (secret in listOf("synthetic-secret-key", "secret-base.invalid", "private-traces", "api_key", "base_url", "unknown.setting")) {
                assertFalse(secret, disk!!.contains(secret))
            }

            // A tampered on-disk row is projected on read: forbidden subtrees never reach app state.
            val tampered = JSONObject(disk!!)
            val rows = tampered.getJSONArray("e")
            val workRow = (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.getString("p") == "work" }
            workRow.put("d", JSONObject()
                .put("profile", "work")
                .put("settings", JSONObject()
                    .put("model.default", "tampered-model")
                    .put("auxiliary.goal_judge", JSONObject().put("provider", "openai").put("model", "judge")
                        .put("api_key", "synthetic-secret-key").put("base_url", "https://secret-base.invalid"))
                    .put("fallback_providers", org.json.JSONArray().put(JSONObject().put("provider", "openai")
                        .put("model", "fallback").put("api_key", "synthetic-secret-key")))
                    .put("tts.provider", "edge")
                    .put("tts.voice", "aria")
                    .put("tts.model", "not-edge")
                    .put("moa.trace_dir", "C:/private-traces")
                    .put("unknown.setting", "drop"))
                .put("api_key", "synthetic-secret-key"))
            storage[aWork.copy(profile = "", session = "").key] = tampered.toString()
            val reread = ScreenCache(
                { scope -> storage[scope.key] },
                { _, _ -> },
                { scope -> storage.remove(scope.key) },
                jobs,
                quietMs = 10,
            )
            reread.open(aWork)
            val projected = reread.get(aWork, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH)
            assertNotNull(projected)
            val settings = projected!!.getJSONObject("settings")
            assertEquals("tampered-model", settings.getString("model.default"))
            assertEquals("aria", settings.getString("tts.voice"))
            assertFalse(settings.has("tts.model"))
            assertFalse(settings.has("unknown.setting"))
            assertFalse(projected.toString().contains("synthetic-secret-key"))
            assertFalse(projected.toString().contains("secret-base.invalid"))
            assertFalse(projected.toString().contains("private-traces"))

            // A cached answer naming another profile is never installed.
            workRow.remove("d")
            workRow.put("d", envelope("personal", "model.default" to "wrong-profile"))
            storage[aWork.copy(profile = "", session = "").key] = tampered.toString()
            val rejected = ScreenCache(
                { scope -> storage[scope.key] },
                { _, _ -> },
                { scope -> storage.remove(scope.key) },
                jobs,
                quietMs = 10,
            )
            rejected.open(aWork)
            assertNull(rejected.get(aWork, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH))
        } finally {
            jobs.cancel()
        }
    }

    @Test fun aReadAnsweredAfterAWriteIsDiscardedAndNeverReplacesTheCachedAnswer() = runBlocking {
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val storage = HashMap<String, String>()
            val screens = ScreenCache(
                { scope -> storage[scope.key] },
                { scope, value -> storage[scope.key] = value },
                { scope -> storage.remove(scope.key) },
                jobs,
                quietMs = 10,
            )
            HermesSettingsFixture("work").use { f ->
                val entered = CountDownLatch(1)
                val gate = CountDownLatch(1)
                f.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        entered.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                        return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                            .setBody(envelope("work", "memory.memory_enabled" to true).toString())
                    }
                }
                val scope = f.client.scope
                screens.open(scope)
                val model = NativeHermesSettings(f.client, screens = screens, rpc = { _, params ->
                    JSONObject().put("ok", true).put("value", params.opt("value"))
                })
                val loading = async(Dispatchers.Default) { model.load(force = true) }
                assertTrue("the read reached the server", entered.await(5, TimeUnit.SECONDS))
                // A switch saved from another screen invalidates the settings read before this answer arrives.
                screens.invalidate(scope, HERMES_SETTINGS_PATH)
                gate.countDown()
                assertNotNull(loading.await())
                f.take()
                val state = model.state.value
                assertFalse("the older answer is not installed", state.loaded)
                assertFalse("the screen is not left mid-refresh", state.busy)
                assertNull(screens.get(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH))
            }
        } finally {
            jobs.cancel()
        }
    }

    @Test fun modelShowsValidatedCachedValueFirstThenRefreshesLive() = runBlocking {
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val storage = HashMap<String, String>()
            val screens = ScreenCache(
                { scope -> storage[scope.key] },
                { scope, value -> storage[scope.key] = value },
                { scope -> storage.remove(scope.key) },
                jobs,
                quietMs = 10,
            )
            HermesSettingsFixture("work").use { f ->
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
                f.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        entered.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                        return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                            .setBody(envelope("work", "timezone" to "Live Zone", "model.default" to "live-model").toString())
                    }
                }
                val scope = f.client.scope
                screens.open(scope)
                screens.put(scope, HERMES_SETTINGS_CACHE_KEY, HERMES_SETTINGS_PATH, 10L,
                    envelope("work", "timezone" to "Cached Zone", "model.default" to "cached-model",
                        "auxiliary.vision" to JSONObject().put("api_key", "synthetic-secret-key")))
                val model = NativeHermesSettings(f.client, screens = screens, rpc = { _, params ->
                    JSONObject().put("ok", true).put("value", params.opt("value"))
                })
                val loading = async(Dispatchers.Default) { model.load(force = false) }
                withTimeout(5_000) {
                    while (model.state.value.settings.optString("timezone") != "Cached Zone") delay(10)
                }
                assertEquals("cached-model", model.state.value.settings.getString("model.default"))
                assertFalse(model.state.value.toString().contains("synthetic-secret-key"))
                assertTrue("live refresh reached the server", entered.await(5, TimeUnit.SECONDS))
                gate.countDown()
                assertNotNull(loading.await())
                val request = f.take()
                assertEquals("work", request.requestUrl!!.queryParameter("beacon_profile"))
                val state = model.state.value
                assertEquals("Live Zone", state.settings.getString("timezone"))
                assertEquals("live-model", state.settings.getString("model.default"))
                assertTrue(state.loaded)
                assertFalse(state.unavailable)
            }
        } finally {
            jobs.cancel()
        }
    }
}
