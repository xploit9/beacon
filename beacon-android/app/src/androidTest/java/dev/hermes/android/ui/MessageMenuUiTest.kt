package dev.hermes.android.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileInputStream

class MessageMenuUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private enum class Look(val key: String, val dark: Boolean, val language: String, val scale: Float) {
        Dark("dark", true, "en", 1f),
        Light("light", false, "en", 1f),
        ArabicDark("ar-dark", true, "ar", 1f),
        LargeLight("large-light", false, "en", 1.3f),
        ArabicLarge("ar-large", true, "ar", 1.3f),
    }

    private val look = mutableStateOf(Look.Dark)
    /** A screen this many dp wide (the same pixels at a smaller density), as an unfolded phone or tablet shows the chat. */
    private val wideDp = mutableStateOf<Int?>(null)
    private val ownText = "Plan a quiet weekend in Lisbon."
    private val answerText = "Start beside the river, then stop for a coffee."

    private fun conversation(answer: String = answerText, block: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        runBlocking { vm.app.readTranslations() }
        compose.runOnIdle {
            val rows = listOf(
                json("id" to "prompt", "row_id" to 1, "role" to "user", "content" to ownText, "timestamp" to "2026-11-29T09:41:00Z"),
                json("id" to "answer", "row_id" to 2, "role" to "assistant", "content" to answer, "timestamp" to "2026-11-29T09:42:00Z"),
            )
            val id = "message-menu-synthetic"
            vm.openSyntheticChat(id, "Lisbon weekend", json("messages" to JSONArray(rows)), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = rows.mapIndexed { index, row -> Message.from(row, index, id) })
        }
        compose.setContent {
            val current = look.value
            CompositionLocalProvider(
                LocalDensity provides Density(wideDp.value?.let { compose.activity.window.decorView.width / it.toFloat() } ?: LocalDensity.current.density, current.scale),
                LocalLayoutDirection provides if (current.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(current.language) {
                    BeaconTheme(dark = current.dark) {
                        Surface(Modifier.fillMaxSize()) { ChatScreen(vm) }
                    }
                }
            }
        }
        block(vm)
    }

    private fun bubble(id: String) = compose.onNodeWithTag("message-bubble:$id")

    private fun open(id: String) {
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:$id"))
        bubble(id).performTouchInput { longClick() }
        compose.onNodeWithTag("message-actions:$id").assertIsDisplayed()
    }

    private fun more(id: String) {
        compose.onNodeWithTag("message-actions-more:$id").performScrollTo().performClick()
    }

    @Test fun bothRolesLiftTheirMessageAndKeepTalkBackActions() = conversation {
        for (id in listOf("prompt", "answer")) {
            val semantics = bubble(id).fetchSemanticsNode().config
            assertEquals("Message actions", semantics[SemanticsActions.OnLongClick].label)
            assertTrue(semantics[SemanticsActions.CustomActions].any { it.label == "Copy" })
            open(id)
            compose.onNodeWithTag("message-action-preview:$id").assertIsDisplayed()
            pressBack()
            compose.onNodeWithTag("message-actions:$id").assertDoesNotExist()
        }
    }

    @Test fun copyQuoteAndSelectActOnThePressedMessage() = conversation { vm ->
        val clipboard = compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        open("prompt")
        compose.onNodeWithTag("message-copy:prompt").performClick()
        compose.runOnIdle { assertEquals(ownText, clipboard.primaryClip?.getItemAt(0)?.text.toString()) }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:prompt").fetchSemanticsNodes().isEmpty() }

        open("answer")
        compose.onNodeWithTag("message-quote:answer").assertDoesNotExist()
        more("answer")
        compose.onNodeWithTag("message-quote:answer").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(vm.composer.value.text.startsWith("> $answerText")) }

        open("answer")
        compose.onNodeWithTag("message-select:answer").performScrollTo().performClick()
        compose.onNodeWithTag("select-text-done:answer").assertIsDisplayed().performClick()
        compose.onNodeWithTag("select-text-done:answer").assertDoesNotExist()
        open("answer")
        more("answer")
        compose.onNodeWithTag("copy-source-action").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(answerText, clipboard.primaryClip?.getItemAt(0)?.text.toString()) }
    }

    private fun onScreen(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode()
        .let { androidx.compose.ui.geometry.Rect(it.positionOnScreen, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }

    /**
     * UX-REVIEW-FINAL-129 P1-1: a long press lifts the message from where it is. The preview's first frame is the bubble itself (same place, same size),
     * and making room for the actions moves it, never one jump. The bottom-most message is the common case; Arabic at 1.3 is where it landed one bar low.
     */
    @Test fun theMenuLiftsTheMessageFromWhereItIs() = conversation {
        for (next in listOf(Look.Dark, Look.ArabicLarge)) {
            compose.runOnIdle {
                look.value = next
                compose.activity.window.decorView.layoutDirection = if (next.language == "ar") android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
            }
            for (id in listOf("answer", "prompt")) {
                compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:$id"))
                compose.waitForIdle()
                val placed = onScreen("message-bubble:$id")
                compose.mainClock.autoAdvance = false
                try {
                    bubble(id).performSemanticsAction(SemanticsActions.OnLongClick)
                    var frames = 0
                    while (compose.onAllNodesWithTag("message-action-preview:$id").fetchSemanticsNodes().isEmpty() && frames++ < 120) compose.mainClock.advanceTimeByFrame()
                    val first = onScreen("message-action-preview:$id")
                    assertEquals("$id ${next.key}: the lift starts on the bubble", placed.top, first.top, 8f)
                    assertEquals("$id ${next.key}: left edge", placed.left, first.left, 8f)
                    assertEquals("$id ${next.key}: right edge", placed.right, first.right, 8f)
                    val tops = mutableListOf(first.top)
                    repeat(30) { compose.mainClock.advanceTimeByFrame(); tops += onScreen("message-action-preview:$id").top }
                    val travel = kotlin.math.abs(tops.last() - tops.first())
                    if (travel > 24f) assertTrue("$id ${next.key}: it moves, not jumps: $tops",
                        tops.zipWithNext { a, b -> kotlin.math.abs(b - a) }.max() < travel * .6f)
                } finally { compose.mainClock.autoAdvance = true }
                pressBack()
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:$id").fetchSemanticsNodes().isEmpty() }
            }
        }
    }

    /** The usual target is a long latest reply whose top is above the screen: its copy starts in view (the copy is capped), never off screen. */
    @Test fun aLongReplyLiftsIntoView() = conversation(answer = (1..60).joinToString("\n") { "Line $it of a long synthetic reply about a quiet walk." }) {
        compose.waitForIdle()
        repeat(4) { if (onScreen("message-bubble:answer").top >= 0f) compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp() } }
        compose.waitForIdle()
        val placed = onScreen("message-bubble:answer")
        assertTrue("the reply starts above the screen: $placed", placed.top < 0f)
        compose.mainClock.autoAdvance = false
        try {
            bubble("answer").performSemanticsAction(SemanticsActions.OnLongClick)
            var frames = 0
            while (compose.onAllNodesWithTag("message-action-preview:answer").fetchSemanticsNodes().isEmpty() && frames++ < 120) compose.mainClock.advanceTimeByFrame()
            val first = onScreen("message-action-preview:answer")
            assertTrue("the copy starts on screen: $first", first.top >= 0f)
            val tops = mutableListOf(first.top)
            repeat(30) { compose.mainClock.advanceTimeByFrame(); tops += onScreen("message-action-preview:answer").top }
            assertTrue("it stays on screen: $tops", tops.all { it >= 0f })
        } finally { compose.mainClock.autoAdvance = true }
        pressBack()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:answer").fetchSemanticsNodes().isEmpty() }
    }

    /** UX-REVIEW-FINAL-129 P2-3: on a wide screen the preview sits over its own bubble, not in a centred column. */
    @Test fun onAWideScreenThePreviewSitsOverItsBubble() = conversation {
        compose.runOnIdle { wideDp.value = 760 }
        for (id in listOf("answer", "prompt")) {
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:$id"))
            compose.waitForIdle()
            val placed = onScreen("message-bubble:$id")
            open(id)
            compose.waitForIdle()
            val preview = onScreen("message-action-preview:$id")
            assertEquals("$id: left edge", placed.left, preview.left, 8f)
            assertEquals("$id: right edge", placed.right, preview.right, 8f)
            pressBack()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:$id").fetchSemanticsNodes().isEmpty() }
        }
    }

    /** REVIEW-5LANES-129 finding 11: with animations off, Copy closes the menu on the next frame, with no 150 ms hold. */
    @Test fun copyClosesTheMenuAtOnceWithMotionOff() {
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String) = ui.executeShellCommand(command).use { FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
        val scale = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale 0")
        try {
            conversation {
                val clipboard = compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                open("prompt")
                compose.mainClock.autoAdvance = false
                try {
                    compose.onNodeWithTag("message-copy:prompt").performClick()
                    compose.mainClock.advanceTimeByFrame()
                    compose.onNodeWithTag("message-actions:prompt").assertDoesNotExist()
                } finally { compose.mainClock.autoAdvance = true }
                compose.runOnIdle { assertEquals(ownText, clipboard.primaryClip?.getItemAt(0)?.text.toString()) }
            }
        } finally {
            shell("settings put global animator_duration_scale ${scale.takeIf { it.isNotBlank() && it != "null" } ?: "1"}")
        }
    }

    @Test fun uncertainMessageKeepsItsTextActionsWhileBeaconChecksDelivery() = conversation { vm ->
        val message = QueuedMessage("Check the opening hours.", id = "checking", state = "unknown")
        compose.runOnIdle { vm.chatFlow.value = vm.chatFlow.value.copy(queued = listOf(message)) }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-bubble:checking"))
        compose.onNodeWithTag("queued-bubble:checking").performTouchInput { longClick() }
        compose.onNodeWithTag("message-action-preview:checking").assertIsDisplayed()
        compose.onNodeWithTag("message-copy:checking").assertIsDisplayed()
        compose.onNodeWithTag("message-select:checking").assertIsDisplayed().performClick()
        compose.onNodeWithTag("select-text-done:checking").assertIsDisplayed().performClick()
        compose.onNodeWithTag("queued-bubble:checking").performTouchInput { longClick() }
        compose.onNodeWithTag("message-retry:checking").assertDoesNotExist()
        compose.onNodeWithTag("message-delete:checking").assertDoesNotExist()
        pressBack()
        assertEquals(listOf("checking"), vm.chat.value.queued.map { it.id })
    }

    @Test fun theReplyCanStopReadAloud() = conversation { vm ->
        compose.runOnIdle { vm.stateFlowNamed<Boolean>("_readingAloud").value = true }
        open("answer")
        compose.onNodeWithText("Stop read aloud").performScrollTo().performClick()
        compose.runOnIdle { assertFalse(vm.readingAloud.value) }
        compose.onNodeWithText("Read aloud").assertIsDisplayed()
        pressBack()
    }

    @Test fun failedRowUsesTheSameMenuAndDeletesOnlyItsOwnItem() = withClientlessVm(compose) { vm ->
        val failed = QueuedMessage("Book a table.", id = "failed", state = "settled", outcome = "cancelled")
        val waiting = QueuedMessage("Add a window seat.", id = "waiting")
        // Delete takes the row from the chat's saved box (outbox 736146da), so this chat's box is saved as the app saves it, replacing any box an earlier run left.
        runBlocking { vm.app.cache.write(GapsOwner.session("message-menu-failed"), "draft", Draft(queued = listOf(failed, waiting)).encode(), true) }
        compose.runOnIdle {
            vm.openSyntheticChat("message-menu-failed", scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(queued = listOf(failed, waiting))
        }
        compose.setContent {
            BeaconTheme {
                Box(Modifier.fillMaxSize()) {
                    FailedMessageActions(vm, failed) { modifier -> Text(failed.text, modifier.testTag("failed-row")) }
                }
            }
        }
        compose.onNodeWithTag("failed-row").performTouchInput { longClick() }
        compose.onNodeWithTag("message-action-preview:failed").assertIsDisplayed()
        compose.onNodeWithTag("message-retry:failed").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("Reconnect before sending. Your draft is kept.", vm.ui.value.notice) }
        compose.onNodeWithTag("failed-row").performTouchInput { longClick() }
        compose.onNodeWithTag("message-delete:failed").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { vm.chat.value.queued.map { it.id } == listOf("waiting") }
    }

    @Test fun captureMenusInFourLooks() = conversation {
        val stage = InstrumentationRegistry.getArguments().getString("messageMenuCapture") ?: return@conversation
        require(stage == "before" || stage == "after")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val directory = File(requireNotNull(compose.activity.getExternalFilesDir(null)), "message-menu-129/$stage")
        check(directory.isDirectory || directory.mkdirs())
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            compose.runOnIdle {
                val direction = if (next.language == "ar") android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
                compose.activity.window.decorView.layoutDirection = direction
            }
            for (role in listOf("prompt", "answer")) {
                open(role)
                compose.waitForIdle()
                // The chat blurs once the lifted copy has drawn in the menu's own window (a frame or two later): shoot the settled look.
                Thread.sleep(500)
                compose.waitForIdle()
                // The test clock recomposes the blur inside waitForIdle; the activity window draws it on its next real frame.
                Thread.sleep(300)
                val bitmap = requireNotNull(automation.takeScreenshot())
                try {
                    File(directory, "${next.key}-$role.png").outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally {
                    bitmap.recycle()
                }
                pressBack()
            }
        }
        if (stage == "after") {
            compose.runOnIdle { look.value = Look.Dark }
            val recording = File(directory, "open-close.mp4")
            automation.executeShellCommand("screenrecord --bit-rate 3000000 --time-limit 7 ${recording.absolutePath}").use { descriptor ->
                open("prompt")
                Thread.sleep(550)
                pressBack()
                Thread.sleep(550)
                open("answer")
                Thread.sleep(550)
                pressBack()
                FileInputStream(descriptor.fileDescriptor).readBytes()
            }
        }
    }
}
