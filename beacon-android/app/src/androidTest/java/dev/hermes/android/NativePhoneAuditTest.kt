package dev.hermes.android

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.ui.recordError
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Opt-in real Activity + native backend reads. No personal notes, skills or server updates are saved. */
class NativePhoneAuditTest {
    /** The staged demo sign-in, before the activity: it signs in and marks the phone set up, as every other live class does. */
    @get:Rule(order = 0) val signIn = dev.hermes.android.voice.DemoCallSignIn("beaconLiveUi")
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()
    private val args get() = InstrumentationRegistry.getArguments()
    private lateinit var vm: BeaconViewModel
    private val steps = mutableListOf<String>()
    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(90_000, condition)
    private fun visible(match: SemanticsMatcher): SemanticsNodeInteraction {
        if (compose.onAllNodes(match).fetchSemanticsNodes().isEmpty()) {
            val list = compose.onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().maxBy { it.boundsInRoot.right }
            compose.onNode(SemanticsMatcher("Main scroll container") { it.id == list.id }).performScrollToNode(match)
        }
        return compose.onAllNodes(match).onFirst().performScrollTo()
    }
    private fun click(label: String) = visible(hasText(label, ignoreCase = true) and hasClickAction()).performClick()
    private fun field(label: String) = visible(hasSetTextAction() and hasText(label, ignoreCase = true))
    private fun capture(name: String) {
        compose.waitForIdle()
        val dir = File(compose.activity.filesDir, "phone-audit/${args.getString("auditCase", "compact")}").apply { mkdirs() }
        val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        File(dir, "steps.json").writeText(org.json.JSONArray(steps).toString(), Charsets.UTF_8)
    }
    private fun navigate(name: String) {
        // Memory is the profile's own page, not one of the normal drawer's five tiles: it is opened through the Settings rows
        // and the profile's own Memory row, the controls a phone shows.
        if (name == "Memory") {
            navigate("Settings")
            click("Profiles")
            waitFor { vm.phoneSettings.bots.value.profiles.isNotEmpty() && !vm.phoneSettings.bots.value.loading }
            visible(hasTestTag("profile-open:default")).performClick()
            waitFor { vm.phoneSettings.bots.value.selected != null && !vm.phoneSettings.bots.value.loading }
            visible(hasTestTag("profile-memory")).performClick()
            waitFor { vm.ui.value.morePage == "Memory" }
            steps.add("Navigation: $name")
            return
        }
        if (name == "Projects") {
            compose.runOnIdle { vm.navigate("Projects") }
            compose.waitForIdle()
            steps.add("Navigation: $name")
            return
        }
        val tile = if (name == "Cron") "Schedules" else name
        val tag = "navigation-${tile.lowercase()}"
        fun present(t: String) = compose.onAllNodesWithTag(t).fetchSemanticsNodes().isNotEmpty()
        // A closed drawer keeps its content composed; on screen means its sheet is laid out inside the window, not off its left edge.
        fun onScreen(t: String) = compose.onAllNodesWithTag(t).fetchSemanticsNodes().any { node ->
            node.boundsInRoot.width > 0 && node.boundsInRoot.left >= 0
        }
        fun drawerShown() = onScreen("navigation-menu")
        // The header's own toggle is the entry control: it must exist, be enabled, carry its click action and open the drawer. A tap
        // right after sign-in can race the first drawer settle, so a phone user's tap is repeated before the audit fails.
        if (!drawerShown()) {
            if (vm.ui.value.tab != "Chat") compose.runOnIdle { vm.tab("Chat") }
            compose.waitForIdle()
            val toggle = compose.onNodeWithTag("navigation-toggle", useUnmergedTree = true)
            toggle.assertExists().assertIsEnabled().assertHasClickAction()
            var opened = false
            repeat(3) {
                if (opened) return@repeat
                toggle.performClick()
                compose.waitForIdle()
                opened = runCatching { compose.waitUntil(3_000) { drawerShown() } }.isSuccess
            }
            try {
                compose.waitUntil(10_000) { opened || drawerShown() }
            } catch (timeout: Throwable) {
                val navigationTags = compose.onAllNodes(hasTestTag("navigation-menu") or hasTestTag("navigation-toggle")).fetchSemanticsNodes().size
                throw AssertionError("drawer for '$name': tab=${vm.ui.value.tab} showSessions=${vm.ui.value.showSessions} " +
                    "morePage='${vm.ui.value.morePage}' toggle=${present("navigation-toggle")} menu=${present("navigation-menu")} shown=${drawerShown()} " +
                    "settings=${present("navigation-settings")} tiles=${present("navigation-tiles")} " +
                    "navigationNodes=$navigationTags", timeout)
            }
        }
        compose.onNodeWithTag(tag).performScrollTo().performClick()
        compose.waitForIdle()
        steps.add("Navigation: $name")
    }
    @Test(timeout = 600_000) fun nativeSettingsAndConversationJourneys() {
        assumeTrue(args.getString("beaconLiveUi") == "1")
        assumeTrue("Opt-in: device-test.py --isolated with a staged demo sign-in", signIn.staged)
        require(compose.activity.packageName.endsWith(".debug"))
        // The staged demo sign-in names the Hermes it belongs to (demo-fixture.py writes it); a build with native.origin set keeps that value.
        val origin = signIn.origin
        require(origin.startsWith("https://")) { "The audit needs the staged demo sign-in (device-test.py --isolated)" }
        val app = compose.activity.application as BeaconApplication
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        compose.runOnIdle { vm.connect(origin) }
        waitFor { vm.ui.value.authenticated && vm.client != null && !vm.ui.value.loading }
        assertEquals("default", vm.ui.value.profile)
        args.getString("auditTheme")?.let { theme ->
            require(theme in setOf("dark", "light"))
            lateinit var saved: kotlinx.coroutines.Job
            compose.runOnIdle { saved = vm.nativePreferences(json("theme" to theme, "reduced_motion" to true)) }
            runBlocking { saved.join() }
        }
        try {
            navigate("Skills")
            waitFor { vm.phoneSettings.skills.value.skills.isNotEmpty() && !vm.phoneSettings.skills.value.loading }
            assertNull(vm.phoneSettings.skills.value.error)
            capture("skills")
            field("Search skills").performTextReplacement("hermes-agent")
            compose.onNodeWithTag("skill-row-hermes-agent").performScrollTo().performClick()
            waitFor { vm.phoneSettings.skills.value.content != null && !vm.phoneSettings.skills.value.loading }
            click("Edit instructions")
            field("Skill instructions").performTextReplacement("Unsaved phone audit draft")
            click("Cancel")
            compose.onNodeWithText("Keep editing").performClick()
            assertEquals("Unsaved phone audit draft", vm.phoneSettings.skills.value.draft)
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            click("Cancel"); compose.onNodeWithText("Discard changes").performClick()
            assertFalse(vm.phoneSettings.skills.value.editing)
            steps.add("Skills read/adjust/cancel and dirty-draft confirmation")

            navigate("Memory")
            waitFor { vm.phoneSettings.memory.value.documents.size == 2 && !vm.phoneSettings.memory.value.loading }
            assertEquals("", vm.phoneSettings.memory.value.error)
            waitFor { compose.onAllNodesWithText("About you").fetchSemanticsNodes().isNotEmpty() }
            capture("memory")
            click("Edit agent notes")
            field("Edit agent notes").performTextReplacement("Unsaved memory audit draft")
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithText("Keep editing").performClick()
            assertEquals("Unsaved memory audit draft", vm.phoneSettings.memory.value.draft)
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            click("Cancel edit"); compose.onNodeWithText("Discard changes").performClick()
            steps.add("Memory reads both documents; cancel protects unsaved edits")

            // Idea 76: the hub opens each page in one tap, so Profiles and Tools sit on it directly.
            navigate("Settings"); click("Profiles")
            waitFor { vm.phoneSettings.bots.value.profiles.isNotEmpty() && !vm.phoneSettings.bots.value.loading }
            capture("profiles")
            // The Memory page above was opened through this profile, so Profiles can return on its detail; its own Back shows the list.
            if (compose.onAllNodesWithTag("profile-open:default").fetchSemanticsNodes().isEmpty()) {
                compose.onNodeWithContentDescription("Back").performClick()
                compose.waitForIdle()
            }
            compose.onNodeWithTag("profile-open:default").performScrollTo().performClick()
            waitFor { vm.phoneSettings.bots.value.selected != null && !vm.phoneSettings.bots.value.loading }
            click("Model")
            waitFor { vm.phoneSettings.botModels.value.isNotEmpty() }
            field("Search models or providers").performTextReplacement("no-model-matches-audit")
            compose.onNodeWithText("No matching models").assertExists()
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            click("Cancel")
            steps.add("Profile purpose/model reader, configured search and cancel")

            navigate("Settings")
            // The category rows carry their own labels: Tools (route Tools & commands) and File backups (Session checkpoints).
            click("Tools & commands")
            waitFor { vm.data.value["native-tools"] != null }
            assertEquals("", recordError(vm.data.value["native-tools"]))
            capture("tools")
            compose.onNodeWithContentDescription("Back").performClick()
            click("MCP servers")
            waitFor { vm.data.value["native-mcp"] != null }
            assertEquals("", recordError(vm.data.value["native-mcp"]))
            // The owner's Hermes has tool_gateway_research; the demo serves its own server. Test whichever this Hermes lists.
            val mcpNames = vm.data.value["native-mcp"]?.rows("servers")?.map { it.string("name") }.orEmpty()
            val mcpTarget = "tool_gateway_research".takeIf { it in mcpNames } ?: mcpNames.firstOrNull().orEmpty()
            require(mcpTarget.isNotBlank()) { "This Hermes lists no MCP server to test" }
            field("Search MCP servers").performTextReplacement(mcpTarget)
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            click("Test")
            waitFor { vm.data.value["mcp-test:" + mcpTarget] != null }
            assertTrue(vm.data.value.getValue("mcp-test:" + mcpTarget).optBoolean("ok"))
            capture("connections")
            steps.add("Profile-scoped tool groups and MCP connection controls")

            navigate("Settings")
            val serverToggle = visible(hasTestTag("settings-server-toggle"))
            if (serverToggle.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription] != "Expanded") serverToggle.performClick()
            visible(hasTestTag("settings-row:System")).performClick()
            waitFor { vm.phoneSettings.server.value.version.isNotBlank() && !vm.phoneSettings.server.value.loading }
            assertEquals("", vm.phoneSettings.server.value.error)
            capture("health")
            compose.onNodeWithContentDescription("Back").performClick(); click("Logs")
            waitFor { !vm.phoneSettings.server.value.loading }
            compose.onNodeWithTag("server-settings").performScrollToNode(hasTestTag("server-log-search"))
            compose.onNodeWithText("Search log entries").performScrollTo().performTextReplacement("beacon-audit-no-such-entry")
            // The redesign reloads the log after the search pause; the old Refresh button is gone.
            waitFor { !vm.phoneSettings.server.value.loading && vm.phoneSettings.server.value.logSearch == "beacon-audit-no-such-entry" && vm.phoneSettings.server.value.logs.isEmpty() }
            assertTrue(vm.phoneSettings.server.value.logs.isEmpty())
            compose.onNodeWithContentDescription("Back").performClick(); visible(hasTestTag("settings-row:System")).performClick()
            waitFor { vm.phoneSettings.server.value.update != null && !vm.phoneSettings.server.value.loading }
            assertEquals("", vm.phoneSettings.server.value.error)
            capture("server-updates")
            compose.onNodeWithContentDescription("Back").performClick(); click("Earlier versions")
            waitFor { !vm.phoneSettings.server.value.loading }
            assertEquals("", vm.phoneSettings.server.value.error)
            steps.add("Health, log search, update check/status, checkpoint reads")

            navigate("Settings"); click("Notifications & Keep connected")
            // Without a Firebase config (a worktree build) the page never asks for the push record; the screen is still read.
            if (vm.app.firebaseConfigured) {
                waitFor { vm.data.value["push-status"] != null }
                assertEquals("", recordError(vm.data.value["push-status"]))
                waitFor { compose.onAllNodes(hasText("Checking notification status", substring = true)).fetchSemanticsNodes().isEmpty() }
            }
            capture("notifications")
            navigate("Cron"); waitFor { vm.data.value["crons"] != null }
            compose.onNodeWithContentDescription("Refresh schedules").performClick()
            waitFor { vm.data.value["task-capabilities"] != null && vm.data.value["cron-delivery"] != null }
            capture("cron")
            compose.onNodeWithTag("tasks-tab-board").performClick()
            waitFor { compose.onAllNodesWithTag("kanban-screen").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("kanban-screen").assertExists()
            capture("kanban")
            navigate("Projects"); waitFor { vm.ui.value.tab == "Projects" }
            capture("projects")
            steps.add("Notifications, schedules refresh, Kanban and Projects routes")

            if (args.getString("auditCase", "compact") == "compact") {
                if (!vm.ui.value.showSessions) compose.onNodeWithTag("navigation-toggle", useUnmergedTree = true).performClick()
                val previousSession = vm.chat.value.sessionId
                compose.onNodeWithTag("navigation-new-chat").performScrollTo().performClick()
                waitFor { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previousSession && !vm.ui.value.newChatOpening }
                val stored = vm.chat.value.sessionId
                File(compose.activity.filesDir, "phone-audit-owned.json").writeText(JSONObject().put("session_id", stored).put("prompt", "Reply with the word verified.").toString())
                var hideAttempted = false
                var removed = false
                try {
                    compose.onNodeWithText("Message ${dev.hermes.android.data.currentAssistantName}").performTextInput("Reply with the word verified.")
                    compose.onNodeWithTag("message-send").performClick()
                    waitFor { vm.chat.value.messages.any { it.role == "user" && it.text == "Reply with the word verified." } }
                    steps.add("Sent user message appears after native acknowledgement")
                    waitFor { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.role == "assistant" && it.text.contains("verified", true) } }
                    assertFalse(vm.chat.value.status.contains("reconnect", true))
                    capture("chat-completed")
                    steps.add("Native text response completes and clears working state")
                } finally {
                    // Cleanup only: a generation the gateway has already moved past must not fail the audit's own readings. Each
                    // step is attempted on its own, so a refused interrupt cannot skip hiding the session; the failures are recorded.
                    val failures = linkedMapOf<String, String>()
                    runBlocking {
                        val c = vm.client?.detached()
                        if (c == null) {
                            failures["client"] = "no signed-in client to clean up with"
                            return@runBlocking
                        }
                        try {
                            val binding = runCatching { c.nativeSession(stored) }.getOrElse { error ->
                                failures["session"] = "${error.javaClass.simpleName}: ${error.message?.take(160)}"
                                null
                            }
                            if (binding != null) {
                                runCatching { c.nativeRpc("session.interrupt", json("session_id" to binding.runtimeSessionId)) }
                                    .onFailure { failures["interrupt"] = "${it.javaClass.simpleName}: ${it.message?.take(160)}" }
                            }
                            hideAttempted = true
                            runCatching { c.nativeRpc("session.set_hidden", json("session_id" to stored, "hidden" to true)) }
                                .onFailure { failures["hide"] = "${it.javaClass.simpleName}: ${it.message?.take(160)}" }
                            if (binding != null) {
                                runCatching { c.nativeRpc("session.close", json("session_id" to binding.runtimeSessionId)) }
                                    .onFailure { failures["close"] = "${it.javaClass.simpleName}: ${it.message?.take(160)}" }
                            }
                        } finally { c.closeNative() }
                    }
                    // The demo gateway this audit runs against answers session.set_hidden/session.close with JSON-RPC -32601, so the
                    // run's own chat is deleted through the app's supported conversation action and must not stay behind.
                    removed = runBlocking {
                        withContext(Dispatchers.Main.immediate) { vm.conversationAction(stored, "/api/session/delete", done = "Deleted") }.join()
                        withTimeoutOrNull(60_000) { while (vm.ui.value.notice != "Deleted") delay(500); true } == true
                    }
                    if (!removed) failures["delete"] = "the run's chat was not deleted: notice='${vm.ui.value.notice}' error='${vm.ui.value.error.take(160)}'"
                    steps.add("Chat cleanup: " + (if (removed) "chat deleted" else "chat NOT deleted") + "; " +
                        (if (failures.isEmpty()) "interrupted and hidden, then closed" else failures.entries.joinToString("; ") { "${it.key} failed (${it.value})" }))
                }
                assertTrue("Chat cleanup must attempt hiding even when interrupt fails, and remove this run's chat: ${steps.last()}", hideAttempted && removed)
            }
            capture("completed")
            assertTrue("No native identity error may surface during navigation", !vm.ui.value.error.contains("session identity", true))
        } catch (error: Throwable) { capture("failure"); throw error }
    }
}
