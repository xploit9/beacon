package dev.hermes.android.push

import android.app.Notification
import android.os.SystemClock
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BackgroundActivityFixture
import dev.hermes.android.BeaconApplication
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.BEACON_SESSION_CACHE_KIND
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.preferences
import dev.hermes.android.ui.LockLeave
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.bootCount
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class BackgroundJobNotificationDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Before fun spaceSyntheticNotifications() { Thread.sleep(1_500) }

    private fun findNotice(fixture: BackgroundActivityFixture, tag: String, condition: (Notification) -> Boolean): Notification? {
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            val found = fixture.manager.activeNotifications.firstOrNull {
                (it.tag == tag || it.tag == jobEndTag(tag)) && it.id == 3 && condition(it.notification)
            }?.notification
            if (found != null) return found
            Thread.sleep(20)
        }
        return null
    }

    @Test fun jobWorkingPushPostsWhileBeaconIsOpenAndSurvivesLeaving() {
        BackgroundActivityFixture(app).use { fixture ->
            val background = "bg-" + fixture.activity
            fixture.rememberActivity(background)
            val start = System.currentTimeMillis() - 65_000
            val expires = System.currentTimeMillis() / 1000 + 3600
            app.calls.uiVisible = true
            val data = fixture.data("working", "job-working-${fixture.event}") + mapOf(
                "activity_ref" to background, "created_at" to (start / 1000).toString(), "expires_at" to expires.toString())
            assertNotNull("the authenticated title read is queued", receivePush(app, data, null, deferPreview = true))
            val tag = activityTag(fixture.source, background)
            val posted = checkNotNull(findNotice(fixture, tag) { it.extras.getString("native_kind") == "working" })
            assertTrue(posted.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            assertEquals(start / 1000 * 1000, posted.`when`)
            app.calls.uiVisible = false
            Thread.sleep(150)
            assertNotNull("the Working notice stays after leaving Beacon", findNotice(fixture, tag) { it.extras.getString("native_kind") == "working" })
        }
    }

    @Test fun jobEndPushShowsTheResultWithNoPriorWorkingNotice() {
        BackgroundActivityFixture(app).use { fixture ->
            val background = "bg-" + fixture.activity
            fixture.rememberActivity(background)
            val ended = System.currentTimeMillis()
            val start = ended - 185 * 60_000L
            val expires = ended / 1000 + 86_400
            app.calls.uiVisible = false
            val data = fixture.data("activity_end", "job-end-${fixture.event}") + mapOf(
                "activity_ref" to background, "created_at" to (start / 1000).toString(),
                "ended_at" to (ended / 1000).toString(), "expires_at" to expires.toString(), "outcome" to "failed")
            assertNotNull("the authenticated title fetch is queued", receivePush(app, data, null, deferPreview = true))
            val notice = checkNotNull(findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_kind") == "ended" })
            assertEquals("Failed \u00b7 3 h 5 min", notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals("Open Beacon to review.", notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(0, notice.flags and Notification.FLAG_ONGOING_EVENT)
        }
    }

    @Test fun jobEndUsesTheAuthenticatedChatTitleAndKeepsThePublicVersionGeneric() {
        BackgroundActivityFixture(app).use { fixture ->
            val background = "bg-" + fixture.activity
            fixture.rememberActivity(background)
            val ended = System.currentTimeMillis()
            val start = ended - 185 * 60_000L
            val route = json("conversation_ref" to fixture.conversationRef, "session_id" to fixture.chat.session,
                "chat_title" to "Synthetic chat title", "created_at" to (start / 1000).toString(),
                "ended_at" to (ended / 1000).toString(), "outcome" to "failed")
            presentNativeActivity(app, fixture.source, fixture.event, background, "activity_end", ended / 1000 + 86_400,
                route, createdAt = start, outcome = "failed", messageText = true)
            val notice = checkNotNull(findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_kind") == "ended" })
            assertEquals("Synthetic chat title", notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals("Open Beacon to review.", notice.publicVersion?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertEquals("Beacon activity", notice.publicVersion?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        }
    }

    /** Live, 28 Dec: "Done" stood in the shade for a day although its chat was open when the job ended, and stayed when the chat was opened. */
    @Test fun aJobsEndLeavesTheShadeOnceItsChatIsReadAndNeverComesWhileItIsOpen() {
        BackgroundActivityFixture(app).use { fixture ->
            val route = json("conversation_ref" to fixture.conversationRef, "session_id" to fixture.chat.session, "chat_title" to "Synthetic chat title")
            fun end(name: String) = "$name-${fixture.activity}".also { job ->
                fixture.rememberActivity(job)
                presentNativeActivity(app, fixture.source, "$name-${fixture.event}", job, "activity_end", System.currentTimeMillis() / 1000 + 86_400, route, outcome = "done", messageText = true)
            }
            val tag = activityTag(fixture.source, end("bg-away"))
            assertNotNull(findNotice(fixture, tag) { it.extras.getString("native_kind") == "ended" })
            cancelReadReplies(app, fixture.chat)
            val gone = System.currentTimeMillis() + 5_000
            while (fixture.manager.activeNotifications.any { it.tag == jobEndTag(tag) } && System.currentTimeMillis() < gone) Thread.sleep(20)
            assertTrue("the read chat took its job's end along", fixture.manager.activeNotifications.none { it.tag == jobEndTag(tag) })
            val before = ShownChat.scope
            try {
                ShownChat.scope = fixture.chat
                val open = activityTag(fixture.source, end("bg-open"))
                Thread.sleep(500)
                assertTrue("the open chat shows it itself", fixture.manager.activeNotifications.none { it.tag == jobEndTag(open) })
            } finally { ShownChat.scope = before }
        }
    }

    @Test fun aJobThatEndsLeavesTheOtherJobsClockInEveryChat() {
        BackgroundActivityFixture(app).use { fixture ->
            val now = System.currentTimeMillis()
            fun show(chat: Int, job: String, kind: String): String {
                val activity = "bg-$job-$chat-${fixture.activity}"
                fixture.rememberActivity(activity)
                presentNativeActivity(app, fixture.source, "$activity-$kind", activity, kind, now / 1000 + 3600,
                    json("conversation_ref" to "${fixture.conversationRef}-$chat", "ended_at" to now / 1000), createdAt = now - 720_000, outcome = "done")
                Thread.sleep(300)
                return activityTag(fixture.source, activity)
            }
            fun shown(tag: String, kind: String) = findNotice(fixture, tag) { it.extras.getString("native_kind") == kind }
            val chats = (1..5).map { chat -> show(chat, "first", "working") to show(chat, "second", "working") }
            assertEquals("every job has its clock", List(10) { true }, chats.flatMap { listOf(it.first, it.second) }.map { shown(it, "working") != null })
            chats.indices.forEach { show(it + 1, "first", "activity_end") }
            Thread.sleep(500)
            assertEquals("the job that still runs keeps its clock", List(5) { true }, chats.map { shown(it.second, "working") != null })
            assertEquals("the job that ended shows its result", List(5) { true }, chats.map { shown(it.first, "ended") != null })
        }
    }

    @Test fun jobOutcomesUseTheirOwnWords() {
        BackgroundActivityFixture(app).use { fixture ->
            val now = System.currentTimeMillis()
            val start = now - 65_000
            val cases = listOf("done" to "Done", "failed" to "Failed", "stopped" to "Stopped", "ended" to "Ended")
            cases.forEachIndexed { index, (outcome, word) ->
                val background = "bg-$outcome-${fixture.activity}"
                fixture.rememberActivity(background)
                presentNativeActivity(app, fixture.source, fixture.event + "-$index", background, "activity_end", now / 1000 + 86_400,
                    createdAt = start, outcome = outcome)
                val notice = checkNotNull(findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_kind") == "ended" })
                assertTrue(notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString().startsWith(word))
            }
        }
    }

    @Test fun jobRunningClockShowsTheChatTitleUnderTheMessageTextSwitch() {
        BackgroundActivityFixture(app).use { fixture ->
            val now = System.currentTimeMillis()
            val first = "bg-first-${fixture.activity}"
            val second = "bg-second-${fixture.activity}"
            fixture.rememberActivity(first); fixture.rememberActivity(second)
            presentNativeActivity(app, fixture.source, fixture.event + "-first", first, "working", now / 1000 + 3600,
                json("conversation_ref" to fixture.conversationRef, "chat_title" to "First build chat"), createdAt = now - 90_000, messageText = true)
            presentNativeActivity(app, fixture.source, fixture.event + "-second", second, "working", now / 1000 + 3600,
                json("conversation_ref" to fixture.conversationRef, "chat_title" to "Second build chat"), createdAt = now - 90_000, messageText = true)
            val firstNotice = checkNotNull(findNotice(fixture, activityTag(fixture.source, first)) { it.extras.getString("native_kind") == "working" })
            val secondNotice = checkNotNull(findNotice(fixture, activityTag(fixture.source, second)) { it.extras.getString("native_kind") == "working" })
            assertEquals("First build chat", firstNotice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals("Second build chat", secondNotice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        }
    }

    @Test fun jobResultHidesTheChatTitleWhenMessageTextIsOff() {
        BackgroundActivityFixture(app).use { fixture ->
            fixture.setAlertMessageText(false)
            val background = "bg-private-${fixture.activity}"
            fixture.rememberActivity(background)
            val ended = System.currentTimeMillis()
            val start = ended - 120_000
            val route = json("conversation_ref" to fixture.conversationRef, "session_id" to fixture.chat.session,
                "chat_title" to "Private build chat", "created_at" to (start / 1000).toString(),
                "ended_at" to (ended / 1000).toString(), "outcome" to "failed")
            presentNativeActivity(app, fixture.source, fixture.event + "-private", background, "activity_end",
                ended / 1000 + 86_400, route, createdAt = start, outcome = "failed")
            val notice = checkNotNull(findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_kind") == "ended" })
            assertEquals("Open Beacon to review.", notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        }
    }

    @Test fun theFirstDoneIsNotAnUpdateEvenDuringABurst() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val activity = "bg-${fixture.activity}"
            val event = "settled-${fixture.event}"
            val tag = activityTag(fixture.source, activity)
            val now = System.currentTimeMillis()
            fixture.rememberActivity(activity)
            fixture.clock(activity, now - 120_000)
            assertNotNull(findNotice(fixture, tag) { it.extras.getString("native_kind") == "working" })
            repeat(8) { fixture.clock(activity, now - 120_000) }
            val route = json("session_id" to fixture.chat.session, "ended_at" to now / 1000)
            fun done() = presentNativeActivity(app, fixture.source, event, activity, "activity_end", now / 1000 + 600,
                route = route, createdAt = now - 120_000, outcome = "done")
            done()
            assertNotNull(findNotice(fixture, tag) { it.extras.getString("native_end_event") == event })
            fixture.await { fixture.manager.activeNotifications.none { it.tag == tag } }
            done()
            assertEquals(1, fixture.manager.activeNotifications.count { it.notification.extras.getString("native_end_event") == event })
            cancelReadReplies(app, fixture.chat)
            fixture.await { fixture.manager.activeNotifications.none { it.tag == jobEndTag(tag) } }
            done()
            assertNull(findNotice(fixture, tag) { it.extras.getString("native_end_event") == event })
        }
    }

    @Test fun jobResultTapCarriesTheResultEventAfterWorking() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val background = "bg-tap-${fixture.activity}"
            fixture.rememberActivity(background)
            val start = System.currentTimeMillis() - 120_000
            val workEvent = fixture.event + "-work"
            val resultEvent = fixture.event + "-result"
            presentNativeActivity(app, fixture.source, workEvent, background, "working",
                System.currentTimeMillis() / 1000 + 600, createdAt = start)
            assertNotNull(findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_kind") == "working" })
            val ended = System.currentTimeMillis()
            val route = json("conversation_ref" to fixture.conversationRef, "session_id" to fixture.chat.session,
                "created_at" to (start / 1000).toString(), "ended_at" to (ended / 1000).toString(), "outcome" to "failed")
            presentNativeActivity(app, fixture.source, resultEvent, background, "activity_end",
                ended / 1000 + 86_400, route, createdAt = start, outcome = "failed")
            val notice = checkNotNull(findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_kind") == "ended" })
            assertEquals(resultEvent, notice.extras.getString("native_event"))
        }
    }

    @Test fun jobMinutesUseHermesTimesWhenBothAreInThePhonesFuture() {
        BackgroundActivityFixture(app).use { fixture ->
            val background = "bg-skew-${fixture.activity}"
            fixture.rememberActivity(background)
            val now = System.currentTimeMillis()
            val start = (now + 120_000) / 1000 * 1000
            val ended = start + 12 * 60_000
            val route = json("conversation_ref" to fixture.conversationRef, "session_id" to fixture.chat.session,
                "created_at" to (start / 1000).toString(), "ended_at" to (ended / 1000).toString(), "outcome" to "failed")
            presentNativeActivity(app, fixture.source, fixture.event + "-skew", background, "activity_end",
                now / 1000 + 86_400, route, createdAt = start, outcome = "failed")
            val notice = checkNotNull(findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_kind") == "ended" })
            assertEquals("Failed \u00b7 12 min", notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        }
    }

    private fun title(notice: Notification) = notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun text(notice: Notification) = notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    /** The clock and, two minutes on, the "failed" result of one job, as Keep connected posts them from one answer. */
    private fun BackgroundActivityFixture.clock(background: String, start: Long) = presentNativeActivity(app, source, "$event-clock", background,
        "working", System.currentTimeMillis() / 1000 + 3600, createdAt = start)
    private fun BackgroundActivityFixture.failed(background: String, start: Long) = presentNativeActivity(app, source, "settled-$event-clock", background,
        "activity_end", System.currentTimeMillis() / 1000 + 86_400, json("conversation_ref" to conversationRef, "created_at" to (start / 1000).toString(),
            "ended_at" to (start / 1000 + 720).toString()), createdAt = start, outcome = "failed")
    /** What the clock's own detail read posts once Hermes has settled its row (NotificationPreviewJob). */
    private fun BackgroundActivityFixture.lateClockDetail(background: String) = presentNativeActivity(app, source, "$event-clock", background,
        "activity_end", System.currentTimeMillis() / 1000 + 3600)

    @Test fun aLateDetailOfTheClockLeavesTheRealResult() {
        BackgroundActivityFixture(app).use { fixture ->
            val background = "bg-late-${fixture.activity}"
            val tag = activityTag(fixture.source, background)
            fixture.rememberActivity(background)
            val start = System.currentTimeMillis() / 1000 * 1000 - 720_000
            fixture.clock(background, start)
            assertNotNull(findNotice(fixture, tag) { it.extras.getString("native_kind") == "working" })
            fixture.failed(background, start)
            assertNotNull("the result is shown", findNotice(fixture, tag) { title(it) == "Failed \u00b7 12 min" })
            fixture.lateClockDetail(background)
            Thread.sleep(800)
            assertEquals("Failed \u00b7 12 min", title(checkNotNull(findNotice(fixture, tag) { true })))
        }
    }

    @Test fun aLateDetailOfTheClockBringsNothingBackAfterTheResultWasSwipedAway() {
        BackgroundActivityFixture(app).use { fixture ->
            val background = "bg-swiped-${fixture.activity}"
            val tag = activityTag(fixture.source, background)
            fixture.rememberActivity(background)
            val start = System.currentTimeMillis() / 1000 * 1000 - 720_000
            fixture.clock(background, start)
            assertNotNull(findNotice(fixture, tag) { it.extras.getString("native_kind") == "working" })
            fixture.failed(background, start)
            checkNotNull(findNotice(fixture, tag) { title(it).startsWith("Failed") }).deleteIntent.send()
            fixture.await { fixture.manager.activeNotifications.none { it.tag == jobEndTag(tag) } }
            fixture.lateClockDetail(background)
            Thread.sleep(800)
            assertTrue("nothing comes back", fixture.manager.activeNotifications.none { it.tag == tag || it.tag == jobEndTag(tag) })
        }
    }

    @Test fun aClockThatArrivesAfterItsResultDoesNotStart() {
        BackgroundActivityFixture(app).use { fixture ->
            val background = "bg-order-${fixture.activity}"
            val tag = activityTag(fixture.source, background)
            fixture.rememberActivity(background)
            val start = System.currentTimeMillis() / 1000 * 1000 - 720_000
            fixture.failed(background, start)
            assertNotNull(findNotice(fixture, tag) { title(it) == "Failed \u00b7 12 min" })
            fixture.clock(background, start)
            Thread.sleep(800)
            assertEquals("Failed \u00b7 12 min", title(checkNotNull(findNotice(fixture, tag) { true })))
        }
    }

    @Test fun aReplyAndItsJobsInOneChatKeepTheirOwnNotices() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            fixture.setAlertMessageText(true)
            val now = System.currentTimeMillis() / 1000 * 1000
            fun show(activity: String, kind: String, title: String, outcome: String = "unknown", own: Boolean = false): String {
                fixture.rememberActivity(activity)
                presentNativeActivity(app, fixture.source, "$activity-$kind", activity, kind, now / 1000 + 3600,
                    json("conversation_ref" to fixture.conversationRef, "session_id" to fixture.chat.session, "chat_title" to title, "ended_at" to now / 1000),
                    ownTurn = own, createdAt = now - 720_000, outcome = outcome, messageText = true)
                return activityTag(fixture.source, activity)
            }
            fun shown(tag: String, words: String) = assertNotNull("$words is shown", findNotice(fixture, tag) { text(it) == words || title(it) == words })
            val asked = "${fixture.activity}-ask"
            fun replyClock(prompt: String?) = assertNotNull("the reply keeps its own clock", findNotice(fixture, fixture.nativeTag) {
                it.extras.getString("native_kind") == "working" && it.extras.getString("native_activity") == fixture.activity &&
                    it.extras.getString("native_prompt_activity") == prompt })
            show(fixture.activity, "working", "", own = true)
            replyClock(null)
            val first = show("bg-first-${fixture.activity}", "working", "First job")
            val second = show("bg-second-${fixture.activity}", "working", "Second job")
            shown(second, "Second job"); shown(first, "First job"); replyClock(null)
            show(asked, "approval", "")
            replyClock(asked)
            shown(first, "First job"); shown(second, "Second job")
            show(asked, "activity_end", "")
            replyClock(null)
            show("bg-first-${fixture.activity}", "activity_end", "First job", outcome = "failed")
            shown(first, "Failed \u00b7 12 min")
            val third = show("bg-third-${fixture.activity}", "working", "Third job")
            show(fixture.activity, "working", "", own = true)
            shown(third, "Third job")
            Thread.sleep(500)
            shown(first, "Failed \u00b7 12 min"); shown(second, "Second job"); replyClock(null)
        }
    }

    /** This phone signed in to a synthetic Hermes that serves the notices of [source] and takes their answers. */
    private fun withHermes(source: String, body: (hermes: NativeExperienceFixture, fixture: BackgroundActivityFixture) -> Unit) {
        val hermes = NativeExperienceFixture()
        val scope = hermes.scope
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val oldBinding = prefs.getString(key, null)
        val oldAuth = app.auth.read(scope.origin)
        val oldFactory = KeepConnectedService.clientFactoryForTest
        try {
            BackgroundActivityFixture(app).use { fixture ->
                app.calls.uiVisible = false
                fixture.setAlertMessageText(true)
                app.auth.write(hermes.client.auth.copy(bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
                KeepConnectedService.clientFactoryForTest = { current, store -> hermes.clientFor(current, store) }
                val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile,
                    "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard", "target" to "fixture-target")
                assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
                body(hermes, fixture)
            }
        } finally {
            cancelNativeActivities(app, source)
            KeepConnectedService.clientFactoryForTest = oldFactory
            prefs.edit().putString(key, oldBinding).commit()
            app.auth.write(oldAuth)
        }
    }

    @Test fun anUnboundJobEndWaitsForItsChatWhenBeaconIsInFront() = foregroundJobEnd(detailExists = true)

    @Test fun anUnboundJobEndUsesTheGenericResultIfDetailFails() = foregroundJobEnd(detailExists = false)

    private fun foregroundJobEnd(detailExists: Boolean) = withHermes("synthetic-job-deferred-source") { hermes, fixture ->
        val source = "synthetic-job-deferred-source"
        val activity = "bg-deferred-${fixture.activity}"
        val now = System.currentTimeMillis() / 1000
        val route = hermes.emitTaskResult(conversationId = "chat-b").apply {
            put("source_ref", source); put("kind", "activity_end"); put("activity_ref", activity)
            put("state", "ended"); put("outcome", "done"); put("expires_at", now + 600)
        }
        val event = if (detailExists) route.string("event_id") else "missing-${fixture.event}"
        val data = mapOf("source_ref" to source, "event_id" to event, "kind" to "activity_end", "activity_ref" to activity,
            "conversation_ref" to route.string("conversation_ref"), "outcome" to "done", "expires_at" to "${now + 600}")
        val before = ShownChat.scope
        try {
            fixture.setAlertMessageText(false)
            app.calls.uiVisible = true
            ShownChat.scope = hermes.scope.session("chat-b")
            val preview = requireNotNull(receivePush(app, data, null, deferPreview = true))
            val tag = activityTag(source, activity)
            assertNull("No generic result may precede the detail", findNotice(fixture, tag) { true })
            runBlocking { refreshNotificationPreviewInline(app, source, event, preview.conversation, preview.kind,
                activity = activity, jobEnd = preview.jobEnd) }
            if (detailExists) assertNull("The open chat shows the result itself", findNotice(fixture, tag) { true })
            else assertEquals("Open Beacon to review.", text(checkNotNull(findNotice(fixture, tag) { true })))
        } finally { ShownChat.scope = before }
    }

    @Test fun aJobReadUsesMessageTextAtPosting() = withHermes("synthetic-job-settings-source") { hermes, fixture ->
        val source = "synthetic-job-settings-source"
        val background = "bg-settings-${fixture.activity}"
        val route = hermes.emitTaskResult(conversationId = "chat-b").apply {
            put("source_ref", source); put("kind", "activity_end"); put("activity_ref", background); put("state", "ended"); put("outcome", "failed")
            put("chat_title", "Private job title"); put("expires_at", System.currentTimeMillis() / 1000 + 600)
        }
        val prefs = runBlocking { app.preferences.data.first() }
        val assistantProfile = stringPreferencesKey("assistant_profile")
        val assistantName = stringPreferencesKey("assistant_name")
        runBlocking { app.preferences.edit { it[assistantProfile] = hermes.scope.profile; it[assistantName] = "Synthetic assistant" } }
        val cacheRead = java.util.concurrent.CountDownLatch(1)
        val releaseCache = java.util.concurrent.CountDownLatch(1)
        val oldReader = app.cache.readKindsForTest
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == hermes.scope && BEACON_SESSION_CACHE_KIND in kinds) {
                cacheRead.countDown()
                releaseCache.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val result = java.util.concurrent.FutureTask {
            runBlocking { refreshNotificationPreview(app, source, route.string("event_id"), route.string("conversation_ref"), "activity_end", activity = background) }
        }
        Thread(result).start()
        try {
            assertTrue("the detail arrived and the assistant's saved chat is being read", cacheRead.await(5, java.util.concurrent.TimeUnit.SECONDS))
            fixture.setAlertMessageText(false)
        } finally {
            releaseCache.countDown()
            try { result.get(6, java.util.concurrent.TimeUnit.SECONDS) }
            finally {
                app.cache.readKindsForTest = oldReader
                runBlocking { app.preferences.edit {
                    prefs[assistantProfile]?.let { value -> it[assistantProfile] = value } ?: it.remove(assistantProfile)
                    prefs[assistantName]?.let { value -> it[assistantName] = value } ?: it.remove(assistantName)
                } }
            }
        }
        val posted = checkNotNull(findNotice(fixture, activityTag(source, background)) { it.extras.getString("native_kind") == "ended" })
        assertEquals("Open Beacon to review.", text(posted))
        fixture.setAlertMessageText(true)
        val visibleBackground = "$background-visible"
        val visibleRoute = hermes.emitTaskResult(conversationId = "chat-b").apply {
            put("source_ref", source); put("kind", "activity_end"); put("activity_ref", visibleBackground); put("state", "ended")
            put("outcome", "failed"); put("chat_title", "Private job title"); put("expires_at", System.currentTimeMillis() / 1000 + 600)
        }
        runBlocking { refreshNotificationPreview(app, source, visibleRoute.string("event_id"), visibleRoute.string("conversation_ref"), "activity_end", activity = visibleBackground) }
        assertEquals("Private job title", text(checkNotNull(findNotice(fixture, activityTag(source, visibleBackground)) { it.extras.getString("native_kind") == "ended" })))
    }

    @Test fun aJobInTheAssistantsOwnChatIsNamedAfterTheAssistant() = withHermes("synthetic-job-source") { hermes, fixture ->
        val source = "synthetic-job-source"
        val scope = hermes.scope
        fun named(kind: String, assistantChat: Boolean): String {
            val background = "bg-" + java.util.UUID.randomUUID().toString().replace("-", "")
            val now = System.currentTimeMillis() / 1000
            val route = hermes.emitTaskResult(conversationId = "chat-b").apply {
                put("source_ref", source); put("kind", kind); put("activity_ref", background); put("state", "pending")
                put("assistant_chat", assistantChat); put("chat_title", "hi"); put("created_at", now - 720); put("expires_at", now + 3600)
                if (kind == "activity_end") { put("outcome", "done"); put("ended_at", now) }
            }
            assertTrue(runBlocking { refreshNotificationPreviewInline(app, source, route.string("event_id"), route.string("conversation_ref"), kind, activity = background) })
            return text(checkNotNull(findNotice(fixture, activityTag(source, background)) { true }) { "The $kind notice was not posted" })
        }
        // The phone's saved assistant and Beacon chat decide the title, so the case sets its own and puts the old ones back.
        val profileKey = stringPreferencesKey("assistant_profile")
        val nameKey = stringPreferencesKey("assistant_name")
        val saved = runBlocking { app.preferences.data.first() }
        val chat = scope.copy(session = "")
        val beaconChat = runBlocking { app.cache.beaconChat(scope) }
        val assistant = "Synthetic assistant"
        try {
            runBlocking {
                app.preferences.edit { it[profileKey] = scope.profile; it[nameKey] = assistant }
                app.cache.delete(chat, BEACON_SESSION_CACHE_KIND)
            }
            for (kind in listOf("working", "activity_end")) {
                assertEquals("$kind in the assistant's own chat", assistant, named(kind, assistantChat = true))
                assertEquals("$kind in another chat", "hi", named(kind, assistantChat = false))
            }
        } finally {
            runBlocking {
                app.preferences.edit { values ->
                    values.remove(profileKey)
                    values.remove(nameKey)
                    saved[profileKey]?.let { values[profileKey] = it }
                    saved[nameKey]?.let { values[nameKey] = it }
                }
                beaconChat?.let { app.cache.write(chat, BEACON_SESSION_CACHE_KIND, it, protected = true) }
            }
        }
    }

    private class Beside(val hermes: NativeExperienceFixture, val fixture: BackgroundActivityFixture, val source: String, val turn: String,
                         val ask: String, val job: String, val event: String, val expires: Long, val words: String)

    /** An approval that waits, alone or in its reply's clock ([replyClock]), and then the clock of a job in the same chat. */
    private fun besideAJob(replyClock: Boolean = false, body: Beside.() -> Unit) {
        val source = "synthetic-beside-source"
        withHermes(source) { hermes, fixture ->
            val turn = "turn-" + java.util.UUID.randomUUID().toString().replace("-", "")
            val ask = "$turn-ask"
            val job = "bg-$turn"
            val expires = System.currentTimeMillis() / 1000 + 600
            val route = hermes.emitTaskResult(conversationId = "chat-b").apply {
                put("source_ref", source); put("kind", "approval"); put("activity_ref", ask); put("state", "pending"); put("expires_at", expires)
                put("request_id", "synthetic-question"); put("preview", json("complete" to true, "title" to "Approval needed", "body" to "Run the synthetic build?"))
                put("actions", org.json.JSONArray().put(json("label" to "Allow once", "value" to "once")).put(json("label" to "Deny", "value" to "deny")))
            }
            if (replyClock) {
                presentNativeActivity(app, source, "$turn-working", turn, "working", expires, json("session_id" to "chat-b"), ownTurn = true, createdAt = System.currentTimeMillis() - 180_000)
                assertNotNull("the reply's clock", findNotice(fixture, activityTag(source, turn)) { true })
            }
            presentNativeActivity(app, source, route.string("event_id"), ask, "approval", expires, route, messageText = true)
            val words = text(checkNotNull(findNotice(fixture, activityTag(source, if (replyClock) turn else ask)) { it.actions?.size == 2 }) { "The approval card was not posted" })
            presentNativeActivity(app, source, "$job-working", job, "working", expires, json("session_id" to "chat-b", "chat_title" to "Synthetic build"),
                createdAt = System.currentTimeMillis() - 120_000, messageText = true)
            assertNotNull("the job has a notice", findNotice(fixture, activityTag(source, job)) { true })
            Beside(hermes, fixture, source, turn, ask, job, route.string("event_id"), expires, words).body()
        }
    }
    private fun Beside.card(owner: String) = findNotice(fixture, activityTag(source, owner)) {
        it.extras.getString("native_prompt_activity") == ask && text(it) == words && it.actions?.size == 2 }
    private fun Beside.jobClock() = findNotice(fixture, activityTag(source, job)) {
        text(it) == "Synthetic build" && it.extras.getString("native_prompt_activity").isNullOrBlank() }

    @Test fun anApprovalBesideAJobJoinsItsReplyNotTheJob() = besideAJob {
        assertNotNull("the approval keeps its own card", card(ask))
        assertNotNull("the job keeps its own words", jobClock())
        presentNativeActivity(app, source, "$turn-working", turn, "working", expires, json("session_id" to "chat-b"), ownTurn = true, createdAt = System.currentTimeMillis() - 180_000)
        assertNotNull("the approval joins its reply's clock", card(turn))
        assertNotNull("the job still keeps its own words", jobClock())
    }

    @Test fun anApprovalInItsReplysClockStaysThereWhenAJobStarts() = besideAJob(replyClock = true) {
        assertNotNull("the approval stays in its reply's clock", card(turn))
        assertNotNull("the job keeps its own words", jobClock())
    }

    @Test fun anAnswerFromTheShadeReachesTheQuestionBesideAJob() = besideAJob {
        val shown = fixture.manager.activeNotifications.single { it.id == 3 && it.notification.extras.getString("native_prompt_activity") == ask }.notification
        shown.actions.first().actionIntent.send()
        fun answers() = hermes.requests.filter { it.string("method") == "POST" && it.string("path").endsWith("/answer") }
        val deadline = System.currentTimeMillis() + 15_000
        while (answers().isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(25)
        val sent = answers().single()
        assertTrue("the answer goes to its own question", sent.string("path").endsWith("/$event/answer"))
        assertEquals("synthetic-question", sent.getJSONObject("body").string("request_id"))
        assertEquals("once", sent.getJSONObject("body").string("answer"))
        assertNotNull("the job keeps its own words", jobClock())
    }

    @Test fun swipingAJobAwayLeavesTheApprovalCard() = besideAJob {
        // Android takes the swiped notice away itself and then tells Beacon.
        val tag = activityTag(source, job)
        val swiped = checkNotNull(findNotice(fixture, tag) { true })
        fixture.manager.cancel(tag, 3)
        swiped.deleteIntent.send()
        Thread.sleep(800)
        assertTrue("the swiped job is gone", fixture.manager.activeNotifications.none { it.tag == tag })
        assertNotNull("the approval card stays", card(ask))
    }

    @Test fun beaconsLockTakesTheChatTitleOffAJobsResult() {
        val oldChoice = LockLeaveStore.choice(app)
        val oldLeave = LockLeaveStore.read(app)
        val oldLocked = LockLeaveStore.locked
        try {
            BackgroundActivityFixture(app).use { fixture ->
                fixture.setAlertMessageText(true)
                LockLeaveStore.locked = false
                LockLeaveStore.writeChoice(app, "off")
                val now = System.currentTimeMillis() / 1000 * 1000
                fun result(background: String, event: String): Notification {
                    fixture.rememberActivity(background)
                    presentNativeActivity(app, fixture.source, event, background, "activity_end", now / 1000 + 86_400,
                        json("conversation_ref" to fixture.conversationRef, "chat_title" to "Private build chat",
                            "created_at" to now / 1000 - 720, "ended_at" to now / 1000), createdAt = now - 720_000, outcome = "failed", messageText = true)
                    return checkNotNull(findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_event") == event })
                }
                val before = "bg-before-${fixture.activity}"
                assertEquals("Private build chat", text(result(before, fixture.event + "-before")))
                LockLeaveStore.writeChoice(app, "1m")
                LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
                LockDueNotices.due(app)
                val covered = checkNotNull(findNotice(fixture, activityTag(fixture.source, before)) { text(it) == "Open Beacon to review." }) { "the title stayed readable" }
                assertEquals("Failed \u00b7 12 min", title(covered))
                assertEquals("no Review button", 0, covered.actions?.size ?: 0)
                val during = result("bg-during-${fixture.activity}", fixture.event + "-during")
                assertEquals("Failed \u00b7 12 min", title(during))
                assertEquals("Open Beacon to review.", text(during))
            }
        } finally {
            LockLeaveStore.writeChoice(app, oldChoice)
            app.getSharedPreferences("beacon-lock", android.content.Context.MODE_PRIVATE).edit().apply { if (oldLeave == null) { remove("left_at"); remove("left_boot") } }.commit()
            oldLeave?.let { LockLeaveStore.write(app, it) }
            LockLeaveStore.locked = oldLocked
        }
    }

    @Test fun redFailedJobAfterPhoneReply() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val phoneStart = System.currentTimeMillis() - 120_000
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working",
                System.currentTimeMillis() / 1000 + 300, ownTurn = true, createdAt = phoneStart)
            assertNotNull("the phone reply must show Working on both apps",
                findNotice(fixture, fixture.nativeTag) { it.extras.getString("native_kind") == "working" })

            val background = "bg-" + fixture.activity
            fixture.rememberActivity(background)
            val ended = System.currentTimeMillis()
            val start = ended - 90_000
            val route = json("conversation_ref" to fixture.conversationRef, "session_id" to fixture.chat.session,
                "chat_title" to "Synthetic chat title", "created_at" to (start / 1000).toString(),
                "ended_at" to (ended / 1000).toString(), "outcome" to "failed")
            presentNativeActivity(app, fixture.source, fixture.event + "-job", background, "activity_end",
                ended / 1000 + 86_400, route, createdAt = start, outcome = "failed")
            val result = findNotice(fixture, activityTag(fixture.source, background)) { it.extras.getString("native_kind") == "ended" }
            assertNotNull("old app must show a Failed result", result)
            assertTrue(result!!.extras.getCharSequence(Notification.EXTRA_TITLE).toString().startsWith("Failed"))
        }
    }
}
