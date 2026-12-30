package dev.hermes.android

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Choreographer
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.ui.AttachedMedia
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.MotionTierProvider
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.SendTick
import dev.hermes.android.ui.SendTickIcon
import dev.hermes.android.ui.TranscriptScrollProbe
import dev.hermes.android.ui.testWindowInfo
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/** CHAT Batch 2 rows 43, 44, 45, 46, 47, 97, 159, 336 and 440. Synthetic text only. */
@OptIn(ExperimentalTestApi::class)
class ChatB2UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val now = System.currentTimeMillis()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun openChat(
        vm: BeaconViewModel,
        title: String = "Synthetic chat",
        messages: List<Message> = emptyList(),
        connected: Boolean = true,
    ) {
        vm.openSyntheticChat("chat-b2", title = title, scoped = true)
        vm.appFlow.value = vm.appFlow.value.copy(connected = connected)
        vm.chatFlow.value = ChatState(
            sessionId = "chat-b2",
            title = title,
            raw = json("session_id" to "chat-b2", "model" to "synthetic-model", "model_provider" to "example"),
            messages = messages,
            projectionReady = true,
        )
    }

    private fun renderChat(
        vm: BeaconViewModel,
        widthDp: Int = 360,
        heightDp: Int = 640,
        rtl: Boolean = false,
    ) {
        compose.setContent {
            val base = LocalDensity.current
            val metrics = androidx.compose.ui.platform.LocalContext.current.resources.displayMetrics
            val density = min(base.density, min(metrics.widthPixels.toFloat() / widthDp, metrics.heightPixels.toFloat() / heightDp))
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(widthDp.toFloat(), heightDp.toFloat())) {
                                Box(Modifier.requiredSize(widthDp.dp, heightDp.dp).testTag("chat-b2-root")) {
                                    Surface(Modifier.fillMaxSize()) { ChatScreen(vm) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun waitForBubble(id: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("message-bubble:$id", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun textLayout(node: androidx.compose.ui.test.SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single()
    }

    private fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    private fun totalFrames(pkg: String): Int =
        Regex("Total frames rendered:\\s*(\\d+)").find(shell("dumpsys gfxinfo $pkg"))?.groupValues?.get(1)?.toInt() ?: -1

    @Test fun shortTranscriptIsBottomAnchored() = withClientlessVm(compose) { vm ->
        val short = listOf(Message("short-1", "assistant", "Short synthetic reply.", sessionId = "chat-b2", recordedAt = now))
        openChat(vm, messages = short)
        renderChat(vm, 360, 640)
        waitForBubble("short-1")
        val layer = bounds("transcript-layer")
        val row = bounds("message-row:short-1")
        val gap = (layer.bottom - row.bottom).value
        assertTrue("short transcript content sits just above the composer; gap=${gap}dp", gap in 0f..32f)

        val many = (1..24).map { index ->
            Message("long-$index", if (index % 2 == 0) "assistant" else "user", "Synthetic long transcript row $index", sessionId = "chat-b2", recordedAt = now - (24 - index) * 1000L)
        }
        compose.runOnIdle { vm.chatFlow.value = vm.chat.value.copy(messages = many) }
        compose.waitUntil(15_000) { (TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount ?: 0) >= many.size && TranscriptScrollProbe.state?.isScrollInProgress == false }
        val list = requireNotNull(TranscriptScrollProbe.state)
        compose.waitUntil(15_000) { list.canScrollBackward && !list.canScrollForward }
        val transcript = compose.onNodeWithTag("conversation-transcript")
        repeat(12) {
            if (list.canScrollBackward) {
                transcript.performTouchInput { swipeDown() }
                compose.waitForIdle()
            }
        }
        compose.waitUntil(15_000) { !list.canScrollBackward && list.canScrollForward }
        val first = list.layoutInfo.visibleItemsInfo.firstOrNull()
        assertEquals("long content still starts with its oldest row", "long-1", first?.key)
    }

    @Test fun longHeaderTitleIsOneLineWithEllipsis() = withClientlessVm(compose) { vm ->
        val longTitle = "A synthetic conversation title that is deliberately much longer than the phone header can show"
        openChat(vm, title = longTitle)
        renderChat(vm, 360, 640)
        compose.waitForIdle()
        val title = compose.onNodeWithText(longTitle, useUnmergedTree = true)
        title.assertExists()
        val layout = textLayout(title)
        assertEquals("the chat header title stays on one line", 1, layout.lineCount)
        assertTrue("the one-line title ends with an ellipsis", layout.isLineEllipsized(0))
    }

    @Test fun floatingDatePillTracksScrollAndHidesWhenResting() = withClientlessVm(compose) { vm ->
        val day = 24 * 60 * 60 * 1000L
        val body = "Synthetic message body.\nLine one of the same reply.\nLine two of the same reply.\nLine three of the same reply."
        val messages = buildList {
            for (dayIndex in 0..2) for (index in 0..7) {
                val at = now - (2 - dayIndex) * day + index * 1000L
                add(Message("date-$dayIndex-$index", if (index % 2 == 0) "assistant" else "user", "$body $dayIndex-$index", sessionId = "chat-b2", recordedAt = at))
            }
        }
        openChat(vm, messages = messages)
        renderChat(vm, 360, 560)
        compose.waitUntil(15_000) { (TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount ?: 0) >= messages.size }
        compose.waitUntil(15_000) { TranscriptScrollProbe.state?.isScrollInProgress == false }
        compose.onAllNodesWithTag("floating-date-pill", useUnmergedTree = true).assertCountEquals(0)

        val transcript = compose.onNodeWithTag("conversation-transcript")
        val heightPx = transcript.fetchSemanticsNode().boundsInRoot.height
        val seen = mutableListOf<String>()
        for (attempt in 0 until 10) {
            transcript.performTouchInput {
                down(center)
                repeat(16) { moveBy(Offset(0f, heightPx * .42f / 16f)); advanceEventTime(16) }
                advanceEventTime(200)
            }
            compose.waitForIdle()
            val pill = compose.onAllNodesWithTag("floating-date-pill", useUnmergedTree = true).fetchSemanticsNodes()
            if (pill.isNotEmpty()) {
                val label = pill.first().config[SemanticsProperties.Text].joinToString("") { it.text }
                if (label.isNotBlank()) seen += label
            }
            transcript.performTouchInput { up() }
            compose.waitForIdle()
            compose.onAllNodesWithTag("floating-date-pill", useUnmergedTree = true).assertCountEquals(0)
            if (seen.toSet().size >= 2) break
        }
        assertTrue("the pill follows the top visible day while scrolling; saw $seen", seen.toSet().size >= 2)

        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("scroll-to-latest", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("scroll-to-latest", useUnmergedTree = true).performClick()
        compose.waitUntil(15_000) { TranscriptScrollProbe.state?.canScrollForward == false }
        compose.waitForIdle()
        transcript.performTouchInput {
            down(center)
            repeat(8) { moveBy(Offset(0f, -heightPx * .02f)); advanceEventTime(32) }
            advanceEventTime(200)
            up()
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("floating-date-pill", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun floatingDatePillRestsWhileTheDaysOwnLabelStandsAtTheTop() = withClientlessVm(compose) { vm ->
        val day = 24 * 60 * 60 * 1000L
        val body = "Synthetic message body.\nLine one of the same reply.\nLine two of the same reply.\nLine three of the same reply."
        val messages = buildList {
            for (index in 0..5) add(Message("before-$index", if (index % 2 == 0) "assistant" else "user", "$body b$index", sessionId = "chat-b2", recordedAt = now - day + index * 1000L))
            for (index in 0..5) add(Message("today-$index", if (index % 2 == 0) "assistant" else "user", "$body t$index", sessionId = "chat-b2", recordedAt = now + index * 1000L))
        }
        openChat(vm, messages = messages)
        renderChat(vm, 360, 560)
        compose.waitUntil(15_000) { (TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount ?: 0) >= messages.size }
        compose.waitUntil(15_000) { TranscriptScrollProbe.state?.isScrollInProgress == false }
        val list = requireNotNull(TranscriptScrollProbe.state)
        val prefix = (list.layoutInfo.totalItemsCount - messages.size).coerceAtLeast(0)
        val today = prefix + 6
        // A finger leaves the end first: a chat that still follows its tail would pull the list back.
        val transcript = compose.onNodeWithTag("conversation-transcript")
        transcript.performTouchInput { swipeDown() }
        compose.waitForIdle()
        compose.runOnIdle { vm.anchor(today, 0, messages[6].id); list.requestScrollToItem(today) }
        compose.waitUntil(15_000) { list.firstVisibleItemIndex == today && !list.isScrollInProgress }
        val layerTop = transcript.fetchSemanticsNode().boundsInRoot.top
        val chipTop = { compose.onAllNodesWithTag("date-chip", useUnmergedTree = true).onFirst().fetchSemanticsNode().boundsInRoot.top - layerTop }
        assertTrue("today's own label stands at the top of the list; at ${chipTop()}", chipTop() < with(compose.density) { 40.dp.toPx() })
        // Holding a movement of the list, its own label still says the day: no second one stands over it.
        val hold = with(compose.density) { 12.dp.toPx() }
        transcript.performTouchInput {
            down(center)
            moveBy(Offset(0f, -hold))
            advanceEventTime(200)
        }
        compose.waitForIdle()
        assertTrue("the list moves under the finger", list.isScrollInProgress)
        assertTrue("today's own label is still on the screen; at ${chipTop()}", chipTop() < with(compose.density) { 40.dp.toPx() })
        compose.onAllNodesWithTag("floating-date-pill", useUnmergedTree = true).assertCountEquals(0)
        transcript.performTouchInput { up() }
    }

    private fun openStoppedReply(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val at = System.currentTimeMillis() / 1000.0
        val rows = JSONArray()
            .put(json("row_id" to 10, "role" to "user", "text" to "Start a synthetic task.", "timestamp" to at - 20.0))
            .put(json("row_id" to 11, "role" to "assistant", "text" to "Complete synthetic answer.", "timestamp" to at - 10.0))
            .put(json("row_id" to 12, "role" to "assistant", "text" to "Partial stopped answer.", "timestamp" to at - 5.0, "interrupted" to true))
        fixture.sessions.getValue("chat-a").put("messages", rows)
        val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
        val messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") }
        compose.runOnIdle {
            vm.chatFlow.value = ChatState(sessionId = "chat-a", title = "Stopped reply", raw = snapshot, messages = messages, projectionReady = true)
            vm.composer(TextFieldValue("Keep this synthetic draft"))
        }
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("message-bubble:12", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("message-continue:11", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("message-continue:12", useUnmergedTree = true).assertIsDisplayed().assertTextEquals("Continue")
    }

    @Test fun continueAppearsOnlyOnStoppedReplyAndSendsOnce() = withFixture { vm, fixture ->
        openStoppedReply(vm, fixture)

        // A tap while another reply runs says why, is not sent, and does not burn the guards.
        compose.runOnUiThread {
            vm.chatFlow.value = vm.chat.value.copy(streamId = "stream-busy")
            vm.notice("")
        }
        compose.waitForIdle()
        compose.onNodeWithTag("message-continue:12", useUnmergedTree = true).performClick()
        compose.waitUntil(5_000) { vm.ui.value.notice == "Wait for the current reply first." }
        assertEquals("a busy chat does not take a Continue tap", 0, fixture.requests.count { it.string("method") == "prompt.submit" })
        compose.runOnUiThread { vm.chatFlow.value = vm.chat.value.copy(streamId = ""); vm.notice("") }

        fixture.holdPromptAcknowledgement = true
        val first = compose.runOnIdle { vm.continueStoppedReply("12") }
        assertNotNull("Continue starts a send", first)
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        compose.runOnIdle {
            assertNull("a concurrent tap keeps the in-memory guard", vm.continueStoppedReply("12"))
            assertNull("a concurrent tap keeps the in-memory guard", vm.continueStoppedReply("12"))
        }
        Thread.sleep(300)
        val submitted = fixture.requests.filter { it.string("method") == "prompt.submit" }
        assertEquals("one tap sends one normal Hermes prompt", 1, submitted.size)
        assertEquals("Continue", submitted.single().getJSONObject("params").string("text"))
        assertEquals("the owner's draft stays in the composer", "Keep this synthetic draft", vm.composer.value.text)
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { first?.isCompleted == true }
        compose.waitForIdle()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("message-continue:12", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        assertNull("the accepted continuation is guarded after the send job finishes", compose.runOnIdle { vm.continueStoppedReply("12") })
        Thread.sleep(200)
        assertEquals("the stopped reply is not continued twice", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    @Test fun continueRetriesAfterAPostSaveFailure() = withFixture { vm, fixture ->
        openStoppedReply(vm, fixture)
        compose.runOnIdle {
            field(vm, "foreground", false)
            vm.notice("")
        }
        val failed = compose.runOnIdle { vm.continueStoppedReply("12") }
        assertNotNull("Continue starts the attempt", failed)
        compose.waitUntil(15_000) { failed?.isCompleted == true }
        // Nobody sees a line while Beacon is behind another app: the words wait as a row for the next try.
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Continue" && it.state == "queued" } }
        assertEquals("the post-save failure reached no prompt", 0, fixture.requests.count { it.string("method") == "prompt.submit" })
        val failedRow = compose.runOnIdle { vm.chat.value.queued.single { it.text == "Continue" } }
        compose.runOnIdle { vm.removeQueued(failedRow.id) }
        compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == failedRow.id } }
        compose.runOnIdle { field(vm, "foreground", true); vm.notice("") }

        fixture.holdPromptAcknowledgement = true
        val retried = compose.runOnIdle { vm.continueStoppedReply("12") }
        assertNotNull("a post-save failure does not burn the persisted guard", retried)
        compose.waitUntil(15_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 1 }
        assertEquals("Continue", fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params").string("text"))
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { retried?.isCompleted == true }
        compose.waitForIdle()
        assertNull("the accepted retry is guarded after the job finishes", compose.runOnIdle { vm.continueStoppedReply("12") })
        assertEquals("only the retry reached Hermes", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    @Test fun continueRetriesAfterARefusalAndIsGuardedAfterAcceptance() = withFixture(canonical = true) { vm, fixture ->
        openStoppedReply(vm, fixture)
        fixture.refusePromptText = "Continue"
        val refused = compose.runOnIdle { vm.continueStoppedReply("12") }
        assertNotNull("Continue starts the refused attempt", refused)
        compose.waitUntil(20_000) { fixture.nativeSocketMethods.any { it.second == "REFUSED prompt.submit" } }
        compose.waitUntil(15_000) { refused?.isCompleted == true }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Continue" && it.notSent() } }
        assertEquals("the refusal reached Hermes", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertTrue("Hermes refused without an admission", fixture.canonicalAdmissions.isEmpty())

        val refusedRow = compose.runOnIdle { vm.chat.value.queued.single { it.text == "Continue" } }
        compose.runOnIdle { vm.removeQueued(refusedRow.id) }
        compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == refusedRow.id } }

        fixture.refusePromptText = null
        fixture.holdPromptAcknowledgement = true
        val retried = compose.runOnIdle { vm.continueStoppedReply("12") }
        assertNotNull("a refusal does not burn the persisted guard", retried)
        compose.waitUntil(15_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { retried?.isCompleted == true }
        compose.waitForIdle()
        assertNull("the accepted retry is guarded after the job finishes", compose.runOnIdle { vm.continueStoppedReply("12") })
        assertEquals("the retry was accepted once", 2, fixture.requests.count { it.string("method") == "prompt.submit" })
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("message-continue:12", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test fun inlineMetaStaysInlineThroughFindAndSelect() = withClientlessVm(compose) { vm ->
        val message = Message("meta-modes", "assistant", "Findable synthetic reply", sessionId = "chat-b2", recordedAt = now)
        openChat(vm, messages = listOf(message))
        renderChat(vm, 360, 640)
        waitForBubble("meta-modes")
        val restingHeight = (bounds("message-bubble:meta-modes").bottom - bounds("message-bubble:meta-modes").top).value
        fun assertInline(label: String) {
            val text = compose.onNodeWithTag("inline-message-text:meta-modes", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val meta = compose.onNodeWithTag("message-time:meta-modes", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("$label: time stays on the text line; text=$text meta=$meta", meta.top.value < text.bottom.value && meta.bottom.value > text.top.value)
            assertTrue("$label: time stays at the reading end; text=$text meta=$meta", meta.left.value >= text.right.value - 2f)
            val height = (bounds("message-bubble:meta-modes").bottom - bounds("message-bubble:meta-modes").top).value
            assertEquals("$label: the bubble height stays stable", restingHeight, height, 0.5f)
        }
        assertInline("resting")

        compose.onNodeWithContentDescription("Search in chat").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("find-in-conversation", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(hasSetTextAction() and hasText("Find in chat")).performTextInput("Findable")
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("inline-message-text:meta-modes", useUnmergedTree = true).fetchSemanticsNodes()
                .firstOrNull()?.config?.get(SemanticsProperties.Text)?.firstOrNull()?.spanStyles?.isNotEmpty() == true
        }
        val highlighted = compose.onNodeWithTag("inline-message-text:meta-modes", useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsProperties.Text].single()
        assertTrue("find highlights the matched words", highlighted.spanStyles.any { it.start == 0 && it.end == 8 })
        assertInline("find")
        compose.onNodeWithContentDescription("Close search").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("message-bubble:meta-modes", useUnmergedTree = true).performTouchInput { longClick() }
        compose.onNodeWithTag("message-select:meta-modes", useUnmergedTree = true).performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("select-text-done:meta-modes", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithTag("select-text-done:meta-modes", useUnmergedTree = true).assertCountEquals(1)
        assertInline("select")
        compose.onNodeWithTag("select-text-done:meta-modes", useUnmergedTree = true).performClick()
        compose.waitForIdle()
        assertInline("after select")
    }

    @Test fun wideChatUsesCenteredReadingColumn() = readingColumn(1000, 800)

    @Test fun theUnfoldedChatHeldSidewaysIsTheSameColumn() = readingColumn(784, 724)

    private fun savePicture(name: String) {
        val bitmap = compose.onNodeWithTag("chat-b2-root", useUnmergedTree = true).captureToImage().asAndroidBitmap()
        File(requireNotNull(app.getExternalFilesDir("chat-b2")), "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    /** Row 47: the chat and its box are one column of 720 dp in the middle of a wider window. PNGs: external files `chat-b2`. */
    private fun readingColumn(width: Int, height: Int) = withClientlessVm(compose) { vm ->
        openChat(vm, messages = listOf(
            Message("wide-own", "user", "Synthetic question", sessionId = "chat-b2", recordedAt = now),
            Message("wide-1", "assistant", "Synthetic wide-screen reply.", sessionId = "chat-b2", recordedAt = now)))
        renderChat(vm, width, height)
        waitForBubble("wide-1")
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic wide draft")) }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("message-send", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        savePicture("column-${width}x$height")
        val edge = (width - 720) / 2f
        val transcript = bounds("conversation-transcript")
        val transcriptWidth = (transcript.right - transcript.left).value
        val transcriptCenter = ((transcript.left + transcript.right) / 2).value
        assertTrue("transcript reading column is capped near 720 dp; width=$transcriptWidth", transcriptWidth <= 721f)
        assertEquals("transcript reading column is centered", width / 2f, transcriptCenter, 2f)
        val input = bounds("message-input")
        assertTrue("composer follows the centered reading column; input left=${input.left.value}dp", input.left.value >= edge)
        val send = bounds("message-send")
        assertTrue("composer stays inside the 720 dp column; send right=${send.right.value}dp", send.right.value <= width - edge)
    }

    @Test fun bubbleMetaFinishesLastLineAndWrapsWhenTight() = withClientlessVm(compose) { vm ->
        val short = Message("meta-short", "assistant", "Short synthetic reply", sessionId = "chat-b2", recordedAt = now)
        val bare = Message("meta-bare", "assistant", "Short sample reply", sessionId = "chat-b2")
        val tight = Message("meta-tight", "assistant", "1234567890123456", sessionId = "chat-b2", recordedAt = now + 1000)
        val soft = Message("meta-soft", "assistant", "one\ntwo", sessionId = "chat-b2", recordedAt = now + 2000)
        openChat(vm, messages = listOf(short, bare, tight, soft))
        var width by mutableStateOf(360)
        var rtl by mutableStateOf(false)
        compose.setContent {
            val base = LocalDensity.current
            val metrics = androidx.compose.ui.platform.LocalContext.current.resources.displayMetrics
            val density = min(base.density, min(metrics.widthPixels.toFloat() / width, metrics.heightPixels.toFloat() / 640))
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width.toFloat(), 640f)) {
                                Box(Modifier.requiredSize(width.dp, 640.dp)) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } }
                            }
                        }
                    }
                }
            }
        }
        waitForBubble("meta-short")
        compose.onNodeWithText("one two", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithText("one\ntwo", useUnmergedTree = true).assertCountEquals(0)
        val bareBubble = bounds("message-bubble:meta-bare")
        val shortBubble = bounds("message-bubble:meta-short")
        assertEquals(
            "a one-line reply with its time stays one line tall",
            (bareBubble.bottom - bareBubble.top).value,
            (shortBubble.bottom - shortBubble.top).value,
            0.5f,
        )
        fun assertInline(label: String, inRtl: Boolean) {
            val text = compose.onNodeWithText("Short synthetic reply", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val meta = compose.onNodeWithTag("message-time:meta-short", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("$label: time shares the last text line; text=$text meta=$meta", meta.top.value < text.bottom.value && meta.bottom.value > text.top.value)
            if (inRtl) assertTrue("$label: time is at the RTL reading end; text=$text meta=$meta", meta.right.value <= text.left.value + 2f)
            else assertTrue("$label: time is at the LTR reading end; text=$text meta=$meta", meta.left.value >= text.right.value - 2f)
        }
        assertInline("LTR", false)

        compose.runOnIdle { rtl = true }
        compose.waitForIdle()
        assertInline("RTL", true)

        compose.runOnIdle { rtl = false; width = 220 }
        compose.waitForIdle()
        val tightText = compose.onNodeWithText("1234567890123456", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val tightMeta = compose.onNodeWithTag("message-time:meta-tight", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("a tight last line wraps the time to its own line; text=$tightText meta=$tightMeta", tightMeta.top.value >= tightText.bottom.value - 1f)

        compose.runOnIdle { rtl = true }
        compose.waitForIdle()
        val tightRtlText = compose.onNodeWithText("1234567890123456", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val tightRtlMeta = compose.onNodeWithTag("message-time:meta-tight", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("a tight last line wraps the time in RTL; text=$tightRtlText meta=$tightRtlMeta", tightRtlMeta.top.value >= tightRtlText.bottom.value - 1f)
        assertTrue("the wrapped RTL time stays at the left reading end", tightRtlMeta.left.value <= tightRtlText.left.value + 2f)
    }

    /** Row 97: longer and formatted replies carry their time in the last line too, never over a word, in both directions. */
    @Test fun theTimeSharesTheLastLineOfLongAndFormattedReplies() = withClientlessVm(compose) { vm ->
        val long = "A longer synthetic answer about the garden, the kitchen and the road. ".repeat(4) + "End."
        val shown = listOf(
            Message("meta-list", "assistant", "**Plan**\n\n- Tea at four\n- Walk", sessionId = "chat-b2", recordedAt = now),
            Message("meta-arabic", "assistant", "**خطة**\n\n- شاي", sessionId = "chat-b2", recordedAt = now + 1000),
            Message("meta-own", "user", "First line\nSecond", sessionId = "chat-b2", recordedAt = now + 2000),
            Message("meta-code", "assistant", "Run this:\n\n```\nsynthetic-command\n```", sessionId = "chat-b2", recordedAt = now + 3000),
            Message("meta-long", "assistant", long, sessionId = "chat-b2", recordedAt = now + 4000),
        )
        val endings = mapOf("meta-list" to "Walk", "meta-arabic" to "شاي", "meta-own" to "First line\nSecond", "meta-long" to long)
        openChat(vm, messages = shown.take(1))
        var rtl by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } } }
            }
        }
        for (right in listOf(false, true)) for (message in shown) {
            // One bubble at a time, so none is scrolled out of the list.
            compose.runOnIdle { rtl = right; openChat(vm, messages = listOf(message)) }
            waitForBubble(message.id)
            compose.waitForIdle()
            val label = "${message.id}, right to left $right"
            val time = compose.onNodeWithTag("message-time:${message.id}", useUnmergedTree = true).fetchSemanticsNode()
            val timeTop = time.positionInRoot.y
            if (message.id == "meta-code") {
                val code = compose.onNodeWithText("synthetic-command", useUnmergedTree = true).fetchSemanticsNode()
                assertTrue("$label: the time stands under a code block", timeTop >= code.positionInRoot.y + code.size.height)
                continue
            }
            val words = compose.onNodeWithText(endings.getValue(message.id), useUnmergedTree = true)
            val node = words.fetchSemanticsNode()
            val layout = textLayout(words)
            val last = layout.lineCount - 1
            val shared = timeTop < node.positionInRoot.y + layout.getLineBottom(last) - 1f
            if (message.id != "meta-long") assertTrue("$label: the time is in the last line", shared)
            if (shared) {
                assertTrue("$label: not on the line above", timeTop >= node.positionInRoot.y + layout.getLineTop(last) - 1f)
                val left = node.positionInRoot.x + layout.getLineLeft(last)
                val end = node.positionInRoot.x + layout.getLineRight(last)
                assertTrue("$label: the time is over the words", time.positionInRoot.x >= end || time.positionInRoot.x + time.size.width <= left)
            }
        }
    }

    /** Row 97 for the eye: the shapes a bubble can end in, in an English and an Arabic chat, dark and light. PNGs: external files `chat-b2-time`. */
    @Test fun theTimeInEveryShapeOfBubbleIsPictured() = withClientlessVm(compose) { vm ->
        fun chat(arabic: Boolean): List<Message> {
            fun say(english: String, arabicWords: String) = if (arabic) arabicWords else english
            return listOf(
                Message("shape-file", "user", say("The list you asked for", "القائمة التي طلبتها"), sessionId = "chat-b2", recordedAt = now,
                    media = listOf(AttachedMedia(image = false, path = "C:/synthetic/list.pdf", name = "list.pdf"))),
                Message("shape-long", "assistant", say("A longer synthetic answer about the garden, the kitchen and the road. ", "إجابة طويلة عن الحديقة والمطبخ والطريق. ").repeat(3).trim(),
                    sessionId = "chat-b2", recordedAt = now + 1000),
                Message("shape-table", "assistant", say("| Plan | Days |\n|---|---|\n| City | 3 |", "| الخطة | الأيام |\n|---|---|\n| المدينة | 3 |"), sessionId = "chat-b2", recordedAt = now + 2000),
                Message("shape-code", "assistant", "```\nsynthetic-command\n```", sessionId = "chat-b2", recordedAt = now + 3000),
                Message("shape-short", "assistant", say("Done.", "تم."), sessionId = "chat-b2", recordedAt = now + 4000),
            )
        }
        var arabic by mutableStateOf(false)
        var dark by mutableStateOf(true)
        openChat(vm, messages = chat(false))
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                NativeLocalization(if (arabic) "ar" else "en") { BeaconTheme(dark = dark) { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Box(Modifier.safeDrawingPadding()) { ChatScreen(vm) } } } }
            }
        }
        val folder = requireNotNull(app.getExternalFilesDir("chat-b2-time"))
        val screen = InstrumentationRegistry.getInstrumentation().uiAutomation
        for (language in listOf(false, true)) for (look in listOf(true, false)) {
            compose.runOnIdle { arabic = language; dark = look; openChat(vm, messages = chat(language)) }
            waitForBubble("shape-short")
            for ((part, id) in listOf("end" to "shape-short", "start" to "shape-file")) {
                // Moved by a finger: a chat that was not touched goes back to its newest line.
                repeat(4) { compose.onNodeWithTag("conversation-transcript").performTouchInput { if (part == "start") swipeDown() else swipeUp() } }
                waitForBubble(id)
                compose.onNodeWithTag("message-time:$id", useUnmergedTree = true).assertIsDisplayed()
                compose.waitForIdle()
                screen.waitForIdle(400, 4_000)
                val picture = requireNotNull(screen.takeScreenshot())
                File(folder, "time-${if (language) "ar" else "en"}-${if (look) "dark" else "light"}-$part.png").outputStream().use { assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                picture.recycle()
            }
        }
    }

    @Test fun phoneHeldMessageUsesClockAndServerHeldKeepsTicks() {
        var showReference by mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface {
                        Column {
                            Box {
                                if (showReference) Icon(Icons.Rounded.Schedule, null, Modifier.size(16.dp).testTag("clock-reference"), tint = LocalContentColor.current.copy(alpha = .72f))
                                else SendTickIcon(SendTick.Pending)
                            }
                            Row {
                                SendTickIcon(SendTick.Delivered)
                                SendTickIcon(SendTick.Answered)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("send-tick:pending", useUnmergedTree = true).assertContentDescriptionEquals("Not confirmed yet")
        compose.onNodeWithTag("send-tick:delivered", useUnmergedTree = true).assertContentDescriptionEquals("Delivered")
        compose.onNodeWithTag("send-tick:answered", useUnmergedTree = true).assertContentDescriptionEquals("Answered")
        val pending = compose.onNodeWithTag("send-tick:pending", useUnmergedTree = true).captureToImage().toPixelMap()
        compose.runOnIdle { showReference = true }
        compose.waitForIdle()
        val clock = compose.onNodeWithTag("clock-reference", useUnmergedTree = true).captureToImage().toPixelMap()
        assertEquals(clock.width, pending.width)
        assertEquals(clock.height, pending.height)
        var different = 0
        for (y in 0 until clock.height) for (x in 0 until clock.width) {
            if (pending[x, y] != clock[x, y]) different++
        }
        assertEquals("a phone-held message draws the clock glyph, not the old tick", 0, different)
    }

    @Test fun nonBeaconHeadersShowSharedPresenceAndKeepBeaconMark() = withClientlessVm(compose) { vm ->
        openChat(vm, title = "Synthetic presence chat")
        var beaconScreen by mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    MotionTierProvider(false) {
                        Surface(Modifier.fillMaxSize()) { ChatScreen(vm, beacon = beaconScreen) }
                    }
                }
            }
        }
        compose.waitForIdle()
        fun setPresence(
            connected: Boolean = true,
            streamId: String = "",
            liveText: String = "",
            liveTools: List<JSONObject> = emptyList(),
            status: String = "",
            approval: JSONObject? = null,
            clarification: JSONObject? = null,
        ) {
            compose.runOnIdle {
                vm.appFlow.value = vm.appFlow.value.copy(connected = connected)
                vm.chatFlow.value = vm.chat.value.copy(
                    streamId = streamId, liveText = liveText, liveTools = liveTools, status = status,
                    approval = approval, clarification = clarification,
                )
            }
            compose.waitForIdle()
        }
        fun ringCount() = compose.onAllNodes(
            hasTestTag("presence-ring") and hasAnyAncestor(hasTestTag("chat-header")),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().size
        fun subtitle(label: String) {
            compose.onNodeWithTag("chat-header-subtitle", useUnmergedTree = true).assertTextEquals(label)
        }
        fun assertOrdinaryHeader() {
            compose.onAllNodesWithTag("beacon-header-status", useUnmergedTree = true).assertCountEquals(0)
        }

        assertTrue("idle non-Beacon header draws no ring", ringCount() == 0)
        assertOrdinaryHeader()
        compose.onAllNodesWithTag("chat-header-subtitle", useUnmergedTree = true).assertCountEquals(0)

        setPresence(streamId = "stream-1")
        compose.waitUntil(5_000) { ringCount() == 1 }
        subtitle("thinking…")
        assertOrdinaryHeader()

        setPresence(streamId = "stream-1", liveText = "Synthetic words")
        compose.waitUntil(5_000) { ringCount() == 1 }
        subtitle("typing…")

        setPresence(streamId = "stream-1", liveTools = listOf(json("name" to "terminal")), status = "Run command")
        compose.waitUntil(5_000) { ringCount() == 1 }
        subtitle("Run command")
        assertOrdinaryHeader()

        setPresence(streamId = "stream-1", approval = json("kind" to "command", "command" to "echo ok"))
        compose.waitUntil(5_000) { ringCount() == 1 }
        subtitle("Waiting for your answer")
        assertOrdinaryHeader()

        setPresence(connected = false)
        compose.waitUntil(5_000) { ringCount() == 1 }
        assertOrdinaryHeader()
        compose.onAllNodesWithTag("chat-header-subtitle", useUnmergedTree = true).assertCountEquals(0)

        setPresence(connected = true)
        compose.waitUntil(5_000) { ringCount() == 0 }
        assertOrdinaryHeader()
        compose.onAllNodesWithTag("chat-header-subtitle", useUnmergedTree = true).assertCountEquals(0)

        compose.runOnIdle {
            val owner = dev.hermes.android.uiux.gaps.GapsOwner
            field(vm, "cachedOwnerScope", owner)
            field(vm, "sourceScope", owner.session("beacon-b2"))
            (BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle)["beacon:${owner.key}"] = "beacon-b2"
            vm.chatFlow.value = ChatState(
                sessionId = "beacon-b2", title = "Beacon", projectionReady = true,
                raw = json("session_id" to "beacon-b2"), streamId = "stream-b",
            )
            vm.appFlow.value = AppState(
                origin = owner.origin, owner = owner.owner, profile = owner.profile, authenticated = true,
                tab = "Beacon", connected = true, restoringSession = false, beaconOpening = true,
                bootstrap = json("optional_features" to json("plugin" to "available")),
            )
            beaconScreen = true
        }
        compose.waitForIdle()
        val inHeader = hasAnyAncestor(hasTestTag("chat-header"))
        compose.onAllNodes(hasText("Beacon") and inHeader, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasContentDescription("Beacon") and inHeader, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag("beacon-header-status", useUnmergedTree = true).assertTextEquals("Thinking…")
    }

    @Test fun idleHeaderDrawsNoFrames() = withClientlessVm(compose) { vm ->
        openChat(vm, messages = listOf(Message("idle-1", "assistant", "Synthetic idle reply.", sessionId = "chat-b2", recordedAt = now)))
        val pkg = app.packageName
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    NativeLocalization("en") {
                        BeaconTheme(dark = true) {
                            Surface(Modifier.fillMaxSize()) {
                                ChatScreen(vm)
                            }
                        }
                    }
                }
            }
            // The clientless chat starts six offline reads; each writes its row once and recomposes the screen once.
            val reads = listOf("crons", "task-capabilities", "project-of:chat-b2", "profile-defaults", "slash:catalog", "native-usage:default:chat-b2")
            val deadline = System.currentTimeMillis() + 20_000
            while (!reads.all { vm.data.value.containsKey(it) } && System.currentTimeMillis() < deadline) Thread.sleep(50)
            val missing = reads.filterNot { vm.data.value.containsKey(it) }
            assertTrue("the initial offline reads should settle; missing=$missing", missing.isEmpty())
            var lastData = vm.data.value.mapValues { it.value.toString() }.toString()
            var stableSince = System.currentTimeMillis()
            val quietDeadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < quietDeadline) {
                Thread.sleep(100)
                val nowData = vm.data.value.mapValues { it.value.toString() }.toString()
                if (nowData != lastData) {
                    lastData = nowData
                    stableSince = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - stableSince >= 500) break
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            Thread.sleep(500)
            fun window(): Pair<Int, String> {
                shell("dumpsys gfxinfo $pkg reset")
                Thread.sleep(2_000)
                val summary = shell("dumpsys gfxinfo $pkg")
                val frames = Regex("Total frames rendered:\\s*(\\d+)").find(summary)?.groupValues?.get(1)?.toInt() ?: -1
                return frames to summary
            }
            val first = window()
            val second = window()
            assertEquals(
                "the idle header and ring draw no frames over two quiet windows; first=${first.first} ${first.second.take(2000)} | second=${second.first} ${second.second.take(2000)}",
                "0 and 0",
                "${first.first} and ${second.first}",
            )
        }
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            val seen = AtomicInteger()
            var stop = {}
            scenario.onActivity { activity ->
                activity.window.addOnFrameMetricsAvailableListener({ _, _, _ -> seen.incrementAndGet() }, Handler(Looper.getMainLooper()))
                val probe = View(activity).apply { setBackgroundColor(Color.BLACK) }
                activity.setContentView(probe)
                val choreographer = Choreographer.getInstance()
                var ticking = true
                val callback = object : Choreographer.FrameCallback {
                    override fun doFrame(frameTimeNanos: Long) {
                        if (!ticking) return
                        probe.alpha = if (probe.alpha > 0.75f) 0.5f else 1f
                        probe.invalidate()
                        choreographer.postFrameCallback(this)
                    }
                }
                stop = {
                    ticking = false
                    choreographer.removeFrameCallback(callback)
                }
                choreographer.postFrameCallback(callback)
            }
            val frameDeadline = System.currentTimeMillis() + 10_000
            while (seen.get() == 0 && System.currentTimeMillis() < frameDeadline) Thread.sleep(100)
            assertTrue("the window frame meter sees the probe loop", seen.get() > 0)
            shell("dumpsys gfxinfo $pkg reset")
            var total = -1
            val meterDeadline = System.currentTimeMillis() + 10_000
            while (total <= 0 && System.currentTimeMillis() < meterDeadline) {
                Thread.sleep(200)
                total = totalFrames(pkg)
            }
            assertTrue("gfxinfo counts frames from a known frame loop; total=$total seen=${seen.get()}", total > 0)
            scenario.onActivity { stop() }
            Thread.sleep(200)
        }
    }

    @Test fun ownerShapedBoxTableRendersUprightAndSideways() = withClientlessVm(compose) { vm ->
        val table = """
            ┌────────────┬─────────┬────────────┐
            │ Document   │ Pages   │ State      │
            ├────────────┼─────────┼────────────┤
            │ Alpha      │ 3       │ Ready      │
            │ Beta       │ 5       │ Review     │
            └────────────┴─────────┴────────────┘
        """.trimIndent()
        openChat(vm, messages = listOf(Message("box-table", "assistant", table, sessionId = "chat-b2", recordedAt = now)))
        var width by mutableStateOf(724)
        var height by mutableStateOf(784)
        compose.setContent {
            val base = LocalDensity.current
            val metrics = androidx.compose.ui.platform.LocalContext.current.resources.displayMetrics
            val density = min(base.density, min(metrics.widthPixels.toFloat() / width, metrics.heightPixels.toFloat() / height))
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(LocalDensity provides Density(density, 1f)) {
                        CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width.toFloat(), height.toFloat())) {
                            Box(Modifier.requiredSize(width.dp, height.dp).testTag("chat-b2-root")) {
                                Surface(Modifier.fillMaxSize()) { ChatScreen(vm) }
                            }
                        }
                    }
                }
            }
        }
        val outDir = requireNotNull(app.getExternalFilesDir("chat-b2")).apply { mkdirs() }
        for ((name, size) in listOf("upright" to (724 to 784), "sideways" to (784 to 724))) {
            compose.runOnIdle { width = size.first; height = size.second }
            compose.waitUntil(20_000) {
                compose.onAllNodesWithTag("table-cell:0:0", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            compose.onNodeWithTag("table-cell:0:0", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("table-cell:1:0", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("table-cell:2:2", useUnmergedTree = true).assertExists()
            for (glyph in listOf("│", "┃", "─", "━", "┼", "┌", "┐", "└", "┘", "├", "┤", "┬", "┴")) {
                compose.onAllNodes(hasText(glyph, substring = true), useUnmergedTree = true).assertCountEquals(0)
            }
            val bitmap = compose.onNodeWithTag("chat-b2-root", useUnmergedTree = true).captureToImage().asAndroidBitmap()
            val file = File(outDir, "owner-shaped-$name.png")
            file.outputStream().use { stream -> assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) }
            bitmap.recycle()
            assertTrue("captured ${file.absolutePath}", file.length() > 0)
        }
    }

    /** The native fixture used only where the Continue action must prove the real request that leaves the phone. */
    private fun withFixture(canonical: Boolean = false, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = canonical }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val kinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a")
        val priorCache = runBlocking { kinds.associateWith { app.cache.read(scope, it) } }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        val rendered = mutableStateOf<BeaconViewModel?>(null)
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                kinds.forEach { app.cache.delete(scope, it) }
            }
            val admission = checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission)
            fixture.client.markAuthPersisted(admission)
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "cachedOwnerAdmission", admission)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Synthetic chat", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") }, projectionReady = true)
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { rendered.value?.let { current -> ChatScreen(current) } } } }
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            block(vm, fixture)
        } finally {
            fixture.releasePromptAcknowledgement()
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                kinds.forEach { kind -> priorCache[kind]?.let { app.cache.write(scope, kind, it, true) } ?: app.cache.delete(scope, kind) }
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }
}
