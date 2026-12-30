package dev.hermes.android

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.json
import dev.hermes.android.core.digest
import dev.hermes.android.core.string
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.push.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import androidx.datastore.preferences.core.edit
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/** Android system notifications only, synthetic identities; no service/model/mail/network call. */
class NativeActivityDeviceTest {
    /** R3-F8: alerts are said in the app's own language, so a test sets that language here, not the phone's. */
    private fun setAppLanguage(context: android.content.Context, language: String) {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cmd locale set-app-locales ${context.packageName} --user current --locales $language")
            .use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText() }
        Thread.sleep(500)
    }

    @Test fun ongoingRequestHasPrivateActionsFallbackAndLifecycle() {
        Thread.sleep(6_000) // Android sheds updates above 5 a second, and the class before this one posts a burst.
        exercise("approval")
    }
    @Test fun questionOffersChoicesAndFreeTextWithPrivateLifecycle() = exercise("clarify")
    @Test fun promptsWithMessageTextOffUseOnlyTheirPublicWords() {
        exercise("approval", messageText = false)
        exercise("clarify", messageText = false)
    }
    @Test fun anUnboundQuestionOrApprovalOffersOnlyItsChatIntent() {
        for (kind in listOf("clarify", "approval")) exercise(kind, unbound = true)
    }
    @Test fun refusedShadeAnswerCanBeRetriedAndTheSecondTapCannotSendItAgain() {
        // Android sheds a package's notification updates above 5 a second; the cases before this one post a burst, so let the rate fall.
        Thread.sleep(6_000)
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val fixture = NativeExperienceFixture()
        val scope = fixture.scope
        val manager = app.getSystemService(NotificationManager::class.java)
        val source = "synthetic-answer-source"
        val event = "synthetic-answer-event"
        val activity = "synthetic-answer-${System.nanoTime()}"
        val route = json("kind" to "clarify", "state" to "pending", "request_id" to "qa-question", "event_id" to event, "activity_ref" to activity,
            "source_ref" to source, "owner_id" to scope.owner, "profile" to scope.profile, "expires_at" to System.currentTimeMillis() / 1000 + 120,
            "preview" to json("complete" to true, "title" to "Question for you", "body" to "Which color?"),
            "actions" to JSONArray().put(json("label" to "Amber", "value" to "Amber")))
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val old = prefs.getString(key, null)
        val auth = app.auth.read(scope.origin)
        val factory = KeepConnectedService.clientFactoryForTest
        fun posted() = manager.activeNotifications.firstOrNull { it.notification.extras.getString("native_source") == source }?.notification
        fun posts() = fixture.requests.count { it.string("method") == "POST" && it.string("path").endsWith("/$event/answer") }
        fun await(what: String, condition: () -> Boolean) {
            val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
            while (!condition() && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
            assertTrue("$what: answerPosts=${posts()} title=${posted()?.extras?.getCharSequence(Notification.EXTRA_TITLE)}", condition())
        }
        try {
            app.auth.write(fixture.client.auth.copy(bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
            KeepConnectedService.clientFactoryForTest = { current, store -> fixture.clientFor(current, store) }
            val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile, "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard")
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            fixture.incomingNotification = route
            fixture.rejectNotificationAnswer = true
            presentNativeActivity(app, source, event, activity, "clarify", route.getLong("expires_at"), route, messageText = true)
            await("shade button present") { posted()?.actions?.any { it.title == "Amber" } == true }
            val stale = posted()!!.actions.single().actionIntent
            route.put("request_id", "different-question")
            stale.send()
            await("a changed prompt opens the chat") { posted()?.let { it.contentIntent != null && it.actions?.singleOrNull()?.actionIntent == it.contentIntent } == true }
            assertEquals("No answer to the replacement request", 0, posts())
            route.put("request_id", "qa-question")
            presentNativeActivity(app, source, event, activity, "clarify", route.getLong("expires_at"), route, messageText = true)
            await("original request offered again") { posted()?.actions?.any { it.title == "Amber" } == true }
            posted()!!.actions.single().actionIntent.send()
            await("Hermes received the first tap") { posts() == 1 }
            await("Android reported the refusal") { posted()?.extras?.getCharSequence(Notification.EXTRA_TITLE) == "Answer not sent" }
            fixture.rejectNotificationAnswer = false
            val retry = posted()!!.actions.single { it.title == "Amber" }.actionIntent
            retry.send()
            retry.send()
            await("retried answer accepted") { posted() == null && route.string("state") == "answered" }
            assertEquals(2, posts())
        } finally {
            cancelNativeActivities(app, source)
            KeepConnectedService.clientFactoryForTest = factory
            prefs.edit().apply { if (old == null) remove(key) else putString(key, old) }.commit()
            app.auth.write(auth)
        }
    }
    @Test fun staleShadeAnswerShowsEndedOffersNoAllowAndSendsNoAnswer() {
        Thread.sleep(6_000)
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val fixture = NativeExperienceFixture()
        val scope = fixture.scope
        val manager = app.getSystemService(NotificationManager::class.java)
        val source = "synthetic-stale-answer-source"
        val event = "synthetic-stale-answer-event"
        val activity = "synthetic-stale-answer-${System.nanoTime()}"
        val route = json("kind" to "approval", "state" to "pending", "request_id" to "qa-approval", "event_id" to event, "activity_ref" to activity,
            "source_ref" to source, "owner_id" to scope.owner, "profile" to scope.profile, "expires_at" to System.currentTimeMillis() / 1000 + 120,
            "preview" to json("complete" to true, "title" to "Approval needed", "body" to "Run a synthetic command."),
            "actions" to JSONArray(listOf("once" to "Allow once", "session" to "Allow session", "always" to "Always allow", "deny" to "Deny").map { json("value" to it.first, "label" to it.second) }))
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val old = prefs.getString(key, null)
        val auth = app.auth.read(scope.origin)
        val factory = KeepConnectedService.clientFactoryForTest
        fun posted() = manager.activeNotifications.firstOrNull { it.notification.extras.getString("native_source") == source }?.notification
        fun posts() = fixture.requests.count { it.string("method") == "POST" && it.string("path").endsWith("/$event/answer") }
        fun await(what: String, condition: () -> Boolean) {
            val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
            while (!condition() && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
            assertTrue("$what: answerPosts=${posts()} title=${posted()?.extras?.getCharSequence(Notification.EXTRA_TITLE)}", condition())
        }
        try {
            app.auth.write(fixture.client.auth.copy(bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
            KeepConnectedService.clientFactoryForTest = { current, store -> fixture.clientFor(current, store) }
            val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile, "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard")
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            fixture.incomingNotification = route
            presentNativeActivity(app, source, event, activity, "approval", route.getLong("expires_at"), route, messageText = true)
            await("shade Allow once action present") { posted()?.actions?.any { it.title.toString() == "Allow once" } == true }
            val stale = posted()!!.actions.first { it.title.toString() == "Allow once" }.actionIntent
            route.put("state", "expired")
            stale.send()
            await("stale answer shows the ended message once") {
                posted()?.extras?.getCharSequence(Notification.EXTRA_TITLE) == serviceText(app, PROMPT_ENDED_NOTICE)
            }
            val ended = posted()!!
            assertEquals("the title is the ended line", serviceText(app, PROMPT_ENDED_NOTICE), ended.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals("the original request body stays", "Run a synthetic command.", ended.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertNotEquals("the ended line is printed once", serviceText(app, PROMPT_ENDED_NOTICE), ended.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(listOf("Open Beacon"), ended.actions.map { it.title.toString() })
            assertEquals(ended.contentIntent, ended.actions.single().actionIntent)
            assertEquals("A stale shade answer must not send an answer", 0, posts())
        } finally {
            cancelNativeActivities(app, source)
            KeepConnectedService.clientFactoryForTest = factory
            prefs.edit().apply { if (old == null) remove(key) else putString(key, old) }.commit()
            app.auth.write(auth)
        }
    }
    @Test fun fetchedTestAndFailurePreviewsStayArabicAndChatWordsStayVerbatim() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val fixture = NativeExperienceFixture()
        val scope = fixture.scope
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val source = "synthetic-preview-source"
        val key = "source:${source.digest()}"
        val oldBinding = prefs.getString(key, null)
        val oldAuth = app.auth.read(scope.origin)
        val oldFactory = KeepConnectedService.clientFactoryForTest
        // A notice of the assistant's own chat takes the assistant's name instead of the preview's title, so the case names another profile.
        val profileKey = androidx.datastore.preferences.core.stringPreferencesKey("assistant_profile")
        val oldProfile = runBlocking { app.preferences.data.first() }[profileKey]
        val tags = mutableListOf<String>()
        fun fetched(kind: String, title: String, body: String): Pair<String, String> {
            val route = fixture.emitTaskResult(conversationId = "chat-b").apply {
                put("source_ref", source); put("kind", kind); put("preview", json("title" to title, "body" to body))
            }
            val event = route.string("event_id")
            val conversation = route.string("conversation_ref")
            val tag = dev.hermes.android.push.pushNoticeTag(source, event, conversation, kind)
            tags += tag
            val data = mapOf("source_ref" to source, "event_id" to event, "conversation_ref" to conversation, "kind" to kind)
            assertNotNull(receivePush(app, data, null, deferPreview = true))
            fun posted() = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }?.notification
            val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
            while (posted() == null && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
            assertNotNull(posted())
            Thread.sleep(600) // Android rate-limits repeated notification updates.
            runBlocking { refreshNotificationPreview(app, source, event, conversation, kind) }
            val updated = android.os.SystemClock.elapsedRealtime() + 5_000
            while (posted()?.flags?.and(Notification.FLAG_ONLY_ALERT_ONCE) == 0 && android.os.SystemClock.elapsedRealtime() < updated) Thread.sleep(25)
            val notice = requireNotNull(posted())
            assertTrue("The authenticated preview was posted", notice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            return notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString() to notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        }
        try {
            runBlocking { app.preferences.edit { it[profileKey] = "synthetic-other-profile" } }
            setAppLanguage(app, "ar")
            app.auth.write(fixture.client.auth.copy(bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
            KeepConnectedService.clientFactoryForTest = { current, store -> fixture.clientFor(current, store) }
            val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile, "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard", "target" to "fixture-target")
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            val failureTitle = "Beacon work failed"
            val failureBody = "Open Beacon to see what went wrong."
            val actual = listOf(
                fetched("completion", failureTitle, failureBody),
                fetched("test", "Beacon notification test", "Synthetic test. Seeing this notification confirms arrival on this phone."),
                fetched("failure", failureTitle, failureBody),
            )
            assertEquals(listOf(failureTitle to failureBody, "Beacon · اختبار الإشعارات" to "تم استلام إشعار الاختبار.",
                "Beacon · تعذّر إكمال العمل" to "افتح Beacon لمعرفة سبب المشكلة."), actual)
            setAppLanguage(app, "")
            assertEquals(failureTitle to failureBody, fetched("failure", failureTitle, failureBody))
        } finally {
            tags.forEach { manager.cancel(it, 1) }
            setAppLanguage(app, "")
            runBlocking { app.preferences.edit { values -> values.remove(profileKey); if (oldProfile != null) values[profileKey] = oldProfile } }
            KeepConnectedService.clientFactoryForTest = oldFactory
            prefs.edit().putString(key, oldBinding).commit()
            app.auth.write(oldAuth)
        }
    }

    /**
     * R3-F6: with the many reply alerts a busy shade collects, a question still posts interactive on its own group and never as a child of Android's
     * "Aggregate_AlertingSection", which is what silenced it. Reproduces the shade state with real posted siblings, then posts the question.
     */
    @Test fun aQuestionAlertsWhileManyRepliesAlreadyFillTheShade() {
        val context = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val source = "synthetic-busy-shade-source"
        val origin = "https://notification-fixture.invalid"
        val previousAuth = context.auth.read(origin)
        val auth = AuthContext(origin, emptyList(), "synthetic-owner", "default", backend = "hermes-dashboard", nativeProvider = "fixture")
        val prefs = context.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val replies = (1..14).map { "synthetic-busy-reply-$it" }
        val activity = "synthetic-busy-question-${System.currentTimeMillis()}"
        try {
            context.auth.write(auth)
            val binding = json("source" to source, "origin" to origin, "owner" to auth.owner, "profile" to auth.profile, "native_provider" to auth.nativeProvider, "backend" to "hermes-dashboard")
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(context.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            // The replies an app ordinarily leaves behind: the same channel, no group of ours, so Android's own aggregator takes them.
            for (tag in replies) manager.notify(tag, 1, Notification.Builder(context, promptNotificationChannel(manager, context))
                .setSmallIcon(R.drawable.ic_beacon_notification).setContentTitle("Beacon Â· Reply ready").setContentText("A reply is ready.").build())
            Thread.sleep(300)
            val route = json("kind" to "clarify", "request_id" to "qa-question", "text_reply" to true, "preview" to json("complete" to true, "title" to "Beacon asks", "body" to "Synthetic busy shade question"),
                "actions" to JSONArray(listOf("red", "blue").map { json("value" to it, "label" to it) }))
            presentNativeActivity(context, source, "synthetic-busy-question", activity, "clarify", System.currentTimeMillis()/1000+120, route, messageText = true)
            val deadline = System.currentTimeMillis() + 3_000
            while (manager.activeNotifications.none { it.notification.extras.getString("native_source") == source } && System.currentTimeMillis() < deadline) Thread.sleep(20)
            val posted = manager.activeNotifications.single { it.notification.extras.getString("native_source") == source }.notification
            // Its own group, so Android never folds it into the aggregated pile that goes silent; and the child still owns its alert.
            assertEquals(PROMPT_GROUP, posted.group)
            assertEquals(Notification.GROUP_ALERT_CHILDREN, posted.groupAlertBehavior)
            // A prompt stays an ongoing request that can be answered, never a group summary (whose children Android silences).
            assertTrue("a prompt is ongoing", posted.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(0, posted.flags and Notification.FLAG_GROUP_SUMMARY)
            assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(posted.channelId).importance)
            // Q2 saw the busy-shade prompt arrive with Android's own SILENT flag. A repeated post of the same activity still alerts once by design; the
            // silent behaviour Android added to the aggregated child is what must not be there.
            assertEquals("an answerable prompt is never a group summary", 0, posted.flags and Notification.FLAG_GROUP_SUMMARY)
            // A complete question offers its own disclosed answers and a free-text Answer; the plugin's blind Review button is not added.
            assertEquals("its own answers are offered", listOf("red", "blue", "Answer"), posted.actions.map { it.title.toString() })
            assertFalse(posted.actions.any { it.title.toString() == "Review" })
            // Android's auto-grouped child is the one that goes silent; this prompt is outside that group and owns its alert.
            assertEquals("not Android's aggregate section", PROMPT_GROUP, posted.group)
        } finally {
            replies.forEach { manager.cancel(it, 1) }
            cancelNativeActivities(context, source)
            prefs.edit().remove(key).commit()
            context.auth.write(previousAuth)
        }
    }

    @Test fun aQuestionJoinsAnExistingClockAfterABurst() = withNoticeBurst {
        working(session = session)
        await { clock() != null }
        burst()
        request("clarify")
        await { clock()?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
    }

    @Test fun anApprovalStaysVisibleWhenAClockJoinsItAfterABurst() = withNoticeBurst {
        working()
        await { clock() != null }
        request("approval")
        await { requestAt(standaloneTag) }
        burst()
        working(session = session)
        await {
            val rows = manager.activeNotifications
            assertTrue("The approval must stand on its own or on the clock", rows.any {
                it.id == 3 && it.tag in listOf(clockTag, standaloneTag) && it.notification.extras.getString("native_event") == event
            })
            requestAt(clockTag) && !requestAt(standaloneTag)
        }
    }

    @Test fun aSettledQuestionLeavesOnlyItsClockAfterABurst() = withNoticeBurst {
        working(session = session)
        await { clock() != null }
        request("clarify")
        await { requestAt(clockTag) }
        burst()
        presentNativeActivity(app, source, "settled-$event", requestActivity, "activity_end", 0L)
        await { clock()?.extras?.getString("native_event") == workEvent && clock()?.actions.isNullOrEmpty() }
        val end = android.os.SystemClock.elapsedRealtime() + 1_500L
        while (android.os.SystemClock.elapsedRealtime() < end) {
            assertFalse(requestAt(clockTag) || requestAt(standaloneTag))
            Thread.sleep(25)
        }
    }

    private class NoticeBurst(val app: BeaconApplication, val source: String) {
        val manager = app.getSystemService(NotificationManager::class.java)
        val session = "synthetic-burst-session"
        private val turn = "synthetic-clock"
        val requestActivity = "synthetic-request"
        val event = "synthetic-request-event"
        val workEvent = "synthetic-clock-event"
        val clockTag = activityTag(source, turn)
        val standaloneTag = activityTag(source, requestActivity)
        // Android averages the rate since the phone started: eight were too few after a restart, and nothing was dropped.
        val burstTags = (1..30).map { "$source-burst-$it" }
        private val expires = System.currentTimeMillis() / 1000L + 120L

        private fun row(tag: String) = manager.activeNotifications.firstOrNull { it.id == 3 && it.tag == tag }?.notification
        fun clock() = row(clockTag)
        fun requestAt(tag: String) = row(tag)?.extras?.getString("native_event") == event

        fun working(session: String? = null) = presentNativeActivity(app, source, workEvent, turn, "working", expires,
            session?.let { json("session_id" to it) }, ownTurn = true)

        fun request(kind: String) = presentNativeActivity(app, source, event, requestActivity, kind, expires,
            json("session_id" to session, "request_id" to event, "text_reply" to (kind == "clarify"),
                "preview" to json("complete" to true, "title" to "Fixture request", "body" to "Synthetic request"),
                "actions" to JSONArray(listOf(json("value" to "allow", "label" to "Allow")))), messageText = true)

        fun burst() {
            val notice = Notification.Builder(app, workingChannel(app, manager)).setSmallIcon(R.drawable.ic_beacon_notification)
                .setContentTitle("Synthetic burst").build()
            burstTags.forEach { manager.notify(it, 1, notice) }
        }

        fun await(condition: () -> Boolean) {
            val end = android.os.SystemClock.elapsedRealtime() + 4_000L
            while (!condition() && android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(20)
            assertTrue("Expected shade rows for $source", condition())
        }
    }

    private fun withNoticeBurst(test: NoticeBurst.() -> Unit) {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val fixture = NoticeBurst(app, "synthetic-fold-burst-${android.os.SystemClock.elapsedRealtimeNanos()}")
        val origin = "https://notification-burst.invalid"
        val previousAuth = app.auth.read(origin)
        val auth = AuthContext(origin, emptyList(), "synthetic-owner", "default", backend = "hermes-dashboard", nativeProvider = "fixture")
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${fixture.source.digest()}"
        val previousVisibility = app.calls.uiVisible
        val previousText = promptTextAllowed ?: true
        try {
            app.calls.uiVisible = false
            promptTextAllowed = true
            app.auth.write(auth)
            val binding = json("source" to fixture.source, "origin" to origin, "owner" to auth.owner, "profile" to auth.profile,
                "native_provider" to auth.nativeProvider, "backend" to auth.backend)
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            fixture.test()
        } finally {
            fixture.burstTags.forEach { fixture.manager.cancel(it, 1) }
            cancelNativeActivities(app, fixture.source)
            prefs.edit().remove(key).commit()
            app.auth.write(previousAuth)
            promptTextAllowed = previousText
            app.calls.uiVisible = previousVisibility
        }
    }

    /** R3-F8: with Android's per-app language set to Arabic but the phone left in English, the in-call question is still said in Arabic. */
    @Test fun anInCallQuestionIsInTheAppsLanguageNotThePhones() {
        val context = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val previousDevice = java.util.Locale.getDefault()
        val source = "synthetic-locale-source"
        val origin = "https://notification-fixture.invalid"
        val previousAuth = context.auth.read(origin)
        val auth = AuthContext(origin, emptyList(), "synthetic-owner", "default", backend = "hermes-dashboard", nativeProvider = "fixture")
        val prefs = context.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val activity = "synthetic-locale-question-${System.currentTimeMillis()}"
        fun shell(command: String) = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
        val packageName = context.packageName
        try {
            context.auth.write(auth)
            java.util.Locale.setDefault(java.util.Locale.ENGLISH)
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(context.cipher.encrypt(json("source" to source, "origin" to origin,
                "owner" to auth.owner, "profile" to auth.profile, "native_provider" to auth.nativeProvider, "backend" to "hermes-dashboard").toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            // Android 13+ per-app language: the app is shown in Arabic while the phone itself stays English.
            shell("cmd locale set-app-locales $packageName --user current --locales ar")
            Thread.sleep(500)
            val route = json("kind" to "clarify", "request_id" to "qa-question", "text_reply" to true, "preview" to json("complete" to false, "title" to "Question for you", "body" to "Open Beacon to answer."), "actions" to JSONArray())
            presentNativeActivity(context, source, "synthetic-locale-question", activity, "clarify", System.currentTimeMillis()/1000+120, route, messageText = true)
            val deadline = System.currentTimeMillis() + 3_000
            while (manager.activeNotifications.none { it.notification.extras.getString("native_source") == source } && System.currentTimeMillis() < deadline) Thread.sleep(20)
            val posted = manager.activeNotifications.single { it.notification.extras.getString("native_source") == source }.notification
            assertEquals("Arabic when Beacon owns the language", "سؤال لك", posted.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("افتح Beacon للإجابة.", posted.extras.getString(Notification.EXTRA_TEXT))
            assertEquals("مراجعة", posted.actions.last().title.toString())
        } finally {
            shell("cmd locale set-app-locales $packageName --user current --locales ")
            java.util.Locale.setDefault(previousDevice)
            cancelNativeActivities(context, source)
            prefs.edit().remove(key).commit()
            context.auth.write(previousAuth)
        }
    }

    /**
     * Case 3 of round 5 (audit section 7): while Beacon's lock is due, a shade tap on a command notice's Allow and a typed
     * answer on a question notice send the fake Hermes nothing. The notice says the answer was not sent and keeps it behind
     * Send again, which sends it once the lock is off; a notice presented while due shows no private words and only Review.
     */
    @Test fun aDueLockRefusesAShadeAllowAndATypedAnswerAndSendAgainWorksAfterUnlock() {
        Thread.sleep(6_000)
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val fixture = NativeExperienceFixture()
        val scope = fixture.scope
        val manager = app.getSystemService(NotificationManager::class.java)
        val source = "synthetic-lock-shade-source"
        val suffix = System.nanoTime().toString()
        val approvalEvent = "synthetic-lock-shade-approval-$suffix"
        val approvalActivity = "synthetic-lock-shade-$suffix-a"
        val clarifyEvent = "synthetic-lock-shade-question-$suffix"
        val clarifyActivity = "synthetic-lock-shade-$suffix-q"
        val dueEvent = "synthetic-lock-shade-due-$suffix"
        val dueActivity = "synthetic-lock-shade-$suffix-d"
        fun route(event: String, activity: String, kind: String, requestId: String, body: String, actions: JSONArray) = json(
            "kind" to kind, "state" to "pending", "request_id" to requestId, "event_id" to event, "activity_ref" to activity,
            "source_ref" to source, "owner_id" to scope.owner, "profile" to scope.profile, "expires_at" to System.currentTimeMillis() / 1000 + 300,
            "preview" to json("complete" to true, "title" to if (kind == "approval") "Approval needed" else "Question for you", "body" to body),
            "actions" to actions, "text_reply" to (kind == "clarify"),
        )
        val approval = route(approvalEvent, approvalActivity, "approval", "qa-lock-approval", "Run a synthetic command.",
            JSONArray(listOf("once" to "Allow once", "session" to "Allow for this chat", "deny" to "Deny").map { json("value" to it.first, "label" to it.second) }))
        val clarify = route(clarifyEvent, clarifyActivity, "clarify", "qa-lock-question", "Which color?",
            JSONArray().put(json("label" to "Amber", "value" to "Amber"))).put("chat_title", "Synthetic private run")
        val due = route(dueEvent, dueActivity, "approval", "qa-lock-due", "Run a synthetic command.",
            JSONArray().put(json("label" to "Allow once", "value" to "once")))
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val old = prefs.getString(key, null)
        val auth = app.auth.read(scope.origin)
        val factory = KeepConnectedService.clientFactoryForTest
        val oldUiVisible = app.calls.uiVisible
        fun posted(event: String) = manager.activeNotifications.firstOrNull {
            it.notification.extras.getString("native_source") == source && it.notification.extras.getString("native_event") == event
        }?.notification
        fun posts(event: String) = fixture.requests.count { it.string("method") == "POST" && it.string("path") == "/api/plugins/beacon/mobile/notifications/events/$event/answer" }
        fun answerSent(event: String) = fixture.requests.first { it.string("method") == "POST" && it.string("path").endsWith("/$event/answer") }.getJSONObject("body").getString("answer")
        fun await(what: String, condition: () -> Boolean) {
            val deadline = android.os.SystemClock.elapsedRealtime() + 20_000
            while (!condition() && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
            assertTrue("$what: postsApproval=${posts(approvalEvent)} postsQuestion=${posts(clarifyEvent)}", condition())
        }
        fun lockDue() {
            dev.hermes.android.ui.LockLeaveStore.writeChoice(app, "now")
            dev.hermes.android.ui.LockLeaveStore.locked = true
            dev.hermes.android.ui.LockLeaveStore.write(app, dev.hermes.android.ui.LockLeave(android.os.SystemClock.elapsedRealtime(), dev.hermes.android.ui.bootCount(app)))
            // What the app does once its last screen stops: the open notice is posted again in the words the lock allows.
            LockDueNotices.due(app)
        }
        fun unlocked() {
            dev.hermes.android.ui.LockLeaveStore.writeChoice(app, "off")
            dev.hermes.android.ui.LockLeaveStore.locked = false
            dev.hermes.android.ui.LockLeaveStore.write(app, dev.hermes.android.ui.LockLeave(android.os.SystemClock.elapsedRealtime(), dev.hermes.android.ui.bootCount(app)))
        }
        fun typeAnswer(action: Notification.Action, text: String) {
            val fill = android.content.Intent()
            android.app.RemoteInput.addResultsToIntent(action.remoteInputs, fill, android.os.Bundle().apply { putCharSequence(action.remoteInputs.single().resultKey, text) })
            action.actionIntent.send(app, 0, fill)
        }
        try {
            app.auth.write(fixture.client.auth.copy(bearer = NativeBearerRecord("fixture-access", "fixture-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
            KeepConnectedService.clientFactoryForTest = { current, store -> fixture.clientFor(current, store) }
            val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile, "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard")
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            // 1. A command notice posted while unlocked, then the lock falls due before the shade taps its Allow once.
            unlocked()
            fixture.incomingNotification = approval
            presentNativeActivity(app, source, approvalEvent, approvalActivity, "approval", approval.getLong("expires_at"), approval, messageText = true)
            await("the approval notice offers Allow once") { posted(approvalEvent)?.actions?.any { it.title.toString() == "Allow once" } == true }
            assertTrue("the open notice shows the request's own words", posted(approvalEvent)!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("synthetic command"))
            val approvalCard = posted(approvalEvent)!!
            val approvalDeadline = approvalCard.extras.getLong("native_prompt_deadline")
            assertTrue(approvalDeadline - android.os.SystemClock.elapsedRealtime() in 1L..300_000L)
            val staleAllow = posted(approvalEvent)!!.actions.first { it.title.toString() == "Allow once" }
            lockDue()
            await("the due notice is posted in public words") { posted(approvalEvent)?.extras?.getCharSequence(Notification.EXTRA_TEXT) == serviceText(app, "Open Beacon to review.") }
            assertEquals("the due notice keeps no private word in the shade", serviceText(app, "Open Beacon to review."), posted(approvalEvent)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertEquals(approvalDeadline, posted(approvalEvent)!!.extras.getLong("native_prompt_deadline"))
            assertTrue(posted(approvalEvent)!!.timeoutAfter in 1L until approvalCard.timeoutAfter)
            assertEquals("the due notice offers only Review", listOf(serviceText(app, "Review", "Review notification action")), posted(approvalEvent)?.actions?.map { it.title.toString() })
            staleAllow.actionIntent.send()
            val allowRefused = android.os.SystemClock.elapsedRealtime() + 10_000
            while (posted(approvalEvent)?.extras?.getCharSequence(Notification.EXTRA_TITLE) != serviceText(app, "Answer not sent") && android.os.SystemClock.elapsedRealtime() < allowRefused) Thread.sleep(25)
            assertEquals("the fake Hermes received no Allow: posts=${posts(approvalEvent)}", 0, posts(approvalEvent))
            assertEquals("the refused Allow says Answer not sent", serviceText(app, "Answer not sent"), posted(approvalEvent)?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals("the refused notice is back without private words", serviceText(app, "Open Beacon to review."), posted(approvalEvent)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertEquals(approvalDeadline, posted(approvalEvent)!!.extras.getLong("native_prompt_deadline"))
            assertTrue(posted(approvalEvent)!!.timeoutAfter in 1L until approvalCard.timeoutAfter)
            assertEquals("the refused Allow keeps Send again", listOf(serviceText(app, "Send again")), posted(approvalEvent)?.actions?.map { it.title.toString() })
            unlocked()
            posted(approvalEvent)!!.actions.single { it.title.toString() == serviceText(app, "Send again") }.actionIntent.send()
            await("Send again reaches the fake Hermes once") { posts(approvalEvent) == 1 }
            assertEquals("the answer sent is the refused Allow once", "once", answerSent(approvalEvent))
            // 2. A notice presented while the lock is due carries the public fallback, no private word and only Review.
            lockDue()
            presentNativeActivity(app, source, dueEvent, dueActivity, "approval", due.getLong("expires_at"), due, messageText = true)
            await("the due notice is posted") { posted(dueEvent) != null }
            val public = posted(dueEvent)!!
            assertEquals("the due notice says only what a lock screen may", serviceText(app, "A chat needs your approval before continuing."), public.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertFalse("the due notice keeps no private word", public.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("synthetic command"))
            assertEquals("only Review is offered while due", listOf(serviceText(app, "Review", "Review notification action")), public.actions.map { it.title.toString() })
            // 3. A typed answer on a question notice, refused while due, keeps its words for Send again after the unlock.
            unlocked()
            fixture.incomingNotification = clarify
            val shown = ShownChat.scope
            try {
                ShownChat.scope = scope.session("on-screen")
                presentNativeActivity(app, source, clarifyEvent, clarifyActivity, "clarify", clarify.getLong("expires_at"), clarify, messageText = true)
            } finally { ShownChat.scope = shown }
            await("the question notice offers the Answer field") { posted(clarifyEvent)?.actions?.any { it.title.toString() == "Answer" && !it.remoteInputs.isNullOrEmpty() } == true }
            assertEquals("Synthetic private run", posted(clarifyEvent)!!.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
            val quiet = posted(clarifyEvent)!!
            val deadline = quiet.extras.getLong("native_prompt_deadline")
            assertTrue(deadline - android.os.SystemClock.elapsedRealtime() in 1L..300_000L)
            assertTrue(quiet.isQuiet)
            ringUnreadRequest(app, source, clarifyEvent)
            await("a failed lookup rings the question") { posted(clarifyEvent)?.isQuiet == false }
            val ringing = posted(clarifyEvent)!!
            assertEquals(deadline, ringing.extras.getLong("native_prompt_deadline"))
            assertTrue(ringing.timeoutAfter in 1L until quiet.timeoutAfter)
            val staleAnswer = posted(clarifyEvent)!!.actions.single { it.title.toString() == "Answer" && !it.remoteInputs.isNullOrEmpty() }
            lockDue()
            await("the due question is posted in public words") { posted(clarifyEvent)?.extras?.getCharSequence(Notification.EXTRA_TEXT) == serviceText(app, "Open Beacon to review.") }
            assertEquals(deadline, posted(clarifyEvent)!!.extras.getLong("native_prompt_deadline"))
            assertTrue(posted(clarifyEvent)!!.timeoutAfter in 1L until ringing.timeoutAfter)
            assertTrue("the due question removes its private title", posted(clarifyEvent)!!.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).isNullOrEmpty())
            assertFalse("the due question keeps no private word in the shade", posted(clarifyEvent)!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("Which color?"))
            val answer = "Blue please ".repeat(100)
            typeAnswer(staleAnswer, answer)
            val answerRefused = android.os.SystemClock.elapsedRealtime() + 10_000
            while (posted(clarifyEvent)?.extras?.getCharSequence(Notification.EXTRA_TITLE) != serviceText(app, "Answer not sent") && android.os.SystemClock.elapsedRealtime() < answerRefused) Thread.sleep(25)
            assertEquals("the fake Hermes received no typed answer: posts=${posts(clarifyEvent)}", 0, posts(clarifyEvent))
            assertEquals("the refused typed answer says Answer not sent", serviceText(app, "Answer not sent"), posted(clarifyEvent)?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertTrue("the refusal also removes the private title", posted(clarifyEvent)!!.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).isNullOrEmpty())
            assertEquals("the refused typed answer is back without private words", serviceText(app, "Open Beacon to review."), posted(clarifyEvent)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            assertEquals("the typed answer keeps Send again", listOf(serviceText(app, "Send again")), posted(clarifyEvent)?.actions?.map { it.title.toString() })
            val retryTimeout = posted(clarifyEvent)!!.timeoutAfter
            assertTrue("the retry expires before the saved words", retryTimeout in 1 until dev.hermes.android.data.ProjectionCache.MAX_AGE)
            val retryIdentity = posted(clarifyEvent)!!.extras.getString("native_retry_identity")
            assertFalse("the retry identifies the request and the words", retryIdentity.isNullOrBlank())
            val keptKind = dev.hermes.android.push.keptClarificationKind(source, clarifyEvent)
            assertEquals("the cache has the words before the retry appears", answer, kotlinx.coroutines.runBlocking { dev.hermes.android.push.keptClarificationText(app.cache, scope, source, clarifyEvent) })
            // A late alarm, or Home once more, posts the open notices again: the typed words stay behind Send again.
            LockDueNotices.due(app)
            Thread.sleep(1_500)
            assertEquals("a later repost still says Answer not sent", serviceText(app, "Answer not sent"), posted(clarifyEvent)?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
            assertEquals("a later repost keeps Send again", listOf(serviceText(app, "Send again")), posted(clarifyEvent)?.actions?.map { it.title.toString() })
            unlocked()
            posted(clarifyEvent)!!.actions.single { it.title.toString() == serviceText(app, "Send again") }.actionIntent.send()
            await("Send again sends the typed answer once") { posts(clarifyEvent) == 1 }
            assertEquals("the typed words survived the refusal", answer, answerSent(clarifyEvent))
            await("Hermes's receipt frees the kept words") { kotlinx.coroutines.runBlocking { app.cache.read(scope, keptKind) } == null }

            val endedEvent = "synthetic-ended-$suffix"
            val endedActivity = "$clarifyActivity-ended"
            val ended = route(endedEvent, endedActivity, "clarify", "qa-ended", "Which color?", JSONArray())
            presentNativeActivity(app, source, endedEvent, endedActivity, "clarify", ended.getLong("expires_at"), ended, messageText = true)
            await("the next question has a reply action") { posted(endedEvent)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
            val endedAnswer = posted(endedEvent)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }
            lockDue()
            typeAnswer(endedAnswer, "Save after this question ends")
            await("the answer has a Send again action") { posted(endedEvent)?.actions?.any { it.title.toString() == "Send again" } == true }
            val endedKind = dev.hermes.android.push.keptClarificationKind(source, endedEvent)
            manager.cancel(activityTag(source, endedActivity), 3)
            presentNativeActivity(app, source, "settled-$endedEvent", endedActivity, "activity_end", 0)
            await("the end event recovers the words even without the prompt row") { manager.activeNotifications.any { it.tag == "native:$endedKind" } }
            assertEquals("Save after this question ends", kotlinx.coroutines.runBlocking { dev.hermes.android.push.keptClarificationText(app.cache, scope, source, endedEvent) })
            assertEquals(0, posts(endedEvent))
            unlocked()

            val lateEvent = "synthetic-late-$suffix"
            val lateActivity = "$clarifyActivity-late"
            val late = route(lateEvent, lateActivity, "clarify", "qa-late", "Which color?", JSONArray())
                .put("expires_at", System.currentTimeMillis() / 1000 + 20)
            fixture.incomingNotification = late
            presentNativeActivity(app, source, lateEvent, lateActivity, "clarify", late.getLong("expires_at"), late, messageText = true)
            await("the last seconds still offer Answer") { posted(lateEvent)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
            late.put("state", "settled")
            typeAnswer(posted(lateEvent)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }, "Too late to send")
            val lateKind = keptClarificationKind(source, lateEvent)
            await("the timed out question offers recovery") { manager.activeNotifications.any {
                it.tag == "native:$lateKind" && it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == serviceText(app, "Answer not sent")
            } }
            assertEquals("Too late to send", runBlocking { keptClarificationText(app.cache, scope, source, lateEvent) })
            assertEquals(0, posts(lateEvent))

            val foldedTurn = "synthetic-fold-$suffix"
            val foldedEvent = "$foldedTurn-event"
            val foldedActivity = "$foldedTurn-question"
            val folded = route(foldedEvent, foldedActivity, "clarify", "qa-folded", "Which color?", JSONArray())
            app.calls.uiVisible = false
            presentNativeActivity(app, source, "$foldedTurn-working", foldedTurn, "working", folded.getLong("expires_at"), ownTurn = true)
            await("the clock can carry a question") { manager.activeNotifications.any { it.id == 3 && it.tag == activityTag(source, foldedTurn) } }
            presentNativeActivity(app, source, foldedEvent, foldedActivity, "clarify", folded.getLong("expires_at"), folded, messageText = true)
            await("the folded question owns the clock") { posted(foldedEvent)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true &&
                manager.activeNotifications.any { it.tag == activityTag(source, foldedTurn) && it.notification.extras.getString("native_event") == foldedEvent } }
            val foldedNotice = posted(foldedEvent)!!
            lockDue()
            typeAnswer(foldedNotice.actions.single { !it.remoteInputs.isNullOrEmpty() }, "The folded card's answer")
            await("the folded card keeps its reply") { posted(foldedEvent)?.actions?.any { it.title.toString() == "Send again" } == true &&
                kotlinx.coroutines.runBlocking { dev.hermes.android.push.keptClarificationText(app.cache, scope, source, foldedEvent) == "The folded card's answer" } }
            manager.cancel(activityTag(source, foldedTurn), 3)
            unlocked()
            presentNativeActivity(app, source, foldedEvent, foldedActivity, "clarify", folded.getLong("expires_at"), folded, messageText = true)
            await("the same question now has a standalone card") { posted(foldedEvent)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
            foldedNotice.deleteIntent.send()
            await("a late swipe discards only the folded card's answer") { kotlinx.coroutines.runBlocking { app.cache.read(scope, dev.hermes.android.push.keptClarificationKind(source, foldedEvent)) } == null }
            val standalone = posted(foldedEvent)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }
            lockDue()
            typeAnswer(standalone, "The standalone card's answer")
            await("the old folded swipe does not suppress a later answer") { posted(foldedEvent)?.actions?.any { it.title.toString() == "Send again" } == true &&
                kotlinx.coroutines.runBlocking { dev.hermes.android.push.keptClarificationText(app.cache, scope, source, foldedEvent) == "The standalone card's answer" } }
            posted(foldedEvent)!!.deleteIntent.send()
            await("swiping the standalone card clears its own words") { kotlinx.coroutines.runBlocking { app.cache.read(scope, dev.hermes.android.push.keptClarificationKind(source, foldedEvent)) } == null }
            unlocked()
            val moveTurn = "synthetic-move-$suffix"
            val moveEvent = "$moveTurn-event"
            val moveActivity = "$moveTurn-question"
            val move = route(moveEvent, moveActivity, "clarify", "qa-move", "Which color?", JSONArray())
            presentNativeActivity(app, source, moveEvent, moveActivity, "clarify", move.getLong("expires_at"), move, messageText = true)
            await("the standalone question offers text") { posted(moveEvent)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
            val moveInput = posted(moveEvent)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }
            lockDue()
            typeAnswer(moveInput, "Keep only until the moved card is swiped")
            await("standalone retry holds the answer") { posted(moveEvent)?.actions?.any { it.title.toString() == "Send again" } == true }
            val retry = posted(moveEvent)!!
            val moveIdentity = retry.extras.getString("native_answer_identity")
            val retryDeadline = retry.extras.getLong("native_prompt_deadline")
            assertTrue(retryDeadline - android.os.SystemClock.elapsedRealtime() in 1L..86_400_000L)
            unlocked()
            try {
                setAppLanguage(app, "ar")
                assertNotEquals("Send again", serviceText(app, "Send again"))
                presentNativeActivity(app, source, moveEvent, moveActivity, "clarify", move.getLong("expires_at"), move, messageText = true)
            } finally { setAppLanguage(app, "") }
            assertEquals(retry.actions.single().actionIntent, posted(moveEvent)!!.actions.single().actionIntent)
            presentNativeActivity(app, source, "$moveTurn-working", moveTurn, "working", move.getLong("expires_at"), ownTurn = true)
            await("the Working card now owns the retry") { manager.activeNotifications.any {
                it.tag == activityTag(source, moveTurn) && it.notification.extras.getString("native_event") == moveEvent
            } }
            val moved = manager.activeNotifications.single { it.tag == activityTag(source, moveTurn) && it.id == 3 }.notification
            assertEquals(moveIdentity, moved.extras.getString("native_answer_identity"))
            assertEquals(retryDeadline, moved.extras.getLong("native_prompt_deadline"))
            assertTrue(moved.timeoutAfter in 1L until retry.timeoutAfter)
            presentNativeActivity(app, source, "$moveTurn-next", moveTurn, "working", move.getLong("expires_at"), ownTurn = true)
            await("another Working update uses only the remaining time") {
                posted(moveEvent)?.let { it.timeoutAfter in 1L until moved.timeoutAfter } == true
            }
            assertEquals(retryDeadline, posted(moveEvent)!!.extras.getLong("native_prompt_deadline"))
            posted(moveEvent)!!.deleteIntent.send()
            val moveKind = dev.hermes.android.push.keptClarificationKind(source, moveEvent)
            await("a swipe from the Working card clears the standalone copy") { kotlinx.coroutines.runBlocking { app.cache.read(scope, moveKind) } == null }
            presentNativeActivity(app, source, "settled-$moveEvent", moveActivity, "activity_end", 0)
            assertFalse(manager.activeNotifications.any { it.tag == "native:$moveKind" })

            val answeredEvent = "synthetic-answered-$suffix"
            val answeredActivity = "$clarifyActivity-answered"
            val answered = route(answeredEvent, answeredActivity, "clarify", "qa-answered", "Which color?", JSONArray())
            presentNativeActivity(app, source, answeredEvent, answeredActivity, "clarify", answered.getLong("expires_at"), answered, messageText = true)
            await("the question to answer remotely offers text") { posted(answeredEvent)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
            val answeredInput = posted(answeredEvent)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }
            lockDue()
            typeAnswer(answeredInput, "Do not offer this after a remote answer")
            await("the question to answer remotely holds a retry") { posted(answeredEvent)?.actions?.any { it.title.toString() == "Send again" } == true }
            fixture.incomingNotification = answered.put("state", "answered")
            presentNativeActivity(app, source, "settled-$answeredEvent", answeredActivity, "activity_end", 0)
            val answeredKind = dev.hermes.android.push.keptClarificationKind(source, answeredEvent)
            await("the authenticated read clears the other phone's answer") { kotlinx.coroutines.runBlocking { app.cache.read(scope, answeredKind) } == null }
            assertFalse(manager.activeNotifications.any { it.tag == "native:$answeredKind" })
            unlocked()
            val missingEvent = "synthetic-missing-$suffix"
            val missingActivity = "$clarifyActivity-gone"
            val missing = route(missingEvent, missingActivity, "clarify", "qa-gone", "Which color?", JSONArray())
            presentNativeActivity(app, source, missingEvent, missingActivity, "clarify", missing.getLong("expires_at"), missing, messageText = true)
            await("the second question has a reply action") { posted(missingEvent)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
            val goneAnswer = posted(missingEvent)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }
            manager.cancel(activityTag(source, missingActivity), 3)
            fixture.incomingNotification = null
            typeAnswer(goneAnswer, "Keep these words")
            val missingKind = dev.hermes.android.push.keptClarificationKind(source, missingEvent)
            await("the ended request has a recovery notice") { manager.activeNotifications.any { it.tag == "native:$missingKind" } }
            assertEquals("Keep these words", kotlinx.coroutines.runBlocking { dev.hermes.android.push.keptClarificationText(app.cache, scope, source, missingEvent) })
            assertEquals(0, posts(missingEvent))
            val tooLong = "x".repeat(CLARIFICATION_ANSWER_LIMIT + 1)
            val longEvent = "synthetic-long-$suffix"
            val longActivity = "$clarifyActivity-long"
            val long = route(longEvent, longActivity, "clarify", "qa-long", "Which color?", JSONArray())
            presentNativeActivity(app, source, longEvent, longActivity, "clarify", long.getLong("expires_at"), long, messageText = true)
            await("the last question has a reply action") { posted(longEvent)?.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true }
            typeAnswer(posted(longEvent)!!.actions.single { !it.remoteInputs.isNullOrEmpty() }, tooLong)
            val longKind = dev.hermes.android.push.keptClarificationKind(source, longEvent)
            await("a recovery notice keeps an oversized answer") {
                manager.activeNotifications.any { it.tag == "native:$longKind" &&
                    it.notification.extras.getCharSequence(Notification.EXTRA_TEXT) == serviceText(app, "Open Beacon to review.") }
            }
            val recovery = manager.activeNotifications.single { it.tag == "native:$longKind" }.notification
            val cacheAge = dev.hermes.android.data.ProjectionCache.MAX_AGE
            assertTrue("the recovery notice expires with its words", recovery.timeoutAfter in (cacheAge - 60_000)..cacheAge)
            assertEquals(tooLong, kotlinx.coroutines.runBlocking { dev.hermes.android.push.keptClarificationText(app.cache, scope, source, longEvent) })
            assertEquals("the oversized answer did not send", 0, posts(longEvent))
        } finally {
            unlocked()
            cancelNativeActivities(app, source)
            app.calls.uiVisible = oldUiVisible
            KeepConnectedService.clientFactoryForTest = factory
            prefs.edit().apply { if (old == null) remove(key) else putString(key, old) }.commit()
            app.auth.write(auth)
        }
    }

    /** Lock Beacon falls due with missed calls in the shade: the reason goes, the caller and both buttons stay, and one he has cleared meanwhile is not painted back. */
    @Test fun aMissedCallLosesItsReasonOnceTheLockIsDue() {
        // As above: Android sheds updates after a burst.
        Thread.sleep(6_000)
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val tags = listOf("fixture-due-missed", "fixture-due-cleared")
        fun posted(tag: String) = manager.activeNotifications.firstOrNull { it.tag == tag }?.notification
        fun reason(tag: String) = posted(tag)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        fun await(what: String, condition: () -> Boolean) {
            val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
            while (!condition() && android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
            assertTrue(what, condition())
        }
        val open = android.app.PendingIntent.getActivity(app, 0, android.content.Intent(app, BeaconActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
        ensureActivityChannels(manager, app)
        try {
            for (tag in tags) manager.notify(tag, 2, androidx.core.app.NotificationCompat.Builder(app, alertingChannel(manager, "hermes-messages", app))
                .setSmallIcon(R.drawable.ic_beacon_logo).setContentTitle("Fixture caller").setContentText("Synthetic reason")
                .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText("Synthetic reason")).setSilent(true).setAutoCancel(true).setContentIntent(open)
                .setGroup(MISSED_CALL_GROUP).addAction(R.drawable.ic_beacon_logo, "Call back", open).addAction(R.drawable.ic_beacon_logo, "Open chat", open).build())
            await("both missed calls say their reason") { tags.all { reason(it) == "Synthetic reason" } }
            val shown = manager.activeNotifications
            manager.cancel(tags[1], 2)
            await("he cleared the second") { posted(tags[1]) == null }
            repostNativeNoticesPublic(app, manager, shown, System.currentTimeMillis())
            await("the reason is gone from the shade: ${reason(tags[0])}") { reason(tags[0]) == "" }
            val bare = posted(tags[0])!!
            assertEquals("nor in the opened notice", "", bare.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
            assertEquals("Fixture caller", bare.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(listOf("Call back", "Open chat"), bare.actions.map { it.title.toString() })
            assertFalse("a bare notice is not posted again", repostNativeNoticesPublic(app, manager, manager.activeNotifications.filter { it.tag in tags }.toTypedArray(), System.currentTimeMillis()))
            assertEquals("the cleared one stays away", null, posted(tags[1]))
        } finally {
            tags.forEach { manager.cancel(it, 2) }
        }
    }

    @Test fun pluginQuestionAndApprovalUseThePhoneLanguage() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val language = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("native_ui_language", "ar")
        try {
            setAppLanguage(app, language)
            for (kind in listOf("clarify", "approval")) exercise(kind, translated = true)
        } finally { setAppLanguage(app, "") }
    }

    private fun exercise(kind:String, translated: Boolean = false, unbound: Boolean = false, messageText: Boolean = true) {
        val context = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val manager = context.getSystemService(NotificationManager::class.java)
        val source = "synthetic-activity-source-$kind"
        val event = "synthetic-approval-event"
        val activity = "synthetic-activity-${System.currentTimeMillis()}"
        val origin = "https://notification-fixture.invalid"
        val previousAuth = context.auth.read(origin)
        val auth = AuthContext(origin, emptyList(), "synthetic-owner", "default", backend = "hermes-dashboard", nativeProvider = "fixture")
        val prefs = context.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val route = json("kind" to kind,"request_id" to "qa-prompt","text_reply" to (kind=="clarify"),"preview" to json("complete" to true,"title" to "Beacon needs approval", "body" to "Read the synthetic test folder"),
            "actions" to JSONArray(listOf("once", "session", "always", "deny").map { json("value" to it, "label" to it) }))
        if (unbound) route.remove("request_id")
        if (!messageText) route.put("chat_title", "Synthetic private chat")
        try {
            presentNativeActivity(context, source, event, activity, kind, System.currentTimeMillis()/1000+120, route, messageText = messageText)
            assertTrue("An unregistered source cannot post", manager.activeNotifications.none { it.notification.extras.getString("native_source") == source })
            context.auth.write(auth)
            val binding = json("source" to source, "origin" to origin, "owner" to auth.owner, "profile" to auth.profile, "native_provider" to auth.nativeProvider, "backend" to "hermes-dashboard")
            assertTrue(prefs.edit().putString(key, android.util.Base64.encodeToString(context.cipher.encrypt(binding.toString().toByteArray(), key), android.util.Base64.NO_WRAP)).commit())
            val arabic = translated && java.util.Locale.getDefault().language == "ar"
            val question = kind == "clarify"
            val title = if (question) "Question for you" else "Approval needed"
            val body = if (question) "Open Beacon to answer." else "Open Beacon to review the request."
            if (translated) {
                route.getJSONObject("preview").put("title", title).put("body", body).put("complete", false)
                route.put("actions", JSONArray()) // The plugin's fixed preview has no disclosed answers.
            }
            presentNativeActivity(context, source, event, activity, kind, System.currentTimeMillis()/1000+120, route, messageText = messageText)
            val deadline = System.currentTimeMillis()+3000
            while (manager.activeNotifications.none { it.notification.extras.getString("native_source") == source } && System.currentTimeMillis()<deadline) Thread.sleep(20)
            val posted = manager.activeNotifications.single { it.notification.extras.getString("native_source") == source }
            val notification = posted.notification
            if (!messageText) {
                val fallback = notificationFallback(kind) { serviceText(context, it) }
                assertEquals(fallback.first, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                assertEquals(fallback.second, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                assertTrue(notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).isNullOrEmpty())
                assertEquals(serviceText(context, "Open Beacon to review."), notification.publicVersion.extras.getString(Notification.EXTRA_TEXT))
                assertEquals(listOf(serviceText(context, "Review", "Review notification action")), notification.actions.map { it.title.toString() })
                assertTrue(notification.actions.all { it.remoteInputs.isNullOrEmpty() })
                return
            }
            if (unbound) {
                val only = notification.actions.single()
                assertEquals(serviceText(context, "Open chat"), only.title.toString())
                assertTrue(only.remoteInputs.isNullOrEmpty())
                assertEquals(notification.contentIntent, only.actionIntent)
                val open = android.content.Intent(context, BeaconActivity::class.java)
                    .setData(android.net.Uri.parse("hermes://activity/${"$source\u0000$event".digest()}"))
                assertEquals(android.app.PendingIntent.getActivity(context,0,open,android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE), only.actionIntent)
                val body = if (kind == "approval") "Open Beacon to review the request." else "Open Beacon to answer."
                assertEquals(serviceText(context,body),notification.extras.getString(Notification.EXTRA_TEXT))
                return
            }
            if (translated) {
                val expectedTitle = if (arabic) (if (question) "سؤال لك" else "موافقة مطلوبة") else title
                val expectedBody = if (arabic) (if (question) "افتح Beacon للإجابة." else "افتح Beacon لمراجعة الطلب.") else body
                assertEquals(expectedTitle, notification.extras.getString(Notification.EXTRA_TITLE))
                assertEquals(expectedBody, notification.extras.getString(Notification.EXTRA_TEXT))
                assertEquals(if (arabic) "مراجعة" else "Review", notification.actions.last().title.toString())
                assertEquals(if (arabic) "نشاط Beacon" else "Beacon activity", notification.publicVersion.extras.getString(Notification.EXTRA_TITLE))
                assertEquals(if (arabic) "افتح Beacon للمراجعة." else "Open Beacon to review.", notification.publicVersion.extras.getString(Notification.EXTRA_TEXT))
                if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("capture_alert") == "1") {
                    captureAlert(context, source, expectedTitle, expectedBody, kind)
                }
                return
            }
            assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals("Urgent requests must be eligible for heads-up popups",NotificationManager.IMPORTANCE_HIGH,manager.getNotificationChannel(notification.channelId).importance)
            assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
            assertEquals("Read the synthetic test folder", notification.extras.getString(Notification.EXTRA_TEXT))
            // The plugin's fixed title and button label are shown in the app's words (slop list rows 10.14, 10.15); a question's own choices stay as written.
            assertEquals("Approval needed", notification.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("Question for you", dev.hermes.android.push.activityTitleWords(context, "Beacon asks"))
            assertEquals("Allow for this chat", dev.hermes.android.push.activityLabelWords(context, "approval", "Allow session"))
            assertEquals("Allow session", dev.hermes.android.push.activityLabelWords(context, "clarify", "Allow session"))
            assertFalse(notification.publicVersion.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("folder"))
            assertEquals(if(kind=="approval") listOf("once", "session", "deny") else listOf("once","session","Answer"), notification.actions.map { it.title.toString() })
            if(kind=="clarify") assertEquals("answer",notification.actions.last().remoteInputs.single().resultKey)
            assertTrue(notification.actions.all { it.actionIntent.creatorPackage == context.packageName })
            if(Build.VERSION.SDK_INT>=31) assertTrue(notification.actions.all { it.isAuthenticationRequired })
            if (Build.VERSION.SDK_INT >= 36) {
                assertTrue(notification.extras.getBoolean("android.requestPromotedOngoing"))
                if(manager.canPostPromotedNotifications()) assertTrue(notification.hasPromotableCharacteristics())
            }
            route.getJSONObject("preview").put("complete",false)
            presentNativeActivity(context,source,event,activity,kind,System.currentTimeMillis()/1000+120,route,messageText = messageText)
            val incompleteDeadline=System.currentTimeMillis()+3000
            while(manager.activeNotifications.firstOrNull { it.notification.extras.getString("native_source")==source }?.notification?.actions?.none { it.title.toString()=="Review" }==true&&System.currentTimeMillis()<incompleteDeadline) Thread.sleep(20)
            val incomplete=manager.activeNotifications.single { it.notification.extras.getString("native_source")==source }.notification
            assertEquals(if(kind=="approval") listOf("deny","Review") else listOf("Review"),incomplete.actions.map { it.title.toString() })
            assertTrue("A hidden question must not offer blind text input",incomplete.actions.all { it.remoteInputs.isNullOrEmpty() })
            presentNativeActivity(context, source, "synthetic-settled-event", activity, "activity_end", System.currentTimeMillis()/1000+120)
            val cancelledDeadline = System.currentTimeMillis()+3000
            while (manager.activeNotifications.any { it.notification.extras.getString("native_source") == source } && System.currentTimeMillis()<cancelledDeadline) Thread.sleep(20)
            assertTrue("Android must remove the settled activity", manager.activeNotifications.none { it.notification.extras.getString("native_source") == source })
            // A delayed authenticated preview or duplicate push cannot resurrect an answered request.
            presentNativeActivity(context,source,event,activity,kind,System.currentTimeMillis()/1000+120,route,messageText = messageText)
            Thread.sleep(100)
            assertTrue("Settled activity must remain gone after a late refresh",manager.activeNotifications.none { it.notification.extras.getString("native_source")==source })
            presentNativeActivity(context, source, event, activity, kind, System.currentTimeMillis()/1000-1, route)
            assertTrue(manager.activeNotifications.none { it.notification.extras.getString("native_source") == source })
            java.io.File(context.filesDir, "native-activity-probe.json").writeText(json("sdk" to Build.VERSION.SDK_INT, "actions" to JSONArray(notification.actions.map { it.title.toString() }), "private_visibility" to (notification.visibility == Notification.VISIBILITY_PRIVATE), "promotion_allowed" to if(Build.VERSION.SDK_INT>=36) manager.canPostPromotedNotifications() else false, "promotion_requested" to notification.extras.getBoolean("android.requestPromotedOngoing"), "promotable" to if(Build.VERSION.SDK_INT>=36) notification.hasPromotableCharacteristics() else false, "unauthorized_rejected" to true, "expired_rejected" to true, "settled_removed" to true).toString())
        } finally { cancelNativeActivities(context, source); prefs.edit().remove(key).commit(); context.auth.write(previousAuth) }
    }

    private fun captureAlert(context: BeaconApplication, source: String, title: String, body: String, kind: String) {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        fun shell(command: String) = automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
        val service = automation.serviceInfo
        val flags = service.flags
        service.flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = service
        try {
            shell("cmd statusbar expand-notifications")
            Thread.sleep(2_000)
            val label = automation.windows.firstNotNullOfOrNull { it.root?.findAccessibilityNodeInfosByText(title)?.firstOrNull { node -> node.text?.toString() == title } }
            val row = label?.let { generateSequence(it) { node -> node.parent }.firstOrNull { node -> node.isClickable && node.findAccessibilityNodeInfosByText(body).isNotEmpty() } }
            val screen = requireNotNull(automation.takeScreenshot())
            val bounds = android.graphics.Rect()
            row?.getBoundsInScreen(bounds)
            val image = if (bounds.intersect(0, 0, screen.width, screen.height)) {
                android.graphics.Bitmap.createBitmap(screen, bounds.left, bounds.top, bounds.width(), bounds.height())
            } else {
                // Some SystemUI versions omit notification rows from accessibility. Capture the shade only on the clean fixture device.
                val keys = shell("cmd notification list").lineSequence().filter(String::isNotBlank).map { it.split('|') }.toList()
                check(keys.any { it.getOrNull(1) == context.packageName } && keys.all { key ->
                    key.getOrNull(1) == context.packageName || key.getOrNull(1) == "android" && key.getOrNull(2) == "19" ||
                        key.getOrNull(1) == "dev.hermes.android.stable" && key.getOrNull(2) == "4082" && key.getOrNull(3) == "null" // Keep connected
                })
                check(context.getSystemService(NotificationManager::class.java).activeNotifications.all { it.notification.extras.getString("native_source") == source })
                screen
            }
            val dir = java.io.File(context.filesDir, "native-activity").apply { mkdirs() }
            java.io.File(dir, "${java.util.Locale.getDefault().language}-$kind.png").outputStream().use { assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            if (image !== screen) image.recycle()
            screen.recycle()
        } finally {
            shell("cmd statusbar collapse")
            service.flags = flags
            automation.serviceInfo = service
        }
    }
}
