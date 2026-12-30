package dev.hermes.android.push

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BackgroundActivityFixture
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.sha256
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeBearerRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Row 255: a reply sent from the phone has one clock once the owner leaves Beacon, whatever order things arrive in. */
class ReplyClockDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val source = "synthetic-reply-" + java.util.UUID.randomUUID().toString().replace("-", "")

    private fun notices() = manager.activeNotifications.filter { it.id == 3 && it.notification.extras.getString("native_source") == source }.map { it.notification }
    private fun title(notice: Notification) = notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun await(what: String, seconds: Int = 15, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + seconds * 1_000L
        while (!condition()) { assertTrue("$what; shown: ${notices().map(::title)}", System.currentTimeMillis() < deadline); Thread.sleep(50) }
    }
    private fun home() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        await("Beacon to leave the screen") { !app.calls.uiVisible }
    }

    /** Whether the notice opens [event]: a PendingIntent equals another one whose intent has the same address. */
    private fun opens(notice: Notification, event: String) = notice.contentIntent == PendingIntent.getActivity(app, 0,
        Intent(app, BeaconActivity::class.java).setData(android.net.Uri.parse("hermes://activity/${"$source\u0000$event".digest()}")),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)

    /** One phone send in a synthetic chat: Hermes holds the message and its Working event, and this phone still waits for the reply when it is [marked]. */
    private fun withPhoneSend(marked: Boolean = true, body: (hermes: NativeExperienceFixture, activity: String, push: (String, Map<String, String>) -> Map<String, String>) -> Unit) {
        val hermes = NativeExperienceFixture()
        val scope = hermes.scope
        val chat = scope.session("chat-b")
        val prefs = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val oldAuth = app.auth.read(scope.origin)
        val oldFactory = KeepConnectedService.clientFactoryForTest
        try {
            BackgroundActivityFixture(app).use {
                app.auth.write(hermes.client.auth.copy(bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
                KeepConnectedService.clientFactoryForTest = { current, store -> hermes.clientFor(current, store) }
                val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile,
                    "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard", "target" to "fixture-target")
                assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
                if (marked) runBlocking { app.cache.write(chat, "running-turn", "synthetic-phone-send") }
                val row = hermes.savePhoneSend("chat-b", "synthetic-phone-send")
                val runtime = "4242:1.0:synthetic"
                val activity = sha256(listOf(scope.owner, scope.profile, runtime, row.toString()).joinToString("\u0000").toByteArray())
                val now = System.currentTimeMillis() / 1000
                val route = hermes.emitTaskResult(conversationId = "chat-b").apply {
                    put("source_ref", source); put("kind", "working"); put("activity_ref", activity); put("runtime", runtime)
                    put("state", "pending"); put("created_at", now - 120); put("expires_at", now + 14_400)
                }
                body(hermes, activity) { kind, extra ->
                    mapOf("source_ref" to source, "event_id" to if (kind == "working") route.string("event_id") else "settled-" + route.string("event_id"),
                        "conversation_ref" to route.string("conversation_ref"), "activity_ref" to activity, "kind" to kind,
                        "created_at" to (if (kind == "working") now - 120 else now).toString(), "expires_at" to (now + 14_400).toString()) + extra
                }
            }
        } finally {
            manager.activeNotifications.filter { it.notification.extras.getString("native_source") == source }.forEach { manager.cancel(it.tag, it.id) }
            KeepConnectedService.clientFactoryForTest = oldFactory
            prefs.edit().remove(key).commit()
            runBlocking { app.cache.delete(chat, "running-turn") }
            app.auth.write(oldAuth)
        }
    }

    @Test fun workingThatArrivesWhileBeaconIsOpenShowsOneRunningClockAfterHome() = withPhoneSend { _, activity, push ->
        ActivityScenario.launch(BeaconActivity::class.java).use {
            await("Beacon to open") { app.calls.uiVisible }
            assertNull("an open Beacon asks for nothing", receivePush(app, push("working", emptyMap()), null, deferPreview = true))
            Thread.sleep(500)
            assertTrue("no clock over the open app", notices().isEmpty())

            home()
            await("one clock after Home") { notices().size == 1 }
            val clock = notices().single()
            assertEquals("working", clock.extras.getString("native_kind"))
            assertTrue("it is ongoing", clock.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertTrue("it counts", clock.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            assertTrue("it counts from the send", System.currentTimeMillis() - clock.`when` in 100_000..200_000)

            val approval = "$activity-ask"
            presentNativeActivity(app, source, "synthetic-ask-event", approval, "approval", System.currentTimeMillis() / 1000 + 300,
                json("session_id" to "chat-b", "request_id" to "synthetic-request", "preview" to json("title" to "Approval needed", "body" to "Synthetic request")))
            await("the approval folds into the clock") { notices().singleOrNull()?.extras?.getString("native_prompt_activity") == approval }
            presentNativeActivity(app, source, "settled-synthetic-ask-event", approval, "activity_end", System.currentTimeMillis() / 1000 + 300)
            await("the clock goes on alone") { notices().singleOrNull()?.let { it.extras.getString("native_prompt_activity").isNullOrBlank() && it.`when` == clock.`when` } == true }

            // Reopened as the launcher does it: ActivityScenario only follows an activity that keeps the intent it was launched with.
            app.startActivity(Intent.makeMainActivity(android.content.ComponentName(app, BeaconActivity::class.java)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            await("Beacon to open again") { app.calls.uiVisible }
            assertTrue("opening Beacon starts no second clock", notices().size <= 1)
            home()
            Thread.sleep(2_000)
            await("still one clock") { notices().size == 1 }
            assertEquals("with the same start", clock.`when`, notices().single().`when`)

            receivePush(app, push("activity_end", mapOf("outcome" to "stopped")), null, deferPreview = true)
            await("the end replaces the clock") { notices().singleOrNull()?.extras?.getString("native_kind") == "ended" }
            assertTrue(title(notices().single()).startsWith("Stopped"))
            assertTrue("a tap opens the end, not the clock it replaced", opens(notices().single(), push("activity_end", emptyMap()).getValue("event_id")))
        }
    }

    @Test fun aReplyTypedIntoANotificationGetsItsClock() = withPhoneSend(marked = false) { hermes, _, push ->
        app.calls.uiVisible = false
        val working = hermes.incomingNotification!!
        val answered = hermes.emitTaskResult(conversationId = "chat-b").apply { put("source_ref", source); put("kind", "completion") }
        assertEquals("the reply goes out", ReplyState.Sent, runBlocking {
            sendNotificationReply(app, source, answered.string("event_id"), "Synthetic reply", "chat-b", "synthetic-phone-send") { false }
        })
        assertTrue("Hermes got it", hermes.requests.any { it.optString("method") == "prompt.submit" })
        hermes.incomingNotification = working
        val wanted = receivePush(app, push("working", emptyMap()), null, deferPreview = true)
        if (wanted != null) runBlocking { refreshNotificationPreviewInline(app, wanted.source, wanted.event, wanted.conversation, wanted.kind, activity = wanted.activity) }
        await("one clock for the typed reply") { notices().singleOrNull()?.extras?.getString("native_kind") == "working" }
    }

    @Test fun aReplyThatEndsWellTakesItsClockAlongForGood() = withPhoneSend { _, _, push ->
        ActivityScenario.launch(BeaconActivity::class.java).use {
            await("Beacon to open") { app.calls.uiVisible }
            receivePush(app, push("working", emptyMap()), null, deferPreview = true)
            home()
            await("the clock") { notices().size == 1 }
            receivePush(app, push("activity_end", mapOf("outcome" to "done")), null, deferPreview = true)
            await("the clock goes") { notices().isEmpty() }
            showRunningReplies(app)
            Thread.sleep(2_000)
            assertTrue("leaving Beacon again brings nothing back: ${notices().map(::title)}", notices().isEmpty())
        }
    }

    @Test fun aRebuiltScreenIsNotLeavingBeacon() = withPhoneSend { hermes, _, push ->
        ActivityScenario.launch(BeaconActivity::class.java).use { scenario ->
            await("Beacon to open") { app.calls.uiVisible }
            val data = push("working", emptyMap())
            receivePush(app, data, null, deferPreview = true)
            fun reads() = hermes.requests.count { it.string("path").endsWith("/notifications/events/" + data.getValue("event_id")) }
            val before = reads()
            scenario.recreate()
            await("Beacon to be back") { app.calls.uiVisible }
            Thread.sleep(2_000)
            assertEquals("a rotation asks Hermes for nothing", before, reads())
            assertTrue("and shows no clock over the open app", notices().isEmpty())
        }
    }

    @Test fun aReplyThatEndedWhileBeaconWasOpenShowsNoClockAfterHome() = withPhoneSend { _, _, push ->
        ActivityScenario.launch(BeaconActivity::class.java).use {
            await("Beacon to open") { app.calls.uiVisible }
            receivePush(app, push("working", emptyMap()), null, deferPreview = true)
            receivePush(app, push("activity_end", mapOf("outcome" to "done")), null, deferPreview = true)
            home()
            Thread.sleep(2_500)
            assertTrue("nothing to count", notices().isEmpty())
        }
    }

    @Test fun aClockClosedByItsOwnLateReadSaysHowTheReplyEnded() = lateRead("failed") {
        await("the clock closes") { notices().singleOrNull()?.extras?.getString("native_kind") == "ended" }
        assertTrue("never an unknown end: ${notices().map(::title)}", title(notices().single()).startsWith("Failed"))
    }

    @Test fun aLateReadOfAReplyThatEndedWellLeavesNoNotice() = lateRead("done") {
        await("the clock goes") { notices().isEmpty() }
    }

    private fun lateRead(outcome: String, check: () -> Unit) = withPhoneSend { hermes, activity, push ->
        app.calls.uiVisible = false
        val data = push("working", emptyMap())
        presentNativeActivity(app, source, data.getValue("event_id"), activity, "working", data.getValue("expires_at").toLong(), ownTurn = true,
            createdAt = System.currentTimeMillis() - 120_000)
        await("the clock") { notices().size == 1 }
        hermes.incomingNotification!!.put("state", "settled").put("outcome", outcome)
        assertTrue(runBlocking { refreshNotificationPreviewInline(app, source, data.getValue("event_id"), data.getValue("conversation_ref"), "working", activity = activity) })
        check()
    }

    @Test fun aLateReadOfTheClockLeavesTheReplysRealResult() = withPhoneSend { _, activity, push ->
        app.calls.uiVisible = false
        val data = push("working", emptyMap())
        presentNativeActivity(app, source, data.getValue("event_id"), activity, "working", data.getValue("expires_at").toLong(), ownTurn = true,
            createdAt = System.currentTimeMillis() - 120_000)
        await("the clock") { notices().size == 1 }
        receivePush(app, push("activity_end", mapOf("outcome" to "failed")), null, deferPreview = true)
        await("the result") { notices().singleOrNull()?.let(::title)?.startsWith("Failed") == true }
        presentNativeActivity(app, source, data.getValue("event_id"), activity, "activity_end", data.getValue("expires_at").toLong())
        Thread.sleep(800)
        assertTrue("the real result stays: ${notices().map(::title)}", notices().singleOrNull()?.let(::title)?.startsWith("Failed") == true)
    }
}
