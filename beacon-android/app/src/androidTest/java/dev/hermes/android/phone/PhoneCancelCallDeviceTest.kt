package dev.hermes.android.phone

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.voice.PhoneVoiceBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The live call's cancel reaches the one call Hermes queued while Beacon is not in front: the fake plugin reads one pending request,
 * then gets exactly one deny for it, and the request leaves the screen and the shade. Nothing ran or counted down before the cancel.
 * Its red run on an older app is device-calls72-r2-red.log; today's class needs this app's cancel and does not start there.
 */
class PhoneCancelCallDeviceTest {
    private data class Sent(val method: String, val path: String, val body: JSONObject)

    /** CALL_PHONE answered as allowed, so the Calls switch stays on without granting a dangerous permission to the app under test. */
    private class CallsAllowed(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
            if (permission == Manifest.permission.CALL_PHONE) PackageManager.PERMISSION_GRANTED else super.checkPermission(permission, pid, uid)
    }

    /** The owner's no hangs on a bad link, a refresh drops the card meanwhile, and then the no fails: the request comes back, but never rings out by itself. */
    @Test fun aRefusedCallThatComesBackNeverCountsDown() {
        val asked = CountDownLatch(1)
        val fail = CountDownLatch(1)
        withWaitingCall(decide = { asked.countDown(); fail.await(20, TimeUnit.SECONDS); throw IOException("offline") }) {
            HermesPhoneRequests.refresh(context, client)
            val card = HermesPhoneRequests.cards.value.single()
            assertFalse(card.countdownAnswered)
            val deny = async(Dispatchers.IO) { HermesPhoneRequests.deny(context, card) }
            assertTrue("the no is on its way", asked.await(10, TimeUnit.SECONDS))
            HermesPhoneRequests.refresh(context, client)
            assertTrue("a request being answered is not shown", HermesPhoneRequests.cards.value.isEmpty())
            fail.countDown()
            assertEquals("the no did not reach Hermes", PhoneOutcome.Retry, deny.await())
            HermesPhoneRequests.refresh(context, client)
            val back = HermesPhoneRequests.cards.value.single()
            assertNotSame(card, back)
            assertTrue("REFUSED_CALL_COUNTS_AGAIN", back.countdownAnswered)
        }
    }

    private class Waiting(val context: Context, val client: BeaconClient, val id: String, val sent: List<Sent>, scope: CoroutineScope) : CoroutineScope by scope

    /** One call Hermes is waiting on, behind a fake plugin that answers the owner's decision with [decide]. */
    private fun withWaitingCall(decide: () -> JSONObject = { json("ok" to true) }, block: suspend Waiting.() -> Unit) = runBlocking {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val context = CallsAllowed(app)
        val id = UUID.randomUUID().toString().replace("-", "")
        val sent = CopyOnWriteArrayList<Sent>()
        val auth = AuthContext("https://phone-cancel.invalid", emptyList(), "synthetic-owner", "default", backend = "hermes-dashboard", nativeProvider = "fixture")
        val client = BeaconClient(auth, null, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                val text = buffer.readUtf8()
                val body = if (text.isBlank()) JSONObject() else JSONObject(text)
                sent += Sent(request.method, request.url.encodedPath, body)
                val answer = when {
                    request.method == "GET" && request.url.encodedPath == "/api/plugins/beacon/mobile/phone/requests" -> json("requests" to JSONArray().put(
                        json("id" to id, "tool" to "phone_call", "args" to json("number" to "+15550100"), "expires_in_seconds" to 110)))
                    request.method == "POST" && request.url.encodedPath == "/api/plugins/beacon/mobile/phone/requests/$id/decision" -> decide()
                    else -> error("Unexpected phone request: ${request.method} ${request.url}")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic phone plugin")
                    .body(answer.toString().toResponseBody("application/json".toMediaType())).build()
            }
        })
        val calls = PhoneAccess.switchedOn(app, PhoneCapability.Calls)
        val hermes = PhoneAccess.hermesAllowed(app)
        val choice = PhoneAccess.approvalChoice(app)
        try {
            // PhoneTools caches the first Activity's context, including the fake CALL_PHONE permission this run needs.
            PhoneTools.useEngine(null)
            HermesPhoneRequests.clear(app)
            PhoneAccess.setSwitchedOn(context, PhoneCapability.Calls, true)
            PhoneAccess.setHermesAllowed(context, true)
            PhoneAccess.setApprovalChoice(context, ApprovalChoice.of(PhoneAccess.askBeforeHermesReads(context), true))
            Waiting(context, client, id, sent, this).block()
        } finally {
            HermesPhoneRequests.clear(app)
            HermesPhoneRequests.cancelNotification(app, id)
            PhoneTools.useEngine(null)
            PhoneAccess.setSwitchedOn(app, PhoneCapability.Calls, calls)
            PhoneAccess.setHermesAllowed(app, hermes)
            PhoneAccess.setApprovalChoice(app, choice)
            client.closeNative()
        }
    }

    @Test fun cancelDeniesTheOneWaitingCallAndTakesItsNotificationAwayWhileBeaconIsNotInFront() = withWaitingCall {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        // The request's own notification id (HermesPhoneRequests.NOTIFICATION_ID), as the shade test reads it.
        fun posted() = app.getSystemService(NotificationManager::class.java).activeNotifications.firstOrNull { it.tag == "phone:$id" && it.id == 6 }?.notification
        // Beacon is not in front: the phone goes home and nothing of Beacon is resumed.
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent 3").close()
        val until = SystemClock.uptimeMillis() + 15_000
        while (beaconInFront() && SystemClock.uptimeMillis() < until) Thread.sleep(200)
        assertFalse("Beacon is not in front", beaconInFront())

        HermesPhoneRequests.refresh(context, client)

        // The shared state first: one waiting call of this account, its notification shown, and only the read reached the plugin.
        val card = HermesPhoneRequests.cards.value.single()
        assertEquals(id, card.request.id)
        assertEquals("phone_call", card.request.tool)
        assertEquals("A call nobody saved and asking on counts nothing down", 0, card.held.countdown)
        // Android takes a posted notice in a moment later than the call that posts it.
        val shownBy = SystemClock.uptimeMillis() + 5_000
        while (posted() == null && SystemClock.uptimeMillis() < shownBy) Thread.sleep(50)
        assertNotNull("The waiting call's notification", posted())
        assertFalse("No call runs by itself", app.calls.state.value.active)
        assertEquals("Only the read, no decision and no result", listOf("GET"), sent.map { it.method })
        assertEquals("/api/plugins/beacon/mobile/phone/requests", sent.single().path)

        val result = PhoneVoiceBridge(context, PhoneOrigin.LiveCall, waitMs = 2_000, account = client.scope)
            .call("device-cancel", "phone_cancel", JSONObject()) {}

        // What the phone did: one deny for this request, no run of the call, and nothing left for the owner to answer. The
        // measurement rides on the first assertion, so a run against an older app prints what that app actually did.
        val measured = "decisions=${sent.count { it.path.endsWith("/decision") }} result=$result " +
            "notification=${posted() != null} cards=${HermesPhoneRequests.cards.value.size} ran=${app.calls.state.value.active}"
        assertTrue("PHONE_CANCEL $measured", result.optBoolean("cancelled"))
        assertFalse("A reached cancel needs no question", result.has("message"))
        val decisions = sent.filter { it.path.endsWith("/decision") }
        assertEquals("Exactly one deny reached the plugin", 1, decisions.size)
        assertEquals("POST", decisions.single().method)
        assertEquals("/api/plugins/beacon/mobile/phone/requests/$id/decision", decisions.single().path)
        assertFalse("The deny says no", decisions.single().body.optBoolean("approved", true))
        assertTrue("Nothing is reported as run", sent.none { it.path.endsWith("/result") })
        // Android takes a cancelled notice away a moment later than the call that cancels it, too.
        val goneBy = SystemClock.uptimeMillis() + 5_000
        while (posted() != null && SystemClock.uptimeMillis() < goneBy) Thread.sleep(50)
        assertNull("The notification is gone with the request", posted())
        assertTrue("The card is gone", HermesPhoneRequests.cards.value.isEmpty())
    }

    private fun beaconInFront(): Boolean {
        var resumed = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).any { it is BeaconActivity }
        }
        return resumed
    }
}
