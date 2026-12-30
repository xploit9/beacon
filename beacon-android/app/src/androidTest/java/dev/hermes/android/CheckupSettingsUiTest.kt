package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.ui.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Synthetic requests only; the coordinator runs this alongside the integrated native UI suite. */
class CheckupSettingsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Suppress("UNCHECKED_CAST") private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun field(vm: BeaconViewModel, name: String, value: Any?) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)

    /** Opens Settings › Assistant on [fixture] with the Assistant chat on profile "coder" while the active client stays on the default profile. */
    private fun withAssistant(fixture: NativeExperienceFixture, shown: State<Boolean> = mutableStateOf(true), block: (BeaconViewModel) -> Unit) {
        fixture.profileDisplayNames = mapOf("default" to "Personal profile")
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        check(!app.calls.state.value.active && app.calls.service == null)
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it[stringPreferencesKey("assistant_profile")] = "coder"; it[stringPreferencesKey("assistant_name")] = "Cypher" } }
            runBlocking { app.auth.persist(fixture.client.auth) }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile, authenticated = true, connected = true, restoringSession = false)
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme { if (shown.value) AssistantSettings(vm); val form by vm.form.collectAsState(); form?.let { NativeForm(vm, it) } } }
            }
            block(vm)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    @Test fun assistantUsesTheAssistantProfileAndNeverWritesUntilConfirmed() {
        val fixture = NativeExperienceFixture()
        fixture.checkupCapabilities = json("timezone" to "Asia/Dubai", "checkups_ready" to true)
        fixture.checkupPostEnabled = true
        fixture.checkupCapabilitiesFailure = true
        fixture.jobs.getValue("task-a").put("paused", true).put("enabled", false)
        withAssistant(fixture) { vm ->
            compose.waitUntil(15_000) { vm.data.value.any { (key, value) -> key.startsWith("checkup-capabilities:") && value.has("_error") } }
            val writes = { fixture.requests.filter { it.string("path").endsWith("/tasks/checkups") && it.string("method") == "POST" } }
            val reads = { fixture.requests.filter {
                it.string("method") == "GET" && (it.string("path").endsWith("/tasks/capabilities") || it.string("path") == "/api/cron/jobs")
            } }
            assertTrue(writes().isEmpty())
            // Check-in calls are a section of their own, with no expander; a failed read shows a short error and Retry instead of the switch.
            compose.onNodeWithTag("assistant-settings").performScrollToNode(hasText("Check-in calls"))
            compose.onNodeWithText("Couldn't load check-in calls").assertExists()
            compose.onAllNodesWithTag("assistant-checkups-toggle").assertCountEquals(0)
            fixture.checkupCapabilitiesFailure = false
            compose.onNodeWithTag("checkups-retry").performScrollTo().performClick()
            compose.waitUntil(15_000) { runCatching {
                compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("assistant-checkups-toggle"))
                compose.onNodeWithTag("assistant-checkups-toggle").assertIsEnabled().assertIsOff()
                check(reads().any { it.string("path").endsWith("/tasks/capabilities") } && reads().any { it.string("path") == "/api/cron/jobs" })
            }.isSuccess }
            assertTrue("Both reads belong to the assistant profile", reads().all { it.string("profile") == "coder" })
            // The switch is the decision (433): one tap installs, with no confirmation sheet to repeat the choice.
            compose.onNodeWithTag("assistant-checkups-toggle").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(15_000) { writes().size == 1 && vm.form.value == null }
            val request = writes().single()
            assertEquals("coder", request.string("profile"))
            assertEquals(0, request.getJSONObject("body").length())
            assertTrue(fixture.jobs.getValue("task-a").optBoolean("paused"))
            assertFalse(fixture.jobs.getValue("task-a").optBoolean("enabled"))
        }
    }

    /** Owner, 4 Nov 2026: check-ins come as often as the owner picks; the choice reaches Hermes and the switch says it. */
    @Test fun howOftenSendsTheChosenFrequencyAndTheSwitchSaysIt() {
        val fixture = NativeExperienceFixture()
        fixture.checkupCapabilities = json("timezone" to "Asia/Dubai", "checkups_ready" to true, "checkup_cadence" to "random",
            "checkup_cadences" to org.json.JSONArray(listOf("hourly", "every_2h", "every_3h", "random", "daily")))
        fixture.checkupPostEnabled = true
        fixture.jobs["checkups-job"] = json("id" to "checkups-job", "name" to "Beacon check-ins · 3–4 daily · local 10–22", "script" to "beacon-checkups.py",
            "no_agent" to true, "deliver" to "local", "paused" to false, "enabled" to true, "schedule" to json("kind" to "interval", "display" to "every 1m"))
        withAssistant(fixture) { vm ->
            val writes = { fixture.requests.filter { it.string("path").endsWith("/tasks/checkups") && it.string("method") == "POST" } }
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("checkin-cadence")); true }.getOrDefault(false) }
            compose.onNodeWithTag("assistant-checkups-toggle").assertTextContains("A few times a day", substring = true)
            compose.onNodeWithTag("checkin-cadence").performScrollTo().performClick()
            compose.onNodeWithTag("checkin-cadence-every_2h").performClick()
            compose.waitUntil(15_000) { writes().size == 1 }
            assertEquals("every_2h", writes().single().getJSONObject("body").getString("cadence"))
            assertEquals("coder", writes().single().string("profile"))
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("assistant-checkups-toggle").assertTextContains("Every 2 hours", substring = true); true }.getOrDefault(false) }
        }
    }

    /** Row 295, F11: saved check-in calls stay on screen offline and after a failed refresh; only a failed read says so, with Retry. */
    @Test fun aFailedRefreshKeepsTheSavedCheckInCallsOnScreen() {
        val fixture = NativeExperienceFixture()
        fixture.checkupCapabilities = json("timezone" to "Asia/Dubai", "checkups_ready" to true, "checkup_cadence" to "every_2h",
            "checkup_cadences" to org.json.JSONArray(listOf("hourly", "every_2h", "random")))
        fixture.jobs["checkups-job"] = json("id" to "checkups-job", "name" to "Beacon check-ins", "script" to "beacon-checkups.py",
            "no_agent" to true, "deliver" to "local", "paused" to false, "enabled" to true, "schedule" to json("kind" to "interval", "display" to "every 1m"))
        withAssistant(fixture) { vm ->
            fun connected(on: Boolean) = compose.runOnIdle { flow<AppState>(vm, "_ui").let { it.value = it.value.copy(connected = on) } }
            fun savedRows() {
                compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("checkin-cadence"))
                compose.onNodeWithTag("assistant-checkups-toggle").assertIsOn().assertTextContains("Every 2 hours", substring = true)
            }
            compose.waitUntil(15_000) { runCatching { savedRows() }.isSuccess }
            fixture.checkupCapabilitiesFailure = true
            connected(false)
            compose.waitForIdle()
            savedRows()
            compose.onNodeWithText("Couldn't load check-in calls").assertDoesNotExist()
            connected(true)
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("checkups-retry").assertExists() }.isSuccess }
            compose.onNodeWithText("Couldn't load check-in calls").assertExists()
            savedRows()
            fixture.checkupCapabilitiesFailure = false
            compose.onNodeWithTag("checkups-retry").performScrollTo().performClick()
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("checkups-retry").assertDoesNotExist() }.isSuccess }
            savedRows()
        }
    }

    @Test fun checkupCallsTurnOffByDeletingOnlyTheirOwnTask() {
        val fixture = NativeExperienceFixture()
        fixture.checkupCapabilities = json("timezone" to "Asia/Dubai", "checkups_ready" to true)
        fixture.jobs["checkups-job"] = json("id" to "checkups-job", "name" to "Beacon check-ups · 3–4 daily · local 10–22", "script" to "beacon-checkups.py",
            "no_agent" to true, "deliver" to "local", "paused" to false, "enabled" to true, "schedule" to json("kind" to "interval", "display" to "every 1m"))
        withAssistant(fixture) { vm ->
            val deletes = { fixture.requests.filter { it.string("path").startsWith("/api/cron/jobs/") && it.string("method") == "DELETE" } }
            // The section sits below the side button and approval cards: the page scrolls to it before the switch can be read.
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("assistant-checkups-toggle")); compose.onNodeWithTag("assistant-checkups-toggle").assertIsOn() }.isSuccess }
            compose.onNodeWithTag("assistant-checkups-toggle").performScrollTo().assertIsEnabled().performClick()
            compose.waitUntil(15_000) { deletes().size == 1 && vm.form.value == null && !fixture.jobs.containsKey("checkups-job") }
            assertEquals("/api/cron/jobs/checkups-job", deletes().single().string("path"))
            assertEquals("coder", deletes().single().string("profile"))
            // The owner's other schedules are untouched, and the switch follows the refreshed list.
            assertTrue(fixture.jobs.containsKey("task-a"))
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("assistant-checkups-toggle")); compose.onNodeWithTag("assistant-checkups-toggle").assertIsOff() }.isSuccess }
        }
    }

    @Test fun aPausedCheckupTaskResumesUnderTheAssistantProfile() {
        val fixture = NativeExperienceFixture()
        fixture.checkupCapabilities = json("timezone" to "Asia/Dubai", "checkups_ready" to true)
        fixture.jobs["checkups-job"] = json("id" to "checkups-job", "name" to "Beacon check-ins", "script" to "beacon-checkups.py",
            "no_agent" to true, "deliver" to "local", "paused" to true, "enabled" to false, "state" to "paused",
            "schedule" to json("kind" to "interval", "display" to "every 1m"))
        withAssistant(fixture) { vm ->
            val resume = { fixture.requests.filter { it.string("path").endsWith("/resume") && it.string("method") == "POST" } }
            compose.waitUntil(15_000) { runCatching {
                compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("assistant-checkups-toggle"))
                compose.onNodeWithTag("assistant-checkups-toggle").assertIsEnabled().assertIsOff()
            }.isSuccess }
            compose.onNodeWithTag("assistant-checkups-toggle").performClick()
            compose.waitUntil(15_000) { resume().size == 1 && vm.form.value == null }
            assertEquals("/api/cron/jobs/checkups-job/resume", resume().single().string("path"))
            assertEquals("coder", resume().single().string("profile"))
            assertFalse(fixture.jobs.getValue("checkups-job").optBoolean("paused"))
            compose.waitUntil(15_000) { runCatching { compose.onNodeWithTag("assistant-checkups-toggle").assertIsOn() }.isSuccess }
        }
    }

    @Test fun checkupSectionShowsTheAssistantNameAndNeverTheActiveProfileId() {
        val fixture = NativeExperienceFixture()
        fixture.checkupCapabilities = json("timezone" to "Asia/Dubai", "checkups_ready" to true)
        withAssistant(fixture) { _ ->
            val section = hasTestTag("settings-section:Check-in calls")
            compose.waitUntil(15_000) { runCatching {
                compose.onNodeWithTag("assistant-settings").performScrollToNode(section)
                compose.onNode(hasText("Cypher") and hasAnyAncestor(section)).assertExists()
            }.isSuccess }
            compose.onNode(hasText("Cypher") and hasAnyAncestor(section)).assertExists()
            compose.onNode(hasText("Coder") and hasAnyAncestor(section)).assertDoesNotExist()
            compose.onNode(hasText("default") and hasAnyAncestor(section)).assertDoesNotExist()
            compose.onNode(hasText("Personal profile") and hasAnyAncestor(section)).assertDoesNotExist()
        }
    }

    /** Tapped and left at once on a slow line: the change still reaches Hermes. */
    @Test fun checkInCallsSwitchedOnReachHermesAfterThePageIsLeft() {
        val fixture = NativeExperienceFixture()
        fixture.checkupCapabilities = json("timezone" to "Asia/Dubai", "checkups_ready" to true)
        fixture.checkupPostEnabled = true
        val shown = mutableStateOf(true)
        withAssistant(fixture, shown) {
            val writes = { fixture.requests.count { it.string("path").endsWith("/tasks/checkups") && it.string("method") == "POST" } }
            compose.waitUntil(15_000) { runCatching {
                compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("assistant-checkups-toggle"))
                compose.onNodeWithTag("assistant-checkups-toggle").assertIsEnabled().assertIsOff()
            }.isSuccess }
            // The line goes silent: the request waits on the phone, and one that the page drops is never sent.
            fixture.silentHermes = true
            try {
                compose.onNodeWithTag("assistant-checkups-toggle").performScrollTo().performClick()
                compose.waitForIdle()
                compose.runOnIdle { shown.value = false }
                compose.waitForIdle()
                assertEquals(0, writes())
            } finally { fixture.silentHermes = false }
            compose.waitUntil(15_000) { writes() == 1 }
        }
    }
}
