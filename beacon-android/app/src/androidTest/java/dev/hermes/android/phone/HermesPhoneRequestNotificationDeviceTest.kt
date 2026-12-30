package dev.hermes.android.phone

import android.app.NotificationManager
import android.os.Build
import android.os.SystemClock
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.preferences
import dev.hermes.android.push.serviceText
import dev.hermes.android.ui.LockLeaveStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone-request notification's shade actions, posted for real by Android with synthetic requests. */
class HermesPhoneRequestNotificationDeviceTest {
    @Test fun appOpeningRequestOffersOpenShortTextOffersAllowOnceAndEverythingElseOffersReviewRequest() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + 120_000
        val alarmId = "1".repeat(32)
        val shortId = "2".repeat(32)
        val twoLineId = "3".repeat(32)
        val longId = "4".repeat(32)
        val joinedId = "5".repeat(32)
        val lockedId = "6".repeat(32)
        // Android posts a notice a moment after notify() returns.
        fun posted(id: String): android.app.Notification? {
            repeat(150) {
                manager.activeNotifications.firstOrNull { it.tag == "phone:$id" && it.id == 6 }?.let { return it.notification }
                Thread.sleep(20)
            }
            return null
        }
        try {
            HermesPhoneRequests.notify(app, HermesPhoneRequest(alarmId, "phone_alarm_set", json("hour" to 7, "minute" to 0), deadline),
                PhoneCard(listOf(PhoneLine("{0}", listOf("Set a synthetic alarm at 07:00")))))
            HermesPhoneRequests.notify(app, HermesPhoneRequest(shortId, "phone_calendar_create", json(), deadline),
                PhoneCard(listOf(PhoneLine("{0}", listOf("Dentist at three")))))
            HermesPhoneRequests.notify(app, HermesPhoneRequest(twoLineId, "phone_calendar_create", json(), deadline),
                PhoneCard(listOf(PhoneLine("{0}", listOf("Dentist at three")), PhoneLine("{0}", listOf("Clinic on the second floor")))))
            HermesPhoneRequests.notify(app, HermesPhoneRequest(longId, "phone_calendar_create", json(), deadline),
                PhoneCard(listOf(PhoneLine("{0}", listOf("x".repeat(700))))))
            HermesPhoneRequests.notify(app, HermesPhoneRequest(joinedId, "phone_calendar_create", json(), deadline),
                PhoneCard(listOf(PhoneLine("{0}", listOf("\uD83D\uDC69\u200D\uD83D\uDCBB")))))
            val opening = requireNotNull(posted(alarmId))
            assertEquals(listOf(serviceText(app, "Open"), serviceText(app, "Deny")), opening.actions.map { it.title.toString() })
            assertFalse(opening.actions.any { it.title.toString() == serviceText(app, "Allow once") })
            assertEquals(opening.contentIntent, opening.actions.first().actionIntent)
            if (Build.VERSION.SDK_INT >= 31) assertTrue(opening.actions.first().isAuthenticationRequired)
            val shortText = requireNotNull(posted(shortId))
            assertEquals(listOf(serviceText(app, "Allow once"), serviceText(app, "Deny")), shortText.actions.map { it.title.toString() })
            val twoLines = requireNotNull(posted(twoLineId))
            assertEquals(listOf(serviceText(app, "Review request"), serviceText(app, "Deny")), twoLines.actions.map { it.title.toString() })
            assertEquals(twoLines.contentIntent, twoLines.actions.first().actionIntent)
            if (Build.VERSION.SDK_INT >= 31) assertTrue(twoLines.actions.first().isAuthenticationRequired)
            val longText = requireNotNull(posted(longId))
            assertEquals(listOf(serviceText(app, "Review request"), serviceText(app, "Deny")), longText.actions.map { it.title.toString() })
            assertFalse(longText.actions.any { it.title.toString() == serviceText(app, "Allow once") })
            assertFalse(longText.actions.any { it.title.toString() == serviceText(app, "Open") })
            assertEquals(longText.contentIntent, longText.actions.first().actionIntent)
            val joined = requireNotNull(posted(joinedId))
            assertEquals(listOf(serviceText(app, "Review request"), serviceText(app, "Deny")), joined.actions.map { it.title.toString() })
            assertEquals(joined.contentIntent, joined.actions.first().actionIntent)

            LockLeaveStore.locked = true
            HermesPhoneRequests.notify(app, HermesPhoneRequest(lockedId, "phone_alarm_set", json("hour" to 7, "minute" to 0), deadline),
                PhoneCard(listOf(PhoneLine("{0}", listOf("Set a synthetic alarm at 07:00")))))
            val lockedNotice = requireNotNull(posted(lockedId))
            assertEquals(serviceText(app, "Phone request"), lockedNotice.extras.getString(android.app.Notification.EXTRA_TITLE))
            assertEquals(serviceText(app, "Open Beacon to review this request."), lockedNotice.extras.getString(android.app.Notification.EXTRA_TEXT))
            assertFalse("a locked shade never shows the private request", lockedNotice.extras.getString(android.app.Notification.EXTRA_TEXT).orEmpty().contains("synthetic alarm"))
            assertEquals(listOf(serviceText(app, "Review request")), lockedNotice.actions.map { it.title.toString() })
        } finally {
            LockLeaveStore.locked = false
            LockLeaveStore.writeChoice(app, "off")
            HermesPhoneRequests.cancelNotification(app, alarmId)
            HermesPhoneRequests.cancelNotification(app, shortId)
            HermesPhoneRequests.cancelNotification(app, twoLineId)
            HermesPhoneRequests.cancelNotification(app, longId)
            HermesPhoneRequests.cancelNotification(app, joinedId)
            HermesPhoneRequests.cancelNotification(app, lockedId)
        }
    }

    /** Audit 189: with "Show message text" off the shade said the request's title, place and note all the same. */
    @Test fun aRequestKeepsItsDetailsFromTheShadeWhileMessageTextIsOff() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val prior = dev.hermes.android.push.promptTextAllowed ?: true
        val id = "7".repeat(32)
        try {
            dev.hermes.android.push.promptTextAllowed = false
            HermesPhoneRequests.notify(app, HermesPhoneRequest(id, "phone_calendar_create", json(), SystemClock.elapsedRealtime() + 120_000),
                PhoneCard(listOf(PhoneLine("{0}", listOf("Dentist at three")))))
            var notice: android.app.Notification? = null
            for (look in 1..150) { notice = manager.activeNotifications.firstOrNull { it.tag == "phone:$id" }?.notification; if (notice != null) break; Thread.sleep(20) }
            val shown = requireNotNull(notice)
            assertEquals(serviceText(app, "Open Beacon to review this request."), shown.extras.getString(android.app.Notification.EXTRA_TEXT))
            assertFalse(shown.extras.keySet().any { key -> @Suppress("DEPRECATION") shown.extras.get(key).toString().contains("Dentist") })
            assertEquals(listOf(serviceText(app, "Review request")), shown.actions.map { it.title.toString() })
        } finally {
            dev.hermes.android.push.promptTextAllowed = prior
            HermesPhoneRequests.cancelNotification(app, id)
        }
    }

    /** Audit 189: "Done on Beacon's phone" went on showing the shop and the amount. */
    @Test fun aReceiptThatStandsLosesItsAmountWhenMessageTextGoesOff() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val prior = dev.hermes.android.push.promptTextAllowed ?: true
        val tag = "agent-phone-done:synthetic-189"
        dev.hermes.android.push.ensureActivityChannels(manager, app)
        fun notice(text: String) = androidx.core.app.NotificationCompat.Builder(app, dev.hermes.android.push.alertingChannel(manager, "hermes-tasks", app))
            .setSmallIcon(dev.hermes.android.R.drawable.ic_beacon_logo).setContentTitle("Done on the phone").setContentText(text)
        fun says(words: String): Boolean {
            repeat(200) {
                if (manager.activeNotifications.any { it.tag == tag && it.notification.extras.getString(android.app.Notification.EXTRA_TEXT) == words }) return true
                Thread.sleep(25)
            }
            return false
        }
        try {
            manager.notify(tag, 7, notice("Corner shop: Pay 12.40").setPublicVersion(notice("Open Beacon to see it.").build()).build())
            assertTrue(says("Corner shop: Pay 12.40"))
            dev.hermes.android.push.promptTextAllowed = false
            dev.hermes.android.push.hideChatWords(app)
            assertTrue(says("Open Beacon to see it."))
        } finally {
            dev.hermes.android.push.promptTextAllowed = prior
            manager.cancel(tag, 7)
        }
    }

    /** Audit 191: a finished job kept its chat's name, a missed call its reason, a loop's quiet card its reply, and so did a request Android ended the app under. */
    @Test fun everyNoticeThatNothingRebuildsLosesItsWordsWhenMessageTextGoesOff() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val prior = dev.hermes.android.push.promptTextAllowed ?: true
        dev.hermes.android.push.ensureActivityChannels(manager, app)
        fun notice(title: String, text: String) = androidx.core.app.NotificationCompat.Builder(app, dev.hermes.android.push.alertingChannel(manager, "hermes-tasks", app))
            .setSmallIcon(dev.hermes.android.R.drawable.ic_beacon_logo).setContentTitle(title).setContentText(text)
        fun says(tag: String, words: String): Boolean {
            repeat(200) {
                if (manager.activeNotifications.any { it.tag == tag && it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty() == words }) return true
                Thread.sleep(25)
            }
            return false
        }
        try {
            manager.notify("job-191", 3, notice("Done", "Harbour budget").addExtras(android.os.Bundle().apply { putBoolean("native_background_job", true) }).build())
            manager.notify("missed-191", 2, notice("Missed call from Beacon", "Pay the harbour fee").setGroup(dev.hermes.android.push.MISSED_CALL_GROUP).build())
            manager.notify("tick-191", dev.hermes.android.push.TICK_NOTICE_ID, notice("Loop", "The harbour is full").setPublicVersion(notice("Loop", "Open Beacon to see it.").build()).build())
            manager.notify("phone:synthetic-191", 6, notice("Phone request", "Call Maya at the harbour").setPublicVersion(notice("Phone request", "Open Beacon to review this request.").build()).build())
            assertTrue(says("job-191", "Harbour budget")); assertTrue(says("missed-191", "Pay the harbour fee"))
            assertTrue(says("tick-191", "The harbour is full")); assertTrue(says("phone:synthetic-191", "Call Maya at the harbour"))
            dev.hermes.android.push.promptTextAllowed = false
            dev.hermes.android.push.repostPromptsWithoutText(app); dev.hermes.android.push.hideChatWords(app)
            assertTrue(says("job-191", serviceText(app, "Open Beacon to review."))); assertTrue(says("missed-191", ""))
            assertTrue(says("tick-191", "Open Beacon to see it.")); assertTrue(says("phone:synthetic-191", "Open Beacon to review this request."))
        } finally {
            dev.hermes.android.push.promptTextAllowed = prior
            manager.cancel("job-191", 3); manager.cancel("missed-191", 2); manager.cancel("tick-191", dev.hermes.android.push.TICK_NOTICE_ID); manager.cancel("phone:synthetic-191", 6)
        }
    }

    /** Audit 191: "Sent" went on showing his message for half an hour, also behind Lock Beacon. */
    @Test fun aSentReceiptLosesHisWordsOnceTheLockIsDue() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val key = androidx.datastore.preferences.core.stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
        val before = runBlocking { app.preferences.data.first()[key] }
        val send = dev.hermes.android.core.PendingSend("synthetic-191", Scope("https://sent.invalid", "synthetic-owner", "default", "chat-sent"), dev.hermes.android.core.Draft("Meet at the harbour"))
        fun words() = manager.activeNotifications.singleOrNull { it.tag == "sent:synthetic-191" }?.notification?.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
        fun says(wanted: String): Boolean { repeat(200) { if (words() == wanted) return true; Thread.sleep(25) }; return false }
        try {
            runBlocking { app.preferences.edit { it[key] = "on" }; dev.hermes.android.push.showSentNotice(app, send, inFront = false) }
            assertTrue("his words: ${words()}", says("Meet at the harbour"))
            InstrumentationRegistry.getInstrumentation().runOnMainSync { LockLeaveStore.locked = true }
            dev.hermes.android.push.LockDueNotices.due(app)
            assertTrue("behind the lock: ${words()}", says(""))
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { LockLeaveStore.locked = false }
            runBlocking { app.preferences.edit { if (before == null) it.remove(key) else it[key] = before } }
            manager.cancel("sent:synthetic-191", 1)
        }
    }

    /** Row 137: a locked phone never allows from the shade, and what became of a tap is a line in the request's own notice. */
    @Test fun aLockedPhoneAllowsNothingAndAnEndedOrUnknownRequestAnswersInItsNotice() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val id = "7".repeat(32)
        // Android drops updates of a package that has just posted more than five notices a second, as the case before this one does.
        SystemClock.sleep(3_000)
        var decisions = 0
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) { decisions++; throw PhoneRequestGone(true) }
            override suspend fun result(id: String, result: JSONObject) = Unit
            override suspend fun state(state: JSONObject) = Unit
        }
        val elapsed = { SystemClock.elapsedRealtime() }
        val request = HermesPhoneRequest(id, "phone_calendar_create", json(), elapsed() + 120_000)
        val card = PhoneCard(listOf(PhoneLine("{0}", listOf("Dentist at three"))))
        val engine = HermesPhoneEngine(CallAskedNeverPlacedTools, link, HandledRequests(mutableMapOf(), { true }, elapsed), elapsed, { true })
        val shown = HermesPhoneCard(Scope("https://example.com", "owner", "live"),
            HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card), countdown = 0, askedAt = elapsed()), engine)
        @Suppress("UNCHECKED_CAST")
        val cards = HermesPhoneRequests::class.java.getDeclaredField("_cards").apply { isAccessible = true }
            .get(HermesPhoneRequests) as MutableStateFlow<List<HermesPhoneCard>>
        fun notice() = manager.activeNotifications.firstOrNull { it.tag == "phone:$id" && it.id == 6 }?.notification
        // Android posts and updates a notice a moment after notify() returns.
        fun titled(title: String): android.app.Notification {
            repeat(150) {
                notice()?.takeIf { it.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == serviceText(app, title) }?.let { return it }
                Thread.sleep(20)
            }
            throw AssertionError("no notice titled $title")
        }
        fun tap(action: PhoneRequestAction, locked: Boolean) = runBlocking { HermesPhoneRequests.answerFromNotification(app, id, action, locked) }
        try {
            HermesPhoneRequests.notify(app, request, card)
            titled("Phone request")
            cards.value = listOf(shown)
            assertEquals(PhoneOutcome.Locked, tap(PhoneRequestAction.AllowOnce, locked = true))
            assertEquals("a locked phone claims nothing", 0, decisions)
            assertEquals("the buttons stay for after the unlock", 2, titled("Unlock your phone to allow this.").actions.size)

            assertEquals(PhoneOutcome.Expired, tap(PhoneRequestAction.Deny, locked = false))
            assertTrue("an ended request has no buttons", titled("This request has ended.").actions.isNullOrEmpty())

            HermesPhoneRequests.cancelNotification(app, id)
            HermesPhoneRequests.notify(app, request, card)
            titled("Phone request")
            cards.value = emptyList()
            assertEquals(null, tap(PhoneRequestAction.AllowOnce, locked = false))
            assertTrue("an unknown request has no buttons", titled("Open Beacon to answer.").actions.isNullOrEmpty())
        } finally {
            cards.value = emptyList()
            HermesPhoneRequests.cancelNotification(app, id)
        }
    }
}
