package dev.hermes.android.hermespages

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.AuthContext
import dev.hermes.android.preferences
import dev.hermes.android.ui.MoreScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeMemoryScreen
import dev.hermes.android.ui.profileSettingRoute
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Focused device checks for rows 461, 465, 468, their direct search routes and profile scope. */
class HermesPagesUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private var diagnosticVm: BeaconViewModel? = null
    private var diagnosticFixture: HermesPagesFixture? = null

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(route: String = "", block: (BeaconViewModel, HermesPagesFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val fixture = HermesPagesFixture()
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        runBlocking {
            app.auth.persist(fixture.client.auth)
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
        }
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "profileSwitchClientFactoryForTest", { auth: AuthContext -> fixture.clientFor(auth) })
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = fixture.scope.origin, authenticated = true, owner = fixture.scope.owner, profile = "default",
                    connected = true, restoringSession = false,
                )
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Synthetic chat")
                vm.more(route)
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = true) { MoreScreen(vm) } }
            }
            diagnosticVm = vm
            diagnosticFixture = fixture
            block(vm, fixture)
        } finally {
            diagnosticVm = null
            diagnosticFixture = null
            compose.runOnUiThread { store.clear() }
            fixture.close()
            runBlocking {
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    @Test fun everyProfileSettingsSearchHitFindsItsRow() = withFixture("profile-hermes-more") { vm, _ ->
        compose.waitUntil(15_000) { vm.phoneSettings.bots.value.profiles.any { it.profile == "default" } }
        compose.runOnIdle { vm.inspectSettingsProfile("default") }
        waitForTag("profile-hermes-more")
        // These open a sheet or a page of their own, so there is no row to mark; and the default profile has no name to change.
        val elsewhere = setOf("learning-model", "helper-effort", "default-model", "profile-settings", "rename-profile").map { dev.hermes.android.ui.profileSettingRoute(it) } + "Pairing"
        assertEquals(emptyList<String>(), dev.hermes.android.hitsWithoutRow(compose, vm,
            dev.hermes.android.ui.profileSettingSearchEntries(vm.cachedHermesSettings("default") ?: org.json.JSONObject()).filterNot { it.route in elsewhere }))
    }

    private fun waitForTag(tag: String) {
        try {
            compose.waitUntil(15_000) {
                runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
            }
        } catch (failure: Throwable) {
            val vm = diagnosticVm
            val probe = diagnosticFixture?.let { fx ->
                runCatching { runBlocking { fx.client.nativeGet("/api/plugins/beacon/mobile/hermes-settings") } }
                    .fold({ "ok profile=${it.optString("profile")}" }, { failure ->
                        val api = failure as? dev.hermes.android.data.ApiFailure
                        val frames = failure.stackTrace.take(6).joinToString(" <-") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                        "${failure.javaClass.name} status=${api?.status} msg='${failure.message}' at $frames"
                    })
            }.orEmpty()
            val dispatcherErrors = diagnosticFixture?.dispatcherErrors?.joinToString(" | ").orEmpty()
            val calls = diagnosticFixture?.requests?.takeLast(8)?.joinToString { "${it.method} ${it.path} ${it.profile}" }.orEmpty()
            val screen = runCatching { compose.onAllNodes(isRoot()).printToString(maxDepth = 20) }.getOrElse { "" }.take(3500)
            throw AssertionError(
                "Missing $tag; page='${vm?.ui?.value?.morePage}' tab='${vm?.ui?.value?.tab}' connected=${vm?.ui?.value?.connected} " +
                    "profile='${vm?.ui?.value?.profile}' settingsProfile='${vm?.settingsProfile?.value}' " +
                    "selecting=${vm?.settingsProfileSelecting?.value} restoring=${vm?.settingsProfileRestoring?.value} " +
                    "client='${vm?.settingsProfileClient()?.scope?.profile}' notice='${vm?.ui?.value?.notice}' " +
                    "error='${vm?.ui?.value?.error}' probe='$probe' dispatcher=[$dispatcherErrors] calls=[$calls] screen=$screen",
                failure,
            )
        }
    }

    private fun waitEnabled(tag: String) = compose.waitUntil(15_000) {
        runCatching { compose.onNodeWithTag(tag).assertIsEnabled(); true }.getOrDefault(false)
    }

    private fun waitForText(text: String, substring: Boolean = false) = compose.waitUntil(15_000) {
        runCatching { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    }

    private fun waitGone(tag: String) {
        try {
            compose.waitUntil(15_000) {
                runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }.getOrDefault(false)
            }
        } catch (failure: Throwable) {
            val vm = diagnosticVm
            val calls = diagnosticFixture?.requests?.takeLast(8)?.joinToString { "${it.method} ${it.path} ${it.profile}" }.orEmpty()
            val screen = runCatching { compose.onAllNodes(isRoot()).printToString(maxDepth = 20) }.getOrElse { "" }.take(3500)
            throw AssertionError("Still $tag; page='${vm?.ui?.value?.morePage}' calls=[$calls] screen=$screen", failure)
        }
    }

    private fun assertNoDialogOrSave() {
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        compose.onAllNodesWithText("Save").assertCountEquals(0)
    }

    private fun scrollTo(listTag: String, itemTag: String) {
        compose.onNodeWithTag(listTag).performScrollToNode(hasTestTag(itemTag))
    }

    @Test fun memoryDirectRouteSavesOptimisticallyRollsBackAndDimsManagedRows() {
        withFixture(profileSettingRoute("remember-notes")) { vm, fixture ->
            waitForTag("profile-hermes:remember-notes")
            for (tag in listOf("profile-hermes:remember-notes", "profile-hermes:notes-approval", "profile-hermes:skills-approval")) {
                scrollTo("memory-page", tag)
                compose.onNodeWithTag(tag).assertIsOff()
            }
            assertTrue(compose.onAllNodesWithTag("profile-hermes-more").fetchSemanticsNodes().isEmpty())
            assertTrue(compose.onAllNodesWithTag("profiles-list").fetchSemanticsNodes().isEmpty())

            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.gateNextConfig(arrived, release)
            scrollTo("memory-page", "profile-hermes:remember-notes")
            compose.onNodeWithTag("profile-hermes:remember-notes").performClick()
            compose.waitUntil(10_000) { arrived.count == 0L }
            compose.onNodeWithTag("profile-hermes:remember-notes").assertIsOn()
            assertNoDialogOrSave()
            release.countDown()
            compose.waitUntil(15_000) { fixture.settings("default").getBoolean("memory.memory_enabled") }
            waitEnabled("profile-hermes:remember-notes")
            val rememberWrite = fixture.requests.last { it.method == "PUT" && it.path == "/api/config" }
            assertEquals("default", rememberWrite.body.getString("profile"))
            assertEquals(true, rememberWrite.body.getJSONObject("config").getJSONObject("memory").getBoolean("memory_enabled"))
            assertFalse(rememberWrite.body.has("confirm"))

            fixture.refuseNextConfig(400, "Synthetic refusal")
            scrollTo("memory-page", "profile-hermes:notes-approval")
            compose.onNodeWithTag("profile-hermes:notes-approval").performClick()
            waitForText("Couldn't save this setting. Try again.")
            compose.onNodeWithText("Synthetic refusal").assertDoesNotExist()
            compose.onNodeWithTag("profile-hermes:notes-approval").assertIsOff()
            assertNoDialogOrSave()
            waitEnabled("profile-hermes:notes-approval")

            fixture.refuseNextConfig(409, "Set by your admin")
            scrollTo("memory-page", "profile-hermes:skills-approval")
            compose.onNodeWithTag("profile-hermes:skills-approval").performClick()
            waitForText("Set by your admin", substring = true)
            compose.onNodeWithTag("profile-hermes:skills-approval").assertIsNotEnabled()
            scrollTo("memory-page", "profile-hermes:remember-notes")
            compose.onNodeWithTag("profile-hermes:remember-notes").assertIsNotEnabled()
                .assertTextContains("Set by your admin", substring = true)
            assertNoDialogOrSave()
            val writes = fixture.requests.filter { it.method == "PUT" && it.path == "/api/config" }
            assertEquals(3, writes.size)
            assertTrue(writes.all { it.body.getString("profile") == "default" })
        }
    }

    @Test fun memoryPageFollowsTheLoadedSwitchAndFallsBackToTheDocumentWhenUnknown() {
        val state = NativeMemoryState(
            scope = "default",
            documents = listOf(NativeMemoryDocument("memory", "Synthetic note", "a".repeat(64), enabled = false, limit = 8000)),
        )
        var enabled by mutableStateOf<Boolean?>(null)
        compose.setContent {
            MaterialTheme {
                NativeMemoryScreen(state, {}, {}, {}, {}, memoryEnabled = enabled)
            }
        }
        compose.waitForIdle()
        // An unknown settings read falls back to the document flag: this one says off.
        waitForTag("memory-off-pill")
        compose.onNodeWithTag("memory-off-pill").assertTextContains("Off for new chats", substring = true)
        compose.runOnIdle { enabled = true }
        compose.waitForIdle()
        waitGone("memory-off-pill")
        compose.runOnIdle { enabled = false }
        waitForTag("memory-off-pill")
        compose.onNodeWithTag("memory-off-pill").assertTextContains("Off for new chats", substring = true)
    }

    @Test fun fileBackupsDirectRouteHasTheTopSwitchSavesRollsBackAndKeepsTheList() {
        withFixture(profileSettingRoute("save-file-versions")) { vm, fixture ->
            waitForTag("profile-hermes:save-file-versions")
            waitForText("Nothing saved")
            compose.onAllNodesWithText("Earlier versions").assertCountEquals(1)
            assertTrue(compose.onAllNodesWithTag("profile-hermes-more").fetchSemanticsNodes().isEmpty())
            val switchTop = compose.onNodeWithTag("profile-hermes:save-file-versions").getUnclippedBoundsInRoot().top
            val listTop = compose.onNodeWithTag("server-checkpoint-list").getUnclippedBoundsInRoot().top
            assertTrue("Save file versions must sit above the backup list", switchTop < listTop)
            compose.onNodeWithTag("profile-hermes:save-file-versions").assertIsOff()

            compose.onNodeWithTag("profile-hermes:save-file-versions").performClick()
            compose.waitUntil(15_000) { fixture.settings("default").getBoolean("checkpoints.enabled") }
            waitEnabled("profile-hermes:save-file-versions")
            compose.onNodeWithTag("profile-hermes:save-file-versions").assertIsOn()
            val write = fixture.requests.last { it.method == "PUT" && it.path == "/api/config" }
            assertEquals("default", write.body.getString("profile"))
            assertEquals(true, write.body.getJSONObject("config").getJSONObject("checkpoints").getBoolean("enabled"))
            assertNoDialogOrSave()

            fixture.refuseNextConfig(400, "Synthetic refusal")
            compose.onNodeWithTag("profile-hermes:save-file-versions").performClick()
            waitForText("Couldn't save this setting. Try again.")
            compose.onNodeWithText("Synthetic refusal").assertDoesNotExist()
            compose.onNodeWithTag("profile-hermes:save-file-versions").assertIsOn()
            assertNoDialogOrSave()
            waitEnabled("profile-hermes:save-file-versions")

            fixture.refuseNextConfig(409, "Set by your admin")
            compose.onNodeWithTag("profile-hermes:save-file-versions").performClick()
            waitForText("Set by your admin", substring = true)
            compose.onNodeWithTag("profile-hermes:save-file-versions").assertIsNotEnabled()
            // The refusal under the switch says it; the switch itself does not say it a second time.
            compose.onAllNodesWithText("Set by your admin", substring = true).assertCountEquals(1)
            compose.onAllNodesWithText("Nothing saved").assertCountEquals(1)
            assertTrue(compose.onAllNodesWithTag("server-checkpoint-list").fetchSemanticsNodes().isNotEmpty())
            assertNoDialogOrSave()
        }
    }

    @Test fun aDelayedBackupsRefusalSpeaksOnlyAfterBackAndKeepsTheSavedSwitch() {
        val route = profileSettingRoute("save-file-versions")
        withFixture(route) { vm, fixture ->
            val tag = "profile-hermes:save-file-versions"
            waitEnabled(tag)
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.gateNextConfig(arrived, release)
            fixture.refuseNextConfig(500, "Internal server error")
            try {
                compose.onNodeWithTag(tag).performClick()
                compose.waitUntil(10_000) { arrived.count == 0L }
                compose.onNodeWithTag(tag).assertIsOn()
                compose.runOnIdle { vm.backFromSettings() }
                waitGone(tag)
            } finally { release.countDown() }
            val line = "Couldn't save this setting. Try again."
            compose.waitUntil(10_000) { vm.ui.value.notice == line }
            compose.runOnIdle { vm.more(route) }
            waitEnabled(tag)
            compose.onNodeWithTag(tag).assertIsOff()
            compose.onNodeWithText("Internal server error").assertDoesNotExist()
            assertFalse(fixture.settings("default").getBoolean("checkpoints.enabled"))
        }
    }

    @Test fun refusalAfterClosingOnlyTheEditorAndAdvancedSpeaksOnce() {
        withFixture("profile-hermes-more") { vm, fixture ->
            // A person opens this page from the profile, so the list of profiles is there.
            compose.waitUntil(15_000) { vm.phoneSettings.bots.value.profiles.any { it.profile == "default" } }
            compose.runOnIdle { vm.inspectSettingsProfile("default") }
            val list = compose.onNodeWithTag("profile-hermes-more")
            val advanced = "profile-hermes:advanced"
            waitForTag("profile-hermes-more")
            list.performScrollToNode(hasTestTag(advanced))
            compose.onNodeWithTag(advanced).performClick()
            list.performScrollToNode(hasTestTag("profile-hermes:max-turns"))
            compose.onNodeWithTag("profile-hermes:max-turns").performClick()
            val editor = "profile-hermes-sheet:max-turns"
            waitForTag(editor)
            compose.onNodeWithTag("profile-hermes-field:agent.max_turns").performTextReplacement("24")
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.gateNextConfig(arrived, release)
            fixture.refuseNextConfig(500, "Internal server error")
            try {
                compose.onNodeWithTag("profile-hermes-save:agent.max_turns").performClick()
                compose.waitUntil(10_000) { arrived.count == 0L }
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                waitGone(editor)
                list.performScrollToNode(hasTestTag(advanced))
                compose.onNodeWithTag(advanced).performClick()
            } finally { release.countDown() }
            val line = "Couldn't save this setting. Try again."
            compose.waitUntil(10_000) { vm.ui.value.notice == line }
            compose.runOnIdle { vm.clearMessage() }
            compose.onNodeWithTag(advanced).performClick()
            list.performScrollToNode(hasTestTag("profile-hermes:max-turns"))
            compose.onNodeWithTag("profile-hermes:max-turns").performClick()
            waitForTag(editor)
            compose.onNodeWithText(line).assertDoesNotExist()
            assertEquals("", vm.ui.value.notice)
        }
    }

    @Test fun scheduleDirectRouteShowsOneOfferSavesThePhoneZoneAndRefreshes() {
        withFixture(profileSettingRoute("phone-time-zone")) { vm, fixture ->
            waitForTag("profile-hermes:phone-time-zone")
            compose.onAllNodesWithTag("profile-hermes:phone-time-zone").assertCountEquals(1)
            compose.onAllNodesWithText("Use this phone's time zone").assertCountEquals(1)
            compose.onAllNodesWithText("Schedules").assertCountEquals(1)
            assertTrue(compose.onAllNodesWithTag("profile-hermes-more").fetchSemanticsNodes().isEmpty())
            val capabilitiesBefore = fixture.requests.count { it.method == "GET" && it.path.endsWith("/tasks/capabilities") }
            val settingsBefore = fixture.requests.count { it.method == "GET" && it.path == "/api/plugins/beacon/mobile/hermes-settings" }

            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.gateNextConfig(arrived, release)
            compose.onNodeWithTag("profile-hermes:phone-time-zone").performClick()
            compose.waitUntil(10_000) { arrived.count == 0L }
            waitGone("profile-hermes:phone-time-zone")
            assertNoDialogOrSave()
            release.countDown()

            compose.waitUntil(15_000) { fixture.settings("default").getString("timezone") == fixture.phoneZoneId }
            compose.waitUntil(15_000) {
                fixture.requests.count { it.method == "GET" && it.path.endsWith("/tasks/capabilities") } > capabilitiesBefore
            }
            compose.waitUntil(15_000) {
                fixture.requests.count { it.method == "GET" && it.path == "/api/plugins/beacon/mobile/hermes-settings" } > settingsBefore
            }
            compose.waitForIdle()
            compose.onAllNodesWithTag("profile-hermes:phone-time-zone").assertCountEquals(0)
            val write = fixture.requests.last { it.method == "PUT" && it.path == "/api/config" }
            assertEquals("default", write.body.getString("profile"))
            assertEquals(fixture.phoneZoneId, write.body.getJSONObject("config").getString("timezone"))
            assertEquals(1, fixture.requests.count { it.method == "PUT" && it.path == "/api/config" && it.profile == "default" })
        }
    }

    @Test fun scheduleOfferStaysAndShowsTheRefusalThenDimsForManagedConfig() {
        withFixture(profileSettingRoute("phone-time-zone")) { vm, fixture ->
            waitForTag("profile-hermes:phone-time-zone")
            fixture.refuseNextConfig(400, "Synthetic refusal")
            compose.onNodeWithTag("profile-hermes:phone-time-zone").performClick()
            waitForText("Couldn't save this setting. Try again.")
            compose.onNodeWithText("Synthetic refusal").assertDoesNotExist()
            compose.onAllNodesWithTag("profile-hermes:phone-time-zone").assertCountEquals(1)
            assertEquals("", fixture.settings("default").getString("timezone"))
            assertNoDialogOrSave()
            waitEnabled("profile-hermes:phone-time-zone")

            fixture.refuseNextConfig(409, "Set by your admin")
            compose.onNodeWithTag("profile-hermes:phone-time-zone").performClick()
            waitForText("Set by your admin", substring = true)
            compose.onAllNodesWithTag("profile-hermes:phone-time-zone").assertCountEquals(1)
            compose.onNodeWithTag("profile-hermes:phone-time-zone").assertIsNotEnabled()
                .assertTextContains("Set by your admin", substring = true)
            assertEquals("", fixture.settings("default").getString("timezone"))
            assertNoDialogOrSave()
        }
    }

    @Test fun directSearchRouteSelectsTheActiveProfileBeforeLoadingItsValues() {
        withFixture { vm, fixture ->
            compose.runOnIdle { vm.inspectSettingsProfile("work") }
            compose.waitUntil(15_000) { vm.settingsProfile.value == "work" && vm.settingsProfileClient()?.scope?.profile == "work" }
            val before = fixture.requests.size
            compose.runOnIdle { vm.more(profileSettingRoute("remember-notes")) }
            waitForTag("profile-hermes:remember-notes")
            compose.waitUntil(15_000) { vm.settingsProfile.value == "default" }
            val reads = fixture.requests.drop(before).filter { it.method == "GET" && it.path == "/api/plugins/beacon/mobile/hermes-settings" }
            assertTrue("the direct route must load the active profile settings", reads.isNotEmpty())
            assertEquals(setOf("default"), reads.map { it.profile }.toSet())
            assertTrue(compose.onAllNodesWithTag("profile-hermes-more").fetchSemanticsNodes().isEmpty())
            assertTrue(compose.onAllNodesWithTag("profiles-list").fetchSemanticsNodes().isEmpty())

            waitEnabled("profile-hermes:remember-notes")
            compose.onNodeWithTag("profile-hermes:remember-notes").performClick()
            compose.waitUntil(15_000) { fixture.settings("default").getBoolean("memory.memory_enabled") }
            val writes = fixture.requests.drop(before).filter { it.method == "PUT" && it.path == "/api/config" }
            assertEquals(1, writes.size)
            assertEquals("default", writes.single().body.getString("profile"))
            assertTrue(fixture.requests.none { it.method == "PUT" && it.path == "/api/config" && it.body.optString("profile") == "work" })
        }
    }

    @Test fun eachDirectRouteReturnsToTheHubOnOneBackWithoutAHandoverPage() {
        withFixture { vm, _ ->
            for ((route, tag) in listOf(
                profileSettingRoute("remember-notes") to "profile-hermes:remember-notes",
                profileSettingRoute("save-file-versions") to "profile-hermes:save-file-versions",
                profileSettingRoute("phone-time-zone") to "profile-hermes:phone-time-zone",
            )) {
                compose.runOnIdle { vm.more(route) }
                waitForTag(tag)
                assertTrue(compose.onAllNodesWithTag("profile-hermes-more").fetchSemanticsNodes().isEmpty())
                assertTrue(compose.onAllNodesWithTag("profiles-list").fetchSemanticsNodes().isEmpty())
                compose.onNodeWithContentDescription("Back").performClick()
                compose.waitUntil(15_000) { vm.ui.value.morePage.isBlank() }
                compose.waitUntil(15_000) {
                    runCatching { compose.onAllNodesWithTag("settings-search").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
                }
            }
        }
    }
}
