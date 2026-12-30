package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.CompletionResult
import dev.hermes.android.CompletionStatus
import dev.hermes.android.LearningNote
import dev.hermes.android.Message
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The 16 Dec alive-chat states (idea rows 333-352), captured in the four looks the rules name: dark, light, Arabic and 1.3x.
 * PNGs land under the app's external files `alive-chat-s3`; the VM is clientless, so nothing reaches Hermes.
 */
class AliveChatS3ShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-chat-s3").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f),
        Light("light", false, false, 1f),
        ArabicDark("ar", true, true, 1f),
        LargeLight("light-x13", false, false, 1.3f),
        LargeLight2x("light-x2", false, false, 2f),
    }

    private val baseLooks = listOf(Look.Dark, Look.Light, Look.ArabicDark, Look.LargeLight)

    private val look = mutableStateOf(Look.Dark)

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(250)
        compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun shotsFor(name: String, looks: List<Look> = baseLooks, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, current.scale),
                LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (current.arabic) "ar" else "en") {
                    BeaconTheme(dark = current.dark, skin = "default") {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.fillMaxSize().padding(12.dp).testTag("alive-chat-s3-host"), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
                        }
                    }
                }
            }
        }
        awaitTag("alive-chat-s3-host")
        for (next in looks) {
            compose.runOnIdle { look.value = next }
            if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            capture("$name-${next.key}")
        }
    }

    @Test fun presenceOnHeaderAndHistoryRows() {
        shotsFor("presence") {
            BeaconPresenceMark("Beacon", BeaconPresence.NeedsYou, size = 48.dp, description = "Beacon")
            listOf(BeaconPresence.Thinking, BeaconPresence.Writing, BeaconPresence.Tool, BeaconPresence.NeedsYou, BeaconPresence.OnCall, BeaconPresence.Offline).forEach { presence ->
                ChatListRow(id = "row-${presence.name}", title = presence.name, preview = beaconStatus(presence, "Chat and calls"), time = "9:41", presence = presence,
                    modifier = Modifier.testTag("history-row:row-${presence.name}"))
            }
        }
        compose.onNodeWithTag("history-row:row-NeedsYou").assertExists()
    }

    @Test fun automaticTurnLinesInFourLooks() {
        shotsFor("automatic-turns", looks = listOf(Look.Dark, Look.Light, Look.ArabicDark, Look.LargeLight2x)) {
            AutomaticTurnLine(Message("auto-goal", "assistant", "Goal continued", automatic = true))
            AutomaticTurnLine(Message("auto-check", "assistant", "Checked the goal", automatic = true))
            AutomaticTurnLine(Message("auto-loop", "assistant", "Loop · run 3", automatic = true))
            AutomaticTurnLine(Message("auto-heartbeat", "assistant", "Heartbeat", automatic = true))
        }
        compose.onNodeWithTag("automatic-turn:auto-goal").assertExists()
        compose.onNodeWithTag("automatic-turn:auto-loop").assertExists()
        compose.onNodeWithTag("automatic-turn-label:auto-heartbeat", useUnmergedTree = true).assertTextEquals("Heartbeat")
    }

    private fun learnedNotes(): List<LearningNote> = listOf(
        LearningNote("learn-1", "Memory updated", 1, "memory", json("action" to "add", "target" to "memory", "content" to "Prefers morning calls.")),
        LearningNote("learn-2", "Skill 'deploy-watch' patched", 2, "skill",
            json("action" to "patch", "name" to "deploy-watch", "old" to "check the deploy once", "new" to "check the deploy and name what broke")),
        LearningNote("learn-3", "A memory tidy-up is waiting", 3, "memory", json("action" to "staged", "pending_id" to "mem-42", "description" to "Remove 2 old entries")),
        LearningNote("learn-4", "Skill 'inbox-triage' created", 4, "skill", json("action" to "create", "name" to "inbox-triage")),
    )

    @Test fun learnedCardsPluginsAndResults() {
        withClientlessVm(compose) { vm ->
            shotsFor("rows") {
                LearnedCard(learnedNotes(), vm, null, live = false, maxWidth = 560.dp)
                PluginCardView(LearningNote("plugin-1", "Open the receipt in Expenses", 1, "plugin",
                    json("plugin_id" to "expenses", "card_id" to "card-1", "directive" to "link", "attrs" to json("url" to "https://example.test/r/1"))))
                PluginCardView(LearningNote("plugin-2", "Weather says rain at four", 2, "plugin", json("plugin_id" to "weather", "card_id" to "card-2")))
                CompletionCard(Message("done-1", "user", "Background Process Failed (exit 1): scan", recordedAt = 5,
                    completion = CompletionResult("process", "Background Process Failed (exit 1): scan", "line one\nline two", CompletionStatus.Failed)), vm, null, 560.dp)
            }
            compose.onNodeWithTag("learned-card:learn-1").assertExists()
            compose.onNodeWithTag("plugin-id").assertExists()
            compose.onNodeWithTag("completion-card:done-1").assertExists()
        }
    }

    @Test fun toolStatesAndFinishedReasoning() {
        compose.mainClock.autoAdvance = false
        withClientlessVm(compose) { vm ->
            shotsFor("tools-live") {
                ReasoningDisclosure("First I read the request. Then I checked the two files.", "finished-reason", vm, null, seconds = 12)
                ToolCard(json("id" to "running", "name" to "terminal", "status" to "running", "args" to json("command" to "echo hello")), streaming = true)
                ToolCard(json("id" to "done", "name" to "read_file", "status" to "completed", "result" to "Read synthetic.txt"))
                ToolCard(json("id" to "failed", "name" to "terminal", "is_error" to true, "result" to "Command failed"))
            }
            assertTrue(compose.onAllNodesWithTag("tool-card").fetchSemanticsNodes().size == 3)
        }
    }

    @Test fun approvalDetailsAndQuestionChoices() {
        shotsFor("approval-clarify") {
            androidx.compose.material3.Text("Command")
            ApprovalKindDetails(json("kind" to "command", "risk" to "This command changes a synthetic file."))
            androidx.compose.material3.Text("Folder")
            ApprovalKindDetails(json("kind" to "folder", "path" to "/example/folder", "access" to "read_write", "risk" to "Can edit files in this folder."))
            androidx.compose.material3.Text("Site")
            ApprovalKindDetails(json("kind" to "site", "url" to "https://example.com", "label" to "Example", "risk" to "This opens a site."))
            androidx.compose.material3.Text("Choose a time")
            ClarifyChoice("Morning", selected = true, onClick = {})
            ClarifyChoice("Afternoon", onClick = {})
            ClarifyChoice(uiText("Other\u2026"), onClick = {})
        }
        assertTrue(compose.onAllNodesWithTag("clarify-choice").fetchSemanticsNodes().size == 3)
    }

    @Test fun sideAnswersAndCompaction() {
        shotsFor("side-compaction") {
            ChatNoteView(LearningNote("btw-1", "A synthetic answer.", 1, "btw", json("question" to "Why this?")))
            ChatNoteView(LearningNote("background-1", "A background answer.", 2, "background"))
            ChatNoteView(LearningNote("compact-1", "Context compression complete", 3, "compaction"))
        }
        compose.onNodeWithTag("side-answer:btw-1").assertExists()
        compose.onNodeWithTag("side-answer:background-1").assertExists()
        compose.onNodeWithTag("compaction:compact-1").assertExists()
    }

    @Test fun reasoningOutcomesReceiptsAndTheWelcome() {
        withClientlessVm(compose) { vm ->
            shotsFor("outcomes") {
                ReasoningDisclosure("First I read the request. Then I checked the two files. The answer needs the second one.", "reason-1", vm, null, seconds = 12)
                ReplyOutcomeChips(listOf(
                    json("name" to "cronjob", "args" to json("action" to "create", "schedule" to "8:00")),
                    json("name" to "send_message", "args" to json("platform" to "telegram")),
                    json("name" to "write_file", "args" to json("path" to "a.txt")),
                    json("name" to "write_file", "args" to json("path" to "b.txt")),
                ))
                ReceiptRow(LearningNote("receipt-1", "", 1, "approval-receipt", json("choice" to "once", "target" to "npm test")))
                ReceiptRow(LearningNote("receipt-2", "always", 2, "approval-receipt", json("choice" to "always", "target" to "npm run deploy")))
                BeaconWelcomeCard(body = "Let Beacon tell you what needs you", onTurnOn = {}, onDismiss = {})
            }
            compose.onNodeWithTag("beacon-welcome-card").assertExists()
            assertTrue("outcome chips were not drawn", compose.onAllNodesWithTag("outcome-chip").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("receipt-text:receipt-1").assertTextEquals("Allowed once · npm test")
            compose.onNodeWithTag("receipt-text:receipt-2").assertTextEquals("Always allowed · npm run deploy")
        }
    }

}
