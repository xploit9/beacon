package dev.hermes.android.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.REACTION_EMOJIS
import dev.hermes.android.Message
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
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
    /** A text size the looks do not have. */
    private val textScale = mutableStateOf<Float?>(null)
    private val ownText = "Plan a quiet weekend in Lisbon."
    private val answerText = "Start beside the river, then stop for a coffee."

    private fun conversation(answer: String = answerText, own: String = ownText, ownFiles: JSONArray = JSONArray(), saved: Boolean = true, answerRole: String = "assistant",
        block: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        runBlocking { vm.app.readTranslations("ar") }
        compose.runOnIdle {
            val rows = listOf(
                json("id" to "prompt", "row_id" to if (saved) 1 else 0, "role" to "user", "content" to own, "attachments" to ownFiles, "timestamp" to "2026-11-29T09:41:00Z"),
                json("id" to "answer", "row_id" to if (saved) 2 else 0, "role" to answerRole, "content" to answer, "timestamp" to "2026-11-29T09:42:00Z"),
            )
            val id = "message-menu-synthetic"
            vm.openSyntheticChat(id, "Lisbon weekend", json("messages" to JSONArray(rows)), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = rows.mapIndexed { index, row -> Message.from(row, index, id) })
        }
        compose.setContent {
            val current = look.value
            CompositionLocalProvider(
                LocalDensity provides Density(wideDp.value?.let { compose.activity.window.decorView.width / it.toFloat() } ?: LocalDensity.current.density, textScale.value ?: current.scale),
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
    private fun heading(id: String) = compose.onNodeWithTag("message-heading:$id", useUnmergedTree = true)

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
            val semantics = heading(id).fetchSemanticsNode().config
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
        heading("answer").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        heading("answer").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CustomActions))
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
                    heading(id).performSemanticsAction(SemanticsActions.OnLongClick)
                    var frames = 0
                    while (compose.onAllNodesWithTag("message-action-preview:$id").fetchSemanticsNodes().isEmpty() && frames++ < 120) compose.mainClock.advanceTimeByFrame()
                    val first = onScreen("message-action-preview:$id")
                    assertEquals("$id ${next.key}: the lift starts on the bubble", placed.top, first.top, 8f)
                    assertEquals("$id ${next.key}: left edge", placed.left, first.left, 8f)
                    assertEquals("$id ${next.key}: right edge", placed.right, first.right, 8f)
                    assertEquals("$id ${next.key}: height, the time stays on its line", placed.height, first.height, 8f)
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
            heading("answer").performSemanticsAction(SemanticsActions.OnLongClick)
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

    private fun SemanticsNodeInteraction.holdAndMove() = performTouchInput {
        down(center)
        advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
        moveBy(Offset(0f, viewConfiguration.touchSlop * 2))
        advanceEventTime(200)
        moveBy(Offset(0f, viewConfiguration.touchSlop))
        up()
    }

    private fun syntheticPicture(): String = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).let { bitmap ->
        val bytes = java.io.ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }

    private fun closeMenu(id: String) {
        pressBack()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:$id").fetchSemanticsNodes().isEmpty() }
    }

    /** A real finger held on [block] and moved until Android starts its drag, which comes with the kind of file it carries; then lifted. */
    private fun dragOut(block: SemanticsNodeInteraction): String? {
        val started = java.util.concurrent.atomic.AtomicReference<String?>()
        val screen = compose.activity.window.decorView
        compose.runOnUiThread {
            screen.setOnDragListener { _, event ->
                if (event.action == android.view.DragEvent.ACTION_DRAG_STARTED) started.compareAndSet(null, event.clipDescription?.getMimeType(0).orEmpty())
                false
            }
        }
        val at = block.fetchSemanticsNode().let { it.positionOnScreen + Offset(it.size.width / 2f, it.size.height / 2f) }
        val far = android.view.ViewConfiguration.get(compose.activity).scaledTouchSlop * 3f
        val down = android.os.SystemClock.uptimeMillis()
        fun send(action: Int, y: Float) {
            val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, at.x, y, 0)
                .apply { setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN) }
            try { assertTrue("inject $action", InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        send(android.view.MotionEvent.ACTION_DOWN, at.y)
        try {
            compose.mainClock.advanceTimeBy(700)
            compose.waitForIdle()
            send(android.view.MotionEvent.ACTION_MOVE, at.y - far)
            compose.waitUntil(5_000) { started.get() != null }
            compose.onNodeWithTag("message-actions:answer").assertDoesNotExist()
        } finally {
            send(android.view.MotionEvent.ACTION_UP, at.y - far)
            compose.runOnUiThread { screen.setOnDragListener(null) }
        }
        compose.waitForIdle()
        return started.get()
    }

    /** The handles stand in windows of their own, so they are looked for on the whole screen. */
    private fun assertNothingSelected(case: String) = assertEquals("$case: no selection handles", 0,
        compose.onAllNodes(SemanticsMatcher("a selection handle") { node -> node.config.any { it.key.name == "SelectionHandleInfo" } }).fetchSemanticsNodes().size)

    /**
     * 118: unfolded, holding a picture or a code block (its label or its code) and moving drags it with the menu closed; letting go opens the menu,
     * as the words around it do. Neither selects words too. The open fold shows the newest code beside the chat as well, so only the message is looked in.
     */
    @Test fun onAWideScreenHoldingABlockDragsOrOpensTheMenuNeverBoth() =
        conversation(answer = "Run this first.\n\n```kotlin\nval synthetic = 1\n```\n\n![synthetic picture](data:image/png;base64,${syntheticPicture()})") {
            compose.runOnIdle { wideDp.value = 760 }
            val inBubble = hasAnyAncestor(hasTestTag("message-bubble:answer"))
            fun pictures() = compose.onAllNodes(hasContentDescription("synthetic picture") and inBubble, useUnmergedTree = true).fetchSemanticsNodes().size
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:answer"))
            compose.waitUntil(10_000) { pictures() == 1 }
            for ((case, block, kind) in listOf(
                Triple("label", hasText("kotlin"), "text/plain"),
                Triple("code", hasText("val synthetic = 1"), "text/plain"),
                Triple("picture", hasContentDescription("synthetic picture"), "image/png"),
            )) {
                val held = compose.onNode(block and inBubble, useUnmergedTree = true)
                held.performScrollTo()
                compose.waitForIdle()
                assertEquals("$case: the drag carries its file", kind, dragOut(held))
                compose.onNodeWithTag("message-actions:answer").assertDoesNotExist()
                assertNothingSelected("$case dragged")
                held.performTouchInput { longClick() }
                compose.onNodeWithTag("message-actions:answer").assertIsDisplayed()
                closeMenu("answer")
                assertNothingSelected("$case let go")
                assertEquals("letting go is no tap: the picture did not open", 1, pictures())
            }
            compose.onNode(hasText("Run this first.", substring = true) and inBubble, useUnmergedTree = true).performScrollTo().performTouchInput { longClick() }
            compose.onNodeWithTag("message-actions:answer").assertIsDisplayed()
        }

    /** 98/118: a file or picture in a message, upright and unfolded: a tap opens it, a hold let go opens the message's menu and not the file. */
    private fun assertHoldOpensTheMenuAndTapTheFile(card: SemanticsMatcher, id: String) {
        val found = compose.onNode(card and hasAnyAncestor(hasTestTag("message-bubble:$id")), useUnmergedTree = true)
        for (wide in listOf(null, 760)) {
            compose.runOnIdle { wideDp.value = wide }
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:$id"))
            compose.waitUntil(10_000) { compose.onAllNodes(card, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            found.performScrollTo().performTouchInput { longClick() }
            compose.onNodeWithTag("message-actions:$id").assertIsDisplayed()
            compose.onNodeWithTag("attachment-viewer").assertDoesNotExist()
            closeMenu(id)
            found.performClick()
            compose.onNodeWithTag("attachment-viewer").assertIsDisplayed()
            compose.onNodeWithTag("message-actions:$id").assertDoesNotExist()
            compose.onNodeWithTag("attachment-viewer-close").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("attachment-viewer").fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test fun aSentFileOpensOnATapAndTheMenuOnAHold() = conversation(own = "Notes.\n\n@file:/home/example/lisbon.txt") {
        assertHoldOpensTheMenuAndTapTheFile(hasTestTag("history-attachment-file"), "prompt")
    }

    /** The card is held on its name: its Open, Save and Share buttons fill its lower half. */
    @Test fun aRepliedFileOpensOnATapAndTheMenuOnAHold() = conversation(answer = "Delivered.\n\nMEDIA:/home/example/report.txt") {
        assertHoldOpensTheMenuAndTapTheFile(hasTestTag("received-file-name"), "answer")
    }

    @Test fun aSentPictureOpensOnATapAndTheMenuOnAHold() {
        val path = "C:\\SyntheticOwner\\native-inputs\\0123456789abcdef\\upload_trip.png"
        conversation(own = "Photo.\n[Image attached at: $path]",
            ownFiles = JSONArray().put(json("name" to "trip.png", "mime" to "image/png", "path" to path, "thumb_base64" to syntheticPicture()))) {
            assertHoldOpensTheMenuAndTapTheFile(hasTestTag("attached-image"), "prompt")
        }
    }

    /** 118: a picture in a reply, closed: a hold let go opens the menu, a tap opens it full screen. TalkBack finds the menu on it at both widths. */
    @Test fun aRepliedPictureOpensOnATapAndTheMenuOnAHold() = conversation(answer = "![synthetic picture](data:image/png;base64,${syntheticPicture()})") {
        val shown = hasContentDescription("synthetic picture")
        val inBubble = hasAnyAncestor(hasTestTag("message-bubble:answer"))
        val picture = compose.onNode(shown and inBubble, useUnmergedTree = true)
        fun fullScreen() = compose.onAllNodes(shown and !inBubble, useUnmergedTree = true).fetchSemanticsNodes().size
        for (wide in listOf(760, null)) {
            compose.runOnIdle { wideDp.value = wide }
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:answer"))
            compose.waitUntil(10_000) { compose.onAllNodes(shown and inBubble, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            picture.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        }
        picture.performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithTag("message-actions:answer").assertIsDisplayed()
        assertEquals("letting go is no tap", 0, fullScreen())
        closeMenu("answer")
        picture.performClick()
        compose.waitUntil(5_000) { fullScreen() == 1 }
        compose.onNodeWithTag("message-actions:answer").assertDoesNotExist()
    }

    /** A tool's answer whose call is not loaded stands folded in one line: a hold on that line opens the menu, a tap unfolds it. */
    @Test fun aFoldedToolAnswerUnfoldsOnATapAndOpensTheMenuOnAHold() = conversation(answerRole = "tool") {
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:answer"))
        heading("answer").performTouchInput { longClick() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:answer").fetchSemanticsNodes().isNotEmpty() }
        closeMenu("answer")
        compose.onAllNodesWithText(answerText).assertCountEquals(0)
        heading("answer").performClick()
        compose.onNodeWithText(answerText).assertIsDisplayed()
    }

    /** 118: the copy above the menu reads like the bubble: no Markdown marks or fences, a picture as its name and never its bytes. */
    @Test fun theLiftedReplyReadsLikeItsBubble() = conversation(
        answer = "Run **this** first.\n\n- One\n- Two\n\n```kotlin\nval synthetic = 1\n```\n\n![synthetic picture](data:image/png;base64,${syntheticPicture()})") {
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:answer"))
        heading("answer").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithTag("message-actions:answer").assertIsDisplayed()
        val copy = compose.onNode(hasText("synthetic = 1", substring = true) and hasAnyAncestor(hasTestTag("message-action-preview:answer")), useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("\n") { it.text }
        shot("lifted-reply.png")
        assertEquals("Run this first.\n• One\n• Two\nval synthetic = 1\nsynthetic picture", copy)
    }

    /** 118: a picture that cannot be handed out has no drag to start, so its long press opens the menu. */
    @Test fun aBlockWithNothingToDragStillOpensTheMenu() {
        compose.setContent {
            BeaconTheme(dark = true) {
                MessageActionAnchor("empty", own = false, listOf(MessageAction("Copy", Icons.Rounded.Check, "synthetic-copy")), preview = { Box(it) }, scope = null) { modifier, heading ->
                    Box(modifier) {
                        Box(Modifier.matchParentSize().then(heading))
                        Box(Modifier.size(120.dp).testTag("empty-block").chatDragSource(enabled = true) { null })
                    }
                }
            }
        }
        compose.onNodeWithTag("empty-block").holdAndMove()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:empty").fetchSemanticsNodes().isNotEmpty() }
    }

    /**
     * 502: the copy starts on its bubble when a file under the words makes the bubble wider than them, in a private chat, right to left
     * on an unfolded screen, and at twice the text size. A reply, whose time finishes its line, is copied at its own height too.
     */
    @Test fun theCopyStartsOnABubbleWiderThanItsWords() = conversation(
        own = "Notes.\n\n[File attached at: /home/example/a-quiet-weekend-in-lisbon.txt]") { vm ->
        compose.runOnIdle { vm.chatFlow.value = vm.chatFlow.value.copy(privateChat = true) }
        for ((next, wide, scale) in listOf(Triple(Look.Dark, null, null), Triple(Look.ArabicDark, 760, null), Triple(Look.Dark, null, 2f))) {
            compose.runOnIdle {
                look.value = next; wideDp.value = wide; textScale.value = scale
                compose.activity.window.decorView.layoutDirection = if (next.language == "ar") android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
            }
            for (id in listOf("answer", "prompt")) {
                val case = "$id ${next.key} $wide $scale"
                compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:$id"))
                compose.waitForIdle()
                val placed = onScreen("message-bubble:$id")
                compose.mainClock.autoAdvance = false
                try {
                    heading(id).performSemanticsAction(SemanticsActions.OnLongClick)
                    var frames = 0
                    while (compose.onAllNodesWithTag("message-action-preview:$id").fetchSemanticsNodes().isEmpty() && frames++ < 120) compose.mainClock.advanceTimeByFrame()
                    val first = onScreen("message-action-preview:$id")
                    assertEquals("$case: top", placed.top, first.top, 8f)
                    assertEquals("$case: left edge", placed.left, first.left, 8f)
                    assertEquals("$case: right edge", placed.right, first.right, 8f)
                    if (id == "answer") assertEquals("$case: height", placed.height, first.height, 8f)
                } finally { compose.mainClock.autoAdvance = true }
                pressBack()
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:$id").fetchSemanticsNodes().isEmpty() }
            }
        }
    }

    /**
     * 502: a sent picture, a wide reply and a long one. Each lifted copy stands whole on the screen with the menu clear of it, upright and unfolded;
     * with messageMenuCapture=after each is photographed.
     */
    @Test fun aPictureAWideReplyAndALongOneLiftClearOfTheirMenu() {
        val picture = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(46, 120, 190)) }
        val thumb = java.io.ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
            .let { android.util.Base64.encodeToString(it.toByteArray(), android.util.Base64.NO_WRAP) }
        val path = "C:\\SyntheticOwner\\native-inputs\\0123456789abcdef\\upload_trip.png"
        val wide = "Start beside the river and follow it west until the old tram turns uphill. " +
            "Stop for a coffee at the small square, then take the stairs to the viewpoint before the evening light goes. " +
            "Keep the second day free for the market, the tile museum and a long slow lunch by the water."
        conversation(answer = wide, own = "Photo from the trip\n[Image attached at: $path]",
            ownFiles = JSONArray().put(json("name" to "trip.png", "mime" to "image/png", "path" to path, "thumb_base64" to thumb))) { vm ->
            fun lift(name: String, id: String) {
                compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:$id"))
                compose.waitForIdle()
                heading(id).performSemanticsAction(SemanticsActions.OnLongClick)
                compose.waitForIdle()
                settle()
                val screen = compose.activity.window.decorView
                val copy = onScreen("message-action-preview:$id")
                val menu = onScreen("message-actions:$id")
                for (part in listOf(copy, menu)) assertTrue("$name: whole on the ${screen.width}x${screen.height} screen: $part",
                    part.left >= 0f && part.top >= 0f && part.right <= screen.width && part.bottom <= screen.height)
                assertFalse("$name: the menu does not lie over the copy: $copy $menu", copy.overlaps(menu))
                shot("502-$name.png")
                pressBack()
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:$id").fetchSemanticsNodes().isEmpty() }
            }
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:prompt"))
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("trip.png").fetchSemanticsNodes().isNotEmpty() }
            lift("picture-message", "prompt")
            lift("wide-reply", "answer")
            compose.runOnIdle {
                val long = (1..60).joinToString("\n") { "Line $it of a long synthetic reply about a quiet walk." }
                vm.chatFlow.value = vm.chatFlow.value.copy(messages = vm.chatFlow.value.messages.map { if (it.id == "answer") it.copy(text = long) else it })
            }
            lift("long-reply", "answer")
        }
    }

    /** The chat blurs once the lifted copy has drawn in the menu's own window (a frame or two later): shoot the settled look. */
    private fun settle() {
        Thread.sleep(500)
        compose.waitForIdle()
        // The test clock recomposes the blur inside waitForIdle; the activity window draws it on its next real frame.
        Thread.sleep(300)
    }

    /** With messageMenuCapture=after, the settled screen as a picture. */
    private fun shot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("messageMenuCapture") != "after") return
        val directory = File(requireNotNull(compose.activity.getExternalFilesDir(null)), "message-menu-129/after")
        check(directory.isDirectory || directory.mkdirs())
        settle()
        savePicture(File(directory, name))
    }

    private fun savePicture(file: File) {
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    /** 508: Hermes' six reactions are one line above Copy, each at least 48 dp, also at twice the text size and right to left. */
    @Test fun theSixReactionsStandInOneLineAboveCopy() = conversation {
        val least = 48 * compose.activity.resources.displayMetrics.density - 1
        for ((next, scale) in listOf(Look.Dark to null, Look.Dark to 2f, Look.ArabicDark to null)) {
            compose.runOnIdle {
                look.value = next; textScale.value = scale
                compose.activity.window.decorView.layoutDirection = if (next.language == "ar") android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
            }
            for (id in listOf("answer", "prompt")) {
                val case = "$id ${next.key} $scale"
                open(id)
                compose.waitForIdle()
                val menu = onScreen("message-actions:$id")
                val line = REACTION_EMOJIS.map { onScreen("message-react:$it:$id") }
                assertEquals("$case: one line: $line", 1, line.map { it.top }.distinct().size)
                for (one in line) assertTrue("$case: 48 dp and inside the menu: $one $menu",
                    one.width >= least && one.height >= least && one.left >= menu.left && one.right <= menu.right)
                val across = if (next.language == "ar") line.reversed() else line
                assertTrue("$case: side by side, in reading order: $line", across.zipWithNext().all { (a, b) -> a.right <= b.left + 1f })
                assertTrue("$case: above Copy", line[0].bottom <= onScreen("message-copy:$id").top + 1f)
                if (id == "answer") shot("508-${next.key}-${scale ?: "normal"}.png")
                pressBack()
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:$id").fetchSemanticsNodes().isEmpty() }
            }
        }
    }

    /**
     * 508: a tap sends message.react once and closes; the choice is marked and spoken as selected; a second tap takes it back. The chat was
     * only opened to read, so it is taken back first (the fixture, as Hermes, refuses a reaction in one it has let go). A change made
     * elsewhere wins over the phone's own pick, and a refused send goes back.
     */
    @Test fun aReactionIsSentOnceAndTheChosenOneIsMarked() {
        val fixture = NativeExperienceFixture("synthetic-reaction")
        try {
            conversation { vm ->
                val thumb = "message-react:👍:answer"
                fun closed() = compose.onAllNodesWithTag("message-actions:answer").fetchSemanticsNodes().isEmpty()
                fun shown() = compose.onAllNodesWithTag("reactions:answer").fetchSemanticsNodes().isNotEmpty()
                fun sent() = fixture.requests.filter { it.optString("method") == "message.react" }
                // Nothing to send with: it says so, and no reaction appears as if it were saved.
                open("answer")
                compose.onNodeWithTag(thumb).performClick()
                compose.runOnIdle { assertEquals("Couldn't save the reaction. Try again.", vm.ui.value.notice) }
                compose.waitUntil(5_000) { closed() }
                assertFalse(shown())
                // Its setter is private: the field, as ChatPassUiTest sets it.
                fixture.addListedChat("message-menu-synthetic", "Lisbon weekend", 1.0)
                compose.runOnIdle { BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(vm, fixture.client) }
                open("answer")
                compose.onNodeWithTag(thumb).assertIsNotSelected().assertContentDescriptionEquals("Thumbs up").performClick()
                compose.waitUntil(5_000) { closed() && shown() && sent().size == 1 }
                assertTrue("message-menu-synthetic" in fixture.resumedSessionIds())
                with(sent()[0].getJSONObject("params")) {
                    assertEquals(listOf("2", "👍", "user"), listOf("row_id", "emoji", "author").map { get(it).toString() })
                }
                open("answer")
                compose.onNodeWithTag(thumb).assertIsSelected()
                compose.onNodeWithTag("message-react:❤️:answer").assertIsNotSelected()
                shot("508-chosen.png")
                compose.onNodeWithTag(thumb).performClick()
                compose.waitUntil(5_000) { closed() && !shown() && sent().size == 2 }
                // Desktop: Hermes' history of the chat now says a heart.
                val scope = GapsOwner.session("message-menu-synthetic")
                val elsewhere = JSONArray(vm.chat.value.raw.getJSONArray("messages").toString())
                elsewhere.getJSONObject(1).put("display_metadata", json("reactions" to JSONArray().put(json("emoji" to "❤️", "author" to "user"))))
                runBlocking(Dispatchers.Main) { vm.renderSessionForTest(json("messages" to elsewhere), scope) }
                compose.waitUntil(5_000) { shown() }
                open("answer")
                compose.onNodeWithTag("message-react:❤️:answer").assertIsSelected()
                // Refused: the thumb shows at once and goes back, with its line.
                fixture.rollbackRpc = { method, _ -> require(method != "message.react") { "Synthetic refusal" }; null }
                compose.onNodeWithTag(thumb).performClick()
                compose.waitUntil(5_000) { closed() && sent().size == 3 && vm.messageReactions.value.isEmpty() }
                compose.runOnIdle { assertEquals("Couldn't save the reaction. Try again.", vm.ui.value.notice) }
                open("answer")
                compose.onNodeWithTag("message-react:❤️:answer").assertIsSelected()
                compose.onNodeWithTag(thumb).assertIsNotSelected()
                // Two quick taps that both fail leave neither: the second never brings the first one back.
                val heart = listOf(dev.hermes.android.data.MessageReaction("❤️", "user", 1L))
                compose.runOnIdle { listOf("👍", "😂").forEach { vm.reactToMessage(scope, "answer", 2, it, heart) } }
                compose.waitUntil(5_000) { sent().size == 5 && vm.messageReactions.value.isEmpty() }
            }
        } finally { fixture.client.closeNative() }
    }

    /** 508: no line where Hermes has no saved row to react to. */
    @Test fun aMessageHermesHasNotSavedHasNoReactionLine() = conversation(saved = false) {
        open("answer")
        compose.onNodeWithTag("message-copy:answer").assertIsDisplayed()
        compose.onNodeWithTag("message-react:👍:answer").assertDoesNotExist()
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
        compose.runOnIdle {
            vm.stateFlowNamed<Pair<dev.hermes.android.core.Scope?, String>?>("readingMessage").value = vm.authenticatedScope() to "answer"
            vm.stateFlowNamed<Boolean>("_readingAloud").value = true
        }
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
                    FailedMessageActions(vm, failed) { modifier, heading -> Text(failed.text, modifier.then(heading)) }
                }
            }
        }
        compose.onNodeWithTag("message-heading:failed").performTouchInput { longClick() }
        compose.onNodeWithTag("message-action-preview:failed").assertIsDisplayed()
        compose.onNodeWithTag("message-retry:failed").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("Reconnect before sending. Your draft is kept.", vm.ui.value.notice) }
        compose.onNodeWithTag("message-heading:failed").performTouchInput { longClick() }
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
                settle()
                savePicture(File(directory, "${next.key}-$role.png"))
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
