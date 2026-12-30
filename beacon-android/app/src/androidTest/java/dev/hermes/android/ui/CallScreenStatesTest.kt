package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ScreenCache
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.voice.callerDisplayName
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import java.io.File
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconTheme
import dev.hermes.android.IncomingCallContent
import dev.hermes.android.agentphone.AgentPhoneViewScreen
import dev.hermes.android.agentphone.CallPhonePanel
import dev.hermes.android.agentphone.ViewActions
import dev.hermes.android.agentphone.ViewPhase
import dev.hermes.android.agentphone.ViewUi
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CallScreenStatesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** The failed call's panel is dark in either theme, and Close was written on it in the light theme's dark grey. */
    @Test fun closeReadsOnAFailedCallInBothThemes() {
        var dark by mutableStateOf(false)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = dark) {
            CallFailurePanel(CallState(failureReason = "Hermes didn't answer. Try again."), {}, {}, {}, {})
        } } }
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark = night }
            compose.waitForIdle()
            val pixels = compose.onNodeWithText("Close", useUnmergedTree = true).captureToImage().toPixelMap()
            val drawn = (0 until pixels.width).flatMap { x -> (0 until pixels.height).map { y -> pixels[x, y] } }.sortedBy { it.luminance() }
            // The word's own box: the middle pixel is the panel, the one furthest from it is ink.
            val panel = drawn[drawn.size / 2]
            val contrast = maxOf(nativeContrast(drawn.first(), panel), nativeContrast(drawn.last(), panel))
            assertTrue("dark=$night: Close on the panel $panel reaches $contrast to 1", contrast >= 4.5f)
        }
    }

    /** The error line of the call's controls was drawn as it came, in English on every phone. */
    @Test fun theErrorLineOfACallIsInThePhonesLanguage() {
        compose.setContent { NativeLocalization("it") { BeaconTheme(dark = true) {
            Column { Text(uiText("Unmute")); CallNotices(CallState(active = true, error = "Open the chat to answer."), motionEnabled = false, onOpenTool = {}) }
        } } }
        compose.waitUntil(5000) { compose.onAllNodesWithText("Riattiva audio").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Apri la chat per rispondere.").assertExists()
    }

    @Test fun incomingNameAndActionsRemainReachableAtDoubleTextInArabic() {
        val size = InstrumentationRegistry.getArguments().getString("callMedia")
        var answered = 0
        var declined = 0
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalAssistantName provides "نور", LocalDensity provides Density(density, 2f),
                LocalLayoutDirection provides LayoutDirection.Rtl) {
                NativeLocalization("ar") { BeaconTheme(dark = true) {
                    val area = if (size in setOf("phone", "unfolded")) Modifier.fillMaxSize() else Modifier.width(320.dp).fillMaxHeight()
                    Surface(area, color = CallBackground, contentColor = Color.White) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                            IncomingCallContent("", .5f, "", uiText("Answer"), true, { answered++ }, { declined++ },
                                Modifier.widthIn(max = 520.dp), fullScreen = true)
                        }
                    }
                } }
            }
        }
        compose.waitUntil(5000) { compose.onAllNodesWithText("مكالمة واردة", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("beacon-incoming-name", useUnmergedTree = true).assertTextEquals("نور")
        compose.onAllNodesWithText("00:", substring = true).assertCountEquals(0)
        val stateLabel = androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.StateDescription)
        compose.onAllNodes(stateLabel and hasAnyAncestor(hasTestTag("beacon-incoming-presence"))).assertCountEquals(0)
        if (size in setOf("phone", "unfolded")) {
            val folder = checkNotNull(compose.activity.getExternalFilesDir("callscreen-123"))
            File(folder, "$size-arabic-double-text.png").outputStream().use {
                check(compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        compose.onNodeWithTag("beacon-incoming-answer").assertIsDisplayed().assertHasClickAction().performClick()
        compose.onNodeWithTag("beacon-incoming-decline").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(1, answered)
        assertEquals(1, declined)
    }

    @Test fun theLiveDialerKeepsItsControlsInArabicAtDoubleText() {
        var muted by mutableStateOf(false)
        var ended = false
        var chat = false
        val size = InstrumentationRegistry.getArguments().getString("callMedia")
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalAssistantName provides "نور", LocalDensity provides Density(density, 2f),
                LocalLayoutDirection provides LayoutDirection.Rtl) {
                NativeLocalization("ar") { BeaconTheme(dark = true) {
                    val call = CallState(active = true, state = "listening", muted = muted, callId = "fixture",
                        routes = listOf(dev.hermes.android.voice.AudioRoute("speaker", "مكبر الصوت")), route = "speaker")
                    LiveCallSurface(call, CallUiActions({ muted = !muted }, {}, {}, {}, { ended = true }, {}),
                        false, Modifier.fillMaxSize(), onConversation = { chat = true }) { }
                } }
            }
        }
        for (tag in listOf("beacon-call-name", "beacon-call-status", "beacon-call-timer", "beacon-call-hero")) {
            compose.onNodeWithTag(tag).assertIsDisplayed()
        }
        for (tag in listOf("beacon-camera", "beacon-share-screen", "beacon-speaker", "beacon-mute", "beacon-hang-up", "beacon-view-conversation")) {
            compose.onNodeWithTag(tag).assertIsDisplayed().assertHasClickAction()
        }
        // D1: the three circles of the lower row share one centre line, whatever their captions need.
        val centres = listOf("beacon-mute", "beacon-speaker", "beacon-hang-up").map { tag ->
            compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().let { (it.top + it.bottom) / 2 }
        }
        assertTrue("The mute, speaker and hang-up circles sit at $centres", centres.all { (it - centres[0]).value in -1f..1f })
        compose.onNodeWithTag("beacon-mute").performClick()
        compose.onNodeWithTag("beacon-view-conversation").performClick()
        compose.onNodeWithTag("beacon-hang-up").performClick()
        check(muted && chat && ended)
        if (size in setOf("phone", "unfolded")) {
            val folder = checkNotNull(compose.activity.getExternalFilesDir("callscreen-123"))
            File(folder, "$size-arabic-live-double-text.png").outputStream().use {
                check(compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }

    @Test fun inLandscapeTheHeaderRunsOverBothPanesAndEndsAtTheScreenEdge() {
        org.junit.Assume.assumeTrue("needs the width of an unfolded phone", compose.activity.resources.configuration.screenWidthDp >= 700)
        compose.setContent {
            CompositionLocalProvider(LocalAssistantName provides "Beacon") {
                NativeLocalization("en") { BeaconTheme(dark = true) {
                    Box(Modifier.width(900.dp).height(420.dp)) {
                        LiveCallSurface(CallState(active = true, state = "listening", callId = "wide"), CallUiActions({}, {}, {}, {}, {}, {}), false,
                            Modifier.fillMaxSize(), onConversation = {}) { }
                    }
                } }
            }
        }
        val chat = compose.onNodeWithTag("beacon-view-conversation").getUnclippedBoundsInRoot()
        val hero = compose.onNodeWithTag("beacon-call-hero").getUnclippedBoundsInRoot()
        assertTrue("The chat button ends over the right pane, not at the middle (${chat.right})", chat.right > hero.right + 100.dp)
    }

    @Test fun watchingOffersExplicitTakeoverAndHasNoKeyboardControls() {
        var taken = 0
        compose.setContent {
            BeaconTheme { AgentPhoneViewScreen(ViewUi(phase = ViewPhase.Live), null, "Beacon", ViewActions(),
                onTakeControl = { taken++ }) }
        }
        compose.onNodeWithTag("agent-phone-take-control").assertIsDisplayed().performClick()
        compose.onNodeWithTag("agent-phone-text").assertDoesNotExist()
        assertEquals(1, taken)
    }

    @Test fun endedCallStaysMergedUntilTheOwnerOpensItsChat() {
        val receipt = CallToolReceipt("r1", "mcp__notes__search", "completed", hasResult = true)
        var opened = 0
        var state by mutableStateOf(CallState(active = true, callId = "sample", startedAt = System.currentTimeMillis() - 60000,
            conversationScope = Scope("https://calls.invalid", "fixture-one", "study", "synthetic-call")))
        compose.mainClock.autoAdvance = false
        compose.setContent { BeaconTheme { Text("Previous screen"); CallEndNotice(state, onOpen = { opened++ }) } }
        compose.runOnIdle { state = state.copy(active = false, state = "ending", endedAt = System.currentTimeMillis(), toolReceipts = listOf(receipt)) }
        compose.mainClock.advanceTimeBy(96)
        compose.onNodeWithTag("beacon-call-ended").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithTag("beacon-call-ended").assertIsDisplayed()
        val card = compose.onNodeWithTag("beacon-call-receipt-card").fetchSemanticsNode().config
        assertEquals(LiveRegionMode.Polite, card.getOrNull(SemanticsProperties.LiveRegion))
        val announced = card.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
        assertTrue("Merged card text is announced: $announced", "Call ended." in announced && "What I did" in announced && "Search · Notes · Complete" in announced)
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("beacon-call-receipt-card").performClick()
        compose.onNodeWithTag("beacon-call-ended").assertDoesNotExist()
        compose.onNodeWithText("Previous screen").assertIsDisplayed()
        assertEquals(1, opened)
    }

    /** Row 401: a busy call ends with just the card and three lines, the one that failed among them. */
    @Test fun aBusyCallEndsWithOnlyTheCardAndThreeChipsAtMost() {
        val receipts = listOf(CallToolReceipt("r1", "mcp__notes__search", "failed")) +
            (2..5).map { CallToolReceipt("r$it", "mcp__notes__search", "completed", hasResult = true) }
        var state by mutableStateOf(CallState(active = true, callId = "busy", startedAt = System.currentTimeMillis() - 60000))
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { CallEndNotice(state) } } }
        compose.runOnIdle { state = state.copy(active = false, state = "ending", endedAt = System.currentTimeMillis(), toolReceipts = receipts) }
        compose.onNodeWithTag("beacon-call-receipt-card").assertIsDisplayed()
        compose.onAllNodesWithTag("beacon-call-tool-chip", useUnmergedTree = true).assertCountEquals(3)
        compose.onNodeWithText("Search · Notes · Failed", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("beacon-call-ended-orb").assertDoesNotExist()
        shot("401-ended")
    }

    private fun shot(name: String) = File(checkNotNull(compose.activity.getExternalFilesDir("calls-c3")), "$name.png").outputStream().use {
        check(compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
    }

    /** [content] at this phone's size, or at an unfolded one's (724 by 784 dp), drawn smaller to fit this screen. */
    @Composable private fun Posture(unfolded: Boolean, content: @Composable () -> Unit) {
        if (!unfolded) { content(); return }
        CompositionLocalProvider(LocalDensity provides Density(compose.activity.resources.displayMetrics.widthPixels / 724f)) { Box(Modifier.size(724.dp, 784.dp)) { content() } }
    }

    /** Row 401: a call that did more than three things says how many more; a tap shows them all in place, and only the card's own tap opens the chat. */
    @Test fun theRestOfACallsResultsShowInPlace() = theRestShowsInPlace(unfolded = false)
    @Test fun theRestOfACallsResultsShowInPlaceUnfolded() = theRestShowsInPlace(unfolded = true)

    private fun theRestShowsInPlace(unfolded: Boolean) {
        val size = if (unfolded) "-unfolded" else ""
        val receipts = (1..8).map { CallToolReceipt("r$it", "mcp__notes__search", if (it == 1) "failed" else "completed", hasResult = it != 1) }
        var state by mutableStateOf(CallState(active = true, callId = "busy", startedAt = System.currentTimeMillis() - 60000, conversationScope = Scope("https://synthetic.example", "synthetic", "default").session("chat")))
        var failed by mutableStateOf(false)
        var opened = 0
        val chips = { compose.onAllNodesWithTag("beacon-call-tool-chip", useUnmergedTree = true) }
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Posture(unfolded) {
            if (failed) CallFailurePanel(state.copy(failureReason = "Your Gemini credits ran out."), {}, {}, {}, {}) else CallEndNotice(state, onOpen = { opened++ })
        } } } }
        compose.runOnIdle { state = state.copy(active = false, state = "ending", endedAt = System.currentTimeMillis(), toolReceipts = receipts) }
        compose.onNodeWithTag("beacon-call-receipt-card").assertIsDisplayed()
        chips().assertCountEquals(3)
        shot("401-more$size")
        if (!unfolded) compose.onNodeWithText("+5").assertTouchHeightIsEqualTo(48.dp)
        compose.onNodeWithText("+5").assertIsDisplayed().assertContentDescriptionEquals("Show all").performClick()
        chips().assertCountEquals(8)
        compose.onNodeWithText("+5").assertDoesNotExist()
        shot("401-all$size")
        chips()[7].performScrollTo().assertIsDisplayed()
        assertEquals("The tap stayed on the card", 0, opened)
        compose.onNodeWithText("Call ended.", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals("The card's own tap opens the chat", 1, opened)
        compose.runOnIdle { failed = true }
        chips().assertCountEquals(3)
        compose.onNodeWithText("+5").performScrollTo().performClick()
        chips().assertCountEquals(8)
        compose.onNodeWithTag("beacon-call-failure-close").performScrollTo().assertIsDisplayed()
        shot("401-failed-all$size")
    }

    private fun showPill(call: () -> CallState, taps: MutableList<String>) = compose.setContent {
        CompositionLocalProvider(LocalAssistantName provides "Atlas") { NativeLocalization("en") { BeaconTheme(dark = true) {
            CallPill(call(), onOpen = { taps += "open" }, onMute = { taps += "mute" }, onHangUp = { taps += "end" })
        } } }
    }

    /** Row 70: over the other tabs the call keeps three whole controls, each with its own name and a full touch target. */
    @Test fun theCallPillOpensMutesAndHangsUp() {
        val now = System.currentTimeMillis()
        var call by mutableStateOf(CallState(active = true, state = "listening", callId = "pill", startedAt = now, liveAt = now))
        val taps = mutableListOf<String>()
        showPill({ call }, taps)
        compose.onNodeWithTag("beacon-call-pill").assertIsDisplayed()
        compose.onNodeWithTag("beacon-call-pill-open").assertHeightIsAtLeast(48.dp).assertTextContains("Atlas", substring = true).performClick()
        compose.onNodeWithTag("beacon-call-pill-mute").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).assertContentDescriptionEquals("Mute").performClick()
        compose.onNodeWithTag("beacon-call-pill-hang-up").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        assertEquals(listOf("open", "mute", "end"), taps)
        compose.runOnIdle { call = call.copy(muted = true) }
        compose.onNodeWithTag("beacon-call-pill-mute").assertContentDescriptionEquals("Unmute").assertIsSelected()
        compose.runOnIdle { call = call.copy(held = true) }
        compose.onNodeWithTag("beacon-call-pill-mute").assertContentDescriptionEquals("Resume").assertIsNotSelected().performClick()
        assertEquals("mute", taps.last())
    }

    @Test fun aDockWordThatWouldBreakTakesTheRowsWordsWithIt() {
        (compose.activity.applicationContext as BeaconApplication).readTranslations("de")
        var language by mutableStateOf("en")
        var scale by mutableStateOf(1f)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) { NativeLocalization(language) { BeaconTheme {
                Box(Modifier.requiredSize(400.dp, 300.dp)) { LiveCallDock(CallState(active = true, state = "listening"), CallUiActions({}, {}, {}, {}, {}, {}), motionEnabled = false, compact = true) }
            } } }
        }
        fun words() = listOf("camera", "share-screen", "mute", "speaker").count { compose.onAllNodesWithTag("beacon-$it-caption", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("English words fit", 4, words())
        compose.runOnIdle { scale = 2f }
        assertEquals("twice the text", 0, words())
        compose.runOnIdle { scale = 1f; language = "de" }
        assertEquals("Stummschalten is wider than its place", 0, words())
        for (tag in listOf("beacon-camera", "beacon-share-screen", "beacon-mute", "beacon-speaker", "beacon-hang-up")) compose.onNodeWithTag(tag).assertIsDisplayed()
    }

    @Test fun aNarrowDockKeepsTheActiveStopTappable() {
        var call by mutableStateOf(CallState(active = true, state = "listening", cameraSharing = true))
        var cameraStops = 0
        var screenStops = 0
        var width by mutableStateOf(300.dp)
        val controls = CallUiActions(mute = {}, camera = { cameraStops++ }, flip = {}, allowBubble = {}, end = {}, route = {}, screen = { screenStops++ })
        compose.setContent { NativeLocalization("en") { BeaconTheme {
            Row(Modifier.requiredSize(width, 48.dp)) {
                Spacer(Modifier.width(48.dp))
                LiveCallDock(call, controls, motionEnabled = false, compact = true)
            }
        } } }
        for (camera in listOf(true, false)) {
            compose.runOnIdle { call = call.copy(cameraSharing = camera, screenSharing = !camera) }
            val active = if (camera) "beacon-camera" else "beacon-share-screen"
            compose.onNodeWithTag(if (camera) "beacon-share-screen" else "beacon-camera").assertDoesNotExist()
            for (tag in listOf(active, "beacon-mute", "beacon-speaker", "beacon-hang-up")) {
                compose.onNodeWithTag(tag).assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            }
            compose.onNodeWithTag(active).assertContentDescriptionEquals(if (camera) "Stop camera" else "Stop sharing").performTouchInput { click() }
        }
        compose.runOnIdle {
            assertEquals(1, cameraStops)
            assertEquals(1, screenStops)
            width = 352.dp // five in one row need their gaps
        }
        compose.onNodeWithTag("beacon-camera").assertIsDisplayed()
        compose.onNodeWithTag("beacon-share-screen").assertIsEnabled()
    }

    /** Row 497: on hold the call page's button said Mute, which changes nothing there; so did the strip over the agent phone. Its place says Resume. */
    @Test fun aHeldCallOffersResumeInMutesPlace() {
        var call by mutableStateOf(CallState(active = true, state = "listening", callId = "held", muted = true))
        var presses = 0
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Column {
            LiveCallDock(call, CallUiActions(mute = { presses++ }, camera = {}, flip = {}, allowBubble = {}, end = {}, route = {}), motionEnabled = false, compact = true, locked = true)
            Box(Modifier.size(360.dp, 300.dp)) { CallPhonePanel(call, { presses++ }, {}, {}, {}) {} }
        } } } }
        val dock = compose.onNodeWithTag("beacon-mute")
        dock.assertContentDescriptionEquals("Unmute")
        compose.onNode(hasText("Unmute") and hasClickAction()).assertExists()
        compose.runOnIdle { call = call.copy(held = true) }
        dock.assertContentDescriptionEquals("Resume").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Call on hold")).performClick()
        compose.onNode(hasText("Resume") and hasClickAction()).performClick()
        compose.onAllNodesWithText("Unmute").assertCountEquals(0)
        assertEquals(2, presses)
    }

    /** voice-6: the pill names the profile on the call, not the assistant of the chat behind it. */
    @Test fun theCallPillNamesTheCallsOwnAssistant() {
        val now = System.currentTimeMillis()
        showPill({ CallState(active = true, state = "listening", callId = "pill", callerName = "Vega", startedAt = now, liveAt = now) }, mutableListOf())
        compose.onNodeWithTag("beacon-call-pill-open").assertTextContains("Vega", substring = true)
        compose.onAllNodesWithText("Atlas", substring = true).assertCountEquals(0)
    }

    /** Row 119: an owed call back can be cancelled, a refused cancel says so and stays, and Keep connected is offered while no call could arrive. */
    @Test fun anOwedCallBackCancelsSaysWhenItCouldNotAndOffersKeepConnected() {
        val app = compose.activity.application as BeaconApplication
        if (android.os.Build.VERSION.SDK_INT >= 33) InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        val prefs = app.getSharedPreferences("keep-connected", android.content.Context.MODE_PRIVATE)
        val wasEnabled = prefs.getBoolean(KeepConnectedService.KEY_ENABLED, false)
        val oldStatus = prefs.getString(KeepConnectedService.KEY_STATUS, null)
        prefs.edit().putBoolean(KeepConnectedService.KEY_ENABLED, false).remove(KeepConnectedService.KEY_STATUS).commit()
        val posts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val answer = java.util.concurrent.CountDownLatch(1)
        val client = BeaconClient(AuthContext("https://callback-fixture.invalid", emptyList(), "owner", "default", backend = "hermes-dashboard"), null,
            persistContext = false, configureHttp = { http ->
                http.addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    if (path.endsWith("/cancel")) posts += "${chain.request().method} $path"
                    if (path.endsWith("/job-one/cancel")) check(answer.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                        .body(json("cancelled" to path.endsWith("/job-one/cancel")).toString().toResponseBody("application/json".toMediaType())).build()
                }
            })
        var rows by mutableStateOf(listOf(PendingCallback("job-one", "call-1", "chat-1", "Drafting a synthetic email"), PendingCallback("job-two", "call-2", "chat-2", "Synthetic report")))
        val unconfirmed = mutableListOf<String>()
        var kept = 0
        try {
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Surface {
                CallingBackRows(rows, client, onRemoved = { id -> rows = rows.filterNot { it.jobId == id } }, onUnconfirmed = { unconfirmed += it }, onKeepConnected = { kept++ })
            } } } }
            compose.onNodeWithText("Drafting a synthetic email").assertIsDisplayed()
            compose.onNodeWithTag("callback-keep-connected").assertIsDisplayed().performClick()
            compose.waitUntil(5_000) { kept == 1 }
            compose.onNodeWithTag("calling-back-cancel:job-one").assertHeightIsAtLeast(48.dp).performClick()
            // Until Hermes answers the call still comes, so the row says what it is doing and keeps its title.
            compose.waitUntil(5_000) { posts.isNotEmpty() }
            compose.onNodeWithText("Cancelling…").assertIsDisplayed()
            compose.onNodeWithText("Cancelled").assertDoesNotExist()
            compose.onNodeWithText("Drafting a synthetic email").assertIsDisplayed()
            answer.countDown()
            compose.waitUntil(5_000) { rows.map { it.jobId } == listOf("job-two") }
            compose.onNodeWithTag("calling-back:job-one").assertDoesNotExist()
            compose.onNodeWithTag("calling-back-cancel:job-two").performClick()
            compose.waitUntil(5_000) { unconfirmed == listOf("job-two") }
            compose.onNodeWithText("Couldn't cancel").assertIsDisplayed()
            compose.onNodeWithTag("calling-back-cancel:job-two").assertIsDisplayed()
            assertEquals(listOf("one", "two").map { "POST /api/plugins/beacon/mobile/callback-jobs/job-$it/cancel" }, posts.toList())
        } finally {
            answer.countDown()
            client.closeNative()
            prefs.edit().putBoolean(KeepConnectedService.KEY_ENABLED, wasEnabled).putString(KeepConnectedService.KEY_STATUS, oldStatus).commit()
        }
    }

    @Test fun backDismissesTheReceiptBeforeLeavingTheChat() {
        var underlying = 0
        var finished = 0
        var state by mutableStateOf(CallState(active = true, callId = "back"))
        compose.setContent { BeaconTheme {
            androidx.activity.compose.BackHandler { underlying++ }
            CallEndNotice(state, onFinished = { finished++ })
        } }
        compose.runOnIdle { state = state.copy(active = false) }
        compose.onNodeWithTag("beacon-call-ended").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("beacon-call-ended").assertDoesNotExist()
        assertEquals(1, finished)
        assertEquals(0, underlying)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, underlying)
    }

    @Test fun anEndedCallCardCanBeDismissedExplicitly() {
        var finished = 0
        var state by mutableStateOf(CallState(active = true, callId = "sample", startedAt = System.currentTimeMillis() - 60000))
        compose.mainClock.autoAdvance = false
        compose.setContent { BeaconTheme { Text("Previous screen"); CallEndNotice(state, onFinished = { finished++ }) } }
        compose.runOnIdle { state = state.copy(active = false, state = "ending", endedAt = System.currentTimeMillis()) }
        compose.mainClock.advanceTimeBy(96)
        compose.onNodeWithTag("beacon-call-ended").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithTag("beacon-call-receipt-dismiss").assertIsDisplayed().performClick()
        compose.mainClock.advanceTimeBy(96)
        compose.onNodeWithTag("beacon-call-ended").assertDoesNotExist()
        compose.onNodeWithText("Previous screen").assertIsDisplayed()
        assertEquals(1, finished)
    }

    @Test fun aTapBesideTheEndedCallClosesItAndReachesThePage() {
        var pressed = 0
        var state by mutableStateOf(CallState(active = true, callId = "beside", startedAt = System.currentTimeMillis() - 60000))
        compose.setContent { BeaconTheme {
            Box(Modifier.fillMaxSize()) { TextButton({ pressed++ }, Modifier.testTag("page-below")) { Text("Send") } }
            CallEndNotice(state)
        } }
        compose.runOnIdle { state = state.copy(active = false, state = "ending", endedAt = System.currentTimeMillis()) }
        val window = dev.hermes.android.PromptSettleWindow.ms
        try {
            dev.hermes.android.PromptSettleWindow.ms = 60_000
            compose.onNodeWithTag("page-below").performClick()
            assertEquals("the second tap of a double tap on End call presses nothing", 0, pressed)
            compose.onNodeWithTag("beacon-call-receipt-card").assertIsDisplayed()
            dev.hermes.android.PromptSettleWindow.ms = 0
            compose.onNodeWithTag("page-below").performClick()
        } finally { dev.hermes.android.PromptSettleWindow.ms = window }
        assertEquals("one tap is enough", 1, pressed)
        compose.onNodeWithTag("beacon-call-ended").assertDoesNotExist()
    }

    @Test fun anExplicitUnlockWaitsForTheOtherWindowAndAsksOnlyOnce() {
        val requests = unlockRequests
        var explicit by mutableStateOf(true)
        var attempts = 0
        compose.runOnUiThread { check(requests.begin()) }
        try {
            compose.setContent { BeaconTheme {
                LockBeaconScreen("Beacon is locked.", "Unlock", asks = false, explicit = explicit) {
                    attempts++
                    if (requests.begin()) explicit = false
                }
            } }
            compose.runOnIdle { assertEquals("busy prompt must not spend the wish", 0, attempts); requests.finish() }
            compose.waitUntil(5_000) { !explicit }
            compose.runOnIdle { requests.finish() }
            compose.runOnIdle { assertEquals(1, attempts) }
        } finally { compose.runOnUiThread { requests.finish(); requests.left() } }
    }

    @Test fun onTheLockedCoverTheEndedCallLeavesUnlockFree() {
        var unlocked = 0
        var state by mutableStateOf(CallState(active = true, callId = "locked", startedAt = System.currentTimeMillis() - 60000))
        compose.setContent { BeaconTheme {
            LockBeaconScreen("Beacon is locked.", "Unlock", asks = false) { unlocked++ }
            CallEndNotice(state, locked = true)
        } }
        compose.runOnIdle { state = state.copy(active = false, state = "ending", endedAt = System.currentTimeMillis()) }
        val card = compose.onNodeWithTag("beacon-call-receipt-card").assertIsDisplayed().getUnclippedBoundsInRoot()
        val button = compose.onNodeWithTag("beacon-unlock").performClick().getUnclippedBoundsInRoot()
        assertEquals("the first tap reaches Unlock", 1, unlocked)
        assertTrue("$button stands above $card", button.bottom <= card.top)
    }

    @Test fun aFailedEndedCallLeavesTheFailurePanelUncovered() {
        val receipt = CallToolReceipt("r1", "mcp__notes__search", "completed", hasResult = true)
        var state by mutableStateOf(CallState(active = true, callId = "failed", startedAt = System.currentTimeMillis() - 60000))
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { BeaconTheme { CallEndNotice(state) } }
            compose.runOnIdle { state = state.copy(active = false, state = "ending", endedAt = System.currentTimeMillis(),
                failureReason = "Gemini didn't accept the API key.", toolReceipts = listOf(receipt)) }
            compose.mainClock.advanceTimeBy(96)
            compose.onNodeWithTag("beacon-call-ended").assertDoesNotExist()
            compose.onNodeWithTag("beacon-call-receipt-card").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun endedReceiptChipsHidePendingWorkAndShowUnconfirmedOutcomes() {
        val running = CallToolReceipt("r1", "mcp__notes__search", "running")
        val unconfirmed = CallToolReceipt("r2", "mcp__notes__search", "submission_unconfirmed")
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) { CallReceiptChips(listOf(running, unconfirmed)) } }
        }
        compose.onAllNodesWithText("Search · Notes", substring = true).assertCountEquals(0)
        compose.onNodeWithText("What I did").assertIsDisplayed()
        compose.onNodeWithText("Not confirmed").assertIsDisplayed()
    }

    @Test fun aRenamedCallerUsesOnlyItsOwnAccountsCachedProfileTitle() = runBlocking {
        val app = compose.activity.application as BeaconApplication
        val first = Scope("https://calls.invalid", "fixture-one", "study", nativeProvider = "synthetic")
        val other = first.copy(owner = "fixture-two")
        val cache = ScreenCache({ app.cache.read(it, "screens") }, { scope, value -> app.cache.write(scope, "screens", value) },
            { app.cache.delete(it, "screens") }, jobs = this)
        try {
            cache.open(first)
            cache.set(first, "navigation-profiles", json("profiles" to JSONArray().put(json("name" to "study", "display_name" to "Vega"))))
            cache.flush(first)
            assertEquals("Vega", callerDisplayName(app, first))
            check(callerDisplayName(app, other) != "Vega")
        } finally { cache.clear(first) }
    }

}
