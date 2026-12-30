package dev.hermes.android.push

import android.app.Notification
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BackgroundActivityFixture
import dev.hermes.android.BeaconApplication
import dev.hermes.android.agentphone.AgentApprovals
import dev.hermes.android.agentphone.ApprovalLink
import dev.hermes.android.agentphone.approvalAccount
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.data.AgentPhoneAnswer
import dev.hermes.android.ui.LockLeave
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.arrivalConfirmed
import dev.hermes.android.ui.bootCount
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class BackgroundActivityNotificationDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    /** Android drops a package's notice updates above five per second; give each synthetic case fresh headroom. */
    @Before fun spaceSyntheticNotifications() {
        Thread.sleep(1_500)
    }

    @Test fun routineLoopTicksReplaceOneSilentNoticeWithTheLatestReport() {
        BackgroundActivityFixture(app).use { fixture ->
            val before = DeliveryLog.lastAlertAt(app)
            val tag = activityTag(fixture.source, fixture.activity)
            fun tick(id: String, report: String) {
                spaceSyntheticNotifications()   // real ticks are minutes apart
                val preview = receivePush(app, fixture.data("completion", id).plus("tick" to "loop"), null, deferPreview = true)
                assertNotNull(preview)
                assertEquals("loop", preview!!.tick)
                assertEquals(fixture.activity, preview.activity)
                val route = json("source_ref" to fixture.source, "event_id" to id, "owner_id" to fixture.scope.owner,
                    "profile" to fixture.scope.profile, "conversation_ref" to fixture.conversationRef, "kind" to "completion",
                    "session_id" to "", "activity_ref" to fixture.activity, "tick" to "loop",
                    "preview" to json("title" to "Loop", "body" to report))
                assertTrue(runBlocking {
                    refreshNotificationPreviewInline(app, fixture.source, id, fixture.conversationRef, "completion", route, "loop", fixture.activity)
                })
                fixture.await {
                    fixture.manager.activeNotifications.any { posted -> posted.tag == tag && posted.id == TICK_NOTICE_ID &&
                        posted.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() == report }
                }
            }
            tick("tick-one-${fixture.event}", "First report")
            tick("tick-two-${fixture.event}", "Second report")
            tick("tick-three-${fixture.event}", "Third report")
            val active = fixture.manager.activeNotifications.filter { it.tag == tag && it.id == TICK_NOTICE_ID }
            assertEquals("three ticks keep one silent notice", 1, active.size)
            val notice = active.single().notification
            assertEquals("Loop task", notice.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals("Third report", notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            val channel = checkNotNull(fixture.manager.getNotificationChannel(notice.channelId))
            assertEquals("hermes-working", notice.channelId)
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
            assertFalse(channel.shouldVibrate())
            assertNull(notice.sound)
            assertTrue(notice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals("routine ticks do not count as loud alerts", before, DeliveryLog.lastAlertAt(app))
            assertTrue(fixture.manager.activeNotifications.none { it.tag == tag && it.id == 1 })
        }
    }

    @Test fun failedTickAndCompletedLoopUseRealAlerts() {
        fun realAlert(kind: String, tick: String, prefix: String, message: String) {
            BackgroundActivityFixture(app).use { fixture ->
                app.calls.uiVisible = false
                val tag = activityTag(fixture.source, fixture.activity)
                assertNotNull(receivePush(app, fixture.data("completion", "tick-${fixture.event}").plus("tick" to "loop"), null, deferPreview = true))
                fixture.await { fixture.manager.activeNotifications.any { it.tag == tag && it.id == TICK_NOTICE_ID } }
                val id = "$prefix-${fixture.event}"
                val sentAt = System.currentTimeMillis()
                assertNotNull(receivePush(app, fixture.data(kind, id).plus("tick" to tick), null, deferPreview = true))
                fixture.await { fixture.card(id) != null }
                assertTrue(message, fixture.manager.activeNotifications.none { it.tag == tag && it.id == TICK_NOTICE_ID })
                val alert = checkNotNull(fixture.card(id))
                assertEquals(NotificationManager.IMPORTANCE_HIGH, fixture.manager.getNotificationChannel(alert.channelId)?.importance)
                assertTrue(DeliveryLog.lastAlertAt(app) >= sentAt)
            }
        }
        realAlert("failure", "tick_failure", "failed", "the failed tick replaces its silent notice with a real alert")
        realAlert("completion", "loop_complete", "final", "the loop-completing reply replaces the silent notice with a real alert")
    }

    @Test fun aNewPhoneNoticeOffersRemoveOnlyWhenHermesNamesThePhone() {
        BackgroundActivityFixture(app).use { fixture ->
            fun actions(id: String, extra: Map<String, String>): List<String> {
                assertNotNull(receivePush(app, fixture.data("device_linked", id).minus("activity_ref") + extra, null, deferPreview = true))
                fixture.await { fixture.card(id) != null }
                return checkNotNull(fixture.card(id)).actions.orEmpty().map { it.title.toString() }
            }
            assertEquals(listOf(serviceText(app, "Remove")), actions("linked-${fixture.event}", mapOf("linked_device" to "joined-phone")))
            assertEquals("an older plugin names no phone", emptyList<String>(), actions("unnamed-${fixture.event}", emptyMap()))
        }
    }

    /** 192 M4: signing out of one server takes what it sent out of the shade, and the "Sent" of its chats and its agent phone's question; what another server sent stays. */
    @Test fun signingOutTakesOnlyThatServersNoticesAway() {
        BackgroundActivityFixture(app).use { his -> BackgroundActivityFixture(app, "https://other-notice-fixture.invalid").use { other ->
            fun question(server: BackgroundActivityFixture) = server.event.digest().take(32)
            fun fill(server: BackgroundActivityFixture): List<Pair<String?, Int>> {
                val open = json("approvals" to JSONArray(listOf(json("id" to question(server), "kind" to "agent_phone_action", "expires_in_seconds" to 110, "risk" to "payment", "app" to "Kanto Foods", "label" to "Place order", "amount" to "£12.40"))))
                runBlocking { AgentApprovals.refresh(app, ApprovalLink(approvalAccount(server.scope), { _, _, _, _ -> AgentPhoneAnswer(200, open) }, server.scope), server.source) }
                val (reply, linked, tick) = listOf("reply", "linked", "tick").map { "$it-${server.event}" }
                assertNotNull(receivePush(app, server.data("completion", reply).minus("activity_ref"), null, deferPreview = true)); Thread.sleep(400)
                assertNotNull(receivePush(app, server.data("device_linked", linked).minus("activity_ref"), null, deferPreview = true)); Thread.sleep(400)
                assertNotNull(receivePush(app, server.data("completion", tick).plus("tick" to "loop"), null, deferPreview = true)); Thread.sleep(400)
                runBlocking { showSentNotice(app, dev.hermes.android.core.PendingSend("sent-${server.event}", server.chat, dev.hermes.android.core.Draft("Meet at the harbour")), inFront = false) }
                return listOf(pushNoticeTag(server.source, reply, server.conversationRef, "completion") to 1, pushNoticeTag(server.source, linked, server.conversationRef, "device_linked") to 1,
                    activityTag(server.source, server.activity) to TICK_NOTICE_ID, "sent:sent-${server.event}" to 1, "agent-phone:${question(server)}" to 7)
            }
            fun stands(notice: Pair<String?, Int>) = his.manager.activeNotifications.any { it.tag == notice.first && it.id == notice.second }
            try {
                val gone = fill(his); val stay = fill(other)
                his.await { (gone + stay).all(::stands) }
                app.push.prepareOwnerRevocation(his.scope, dev.hermes.android.data.DeviceRemovalAuthority(his.scope) { remove -> remove(); true })
                runBlocking { dev.hermes.android.agentphone.forgetAgentPhoneAccount(app, his.scope) }
                Thread.sleep(1_000)
                assertEquals("what the server he left had sent", emptyList<Any>(), gone.filter(::stands))
                assertEquals("what the other server sent", stay, stay.filter(::stands))
            } finally { listOf(his, other).forEach {
                it.manager.cancel("sent:sent-${it.event}", 1); it.manager.cancel("agent-phone:${question(it)}", 7)
                runBlocking { AgentApprovals.board.forget(approvalAccount(it.scope)) }
            } }
        } }
    }

    @Test fun repliesInOneChatShareOneNotification() {
        BackgroundActivityFixture(app).use { fixture ->
            val before = fixture.manager.activeNotifications.filter { it.id == 1 }.map { it.tag }.toSet()
            val first = "first-${fixture.event}"
            val second = "second-${fixture.event}"
            assertNotNull(receivePush(app, fixture.data("completion", first).minus("activity_ref"), null, deferPreview = true))
            Thread.sleep(600)
            assertNotNull(receivePush(app, fixture.data("completion", second).minus("activity_ref"), null, deferPreview = true))
            fixture.await { fixture.manager.activeNotifications.count { it.id == 1 && it.tag !in before } >= 1 }
            Thread.sleep(600)
            val created = fixture.manager.activeNotifications.filter { it.id == 1 && it.tag !in before }
            assertEquals("one chat must have one notification", 1, created.size)
        }
    }

    @Test fun aReplyAfterItsChatWasReadBringsOnlyItsOwnWordsBackToTheShade() {
        BackgroundActivityFixture(app).use { fixture ->
            fixture.setAlertMessageText(true)
            val before = fixture.manager.activeNotifications.filter { it.id == 1 }.map { it.tag }.toSet()
            fun standing() = fixture.manager.activeNotifications.firstOrNull { it.id == 1 && it.tag !in before }
            fun words() = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(standing()!!.notification)?.messages.orEmpty().map { it.text.toString() }
            fun suppressed() = standing()?.notification?.bubbleMetadata?.isNotificationSuppressed
            assertNotNull(receivePush(app, fixture.data("completion", "first-${fixture.event}").minus("activity_ref"), null, deferPreview = true))
            fixture.await { standing() != null }
            val first = standing()!!
            val beacon = Person.Builder().setName("Beacon").build()
            // Android takes the bubble off a notice whose chat has no published shortcut.
            val shortcut = dev.hermes.android.shortcuts.conversationShortcutId(fixture.chat.session)
            dev.hermes.android.shortcuts.ensure(app, fixture.chat.session, "Synthetic chat")
            // The chat has been read in Beacon: its bubble carries the old words, its notice is out of the shade.
            fixture.manager.notify(first.tag, 1, NotificationCompat.Builder(app, first.notification).setOnlyAlertOnce(true).setShortcutId(shortcut)
                .setStyle(NotificationCompat.MessagingStyle(Person.Builder().setName("You").build())
                    .addMessage("Synthetic read words", System.currentTimeMillis(), beacon).addMessage("Synthetic read answer", System.currentTimeMillis(), null as Person?))
                .setBubbleMetadata(chatBubbleMetadata(app, fixture.chat.session, fixture.source, fixture.event).read(true)).build())
            fixture.await { suppressed() == true && words().size == 2 }
            Thread.sleep(600)
            assertNotNull(receivePush(app, fixture.data("completion", "second-${fixture.event}").minus("activity_ref"), null, deferPreview = true))
            fixture.await { suppressed() == false }
            assertEquals("the read words stay gone", emptyList<String>(), words().filter { it.startsWith("Synthetic read") })
            assertEquals("the new reply is there", 1, words().size)
            androidx.core.content.pm.ShortcutManagerCompat.removeLongLivedShortcuts(app, listOf(shortcut))
        }
    }

    @Test fun workingNoticeUsesClockAndPromotesOnlyAProvenPhoneTurn() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val start = System.currentTimeMillis() - 120_000
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", System.currentTimeMillis() / 1000 + 120, createdAt = start)
            assertTrue("A turn not proven to be this phone's posts nothing", fixture.manager.activeNotifications.none { it.tag == fixture.nativeTag && it.id == 3 })
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", System.currentTimeMillis() / 1000 + 120, ownTurn = true, createdAt = start)
            fixture.await { fixture.manager.activeNotifications.any { it.tag == fixture.nativeTag && it.id == 3 } }
            fun currentOrNull() = fixture.manager.activeNotifications.firstOrNull { it.tag == fixture.nativeTag && it.id == 3 }?.notification
            fun current() = checkNotNull(currentOrNull())
            assertTrue(current().extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            assertEquals(android.os.Build.VERSION.SDK_INT >= 36, current().extras.getBoolean("android.requestPromotedOngoing"))
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", System.currentTimeMillis() / 1000 + 120, ownTurn = true, createdAt = start)
            if (android.os.Build.VERSION.SDK_INT >= 36) fixture.await { currentOrNull()?.extras?.getBoolean("android.requestPromotedOngoing") == true }
            val promptActivity = fixture.activity + "-prompt"
            fixture.rememberActivity(promptActivity)
            val route = json("kind" to "approval", "request_id" to "synthetic-request", "preview" to json("complete" to true, "title" to "Approval needed", "body" to "Synthetic action"),
                "actions" to JSONArray().put(json("value" to "deny", "label" to "Deny")))
            presentNativeActivity(app, fixture.source, fixture.event + "-prompt", promptActivity, "approval", System.currentTimeMillis() / 1000 + 120, route, messageText = true)
            fixture.await {
                fixture.manager.activeNotifications.any {
                    it.id == 3 && it.notification.extras.getString("native_source") == fixture.source &&
                        it.notification.extras.getString("native_prompt_activity") == promptActivity
                }
            }
            assertEquals(fixture.nativeTag, fixture.manager.activeNotifications.single {
                it.id == 3 && it.notification.extras.getString("native_source") == fixture.source &&
                    it.notification.extras.getString("native_prompt_activity") == promptActivity
            }.tag)
            assertEquals(1, fixture.manager.activeNotifications.count { it.id == 3 && it.notification.extras.getString("native_source") == fixture.source })
            assertEquals(promptActivity, current().extras.getString("native_prompt_activity"))
            assertNotEquals("hermes-working", current().channelId)
            assertEquals("Deny", current().actions.single().title.toString())
            app.calls.uiVisible = true
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", System.currentTimeMillis() / 1000 + 120)
            assertEquals(promptActivity, current().extras.getString("native_prompt_activity"))
            app.calls.uiVisible = false
            presentNativeActivity(app, fixture.source, fixture.event + "-prompt", promptActivity, "activity_end", System.currentTimeMillis() / 1000 + 120)
            fixture.await { currentOrNull()?.let { it.extras.getString("native_prompt_activity").isNullOrBlank() } == true }
            assertTrue(current().actions.isNullOrEmpty())
            assertFalse(current().extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("Synthetic action"))
            assertEquals("working", current().extras.getString("native_kind"))
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "activity_end", System.currentTimeMillis() / 1000 + 120, outcome = "stopped")
            fixture.await { currentOrNull()?.extras?.getString("native_kind") == "ended" }
            val ended = current()
            assertFalse(ended.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            assertTrue(ended.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("2 min"))
            assertEquals(0, ended.flags and Notification.FLAG_ONGOING_EVENT)
        }
    }

    @Test fun ownTurnWorkingPushRequestsTheReadWithHermesEncryptedConversationRef() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            fixture.setRunningTurn("synthetic-phone-send")
            assertNotNull("the marker belongs to the real session", runBlocking { app.cache.read(fixture.chat, "running-turn") })
            assertTrue(fixture.conversationRef.length == 64 && fixture.conversationRef != fixture.chat.session)
            val direct = receivePush(app, fixture.data("working"), null, deferPreview = true)
            assertNotNull("Working must read the route so ownNotificationTurn can use the real session id", direct)
            assertEquals(fixture.conversationRef, direct!!.conversation)
            val event = json("source_ref" to fixture.source, "event_id" to "keep-${fixture.event}",
                "conversation_ref" to fixture.conversationRef, "kind" to "working", "activity_ref" to fixture.activity,
                "expires_at" to (System.currentTimeMillis() / 1000 + 300), "created" to (System.currentTimeMillis() / 1000).toDouble())
            val connected = receivePush(app, keepConnectedPushData(event), null, deferPreview = true)
            assertNotNull("Keep connected uses the same own-turn Working read", connected)
            assertEquals(fixture.conversationRef, connected!!.conversation)
        }
    }

    private fun BackgroundActivityFixture.notice() = manager.activeNotifications.firstOrNull { it.tag == nativeTag && it.id == 3 }?.notification
    private fun Notification.template() = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()

    /** 428: once the request was answered the bar came back as if nothing had been asked. A question leaves no mark. */
    @Test fun theBarMarksWhereTheTurnAskedForApproval() {
        assumeTrue("Android 16 draws the bar", android.os.Build.VERSION.SDK_INT >= 36)
        // The bar was last read at two tools; a newer plugin says the turn asked after five, an older one says nothing. A request is
        // posted twice, first without that detail. In the last round an earlier approval already stands at two.
        for ((kind, asks, marks) in listOf(
            Triple("clarify", listOf<Int?>(5), emptyList<Int>()), Triple("approval", listOf<Int?>(null), listOf(2)),
            Triple("approval", listOf<Int?>(5), listOf(5)), Triple("approval", listOf(null, 5), listOf(2, 5)),
        )) BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val expires = System.currentTimeMillis() / 1000 + 120
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires, json("tool_count" to 2), ownTurn = true)
            fixture.await { fixture.notice()?.template()?.endsWith("ProgressStyle") == true }
            asks.forEachIndexed { index, asked ->
                val prompt = fixture.activity + "-prompt" + index
                fixture.rememberActivity(prompt)
                fun post(route: org.json.JSONObject?) = presentNativeActivity(app, fixture.source, fixture.event + "-prompt" + index, prompt, kind, expires, route)
                post(null)
                fixture.await { fixture.notice()?.extras?.getString("native_prompt_activity") == prompt }
                spaceSyntheticNotifications()
                post(json("kind" to kind, "request_id" to "synthetic-request", "preview" to json("complete" to true, "title" to "Synthetic request", "body" to "Synthetic action"))
                    .apply { asked?.let { put("tool_count", it) } })
                fixture.await { fixture.notice()?.extras?.getInt("native_live_segments") == (asked?.takeIf { kind == "approval" } ?: 2) }
                assertTrue("$kind: the request keeps its full words while it waits", fixture.notice()!!.template().endsWith("BigTextStyle"))
                presentNativeActivity(app, fixture.source, fixture.event + "-prompt" + index, prompt, "activity_end", expires)
                fixture.await { fixture.notice()?.let { it.extras.getString("native_prompt_activity").isNullOrBlank() && it.template().endsWith("ProgressStyle") } == true }
                spaceSyntheticNotifications()
            }
            val bar = Notification.Builder.recoverBuilder(app, fixture.notice()!!).style as Notification.ProgressStyle
            assertEquals("$kind: the bar keeps its pieces", if (5 in marks) 6 else 3, bar.progressSegments.size)
            assertEquals("$kind: the marks on the bar", marks, bar.progressPoints.map { it.position })
        }
    }

    /** 428: a request that came before its turn's clock was cut to one line by the bar, with Allow beside it. */
    @Test fun aCommandThatCameBeforeTheClockCanBeReadWholeWhileAllowIsOffered() {
        assumeTrue("Android 16 draws the bar", android.os.Build.VERSION.SDK_INT >= 36)
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val expires = System.currentTimeMillis() / 1000 + 120
            val prompt = fixture.activity + "-prompt"
            val command = (1..20).joinToString(" && ") { "echo synthetic-step-$it" }
            fixture.rememberActivity(prompt)
            presentNativeActivity(app, fixture.source, fixture.event + "-prompt", prompt, "approval", expires,
                json("kind" to "approval", "request_id" to "synthetic-request", "preview" to json("complete" to true, "title" to "Approval needed", "body" to command),
                    "actions" to JSONArray().put(json("value" to "once", "label" to "Allow once")).put(json("value" to "deny", "label" to "Deny"))), messageText = true)
            fixture.await { fixture.manager.activeNotifications.any { it.id == 3 && it.notification.extras.getString("native_prompt_activity") == prompt } }
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires, json("tool_count" to 3), ownTurn = true)
            fixture.await { fixture.notice()?.extras?.getString("native_prompt_activity") == prompt }
            val joined = fixture.notice()!!
            assertEquals(listOf("Allow once", "Deny"), joined.actions.map { it.title.toString() })
            assertTrue("the notice opens to the whole command: ${joined.template()}", joined.template().endsWith("BigTextStyle"))
            assertEquals(command, joined.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        }
    }

    /** Live (25 Dec): the notice of "Schedule this job?" dropped down over the card itself. In another chat it still rings, as soon as that chat is known. */
    @Test fun aRequestOfTheChatOnScreenOnlyWaitsInTheShade() {
        BackgroundActivityFixture(app).use { fixture ->
            val before = ShownChat.scope
            try {
                ShownChat.scope = fixture.scope.copy(session = "").session("chat-on-screen")
                val prompt = fixture.activity + "-prompt"
                fixture.rememberActivity(prompt)
                fun posted() = fixture.manager.activeNotifications.firstOrNull { it.id == 3 && it.notification.extras.getString("native_prompt_activity") == prompt }?.notification
                var event = fixture.event + "-prompt"
                fun post(chat: String?) = presentNativeActivity(app, fixture.source, event, prompt, "approval", System.currentTimeMillis() / 1000 + 120,
                    chat?.let { json("kind" to "approval", "session_id" to it, "request_id" to "synthetic-request", "preview" to json("complete" to true, "title" to "Approval needed", "body" to "Asked in $it")) }, messageText = true)
                fun quiet() = posted()?.isQuiet == true
                post(null)
                fixture.await { posted() != null }
                assertTrue("not known yet which chat asks", quiet())
                spaceSyntheticNotifications()
                post("chat-on-screen")
                fixture.await { posted()?.extras?.getCharSequence(Notification.EXTRA_TEXT).toString() == "Asked in chat-on-screen" }
                assertTrue("its card is on the screen", quiet())
                spaceSyntheticNotifications()
                post("another-chat")
                fixture.await { posted()?.extras?.getCharSequence(Notification.EXTRA_TEXT).toString() == "Asked in another-chat" }
                assertFalse("another chat's request is heard", quiet())
                assertEquals("though its quiet notice stood already", 0, posted()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE)
                spaceSyntheticNotifications()
                post("another-chat")
                fixture.await { posted()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0 }
                assertFalse("its second post changes the heard notice in place, so its banner stays up", quiet())
                spaceSyntheticNotifications()
                post(null)
                assertEquals("a poorer repeat keeps the verified request", "Asked in another-chat", posted()?.extras?.getCharSequence(Notification.EXTRA_TEXT).toString())
                fixture.manager.cancelAll()
                fixture.await { posted() == null }
                event = fixture.event + "-unread"
                post(null)
                fixture.await { quiet() }
                spaceSyntheticNotifications()
                ringUnreadRequest(app, fixture.source, event)
                fixture.await { posted() != null && !quiet() }
                assertEquals("its chat could not be read, so it is heard", 0, posted()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE)
            } finally { ShownChat.scope = before }
        }
    }

    @Test fun aRetriedPreviewCannotRingAnEndedRequestStillInTheShadeSnapshot() {
        BackgroundActivityFixture(app).use { fixture ->
            val before = ShownChat.scope
            try {
                ShownChat.scope = fixture.scope.session("chat-on-screen")
                val prompt = fixture.activity + "-ended-preview"
                val event = fixture.event + "-ended-preview"
                fixture.rememberActivity(prompt)
                fun posted() = fixture.manager.activeNotifications.firstOrNull {
                    it.id == 3 && it.notification.extras.getString("native_prompt_activity") == prompt
                }
                presentNativeActivity(app, fixture.source, event, prompt, "approval", System.currentTimeMillis() / 1000 + 120)
                fixture.await { posted()?.notification?.isQuiet == true }
                val stale = requireNotNull(posted())
                presentNativeActivity(app, fixture.source, event, prompt, "activity_end", 0)
                fixture.await { posted() == null }
                // Keep the previous quiet card visible to the failed read, as when Android has not applied the cancel yet.
                fixture.manager.notify(stale.tag, stale.id, stale.notification)
                fixture.await { posted()?.notification?.isQuiet == true }
                ringUnreadRequest(app, fixture.source, event)
                spaceSyntheticNotifications()
                assertEquals(true, posted()?.notification?.isQuiet)
            } finally { ShownChat.scope = before }
        }
    }

    @Test fun workingNoticeStaysAwayWhileBeaconIsVisible() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = true
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", System.currentTimeMillis() / 1000 + 120, ownTurn = true)
            assertTrue(fixture.manager.activeNotifications.none { it.tag == fixture.nativeTag && it.id == 3 })
        }
    }

    @Test fun canonicalPromptFoldsWhenPhoneTurnIsProvenAfterThePromptArrives() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val session = "synthetic-chat"
            val expires = System.currentTimeMillis() / 1000 + 120
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires)
            val prompt = "canonical-${fixture.event}"
            fixture.rememberActivity(prompt)
            val promptRoute = json("kind" to "approval", "session_id" to session, "request_id" to "synthetic-request", "preview" to json("complete" to true, "title" to "Approval needed", "body" to "Synthetic action"),
                "actions" to JSONArray().put(json("value" to "deny", "label" to "Deny")))
            presentNativeActivity(app, fixture.source, fixture.event + "-prompt", prompt, "approval", expires, promptRoute, messageText = true)
            fun posted() = fixture.manager.activeNotifications.filter { it.id == 3 && it.notification.extras.getString("native_source") == fixture.source }
            fixture.await { posted().singleOrNull()?.tag == activityTag(fixture.source, prompt) }
            val initial = posted().single().notification
            assertFalse(initial.isQuiet)
            assertTrue(initial.extras.getBoolean("native_prompt_alerted"))
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires, json("session_id" to session), ownTurn = true)
            fixture.await { posted().singleOrNull()?.tag == fixture.nativeTag }
            val joined = posted().single().notification
            assertEquals(prompt, joined.extras.getString("native_prompt_activity"))
            assertEquals("Deny", joined.actions.single().title.toString())
            assertTrue(joined.isQuiet)
            assertTrue(joined.extras.getBoolean("native_prompt_alerted"))
            assertEquals(initial.extras.getLong("native_prompt_deadline"), joined.extras.getLong("native_prompt_deadline"))
            presentNativeActivity(app, fixture.source, fixture.event + "-prompt", prompt, "activity_end", expires)
            fixture.await {
                val active = fixture.manager.activeNotifications.filter { it.tag == fixture.nativeTag && it.id == 3 }
                active.size == 1 && active.single().notification.actions.isNullOrEmpty()
            }
        }
    }

    /** The push posts a request without its chat; the read names the chat, and the one request must not stand and ring twice. */
    @Test fun aRequestPostedBeforeItsChatIsKnownMovesIntoTheWorkingNoticeOnceAndQuietly() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val expires = System.currentTimeMillis() / 1000 + 120
            fun posted() = fixture.manager.activeNotifications.filter { it.id == 3 && it.notification.extras.getString("native_source") == fixture.source }
            fun ringsAgain(prompt: String) = posted().single { it.notification.extras.getString("native_prompt_activity") == prompt }.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0
            fun route(chat: String) = json("kind" to "approval", "session_id" to chat, "request_id" to "synthetic-request",
                "preview" to json("complete" to true, "title" to "Approval needed", "body" to "Synthetic action"), "actions" to JSONArray().put(json("value" to "deny", "label" to "Deny")))
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires, json("session_id" to "synthetic-chat"), ownTurn = true)
            fixture.await { fixture.notice() != null }
            val prompt = "canonical-${fixture.event}"
            fixture.rememberActivity(prompt)
            presentNativeActivity(app, fixture.source, prompt, prompt, "approval", expires)
            fixture.await { posted().size == 2 }
            Thread.sleep(600)
            presentNativeActivity(app, fixture.source, prompt, prompt, "approval", expires, route("synthetic-chat"), messageText = true)
            fixture.await { posted().size == 1 && fixture.notice()?.extras?.getString("native_prompt_activity") == prompt }
            assertEquals("Deny", fixture.notice()!!.actions.single().title.toString())
            assertFalse("the card without its detail rang already", ringsAgain(prompt))
            spaceSyntheticNotifications()
            val next = "next-${fixture.event}"
            fixture.rememberActivity(next)
            presentNativeActivity(app, fixture.source, prompt, prompt, "activity_end", expires)
            fixture.await { fixture.notice()?.extras?.getString("native_prompt_activity").isNullOrBlank() }
            presentNativeActivity(app, fixture.source, next, next, "approval", expires, route("synthetic-chat"), messageText = true)
            fixture.await { fixture.notice()?.extras?.getString("native_prompt_activity") == next }
            assertTrue("a new request on the same notice rings", ringsAgain(next))
        }
    }

    /**
     * 270, audit 22 Dec 2026: the owner's own task is running, a request joins its Working notice, and then the lock falls due.
     * The joined notice keeps no private word and offers only Review, whichever of the two arrived first.
     */
    @Test fun aRequestJoinedToWorkingGoesPublicWhenTheLockFallsDueInBothOrders() {
        val choice = LockLeaveStore.choice(app)
        val leave = LockLeaveStore.read(app)
        val public = serviceText(app, "Open Beacon to review.")
        try {
            for (workingFirst in listOf(true, false)) BackgroundActivityFixture(app).use { fixture ->
                LockLeaveStore.writeChoice(app, "off")
                app.calls.uiVisible = false
                val session = "synthetic-chat"
                val expires = System.currentTimeMillis() / 1000 + 120
                val prompt = fixture.activity + "-prompt"
                fixture.rememberActivity(prompt)
                fun posted() = fixture.manager.activeNotifications.filter { it.id == 3 && it.notification.extras.getString("native_source") == fixture.source }
                fun text() = posted().singleOrNull()?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                val steps = listOf(
                    { presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires, json("session_id" to session), ownTurn = true) },
                    { presentNativeActivity(app, fixture.source, fixture.event + "-prompt", prompt, "approval", expires, json("kind" to "approval", "session_id" to session,
                        "request_id" to "synthetic-request", "preview" to json("complete" to true, "title" to "Approval needed", "body" to "Synthetic action"),
                        "actions" to JSONArray().put(json("value" to "once", "label" to "Allow once")).put(json("value" to "deny", "label" to "Deny"))), messageText = true) },
                )
                for (step in if (workingFirst) steps else steps.reversed()) {
                    step()
                    fixture.await { posted().isNotEmpty() }
                    Thread.sleep(600)
                }
                fixture.await { posted().singleOrNull()?.tag == fixture.nativeTag && text() == "Synthetic action" }
                LockLeaveStore.writeChoice(app, "1m")
                LockLeaveStore.write(app, LockLeave(android.os.SystemClock.elapsedRealtime() - 61_000, bootCount(app)))
                LockDueNotices.due(app)
                val until = android.os.SystemClock.elapsedRealtime() + 5_000
                while (text() != public && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(50)
                assertEquals("Working first=$workingFirst: the joined notice keeps no private word", public, text())
                assertEquals("Working first=$workingFirst: only Review is offered", listOf(serviceText(app, "Review", "Review notification action")),
                    posted().single().notification.actions.map { it.title.toString() })
            }
        } finally {
            LockLeaveStore.writeChoice(app, choice)
            leave?.let { LockLeaveStore.write(app, it) }
        }
    }

    @Test fun uncertainAndStoppedEndingsNeverSayDone() {
        listOf("unknown" to "Ended", "stopped" to "Stopped").forEach { (outcome, label) ->
            BackgroundActivityFixture(app).use { fixture ->
                app.calls.uiVisible = false
                presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", System.currentTimeMillis() / 1000 + 120, ownTurn = true)
                presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "activity_end", System.currentTimeMillis() / 1000 + 120, outcome = outcome)
                fixture.await { fixture.manager.activeNotifications.any { it.tag == fixture.nativeTag && it.id == 3 && it.notification.extras.getString("native_kind") == "ended" } }
                val title = fixture.manager.activeNotifications.single { it.tag == fixture.nativeTag && it.id == 3 }.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
                assertTrue(title.startsWith(label))
                assertFalse(title.startsWith("Done"))
            }
        }
    }

    @Test fun repliesFailuresResultsAndActionRequiredCardsRemainAvailableAndSettleNormally() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = true
            listOf("completion", "failure", "task_result").forEach { kind ->
                val id = "$kind-${fixture.event}"
                DeliveryLog.recordArrival(app, "completion", "synthetic-prior-alert", 0L)
                val sentAt = System.currentTimeMillis()
                assertNotNull(receivePush(app, fixture.data(kind, id).minus("activity_ref"), null, deferPreview = true))
                assertTrue("$kind remains a real alert arrival", DeliveryLog.lastAlertAt(app) >= sentAt)
                assertTrue(arrivalConfirmed(DeliveryLog.lastAlertAt(app), System.currentTimeMillis()))
                fixture.await { fixture.card(id) != null }
                val posted = checkNotNull(fixture.card(id))
                assertNotNull(posted.contentIntent)
                assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
            }
            app.calls.uiVisible = false
            val backgroundReply = "background-${fixture.event}"
            assertNotNull(receivePush(app, fixture.data("completion", backgroundReply).minus("activity_ref"), null, deferPreview = true))
            fixture.await { fixture.card(backgroundReply) != null }
            assertTrue(silentPushNotification("completion", true))
            assertFalse(silentPushNotification("completion", false))
            listOf("approval", "clarify", "incoming_call").forEach { assertFalse(silentPushNotification(it, false)) }
            listOf("approval", "clarify").forEach { kind ->
                DeliveryLog.recordArrival(app, "completion", "synthetic-prior-alert", 0L)
                val sentAt = System.currentTimeMillis()
                val id = "$kind-${fixture.event}"
                assertNotNull(receivePush(app, fixture.data(kind, id).plus("activity_ref" to "${fixture.activity}-$kind"), null, deferPreview = true))
                assertTrue("$kind still records an action-required arrival", DeliveryLog.lastAlertAt(app) >= sentAt)
                fixture.await { fixture.manager.activeNotifications.any { it.id == 3 && it.notification.extras.getString("native_source") == fixture.source } }
            }
            val route = json("kind" to "approval", "request_id" to "qa-approval", "preview" to json("complete" to true, "title" to "Synthetic approval", "body" to "Review synthetic action"),
                "actions" to JSONArray().put(json("value" to "deny", "label" to "Deny")))
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "approval", System.currentTimeMillis() / 1000 + 120, route, messageText = true)
            fixture.await { fixture.manager.activeNotifications.any { it.tag == fixture.nativeTag && it.id == 3 } }
            val approval = fixture.manager.activeNotifications.single { it.tag == fixture.nativeTag && it.id == 3 }.notification
            assertTrue(approval.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(listOf("Deny"), approval.actions.map { it.title.toString() })
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "activity_end", System.currentTimeMillis() / 1000 + 120)
            fixture.await { fixture.manager.activeNotifications.none { it.tag == fixture.nativeTag && it.id == 3 } }
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "approval", System.currentTimeMillis() / 1000 + 120, route, messageText = true)
            assertTrue("Settled actions cannot be resurrected", fixture.manager.activeNotifications.none { it.tag == fixture.nativeTag && it.id == 3 })
        }
    }

    // R3-F4: a thread post that lands while Beacon is open comes quietly, and stays quiet when Hermes' words replace the typed text: androidx's
    // copy of a notification keeps its group but not its quiet alert behavior, so the update used to peek over the chat being read.
    @Test fun aQuietAlertStaysQuietWhenItsWordsArrive() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = true
            // Quiet because Beacon is open, not because earlier alerts of this run made a burst (a burst stays quiet whatever it is).
            Thread.sleep(BURST_WINDOW_MILLIS + 200)
            val id = "quiet-${fixture.event}"
            assertNotNull(receivePush(app, fixture.data("task_result", id).minus("activity_ref"), null, deferPreview = true))
            fixture.await { fixture.card(id) != null }
            val posted = checkNotNull(fixture.card(id))
            assertFalse(posted.extras.getBoolean(QUIET_ALERT_EXTRA))
            assertTrue(posted.isQuiet)
            // 44: Android 16 copies this mark to its own group once every notice carries it, and then rings that group by itself.
            if (android.os.Build.VERSION.SDK_INT >= 36) assertNotEquals(Notification.GROUP_ALERT_SUMMARY, posted.groupAlertBehavior)
            assertFalse("androidx's copy alone", NotificationCompat.Builder(app, posted).build().isQuiet)
            assertTrue(previewUpdate(app, posted, "Synthetic thread", "Synthetic post").build().isQuiet)
            // Root's exception: an important alert's words arrive loud even while Beacon is open.
            assertFalse(previewUpdate(app, posted, "Important from Mail", "Synthetic alert", important = true).build().isQuiet)
        }
    }

    @Test fun syntheticDeliveryLogPreferencesAreRestoredAfterTheFixtureCloses() {
        val prefs = DeliveryLog.accountPreferences(app)
        val previous = prefs.all.toMap()
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = true
            val id = "test-${fixture.event}"
            assertNotNull(receivePush(app, fixture.data("test", id).minus("activity_ref"), null, deferPreview = true))
            fixture.await { fixture.card(id) != null }
            assertNotNull(DeliveryLog.testArrivedAt(app, id))
            DeliveryLog.markHeard(app, System.currentTimeMillis())
            DeliveryLog.recordDropped(app, System.currentTimeMillis() - 1)
        }
        assertEquals("The fixture must leave no synthetic delivery state", previous, prefs.all)
    }
    @Test fun nonPhoneTurnsPostNoWorkingOrEndedNotice() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val expires = System.currentTimeMillis() / 1000 + 120
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires)
            assertTrue(fixture.manager.activeNotifications.none { it.tag == fixture.nativeTag && it.id == 3 })
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "activity_end", expires, outcome = "done")
            assertTrue(fixture.manager.activeNotifications.none { it.tag == fixture.nativeTag && it.id == 3 })
        }
    }

    @Test fun anUnknownEndKeepsItsStartAndGoesOnceTheReplyIsKnownDone() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val expires = System.currentTimeMillis() / 1000 + 120
            val start = (System.currentTimeMillis() / 1000 - 120) * 1000
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires, ownTurn = true, createdAt = start)
            fixture.await { fixture.manager.activeNotifications.any { it.tag == fixture.nativeTag && it.id == 3 } }
            fun currentOrNull() = fixture.manager.activeNotifications.firstOrNull { it.tag == fixture.nativeTag && it.id == 3 }?.notification
            fun title() = currentOrNull()?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            assertNull(receivePush(app, fixture.data("activity_end").plus("outcome" to "unknown"), null, deferPreview = true))
            fixture.await { currentOrNull()?.extras?.getString("native_kind") == "ended" }
            val ended = currentOrNull()
            assertTrue("title=${title()} when=${ended?.`when`} start=$start", title().contains("Ended") && title().contains("2 min"))
            assertEquals(1, fixture.manager.activeNotifications.count { it.tag == fixture.nativeTag && it.id == 3 })
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "activity_end", expires, outcome = "done")
            fixture.await { currentOrNull() == null }
        }
    }

    @Test fun keepConnectedEndCarriesItsOutcomeTimeAndSkipsTheSecondRead() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val now = System.currentTimeMillis()
            val start = now - 300_000
            val ended = now - 120_000
            val expires = now / 1000 + 120
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires, ownTurn = true, createdAt = start)
            fixture.await { fixture.manager.activeNotifications.any { it.tag == fixture.nativeTag && it.id == 3 } }
            val event = json("source_ref" to fixture.source, "event_id" to "keep-end-${fixture.event}",
                "conversation_ref" to fixture.conversationRef, "kind" to "activity_end", "activity_ref" to fixture.activity,
                "expires_at" to expires, "created" to (ended / 1000).toDouble(), "outcome" to "stopped")
            val data = keepConnectedPushData(event)
            assertEquals("stopped", data["outcome"])
            assertNull("an ending push with its outcome asks for no second read", receivePush(app, data, null, deferPreview = true))
            fixture.await {
                fixture.manager.activeNotifications.any { it.tag == fixture.nativeTag && it.id == 3 && it.notification.extras.getString("native_kind") == "ended" }
            }
            val title = fixture.manager.activeNotifications.single { it.tag == fixture.nativeTag && it.id == 3 }
                .notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
            assertTrue("the push's end time gives two minutes, not the five minutes since start: $title", title.startsWith("Stopped") && title.contains("2 min"))
        }
    }

    @Test fun endingWhileBeaconIsVisibleClearsTheNoticeWithoutPostingDone() {
        BackgroundActivityFixture(app).use { fixture ->
            app.calls.uiVisible = false
            val expires = System.currentTimeMillis() / 1000 + 120
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "working", expires, ownTurn = true)
            fixture.await { fixture.manager.activeNotifications.any { it.tag == fixture.nativeTag && it.id == 3 } }
            app.calls.uiVisible = true
            presentNativeActivity(app, fixture.source, fixture.event, fixture.activity, "activity_end", expires, outcome = "done")
            fixture.await { fixture.manager.activeNotifications.none { it.tag == fixture.nativeTag && it.id == 3 } }
        }
    }

}
