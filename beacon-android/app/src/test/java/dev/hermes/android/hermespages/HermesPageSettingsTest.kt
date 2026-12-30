package dev.hermes.android.hermespages

import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeHermesSettingsState
import dev.hermes.android.hermescore.HermesSettingsFixture
import dev.hermes.android.hermescore.bodyText
import dev.hermes.android.hermescore.envelope
import dev.hermes.android.tasks.NativeSchedules
import dev.hermes.android.ui.NativeHermesSettingPage
import dev.hermes.android.ui.nativeHermesSettingPage
import dev.hermes.android.ui.memoryOffForNewChats
import dev.hermes.android.ui.nativeHermesSettingPageTitle
import dev.hermes.android.ui.phoneTimeZoneOfferVisible
import dev.hermes.android.ui.profileHermesManaged
import dev.hermes.android.ui.profileSettingRoute
import dev.hermes.android.ui.profileSettingSearchEntries
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Row 461, 465 and 468 logic, writes and profile scope against synthetic Hermes responses. */
class HermesPageSettingsTest {
    private fun app(): File =
        requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })

    @Test fun directSearchEntriesChangeOnlyRow468() {
        val entries = profileSettingSearchEntries().filter { it.row in 457..469 }
        val expected = mapOf(
            457 to listOf(profileSettingRoute("profile-settings")),
            458 to listOf(profileSettingRoute("default-model")),
            459 to listOf(profileSettingRoute("personality"), profileSettingRoute("open-tools"), profileSettingRoute("auto-speech"), profileSettingRoute("busy-input-mode")),
            460 to listOf(profileSettingRoute("open-tools"), profileSettingRoute("open-mcp")),
            461 to listOf("Memory"),
            462 to listOf(profileSettingRoute("add-provider")),
            463 to listOf(profileSettingRoute("provider-default-model")),
            464 to listOf("Settings"),
            465 to listOf("Session checkpoints"),
            466 to listOf(profileSettingRoute("write-description")),
            467 to listOf(profileSettingRoute("rename-profile")),
            468 to listOf(profileSettingRoute("phone-time-zone")),
            469 to listOf("Pairing"),
        )
        val actual = entries.groupBy { it.row }.mapValues { (_, rows) -> rows.map { it.route }.distinct() }
        assertEquals(expected, actual)
    }

    @Test fun directSettingPagesCoverExactlyTheOwnedTargets() {
        assertEquals(NativeHermesSettingPage.Memory, nativeHermesSettingPage(profileSettingRoute("remember-notes")))
        assertEquals(NativeHermesSettingPage.Memory, nativeHermesSettingPage(profileSettingRoute("remember-about-you")))
        assertEquals(NativeHermesSettingPage.Memory, nativeHermesSettingPage(profileSettingRoute("notes-approval")))
        assertEquals(NativeHermesSettingPage.Memory, nativeHermesSettingPage(profileSettingRoute("skills-approval")))
        assertEquals(NativeHermesSettingPage.FileBackups, nativeHermesSettingPage(profileSettingRoute("save-file-versions")))
        assertEquals(NativeHermesSettingPage.SchedulesTimeZone, nativeHermesSettingPage(profileSettingRoute("phone-time-zone")))
        assertNull(nativeHermesSettingPage(profileSettingRoute("time-zone")))
        assertNull(nativeHermesSettingPage(profileSettingRoute("open-tools")))
        assertNull(nativeHermesSettingPage(profileSettingRoute("profile-settings")))
        assertNull(nativeHermesSettingPage("Schedules"))
        assertEquals("Memory", nativeHermesSettingPageTitle(NativeHermesSettingPage.Memory))
        assertEquals("Earlier versions", nativeHermesSettingPageTitle(NativeHermesSettingPage.FileBackups))
        assertEquals("Schedules", nativeHermesSettingPageTitle(NativeHermesSettingPage.SchedulesTimeZone))
    }

    @Test fun theOffForNewChatsPillPutsTheSettingsSwitchOnAgentNotesOnly() {
        // About you keeps its own document flag: user_profile_enabled false still says off while memory_enabled is true.
        assertTrue(memoryOffForNewChats("user", enabled = false, memoryEnabled = true))
        assertFalse(memoryOffForNewChats("user", enabled = true, memoryEnabled = false))
        // Agent notes follows the loaded switch from the settings read.
        assertTrue(memoryOffForNewChats("memory", enabled = true, memoryEnabled = false))
        assertFalse(memoryOffForNewChats("memory", enabled = false, memoryEnabled = true))
        // A plugin without the settings route, or a read still loading, falls back to the document itself.
        assertTrue(memoryOffForNewChats("memory", enabled = false, memoryEnabled = null))
        assertFalse(memoryOffForNewChats("memory", enabled = true, memoryEnabled = null))
    }

    @Test fun phoneTimeZoneOfferOnlyAppearsWhenTheSavedZoneIsBlankAndTheShownClockDiffers() {
        assertTrue(phoneTimeZoneOfferVisible("", "Asia/Tokyo", "Asia/Dubai"))
        assertFalse(phoneTimeZoneOfferVisible("America/New_York", "Asia/Tokyo", "Asia/Dubai"))
        assertFalse(phoneTimeZoneOfferVisible("", "Asia/Dubai", "Asia/Dubai"))
        assertFalse(phoneTimeZoneOfferVisible("", "UTC", "Etc/UTC"))
        assertFalse(phoneTimeZoneOfferVisible("", "", "Asia/Dubai"))
        assertFalse(phoneTimeZoneOfferVisible("", "Not/A_Zone", "Asia/Dubai"))
        assertFalse(phoneTimeZoneOfferVisible("", "Asia/Tokyo", "Not/A_Zone"))
        assertFalse(phoneTimeZoneOfferVisible("", "Asia/Tokyo", null))

        val blank = NativeHermesSettingsState(
            profile = "work", loaded = true, settings = JSONObject().put("timezone", ""),
        )
        assertTrue(phoneTimeZoneOfferVisible(blank, "Asia/Tokyo", "Asia/Dubai"))
        assertFalse(phoneTimeZoneOfferVisible(blank.copy(loaded = false), "Asia/Tokyo", "Asia/Dubai"))
        assertFalse(phoneTimeZoneOfferVisible(blank.copy(unavailable = true), "Asia/Tokyo", "Asia/Dubai"))
        assertFalse(phoneTimeZoneOfferVisible(NativeHermesSettingsState(loaded = true, settings = JSONObject()), "Asia/Tokyo", "Asia/Dubai"))
    }

    @Test fun memorySkillAndCheckpointWritesUseExactProfileScopedConfigLeaves() = runBlocking<Unit> {
        HermesSettingsFixture("work").use { fixture ->
            fixture.load(
                "memory.memory_enabled" to false,
                "memory.write_approval" to false,
                "skills.write_approval" to false,
                "checkpoints.enabled" to false,
            )
            for ((key, block) in listOf(
                "memory.memory_enabled" to ("memory" to "memory_enabled"),
                "memory.write_approval" to ("memory" to "write_approval"),
                "skills.write_approval" to ("skills" to "write_approval"),
                "checkpoints.enabled" to ("checkpoints" to "enabled"),
            )) {
                fixture.enqueue(body = JSONObject().put("ok", true))
                assertTrue(key, fixture.model.set(key, true))
                val request = fixture.take()
                assertEquals("PUT", request.method)
                assertEquals("/api/config", request.requestUrl!!.encodedPath)
                assertNull(request.requestUrl!!.query)
                val body = fixture.bodyOf(request)
                assertEquals("work", body.getString("profile"))
                assertTrue(key, body.getJSONObject("config").getJSONObject(block.first).getBoolean(block.second))
                assertEquals(1, body.getJSONObject("config").length())
                assertTrue(key, fixture.model.state.value.settings.getBoolean(key))
                assertEquals("", fixture.model.state.value.errorKey)
            }
        }
    }

    @Test fun switchValueIsOptimisticWhilePendingThenStaysSaved() = runBlocking<Unit> {
        HermesSettingsFixture("work").use { fixture ->
            fixture.load("memory.memory_enabled" to false)
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            val captured = AtomicReference<RecordedRequest>()
            fixture.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    captured.set(request)
                    arrived.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                        .setBody(JSONObject().put("ok", true).toString())
                }
            }
            val result = CompletableDeferred<Boolean>()
            val job = launch(Dispatchers.Default) { result.complete(fixture.model.set("memory.memory_enabled", true)) }
            assertTrue("config write did not start", arrived.await(5, TimeUnit.SECONDS))
            val pending = fixture.model.state.value
            assertTrue("optimistic value", pending.settings.getBoolean("memory.memory_enabled"))
            assertTrue(pending.busy)
            assertEquals("memory.memory_enabled", pending.saving)
            release.countDown()
            assertTrue(result.await())
            job.join()
            val request = requireNotNull(captured.get())
            val body = fixture.bodyOf(request)
            assertEquals("work", body.getString("profile"))
            assertEquals(true, body.getJSONObject("config").getJSONObject("memory").getBoolean("memory_enabled"))
            val done = fixture.model.state.value
            assertTrue(done.settings.getBoolean("memory.memory_enabled"))
            assertFalse(done.busy)
            assertEquals("", done.saving)
        }
    }

    @Test fun refusalRestoresTheStoredValueAndManaged409UsesTheSharedRule() = runBlocking<Unit> {
        HermesSettingsFixture("work").use { fixture ->
            fixture.load("memory.write_approval" to false, "skills.write_approval" to false)
            fixture.enqueue(code = 400, body = json("detail" to "Synthetic refusal"))
            assertFalse(fixture.model.set("memory.write_approval", true))
            val refused = fixture.model.state.value
            assertFalse(refused.settings.getBoolean("memory.write_approval"))
            assertEquals("memory.write_approval", refused.errorKey)
            assertEquals(400, refused.errorStatus)
            assertFalse(profileHermesManaged(refused))
            fixture.take()

            fixture.enqueue(code = 409, body = json("detail" to "Set by your admin"))
            assertFalse(fixture.model.set("skills.write_approval", true))
            val managed = fixture.model.state.value
            assertFalse(managed.settings.getBoolean("skills.write_approval"))
            assertEquals("skills.write_approval", managed.errorKey)
            assertEquals(409, managed.errorStatus)
            assertTrue(profileHermesManaged(managed))
            fixture.take()
        }
    }

    @Test fun phoneTimeZoneUsesProfileScopedConfigAndReloadsTheSavedState() = runBlocking<Unit> {
        HermesSettingsFixture("work").use { fixture ->
            fixture.load("timezone" to "")
            fixture.enqueue(body = JSONObject().put("ok", true))
            assertTrue(fixture.model.set("timezone", "Asia/Tokyo"))
            val write = fixture.take()
            assertEquals("PUT", write.method)
            assertEquals("/api/config", write.requestUrl!!.encodedPath)
            assertNull(write.requestUrl!!.query)
            val writeBody = fixture.bodyOf(write)
            assertEquals("work", writeBody.getString("profile"))
            assertEquals("Asia/Tokyo", writeBody.getJSONObject("config").getString("timezone"))
            assertEquals("Asia/Tokyo", fixture.model.state.value.settings.getString("timezone"))

            fixture.enqueue(body = envelope("work", "timezone" to "Asia/Tokyo"))
            fixture.model.load(force = false)
            val reload = fixture.take()
            assertEquals("GET", reload.method)
            assertEquals("/api/plugins/beacon/mobile/hermes-settings", reload.requestUrl!!.encodedPath)
            assertEquals("work", reload.requestUrl!!.queryParameter("beacon_profile"))
            assertNull(reload.requestUrl!!.queryParameter("profile"))
            assertEquals("Asia/Tokyo", fixture.model.state.value.settings.getString("timezone"))
        }
    }

    @Test fun twoProfilesKeepTheirMemoryAndCheckpointValuesIsolated() = runBlocking<Unit> {
        HermesSettingsFixture("work").use { work ->
            HermesSettingsFixture("personal").use { personal ->
                work.load("memory.memory_enabled" to false, "checkpoints.enabled" to false)
                personal.load("memory.memory_enabled" to true, "checkpoints.enabled" to true)
                val personalReads = personal.server.requestCount
                work.enqueue(body = JSONObject().put("ok", true))
                assertTrue(work.model.set("memory.memory_enabled", true))
                assertEquals("work", work.bodyOf(work.take()).getString("profile"))
                work.enqueue(body = JSONObject().put("ok", true))
                assertTrue(work.model.set("checkpoints.enabled", true))
                assertEquals("work", work.bodyOf(work.take()).getString("profile"))
                assertTrue(work.model.state.value.settings.getBoolean("memory.memory_enabled"))
                assertTrue(work.model.state.value.settings.getBoolean("checkpoints.enabled"))
                assertTrue(personal.model.state.value.settings.getBoolean("memory.memory_enabled"))
                assertTrue(personal.model.state.value.settings.getBoolean("checkpoints.enabled"))
                assertEquals("personal profile untouched", personalReads, personal.server.requestCount)
            }
        }
    }

    @Test fun changedZoneFormStillRefusesToSaveAgainstAStaleComputerZone() = runBlocking<Unit> {
        val server = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
                .setBody(JSONObject().put("timezone", "Asia/Tokyo").toString()))
            start()
        }
        val client = BeaconClient(AuthContext("https://schedule.example.com", emptyList(), "owner", "work", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val destination = server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
                chain.proceed(request.newBuilder().url(destination).build())
            }
        }
        try {
            val body = JSONObject()
                .put("job_id", "schedule-1")
                .put("_schedule_mode", "Fixed window")
                .put("_start_hour", 11)
                .put("_end_hour", 21)
                .put("_every_hours", 2)
                .put("_include_end", false)
                .put("_timezone", "Asia/Dubai")
                .put("_original", JSONObject().put("schedule", "0 10-21/2 * * *"))
                .put("schedule", "0 10-21/2 * * *")
            val failure = runCatching { NativeSchedules(client).call("/api/crons/update", emptyMap(), "POST", body) }.exceptionOrNull()
            assertTrue("expected the stale-zone refusal", failure is IllegalArgumentException)
            assertEquals("The time zone changed. Reopen this form to save.", failure?.message)
            assertEquals("the refused form must stop before the update request", 1, server.requestCount)
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun pageSettingsCopyExistsInAllFifteenNonEnglishCatalogues() {
        val catalog = JSONObject(File(app(), "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        val languages = catalog.keys().asSequence().filter { it != "en" }.toList()
        assertEquals(15, languages.size)
        val strings = listOf(
            "Remember notes", "Ask before saving notes", "Ask before changing skills", "Save file versions",
            "Use this phone's time zone", "Set by your admin", "Earlier versions", "Schedules",
            "Couldn't save this setting. Try again.", "Retry",
        )
        val missing = languages.flatMap { language ->
            val rows = catalog.getJSONObject(language)
            strings.filter { rows.optString(it.lowercase()).isBlank() }.map { "$language: $it" }
        }
        assertEquals("Missing translations: $missing", emptyList<String>(), missing)
    }
}
