package dev.hermes.android.phone

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.hermes.android.PromptGuard
import dev.hermes.android.core.Scope
import dev.hermes.android.ui.HermesPhoneApproval
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.voice.callCardAnsweredAt
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** A phone that can only be asked for a call and never places one: whatever is allowed here fails instead of dialling. */
internal object CallAskedNeverPlacedTools : PhoneToolPort {
    override val names = setOf("phone_call")
    override fun isWrite(name: String) = true
    override fun enabled() = setOf("phone_call")
    override fun hermesAccess() = true
    override fun askBeforeReads() = false
    override fun needsApproval(name: String) = true
    override fun launchesApp(name: String) = true
    override fun countdownSeconds(name: String, savedContact: Boolean) = 0
    override suspend fun prepare(name: String, args: JSONObject): PhonePrepared = error("Not used")
    override suspend fun run(name: String, args: JSONObject, decision: PhoneDecision?): JSONObject = error("No call should run")
    override suspend fun runPrepared(prepared: PhonePrepared, decision: PhoneDecision?): JSONObject = error("No call should run")
    override fun record(name: String, line: PhoneLine, outcome: String) = Unit
    override fun plainLine(name: String) = PhoneLine("Call")
}

/** Tapping Allow on the Hermes card must still reach Hermes after the card leaves the screen. */
class HermesPhoneAllowOutlivesCardDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun allowTappedOnTheCardReachesHermesAfterTheCardLeaves() {
        compose.mainClock.autoAdvance = false
        val asked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val decisions = CopyOnWriteArrayList<Boolean>()
        val results = AtomicInteger()
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) {
                asked.complete(Unit)
                release.await()
                decisions += approved
                throw PhoneRequestGone(false)
            }
            override suspend fun result(id: String, result: JSONObject) { results.incrementAndGet() }
            override suspend fun state(state: JSONObject) = Unit
        }
        val elapsed = { 100_000L }
        val engine = HermesPhoneEngine(CallAskedNeverPlacedTools, link, HandledRequests(mutableMapOf(), { true }, elapsed), elapsed, { true })
        val owner = Scope("https://example.com", "owner", "live")
        val request = HermesPhoneRequest("6".repeat(32), "phone_call", JSONObject().put("number", "+12025550101"), 160_000L)
        val card = PhoneCard(listOf(PhoneLine("Call a saved contact")), target = "+12025550101", savedContact = true)
        val held = HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card), countdown = 0, askedAt = 100_000L)
        val shown = HermesPhoneCard(owner, held, engine)
        val present = mutableStateOf(true)

        compose.setContent {
            NativeLocalization("en") {
                MaterialTheme(colorScheme = darkColorScheme()) { if (present.value) HermesPhoneApproval(shown, elapsed) }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("phone-request-allow").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.waitUntil(10_000) { asked.isCompleted }

        compose.runOnIdle { present.value = false }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        release.complete(Unit)
        val until = SystemClock.elapsedRealtime() + 5_000
        while (decisions.isEmpty() && SystemClock.elapsedRealtime() < until) {
            compose.waitForIdle()
            Thread.sleep(50)
        }
        assertEquals("ALLOW_OUTLIVES_CARD asked=${asked.isCompleted} decisions=$decisions results=${results.get()}", listOf(true), decisions)
        assertEquals("the Hermes claim is the only send; no call runs", 0, results.get())
    }

    /** Two requests wait. The first card answers at once; the second takes its place under the finger, and a second tap 0.3 s later does not allow it unread. */
    @Test fun aSecondTapDoesNotAllowTheNextRequestUnread() = secondTapWaits("phone-request-allow", countdown = 0)

    /** The same with two calls that count down: Call now, twice. The clock stands still, so no countdown ends by itself. */
    @Test fun callNowTwiceDoesNotPlaceTheNextCallUnread() = secondTapWaits("phone-countdown-now", countdown = 3)

    private fun secondTapWaits(yes: String, countdown: Int) {
        val decisions = CopyOnWriteArrayList<String>()
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) { decisions += id.take(1); throw PhoneRequestGone(false) }
            override suspend fun result(id: String, result: JSONObject) = Unit
            override suspend fun state(state: JSONObject) = Unit
        }
        val elapsed = { 100_000L }
        val engine = HermesPhoneEngine(CallAskedNeverPlacedTools, link, HandledRequests(mutableMapOf(), { true }, elapsed), elapsed, { true })
        fun card(digit: String): HermesPhoneCard {
            val request = HermesPhoneRequest(digit.repeat(32), "phone_call", JSONObject().put("number", "+12025550101"), 160_000L)
            val card = PhoneCard(listOf(PhoneLine("Call a saved contact")), target = "+12025550101", savedContact = true)
            return HermesPhoneCard(Scope("https://example.com", "owner", "live"), HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card), countdown = countdown, askedAt = 100_000L), engine)
        }
        val shown = mutableStateOf(card("6"))
        val next = card("7")
        val window = PromptGuard.windowMs
        try {
            // Longer than the app's 0.7 s, so a slow phone cannot let it run out between the two taps.
            PromptGuard.windowMs = 4_000L
            callCardAnsweredAt = 0L
            compose.setContent {
                NativeLocalization("en") { MaterialTheme(colorScheme = darkColorScheme()) { HermesPhoneApproval(shown.value, elapsed) } }
            }
            compose.onNodeWithTag(yes).performClick()
            compose.waitUntil(3_000) { decisions.isNotEmpty() }
            compose.runOnIdle { shown.value = next }
            compose.waitForIdle()
            Thread.sleep(300)
            compose.onNodeWithTag(yes).performClick()
            compose.waitForIdle()
            Thread.sleep(500)
            assertEquals("the second request still waits", listOf("6"), decisions.toList())
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(yes) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(yes).performClick()
            compose.waitUntil(5_000) { decisions.toList() == listOf("6", "7") }
        } finally { PromptGuard.windowMs = window; callCardAnsweredAt = 0L }
    }
}
