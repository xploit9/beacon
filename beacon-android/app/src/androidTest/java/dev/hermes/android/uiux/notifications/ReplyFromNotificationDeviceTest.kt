package dev.hermes.android.uiux.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.BeaconApplication
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.agentphone.AgentApprovals
import dev.hermes.android.agentphone.AgentPhoneLogActivity
import dev.hermes.android.agentphone.ApprovalLink
import dev.hermes.android.core.copy
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.preferences
import dev.hermes.android.data.AgentPhoneAnswer
import dev.hermes.android.data.AgentPhoneEndpoint
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.changeBox
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.push.persistPushBindings
import dev.hermes.android.push.receivePush
import dev.hermes.android.push.refreshNotificationPreview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * Reply from the notification, on the emulator, against the synthetic Hermes fixture only: the Reply action appears on a chat's reply
 * notice and on nothing else, a reply goes to that notice's own chat and the notice then reads Sent, a failed send keeps the text for one
 * tap, a notice of another owner or profile sends nothing, and the answer takes the place of the Sent notice.
 */
class ReplyFromNotificationDeviceTest {
    private val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val fixture = NativeExperienceFixture()
    private val scope = fixture.scope
    private val pushPrefs = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
    private val previousAuth = app.auth.read(scope.origin)
    private val previousBeaconChat = runBlocking { app.cache.read(scope, "beacon-session") }
    private val previousDraft = runBlocking { app.cache.read(scope.session("chat-a"), "draft") }
    private val previousGlances = runBlocking { app.cache.read(scope, "chat-glances") }
    private val account = scope.copy(profile = "", session = "")
    private val previousProfiles = runBlocking { app.cache.read(account, dev.hermes.android.ui.GLANCE_PROFILES_KIND) }
    private val previousPrefs = runBlocking { app.preferences.data.first() }
    private val bindingKeys = mutableListOf<String>()
    private val tags = mutableListOf<String>()

    @Test fun scheduledResultOffersReplyOpenThreadAndRunAgain() {
        val event = scheduled()
        await("scheduled actions") { titles(event).contains("Run again") }
        val notice = requireNotNull(shown(event))
        assertEquals("Morning summary", notice.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(listOf("Reply", "Open thread", "Run again"), titles(event))
        picture("409-scheduled-result")
        assertNotNull("tapping the notice opens the thread", notice.contentIntent)
        assertEquals("the car still finds Mark read", listOf("Mark read"), hidden(event))
        notice.actions.single { it.title.toString() == "Run again" }.actionIntent.send()
        await("schedule triggered") { fixture.requests.any { it.string("method") == "POST" && it.string("path") == "/api/cron/jobs/task-a/trigger" && it.string("profile") == scope.profile } }
        await("the run is no longer offered") { titles(event) == listOf("Reply", "Open thread") }
        assertEquals("a rebuilt notice keeps the car's Mark read once", listOf("Mark read"), hidden(event))
    }

    /** 300: the shade said Hermes' own English reason of a missed call back. */
    @Test fun aMissedCallBackIsToldInThePhonesWords() {
        for ((told, said) in listOf("Missed scheduled callback" to "Missed call back", "Missed scheduled callback: Standup" to "Missed call back: Standup")) {
            val event = post("task_result") { it.put("preview", json("title" to "Weekend plan", "body" to told)) }
            await("the preview of '$told'") { lineOf(event)?.let { it.contains("call") && it.contains("Standup") == told.contains("Standup") } == true }
            assertEquals(said, lineOf(event))
            assertTrue(messages(event).toString(), messages(event).none { it.contains("scheduled callback") })
        }
    }

    /** 409: the job's name is the title; the lines under it are the result and the next run. */
    @Test fun scheduledResultSaysTheJobNameOnce() {
        val event = scheduled()
        await("scheduled lines") { messages(event).any { it.contains("Next:") } }
        assertEquals("Morning summary", shown(event)!!.extras.getString(Notification.EXTRA_TITLE))
        val body = messages(event).single { it.contains("Next:") }
        assertTrue("the job's name is said again under the title: $body", body.startsWith("Dinner is booked for seven.\nNext: "))
    }

    /** 409: the button opens the thread as a tap on the notice does, and takes that notice away with it, which Android does only for the tap. */
    @Test fun openThreadOpensTheChatAndTakesOnlyThatNotice() {
        fixture.jobs["task-b"] = json("id" to "task-b", "name" to "Evening notes", "enabled" to true)
        val opened = scheduled { it.put("session_id", "chat-b").put("conversation_id", "chat-b") }
        val other = scheduled { it.put("native_job_id", "task-b").put("job_name", "Evening notes").put("session_id", "chat-other").put("conversation_id", "chat-other") }
        await("both scheduled notices") { listOf(opened, other).all { titles(it).contains("Run again") } }
        assertEquals(listOf("Reply", "Open thread", "Run again"), titles(opened))
        withBeacon { _, model ->
            fixture.incomingNotification = opened
            val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
            val watch = CoroutineScope(Dispatchers.Main).launch { model.chat.collect { if (seen.lastOrNull() != it.sessionId) seen += it.sessionId } }
            try {
                shown(opened)!!.actions.single { it.title.toString() == "Open thread" }.actionIntent.send()
                await("the opened notice is gone") { shown(opened) == null }
                await("the thread opens") { "chat-b" in seen }
                Thread.sleep(1_500) // The start that was still running must not put its own chat back over the one he tapped.
                assertTrue("the thread stays open; chats seen: $seen", onMain { model.chat.value.sessionId == "chat-b" })
            } finally { watch.cancel() }
            assertNotNull("the other job's notice stays", shown(other))
        }
    }

    /** A reply read in its chat leaves the shade, and the next one says only its own words; behind Beacon's lock nothing was read. */
    @Test fun aReplyReadInItsChatLeavesTheShadeButNotBehindTheLock() {
        val read = post()
        val other = post { it.put("session_id", "chat-b").put("conversation_id", "chat-b") }
        await("both replies") { listOf(read, other).all { titles(it).contains("Mark read") } }
        val lock = dev.hermes.android.ui.LockLeaveStore
        withBeacon { activity, model ->
            try {
                fixture.incomingNotification = read
                requireNotNull(shown(read)).contentIntent.send()
                await("the chat opens") { onMain { model.chat.value.sessionId == "chat-a" } }
                await("the reply that was read leaves the shade") { !inShade(read) }
                assertTrue("another chat's reply stays", inShade(other))
                onMain { activity.moveTaskToBack(true) }
                await("Beacon is away") { dev.hermes.android.push.ShownChat.scope == null }
                val next = post(conversation = read.string("conversation_ref"), source = read.string("source_ref")) { it.put("preview", json("title" to "Weekend plan", "body" to "The table is by the window.")) }
                await("the next reply") { messages(next).contains("The table is by the window.") }
                assertEquals("the next reply repeats words that were read", listOf("The table is by the window."), messages(next))
                onMain { lock.locked = true; true }
                app.startActivity(Intent(app, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                await("the chat is back behind the lock") { dev.hermes.android.push.ShownChat.scope?.session == "chat-a" }
                SystemClock.sleep(1_500)
                assertTrue("a reply nobody could read was taken away", inShade(next))
                onMain { lock.locked = false; true }
                await("the unlocked chat takes its reply") { !inShade(next) }
            } finally { onMain { lock.locked = false; true } }
        }
    }

    /** Finding 48: a tap on another chat's notice took the unread reply of the chat that was still open out of the shade. */
    @Test fun aTapOnAnotherChatsNoticeKeepsTheReplyOfTheChatThatWasOpen() = withBeacon { activity, model ->
        val first = post { it.put("session_id", "chat-b").put("conversation_id", "chat-b") }
        await("the first reply") { titles(first).contains("Mark read") }
        fixture.incomingNotification = first
        requireNotNull(shown(first)).contentIntent.send()
        await("the chat opens") { onMain { model.chat.value.sessionId == "chat-b" } }
        onMain { activity.moveTaskToBack(true) }
        await("Beacon is away") { dev.hermes.android.push.ShownChat.scope == null }

        val unread = post(conversation = first.string("conversation_ref"), source = first.string("source_ref")) { it.put("session_id", "chat-b").put("conversation_id", "chat-b") }
        val tapped = post()
        await("both replies") { listOf(unread, tapped).all { titles(it).contains("Mark read") } }
        fixture.incomingNotification = tapped
        fixture.restDelayMs = 1_500 // The old chat stays in front for longer than a chat needs to count as read.
        try {
            // A notice that names no chat opens it only once Hermes has answered.
            android.app.PendingIntent.getActivity(app, 48, dev.hermes.android.push.noticeIntent(app, tapped.string("source_ref"), tapped.string("event_id")),
                android.app.PendingIntent.FLAG_IMMUTABLE).send()
            await("the tapped chat opens") { dev.hermes.android.push.ShownChat.scope?.session == "chat-a" }
            SystemClock.sleep(1_500)
            assertNotNull("a reply nobody read left the shade", shown(unread))
        } finally { fixture.restDelayMs = 0 }
    }

    /** Finding 60: an answer Hermes wrote for the computer into the open, quiet chat showed there up to a minute after this phone was told of it. */
    @Test fun aReplyToldForTheOpenChatShowsThereAtOnce() = withBeacon { _, model ->
        onMain {
            BeaconViewModel::class.java.getDeclaredField("streamWatchMs").apply { isAccessible = true }.set(model, 600_000L)
            model.selectSession("chat-b"); true
        }
        await("the other chat") { dev.hermes.android.push.ShownChat.scope?.session == "chat-b" && onMain { model.chat.value.projectionReady } }
        onMain { model.selectSession("chat-a"); true }
        await("the chat") { dev.hermes.android.push.ShownChat.scope?.session == "chat-a" && onMain { model.chat.value.projectionReady } }
        SystemClock.sleep(1_500)
        fixture.saveRow("chat-a", json("role" to "user", "text" to "Asked on the computer"))
        fixture.saveRow("chat-a", json("role" to "assistant", "text" to "Answered on the computer"))
        post()
        await("the answer in the open chat", 10_000) { onMain { model.chat.value.messages.any { it.text == "Answered on the computer" } } }
    }

    /** 246: a phone task's notice says how it ended; a tap opens what the phone did, or the phone's own page when it waits to be set up. */
    @Test fun aPhoneTasksNoticeSaysHowItEndedAndLeadsThere() {
        val log = java.util.concurrent.CopyOnWriteArrayList<String>()
        AgentApprovals.testLink = ApprovalLink("notice-test-${System.nanoTime()}", object : AgentPhoneEndpoint {
            override suspend fun call(method: String, route: String, body: JSONObject?, timeoutMillis: Long): AgentPhoneAnswer {
                log += route
                return AgentPhoneAnswer(404, JSONObject())
            }
        })
        val sources = mutableListOf<String>()
        fun told(state: String, title: String, line: String): Notification {
            val event = post("agent_phone_task_done") {
                it.put("activity_ref", "phone-$state-${System.nanoTime()}")
                    .put("task", json("id" to "task-$state", "state" to state, "steps" to 14, "message" to "Approval expired."))
            }
            sources += event.string("source_ref")
            fun posted() = manager.activeNotifications.firstOrNull { it.id == 3 && it.notification.extras.getString("native_source") == event.string("source_ref") }?.notification
            await("the $state notice") { posted() != null }
            val notice = posted()!!
            assertEquals(title, notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(line, notice.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty())
            // Android 16 mutes a notice without a group as soon as another one stands.
            if (android.os.Build.VERSION.SDK_INT >= 36) assertEquals(dev.hermes.android.push.PROMPT_GROUP, notice.group)
            return notice
        }
        fun logOpen() = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<AgentPhoneLogActivity>().firstOrNull()
        try {
            withBeacon { _, model ->
                val phone = "${dev.hermes.android.data.currentAssistantName}'s phone"
                for ((state, title, line) in listOf(Triple("completed", "Done on $phone · 14 steps", "Open Beacon to see it."),
                    Triple("failed", "Couldn't finish · Open", "Approval expired."))) {
                    val notice = told(state, title, line)
                    log.clear()
                    notice.contentIntent.send()
                    await("what the phone did opens from the $state notice") { onMain { logOpen() != null } && log.any { it.startsWith("/activity") } }
                    onMain { logOpen()?.finish(); true }
                    await("Beacon is back") { onMain { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).any { it is BeaconActivity } } }
                }
                told("ready", "$phone is ready · Set it up", "").contentIntent.send()
                await("the phone's own page opens") { onMain { model.ui.value.run { tab == "More" && morePage == dev.hermes.android.ui.AGENT_PHONE_ROUTE } } }
            }
        } finally {
            sources.forEach { dev.hermes.android.push.cancelNativeActivities(app, it) }
            AgentApprovals.testLink = null
        }
    }

    private fun onMain(ready: () -> Boolean): Boolean { var result = false; InstrumentationRegistry.getInstrumentation().runOnMainSync { result = ready() }; return result }

    /** Beacon in front, on the fixture's Hermes, for [block]. */
    private fun withBeacon(block: (BeaconActivity, BeaconViewModel) -> Unit) {
        // Not startActivitySync: it waits for a still main thread, which Beacon's moving screen may never give it.
        app.startActivity(Intent(app, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var resumed: BeaconActivity? = null
        await("BeaconActivity to be RESUMED after its start", 45_000) {
            onMain { resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<BeaconActivity>().firstOrNull(); resumed != null }
        }
        val activity = requireNotNull(resumed)
        lateinit var model: BeaconViewModel
        onMain {
            model = ViewModelProvider(activity)[BeaconViewModel::class.java]
            model.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
            true
        }
        try { block(activity, model) }
        finally { onMain { model.profileSwitchClientFactoryForTest = null; activity.finish(); true } }
    }

    /** 409: Hermes answers the trigger only when the run has ended, so a job longer than a notice can wait was called a failure. */
    @Test fun runAgainOfALongJobIsNotCalledAFailure() {
        val event = scheduled()
        await("scheduled actions") { titles(event).contains("Run again") }
        fixture.jobs.getValue("task-a").put("live_execution", json("job_id" to "task-a", "status" to "running"))
        fixture.holdCronTrigger = true
        try {
            shown(event)!!.actions.single { it.title.toString() == "Run again" }.actionIntent.send()
            await("an answer on the notice", 40_000) { !titles(event).contains("Run again") || messages(event).contains("Couldn't finish. Try again.") }
            assertFalse("a running job is called a failure", messages(event).contains("Couldn't finish. Try again."))
            assertEquals(listOf("Reply", "Open thread"), titles(event))
        } finally {
            fixture.holdCronTrigger = false
        }
    }

    /** 409: a run that may have happened is not offered again. */
    @Test fun runAgainThatMayHaveRunOffersNoSecondTry() {
        val event = scheduled()
        await("scheduled actions") { titles(event).contains("Run again") }
        fixture.cronTriggerStatus = 504
        try {
            shown(event)!!.actions.single { it.title.toString() == "Run again" }.actionIntent.send()
            await("an answer on the notice", 40_000) { messages(event).any { it == "Open Beacon" || it == "Couldn't finish. Try again." } }
            assertTrue(messages(event).contains("Open Beacon"))
            assertEquals(listOf("Reply", "Open thread"), titles(event))
            picture("409-scheduled-not-known")
        } finally {
            fixture.cronTriggerStatus = 200
        }
    }

    /** The shade as the owner sees it, kept in the app's own files for the report. */
    private fun picture(name: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String) = automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).readBytes() }
        shell("cmd statusbar expand-notifications")
        SystemClock.sleep(2_000)
        val directory = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "calls-409").apply { mkdirs() }
        val bitmap = requireNotNull(automation.takeScreenshot())
        java.io.File(directory, "$name.png").outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        shell("cmd statusbar collapse")
    }

    @Test fun runAgainCanBeRetriedAfterAnOfflineFailure() {
        val event = post("task_result") { it.put("native_job_id", "task-a").put("job_name", "Morning summary") }
        val run = requireNotNull(shown(event)).actions.single { it.title.toString() == "Run again" }.actionIntent
        fixture.refuseConnection = true
        run.send()
        await("failure on notice") { androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(event)!!)?.messages?.any { it.text.toString() == "Couldn't finish. Try again." } == true }
        assertTrue(shown(event)!!.actions.any { it.title.toString() == "Run again" })
        fixture.refuseConnection = false
        run.send()
        await("schedule triggered on retry") { fixture.requests.any { it.string("method") == "POST" && it.string("path") == "/api/cron/jobs/task-a/trigger" } }
        await("successful run action removed") { shown(event)!!.actions.none { it.title.toString() == "Run again" } }
    }

    @Test fun failedRunDoesNotFollowTheNextNotice() {
        val first = post("task_result") { it.put("native_job_id", "task-a").put("job_name", "Morning summary") }
        fixture.refuseConnection = true
        shown(first)!!.actions.single { it.title.toString() == "Run again" }.actionIntent.send()
        await("failed run") { androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(first)!!)?.messages?.any { it.text.toString() == "Couldn't finish. Try again." } == true }
        fixture.refuseConnection = false
        val next = post("task_result", conversation = first.string("conversation_ref"), source = first.string("source_ref")) { it.put("native_job_id", "task-a").put("job_name", "Morning summary") }
        assertTrue(androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(next)!!)!!.messages.none { it.text.toString() == "Couldn't finish. Try again." })
        assertFalse(shown(next)!!.extras.keySet().any { it.startsWith(dev.hermes.android.push.REPLY_STATUS_PREFIX + "schedule:") })
    }

    @Test fun missingRetryClearsPlainNoticeOrCancelsBareFailure() {
        val event = post()
        fixture.refuseConnection = true
        typeReply(event, "remove plain retry")
        await("failed reply") { lineOf(event) == "Couldn't send. Open Beacon to try again." }
        val original = shown(event)!!
        val retry = original.actions.single { it.title.toString() == "Send again" }.actionIntent
        val saved = dev.hermes.android.core.Draft.decodeStored(requireNotNull(runBlocking { app.cache.read(scope.session("chat-a"), "draft") }))
        val row = saved.queued.single { it.text == "remove plain retry" }.id
        runBlocking { app.cache.changeBox(scope.session("chat-a")) { box -> box?.copy(queued = box.queued.filterNot { it.id == row }) } }
        fixture.refuseConnection = false
        fun plain(hasEvent: Boolean): Notification = androidx.core.app.NotificationCompat.Builder(app, original)
            .setContentText("Sending\u2026").setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText("Sending\u2026"))
            .build().apply { if (!hasEvent) extras.remove(dev.hermes.android.push.NOTICE_EVENT_EXTRA) }
        pace()
        manager.notify(tagOf(event), 1, plain(true))
        retry.send()
        await("generic notice restored") { lineOf(event) == "A reply is ready." }
        pace()
        manager.notify(tagOf(event), 1, plain(false))
        retry.send()
        await("bare failure cancelled") { shown(event) == null }
    }

    @Test fun noticeActionsSurviveAProfileSwitch() {
        val first = post()
        val mark = shown(first)!!.actions.single { it.title.toString() == "Mark read" }.actionIntent
        val second = post(conversation = "second-conversation")
        val reply = shown(second)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }
        val current = app.auth.read(scope.origin)
        val version = app.auth.authorityEpoch.readVersion()
        assertNotNull(runBlocking { app.auth.persistWithAdmissionIfUnchanged(current.copy(profile = "coder"), version, snapshot = true, selectProfileIf = { true }) })
        mark.send()
        await("mark read after profile switch") { shown(first) == null && runBlocking {
            app.cache.read(scope, "chat-glances")?.let { dev.hermes.android.ui.decodeGlances(scope.profile, it) }
                ?.rows?.get("${scope.profile}:chat-a")?.seen?.let { it > 0L } == true
        } }
        fixture.incomingNotification = second
        val fill = Intent()
        android.app.RemoteInput.addResultsToIntent(reply.remoteInputs, fill, Bundle().apply { putCharSequence(reply.remoteInputs.single().resultKey, "reply after switch") })
        reply.actionIntent.send(app, 0, fill)
        await("reply after profile switch") { promptSubmissions().any { it.string("text") == "reply after switch" } }
        assertTrue(fixture.requests.any { it.string("path").endsWith("/notifications/events/${second.string("event_id")}") && it.string("profile") == scope.profile })
    }

    /** Row 467: a notice from before a rename answers under the name Hermes no longer has, so what is typed in it goes nowhere. */
    // Needs PushManager.renameProfile, which 1.2.10 has not: its red run takes a later app.
    @Test fun aRenamedProfilesNoticeTakesNoReply() {
        val before = post()
        val other = post { it.put("profile", "coder") }
        await("both notices offer Reply") { listOf(before, other).all { event -> shown(event)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true } }
        app.push.renameProfile(scope, scope.copy(profile = "planner"))
        await("the renamed profile's notice is gone") { shown(before) == null }
        assertNotNull("another profile's notice stays", shown(other))
    }

    /** Row 467: Keep connected posts a notice and rings a call only for a source that is bound to its profile. Its red run takes an app with renameProfile, too. */
    @Test fun aNewProfileWithARenamedOnesNameGetsItsNoticesAgain() {
        val source = "source-default-row467"
        bindingKeys += "source:${source.digest()}"
        val renamed = scope.copy(profile = "planner")
        assertTrue(app.push.bindKeepConnectedSource(scope, source))
        val registered = post().string("source_ref")
        app.push.renameProfile(scope, renamed)
        assertEquals("planner", app.push.binding(source)?.string("profile"))
        assertTrue("the new profile's source is its own", app.push.bindKeepConnectedSource(scope, source))
        assertEquals(scope.profile, app.push.binding(source)?.string("profile"))
        assertFalse("a push registration stays with the profile it was made for", app.push.bindKeepConnectedSource(scope, registered))
    }

    @Test fun anotherProfilesScheduledNoticeHasItsOwnActions() {
        val event = post("task_result") { it.put("profile", "coder").put("native_job_id", "task-a").put("job_name", "Other profile job") }
        await("other profile actions") { shown(event)?.actions.orEmpty().map { it.title.toString() } == listOf("Reply", "Open thread", "Run again") }
        shown(event)!!.actions.last().actionIntent.send()
        await("other profile trigger") { fixture.requests.any { it.string("method") == "POST" && it.string("path") == "/api/cron/jobs/task-a/trigger" && it.string("profile") == "coder" } }
    }

    @Test fun scheduledActionsOfferFailedReplyUntilItIsSent() {
        val first = post()
        fixture.refuseConnection = true
        typeReply(first, "send the saved reply")
        await("failed reply") { lineOf(first) == "Couldn't send. Open Beacon to try again." }
        fixture.refuseConnection = false
        val next = post("task_result", conversation = first.string("conversation_ref"), source = first.string("source_ref")) {
            it.put("native_job_id", "task-a").put("job_name", "Morning summary")
        }
        await("scheduled retry actions") { shown(next)?.actions.orEmpty().map { it.title.toString() } == listOf("Send again", "Open thread", "Run again") }
        fixture.incomingNotification = first
        shown(next)!!.actions.first().actionIntent.send()
        await("scheduled actions restored") { shown(next)?.actions.orEmpty().map { it.title.toString() } == listOf("Reply", "Open thread", "Run again") }
        assertTrue(promptSubmissions().any { it.string("text") == "send the saved reply" })
        await("scheduled failure line cleared") {
            androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(next)!!)?.messages?.none { it.text.toString().contains("Couldn't send") } == true
        }
    }

    @Test fun clearingFailedReplyRestoresScheduledReplyAction() {
        val first = post()
        fixture.refuseConnection = true
        typeReply(first, "delete this reply")
        await("failed reply") { lineOf(first) == "Couldn't send. Open Beacon to try again." }
        fixture.refuseConnection = false
        val next = post("task_result", conversation = first.string("conversation_ref"), source = first.string("source_ref")) {
            it.put("native_job_id", "task-a").put("job_name", "Morning summary")
        }
        await("scheduled retry actions") { shown(next)?.actions.orEmpty().firstOrNull()?.title.toString() == "Send again" }
        val saved = dev.hermes.android.core.Draft.decodeStored(requireNotNull(runBlocking { app.cache.read(scope.session("chat-a"), "draft") }))
        val removed = saved.queued.single { it.text == "delete this reply" }
        runBlocking { app.cache.changeBox(scope.session("chat-a")) { box -> box?.copy(queued = box.queued.filterNot { it.id == removed.id }) } }
        await("scheduled reply restored") { shown(next)?.actions.orEmpty().map { it.title.toString() } == listOf("Reply", "Open thread", "Run again") }
        runBlocking { app.cache.changeBox(scope.session("chat-a")) { box -> (box ?: dev.hermes.android.core.Draft()).let { it.copy(queued = it.queued + removed) } } }
        await("scheduled retry restored after undo") { shown(next)?.actions.orEmpty().map { it.title.toString() } == listOf("Send again", "Open thread", "Run again") }
        fixture.incomingNotification = first
        shown(next)!!.actions.first().actionIntent.send()
        await("restored reply sent") { promptSubmissions().any { it.string("text") == "delete this reply" } }
    }

    @Test fun aReplyUsesAndroidMessagingStyle() {
        val event = post()
        await("reply notice") { shown(event) != null }
        assertNotNull("reply does not use MessagingStyle", androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(event)!!))
    }

    @Test fun aReplyOffersMarkRead() {
        val event = post()
        await("reply notice") { shown(event) != null }
        assertTrue("reply has no Mark read action", shown(event)!!.actions.orEmpty().any { it.title.toString() == "Mark read" })
    }

    @Test fun aReplyNamesItsConversationShortcut() {
        val event = post()
        await("reply notice") { shown(event) != null }
        assertNotNull("reply has no shortcut", shown(event)!!.shortcutId)
    }

    private fun shortcut(chat: String) = androidx.core.content.pm.ShortcutManagerCompat.getShortcuts(app, androidx.core.content.pm.ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or
        androidx.core.content.pm.ShortcutManagerCompat.FLAG_MATCH_CACHED).firstOrNull { it.id == dev.hermes.android.shortcuts.conversationShortcutId(chat) }

    /** 300: only the plugin knows that a chat of the other phone is private, and it says so with the notice. When Hermes' store could not tell it, nobody knows. */
    @Test fun aReplyInHisOtherPhonesPrivateChatKeepsThePlainLine() {
        fun reply(chat: String, private: Any) = post { it.put("session_id", chat).put("conversation_id", chat).put("private", private) }
        fun assertUnnamed(chat: String, event: JSONObject) {
            assertNull("the notice names a shortcut", shown(event)!!.shortcutId)
            assertNull("the notice carries a bubble", shown(event)!!.bubbleMetadata)
            assertNull("its title reached the icon's menu and the share sheet", shortcut(chat))
        }
        fixture.pluginMarksBusy = true // a second question would stay without an answer
        try {
            val privateChat = "private-" + java.util.UUID.randomUUID()
            val kept = reply(privateChat, true)
            assertEquals("A reply is ready.", lineOf(kept))
            assertFalse("its title reached the shade", titleOf(kept).orEmpty().contains("Weekend plan"))
            assertTrue("a private chat is answered in the app only", shown(kept)!!.actions.orEmpty().none { it.title.toString() == "Reply" })
            assertUnnamed(privateChat, kept)
            assertTrue("this phone knows it from now on", app.privateChats.isPrivate(scope.session(privateChat)))

            val ordinary = "open-" + java.util.UUID.randomUUID()
            val told = reply(ordinary, false)
            await("the ordinary reply") { titleOf(told) == "Weekend plan" }
            assertNotNull("an ordinary chat has its shortcut", shortcut(ordinary))

            val unknown = "unknown-" + java.util.UUID.randomUUID()
            val untold = reply(unknown, JSONObject.NULL)
            await("the reply of a chat nobody knows") { titleOf(untold) == "Weekend plan" }
            assertUnnamed(unknown, untold)
        } finally { fixture.pluginMarksBusy = false }
    }

    /** A private chat's words stay in the app: its reply is told by the plain line, and neither the icon's menu nor the share sheet learns of it. */
    @Test fun aPrivateChatsNoticesKeepThePlainLine() {
        fun reply(chat: String) = post { it.put("session_id", chat).put("conversation_id", chat) }
        fun question(chat: String): Notification {
            val activity = "question-" + java.util.UUID.randomUUID()
            val event = post("clarify") {
                it.put("session_id", chat).put("conversation_id", chat).put("activity_ref", activity).put("request_id", "synthetic-question").put("state", "pending")
                    .put("preview", json("complete" to true, "title" to "Beacon asks", "body" to "Which synthetic colour?"))
                    .put("actions", org.json.JSONArray().put(json("value" to "Amber", "label" to "Amber")))
            }
            val tag = dev.hermes.android.push.activityTag(event.string("source_ref"), activity)
            fun posted() = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 3 }?.notification
            // The push alone offers only "Open chat"; Hermes' answer replaces it.
            try { await("the question as Hermes told it") { posted()?.actions?.none { it.title.toString() == "Open chat" } == true }; return posted()!! } finally { manager.cancel(tag, 3) }
        }
        fun words(notice: Notification) = notice.extras.keySet().map { notice.extras.get(it).toString() } + notice.actions.orEmpty().map { it.title.toString() }
        val openChat = "open-" + java.util.UUID.randomUUID(); val privateChat = "private-" + java.util.UUID.randomUUID()
        runBlocking { assertTrue(app.privateChats.mark(scope.session(privateChat))) }

        val plain = reply(openChat)
        await("the other chat's reply") { titleOf(plain) == "Weekend plan" && lineOf(plain) == "Dinner is booked for seven." }
        assertNotNull(shortcut(openChat))
        val shownWords = words(question(openChat))
        assertTrue(shownWords.toString(), shownWords.any { it.contains("Which synthetic colour?") } && "Amber" in shownWords)

        val kept = reply(privateChat)
        assertEquals("the reply of a private chat reached the shade", "A reply is ready.", lineOf(kept))
        assertFalse("its title reached the shade", titleOf(kept).orEmpty().contains("Weekend plan"))
        assertNull("its title reached the icon's menu and the share sheet", shortcut(privateChat))
        val asked = words(question(privateChat))
        assertFalse("its question reached the shade: $asked", asked.any { it.contains("Which synthetic colour?") || it == "Amber" })
    }

    @Test fun markReadClearsTheNoticeAndPersistsTheChatWatermark() {
        val originKey = stringPreferencesKey("origin")
        val setupKey = booleanPreferencesKey("setup_complete")
        val previous = runBlocking { app.preferences.data.first() }
        val savedGlances = runBlocking { app.cache.read(scope, "chat-glances") }
        val account = scope.copy(profile = "", session = "")
        val savedProfiles = runBlocking { app.cache.read(account, dev.hermes.android.ui.GLANCE_PROFILES_KIND) }
        try {
            runBlocking { app.preferences.edit { it[originKey] = scope.origin; it[setupKey] = true } }
            val event = post()
            val action = requireNotNull(shown(event)?.actions?.singleOrNull { it.title.toString() == "Mark read" })
            action.actionIntent.send()
            await("notice cleared and watermark saved") {
                shown(event) == null && runBlocking {
                    app.cache.read(scope, "chat-glances")?.let { dev.hermes.android.ui.decodeGlances(scope.profile, it) }
                        ?.rows?.get("${scope.profile}:chat-a")?.seen?.let { it > 0L } == true
                }
            }
        } finally {
            runBlocking {
                app.preferences.edit { prefs ->
                    previous[originKey]?.let { prefs[originKey] = it } ?: prefs.remove(originKey)
                    previous[setupKey]?.let { prefs[setupKey] = it } ?: prefs.remove(setupKey)
                }
                if (savedGlances == null) app.cache.delete(scope, "chat-glances") else app.cache.write(scope, "chat-glances", savedGlances, protected = true)
                if (savedProfiles == null) app.cache.delete(account, dev.hermes.android.ui.GLANCE_PROFILES_KIND) else app.cache.write(account, dev.hermes.android.ui.GLANCE_PROFILES_KIND, savedProfiles, protected = true)
            }
        }
    }

    /**
     * Row 115: the shade's Mark read sends the in-app read write once, on the notice's own profile, so a chat Hermes holds explicitly
     * unread stops reading unread in History. The local mark and the cleared notice do not depend on that write.
     */
    @Test fun markReadTellsHermesOnceSoHistoryReadsRead() {
        val chat = fixture.sessions.getValue("chat-a")
        val activity = (System.currentTimeMillis() - 60_000) / 1_000.0
        chat.getJSONObject("info").apply { put("started_at", activity).put("last_active", activity).put("last_read_at", 0.0) }
        try {
            val event = post()
            await("the Mark read action") { shown(event)?.actions?.any { it.title.toString() == "Mark read" } == true }
            val sent = fixture.requests.count(::unreadWrite)
            pace()
            requireNotNull(shown(event)?.actions?.singleOrNull { it.title.toString() == "Mark read" }).actionIntent.send()
            await("the notice cleared") { shown(event) == null }
            await("the chat's unread write") { fixture.requests.count(::unreadWrite) == sent + 1 }
            assertEquals("the write uses the notice's own profile", scope.profile, fixture.requests.last(::unreadWrite).string("profile"))
            assertEquals("it is sent once", sent + 1, fixture.requests.count(::unreadWrite))
            val row = chat.getJSONObject("info").copy().put("id", "chat-a").put("profile", scope.profile)
                .put("message_count", chat.getJSONArray("messages").length())
            val glances = runBlocking {
                app.cache.read(scope, "chat-glances")?.let { dev.hermes.android.ui.decodeGlances(scope.profile, it) }
                    ?: dev.hermes.android.ui.ChatGlances()
            }
            assertFalse("History still calls the chat unread", dev.hermes.android.ui.sessionUnread(row, glances))
        } finally {
            chat.getJSONObject("info").apply { remove("last_read_at"); remove("last_active"); remove("started_at") }
        }
    }

    /** The in-app Mark read's own unread write, as it reaches Hermes: the chat's PATCH with unread=false. */
    private fun unreadWrite(request: JSONObject) = request.optString("method") == "PATCH" &&
        request.optString("path") == "/api/sessions/chat-a" && request.optJSONObject("body")?.optBoolean("unread") == false

    /** Row 115: a refused read write stays silent — the chat keeps its local mark and the notice still clears — and nothing retries it. */
    @Test fun markReadStaysSilentWhenTheWriteIsRefused() {
        val event = post()
        val sent = fixture.requests.count(::unreadWrite)
        try {
            await("the Mark read action") { shown(event)?.actions?.any { it.title.toString() == "Mark read" } == true }
            pace()
            fixture.refuseConnection = true
            requireNotNull(shown(event)?.actions?.singleOrNull { it.title.toString() == "Mark read" }).actionIntent.send()
            await("the notice cleared and the local mark kept") {
                shown(event) == null && runBlocking {
                    app.cache.read(scope, "chat-glances")?.let { dev.hermes.android.ui.decodeGlances(scope.profile, it) }
                        ?.rows?.get("${scope.profile}:chat-a")?.seen?.let { it > 0L } == true
                }
            }
            // The notice clears before the write starts, so the refusal must be given time to be the answer it got.
            pace(3_000)
            assertEquals("a refused write still reached Hermes", sent, fixture.requests.count(::unreadWrite))
        } finally {
            fixture.refuseConnection = false
        }
        // A refused write is not queued: the connection is back and nothing is sent again for it.
        pace(3_000)
        assertEquals("the refused write was retried", sent, fixture.requests.count(::unreadWrite))
    }

    @Test fun conversationNoticeStatesInFourLooks() {
        // Other cases use unique synthetic source IDs; remove their fixture notices before recording this case.
        manager.activeNotifications.filter { it.packageName == app.packageName && it.id == 1 &&
            it.notification.extras.getString(dev.hermes.android.push.REPLY_CONVERSATION_EXTRA).orEmpty().startsWith("conversation-default-")
        }.forEach { manager.cancel(it.tag, it.id) }
        settleShade()
        val textKey = stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
        val previous = runBlocking { app.preferences.data.first()[textKey] }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val directory = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "alive-calls-s4b").apply { mkdirs() }
        fun shell(command: String) = automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
        fun shot(name: String) {
            shell("cmd statusbar expand-notifications")
            SystemClock.sleep(2_000)
            val bitmap = requireNotNull(automation.takeScreenshot())
            java.io.File(directory, "$name.png").outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
        }
        val oldScale = shell("settings get system font_scale").toFloatOrNull() ?: 1f
        val oldNight = if (shell("cmd uimode night").contains("yes")) "yes" else "no"
        try {
            for (look in listOf("dark", "light", "ar", "light-x13")) {
                shell("cmd locale set-app-locales ${app.packageName} --user 0 --locales ${if (look == "ar") "ar" else "en"}")
                shell("cmd uimode night ${if (look == "dark" || look == "ar") "yes" else "no"}")
                shell("settings put system font_scale ${if (look == "light-x13") "1.3" else "1.0"}")
                runBlocking { app.preferences.edit { it[textKey] = "on" } }
                val event = post()
                await("conversation preview") { shown(event)?.actions?.any { it.title.toString() == dev.hermes.android.push.serviceText(app, "Mark read") } == true }
                shot("115-conversation-$look")
                fixture.refuseConnection = true
                typeReply(event, "Synthetic reply")
                await("not sent") { lineOf(event) == dev.hermes.android.push.serviceText(app, "Couldn't send. Open Beacon to try again.") }
                shot("115-unsent-$look")
                fixture.refuseConnection = false
                shown(event)!!.actions.single { it.title.toString() == dev.hermes.android.push.serviceText(app, "Send again") }.actionIntent.send()
                await("sent") { lineOf(event) == dev.hermes.android.push.serviceText(app, "Sent") }
                shot("115-sent-$look")
                clearNotice(event)
                runBlocking { app.preferences.edit { it[textKey] = "off" } }
                val generic = post()
                assertTrue(shown(generic)?.actions.isNullOrEmpty())
                shot("115-generic-$look")
                clearNotice(generic)
                runBlocking { app.preferences.edit { it[textKey] = "on" } }
                val scheduled = post("task_result") { it.put("native_job_id", "task-a").put("job_name", "Morning summary") }
                await("scheduled actions") { shown(scheduled)?.actions?.any { it.title.toString() == dev.hermes.android.push.serviceText(app, "Run again") } == true }
                shot("409-scheduled-$look")
                fixture.refuseConnection = true
                typeReply(scheduled, "Synthetic schedule reply")
                await("scheduled unsent reply") { shown(scheduled)?.actions?.firstOrNull()?.title.toString() == dev.hermes.android.push.serviceText(app, "Send again") }
                shot("409-retry-$look")
                fixture.refuseConnection = false
                shown(scheduled)!!.actions.first().actionIntent.send()
                await("scheduled reply sent") { lineOf(scheduled) == dev.hermes.android.push.serviceText(app, "Sent") }
                shot("409-sent-$look")
                clearNotice(scheduled)
                runBlocking { app.cache.changeBox(scope.session("chat-a")) { box -> box?.copy(queued = box.queued.filterNot { it.text == "Synthetic schedule reply" }) } }
                runBlocking { app.preferences.edit { it[textKey] = "off" } }
                val privateSchedule = post("task_result") { it.put("native_job_id", "task-a").put("job_name", "Morning summary") }
                assertTrue(shown(privateSchedule)?.actions.isNullOrEmpty())
                shot("409-generic-$look")
                clearNotice(privateSchedule)
            }
        } finally {
            fixture.refuseConnection = false
            shell("cmd statusbar collapse")
            shell("cmd locale set-app-locales ${app.packageName} --user 0 --locales en")
            shell("settings put system font_scale $oldScale")
            shell("cmd uimode night $oldNight")
            runBlocking { app.preferences.edit { prefs -> previous?.let { prefs[textKey] = it } ?: prefs.remove(textKey) } }
        }
    }

    @Test fun turningOffMessageTextDoesNotKeepAnOlderMessageInTheSameChat() {
        val key = stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
        val previous = runBlocking { app.preferences.data.first()[key] }
        try {
            runBlocking { app.preferences.edit { it[key] = "on" } }
            val first = post()
            assertNotNull(androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(first)!!))
            runBlocking { app.preferences.edit { it[key] = "off" } }
            val next = post("completion", conversation = first.string("conversation_ref"), source = first.string("source_ref"))
            val notice = requireNotNull(shown(next))
            assertNull("a generic notice retained the old private conversation", androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notice))
            assertTrue("a generic notice offers no actions", notice.actions.isNullOrEmpty())
            assertEquals("A reply is ready.", lineOf(next))
        } finally {
            runBlocking { app.preferences.edit { prefs -> previous?.let { prefs[key] = it } ?: prefs.remove(key) } }
        }
    }

    /** Audit 189: the switch used to reach only the next reply; the one already in the shade stayed readable. */
    @Test fun turningOffMessageTextHidesTheReplyThatAlreadyStandsInTheShade() {
        val prior = dev.hermes.android.push.promptTextAllowed ?: true
        val store = androidx.lifecycle.ViewModelStore()
        try {
            val event = post()
            await("the reply's words") { lineOf(event) == "Dinner is booked for seven." }
            pace()
            onMain {
                ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, androidx.lifecycle.SavedStateHandle()) } })[BeaconViewModel::class.java].setAlertMessageText(false)
                true
            }
            await("the generic line") { lineOf(event) == "Open Beacon to view private activity." }
            val notice = requireNotNull(shown(event))
            val said = notice.extras.keySet().joinToString { key -> @Suppress("DEPRECATION") notice.extras.get(key).toString() } + notice.tickerText
            assertFalse(said, said.contains("Dinner") || said.contains("Weekend plan"))
            assertNull(androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notice))
            assertNotNull("a tap still opens the chat", notice.contentIntent)
            assertEquals("reading the chat still clears it", scope.session("chat-a").key, notice.extras.getString(dev.hermes.android.push.NOTICE_CHAT_EXTRA))
        } finally {
            onMain { store.clear(); true }
            dev.hermes.android.push.promptTextAllowed = prior
        }
    }

    @Before fun setUp() {
        assumeTrue("The notification lines are English", Locale.getDefault().language == "en")
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        if (android.os.Build.VERSION.SDK_INT >= 33) uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        app.auth.write(AuthContext(
            scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
            bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture"),
        ))
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = scope.origin; it[booleanPreferencesKey("setup_complete")] = true; it[stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)] = "on" } }
        fixture.jobs.getValue("task-a").put("next_run_at", java.time.OffsetDateTime.now().plusHours(2).toString())
        KeepConnectedService.clientFactoryForTest = { current, store -> fixture.clientFor(current, store) }
        app.calls.uiVisible = false
        // Android sheds a package's notifications above about five a second; the earlier case's last updates must have settled.
        pace(1_200)
    }

    @After fun tearDown() {
        KeepConnectedService.clientFactoryForTest = null
        tags.forEach { manager.cancel(it, 1) }
        settleShade()
        pushPrefs.edit().apply { bindingKeys.forEach { remove(it) } }.commit()
        app.auth.write(previousAuth)
        runBlocking {
            if (previousBeaconChat == null) app.cache.delete(scope, "beacon-session") else app.cache.write(scope, "beacon-session", previousBeaconChat, protected = true)
            if (previousDraft == null) app.cache.delete(scope.session("chat-a"), "draft") else app.cache.write(scope.session("chat-a"), "draft", previousDraft, protected = true)
            if (previousGlances == null) app.cache.delete(scope, "chat-glances") else app.cache.write(scope, "chat-glances", previousGlances, protected = true)
            if (previousProfiles == null) app.cache.delete(account, dev.hermes.android.ui.GLANCE_PROFILES_KIND) else app.cache.write(account, dev.hermes.android.ui.GLANCE_PROFILES_KIND, previousProfiles, protected = true)
            app.preferences.edit { prefs ->
                val origin = stringPreferencesKey("origin"); val setup = booleanPreferencesKey("setup_complete")
                val text = stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
                previousPrefs[origin]?.let { prefs[origin] = it } ?: prefs.remove(origin)
                previousPrefs[setup]?.let { prefs[setup] = it } ?: prefs.remove(setup)
                previousPrefs[text]?.let { prefs[text] = it } ?: prefs.remove(text)
            }
        }
    }

    /**
     * After cancelling, wait until Android has really dropped them (and the auto-group summary it makes for four or more): a notice posted
     * while that clean-up is still running is lost, which failed the next case ("Timed out waiting for the Reply action").
     */
    private fun settleShade() {
        val until = SystemClock.elapsedRealtime() + 5_000
        while (manager.activeNotifications.any { it.packageName == app.packageName && it.id == 1 } && SystemClock.elapsedRealtime() < until) SystemClock.sleep(50)
        SystemClock.sleep(1_500)
    }

    /**
     * Case 3 of round 5 (audit section 7): while Beacon's lock is due, a chat reply and Run again tapped in the shade send the
     * fake Hermes nothing. The reply keeps its words behind Send again and the schedule says why; both work after the unlock.
     */
    @Test fun aDueLockRefusesAReplyAndRunAgainAndBothWorkAfterUnlock() {
        fun lockDue() {
            dev.hermes.android.ui.LockLeaveStore.locked = false
            dev.hermes.android.ui.LockLeaveStore.writeChoice(app, "now")
            dev.hermes.android.ui.LockLeaveStore.write(app, dev.hermes.android.ui.LockLeave(SystemClock.elapsedRealtime(), dev.hermes.android.ui.bootCount(app)))
        }
        fun unlocked() {
            dev.hermes.android.ui.LockLeaveStore.writeChoice(app, "off")
            dev.hermes.android.ui.LockLeaveStore.locked = false
            dev.hermes.android.ui.LockLeaveStore.write(app, dev.hermes.android.ui.LockLeave(SystemClock.elapsedRealtime(), dev.hermes.android.ui.bootCount(app)))
        }
        fun statusLine(event: JSONObject, line: String): Boolean =
            androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(event)!!)?.messages?.any { it.text.toString() == line } == true ||
                lineOf(event) == line
        try {
            val reply = post()
            await("the reply notice offers Reply") { shown(reply)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
            lockDue()
            typeReply(reply, "The reply the lock refused")
            val replyRefused = SystemClock.elapsedRealtime() + 10_000
            while (lineOf(reply) != "Couldn't send. Open Beacon to try again." && SystemClock.elapsedRealtime() < replyRefused) SystemClock.sleep(25)
            assertTrue("the fake Hermes received no reply: ${promptSubmissions().map { it.string("text") }}", promptSubmissions().isEmpty())
            assertEquals("the refused reply says it was not sent", "Couldn't send. Open Beacon to try again.", lineOf(reply))
            assertEquals("the refused reply keeps Send again", listOf("Send again", "Mark read"), shown(reply)!!.actions.map { it.title.toString() })
            unlocked()
            shown(reply)!!.actions.first().actionIntent.send()
            await("Send again sends the reply") { promptSubmissions().any { it.string("text") == "The reply the lock refused" } }
            assertEquals("the reply went once", listOf("The reply the lock refused"), promptSubmissions().map { it.string("text") })
            clearNotice(reply)

            val scheduled = post("task_result") { it.put("native_job_id", "task-a").put("job_name", "Morning summary") }
            await("the scheduled notice offers Run again") { shown(scheduled)?.actions?.any { it.title.toString() == "Run again" } == true }
            lockDue()
            shown(scheduled)!!.actions.single { it.title.toString() == "Run again" }.actionIntent.send()
            val runRefused = SystemClock.elapsedRealtime() + 10_000
            while (!statusLine(scheduled, "Unlock to review the request") && SystemClock.elapsedRealtime() < runRefused) SystemClock.sleep(25)
            assertTrue("the fake Hermes received no run", fixture.requests.none { it.string("method") == "POST" && it.string("path").contains("cron") })
            assertTrue("the refused run says why", statusLine(scheduled, "Unlock to review the request"))
            assertTrue("Run again is still offered", shown(scheduled)!!.actions.any { it.title.toString() == "Run again" })
            unlocked()
            shown(scheduled)!!.actions.single { it.title.toString() == "Run again" }.actionIntent.send()
            await("Run again reaches the fake Hermes") { fixture.requests.any { it.string("method") == "POST" && it.string("path") == "/api/cron/jobs/task-a/trigger" } }
            await("the run is no longer offered") { shown(scheduled)?.actions.orEmpty().none { it.title.toString() == "Run again" } }
        } finally {
            unlocked()
        }
    }

    private fun scheduled(edit: (JSONObject) -> Unit = {}) = post("task_result") { it.put("native_job_id", "task-a").put("job_name", "Morning summary"); edit(it) }
    private fun titles(event: JSONObject) = shown(event)?.actions.orEmpty().map { it.title.toString() }
    private fun hidden(event: JSONObject) = androidx.core.app.NotificationCompat.getInvisibleActions(shown(event)!!).map { it.title.toString() }
    private fun messages(event: JSONObject) = shown(event)?.let { androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it) }
        ?.messages.orEmpty().map { it.text.toString() }

    /** Keeps the fixture under Android's notification rate limit (above about five an update a second it drops updates, which a person never reaches). */
    private fun pace(millis: Long = 600) = SystemClock.sleep(millis)

    /** A notice of [kind] for the fixture's chat-a, as the phone first shows it, then filled in from Hermes' own route. */
    private fun post(kind: String = "completion", conversation: String? = null, source: String? = null, edit: (JSONObject) -> Unit = {}): JSONObject {
        val event = fixture.emitTaskResult().apply {
            put("kind", kind)
            conversation?.let { put("conversation_ref", it) }
            source?.let { put("source_ref", it) }
            put("preview", json("title" to "Weekend plan", "body" to "Dinner is booked for seven."))
            edit(this)
        }
        fixture.incomingNotification = event
        val source = event.string("source_ref")
        val key = "source:${source.digest()}"
        val binding = JSONObject().put("source", source).put("origin", scope.origin).put("owner", scope.owner).put("native_provider", scope.nativeProvider)
            .put("profile", event.string("profile")).put("backend", "hermes-dashboard").put("target", "fixture-target")
        persistPushBindings(pushPrefs, mapOf(key to android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)))
        bindingKeys += key
        tags += dev.hermes.android.push.pushNoticeTag(source, event.string("event_id"), event.string("conversation_ref"), kind)
        val data = mapOf("source_ref" to source, "event_id" to event.string("event_id"), "conversation_ref" to event.string("conversation_ref"), "kind" to kind,
            "created_at" to (System.currentTimeMillis() / 1000).toString()) +
            if (event.has("activity_ref")) mapOf("activity_ref" to event.string("activity_ref"), "expires_at" to event.string("expires_at")) else emptyMap()
        pace()
        val preview = receivePush(app, data, null, deferPreview = true)
        assertNotNull("the notice is posted before its text is fetched", preview)
        pace()
        runBlocking { refreshNotificationPreview(app, source, event.string("event_id"), event.string("conversation_ref"), kind) }
        return event
    }

    private fun tagOf(event: JSONObject) = dev.hermes.android.push.pushNoticeTag(event.string("source_ref"), event.string("event_id"), event.string("conversation_ref"), event.string("kind"))
    private fun shown(event: JSONObject): Notification? = manager.activeNotifications.firstOrNull { it.tag == tagOf(event) && it.id == 1 }?.notification
    /** Where chats may bubble, a read reply leaves the shade while its ball stays. */
    private fun inShade(event: JSONObject) = shown(event)?.let { it.bubbleMetadata?.isNotificationSuppressed != true } == true
    private fun lineOf(event: JSONObject) = shown(event)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    private fun await(what: String, timeoutMillis: Long = 20_000, ready: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMillis
        while (!ready() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(25)
        if (!ready()) throw AssertionError("Timed out waiting for $what | notices: " + manager.activeNotifications.filter { it.packageName == app.packageName }
            .joinToString { "${it.id}:${it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)}" } +
            " | last asked: " + fixture.requests.takeLast(8).joinToString { "${it.optString("method")} ${it.optString("path")}" })
    }
    /** What the shade holds when an expected action never came (a leftover of an earlier case shows here). */
    private fun diagnose(event: JSONObject): String = "mine=${tagOf(event).take(6)} " + manager.activeNotifications.filter { it.packageName == app.packageName }.joinToString(";") {
        val n = it.notification
        "${(it.tag ?: "").take(6)}/${it.id} grp=${n.group} quiet=${n.extras.getBoolean("beacon_quiet")} actions=${n.actions?.size ?: 0} text=${n.extras.getCharSequence(Notification.EXTRA_TEXT)?.take(24)}"
    } + " | route=${fixture.incomingNotification?.let { "kind=" + it.optString("kind") + " session=" + it.optString("session_id") }}"
    private fun promptSubmissions() = fixture.requests.filter { it.optString("method") == "prompt.submit" }.map { it.getJSONObject("params") }

    /**
     * What the system does when the owner types in the shade: fills the typed text into the action's own PendingIntent. The Reply action
     * arrives with the preview's update, which a long run can delay (Android paces a package's notification updates), so it is waited for.
     */
    private fun typeReply(event: JSONObject, text: String) {
        try { await("the Reply action") { shown(event)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true } }
        catch (e: AssertionError) { throw AssertionError(e.message + " | " + diagnose(event), e) }
        pace()
        val action = shown(event)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }
        val fill = Intent()
        android.app.RemoteInput.addResultsToIntent(action.remoteInputs, fill, Bundle().apply { putCharSequence(action.remoteInputs.single().resultKey, text) })
        action.actionIntent.send(app, 0, fill)
    }

    @Test fun onlyAChatsReplyNoticeOffersReplyAndOnlyOnce() {
        for (kind in listOf("completion", "task_result")) {
            val event = post(kind)
            // The Reply action comes with the preview's update; Android may show that update a moment after it is posted.
            await("$kind with its Reply action") { shown(event)?.actions?.isNotEmpty() == true }
            val notice = shown(event) ?: throw AssertionError("$kind was not posted")
            val reply = notice.actions.single { !it.remoteInputs.isNullOrEmpty() }
            assertEquals("Reply", reply.title.toString())
            assertEquals("beacon_reply", reply.remoteInputs.single().resultKey)
            assertTrue(reply.remoteInputs.single().allowFreeFormInput)
            assertEquals(Notification.Action.SEMANTIC_ACTION_REPLY, reply.semanticAction)
            assertEquals(app.packageName, reply.actionIntent.creatorPackage)
            if (android.os.Build.VERSION.SDK_INT >= 31) assertTrue("on a locked phone Android asks for the unlock first", reply.isAuthenticationRequired)
            assertEquals("the lock screen still shows nothing private", Notification.VISIBILITY_PRIVATE, notice.visibility)
            assertNotNull(notice.publicVersion)
            assertTrue("the lock-screen version carries no Reply", notice.publicVersion.actions.isNullOrEmpty())
            assertEquals("Dinner is booked for seven.", lineOf(event))
            // A second preview refresh (inline, then the job) must not add a second Reply.
            runBlocking { refreshNotificationPreview(app, event.string("source_ref"), event.string("event_id"), event.string("conversation_ref"), kind) }
            assertEquals(1, shown(event)?.actions?.count { !it.remoteInputs.isNullOrEmpty() })
        }
        for (kind in listOf("failure", "test")) {
            val event = post(kind)
            assertTrue("$kind takes no reply", shown(event)?.actions.isNullOrEmpty())
        }
        val noChat = post("completion") { it.put("session_id", "") }
        assertTrue("a notice Hermes names no chat for takes no reply", shown(noChat)?.actions.isNullOrEmpty())
    }

    /** One notice at a time: four or more at once make Android group them, and its clean-up of that group is slow. */
    private fun clearNotice(event: JSONObject) { manager.cancel(tagOf(event), 1); settleShade() }
    private fun keepBeaconChat(id: String?) = runBlocking { if (id == null) app.cache.delete(scope, "beacon-session") else app.cache.write(scope, "beacon-session", id, protected = true) }
    private fun titleOf(event: JSONObject) = shown(event)?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun assistantName() = runBlocking { app.preferences.data.first().let(dev.hermes.android.data.AppPreferences::read).assistantName }

    // Owner, 17 Nov: the Beacon chat's reply showed the chat's own title ("hi") as if it were another chat. The preview Hermes sends carries that title.
    @Test fun aBeaconChatNoticeIsTitledWithTheAssistantsNameAndOtherChatsKeepTheirTitle() {
        keepBeaconChat("chat-a")
        for (kind in listOf("completion", "task_result")) {
            // Hermes' record of the Beacon chat is missing (it says nothing): this phone's own Beacon chat decides.
            val own = post(kind)
            await("$kind titled with the assistant's name") { lineOf(own) == "Dinner is booked for seven." }
            assertEquals(kind, assistantName(), titleOf(own))
            clearNotice(own)
            // Hermes names the notice's session by a newer id (it continued the chat under it) and says it is the Beacon chat.
            val moved = post(kind) { it.put("session_id", "chat-a-2").put("assistant_chat", true) }
            await("$kind of the moved chat") { lineOf(moved) == "Dinner is booked for seven." }
            assertEquals(kind, assistantName(), titleOf(moved))
            clearNotice(moved)
        }
        // Another chat keeps its own title, also when it is not the one this phone keeps as the Beacon chat.
        keepBeaconChat("chat-b")
        val other = post("completion")
        await("another chat's notice") { lineOf(other) == "Dinner is booked for seven." }
        assertEquals("Weekend plan", titleOf(other))
        clearNotice(other)
        // No Beacon chat kept and Hermes silent: the chat's title, as before.
        keepBeaconChat(null)
        val unknown = post("completion")
        await("a notice with no Beacon chat known") { lineOf(unknown) == "Dinner is booked for seven." }
        assertEquals("Weekend plan", titleOf(unknown))
        clearNotice(unknown)
    }

    @Test fun aReplyGoesToTheNoticesOwnChatReadsSentAndGivesWayToTheAnswer() {
        val first = post()
        val conversation = first.string("conversation_ref")
        typeReply(first, "on my way")
        await("the Sent notice") { lineOf(first) == "Sent" }
        val submitted = promptSubmissions()
        assertEquals("exactly one message was started", 1, submitted.size)
        assertEquals("on my way", submitted.single().getString("text"))
        assertTrue("in the notice's own chat (chat-a), not another", submitted.single().getString("session_id").endsWith("chat-a"))
        assertTrue("a sent reply offers no second reply", shown(first)?.actions.isNullOrEmpty())
        assertEquals(Notification.VISIBILITY_PRIVATE, shown(first)?.visibility)
        assertNotNull("the lock screen version is kept", shown(first)?.publicVersion)

        // The answer arrives for the same chat: it takes the Sent notice's place.
        val answer = post("completion", conversation = conversation, source = first.string("source_ref")) { it.put("preview", json("title" to "Weekend plan", "body" to "Great, see you then.")) }
        await("the Sent notice to give way") { shown(answer)?.extras?.getString(dev.hermes.android.push.NOTICE_EVENT_EXTRA) == answer.string("event_id") }
        assertEquals("the answer replaces the same chat slot", tagOf(first), tagOf(answer))
        assertEquals("Great, see you then.", lineOf(answer))
    }

    @Test fun aFailedSendKeepsTheTextForOneTapAndNeverClaimsSent() {
        val event = post()
        fixture.refuseConnection = true
        typeReply(event, "call me when you land")
        await("the failure line") { lineOf(event) == "Couldn't send. Open Beacon to try again." }
        assertTrue("nothing reached Hermes", promptSubmissions().isEmpty())
        assertEquals(listOf("Send again", "Mark read"), shown(event)!!.actions.map { it.title.toString() })
        val again = shown(event)!!.actions.first()
        assertEquals("Send again", again.title.toString())
        assertTrue(again.remoteInputs.isNullOrEmpty())
        fixture.refuseConnection = false
        again.actionIntent.send()
        await("the Sent notice") { lineOf(event) == "Sent" }
        assertEquals("call me when you land", promptSubmissions().single().getString("text"))
        val messages = requireNotNull(androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(event)!!)).messages.map { it.text.toString() }
        assertFalse("a successful retry still shows a stale failure", messages.any { it.contains("Couldn't send") })
        assertFalse("a successful retry still shows Sending", messages.any { it == "Sending…" })
    }

    @Test fun aNewMessageDoesNotDiscardAnUnsentReply() {
        val first = post()
        fixture.refuseConnection = true
        typeReply(first, "please keep this")
        await("the unsent reply") { lineOf(first) == "Couldn't send. Open Beacon to try again." }
        fixture.refuseConnection = false
        val next = post("completion", conversation = first.string("conversation_ref"), source = first.string("source_ref"))
        assertEquals(listOf("Send again", "Mark read"), shown(next)!!.actions.map { it.title.toString() })
        val retry = requireNotNull(shown(next)?.actions?.singleOrNull { it.title.toString() == "Send again" }) { "the new reply discarded the unsent text" }
        fixture.incomingNotification = first
        retry.actionIntent.send()
        await("the preserved reply to be sent") { promptSubmissions().any { it.string("text") == "please keep this" } }
        await("the failure line to clear") {
            androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(next)!!)?.messages?.none { it.text.toString().contains("Couldn't send") } == true
        }
        await("sent line on newer notice") { androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(next)!!)?.messages?.any { it.text.toString() == "Sent" } == true }
        val answer = post("completion", conversation = first.string("conversation_ref"), source = first.string("source_ref"))
        assertTrue(androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(answer)!!)!!.messages.none { it.text.toString() == "Sent" })
    }

    @Test fun removedReplyDoesNotLeaveAStaleRetryOrSpinner() {
        val first = post()
        fixture.refuseConnection = true
        typeReply(first, "remove this reply")
        await("failed reply") { lineOf(first) == "Couldn't send. Open Beacon to try again." }
        val oldRetry = shown(first)!!.actions.first { it.title.toString() == "Send again" }.actionIntent
        val saved = dev.hermes.android.core.Draft.decodeStored(requireNotNull(runBlocking { app.cache.read(scope.session("chat-a"), "draft") }))
        val row = saved.queued.single { it.text == "remove this reply" }.id
        runBlocking { app.cache.changeBox(scope.session("chat-a")) { box -> box?.copy(queued = box.queued.filterNot { it.id == row }) } }
        fixture.refuseConnection = false
        val next = post("completion", conversation = first.string("conversation_ref"), source = first.string("source_ref"))
        await("reply restored") { shown(next)?.actions.orEmpty().map { it.title.toString() } == listOf("Reply", "Mark read") }
        assertTrue(androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(next)!!)!!.messages.none { it.text.toString().contains("Couldn't send") })
        oldRetry.send()
        SystemClock.sleep(2_000)
        await("old retry settles") { shown(next)?.actions.orEmpty().map { it.title.toString() } == listOf("Reply", "Mark read") && lineOf(next) != "Sending\u2026" }
    }

    @Test fun turningOffTextAfterNoticeCancelsItsReplySpinner() {
        val event = post()
        val key = stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
        runBlocking { app.preferences.edit { it[key] = "off" } }
        typeReply(event, "private reply")
        await("old notice cancelled") { shown(event) == null }
    }

    @Test fun textOffStillShowsAReplyFailureWithoutTheMessage() {
        val event = post()
        runBlocking { app.preferences.edit { it[stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)] = "off" } }
        dev.hermes.android.push.showReplyState(app, event.string("source_ref"), event.string("event_id"), event.string("conversation_ref"), dev.hermes.android.push.ReplyState.NotSent)
        await("private failure") { lineOf(event) == "Couldn't send. Open Beacon to try again." }
        assertEquals(Notification.VISIBILITY_PRIVATE, shown(event)!!.visibility)
        assertNotNull(shown(event)!!.publicVersion)
        assertFalse(shown(event)!!.extras.toString().contains("Dinner is booked"))
    }

    @Test fun signOutDuringSendStillSettlesTheNotice() {
        val event = post()
        fixture.holdPromptAcknowledgement = true
        try {
            typeReply(event, "sign out while sending")
            await("prompt handed over") { promptSubmissions().any { it.string("text") == "sign out while sending" } }
            await("sending line") { lineOf(event) == "Sending\u2026" }
            runBlocking { app.preferences.edit { it[booleanPreferencesKey("setup_complete")] = false } }
            assertEquals("Sending\u2026", lineOf(event))
            fixture.releasePromptAcknowledgement()
            await("notice settled") { lineOf(event) in setOf("Sent", "Couldn't confirm it was sent. Open Beacon to check.", "Couldn't send. Open Beacon to try again.") }
            val remaining = dev.hermes.android.core.Draft.decodeStored(requireNotNull(runBlocking { app.cache.read(scope.session("chat-a"), "draft") })).queued
            assertTrue("a signed-out send left its local row unknown", remaining.none { it.text == "sign out while sending" && it.state == "unknown" })
        } finally { fixture.releasePromptAcknowledgement() }
    }

    @Test fun unsureReplyKeepsMarkRead() {
        val event = post()
        dev.hermes.android.push.showReplyState(app, event.string("source_ref"), event.string("event_id"), event.string("conversation_ref"), dev.hermes.android.push.ReplyState.Unsure)
        await("unsure line") { lineOf(event) == "Couldn't confirm it was sent. Open Beacon to check." }
        assertTrue(shown(event)!!.actions.orEmpty().any { it.title.toString() == "Mark read" })
    }

    /** Android ended the reply's job in the middle of its post and gives the work again: Hermes may have the reply, so it is not sent twice and not forgotten. */
    @Test fun aReplyCutOffMidPostSaysToCheckTheChat() {
        val event = post()
        val row = "reply-cut-off"
        val chat = scope.session("chat-a")
        val previousSession = runBlocking { app.cache.read(chat, "session") }
        runBlocking {
            app.cache.writeSession(chat, json("session_id" to "chat-a", "messages" to org.json.JSONArray().put(
                json("id" to "41", "role" to "assistant", "text" to "Earlier answer"),
            )).toString())
            app.cache.changeBox(chat) { box ->
                (box ?: dev.hermes.android.core.Draft()).let { it.copy(queued = it.queued + dev.hermes.android.core.QueuedMessage("cut off words", id = row, state = "unknown")) }
            }
        }
        try {
            val admission = requireNotNull(dev.hermes.android.push.noticeAdmission(app, scope))
            dev.hermes.android.push.showReplyState(app, event.string("source_ref"), event.string("event_id"), event.string("conversation_ref"), dev.hermes.android.push.ReplyState.Sending, row, "chat-a", scope, admission)
            assertTrue(dev.hermes.android.push.NotificationReplyJob.enqueue(app, event.string("source_ref"), event.string("event_id"), event.string("conversation_ref"), row, "chat-a", scope, admission))
            await("the notice says to check the chat") { lineOf(event) == "Couldn't confirm it was sent. Open Beacon to check." }
            assertTrue("the reply went a second time", promptSubmissions().isEmpty())
            val cutOff = dev.hermes.android.core.Draft.decodeStored(requireNotNull(runBlocking { app.cache.read(chat, "draft") })).queued.single { it.id == row }
            assertEquals("settled", cutOff.state)
            assertEquals(dev.hermes.android.UNCONFIRMED_OUTCOME, cutOff.outcome)
            assertEquals("the saved answer anchors the uncertain copy", "41", cutOff.afterRowId)
        } finally {
            runBlocking {
                if (previousSession == null) app.cache.delete(chat, "session") else app.cache.writeSession(chat, previousSession)
            }
        }
    }

    @Test fun signedOutScheduleOffersOpenBeaconWithoutRetry() {
        val event = post("task_result") { it.put("native_job_id", "task-a").put("job_name", "Morning summary") }
        val run = shown(event)!!.actions.single { it.title.toString() == "Run again" }.actionIntent
        runBlocking { app.preferences.edit { it[booleanPreferencesKey("setup_complete")] = false } }
        run.send()
        await("open beacon on notice") { androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(event)!!)?.messages?.any { it.text.toString() == "Open Beacon" } == true }
        assertTrue(shown(event)!!.actions.none { it.title.toString() == "Run again" })
    }

    @Test fun deletedScheduleOffersOpenBeaconWithoutRetry() {
        val event = post("task_result") { it.put("native_job_id", "task-a").put("job_name", "Morning summary") }
        val run = shown(event)!!.actions.single { it.title.toString() == "Run again" }.actionIntent
        fixture.jobs.remove("task-a")
        run.send()
        await("deleted schedule") { androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(event)!!)?.messages?.any { it.text.toString() == "Open Beacon" } == true }
        assertTrue(shown(event)!!.actions.none { it.title.toString() == "Run again" })
    }

    @Test fun retryUsesItsOutboxRowAsTheSubmissionIdentity() {
        fixture.canonicalAuthority = true
        val event = post()
        fixture.refuseConnection = true
        typeReply(event, "identity check")
        await("the unsent reply") { lineOf(event) == "Couldn't send. Open Beacon to try again." }
        val saved = dev.hermes.android.core.Draft.decodeStored(requireNotNull(runBlocking { app.cache.read(scope.session("chat-a"), "draft") }))
        val row = saved.queued.single { it.text == "identity check" }.id
        fixture.refuseConnection = false
        shown(event)!!.actions.first { it.title.toString() == "Send again" }.actionIntent.send()
        await("the reply submission") { promptSubmissions().any { it.string("text") == "identity check" } }
        assertEquals(row, promptSubmissions().single { it.string("text") == "identity check" }.string("submission_id"))
    }

    @Test fun replyingAfterSignOutKeepsTheTypedTextAndEndsTheSpinner() {
        val event = post()
        runBlocking { app.preferences.edit { it[booleanPreferencesKey("setup_complete")] = false } }
        typeReply(event, "keep after sign out")
        await("the refused reply") { lineOf(event) == "Couldn't send. Open Beacon to try again." }
        val saved = dev.hermes.android.core.Draft.decodeStored(requireNotNull(runBlocking { app.cache.read(scope.session("chat-a"), "draft") }))
        assertTrue(saved.queued.any { it.text == "keep after sign out" })
        assertTrue(promptSubmissions().isEmpty())
    }

    @Test fun aNewAlertNeverRepeatsThePreviousMessageWhenPreviewIsUnavailable() {
        val first = post()
        val next = fixture.emitTaskResult().apply {
            put("kind", "completion"); put("source_ref", first.string("source_ref")); put("conversation_ref", first.string("conversation_ref"))
        }
        fixture.refuseConnection = true
        val data = mapOf("source_ref" to next.string("source_ref"), "event_id" to next.string("event_id"),
            "conversation_ref" to next.string("conversation_ref"), "kind" to "completion", "created_at" to (System.currentTimeMillis() / 1000).toString())
        pace()
        receivePush(app, data, null, deferPreview = true)
        val messages = requireNotNull(androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(next)!!)).messages
        assertEquals("A reply is ready.", messages.last().text.toString())
        fixture.refuseConnection = false
    }

    /** Audit 204: the next reply of the chat stands under the unread code, so the whole notice stays off the lock screen until the code is gone. */
    @Test fun aCodeStaysOffTheLockScreenWhenTheNextReplyComesUnderIt() {
        val first = post { it.put("preview", json("title" to "Weekend plan", "body" to "Your code is 482913")) }
        await("the code") { lineOf(first) == "Your code is 482913" }
        assertEquals(Notification.VISIBILITY_SECRET, shown(first)!!.visibility)
        pace()
        val next = post(conversation = first.string("conversation_ref"), source = first.string("source_ref"))
        await("the next reply") { lineOf(next) == "Dinner is booked for seven." }
        val lines = requireNotNull(androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown(next)!!)).messages.map { it.text.toString() }
        assertEquals(listOf("Your code is 482913", "Dinner is booked for seven."), lines)
        assertEquals(Notification.VISIBILITY_SECRET, shown(next)!!.visibility)
        manager.cancel(tagOf(next), 1); pace()
        val later = post(conversation = first.string("conversation_ref"), source = first.string("source_ref"))
        await("a reply on its own") { lineOf(later) == "Dinner is booked for seven." }
        assertEquals(Notification.VISIBILITY_PRIVATE, shown(later)!!.visibility)
    }

    @Test fun turningOffPreviewsKeepsFailedReplyInTheChatOutbox() {
        val first = post()
        fixture.refuseConnection = true
        typeReply(first, "unsent words")
        await("the unsent reply") { lineOf(first) == "Couldn't send. Open Beacon to try again." }
        val key = stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
        val before = runBlocking { app.preferences.data.first()[key] }
        try {
            runBlocking { app.preferences.edit { it[key] = "off" } }
            fixture.refuseConnection = false
            val next = post("completion", conversation = first.string("conversation_ref"), source = first.string("source_ref"))
            assertTrue(shown(next)?.actions.isNullOrEmpty())
            val saved = runBlocking { app.cache.read(scope.session("chat-a"), "draft") }
            val box = dev.hermes.android.core.Draft.decodeStored(requireNotNull(saved))
            assertTrue(box.queued.any { it.text == "unsent words" && it.state == "settled" && it.outcome == "cancelled" })
        } finally {
            runBlocking { app.preferences.edit { prefs -> before?.let { prefs[key] = it } ?: prefs.remove(key) } }
            fixture.refuseConnection = false
        }
    }

    @Test fun textOffCompletionKeepsItsNoticeGenericAndRefreshesItsChatCopy() {
        val chat = scope.session("chat-a")
        val previousCopy = runBlocking { app.cache.read(chat, "session") }
        val key = stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
        val previousText = runBlocking { app.preferences.data.first()[key] }
        val previousHold = dev.hermes.android.push.ChatCopyHold.account
        val previousShown = dev.hermes.android.push.ShownChat.scope
        try {
            dev.hermes.android.push.ChatCopyHold.account = null
            dev.hermes.android.push.ShownChat.scope = null
            runBlocking {
                app.preferences.edit { it[key] = "off" }
                app.cache.writeSession(chat, json("session_id" to "chat-a", "profile" to scope.profile,
                    "messages" to org.json.JSONArray().put(json("role" to "user", "text" to "Compare the two plans.", "row_id" to 10))).toString())
            }
            val event = post()
            assertEquals("A reply is ready.", lineOf(event))
            assertTrue(shown(event)?.actions.isNullOrEmpty())
            val saved = requireNotNull(runBlocking { app.cache.read(chat, "session") })
            assertTrue("the chat copy did not receive the completed reply", saved.contains("A clear comparison follows."))
        } finally {
            dev.hermes.android.push.ChatCopyHold.account = previousHold
            dev.hermes.android.push.ShownChat.scope = previousShown
            runBlocking {
                app.preferences.edit { prefs -> previousText?.let { prefs[key] = it } ?: prefs.remove(key) }
                if (previousCopy == null) app.cache.delete(chat, "session") else app.cache.writeSession(chat, previousCopy)
            }
        }
    }

    @Test fun withTextOffAReplyStillLeavesTheShadeOnceItsChatIsRead() {
        val chat = scope.session("chat-a")
        val key = stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
        val previousText = runBlocking { app.preferences.data.first()[key] }
        val previousShown = dev.hermes.android.push.ShownChat.scope
        try {
            runBlocking { app.preferences.edit { it[key] = "off" } }
            for (kind in listOf("completion", "task_result")) {
                dev.hermes.android.push.ShownChat.scope = null
                val away = post(kind)
                assertFalse("$kind shows no words", lineOf(away).isNullOrBlank() || lineOf(away)!!.contains("Dinner"))
                dev.hermes.android.push.cancelReadReplies(app, chat)
                await("the read $kind to leave the shade") { shown(away) == null }
                dev.hermes.android.push.ShownChat.scope = chat
                val read = post(kind)
                await("no $kind notice for the chat on the screen") { shown(read) == null }
            }
        } finally {
            dev.hermes.android.push.ShownChat.scope = previousShown
            runBlocking { app.preferences.edit { prefs -> previousText?.let { prefs[key] = it } ?: prefs.remove(key) } }
        }
    }

    @Test fun aNoticeOfAnotherOwnerSendsNothing() {
        val event = post()
        // Hermes now names a different owner for this notice: whatever was typed must not go anywhere.
        fixture.incomingNotification = JSONObject(event.toString()).put("owner_id", "someone-else")
        typeReply(event, "wrong place")
        await("the failure line") { lineOf(event) == "Couldn't send. Open Beacon to try again." }
        assertTrue(promptSubmissions().isEmpty())
    }

    @Test fun aNoticeHermesNoLongerKnowsSendsNothing() {
        val event = post()
        fixture.incomingNotification = null
        typeReply(event, "gone")
        await("the failure line") { lineOf(event) == "Couldn't send. Open Beacon to try again." }
        assertTrue(promptSubmissions().isEmpty())
        assertFalse("the text stays in the notice for another try", shown(event)?.actions.isNullOrEmpty())
    }
}
