package dev.hermes.android.uiux.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.push.AlertBurst
import dev.hermes.android.push.PROMPT_GROUP
import dev.hermes.android.push.activityTag
import dev.hermes.android.push.cancelNativeActivities
import dev.hermes.android.push.persistPushBindings
import dev.hermes.android.push.presentNativeActivity
import dev.hermes.android.push.pushNoticeTag
import dev.hermes.android.push.receivePush
import dev.hermes.android.teachHermesClock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.UUID

/**
 * The notification side of honest delivery on the emulator: an alert that reaches the phone late arrives quietly under one
 * summary and shows its own time, while a fresh alert and a still-open approval keep alerting. Uses a synthetic owner and source.
 */
class QuietDeliveryNotificationsTest {
    /** A heard notice stands in its own group from Android 16 on, where a loose one is muted as soon as two others stand (71). */
    private val heardGroup = PROMPT_GROUP.takeIf { android.os.Build.VERSION.SDK_INT >= 36 }
    private val scope = Scope("https://notifications-lane.invalid", "synthetic-owner", "default", nativeProvider = "fixture")
    private val source = "source-" + UUID.randomUUID().toString().replace("-", "").take(16)

    private fun data(kind: String, event: String, createdAtSeconds: Long, expiresAtSeconds: Long) = mapOf(
        "source_ref" to source, "event_id" to event, "conversation_ref" to "conversation-$event", "kind" to kind,
        "created_at" to createdAtSeconds.toString(), "expires_at" to expiresAtSeconds.toString(),
    )

    private val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val pushPrefs = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
    private val bindingKey = "source:${source.digest()}"
    private val priorAuth = app.auth.read(scope.origin)
    private val events = mutableListOf<String>()

    private fun tag(event: String) = pushNoticeTag(source, event, "conversation-$event", if (event.startsWith("approval")) "approval" else "completion")
    /** Android takes a posted notice in a moment later than the call that posts it. */
    private fun card(event: String): Notification {
        val until = SystemClock.elapsedRealtime() + 5_000
        while (true) {
            manager.activeNotifications.firstOrNull { it.tag == tag(event) && it.id == 1 }?.let { return it.notification }
            if (SystemClock.elapsedRealtime() >= until) throw AssertionError("$event was not posted")
            SystemClock.sleep(50)
        }
    }
    private fun event(label: String) = (label + UUID.randomUUID().toString().replace("-", "").take(10)).also { events += it }

    @Before fun signInAndWaitOutTheLastBurst() {
        if (android.os.Build.VERSION.SDK_INT >= 33) InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        app.auth.write(AuthContext(
            scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard",
            bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture"),
        ))
        val binding = JSONObject().put("source", source).put("origin", scope.origin).put("owner", scope.owner).put("native_provider", scope.nativeProvider)
            .put("profile", scope.profile).put("backend", "hermes-dashboard").put("target", "fixture-target")
        persistPushBindings(pushPrefs, mapOf(bindingKey to android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), bindingKey), android.util.Base64.NO_WRAP)))
        app.calls.uiVisible = false
        // Loud alerts are counted for the whole process, and three of them make the next one quiet.
        val until = SystemClock.elapsedRealtime() + 15_000
        while (AlertBurst.recent(System.currentTimeMillis()) > 0 && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
    }

    @After fun leaveThePhoneAsItWas() {
        events.forEach { manager.cancel(tag(it), 1) }
        cancelNativeActivities(app, source)
        manager.cancel("beacon-quiet-summary", 5)
        teachHermesClock(app, app.auth.read(scope.origin), 0)
        pushPrefs.edit().remove(bindingKey).commit()
        if (priorAuth.owner.isBlank() && priorAuth.bearer == null && priorAuth.cookies.isEmpty()) kotlinx.coroutines.runBlocking { app.auth.remove(scope.origin) } else app.auth.write(priorAuth)
        // No revoke here: Android kills the app process when a runtime permission is revoked, which aborts the whole run.
        // The device runner grants POST_NOTIFICATIONS before the run and restores the baseline after it.
    }

    @Test fun lateAlertsArriveQuietlyUnderOneSummaryAndFreshOrOpenOnesStillAlert() {
        assumeTrue("The summary text is English", Locale.getDefault().language == "en")
        val nowSeconds = System.currentTimeMillis() / 1_000
        val fresh = event("fresh")
        receivePush(app, data("task_result", fresh, nowSeconds, nowSeconds + 600), null)
        val freshCard = card(fresh)
        assertEquals("a fresh alert stands outside the quiet group", heardGroup, freshCard.group)
        assertTrue("it shows when it happened", kotlin.math.abs(freshCard.`when` - nowSeconds * 1_000) < 5_000)

        val lateTime = nowSeconds - 3_600
        val lateOne = event("late-a")
        val lateTwo = event("late-b")
        receivePush(app, data("task_result", lateOne, lateTime, nowSeconds + 600), null)
        receivePush(app, data("completion", lateTwo, lateTime - 60, nowSeconds + 600), null)
        listOf(lateOne to lateTime, lateTwo to lateTime - 60).forEach { (id, time) ->
            val late = card(id)
            assertEquals("$id is grouped", "beacon-alerts", late.group)
            assertTrue("$id is marked quiet", late.extras.getBoolean("beacon_quiet"))
            assertTrue("$id shows its own time", kotlin.math.abs(late.`when` - time * 1_000) < 5_000)
        }
        val summary = manager.activeNotifications.firstOrNull { it.tag == "beacon-quiet-summary" && it.id == 5 }
        assertNotNull("two quiet alerts share one summary", summary)
        assertEquals("2 alerts while you were away", summary!!.notification.extras.getString(Notification.EXTRA_TITLE))

        val approval = event("approval")
        receivePush(app, data("approval", approval, lateTime, nowSeconds + 300), null)
        assertEquals("an approval that can still be answered keeps alerting, outside the quiet group", heardGroup, card(approval).group)
    }

    @Test fun anUnreadQuietAlertStaysWhenItsNeighbourIsReadAndANewReplyComes() {
        val nowSeconds = System.currentTimeMillis() / 1_000
        val read = event("late-read")
        val unread = event("late-unread")
        listOf(read, unread).forEach { receivePush(app, data("completion", it, nowSeconds - 3_600, nowSeconds + 600), null); card(it) }
        manager.cancel(tag(read), 1)
        SystemClock.sleep(500)
        val fresh = event("fresh-reply")
        receivePush(app, data("completion", fresh, nowSeconds, nowSeconds + 600), null)
        card(fresh)
        SystemClock.sleep(500)
        assertTrue("the unread quiet alert is still there", manager.activeNotifications.any { it.tag == tag(unread) && it.id == 1 })
    }

    /**
     * 483, on a phone three minutes fast. Each case is shown first with both clocks agreeing, where every build passes. Only symbols the
     * released build also has are used, so they run against an old app APK too.
     */
    private fun onBothClocks(check: (label: String, hermesNow: Long) -> Unit) {
        for ((label, hermesAhead) in listOf("with both clocks agreeing" to 0L, "on a phone three minutes fast" to -180L)) {
            teachHermesClock(app, app.auth.read(scope.origin), hermesAhead * 1_000)
            check(label, System.currentTimeMillis() / 1_000 + hermesAhead)
        }
    }

    @Test fun aReplyHermesJustPostedSoundsAndShowsWhenItCame() = onBothClocks { label, hermesNow ->
        val reply = event("reply")
        receivePush(app, data("completion", reply, hermesNow, hermesNow + 600), null)
        assertFalse("REPLY_SILENT $label", card(reply).extras.getBoolean("beacon_quiet"))
        assertTrue("the reply shows when it came $label", kotlin.math.abs(card(reply).`when` - System.currentTimeMillis()) < 6_000)
    }

    @Test fun aQuestionHermesKeepsOpenCanBeAnsweredFromTheShade() = onBothClocks { label, hermesNow ->
        val question = event("question")
        val activity = "activity-$question"
        presentNativeActivity(app, source, question, activity, "approval", hermesNow + 120, json(
            "kind" to "approval", "state" to "pending", "request_id" to "qa-approval", "event_id" to question, "activity_ref" to activity,
            "source_ref" to source, "owner_id" to scope.owner, "profile" to scope.profile, "expires_at" to hermesNow + 120,
            "preview" to json("complete" to true, "title" to "Approval needed", "body" to "Run a synthetic command."),
            "actions" to JSONArray(listOf("once" to "Allow once", "deny" to "Deny").map { json("value" to it.first, "label" to it.second) })), messageText = true)
        fun offered() = manager.activeNotifications.firstOrNull { it.id == 3 && it.tag == activityTag(source, activity) }
            ?.notification?.actions.orEmpty().map { it.title.toString() }
        val until = SystemClock.elapsedRealtime() + 5_000
        while ("Allow once" !in offered() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(50)
        assertTrue("QUESTION_CLOSED $label: ${offered()}", "Allow once" in offered())
    }
}
