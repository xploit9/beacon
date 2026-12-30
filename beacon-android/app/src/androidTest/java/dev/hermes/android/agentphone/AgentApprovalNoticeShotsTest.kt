package dev.hermes.android.agentphone

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.data.AgentPhoneAnswer
import dev.hermes.android.data.AgentPhoneEndpoint
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The notification a new agent-phone question posts (approvals-v1 §6): the question's title and "Tap to answer." only, never the amount,
 * the shop, the purpose or a code; on the lock screen only "Approval needed". With `-e shots 1` the open shade is saved. Synthetic only.
 */
class AgentApprovalNoticeShotsTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BeaconApplication

    @Test fun aLegacyPaymentTitlePostsANeutralActionNotice() {
        dev.hermes.android.BackgroundActivityFixture(app).use { fixture ->
            val fake = dev.hermes.android.NativeExperienceFixture(origin = fixture.scope.origin)
            val keep = dev.hermes.android.push.KeepConnectedService
            val prior = keep.clientFactoryForTest
            val tag = "agent-phone-done:${fixture.event}"
            val base = "/api/plugins/beacon/mobile"
            val route = JSONObject().put("kind", "agent_phone_done").put("source_ref", fixture.source)
                .put("event_id", fixture.event).put("owner_id", fixture.scope.owner).put("profile", fixture.scope.profile)
                .put("conversation_ref", fixture.conversationRef).put("preview", JSONObject().put("title", "Payment done").put("body", "Place order"))
            try {
                keep.clientFactoryForTest = { auth, store ->
                    val synthetic = fake.clientFor(auth, store)
                    val http = synthetic.http.newBuilder().apply {
                        interceptors().add(0, okhttp3.Interceptor { chain ->
                            val request = chain.request()
                            if (request.url.encodedPath != "$base/notifications/events/${fixture.event}") chain.proceed(request)
                            else okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("Synthetic fixture")
                                .body(okhttp3.ResponseBody.create(null, route.toString())).build()
                        })
                    }.build()
                    dev.hermes.android.data.BeaconClient(auth, store, fake, sharedHttp = http, persistContext = false, configureHttp = {})
                }
                dev.hermes.android.push.receivePush(app, fixture.data("agent_phone_done"), null)
                fixture.await { fixture.manager.activeNotifications.any { it.tag == tag } }
                val notice = fixture.manager.activeNotifications.single { it.tag == tag }.notification.extras
                val title = notice.getCharSequence(Notification.EXTRA_TITLE).toString()
                assertTrue(title, title.startsWith("Done on ") && title.endsWith("'s phone"))
                assertEquals("Place order", notice.getCharSequence(Notification.EXTRA_TEXT).toString())
            } finally {
                keep.clientFactoryForTest = prior
                fixture.manager.cancel(tag, 7)
            }
        }
    }

    @Test fun aNewQuestionPostsItsTitleOnly() {
        val id = "f".repeat(31) + "1"
        val fake = object : AgentPhoneEndpoint {
            override suspend fun call(method: String, route: String, body: JSONObject?, timeoutMillis: Long): AgentPhoneAnswer =
                if (method == "GET") AgentPhoneAnswer(200, JSONObject().put("approvals", JSONArray().put(JSONObject().put("id", id).put("kind", "agent_phone_action")
                    .put("risk", "payment").put("action", "tap").put("app", "Kanto Foods").put("label", "Place order").put("amount", "£12.40").put("pay", true)
                    .put("purpose", "Dinner you asked for").put("expires_in_seconds", 100))))
                else AgentPhoneAnswer(200, JSONObject().put("approved", true))
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        try {
            runBlocking { AgentApprovals.refresh(app, ApprovalLink("notice-test-${System.nanoTime()}", fake)) }
            val posted = manager.activeNotifications.firstOrNull { it.tag == "agent-phone:$id" }
            assertNotNull("the question was announced", posted)
            val extras = posted!!.notification.extras
            val title = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertTrue(title, title.endsWith("wants to pay"))
            assertEquals("Tap to answer.", text)
            for (secret in listOf("12.40", "Kanto", "Place order", "Dinner")) assertFalse(secret, "$title $text".contains(secret))
            val public = posted.notification.publicVersion
            assertEquals("Approval needed", public.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(Notification.VISIBILITY_PRIVATE, posted.notification.visibility)
            if (InstrumentationRegistry.getArguments().getString("shots") == "1") {
                val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
                automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                Thread.sleep(1_500)
                val shot = requireNotNull(automation.takeScreenshot())
                val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "agent-approval-shots").apply { mkdirs() }
                File(dir, "notice-50-approval-in-shade.png").outputStream().use { assertTrue(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                shot.recycle()
                automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                Thread.sleep(500)
            }
        } finally {
            manager.cancel("agent-phone:$id", 7)
        }
    }
}
