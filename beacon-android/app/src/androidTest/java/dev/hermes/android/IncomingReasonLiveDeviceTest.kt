package dev.hermes.android

import android.app.KeyguardManager
import android.app.NotificationManager
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.app.UiAutomation
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.core.*
import dev.hermes.android.data.NativePairing
import dev.hermes.android.data.authorizesPushSource
import dev.hermes.android.push.*
import dev.hermes.android.voice.DemoCallSignIn
import dev.hermes.android.voice.IncomingCallDrawn
import dev.hermes.android.voice.RelayCallback
import dev.hermes.android.voice.declineIncoming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Lane fixes stage 1, item 31 live on the demo Hermes: the full-screen incoming call reads the ringing call's reason the way every
 * other push read does (sign in, prove the client is the binding's account, then the owner's own call list) and shows it.
 *
 * The demo's plugin outbox holds the ring, as the Beacon call tool writes it, and the phone fetches that page over the authenticated
 * route Hermes serves; the app's own push path then rings. Nothing here fakes the reason: the text asserted on screen is the text
 * `/api/plugins/beacon/mobile/calls` gives for the event, read by the dialer's own code.
 *
 * Opt-in: `device-test.py --isolated --arg beaconLiveService=1 --arg demoCallReason=<reason>` with the demo sign-in staged
 * ([DemoCallSignIn], `demo-fixture.py prepare`) and `.unlazy/s1/stage-demo-call.py` holding a ring for that reason.
 */
class IncomingReasonLiveDeviceTest {
    /** The window this run's call rings for: the 15 s wake wait, the 12 s held read and the decline all fit (RingWindowSeamTest pins the product's 20 s). */
    private val ringWindowMillis = 120_000L

    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<BeaconActivity>()

    private val app get() = rule.activity.application as BeaconApplication
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val automation: UiAutomation get() = instrumentation.uiAutomation
    private fun shell(cmd: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(cmd)).bufferedReader().use { it.readText() }
    private fun record(key: String, value: String) = instrumentation.sendStatus(2, Bundle().apply { putString(key, value.take(180)) })

    /**
     * The line the ring drew. This emulator cannot be read: UiAutomation answers with the status bar and the shade and never the
     * app's window, and the dialer's window is not on the Compose rule's root registry either. So the ring records the text it hands
     * its call view ([dev.hermes.android.voice.IncomingCallDrawn]), and this asserts that line for this ring. The full-screen check
     * above is what proves that window is the one in front.
     */
    private fun drawnReason() = dev.hermes.android.voice.IncomingCallDrawn.reasonLine

    private fun topActivity() = shell("dumpsys activity activities").lineSequence().firstOrNull { "topResumedActivity=" in it }.orEmpty().trim()

    /** The display the ring reads on: the dialer's read waits for it, and a ringing phone turns it on. */
    private fun displayOn(): Boolean = app.getSystemService(android.os.PowerManager::class.java).isInteractive

    /**
     * Every thread in this app's own code, plus any thread blocked outright. A read that neither returns nor times out is a blocking
     * step cancellation cannot reach, and this names it. Bounded, because it lands in the failure the evidence log keeps.
     */
    private fun ringThreadDump(): String = Thread.getAllStackTraces().entries
        .mapNotNull { (thread, stack) ->
            if (thread.state != Thread.State.BLOCKED && !stack.take(20).any { it.className.startsWith("dev.hermes") }) return@mapNotNull null
            "\"${thread.name}\" ${thread.state}\n" + stack.take(20).joinToString("\n") { "    at $it" }
        }
        .joinToString("\n")
        .take(2_400)

    private suspend fun await(what: String, timeoutMs: Long, condition: suspend () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(120)
        }
        throw AssertionError("$what did not arrive in $timeoutMs ms (in front: ${topActivity()})")
    }

    private suspend fun callRow(reader: dev.hermes.android.data.BeaconClient, profile: String, event: String): JSONObject? =
        reader.get("/api/plugins/beacon/mobile/calls", mapOf("profile" to profile, "limit" to "10")).rows("calls").firstOrNull { it.string("id") == event }

    /**
     * The phone's outbox is paged 100 events at a time from the cursor it keeps, so `after=0` answers with the oldest page and a
     * ring staged a minute ago is far past it. Walk the pages as the service does until the cursor stops moving.
     */
    private suspend fun outboxEvent(reader: dev.hermes.android.data.BeaconClient, profile: String, event: String,
                                    seen: MutableList<String>): JSONObject? {
        var after = 0L
        repeat(200) {
            val page = keepConnectedEvents(reader, profile, listOf(profile), after, 0)
            page.events.forEach { seen += it.string("event_id") }
            page.events.firstOrNull { it.string("event_id") == event && it.string("kind") == "incoming_call" }?.let { return it }
            if (page.nextCursor <= after) return null
            after = page.nextCursor
        }
        return null
    }

    @Test(timeout = 600_000) fun aDemoCallWithAReasonRingsFullScreenAndShowsIt() = runBlocking<Unit> {
        val reason = InstrumentationRegistry.getArguments().getString("demoCallReason").orEmpty()
        assumeTrue("Opt-in: --arg beaconLiveService=1 with the demo sign-in staged and a staged ring",
            InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged && reason.isNotBlank())
        val manager = app.getSystemService(NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 34) check(manager.canUseFullScreenIntent()) { "Full-screen call permission is off" }
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        automation
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
        await("an unlocked screen", 15_000) { !keyguard.isKeyguardLocked }

        lateinit var vm: BeaconViewModel
        rule.runOnIdle { vm = ViewModelProvider(rule.activity)[BeaconViewModel::class.java] }
        withTimeout(120_000) { while (!(vm.ui.value.connected && vm.client != null && !vm.ui.value.restoringSession)) delay(200) }
        val login = requireNotNull(vm.client).auth
        val scope = Scope(login.origin, login.owner, login.profile, nativeProvider = login.nativeProvider)
        record("demo_scope", "origin=${scope.origin} owner=${scope.owner} profile=${scope.profile} provider=${scope.nativeProvider}")
        // A ring the owner's Keep connected delivers is a Relay invite, and it rings for RelayCallback.RING_WINDOW_MS (20 s) from its
        // arrival: Root's runs lost the dialer inside the 15 s wait after the ring's window came up, because those steps plus the 12 s
        // held read outlast it. The debug-only seam gives this run's call the time the test's own steps take; the product's 20 s is
        // untouched and pinned by RingWindowSeamTest, and the seam is put back in the finally.
        RelayCallback.ringWindowForTest(ringWindowMillis)
        // Keep connected is this phone's own outbox read; the isolated fixture set it aside, so turn it on as the owner would.
        withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(true) }
        withTimeout(30_000) { while (!KeepConnectedService.isEnabledFor(app, scope)) delay(200) }

        val reader = requireNotNull(vm.client).detached()
        var source = ""
        var event = ""
        try {
            // A ring goes to the Beacon chat, and Hermes drops a call whose chat it cannot verify, so open it as the owner would:
            // the app registers the chat it opens with the plugin (`PUT /api/plugins/beacon/mobile/assistant-conversation`).
            withContext(Dispatchers.Main.immediate) { vm.tab("Beacon") }
            withTimeout(90_000) { while (vm.ui.value.tab != "Beacon" || vm.chat.value.sessionId.isBlank()) delay(200) }
            record("beacon_chat", "session=${vm.chat.value.sessionId.take(12)}")

            // The staged ring, read exactly as the dialer reads it: the owner's own call list carries the reason for the event.
            var row: JSONObject? = null
            withTimeout(240_000) {
                while (row == null) {
                    row = reader.get("/api/plugins/beacon/mobile/calls", mapOf("profile" to scope.profile, "limit" to "10")).rows("calls")
                        .firstOrNull { it.string("direction") == "incoming" && it.string("state") == "active" && it.string("reason") == reason }
                    if (row == null) delay(2000)
                }
            }
            event = row!!.string("id")
            val seen = mutableListOf<String>()
            val notice = requireNotNull(outboxEvent(reader, scope.profile, event, seen)) {
                "the demo outbox does not hold $event after paging to the end; it holds ${seen.takeLast(40)}"
            }
            source = notice.string("source_ref")
            record("demo_ring", "event=$event source=${source.take(8)} reason=${row!!.string("reason")}")
            assertTrue("the demo source is bound to this phone", app.push.bindKeepConnectedSource(scope.copy(session = ""), source))
            // The checks the dialer's reason read makes, recorded one by one, so a refusal names the check that refused instead of
            // being read as a cause. clientFor admits a keep-connected source — it carries no device_id, and pushDeviceAuthorized
            // passes a blank one — unless this phone was removed for the account or the binding holds another phone's id.
            val bound = requireNotNull(app.push.binding(source)) { "the demo source has no binding" }
            val registeredDevice = bound.string("device_id")
            val thisDevice = NativePairing.deviceId(app, scope).orEmpty()

            record("ring_checks", "account=${nativePushBindingAuthorized(bound, app.auth.read(scope.origin))} " +
                "registeredDevice='${registeredDevice.take(10)}' thisDevice='${thisDevice.take(10)}'")
            val ringClient = app.push.clientFor(bound)
            try {
                val started = SystemClock.elapsedRealtime()
                runCatching {
                    ringClient.bootstrap()
                    record("ring_client", "sameAccount=${ringClient.scope.sameAccount(scope)} equal=${ringClient.scope == scope} " +
                        "authorized=${app.auth.read(scope.origin).authorizesPushSource(scope)} bootstrapMs=${SystemClock.elapsedRealtime() - started}")
                    val history = ringClient.get("/api/plugins/beacon/mobile/calls", mapOf("profile" to ringClient.auth.profile, "limit" to "10"))
                    val read = incomingReasonFromHistory(history, event)
                    record("ring_get", "ms=${SystemClock.elapsedRealtime() - started} reason='$read'")
                    // The dialer's read, on the dialer's own client: if this is empty the ring had nothing to show, and the
                    // full-screen assertion below would be blaming the window for a read that never came.
                    assertEquals("the ring's reason reads from the phone's own account client", reason, read)
                }.onFailure { record("ring_get", "ms=${SystemClock.elapsedRealtime() - started} ${it::class.java.simpleName}: ${it.message?.take(90)}") }
            } finally { ringClient.closeNative() }
            // Root review's order: the same ring with the phone unlocked first, then locked. Android starts a full-screen intent
            // only while the display is off or the keyguard is up, so both phases put the display to sleep before the ring — the
            // unlocked one with the keyguard dismissed, the locked one with it up — and both wake it once the ring's window is in
            // front, which is the state a ringing phone is in: its full-screen intent turns the display on.
            val locked = InstrumentationRegistry.getArguments().getString("demoLocked") != "0"
            val phase = if (locked) "locked" else "unlocked"
            // Run 18: sleeping with the emulator's keyguard enabled re-arms the swipe lock, so an "unlocked" ring woke to a lock
            // screen. The keyguard is the phase's own variable: off for the unlocked one, on for the locked one; the checker puts
            // the emulator's setting back when the two runs are done.
            if (locked) {
                // Run 19: turning the keyguard on takes effect only once the display has cycled, so the cycle is part of setting
                // it — without it this phase rang with no keyguard up and failed before the ring.
                shell("locksettings set-disabled false")
                shell("input keyevent KEYCODE_WAKEUP")
                SystemClock.sleep(1_500)
                shell("input keyevent KEYCODE_SLEEP")
                await("the display off while the keyguard arms", 15_000) { !displayOn() }
                shell("input keyevent KEYCODE_WAKEUP")
            } else {
                shell("locksettings set-disabled true")
                shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
            }
            await("a $phase keyguard", 15_000) { keyguard.isKeyguardLocked == locked }
            shell("input keyevent KEYCODE_SLEEP")
            await("the display off", 15_000) { !displayOn() }
            receivePush(app, keepConnectedPushData(notice), null)
            assertNotNull("the demo ring is the live invitation", app.push.invitation(source, event))
            // Which delivery owns this ring, and how much of its window is left: Keep connected takes a ring the owner's own link
            // delivers (a Relay invite, its window capped) and this push only starts one nothing else has taken yet.
            app.push.invitation(source, event)?.let { held ->
                record("ring_window", "arrived=${held.arrivedElapsed} expires=${held.expiresAt} ringMs=${held.ringDurationMillis()} state=${held.state}")
            }

            // Full screen: Android starts the call window, not the app's chat with a card over it.
            await("the full-screen dialer", 25_000) { topActivity().contains("IncomingDialerActivity") }
            record("demo_full_screen", "$phase: ${topActivity()}")
            // Run 17: with the display off the ring's read was still in readResponseHeaders 11.9 s after it began, so nothing was
            // drawn; the ring reads once the display is on. Wake it here, as a ringing phone's full-screen intent does, and leave
            // the keyguard exactly as this phase set it.
            shell("input keyevent KEYCODE_WAKEUP")
            await("the ring over a woken screen", 15_000) {
                displayOn() && topActivity().contains("IncomingDialerActivity") && keyguard.isKeyguardLocked == locked
            }

            // The ring's own read with the window to itself, held past its 8 s budget. Held with the UI pumped: a compose rule drives
            // every window's frame clock, so a plain sleep applies none of the ring's updates and the line below would be read from the
            // opening frame — the ring drew its reason on the first run of this fix and the screen still showed nothing.
            val heldFrom = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - heldFrom < 12_000L) { rule.waitForIdle(); SystemClock.sleep(150) }
            record("ring_transport", "built=${IncomingCallDrawn.transportBuilt}")
            assertTrue("the ring's read must run on ringTransport, not on a client of its own (built=${IncomingCallDrawn.transportBuilt})",
                IncomingCallDrawn.transportBuilt > 0)
            if (drawnReason() != reason) {
                fail("the ring drew '${drawnReason()}' 12 s after its window came up ($phase, front ${topActivity()}, " +
                    "ringTransport built ${IncomingCallDrawn.transportBuilt}\n${ringThreadDump()}")
            }
            record("demo_reason", "the ring drew '${drawnReason()}' ($phase)")
            record("demo_front", topActivity())

            // The ring is the real call: Decline settles it in Hermes' own record. This calls the function the Decline control calls
            // (dialer.decline -> declineIncoming); the touch itself cannot be injected on this emulator, and is reported as such.
            declineIncoming(app, source, event)
            record("demo_decline_tap", "declineIncoming, the Decline control's own call")
            await("the demo call settled as declined", 25_000) { callRow(reader, scope.profile, event)?.string("state") == "declined" }
            assertNull("the ring is gone once declined", app.push.invitation(source, event))
            record("demo_declined", "event=$event")
        } finally {
            if (event.isNotBlank()) {
                app.push.discardInvitation(source, event)
                app.push.expireInvitation(source, event)
            }
            shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
            RelayCallback.ringWindowForTest(null)
            reader.closeNative()
        }
    }
}
