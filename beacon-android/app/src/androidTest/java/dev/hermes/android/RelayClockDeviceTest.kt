package dev.hermes.android

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.ServerClock
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.push.receiveKeepConnectedCall
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Hermes answers once with a `Date` header [hermesAhead] of this phone's clock, through this app's own client, which is how the app
 * learns that origin's clock in production. No test-side clock call, so an old build learns it the old way.
 */
internal fun teachHermesClock(app: BeaconApplication, auth: AuthContext, hermesAhead: Long) {
    val hermesAt = System.currentTimeMillis() / 1_000L * 1_000L + hermesAhead
    val client = KeepConnectedService.createClient(app, auth, configureHttp = { builder ->
        builder.addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200)
                .message("Hermes clock fixture")
                .header("Date", DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(hermesAt).atZone(ZoneOffset.UTC)))
                .body(json("user_id" to auth.owner, "provider" to auth.nativeProvider).toString()
                    .toResponseBody("application/json".toMediaType())).build()
        }
    })
    try { runBlocking { client.get("/api/auth/me") } } finally { client.closeNative() }
}

/**
 * Row 165 on the phone, for the Relay path: the ring Keep connected rebuilds from a Relay receipt is stamped in the seconds of the
 * Hermes that sent it, so it is read on that Hermes' clock. It takes the steps the service's own Relay handler takes (prepare the
 * local call, ring the receipt), and it feeds the receipt exactly as the plugin sent it, in Hermes' seconds. Only symbols the
 * released build also has are used, so the same probe can run against an old app APK with `device-test.py --app-apk`.
 */
@RunWith(AndroidJUnit4::class)
class RelayClockDeviceTest {
    /** Every receipt this probe rang, so the fixture can take its card down and leave the phone as it found it. */
    private val ringing = mutableListOf<Pair<String, String>>()

    @Test fun aRelayRingIsPostedOnAPhoneThreeMinutesFast() {
        fixture(1) { app, accounts, manager ->
            val account = accounts.single()
            // The probe itself: with this phone and the Hermes that stamps the ring agreeing, both builds ring. It runs first, so
            // the red below is the three minutes and not a probe that never taught a clock at all.
            ringOnce(app, account, manager, taughtAhead = 0, seconds = +60, label = "with both clocks agreeing")
            // The same receipt from a Hermes three minutes behind this phone's clock: the phone runs three minutes fast.
            ringOnce(app, account, manager, taughtAhead = -180_000, seconds = +60, label = "three minutes fast")
        }
    }

    @Test fun aRelayRingEndsAtTheHermesDeadlineOnAPhoneThreeMinutesSlow() {
        fixture(1) { app, accounts, manager ->
            val account = accounts.single()
            // A ring that reached this phone as Hermes' window was closing: eight seconds are left on Hermes' clock.
            ringOnce(app, account, manager, taughtAhead = +180_000, seconds = +8, label = "three minutes slow", window = 1L..12_000L)
        }
    }

    @Test fun aRelayRingOutlivesAColdProcessWithTheSavedOffset() {
        fixture(1) { app, accounts, manager ->
            val account = accounts.single()
            ringOnce(app, account, manager, taughtAhead = 0, seconds = +60, label = "with both clocks agreeing")
            teachHermesClock(app, account.auth, -180_000)
            // The process Android starts for a Relay receipt has learned nothing yet: only the phone's storage knows the clock.
            ServerClock.forget()
            ringAndCheck(app, account, manager, hermesSeconds(-180_000, +60), "after a cold start")
        }
    }

    @Test fun eachHermesStampsItsOwnRelayRing() {
        fixture(2) { app, accounts, manager ->
            val (first, second) = accounts
            // The second Hermes runs three minutes ahead of this phone and the first two minutes behind it. The first answers
            // last, so a phone that kept one clock for every Hermes would read this ring on the wrong one.
            teachHermesClock(app, second.auth, +180_000)
            teachHermesClock(app, first.auth, -120_000)
            val event = ringAndCheck(app, second, manager, hermesSeconds(+180_000, +8), "on the Hermes that stamped the ring", window = 1L..12_000L)
            assertNull("the other account did not receive this call", app.push.ringingInvitation(first.source, event))
        }
    }

    private class Account(val auth: AuthContext, val source: String) {
        val origin get() = auth.origin
    }

    /** Hermes' own seconds, [seconds] after its now, when that Hermes reads [taughtAhead] of this phone's clock. */
    private fun hermesSeconds(taughtAhead: Long, seconds: Long): Long = (System.currentTimeMillis() + taughtAhead) / 1_000L + seconds

    /** One receipt rung and taken down again: Hermes reads [taughtAhead] of this phone's clock and stamps the ring [seconds] ahead. */
    private fun ringOnce(app: BeaconApplication, account: Account, manager: NotificationManager, taughtAhead: Long, seconds: Long,
        label: String, window: LongRange? = null) {
        teachHermesClock(app, account.auth, taughtAhead)
        ringAndCheck(app, account, manager, hermesSeconds(taughtAhead, seconds), label, window)
    }

    /** Rings one receipt its Hermes stamped [expiresAtSeconds], checks the card, and takes it down so the next ring posts afresh. */
    private fun ringAndCheck(app: BeaconApplication, account: Account, manager: NotificationManager, expiresAtSeconds: Long,
        label: String, window: LongRange? = null): String {
        val event = relayEvent()
        assertNotNull("a live ring is dropped $label", ring(app, account, event, expiresAtSeconds))
        val invite = app.push.ringingInvitation(account.source, event)
        assertNotNull("a live ring is dropped $label", invite)
        val remaining = invite!!.ringDurationMillis()
        if (window == null) assertTrue("RING_WINDOW $remaining", remaining > 0)
        else assertTrue("RING_MUST_END_WITH_HERMES $remaining", remaining in window)
        assertTrue("the ring does not reach the shade $label", awaitCard(manager, 6_000))
        app.push.discardInvitation(account.source, event)
        ringing.remove(account.source to event)
        assertTrue("the card is not taken down before the next ring", awaitCardGone(manager, 6_000))
        return event
    }

    /**
     * The Relay handler's steps for one receipt: prepare the local call, then ring the receipt the plugin sent, whose
     * `expires_at` is Hermes' own seconds. Null where the installed app would drop the ring, which is the behaviour under test.
     */
    private fun ring(app: BeaconApplication, account: Account, event: String, expiresAtSeconds: Long): String? {
        val conversation = "relay-clock-$event"
        val wire = json("kind" to "incoming_call", "event_id" to event, "callback_id" to event,
            "conversation_ref" to conversation, "conversation_id" to conversation, "session_id" to conversation,
            "source_ref" to account.source, "owner_id" to account.auth.owner, "profile" to account.auth.profile,
            "state" to "pending", "expires_at" to expiresAtSeconds)
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        enable(app, account)
        val token = app.push.prepareKeepConnectedCall(account.auth.scope(), wire, now, elapsed) ?: return null
        receiveKeepConnectedCall(app, mapOf("source_ref" to account.source, "event_id" to event,
            "conversation_ref" to conversation, "kind" to "incoming_call",
            "expires_at" to expiresAtSeconds.toString()), token)
        ringing += account.source to event
        return token
    }

    /** The Keep connected switch, which holds one account at a time, turned on for the account whose receipt is ringing. */
    private fun enable(app: BeaconApplication, account: Account) {
        assertTrue(app.getSharedPreferences(KeepConnectedService.PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KeepConnectedService.KEY_ENABLED, true)
            .putString(KeepConnectedService.KEY_ORIGIN, account.origin)
            .putString(KeepConnectedService.KEY_OWNER, account.auth.owner)
            .putString(KeepConnectedService.KEY_NATIVE_PROVIDER, account.auth.nativeProvider).commit())
    }

    /** The ring card itself: the call slot the ringing service holds in the foreground, or the card it falls back to. */
    private fun ringCards(manager: NotificationManager) =
        manager.activeNotifications.filter { it.id in setOf(42, 2) && it.notification.category == Notification.CATEGORY_CALL }

    private fun awaitCard(manager: NotificationManager, timeout: Long): Boolean {
        val until = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < until) {
            if (ringCards(manager).isNotEmpty()) return true
            SystemClock.sleep(20)
        }
        return false
    }

    private fun awaitCardGone(manager: NotificationManager, timeout: Long): Boolean {
        val until = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < until) {
            if (ringCards(manager).isEmpty()) return true
            SystemClock.sleep(20)
        }
        return false
    }

    private fun relayEvent() = UUID.randomUUID().toString().replace("-", "")

    private fun fixture(count: Int, test: (BeaconApplication, List<Account>, NotificationManager) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        check(BuildConfig.DEBUG) { "Synthetic relay clock probe is debug-only" }
        check(!app.calls.state.value.active && app.push.incoming.value == null) {
            "Run the relay clock probe without an owner call or a live invitation"
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        assertTrue("Grant notification permission before running the device gate", manager.areNotificationsEnabled())
        assertTrue("Do not replace an existing incoming or missed notification",
            manager.activeNotifications.none { it.id in setOf(42, 1, 2) })
        val bindings = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
        val keep = app.getSharedPreferences(KeepConnectedService.PREFS, Context.MODE_PRIVATE)
        val keepKeys = listOf(KeepConnectedService.KEY_ENABLED, KeepConnectedService.KEY_ORIGIN,
            KeepConnectedService.KEY_OWNER, KeepConnectedService.KEY_NATIVE_PROVIDER)
        val keepBefore = keepKeys.associateWith { keep.all[it] }
        val bindingsBefore = bindings.all.keys.toSet()
        val accounts = (1..count).map {
            Account(AuthContext("https://${UUID.randomUUID()}.relay-clock.invalid", emptyList(), "qa-owner",
                "default", backend = "hermes-dashboard", nativeProvider = "fixture"), "qa-relay-${UUID.randomUUID()}")
        }
        val authBefore = accounts.map { app.auth.read(it.origin) }
        try {
            accounts.forEach { app.auth.write(it.auth) }
            test(app, accounts, manager)
        } finally {
            for ((source, event) in ringing) app.push.discardInvitation(source, event)
            ringing.clear()
            for (key in bindings.all.keys - bindingsBefore) {
                if (key.startsWith("incoming:")) manager.cancel(key.removePrefix("incoming:"), 42)
                bindings.edit().remove(key).commit()
            }
            keep.edit().apply {
                for ((key, value) in keepBefore) when (value) {
                    null -> remove(key)
                    is Boolean -> putBoolean(key, value)
                    is String -> putString(key, value)
                    else -> remove(key)
                }
            }.commit()
            accounts.forEachIndexed { index, account -> app.auth.write(authBefore[index]) }
        }
    }
}
