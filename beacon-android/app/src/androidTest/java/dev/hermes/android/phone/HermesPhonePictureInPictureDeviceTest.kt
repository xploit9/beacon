package dev.hermes.android.phone

import android.app.PictureInPictureParams
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.agentphone.AgentPhoneActivity
import dev.hermes.android.core.Scope
import dev.hermes.android.ui.ApprovalCardOnScreen
import dev.hermes.android.ui.HermesPhoneApproval
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.PhoneCallCountdownDialog
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.PhoneApprovalText
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A real Android picture-in-picture window, where Cancel cannot be tapped: no call counts down there and none is placed. The test asks
 * what left the phone and what the card says of itself, because Compose finds no node of a paused activity.
 */
class HermesPhonePictureInPictureDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val now = { 100_000L + compose.mainClock.currentTime }
    private val shown = mutableStateOf<HermesPhoneCard?>(null)
    private val decisions = CopyOnWriteArrayList<Pair<String, Boolean>>()

    @Before fun noLock() {
        LockLeaveStore.locked = false
        LockLeaveStore.writeChoice(app, "off")
    }

    @After fun leaveNoWindow() {
        LockLeaveStore.pipActivity = null
        noLock()
    }

    @Test fun aRunningCountdownWaitsForTheTapInTheSmallWindow() = inHost { host ->
        val card = call("1")
        show(host, card)
        compose.onNodeWithTag("phone-countdown-title").assertIsDisplayed()
        enterSmallWindow(host)
        letFiveSecondsPass()
        assertTrue("SMALL_WINDOW_DIALS a running countdown: $decisions", decisions.none { it.second })
        assertTrue("it is not refused either: $decisions", decisions.isEmpty())
        assertTrue("the request itself keeps that", card.countdownAnswered)
    }

    @Test fun aCallThatArrivesInTheSmallWindowWaitsForTheTap() = inHost { host ->
        enterSmallWindow(host)
        val card = call("2")
        show(host, card)
        letFiveSecondsPass()
        assertTrue("SMALL_WINDOW_DIALS a new call: $decisions", decisions.none { it.second })
        assertTrue("it is not refused either", decisions.isEmpty())
        assertTrue("the card is drawn, as a plain one", card.countdownAnswered && !card.countdownOnScreen())
        assertFalse("it does not count as on screen: no tap reaches it there", card.onScreen)
    }

    /** Row 497: a call he asks for in a live call. In the small window it dialled by itself, and nobody was told of the request. */
    private fun assertALiveCallsRequestWaits(askedInTheSmallWindow: Boolean) {
        val calls = app.calls
        check(!calls.state.value.active && calls.service == null) { "Never replace an active real call" }
        val before = calls.state.value
        val answers = CopyOnWriteArrayList<String>()
        val onScreen = CopyOnWriteArrayList<Boolean>()
        try {
            inHost(content = {
                val call by calls.state.collectAsState()
                call.toolApprovals.firstOrNull()?.let { approval ->
                    ApprovalCardOnScreen(approval.requestId, { _, visible -> onScreen += visible })
                    PhoneCallCountdownDialog(approval, { answers += it }, now)
                }
            }) { host ->
                if (askedInTheSmallWindow) enterSmallWindow(host)
                calls.update { it.copy(toolApprovals = listOf(CallToolApproval("r1", "p".repeat(32), "phone_call", "{}", allowCall = false,
                    phone = PhoneApprovalText("Call Mona Test", "+12025550101", "", "", countdown = 3, askedAt = now())))) }
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(100)
                if (!askedInTheSmallWindow) {
                    compose.onNodeWithTag("phone-countdown-title").assertIsDisplayed()
                    enterSmallWindow(host)
                }
                letFiveSecondsPass()
                assertEquals("SMALL_WINDOW_DIALS", emptyList<String>(), answers.toList())
                assertEquals("The call keeps the plain card", 0, calls.state.value.toolApprovals.single().phone?.countdown)
                // The clock stands still here, and the card says it has left with the next frame. On a slow PC Android's word can come after the five seconds.
                val until = SystemClock.elapsedRealtime() + 5_000
                while (onScreen.lastOrNull() == true && SystemClock.elapsedRealtime() < until) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle(); Thread.sleep(50) }
                assertFalse("The card does not count as on screen, so its notification comes: $onScreen", onScreen.lastOrNull() ?: false)
            }
        } finally { calls.update { before } }
    }

    @Test fun aLiveCallsCountdownWaitsForTheTapOnceItIsTheSmallWindow() = assertALiveCallsRequestWaits(askedInTheSmallWindow = false)
    @Test fun aCallAskedForInTheSmallWindowWaitsForTheTap() = assertALiveCallsRequestWaits(askedInTheSmallWindow = true)

    /** A saved contact with asking off: the one request that counts down. */
    private fun call(digit: String): HermesPhoneCard {
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) { decisions += id to approved }
            override suspend fun result(id: String, result: JSONObject) = Unit
            override suspend fun state(state: JSONObject) = Unit
        }
        val engine = HermesPhoneEngine(CallAskedNeverPlacedTools, link, HandledRequests(mutableMapOf(), { true }, now), now, { true })
        val request = HermesPhoneRequest(digit.repeat(32), "phone_call", JSONObject().put("contact_id", "7"), now() + 60_000)
        val card = PhoneCard(listOf(PhoneLine("Call a saved contact")), target = "+12025550101", savedContact = true)
        val held = HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card), countdown = 3, askedAt = now())
        return HermesPhoneCard(Scope("https://example.com", "owner", "live"), held, engine)
    }

    // AgentPhoneActivity declares the PiP resize as handled, so the test composition survives the real small-window transition.
    private fun inHost(content: @Composable () -> Unit = { shown.value?.let { card -> HermesPhoneApproval(card, now) } }, test: (ActivityScenario<AgentPhoneActivity>) -> Unit) {
        compose.mainClock.autoAdvance = false
        ActivityScenario.launch(AgentPhoneActivity::class.java).use { host ->
            host.onActivity {
                it.setContent {
                    NativeLocalization("en") {
                        MaterialTheme(colorScheme = darkColorScheme()) { content() }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            test(host)
        }
    }

    private fun show(host: ActivityScenario<AgentPhoneActivity>, card: HermesPhoneCard) {
        host.onActivity { shown.value = card }
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
    }

    /** Longer than the countdown, then up to two real seconds for an answer to leave the phone. */
    private fun letFiveSecondsPass() {
        compose.mainClock.advanceTimeBy(5_000)
        val until = SystemClock.elapsedRealtime() + 2_000
        while (decisions.isEmpty() && SystemClock.elapsedRealtime() < until) { compose.waitForIdle(); Thread.sleep(50) }
    }

    private fun enterSmallWindow(host: ActivityScenario<AgentPhoneActivity>) {
        var entered = false
        host.onActivity { entered = it.enterPictureInPictureMode(PictureInPictureParams.Builder().build()) }
        val until = SystemClock.elapsedRealtime() + 20_000
        while (!inSmallWindow(host) && SystemClock.elapsedRealtime() < until) { compose.waitForIdle(); Thread.sleep(100) }
        assertTrue("Android put the host in a real small window (enter returned $entered)", inSmallWindow(host))
    }

    private fun inSmallWindow(host: ActivityScenario<AgentPhoneActivity>): Boolean = runCatching {
        var pip = false
        host.onActivity { pip = it.isInPictureInPictureMode }
        pip
    }.getOrDefault(false)
}
