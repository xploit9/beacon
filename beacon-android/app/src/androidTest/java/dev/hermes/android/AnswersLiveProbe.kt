package dev.hermes.android

import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Runs inside CardsLiveTest's isolated login and cleanup. Record only method names, event types,
 * timings and this test's own session id. Observe the app's sockets so a second viewer cannot
 * accidentally keep a request answerable while testing a reconnect. */
internal class AnswersLiveProbe(
    private val compose: AndroidComposeTestRule<ActivityScenarioRule<BeaconActivity>, BeaconActivity>,
    private var vm: BeaconViewModel,
) {
    val currentModel get() = vm
    private var noticeActivity: BeaconActivity? = null
    private var noticeLaunch: Pair<BeaconActivity, android.content.Intent>? = null
    suspend fun closeNoticeActivity() {
        // ActivityScenario rejects lifecycle events after onNewIntent changes the launch URI.
        noticeLaunch?.let { (activity, launch) -> withContext(Dispatchers.Main.immediate) { activity.intent = launch } }
        noticeLaunch = null
        val activity = noticeActivity ?: return
        withContext(Dispatchers.Main.immediate) { if (!activity.isFinishing && !activity.isDestroyed) activity.finish() }
        withTimeoutOrNull(8_000) { while (!activity.isDestroyed) delay(50) }
        noticeActivity = null
    }
    private val serial = AtomicInteger()
    private val sendProbe = InstrumentationRegistry.getArguments().getString("beaconAnswerCase")
        ?.takeIf { it.startsWith("send-") }?.let { SendCertaintyDeviceProbe(it, compose, ::record) }
    private val events = CopyOnWriteArrayList<Pair<String, Long>>()
    @Volatile private var session = ""
    @Volatile var expectedTitle = ""
    @Volatile var createdSession = ""
        private set
    @Volatile private var tap = 0L
    @Volatile private var stream: WebSocket? = null
    private val calls = setOf("client.capabilities", "session.attach", "session.resume", "session.events.since", "clarify.respond", "approval.respond")

    fun record(line: String) {
        android.util.Log.i("Answers129", line)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("answers129", line) })
    }

    fun observeSockets(app: BeaconApplication) {
        vm.profileSwitchClientFactoryForTest = { auth ->
            lateinit var client: BeaconClient
            val factory = object : WebSocket.Factory {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val link = serial.incrementAndGet()
                    val pending = ConcurrentHashMap<String, String>()
                    var namedCreate: String? = null
                    var wrapper: WebSocket? = null
                    val lock = Any()
                    fun wrap(ws: WebSocket): WebSocket = synchronized(lock) {
                        wrapper ?: object : WebSocket by ws {
                            override fun send(text: String): Boolean {
                                val frame = runCatching { JSONObject(text) }.getOrNull()
                                val method = frame?.string("method").orEmpty()
                                if (frame != null && sendProbe?.outgoing(ws, frame) == false) return true
                                if (method == "session.create" && expectedTitle.isNotBlank() && frame?.optJSONObject("params")?.string("title") == expectedTitle) {
                                    namedCreate = frame.string("id")
                                    record("named_create sent link=$link")
                                }
                                if (tap > 0 && method in calls) {
                                    pending[frame!!.string("id")] = method
                                    record("rpc send link=$link method=$method dt=${elapsedRealtime() - tap}")
                                }
                                if (method == "session.events.since" && session.isNotBlank() && frame?.optJSONObject("params")?.string("session_id") == session) stream = this
                                return ws.send(text)
                            }
                        }.also { wrapper = it }
                    }
                    val bridge = object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen(wrap(webSocket), response)
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = runCatching { JSONObject(text) }.getOrNull()
                            if (frame != null && sendProbe?.incoming(webSocket, frame) == false) return
                            if (namedCreate != null && frame?.string("id") == namedCreate) {
                                val response = frame?.optJSONObject("result")
                                createdSession = response?.string("stored_session_id", response.string("session_id")).orEmpty()
                                record("named_create reply receivedId=${createdSession.isNotBlank()} error=${frame?.has("error")}")
                                namedCreate = null
                            }
                            val params = frame?.optJSONObject("params")
                            val event = params?.string("type").orEmpty()
                            val now = elapsedRealtime()
                            if (session.isNotBlank() && params?.string("session_id") == session && event in setOf("approval.settled", "clarify.settled", "tool.complete", "message.delta", "message.complete", "clarify.request")) {
                                if (events.none { it.first == event }) {
                                    events += event to now
                                    if (tap > 0) record("event link=$link type=$event dt=${now - tap}")
                                }
                            }
                            frame?.let { pending.remove(it.string("id")) }?.let { method ->
                                record("rpc reply link=$link method=$method error=${frame.has("error")} dt=${now - tap}")
                            }
                            listener.onMessage(wrap(webSocket), text)
                        }
                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.onMessage(wrap(webSocket), bytes)
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = listener.onClosing(wrap(webSocket), code, reason)
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(wrap(webSocket), code, reason)
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = listener.onFailure(wrap(webSocket), t, response)
                    }
                    return wrap(client.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(30, TimeUnit.SECONDS).build().newWebSocket(request, bridge))
                }
            }
            client = BeaconClient(auth, app.auth, socketFactory = factory, persistContext = false, configureHttp = {})
            client
        }
    }

    suspend fun run(case: String, scope: Scope) {
        session = scope.session
        sendProbe?.let { probe ->
            return probe.run(vm, scope) {
                val shown = vm.chat.value
                val saved = shown.messages.lastOrNull { it.role == "user" && it.text == "Reply only with SYNTHETIC BETA." }
                val later = saved?.let { row -> shown.messages.dropWhile { it.id != row.id }.drop(1).firstOrNull { it.role == "assistant" } }
                val bubble = compose.onNodeWithTag("unconfirmed-bubble")
                val visible = bubble.isDisplayed()
                fun top(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.top
                val localTop = top("unconfirmed-bubble")
                val replyTop = later?.let { top("message-row:${it.id}") }
                val savedTop = saved?.let { top("message-row:${it.id}") }
                record("send_ui local=$visible saved=${savedTop != null} later=${replyTop != null} localBelowReply=${localTop != null && replyTop != null && localTop > replyTop}")
                if (visible) {
                    bubble.performTouchInput { longClick() }
                    val check = compose.onAllNodesWithText("Check if it arrived").fetchSemanticsNodes().isNotEmpty()
                    val remove = compose.onAllNodesWithText("Remove this copy").fetchSemanticsNodes().isNotEmpty()
                    record("send_menu visible=true check=$check remove=$remove")
                    androidx.test.espresso.Espresso.pressBack()
                } else record("send_menu visible=false")
            }
        }
        if (case == "transcript") return transcript(scope)
        val question = when (case) {
            "option", "background", "reconnect", "double", "notice", "profile" -> "Use the clarify tool now to ask exactly one question: 'Which color?' with choices 'Amber' and 'Blue'. After my choice, say only the color. Use no other tool."
            "text" -> "Use the clarify tool now to ask exactly one free-text question: 'Which name?' with no choices. After my answer say only the name. Use no other tool."
            "batch" -> "Use the clarify tool once with exactly two questions in the same questions array: 'Which color?' with choices 'Amber' and 'Blue', and 'Which size?' with choices 'Small' and 'Large'. After my answers repeat them. Use no other tool."
            "approval" -> "Use write_file once to write synthetic to beacon-answers-qa-${java.util.UUID.randomUUID()}/AGENTS.md. If denied, stop and say denied. Use no other tool."
            else -> error("Unknown answer case")
        }
        record("case=$case session=$session")
        withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(question)); vm.send() }.join()
        fun prompt() = vm.chat.value.let { if (case == "approval") it.approval else it.clarification }
        suspend fun await(ms: Long, ready: () -> Boolean) = withTimeout(ms) { while (!ready()) delay(20) }
        await(90_000) { prompt() != null }
        if (case == "profile") {
            val other = requireNotNull(InstrumentationRegistry.getArguments().getString("beaconAnswersOtherProfile"))
            require(other.matches(Regex("qa-[a-f0-9]{32}")) && other != scope.profile)
            val original = requireNotNull(prompt()).string("clarify_id")
            try {
                withContext(Dispatchers.Main.immediate) { vm.switchProfile(other) }.join()
                await(30_000) { vm.client?.scope?.profile == other && vm.chat.value.sessionId != scope.session }
            } finally {
                withContext(Dispatchers.Main.immediate) { vm.switchProfile(scope.profile) }.join()
                withContext(Dispatchers.Main.immediate) { vm.selectSession(scope.session) }
            }
            await(45_000) { vm.authenticatedScope() == scope && prompt()?.string("clarify_id") == original }
            record("case=profile reopenedOriginal=true")
        }
        if (case == "notice") openRealQuestionNotice(scope)
        if (case == "background") {
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            await(20_000) { prompt() != null }
        }
        val batch = prompt()!!.rows("questions")
        val steps = if (case == "batch" && batch.isEmpty()) 2 else 1
        record("case=$case batchRows=${batch.size} expectedCards=$steps")
        repeat(steps) { step ->
            val shown = requireNotNull(prompt())
            val idKey = if (case == "approval") "approval_id" else "clarify_id"
            val id = shown.string(idKey, shown.string("id"))
            require(id.isNotBlank())
            val fields = shown.rows("questions")
            val button = when {
                case == "approval" -> "Deny"
                fields.isNotEmpty() -> {
                    fields.forEachIndexed { index, field ->
                        val choice = field.optJSONArray("choices")?.strings()?.firstOrNull()
                        if (choice != null) compose.onNodeWithText(choice).performScrollTo().performClick()
                        else compose.onAllNodes(hasSetTextAction() and hasText("Your answer"))[index].performTextReplacement("Aster")
                    }
                    "Continue"
                }
                case == "text" -> {
                    compose.onNode(hasSetTextAction() and hasText("Your answer")).performTextReplacement("Aster")
                    "Continue"
                }
                else -> requireNotNull(shown.optJSONArray("choices")?.strings()?.firstOrNull())
            }
            if (case == "text" || fields.any { it.optJSONArray("choices")?.length() in listOf(null, 0) }) {
                compose.runOnIdle {
                    val activity = compose.activity
                    activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        .hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
                }
            }
            compose.onNodeWithText(button).performScrollTo()
            CardMoveProbe.waitToSettle(compose, button)
            val action = requireNotNull(compose.onNodeWithText(button).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            if (case == "reconnect") requireNotNull(stream) { "The test has not observed the chat stream" }.cancel()
            events.clear()
            compose.runOnUiThread {
                tap = elapsedRealtime()
                val previousTap = vm.chat.value.lastAnswerAt
                check(action())
                if (case == "double") action()
                record("case=$case step=$step admittedInTap=${vm.chat.value.lastAnswerAt != previousTap} cardClosedInTap=${prompt()?.string(idKey) != id}")
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("prompt-answer").fetchSemanticsNodes().isNotEmpty() ||
                    compose.onAllNodesWithText(button).fetchSemanticsNodes().isEmpty()
            }
            record("case=$case step=$step answeredMs=${elapsedRealtime() - tap}")
            await(40_000) { prompt()?.string(idKey, prompt()?.string("id").orEmpty()) != id }
            val stateMs = elapsedRealtime() - tap
            compose.waitUntil(10_000) { compose.onAllNodesWithText(button).fetchSemanticsNodes().isEmpty() }
            record("case=$case step=$step stateMs=$stateMs cardAbsentMs=${elapsedRealtime() - tap}")
            val resumed = if (step + 1 < steps) setOf("clarify.request") else setOf("tool.complete", "message.delta", "message.complete")
            if (case == "notice" && noticeActivity != null && events.none { it.first in resumed && it.second >= tap }) {
                // A notification can open a new activity with its own uninstrumented stream. Confirm this very question's settle
                // and following event in Hermes' replay; the recorded observation is an upper bound for this case.
                val reader = requireNotNull(vm.client).detached()
                try {
                    val binding = reader.nativeSession(scope.session)
                    val lease = reader.nativeTurnLease(scope.session, binding.runtimeSessionId)
                    withTimeout(35_000) {
                        while (true) {
                            val page = reader.nativeTurnRpc(lease, "session.events.since", json("session_id" to binding.runtimeSessionId, "last_seen" to 0))
                            val rows = page.rows("events")
                            val settled = rows.indexOfLast { it.string("type") == "clarify.settled" && it.optJSONObject("payload")?.string("prompt_id") == id }
                            val next = if (settled < 0) null else rows.drop(settled + 1).firstOrNull { it.string("type") in resumed }
                            if (next != null) {
                                events += next.string("type") to elapsedRealtime()
                                record("case=notice resumeObservedByReplay=true")
                                break
                            }
                            delay(150)
                        }
                    }
                } finally { reader.closeNative() }
            }
            await(60_000) { events.any { it.first in resumed && it.second >= tap } }
            val first = events.first { it.first in resumed && it.second >= tap }
            record("case=$case step=$step resumeType=${first.first} resumedMs=${first.second - tap}")
            tap = 0L
            if (step + 1 < steps) await(10_000) { prompt() != null }
        }
        await(45_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.lastOrNull()?.role == "assistant" }
    }

    private suspend fun openRealQuestionNotice(scope: Scope) {
        val app = compose.activity.application as BeaconApplication
        val lifecycle = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
        val originalActivity = compose.activity
        noticeLaunch = originalActivity to android.content.Intent(originalActivity.intent)
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        val original = requireNotNull(vm.chat.value.clarification).string("clarify_id")
        val reader = requireNotNull(vm.client).detached()
        try {
            withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(true); vm.tab("More") }
            val notice = withTimeout(25_000) {
                var found: JSONObject?
                do {
                    found = dev.hermes.android.push.keepConnectedEvents(reader, scope.profile, listOf(scope.profile), 0, 0).events.lastOrNull {
                        it.string("kind") == "clarify" && it.string("session_id") == scope.session && it.string("state") == "pending"
                    }
                    if (found == null) delay(600)
                } while (found == null)
                requireNotNull(found)
            }
            record("case=notice authenticatedPending=true")
            val source = notice.getString("source_ref")
            val event = notice.getString("event_id")
            val activity = notice.string("activity_ref")
            val tags = setOf("$source\u0000$event".digest(), "native:" + "$source\u0000$activity".digest())
            fun posted() = manager.activeNotifications.firstOrNull { it.tag in tags }?.notification
            val delivered = withTimeoutOrNull(8_000) { while (posted() == null) delay(100); true } == true
            if (!delivered) {
                check(app.push.bindKeepConnectedSource(scope.copy(session = ""), source))
                dev.hermes.android.push.receivePush(app, dev.hermes.android.push.keepConnectedPushData(notice), null)
                dev.hermes.android.push.refreshNotificationPreview(app, source, event, notice.getString("conversation_ref"), "clarify")
            }
            withTimeout(12_000) { while (posted() == null) delay(100) }
            val notification = requireNotNull(posted())
            record("case=notice posted=true deliveredByService=$delivered bound=${notice.string("request_id").isNotBlank()}")
            if (notice.string("request_id").isBlank()) check(notification.actions.orEmpty().all { it.remoteInputs.isNullOrEmpty() && it.actionIntent == notification.contentIntent })
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun shade(command: String) = automation.executeShellCommand("cmd statusbar $command").use {
                java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() }
            }
            val flags = automation.serviceInfo.flags
            val title = requireNotNull(notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)).toString()
            val body = requireNotNull(notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)).toString()
            val uniqueTitle = manager.activeNotifications.count { it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == title } == 1
            var tapped = false
            try {
                automation.serviceInfo = automation.serviceInfo.apply {
                    this.flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
                shade("expand-notifications")
                tapped = withTimeoutOrNull(8_000) {
                    while (true) {
                        val target = automation.windows.firstNotNullOfOrNull { window ->
                            window.root?.findAccessibilityNodeInfosByText(title)?.filter { it.text?.toString() == title }?.firstNotNullOfOrNull { label ->
                                generateSequence(label) { it.parent }.firstOrNull {
                                    it.isClickable && (uniqueTitle || it.findAccessibilityNodeInfosByText(body).isNotEmpty())
                                }
                            }
                        }
                        if (target?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) break
                        delay(100)
                    }
                    true
                } == true
            } finally {
                shade("collapse")
                automation.serviceInfo = automation.serviceInfo.apply { this.flags = flags }
            }
            if (!tapped) {
                // Android can collapse promoted or grouped rows beyond what SystemUI exposes to accessibility.
                val options = android.app.ActivityOptions.makeBasic()
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    options.setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                }
                notification.contentIntent.send(originalActivity, 0, null, null, null, null, options.toBundle())
            }
            record("case=notice tappedInShade=$tapped openedByContentIntent=true")
            var lastNavigation = ""
            withTimeout(55_000) {
                while (true) {
                    // Routing is a LaunchedEffect. The Compose rule only advances it when its frame clock runs.
                    repeat(4) { compose.mainClock.advanceTimeByFrame() }
                    val found = withContext(Dispatchers.Main.immediate) {
                        lifecycle.getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).filterIsInstance<BeaconActivity>().any { activity ->
                            if (activity !== originalActivity) noticeActivity = activity
                            val model = androidx.lifecycle.ViewModelProvider(activity)[BeaconViewModel::class.java]
                            val ready = model.ui.value.tab == "Chat" && model.authenticatedScope() == scope && model.chat.value.clarification?.string("clarify_id") == original
                            val navigation = "newActivity=${activity !== originalActivity} chatTab=${model.ui.value.tab == "Chat"} ownChat=${model.authenticatedScope() == scope} hasPrompt=${model.chat.value.clarification != null} matchingPrompt=${model.chat.value.clarification?.string("clarify_id") == original} hasError=${model.ui.value.error.isNotBlank()}"
                            if (lastNavigation != navigation) { record("case=notice $navigation"); lastNavigation = navigation }
                            if (ready) vm = model
                            ready
                        }
                    }
                    if (found) break
                    delay(80)
                }
            }
            record("case=notice originalChatAtPrompt=true newActivity=${noticeActivity != null}")
        } finally {
            reader.closeNative()
            withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(false) }
        }
    }

    suspend fun deleteQaChat(scope: Scope, title: String): Boolean {
        val owner = requireNotNull(vm.client)
        require(scope.copy(session = "") == owner.scope)
        suspend fun present(): Boolean {
            val reader = owner.detached()
            try {
                val row = reader.get("/api/session", mapOf("session_id" to scope.session))
                require(row.string("session_id") == scope.session && (row.string("title") == title || createdSession == scope.session))
                return true
            } catch (failure: dev.hermes.android.data.ApiFailure) {
                if (failure.status == 404) return false
                throw failure
            } finally { reader.closeNative() }
        }
        repeat(4) {
            if (!present()) return true
            withContext(Dispatchers.Main.immediate) { vm.conversationAction(scope.session, "/api/session/delete", done = "Deleted") }.join()
            if (!present()) return true
            delay(1200)
        }
        return !present()
    }

    private suspend fun transcript(scope: Scope) {
        val texts = listOf("  Reply only with OK.  \n\n\n**مرحبا** 🌱  ", "A second line  \n\tعربي / English 🛰️. Reply only with YES.")
        val defects = mutableListOf<String>()
        val settings = vm.data.value["profile-settings"]?.copy() ?: JSONObject()
        val owner = scope.copy(session = "")
        val priorPreferences = vm.app.cache.read(owner, "chat-preferences")
        val recorded = linkedMapOf<String, Long>()
        suspend fun await(ready: () -> Boolean) = withTimeout(80_000) { while (!ready()) delay(50) }
        fun same(phase: String, check: String, ok: Boolean) {
            record("phase=$phase check=$check passed=$ok")
            if (!ok) defects += "$phase $check"
        }
        fun inspect(phase: String, sent: Int) {
            val rows = vm.chat.value.messages.filter { it.role in setOf("assistant", "user") && it.text.isNotBlank() && it.displayKind.isBlank() }
            val users = rows.filter { it.role == "user" }
            same(phase, "usersOnce", users.size == sent && rows.map { it.id }.distinct().size == rows.size)
            users.take(sent).forEachIndexed { i, user ->
                same(phase, "persistedText$i", user.text == texts[i])
                same(phase, "userBeforeReply$i", rows.drop(rows.indexOf(user) + 1).takeWhile { it.role != "user" }.any { it.role == "assistant" })
                compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-row:${user.id}"))
                val inside = hasAnyAncestor(hasTestTag("message-bubble:${user.id}"))
                val exact = compose.onAllNodes(inside and hasText(texts[i]), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                if (!exact) {
                    val leaves = compose.onAllNodes(inside, useUnmergedTree = true).fetchSemanticsNodes()
                        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { value -> value.text } }
                    record("phase=$phase row=$i textLengths=${leaves.map(String::length)} settingsFormat=${vm.data.value["profile-settings"]?.opt("render_user_markdown")}")
                }
                same(phase, "bubbleText$i", exact)
            }
            for (row in rows) {
                val id = row.id
                same(phase, "clockKnown-$id", row.recordedAt > 0)
                val prior = recorded.putIfAbsent(id, row.recordedAt)
                same(phase, "stableClock-$id", prior == null || prior == row.recordedAt)
                if (row.recordedAt > 0) {
                    val expected = android.text.format.DateFormat.getTimeFormat(compose.activity).format(java.util.Date(row.recordedAt))
                    compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-row:$id"))
                    val spoken = compose.onAllNodesWithTag("message-heading:$id", useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
                        ?.config?.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    fun normalized(value: String) = value.replace('\u202f', ' ').replace('\u00a0', ' ')
                    same(phase, "deviceClock-$id", spoken.any { normalized(it).contains(normalized(expected)) })
                }
            }
        }
        val mainTitle = vm.chat.value.title
        var other: Scope? = null
        val otherTitle = "Beacon answers switch QA ${java.util.UUID.randomUUID()}"
        try {
            // Use the normal preference entry point so the lifecycle restore sees the same choice.
            withContext(Dispatchers.Main.immediate) { vm.nativePreferences(json("render_user_markdown" to false)) }.join()
            await { vm.data.value["profile-settings"]?.optBoolean("render_user_markdown", true) == false }
            record("case=transcript session=${scope.session}")
            for ((i, text) in texts.withIndex()) {
                withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(text)); vm.send() }.join()
                await {
                    val rows = vm.chat.value.messages
                    vm.chat.value.streamId.isBlank() && rows.count { it.role == "user" && it.displayKind.isBlank() } >= i + 1 &&
                        rows.lastOrNull { it.text.isNotBlank() }?.role == "assistant"
                }
                inspect("send$i", i + 1)
            }
            val oldRows = vm.chat.value.raw
            withContext(Dispatchers.Main.immediate) { vm.selectSession(scope.session, reopen = true) }
            await { vm.chat.value.raw !== oldRows && vm.chat.value.projectionReady && vm.chat.value.messages.size >= 4 }
            inspect("reload", texts.size)
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            await { vm.chat.value.sessionId == scope.session && vm.chat.value.projectionReady }
            inspect("foreground", texts.size)
            withContext(Dispatchers.Main.immediate) { vm.newChat(json("title" to otherTitle, "model" to "command-code/deepseek-deepseek-v4.1-flash", "model_provider" to "custom:opencodex")) }.join()
            await { vm.chat.value.title == otherTitle && vm.chat.value.projectionReady && vm.chat.value.sessionId != scope.session }
            other = requireNotNull(vm.authenticatedScope())
            record("case=switch session=${other.session}")
            same("switch", "noRowsFromFirstChat", vm.chat.value.messages.none { it.id in recorded })
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue("Synthetic switch check. Reply only with OK.")); vm.send() }.join()
            await { vm.chat.value.messages.any { it.role == "user" } }
            withContext(Dispatchers.Main.immediate) { vm.selectSession(scope.session) }
            await { vm.chat.value.sessionId == scope.session && vm.chat.value.title == mainTitle && vm.chat.value.projectionReady && vm.chat.value.messages.size >= 4 }
            inspect("switchBack", texts.size)
            val newest = vm.chat.value.messages.last { it.role == "assistant" && it.text.isNotBlank() && it.recordedAt > 0 }
            val clock = android.text.format.DateFormat.getTimeFormat(compose.activity).format(java.util.Date(newest.recordedAt))
            withContext(Dispatchers.Main.immediate) { vm.toggleSessions(true) }
            try {
                val row = hasTestTag("history-row:${scope.session}")
                compose.waitUntil(20_000) { compose.onAllNodes(row,useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                val label = compose.onAllNodes(hasAnyAncestor(row),useUnmergedTree = true).fetchSemanticsNodes().flatMap {
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { value -> value.text.replace('\u202f',' ').replace('\u00a0',' ') }
                }
                same("drawer","newestMessageClock",clock.replace('\u202f',' ').replace('\u00a0',' ') in label)
            } finally { withContext(Dispatchers.Main.immediate) { vm.toggleSessions(false) } }
        } finally {
            if (priorPreferences == null) vm.app.cache.delete(owner,"chat-preferences")
            else vm.app.cache.write(owner,"chat-preferences",priorPreferences,true)
            vm.storeData("profile-settings", settings)
            other?.let { qa ->
                val c = requireNotNull(vm.client).detached()
                try {
                    val identity = c.get("/api/session", mapOf("session_id" to qa.session))
                    require(identity.string("title") == otherTitle && identity.string("session_id") == qa.session)
                    withContext(Dispatchers.Main.immediate) { vm.selectSession(qa.session) }
                    await { vm.chat.value.sessionId == qa.session && vm.chat.value.projectionReady }
                    if (vm.chat.value.streamId.isNotBlank()) withContext(Dispatchers.Main.immediate) { vm.cancel() }.join()
                    await { vm.chat.value.streamId.isBlank() }
                    val gone = deleteQaChat(qa, otherTitle)
                    record("cleanup switch=${qa.session} gone=$gone")
                    check(gone) { "Owned secondary chat deletion could not be confirmed" }
                } finally {
                    c.closeNative()
                    withContext(Dispatchers.Main.immediate) { vm.selectSession(scope.session) }
                    await { vm.chat.value.sessionId == scope.session && vm.chat.value.projectionReady && vm.chat.value.title == mainTitle }
                }
            }
        }
        check(defects.isEmpty()) { defects.joinToString() }
    }
}
