package dev.hermes.android.ui

import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.phone.isolateBidi
import dev.hermes.android.voice.CallHandoff
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.CallTranscript
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.PhoneApprovalText
import dev.hermes.android.voice.CALL_STAGE_HERMES
import dev.hermes.android.voice.CALL_STAGE_LIVE
import dev.hermes.android.voice.CALL_STAGE_VOICE
import dev.hermes.android.voice.advanceStartStage
import dev.hermes.android.voice.withCallState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Round 3, alive-calls S4 pass 1 on device: the start dots, tool stack, hand-off badge, chat call row, history, lock call, countdown and voice hero. */
class AliveCallsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun count(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size
    private val actions = CallUiActions(mute = {}, camera = {}, flip = {}, allowBubble = {}, end = {}, route = {})

    private fun scene(motion: Boolean = false, language: String = "en", content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            NativeLocalization(language) {
                MotionTierProvider(motion) {
                    BeaconTheme(dark = true, skin = "default") {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) { content() }
                    }
                }
            }
        }
    }

    // 398
    @Test fun connectingShowsThreeStartDotsAndTheTimerStartsOnlyAtLive() {
        var call by mutableStateOf(CallState(active = true, state = "connecting", startedAt = 1_000L, callId = "c398").advanceStartStage(CALL_STAGE_HERMES))
        scene { LiveCallSurface(call, actions, motionEnabled = false, Modifier.fillMaxSize(), onConversation = {}) { } }
        compose.waitUntil(10_000) { exists("beacon-live-call-surface") }
        compose.onNodeWithTag("beacon-start-dot-1").assertIsSelected()
        compose.onNodeWithTag("beacon-start-dot-2").assertIsNotSelected()
        compose.onNodeWithTag("beacon-start-dot-3").assertIsNotSelected()
        compose.onAllNodesWithText("00:00").assertCountEquals(0)

        compose.runOnIdle { call = call.advanceStartStage(CALL_STAGE_VOICE) }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-start-dot-2").assertIsSelected()
        compose.onNodeWithTag("beacon-start-dot-3").assertIsNotSelected()

        // The header reads the real clock; an origin just ahead keeps the first live second deterministic at 00:00.
        compose.runOnIdle { call = call.withCallState("listening", now = System.currentTimeMillis() + 60_000L) }
        compose.waitForIdle()
        compose.onAllNodesWithTag("beacon-start-dot-1").assertCountEquals(0)
        compose.onNodeWithTag("beacon-call-timer").assertTextEquals("00:00")
    }

    /** In the light theme the chat's header stays above the call: the clock over it keeps its dark ink. */
    @Test fun theClockIsLightOnlyWhereTheCallReachesTheTopEdge() {
        var header by mutableStateOf(80.dp)
        val bars = WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView)
        compose.runOnUiThread { bars.isAppearanceLightStatusBars = true }
        scene {
            Column { Box(Modifier.height(header)); LiveCallSurface(CallState(active = true, state = "listening", callId = "bars"), actions, motionEnabled = false, Modifier.weight(1f), onConversation = {}) { } }
        }
        compose.waitUntil(10_000) { exists("beacon-live-call-surface") }
        compose.runOnIdle { assertTrue("dark ink over the header", bars.isAppearanceLightStatusBars); header = 0.dp }
        compose.waitForIdle()
        compose.runOnIdle { assertFalse("light ink over the call", bars.isAppearanceLightStatusBars); header = 80.dp }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue("dark ink again", bars.isAppearanceLightStatusBars) }
    }

    /** Root's review Must 1: the warm socket opens before Hermes admits the call, and its dot may not fill the Hermes dot. */
    @Test fun theVoiceSocketOpeningBeforeTheGrantFillsOnlyOneDot() {
        var call by mutableStateOf(CallState(active = true, state = "connecting", startedAt = 1_000L, callId = "c398-early").advanceStartStage(CALL_STAGE_VOICE))
        scene { LiveCallSurface(call, actions, motionEnabled = false, Modifier.fillMaxSize(), onConversation = {}) { } }
        compose.waitUntil(10_000) { exists("beacon-live-call-surface") }
        compose.onNodeWithTag("beacon-start-dot-1").assertIsSelected()
        compose.onNodeWithTag("beacon-start-dot-2").assertIsNotSelected()
        compose.runOnIdle { call = call.advanceStartStage(CALL_STAGE_HERMES) }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-start-dot-1").assertIsSelected()
        compose.onNodeWithTag("beacon-start-dot-2").assertIsSelected()
        compose.onNodeWithTag("beacon-start-dot-3").assertIsNotSelected()
    }

    // 399
    @Test fun threeToolChipsStackNewestOnTopWithTheirStateMarksAndFade() {
        val receipts = listOf(
            CallToolReceipt("r1", "mcp__gmail__search_messages", "completed", hasResult = false),
            CallToolReceipt("r2", "web_search", "failed"),
            CallToolReceipt("r3", "mcp__google_calendar__create_event", "running"),
        )
        scene { androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().testTag("host")) { CallToolStack(receipts, unreachable = false, motionEnabled = false, fadeMillis = 250L) } }
        compose.waitUntil(10_000) { exists("host") }
        compose.onAllNodesWithTag("beacon-call-tool-chip").assertCountEquals(3)
        val tops = compose.onAllNodesWithTag("beacon-call-tool-chip").fetchSemanticsNodes().map { it.boundsInRoot.top }
        assertTrue("newest chip sits on top: $tops", tops.zipWithNext().all { (a, b) -> a < b })
        compose.onNodeWithTag("beacon-tool-running").assertExists()
        compose.onNodeWithTag("beacon-tool-badge-error").assertExists()
        compose.onNodeWithTag("beacon-tool-face-web").assertExists()
        // A completed receipt with no result says "Not confirmed", so it may not wear Done (review Should 3).
        compose.onNodeWithText("Search messages · Gmail · Complete").assertDoesNotExist()
        compose.onNodeWithTag("beacon-tool-badge-attention").assertExists()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals("a running tool keeps the stack", 3, count("beacon-call-tool-chip"))
    }

    @Test fun aFinishedToolStackFadesAfterItsDelay() {
        val receipts = listOf(CallToolReceipt("r1", "mcp__gmail__search_messages", "completed", hasResult = true), CallToolReceipt("r2", "web_search", "failed"))
        scene { CallToolStack(receipts, unreachable = false, motionEnabled = false, fadeMillis = 250L) }
        compose.waitUntil(10_000) { exists("beacon-call-tool-chip") }
        compose.waitUntil(5_000) { !exists("beacon-call-tool-chip") }
    }

    // 400
    @Test fun aHandoffShowsItsBadgeNoticeAndResultMark() {
        var call by mutableStateOf(CallState(active = true, state = "listening", callId = "c400",
            handoffs = listOf(CallHandoff("h1", "hermes_work", "started", at = System.currentTimeMillis()))))
        scene { LiveCallSurface(call, actions, motionEnabled = false, Modifier.fillMaxSize(), onConversation = {}) { } }
        compose.waitUntil(10_000) { exists("beacon-live-call-surface") }
        compose.onNodeWithTag("beacon-handoff-badge").assertExists()
        compose.onNodeWithTag("beacon-handoff-count", useUnmergedTree = true).assertTextEquals("1")
        compose.onNodeWithTag("beacon-handoff-notice").assertExists()
        compose.onNodeWithText("Handed to Hermes").assertExists()
        assertEquals("Still keeps the badge and draws no flight", 0, count("beacon-handoff-flight"))

        compose.runOnIdle { call = call.copy(handoffs = listOf(CallHandoff("h1", "hermes_work", "completed", callback = true, at = System.currentTimeMillis()))) }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-handoff-callback", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("beacon-handoff-notice").assertCountEquals(0)
        compose.runOnIdle { call = call.copy(handoffs = listOf(CallHandoff("h1", "hermes_work", "completed", callback = false, at = System.currentTimeMillis()))) }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-handoff-done", useUnmergedTree = true).assertExists()
    }

    // 402
    private val turns = listOf(
        CallTranscript("call-402:user:1", "user", "What is on my calendar today", turnId = "1"),
        CallTranscript("call-402:assistant:1", "assistant", "You have one meeting at three and two reminders after it", turnId = "1"),
        CallTranscript("call-402:user:2", "user", "Move it", turnId = "2"),
    )

    @Test fun aThreeTurnCallRowShowsItsRibbonAndExpandsOnTap() {
        // A tool ran between the second line and the third.
        val timed = turns.mapIndexed { index, turn -> turn.copy(at = 1_000L * (index + 1)) }
        scene { CallTranscriptRow("call-402", timed, durationSeconds = 180, provider = "gemini", state = "completed", toolTimes = listOf(2_500L)) }
        compose.waitUntil(10_000) { exists("call-transcript-row:call-402") }
        compose.onNodeWithTag("call-row-ribbon-segment-0", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("call-row-ribbon-segment-1", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("call-row-ribbon-segment-2", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("call-row-ribbon-tool-2", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithContentDescription("Tools used", useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithTag("call-row-line:call-402:user:1").assertCountEquals(0)
        val toggle = compose.onNodeWithTag("call-row-toggle:call-402")
        assertEquals("Collapsed", toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        toggle.performClick()
        assertEquals("Expanded", toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        compose.onNodeWithTag("call-row-line:call-402:user:1").assertExists()
        compose.onNodeWithTag("call-row-line:call-402:assistant:1").assertExists()
        compose.onNodeWithTag("call-row-line:call-402:user:2").assertExists()
    }

    @Test fun findingAClosedCallOnlyOpensItUntilFindCloses() {
        var query by mutableStateOf("")
        val open = mutableStateOf(false)
        scene { CallTranscriptRow("call-402", turns, liveOpen = open.value, onLiveToggle = { open.value = !open.value }, searchExpanded = query.isNotBlank()) }
        compose.runOnIdle { query = "calendar" }
        compose.onNodeWithText(turns.first().text).assertExists()
        val toggle = compose.onNodeWithTag("call-row-toggle:call-402").fetchSemanticsNode()
        assertFalse(toggle.config.contains(SemanticsActions.OnClick))
        compose.runOnIdle { query = "" }
        compose.onNodeWithText(turns.first().text).assertDoesNotExist()
        assertFalse(open.value)
    }

    @Test fun aLongNameLeavesTheWholeOutcomeAtDoubleText() {
        var status by mutableStateOf("failed")
        scene {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                Box(Modifier.requiredWidth(272.dp)) {
                    CallToolChip(CallToolReceipt("r", "mcp__personal__" + "W".repeat(48), status, hasResult = true), ended = true)
                }
            }
        }
        for (outcome in listOf("Failed", "Complete")) {
            if (outcome == "Complete") compose.runOnIdle { status = "completed" }
            val drawn = mutableListOf<TextLayoutResult>()
            compose.onNodeWithTag("beacon-call-tool-status", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(drawn) }
            val layout = drawn.single()
            assertTrue(layout.layoutInput.text.text.endsWith(outcome))
            assertTrue(layout.layoutInput.text.text.contains('…'))
            compose.onNodeWithTag("beacon-call-tool-status", useUnmergedTree = true)
                .assertTextEquals("W" + "w".repeat(47) + " · Personal · " + outcome)
            assertFalse(layout.hasVisualOverflow)
            assertFalse(layout.isLineEllipsized(layout.lineCount - 1))
        }
    }

    @Test fun aMissedCallRowShowsCallBack() {
        var calls = 0
        scene { CallTranscriptRow("call-missed", emptyList(), state = "missed", onCallBack = { calls++ }) }
        compose.waitUntil(10_000) { exists("call-row-call-back") }
        compose.onNodeWithText("Missed call").assertExists()
        compose.onNodeWithTag("call-row-call-back").performClick()
        assertEquals(1, calls)
    }

    // 69
    @Test fun aFailedCallRowSaysWhenItWasAndCallsBack() {
        var calls = 0
        scene { CallTranscriptRow("call-lost", turns, state = "failed", onCallBack = { calls++ }, startedAt = 1_700_000_000L) }
        compose.waitUntil(10_000) { exists("call-row-call-back") }
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val englishLocale = uiLocaleFor("en", context.resources.configuration.locales[0])
        compose.onNodeWithText("Call failed · ${isolateBidi(messageTimeLabel(1_700_000_000L, java.util.TimeZone.getDefault(), englishLocale, is24Hour = android.text.format.DateFormat.is24HourFormat(context))!!.replace(' ', '\u00A0'))}").assertExists()
        compose.onNodeWithTag("call-row-call-back").performClick()
        assertEquals(1, calls)
    }

    /** 69: with large text the line was cut after "1:0", in Arabic the time fell apart ("PM · Gemini 12:00"), and in English "PM" stood alone on the next line. */
    @Test fun aFailedCallRowKeepsItsTimeWholeWithLargeTextInArabic() {
        var language by mutableStateOf("ar")
        var width by mutableStateOf(360)
        scene(language = "ar") {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                Box(Modifier.width(width.dp)) {
                    NativeLocalization(language) {
                        CallTranscriptRow("call-lost", if (language == "ar") turns else emptyList(), durationSeconds = 600, provider = "gemini", state = "failed", onCallBack = {}, startedAt = 1_700_000_000L)
                    }
                }
            }
        }
        compose.waitUntil(10_000) { exists("call-row-call-back") }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val arabicTime = messageTimeLabel(1_700_000_000L, java.util.TimeZone.getDefault(), uiLocaleFor("ar", context.resources.configuration.locales[0]), is24Hour = android.text.format.DateFormat.is24HourFormat(context))!!
        val englishTime = messageTimeLabel(1_700_000_000L, java.util.TimeZone.getDefault(), uiLocaleFor("en", context.resources.configuration.locales[0]), is24Hour = android.text.format.DateFormat.is24HourFormat(context))!!
        fun laid() = mutableListOf<TextLayoutResult>().also { into ->
            compose.onNodeWithText("Gemini", substring = true, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(into) }
        }.single()
        fun TextLayoutResult.words() = layoutInput.text.text.replace('\u00A0', ' ')
        val arabic = laid()
        assertFalse("the line is cut off", arabic.isLineEllipsized(arabic.lineCount - 1))
        assertTrue("the time does not stand in one piece", isolateBidi(arabicTime) in arabic.words())
        language = "en"
        // Some of these widths end a line between the clock and "PM".
        for (dp in 340..408 step 4) {
            width = dp
            compose.waitForIdle()
            val row = laid()
            val at = row.words().indexOf(englishTime)
            assertEquals("the time breaks in a row $dp wide", row.getLineForOffset(at), row.getLineForOffset(at + englishTime.length - 1))
        }
    }

    // 403
    private fun historyRow(id: String, reason: String? = null, state: String = "completed", direction: String = "outgoing", notice: String? = null, duration: Long? = 30L) =
        CallHistoryEntry(id, direction, state, 1_700_000_000L, duration, "gemini", "chat-$id", reason, notice)

    @Test fun callHistoryRowsWearTheirOwnGlyphsAndPickingImportantFoldsTheOtherChip() {
        var verdict by mutableStateOf<String?>(null)
        val rows = listOf(
            historyRow("checkin", reason = "Owner-requested check-up"),
            historyRow("watch", notice = "notice-1", duration = 120L),
            historyRow("callback", reason = "Missed scheduled callback: Standup"),
            historyRow("missed", state = "missed", direction = "incoming", duration = null),
        )
        scene {
            Column(Modifier.fillMaxSize()) {
                rows.forEach { call ->
                    CallHistoryRow(call, null, if (call.id == "watch") verdict else null, call.durationSeconds?.let { if (call.id == "watch") .5f else 1f },
                        { verdict = it }, {}, canCall = true)
                }
            }
        }
        compose.waitUntil(10_000) { exists("call-history-glyph:checkin:checkin") }
        compose.onNodeWithTag("call-history-glyph:checkin:checkin", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("call-history-glyph:watch:watchalert", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("call-history-glyph:callback:callback", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("call-history-glyph:missed:missed", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("call-history-call-back:missed", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("call-history-length:watch", useUnmergedTree = true).assertExists()

        compose.onNodeWithTag("call-history-feedback-important:watch").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("call-history-feedback-important:watch").assertIsSelected()
        compose.waitUntil(5_000) { !exists("call-history-feedback-not-important:watch") }
    }

    /** A fixture that says which start milestones its call really reached, in the order a real call reaches them. */
    private fun CallState.stagesReached(stage: Int): CallState = listOf(CALL_STAGE_HERMES, CALL_STAGE_VOICE, CALL_STAGE_LIVE).take(stage).fold(this) { call, next -> call.advanceStartStage(next) }

    /** Root's review Should 6: Call back places the call, and it is shown only where a call can be placed. */
    @Test fun aMissedHistoryRowCallsBackOnlyWhereItCan() {
        var backs = 0
        var opened = 0
        val missed = historyRow("missed-back", state = "missed", direction = "incoming", duration = null)
        scene {
            Column(Modifier.fillMaxSize()) {
                CallHistoryRow(missed.copy(id = "failed-back", state = "failed", direction = "outgoing"), null, null, null, {}, { opened++ }, canCall = true)
                CallHistoryRow(missed, null, null, null, {}, { opened++ }, canCall = true, onCallBack = { backs++ })
                CallHistoryRow(missed.copy(id = "no-key"), null, null, null, {}, { opened++ }, canCall = false, onCallBack = { backs++ })
            }
        }
        compose.waitUntil(10_000) { exists("call-history-call-back:missed-back") }
        compose.onNodeWithTag("call-history-call-back:failed-back").assertExists()
        compose.onNodeWithTag("call-history-call-back:missed-back").performClick()
        assertEquals(1, backs)
        assertEquals("a call back never opens the chat", 0, opened)
        compose.onAllNodesWithTag("call-history-call-back:no-key").assertCountEquals(0)
    }

    // 404
    private fun lockCall(state: String = "listening", startStage: Int = 3, active: Boolean = true) = CallState(
        active = active, state = state, liveAt = if (startStage >= 3) System.currentTimeMillis() - 5_000 else 0L,
        startedAt = System.currentTimeMillis() - 8_000, callId = "lock-1",
        transcripts = listOf(CallTranscript("lock-1:user:1", "user", "A private line that must stay behind unlock")),
        toolReceipts = listOf(CallToolReceipt("req-1", "mcp__gmail__send_message", "running")),
        handoffs = listOf(CallHandoff("h1", "hermes_work", "started", at = System.currentTimeMillis())),
    ).stagesReached(startStage)

    @Test fun theLockScreenCallUsesTheCallDockAndLockedChipWhileCaptionsAndToolsStayHidden() {
        var opened = 0
        scene {
            LockScreenCall(lockCall(), name = "Beacon", status = "Listening", live = true, motionEnabled = false,
                onMute = {}, onEnd = {}, onOpenCall = { opened++ }, onCallBack = {}, modifier = Modifier.fillMaxSize())
        }
        compose.waitUntil(10_000) { exists("beacon-lock-call-surface") }
        compose.onNodeWithTag("beacon-lock-chip").assertExists()
        val presence = compose.onNodeWithTag("beacon-lock-presence", useUnmergedTree = true).fetchSemanticsNode()
        assertEquals("Listening", presence.config[SemanticsProperties.StateDescription])
        compose.onNodeWithText("Locked").assertExists()
        compose.onNodeWithTag("beacon-call-dock").assertExists()
        compose.onNodeWithTag("beacon-mute").assertExists()
        compose.onNodeWithTag("beacon-hang-up").assertExists()
        compose.onNodeWithTag("beacon-lock-open-call").assertExists().performClick()
        assertEquals(1, opened)
        compose.onAllNodesWithTag("beacon-live-captions").assertCountEquals(0)
        compose.onAllNodesWithTag("beacon-call-tool-chip").assertCountEquals(0)
        compose.onAllNodesWithTag("beacon-call-tool-stack").assertCountEquals(0)
        compose.onAllNodesWithTag("beacon-handoff-notice").assertCountEquals(0)
    }

    @Test fun theLockScreenConnectingCallShowsItsStartDots() {
        scene {
            LockScreenCall(lockCall(state = "connecting", startStage = 1), name = "Beacon", status = "Connecting", live = true, motionEnabled = false,
                onMute = {}, onEnd = {}, onOpenCall = {}, onCallBack = {}, modifier = Modifier.fillMaxSize())
        }
        compose.waitUntil(10_000) { exists("beacon-lock-chip") }
        compose.onNodeWithTag("beacon-start-dot-1").assertIsSelected()
        compose.onNodeWithTag("beacon-start-dot-2").assertIsNotSelected()
        compose.onNodeWithTag("beacon-lock-open-call").assertExists()
    }

    @Test fun aFailedLockScreenCallShowsItsReasonAndCallBack() {
        var back = 0
        scene {
            LockScreenCall(lockCall(state = "idle", startStage = 0, active = false), name = "Beacon", status = "The call couldn't start.",
                failure = "The call couldn't start.", live = false, motionEnabled = false, onMute = {}, onEnd = {}, onOpenCall = {}, onCallBack = { back++ },
                modifier = Modifier.fillMaxSize())
        }
        compose.waitUntil(10_000) { exists("beacon-lock-call-failure") }
        compose.onNodeWithTag("beacon-lock-call-failure").assertTextEquals("The call couldn't start.")
        compose.onNodeWithTag("beacon-lock-call-back").performClick()
        assertEquals(1, back)
        compose.onAllNodesWithTag("beacon-lock-open-call").assertCountEquals(0)
    }

    // 405
    private val countdownApproval = CallToolApproval("r1", "p".repeat(32), "phone_call", "{}", allowCall = false,
        phone = PhoneApprovalText("Call Mona Test", "+966501234567", "", "", countdown = 3, askedAt = 100_000L))

    @Test fun theCountdownRingFollowsTheRealTimeAndShowsTheSeconds() {
        var run by mutableStateOf(CountdownRun(3, 0L, 3, {}, {}, {}))
        scene { PhoneCountdownDetails(countdownApproval, requireNotNull(countdownApproval.phone), run) }
        compose.waitUntil(10_000) { exists("phone-countdown-ring") }
        compose.onNodeWithTag("phone-countdown-ring").assertContentDescriptionEquals("Calling in 3 s")
        compose.onNodeWithTag("phone-countdown-seconds").assertTextEquals("3")
        compose.onNodeWithText("M").assertExists()
        compose.runOnIdle { run = CountdownRun(3, 1_000L, 2, {}, {}, {}) }
        compose.waitForIdle()
        compose.onNodeWithTag("phone-countdown-ring").assertContentDescriptionEquals("Calling in 2 s")
        compose.onNodeWithTag("phone-countdown-seconds").assertTextEquals("2")
    }

    private class RecordingHaptic : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { types += hapticFeedbackType }
    }

    @Test fun theCountdownTapsOnceAtOneSecond() {
        val asked = 100_000L
        val haptic = RecordingHaptic()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true, skin = "default") {
                    CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                        PhoneCallCountdownDialog(countdownApproval, {}, now = { asked + compose.mainClock.currentTime }, locked = { false })
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals("no tap before one second is left", emptyList<HapticFeedbackType>(), haptic.types)
        compose.mainClock.advanceTimeBy(1_100)
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(listOf(HapticFeedbackType.TextHandleMove), haptic.types)
        compose.mainClock.advanceTimeBy(300)
        assertEquals("one light tap only", 1, haptic.types.size)
        compose.mainClock.autoAdvance = true
    }

    // 407
    @Test fun voiceHeroIsDimAndStillWithoutAKey() {
        scene {
            VoicePresenceHero(providerName = "Gemini Live", hasKey = false, keyWorks = false, line = "Add a key to call", nextCall = null,
                providerChip = "Gemini Live", voiceChip = "Aoede", personalityChip = "Balanced", onProvider = {}, onVoice = {}, onPersonality = {})
        }
        compose.waitUntil(10_000) { exists("voice-hero-presence") }
        compose.onAllNodesWithTag("voice-hero-gather").assertCountEquals(0)
        compose.onNodeWithTag("voice-hero-key-works").assertDoesNotExist()
        compose.onNodeWithText("Add a key to call").assertExists()
    }

    @Test fun aLongerVoiceNameNeverMakesTheHeroTaller() {
        var voice by mutableStateOf("Puck")
        scene {
            // The surface hands its own width down, so the narrow phone stands one box further in.
            Box { Box(Modifier.width(272.dp)) {
                VoicePresenceHero(providerName = "Gemini Live", hasKey = true, keyWorks = false, line = "Key saved", nextCall = null,
                    providerChip = "Gemini Live", voiceChip = voice, personalityChip = "Equilibrada", onProvider = {}, onVoice = {}, onPersonality = {})
            } }
        }
        compose.waitUntil(10_000) { exists("voice-hero-chip-voice") }
        val height = compose.onNodeWithTag("voice-hero").fetchSemanticsNode().size.height
        compose.runOnIdle { voice = "Authoritative Advisor 1" }
        compose.onNodeWithText("Authoritative Advisor 1").assertExists()
        assertEquals(height, compose.onNodeWithTag("voice-hero").fetchSemanticsNode().size.height)
    }

    @Test fun aPassingKeyPlaysOneGatherAndShowsYourKeyWorks() {
        var voiceChips = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NativeLocalization("en") {
                MotionTierProvider(true) {
                    BeaconTheme(dark = true, skin = "default") {
                        Surface(Modifier.fillMaxSize()) {
                            VoicePresenceHero(providerName = "Gemini Live", hasKey = true, keyWorks = true, line = "Key saved", nextCall = null,
                                providerChip = "Gemini Live", voiceChip = "Aoede", personalityChip = "Balanced",
                                onProvider = {}, onVoice = { voiceChips++ }, onPersonality = {})
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("voice-hero-gather").assertExists()
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithTag("voice-hero-gather").assertExists()
        compose.mainClock.advanceTimeBy(400)
        compose.onAllNodesWithTag("voice-hero-gather").assertCountEquals(0)
        compose.onNodeWithTag("voice-hero-key-works").assertExists()
        compose.onNodeWithText("Your key works").assertExists()
        compose.onNodeWithTag("voice-hero-chip-voice").performClick()
        assertEquals(1, voiceChips)
        compose.mainClock.autoAdvance = true
    }

    @Test fun thePassedKeyHeroDrawsNoFramesAfterItsGather() {
        scene(motion = true) {
            VoicePresenceHero(providerName = "Gemini Live", hasKey = true, keyWorks = true, line = "Key saved", nextCall = null,
                providerChip = "Gemini Live", voiceChip = "Aoede", personalityChip = "Balanced", onProvider = {}, onVoice = {}, onPersonality = {})
        }
        compose.waitUntil(10_000) { exists("voice-hero-key-works") }
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        val pkg = compose.activity.packageName
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun totalFrames(): Int {
            val text = instrumentation.uiAutomation.executeShellCommand("dumpsys gfxinfo $pkg").use { ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText() }
            return Regex("^Total frames rendered: (\\d+)$", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.toInt() ?: -1
        }
        instrumentation.uiAutomation.executeShellCommand("dumpsys gfxinfo $pkg reset").close()
        Thread.sleep(1_500)
        assertEquals("the resting hero reads no frame clock: ", 0, totalFrames())
    }
}
