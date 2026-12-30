package dev.hermes.android.agentphone

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Scope
import dev.hermes.android.data.AgentPhoneAnswer
import dev.hermes.android.data.AgentPhoneEndpoint
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The real AgentApprovalActivity on a test emulator, against a fake of the approvals routes (approvals-v1 §6): its window is secure
 * before any content and a screenshot of it is black; each kind asks and sends its answer; a code is sent once; an answer that comes
 * back expired or settled says so; a second tap never answers the next question. Synthetic records only (example.com, no real card).
 */
class AgentApprovalDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private var account = 0
    private fun id(n: Int) = n.toString(16).padStart(32, '0')

    /** The plugin's two routes: the open records, and one scripted answer per decision; every call is kept. */
    private class Fake : AgentPhoneEndpoint {
        val open = CopyOnWriteArrayList<JSONObject>()
        val decisions = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        /** When the decision reached the fake (before the product closes the dialog): the clock a close is measured from. */
        @Volatile var decidedAt = 0L
        @Volatile var answer: (String) -> AgentPhoneAnswer = { AgentPhoneAnswer(200, JSONObject().put("approved", true)) }
        override suspend fun call(method: String, route: String, body: JSONObject?, timeoutMillis: Long): AgentPhoneAnswer {
            if (method == "GET") return AgentPhoneAnswer(200, JSONObject().put("approvals", JSONArray(open.toList())))
            val record = route.removePrefix("/approvals/").removeSuffix("/decision")
            decisions += record to JSONObject(body.toString())
            decidedAt = System.currentTimeMillis()
            val reply = answer(record)
            if (reply.ok) open.removeAll { it.getString("id") == record }
            return reply
        }
        fun add(id: String, kind: String, vararg fields: Pair<String, Any>) {
            open += JSONObject().put("id", id).put("kind", kind).put("expires_in_seconds", 110).apply { fields.forEach { (k, v) -> put(k, v) } }
        }
    }

    private fun open(fake: Fake, scope: Scope? = null): ActivityScenario<AgentApprovalActivity> {
        account += 1
        AgentApprovals.testLink = ApprovalLink("device-test-${System.nanoTime()}-$account", fake, scope)
        return ActivityScenario.launch(AgentApprovalActivity.intent(app, null, null))
    }

    @After fun clear() {
        AgentApprovals.testLink = null
        PaymentUnlock.testPrompt = null
        PaymentUnlock.testSecure = null
        PaymentConfirmStore.setEnabled(app, false)
    }

    private fun waitFor(tag: String) = compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    /** A new card takes no answer for a moment (APPROVAL_GUARD_MS), counted from its first drawn frame, and its buttons wake with the next 250 ms tick: wait for both before a deliberate tap. */
    private fun settle() { compose.waitForIdle(); Thread.sleep(APPROVAL_GUARD_MS + 400); compose.waitForIdle() }

    @Test fun theWindowIsSecureBeforeAnyContentAndAScreenshotOfItIsBlack() {
        var flagsAtCreate = -1
        var childrenAtCreate = -1
        val created = CountDownLatch(1)
        val watch = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity !is AgentApprovalActivity) return
                flagsAtCreate = activity.window.attributes.flags
                childrenAtCreate = activity.findViewById<ViewGroup>(android.R.id.content)?.childCount ?: 0
                created.countDown()
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(watch)
        val fake = Fake().apply { add(id(1), "agent_phone_action", "risk" to "payment", "app" to "Kanto Foods", "label" to "Place order", "amount" to "£12.40") }
        try {
            open(fake).use { scenario ->
                assertTrue(created.await(10, TimeUnit.SECONDS))
                assertTrue("FLAG_SECURE before content", flagsAtCreate and WindowManager.LayoutParams.FLAG_SECURE != 0)
                assertEquals("no content yet when the flag was checked", 0, childrenAtCreate)
                waitFor("agent-approval-amount")
                scenario.onActivity { assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) }
                // Android leaves a secure window out of every screenshot: where the card is, the capture is black.
                InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 3_000)
                val shot = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
                val samples = listOf(shot.width / 2 to shot.height * 3 / 4, shot.width / 2 to shot.height / 2, shot.width / 4 to shot.height * 7 / 8)
                for ((x, y) in samples) {
                    val pixel = shot.getPixel(x, y)
                    assertTrue("pixel $x,$y is black", Color.red(pixel) < 8 && Color.green(pixel) < 8 && Color.blue(pixel) < 8)
                }
                shot.recycle()
            }
        } finally {
            app.unregisterActivityLifecycleCallbacks(watch)
        }
    }

    @Test fun allowSendsYesForExactlyThatRecordAndTheDialogClosesWhenNoneIsLeft() {
        val fake = Fake().apply { add(id(2), "agent_phone_action", "risk" to "send", "app" to "Messages", "label" to "Send", "purpose" to "reply to the shop") }
        open(fake).use { scenario ->
            waitFor("agent-approval-yes")
            settle()
            compose.onNodeWithTag("agent-approval-yes").performClick()
            compose.waitUntil(10_000) { fake.decisions.isNotEmpty() }
            assertEquals(id(2) to "{\"approved\":true}", fake.decisions.single().let { it.first to it.second.toString() })
            compose.waitUntil(10_000) { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
        }
    }

    @Test fun denySendsNoAndAPaymentSaysNothingWasPaid() {
        val fake = Fake().apply { add(id(3), "agent_phone_action", "risk" to "payment", "app" to "Kanto Foods", "label" to "Place order", "amount" to "£12.40") }
        open(fake).use {
            waitFor("agent-approval-no")
            settle()
            compose.onNodeWithTag("agent-approval-no").performClick()
            waitFor("agent-approval-answered")
            assertEquals("{\"approved\":false}", fake.decisions.single().second.toString())
        }
    }

    @Test fun aCodeIsSentOnceAndTheFieldIsEmptyAfter() {
        val fake = Fake().apply {
            add(id(4), "vault_code", "app" to "Amazon", "label" to "Amazon", "line" to "Enter the code for Amazon.")
            answer = { AgentPhoneAnswer(400, JSONObject().put("detail", "Invalid decision")) }
        }
        open(fake).use {
            waitFor("agent-approval-code")
            settle()
            compose.onNodeWithTag("agent-approval-yes").assertIsNotEnabled()
            compose.onNodeWithTag("agent-approval-code").performTextInput("48 29 13")
            // With the keyboard up the whole card stays on screen above it: its heading is not pushed off the top.
            compose.waitForIdle()
            val title = compose.onNodeWithTag("agent-approval-title").getUnclippedBoundsInRoot()
            assertTrue("the heading stays on screen with the keyboard up (top ${title.top})", title.top >= 0.dp)
            compose.onNodeWithTag("agent-approval-yes").performClick()
            compose.waitUntil(10_000) { fake.decisions.isNotEmpty() }
            assertEquals("482913", fake.decisions.single().second.getString("code"))
            // Refused: the card says so, and the code typed is gone (never shown again); Enter waits for a new one.
            waitFor("agent-approval-line")
            compose.onNodeWithTag("agent-approval-yes").assertIsNotEnabled()
            assertTrue(compose.onAllNodesWithTag("agent-approval-code").fetchSemanticsNodes().single().config
                .getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text.isNullOrEmpty())
        }
    }

    @Test fun anAnswerThatCameTooLateOrWasGivenElsewhereSaysSoAndCloses() {
        for ((detail, line) in listOf("expired" to decisionLine(DecisionResult.Ended, code = false)!!, "settled" to "Answered on another device.")) {
            val fake = Fake().apply {
                add(id(5), "vault_save", "label" to "Amazon", "identifier" to "k${'@'}example.com", "line" to "Save the new Amazon login?")
                answer = { AgentPhoneAnswer(409, JSONObject().put("detail", detail)) }
            }
            open(fake).use { scenario ->
                waitFor("agent-approval-yes")
                settle()
                compose.onNodeWithTag("agent-approval-yes").performClick()
                waitFor("agent-approval-close")
                assertTrue(compose.onAllNodesWithTag("agent-approval-line").fetchSemanticsNodes().single().config
                    .getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.joinToString { it.text }.contains(line))
                compose.onNodeWithTag("agent-approval-close").performClick()
                compose.waitUntil(10_000) { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            }
        }
    }

    /** Q2 R3-F11: the first card ended ("This request ended. Nothing was done.") and the next request waited behind it until it expired. */
    @Test fun anEndedCardStepsAsideAtOnceForTheNextQuestion() {
        val fake = Fake().apply {
            add(id(9), "agent_phone_action", "risk" to "unlabeled", "app" to "Chrome", "purpose" to "Focus the search box")
            open.last().put("expires_in_seconds", 2)
            add(id(10), "agent_phone_action", "risk" to "unlabeled", "app" to "Chrome", "purpose" to "Scroll down to the results")
        }
        open(fake).use {
            waitFor("agent-approval-purpose")
            fun purpose() = compose.onAllNodesWithTag("agent-approval-purpose").fetchSemanticsNodes().joinToString { node ->
                node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.joinToString { it.text } }
            assertTrue(purpose().contains("Focus the search box"))
            // No Close tapped: once the first has ended, the next question is on screen and the first left no card behind.
            compose.waitUntil(10_000) { purpose().contains("Scroll down to the results") }
            assertTrue(compose.onAllNodesWithTag("agent-approval-close").fetchSemanticsNodes().isEmpty())
            assertTrue(fake.decisions.isEmpty())
        }
    }

    @Test fun anExpiredRetryablePaymentStepsAsideForTheNextQuestion() {
        val fake = Fake().apply {
            add(id(21), "agent_phone_action", "risk" to "payment", "label" to "Place order", "amount" to "£12.40")
            open.last().put("expires_in_seconds", 4)
            add(id(22), "agent_phone_action", "risk" to "payment", "label" to "Place order", "amount" to "£99.00")
            answer = { AgentPhoneAnswer(503, JSONObject()) }
        }
        open(fake).use {
            waitFor("agent-approval-yes")
            settle()
            compose.onNodeWithTag("agent-approval-yes").performClick()
            waitFor("agent-approval-line")
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("agent-approval-amount").fetchSemanticsNodes().any { node ->
                    node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.any { it.text.contains("99.00") }
                }
            }
            assertEquals(listOf(id(21)), fake.decisions.map { it.first })
        }
    }

    /** The same thumb lands again and again: no tap inside the next card's guard answers it, and one after the guard does. Timed from that card's own first frame, so a slow phone changes nothing. */
    @Test fun aSecondTapNeverAnswersTheNextQuestion() {
        val fake = Fake().apply {
            add(id(6), "agent_phone_action", "risk" to "payment", "app" to "Kanto Foods", "label" to "Place order", "amount" to "£12.40")
            add(id(7), "agent_phone_action", "risk" to "payment", "app" to "Kanto Foods", "label" to "Place order", "amount" to "£99.00")
        }
        open(fake).use { scenario ->
            waitFor("agent-approval-count")
            settle()
            val yes = compose.onNodeWithTag("agent-approval-yes").fetchSemanticsNode().boundsInWindow.center
            compose.onNodeWithTag("agent-approval-yes").performClick()
            compose.waitUntil(10_000) { fake.decisions.size == 1 }
            var shown = 0L
            var inside = 0
            val end = SystemClock.elapsedRealtime() + 20_000
            while (fake.decisions.size == 1 && SystemClock.elapsedRealtime() < end) {
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[ApprovalDialogModel::class.java]
                    fun read(name: String) = ApprovalDialogModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(model)
                    if ((read("current") as AgentApproval?)?.id == id(7)) shown = maxOf(read("shownAt") as Long, read("shownFrameAt") as Long)
                    val at = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) MotionEvent.obtain(at, at, action, yes.x, yes.y, 0).let { activity.dispatchTouchEvent(it); it.recycle() }
                    if (shown > 0 && SystemClock.elapsedRealtime() - shown < APPROVAL_GUARD_MS) inside++
                }
                compose.mainClock.advanceTimeByFrame() // The next card draws only on this clock.
                Thread.sleep(40)
            }
            assertEquals("the tap after the guard answers", listOf(id(6), id(7)), fake.decisions.map { it.first })
            assertTrue("a tap landed inside the guard", inside > 0)
            val answered = SystemClock.elapsedRealtime() - (System.currentTimeMillis() - fake.decidedAt)
            assertTrue("answered ${answered - shown} ms after it came up", answered - shown >= APPROVAL_GUARD_MS)
        }
    }

    @Test fun openThePhoneAnswersYesAndTheDialogClosesAtOnce() {
        val fake = Fake().apply { add(id(9), "needs_you", "app" to "Amazon", "line" to "The Amazon login didn't work.") }
        // The dialog leaves the screen when the setup view takes it over. Its destroy is scheduled behind that view's first
        // frame (event log: paused 1 ms after the launch request, destroyed ~1 s later on a cold install), so the owner-visible
        // close is the pause; the destroy still has to come.
        val leftAt = java.util.concurrent.atomic.AtomicLong(0)
        val watch = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) { if (activity is AgentApprovalActivity) leftAt.compareAndSet(0, System.currentTimeMillis()) }
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(watch)
        try {
            open(fake).use { scenario ->
                waitFor("agent-approval-yes")
                settle()
                compose.onNodeWithTag("agent-approval-yes").performClick()
                compose.waitUntil(10_000) { fake.decisions.isNotEmpty() }
                assertEquals(id(9) to true, fake.decisions.single().let { it.first to it.second.getBoolean("approved") })
                compose.waitUntil(10_000) { leftAt.get() != 0L }
                val shown = leftAt.get() - fake.decidedAt
                assertTrue("closed at once (left the screen $shown ms after the answer)", shown < answeredShowMillis(CardPhase.Answered("", true)))
                compose.waitUntil(10_000) { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
            }
        } finally {
            app.unregisterActivityLifecycleCallbacks(watch)
        }
    }

    @Test fun aNeedsYouNoticeCanBeDismissed() {
        val fake = Fake().apply { add(id(8), "needs_you", "app" to "Amazon", "line" to "The Amazon login didn't work.") }
        open(fake).use {
            waitFor("agent-approval-no")
            settle()
            compose.onNodeWithTag("agent-approval-no").performClick()
            compose.waitUntil(10_000) { fake.decisions.isNotEmpty() }
            assertEquals(id(8) to false, fake.decisions.single().let { it.first to it.second.getBoolean("approved") })
            assertFalse(fake.decisions.single().second.has("code"))
        }
    }

    // Row 272: with the local switch on, a payment yes asks the phone's own unlock and reaches Hermes only after it succeeds.
    private fun paymentFake(n: Int) = Fake().apply {
        add(id(n), "agent_phone_action", "risk" to "payment", "app" to "Kanto Foods", "label" to "Place order", "amount" to "£9.99")
    }

    /** 247: Look on a Pay card opens the phone to watch, never to steer, and the card behind it keeps counting. */
    @Test fun lookOnAPayCardOpensTheWatchViewAndTheCardKeepsCounting() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val fake = paymentFake(23)
        val scope = Scope("https://look.example.com", "synthetic-owner", "default", nativeProvider = "fixture")
        val monitor = instrumentation.addMonitor(AgentPhoneActivity::class.java.name, null, false)
        try {
            open(fake, scope).use { card ->
                waitFor("agent-approval-look")
                settle()
                fun drawn() = compose.onAllNodesWithTag("agent-approval-time").fetchSemanticsNodes().single()
                    .config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current
                lateinit var model: ApprovalDialogModel
                card.onActivity { model = ViewModelProvider(it)[ApprovalDialogModel::class.java] }
                val before = drawn()
                compose.onNodeWithTag("agent-approval-look").performClick()
                val view = requireNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 10_000)) { "Look opened no phone view" }
                assertFalse("Look only watches", view.intent.getBooleanExtra(AgentPhoneActivity.EXTRA_CONTROL, false))
                assertEquals("the card's own profile", scope.profile, view.intent.getStringExtra(AgentPhoneActivity.EXTRA_PROFILE))
                waitFor("agent-phone-view")
                compose.waitUntil(10_000) { card.state == androidx.lifecycle.Lifecycle.State.CREATED }
                val left = model.ui.value.card!!.leftSeconds!!
                // Drawn again it would be right either way, so the count is read while the view covers the card.
                val until = android.os.SystemClock.elapsedRealtime() + 8_000
                while (model.ui.value.card!!.leftSeconds!! > left - 3 && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(100)
                assertTrue("the card stopped counting at $left s behind the phone view", model.ui.value.card!!.leftSeconds!! <= left - 3)
                instrumentation.runOnMainSync { view.finish() }
                compose.waitUntil(10_000) { card.state == androidx.lifecycle.Lifecycle.State.RESUMED }
                compose.waitUntil(10_000) { drawn() < before }
                assertTrue("the question is still open", compose.onAllNodesWithTag("agent-approval-yes").fetchSemanticsNodes().isNotEmpty())
                assertTrue("looking answers nothing", fake.decisions.isEmpty())
            }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun aPaymentYesWithTheSwitchOnWaitsForTheUnlockThenSends() {
        val fake = paymentFake(20)
        PaymentConfirmStore.setEnabled(app, true)
        PaymentUnlock.testSecure = true
        var prompts = 0
        PaymentUnlock.testPrompt = { _, done -> prompts++; assertTrue("nothing sent before the unlock", fake.decisions.isEmpty()); done(true) }
        open(fake).use {
            waitFor("agent-approval-yes")
            settle()
            compose.onNodeWithTag("agent-approval-yes").performClick()
            compose.waitUntil(10_000) { fake.decisions.isNotEmpty() }
            assertEquals(1, prompts)
            assertEquals(id(20) to "{\"approved\":true}", fake.decisions.single().let { it.first to it.second.toString() })
        }
    }

    @Test fun cancellingTheUnlockSendsNoPaymentYesAndKeepsTheCard() {
        val fake = paymentFake(21)
        PaymentConfirmStore.setEnabled(app, true)
        PaymentUnlock.testSecure = true
        var prompts = 0
        PaymentUnlock.testPrompt = { _, done -> prompts++; done(false) }
        open(fake).use {
            waitFor("agent-approval-yes")
            settle()
            compose.onNodeWithTag("agent-approval-yes").performClick()
            compose.waitUntil(10_000) { prompts == 1 }
            Thread.sleep(300)
            assertTrue("cancelled unlock sends nothing", fake.decisions.isEmpty())
            assertTrue(compose.onAllNodesWithTag("agent-approval-yes").fetchSemanticsNodes().isNotEmpty())
        }
    }

    @Test fun aPaymentYesWithoutASecureLockStaysUnsentAndSaysSoInline() {
        val fake = paymentFake(22)
        PaymentConfirmStore.setEnabled(app, true)
        PaymentUnlock.testSecure = false
        var prompts = 0
        PaymentUnlock.testPrompt = { _, done -> prompts++; done(true) }
        open(fake).use {
            waitFor("agent-approval-yes")
            settle()
            compose.onNodeWithTag("agent-approval-yes").performClick()
            waitFor("agent-approval-line")
            val line = compose.onAllNodesWithTag("agent-approval-line").fetchSemanticsNodes().single().config
                .getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.joinToString { it.text }
            assertTrue(line, line.contains(PAYMENT_NO_SECURE_LOCK))
            assertEquals(0, prompts)
            assertTrue(fake.decisions.isEmpty())
        }
    }

    @Test fun aPaymentDenyWithTheSwitchOnSendsWithoutAskingForTheUnlock() {
        val fake = paymentFake(23)
        PaymentConfirmStore.setEnabled(app, true)
        PaymentUnlock.testSecure = true
        var prompts = 0
        PaymentUnlock.testPrompt = { _, _ -> prompts++ }
        open(fake).use {
            waitFor("agent-approval-no")
            settle()
            compose.onNodeWithTag("agent-approval-no").performClick()
            compose.waitUntil(10_000) { fake.decisions.isNotEmpty() }
            assertEquals("{\"approved\":false}", fake.decisions.single().second.toString())
            assertEquals(0, prompts)
        }
    }
}
