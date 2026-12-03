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

    @Test fun ongoingRequestHasPrivateActionsFallbackAndLifecycle() = exercise("approval")
    @Test fun questionOffersChoicesAndFreeTextWithPrivateLifecycle() = exercise("clarify")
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
            presentNativeActivity(app, source, event, activity, "clarify", route.getLong("expires_at"), route)
            await("shade button present") { posted()?.actions?.any { it.title == "Amber" } == true }
            val stale = posted()!!.actions.single().actionIntent
            route.put("request_id", "different-question")
            stale.send()
            await("a changed prompt opens the chat") { posted()?.let { it.contentIntent != null && it.actions?.singleOrNull()?.actionIntent == it.contentIntent } == true }
            assertEquals("No answer to the replacement request", 0, posts())
            route.put("request_id", "qa-question")
            presentNativeActivity(app, source, event, activity, "clarify", route.getLong("expires_at"), route)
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
        val tags = mutableListOf<String>()
        fun fetched(kind: String, title: String, body: String): Pair<String, String> {
            val route = fixture.emitTaskResult(conversationId = "chat-b").apply {
                put("source_ref", source); put("kind", kind); put("preview", json("title" to title, "body" to body))
            }
            val event = route.string("event_id")
            val conversation = route.string("conversation_ref")
            val tag = "$source\u0000$event".digest()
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
            for (tag in replies) manager.notify(tag, 1, Notification.Builder(context, promptNotificationChannel(manager))
                .setSmallIcon(R.drawable.ic_beacon_notification).setContentTitle("Beacon Â· Reply ready").setContentText("A reply is ready.").build())
            Thread.sleep(300)
            val route = json("kind" to "clarify", "request_id" to "qa-question", "text_reply" to true, "preview" to json("complete" to true, "title" to "Beacon asks", "body" to "Synthetic busy shade question"),
                "actions" to JSONArray(listOf("red", "blue").map { json("value" to it, "label" to it) }))
            presentNativeActivity(context, source, "synthetic-busy-question", activity, "clarify", System.currentTimeMillis()/1000+120, route)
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
            presentNativeActivity(context, source, "synthetic-locale-question", activity, "clarify", System.currentTimeMillis()/1000+120, route)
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

    @Test fun pluginQuestionAndApprovalUseThePhoneLanguage() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val language = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("native_ui_language", "ar")
        try {
            setAppLanguage(app, language)
            for (kind in listOf("clarify", "approval")) exercise(kind, translated = true)
        } finally { setAppLanguage(app, "") }
    }

    private fun exercise(kind:String, translated: Boolean = false, unbound: Boolean = false) {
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
        try {
            presentNativeActivity(context, source, event, activity, kind, System.currentTimeMillis()/1000+120, route)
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
            presentNativeActivity(context, source, event, activity, kind, System.currentTimeMillis()/1000+120, route)
            val deadline = System.currentTimeMillis()+3000
            while (manager.activeNotifications.none { it.notification.extras.getString("native_source") == source } && System.currentTimeMillis()<deadline) Thread.sleep(20)
            val posted = manager.activeNotifications.single { it.notification.extras.getString("native_source") == source }
            val notification = posted.notification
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
            presentNativeActivity(context,source,event,activity,kind,System.currentTimeMillis()/1000+120,route)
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
            presentNativeActivity(context,source,event,activity,kind,System.currentTimeMillis()/1000+120,route)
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
