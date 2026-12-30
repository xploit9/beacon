package dev.hermes.android

import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Draft
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.util.UUID

/**
 * 210 (UX-IDEAS-R2) on the demo device: the owner sends while the phone cannot reach Hermes, leaves Beacon at once, and the phone's own job sends the
 * row once. Hermes' transcript is the judge: exactly one user row carries the words, and nothing opens the chat while the job works, so the row cannot
 * have come from an open chat's own drain. Coming back shows it once and leaves nothing waiting in the box.
 *
 * The job itself ([OutboxJob]) is Android's to run: the test only makes the box wait and gives the network back, and the row that appears in Hermes is
 * the job's own start under the row's submission id. Nothing here sends the row from the test's process.
 */
class OutboxLeaveDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val compose = createReturnableComposeRule(BeaconActivity::class.java)

    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    private fun emit(line: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("outbox_leave", line) })

    private fun shell(command: String): String =
        automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun flat(text: String) = text.replace(Regex("\\s+"), " ").trim()

    private val prompt = "Synthetic outbox sample " + UUID.randomUUID().toString().take(8) + ": reply only with OK."

    private suspend fun await(phase: String, timeoutMs: Long = 60_000, predicate: suspend () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!predicate()) delay(100) }
        } catch (failure: TimeoutCancellationException) {
            throw AssertionError("Outbox leave probe timed out at $phase", failure)
        }
    }

    private fun resumed() = compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun hermes(): BeaconClient = BeaconClient(checkNotNull(runBlocking { app.auth.read(signIn.origin) }), app.auth, persistContext = false)

    private suspend fun sessionRows(client: BeaconClient, chat: String): List<JSONObject> {
        val response = client.get("/api/session", mapOf("session_id" to chat))
        return (response.optJSONObject("session") ?: response).rows("messages")
    }

    private suspend fun userRows(client: BeaconClient, chat: String, words: String = prompt): Int =
        sessionRows(client, chat).count { it.string("role") == "user" && flat(it.string("content", it.string("text"))) == flat(words) }

    /** On the link's way back a read can fail to connect before it answers anything: that is no answer, so the wait goes on and its own timeout decides. */
    private suspend fun userRowsWhenLinked(client: BeaconClient, chat: String, words: String = prompt): Int? =
        try { userRows(client, chat, words) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** Hermes' own word on the chat's turn: the resume answer's running claim, as the app's `recoveredNativeSession` reads it. */
    private suspend fun turnRunning(client: BeaconClient, chat: String): Boolean = runCatching {
        val binding = client.nativeSession(chat, omitMessages = true)
        val lease = client.nativeTurnLease(chat, binding.runtimeSessionId)
        client.nativeTurnRpc(lease, "session.resume", json("session_id" to binding.runtimeSessionId, "omit_messages" to true)).optBoolean("running")
    }.getOrDefault(true)

    /** The demo's answer to a synthetic prompt, long enough that the owner leaves while it still runs. */
    private val longPrompt = "Write a plain guide of about six hundred words on keeping a basil plant alive in a small flat with one north window. " +
        "Use five headed sections and full sentences, and do not call any tools."

    /** The saved box the job reads: the app's own draft for the chat, written while the owner was still in it. */
    private fun savedBox(scope: Scope): Draft? = runBlocking {
        app.cache.read(scope, "draft")?.let { raw -> Draft.decodeStored(raw) }
    }

    @Before fun wake() {
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard"); shell("svc power stayon true")
    }

    @Test(timeout = 600_000) fun aMessageLeftAtOnceGoesOnceByItself() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        if (vm.client == null) withContext(Dispatchers.Main.immediate) { vm.connect(signIn.origin) }.join()
        await("signed-in demo client", 90_000) {
            vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client?.scope?.origin == signIn.origin
        }
        // The app's own closed-outbox drain stands down while Beacon is away, so only the job can send the row.
        if (KeepConnectedService.isEnabled(app)) {
            withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(false) }
            await("Keep connected off", 30_000) { !KeepConnectedService.isEnabled(app) }
        }
        val client = checkNotNull(vm.client)
        val scope = client.scope.copy(session = "")
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) { vm.newChat(liveTestChatBody(client, "Outbox leave " + UUID.randomUUID().toString().take(8))) }.join()
        await("fixture chat", 120_000) { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady }
        val chat = vm.chat.value.sessionId
        val chatScope = scope.session(chat)
        val poll = hermes()
        try {
            shell("svc wifi disable"); shell("svc data disable"); Thread.sleep(700)
            val sentAt = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(prompt)); vm.send() }
            // The owner leaves at once: the box is what finishes the send, with nothing of this activity in front.
            shell("input keyevent KEYCODE_HOME")
            await("Beacon is away", 30_000) { !resumed() }
            emit("outbox leave away_ms=${SystemClock.elapsedRealtime() - sentAt} foreground=${resumed()}")
            // The row waits for a connection, which the job needs and the app's own drain would need too.
            await("the saved box holds the waiting row", 120_000) {
                savedBox(chatScope)?.queued.orEmpty().any { flat(it.text) == flat(prompt) && it.waitingForConnection() }
            }
            val waiting = savedBox(chatScope)!!.queued.first { flat(it.text) == flat(prompt) && it.waitingForConnection() }
            emit("outbox leave queued_ms=${SystemClock.elapsedRealtime() - sentAt} submission=${waiting.submissionId} state=${waiting.state} outcome=${waiting.outcome}")
            // Hermes is reachable again: Android runs the job, which posts this chat's next text-only row itself.
            val linkedAt = SystemClock.elapsedRealtime()
            shell("svc wifi enable"); shell("svc data enable")
            await("the job posts the row once", 300_000) { userRowsWhenLinked(poll, chat) == 1 }
            val postedAt = SystemClock.elapsedRealtime()
            val rows = userRows(poll, chat)
            emit("outbox leave rows=$rows posted_ms=${postedAt - linkedAt} total_ms=${postedAt - sentAt}")
            check(rows == 1) { "Hermes holds $rows user rows for the message, not one" }
            // Anything sent twice would show here: the row stays one while the job's budget runs out.
            Thread.sleep(8_000)
            check(userRows(poll, chat) == 1) { "Hermes holds more than one row for the message after the job's run" }
            emit("outbox leave settled=one user_rows=${userRows(poll, chat)}")
            // The owner comes back: the chat shows the one row, and the box holds nothing of it.
            shell("am start -n dev.hermes.android.debug/dev.hermes.android.BeaconActivity")
            await("Beacon is in front", 60_000) { resumed() }
            await("the chat shows the message once", 120_000) {
                vm.chat.value.sessionId == chat && vm.chat.value.messages.count { it.role == "user" && flat(it.text) == flat(prompt) } == 1
            }
            val shown = vm.chat.value.messages.count { it.role == "user" && flat(it.text) == flat(prompt) }
            // Root's 15 Dec follow-up: the composer paints the box the job wrote, not the waiting copy memory kept while Beacon was away.
            val waitingStill = vm.chat.value.queued.count { flat(it.text) == flat(prompt) && it.inBox() }
            val states = savedBox(chatScope)?.queued.orEmpty().filter { flat(it.text) == flat(prompt) }
                .joinToString("+") { it.state.ifBlank { "blank" } }.ifBlank { "none" }
            emit("outbox leave returning_rows=$shown box_waiting=$waitingStill box_states=$states user_rows=${userRows(poll, chat)}")
            check(shown == 1) { "the returned chat shows the message $shown times, not once" }
            check(waitingStill == 0) { "the returned composer still paints the sent row as waiting ($waitingStill)" }
            // The app's own drain has the box and the link now: it gets its chance to send it again before the record says it did not.
            Thread.sleep(15_000)
            val kept = userRows(poll, chat)
            val boxKept = vm.chat.value.queued.count { flat(it.text) == flat(prompt) && it.waitingForConnection() }
            emit("outbox leave kept=one user_rows=$kept box_waiting=$boxKept shown=$shown")
            check(kept == 1) { "the returned app sent the message again: Hermes holds $kept rows" }
            check(vm.chat.value.messages.count { it.role == "user" && flat(it.text) == flat(prompt) } == 1) {
                "the returned chat shows the message twice"
            }
        } finally {
            runCatching { shell("svc wifi enable"); shell("svc data enable") }
            poll.closeNative()
            runCatching { withContext(Dispatchers.Main.immediate) { vm.conversationAction(chat, "/api/session/delete", done = "Deleted") }.join() }
        }
    }

    /**
     * 210 (REVIEW-LIVE-CHAT-S2 2, 4) on the demo device: a message queued behind a turn that still runs, with the owner leaving at once, goes once by
     * the phone's own job after that turn ends. Nothing of this app is in front while it waits and Keep connected is off, so the app's own drain cannot
     * be the sender: the job is. Hermes is the judge — one row for the queued words, one for the turn's own prompt — before and after the return.
     */
    @Test(timeout = 900_000) fun aRowQueuedBehindATurnGoesOnceAfterItEnds() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        if (vm.client == null) withContext(Dispatchers.Main.immediate) { vm.connect(signIn.origin) }.join()
        await("signed-in demo client", 90_000) {
            vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client?.scope?.origin == signIn.origin
        }
        // With Keep connected off the frozen app cannot drain; the phone's own job is the only writer left.
        if (KeepConnectedService.isEnabled(app)) {
            withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(false) }
            await("Keep connected off", 30_000) { !KeepConnectedService.isEnabled(app) }
        }
        val client = checkNotNull(vm.client)
        val scope = client.scope.copy(session = "")
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) { vm.newChat(liveTestChatBody(client, "Outbox behind " + UUID.randomUUID().toString().take(8))) }.join()
        await("fixture chat", 120_000) { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady }
        val chat = vm.chat.value.sessionId
        val chatScope = scope.session(chat)
        val poll = hermes()
        try {
            // A turn runs in this chat with the link up, so what is queued next waits behind it.
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(longPrompt)); vm.send() }
            await("the turn runs", 120_000) { vm.chat.value.sessionId == chat && vm.chat.value.replyRunning() }
            emit("outbox behind turn_running=true")
            val queuedAt = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(prompt)); vm.queue() }.join()
            await("the row is saved in the chat's box", 120_000) {
                savedBox(chatScope)?.queued.orEmpty().any { flat(it.text) == flat(prompt) }
            }
            val waiting = savedBox(chatScope)!!.queued.first { flat(it.text) == flat(prompt) }
            emit("outbox behind queued_ms=${SystemClock.elapsedRealtime() - queuedAt} submission=${waiting.submissionId} " +
                "state=${waiting.state} outcome=${waiting.outcome} turn_running=${vm.chat.value.replyRunning()}")
            // The owner leaves at once, while the turn still runs.
            shell("input keyevent KEYCODE_HOME")
            await("Beacon is away", 30_000) { !resumed() }
            emit("outbox behind away_ms=${SystemClock.elapsedRealtime() - queuedAt} foreground=${resumed()}")
            // The turn ends with nothing of this app in front.
            await("the turn ends while away", 300_000) { userRowsWhenLinked(poll, chat, longPrompt) == 1 && !turnRunning(poll, chat) }
            val endedAt = SystemClock.elapsedRealtime()
            emit("outbox behind turn_ended_ms=${endedAt - queuedAt} turn_user_rows=${userRows(poll, chat, longPrompt)}")
            // The job posts the queued row once, after that turn ended.
            await("the job posts the row once", 420_000) { userRowsWhenLinked(poll, chat, prompt) == 1 }
            val postedAt = SystemClock.elapsedRealtime()
            emit("outbox behind rows=${userRows(poll, chat, prompt)} posted_ms=${postedAt - endedAt} total_ms=${postedAt - queuedAt} " +
                "turn_user_rows=${userRows(poll, chat, longPrompt)}")
            check(userRows(poll, chat, prompt) == 1) { "Hermes holds ${userRows(poll, chat, prompt)} rows for the queued message, not one" }
            // Anything sent twice would show here: the row stays one while the job's budget runs out.
            Thread.sleep(8_000)
            check(userRows(poll, chat, prompt) == 1) { "Hermes holds more than one row for the queued message after the job's run" }
            emit("outbox behind settled=one user_rows=${userRows(poll, chat, prompt)}")
            // The owner comes back: the chat shows both messages once, and the box holds nothing of them.
            shell("am start -n dev.hermes.android.debug/dev.hermes.android.BeaconActivity")
            await("Beacon is in front", 60_000) { resumed() }
            await("the chat shows both messages once", 120_000) {
                vm.chat.value.sessionId == chat && vm.chat.value.messages.count { it.role == "user" && flat(it.text) == flat(prompt) } == 1 &&
                    vm.chat.value.messages.count { it.role == "user" && flat(it.text) == flat(longPrompt) } == 1
            }
            val asked = vm.chat.value.messages.count { it.role == "user" && flat(it.text) == flat(longPrompt) }
            val queued = vm.chat.value.messages.count { it.role == "user" && flat(it.text) == flat(prompt) }
            val waitingStill = vm.chat.value.queued.count { flat(it.text) == flat(prompt) && it.inBox() }
            val states = savedBox(chatScope)?.queued.orEmpty().map { it.state.ifBlank { "blank" } }.ifEmpty { listOf("none") }.joinToString("+")
            emit("outbox behind returning_rows=${asked + queued} first=$asked second=$queued box_waiting=$waitingStill box_states=$states " +
                "user_rows=${userRows(poll, chat, prompt)}")
            check(asked == 1 && queued == 1) { "the returned chat shows $asked and $queued rows, not one of each" }
            check(waitingStill == 0) { "the returned composer still paints the sent row as waiting ($waitingStill)" }
            check(userRows(poll, chat, prompt) == 1) { "the returned app sent the queued message again" }
            // The app's own drain has the box and the link now: it gets its chance to send it again before the record says it did not.
            Thread.sleep(15_000)
            val kept = userRows(poll, chat, prompt)
            emit("outbox behind kept=one second=$kept user_rows=$kept shown=$queued")
            check(kept == 1) { "the returned app sent the queued message again: Hermes holds $kept rows" }
            check(vm.chat.value.messages.count { it.role == "user" && flat(it.text) == flat(prompt) } == 1) {
                "the returned chat shows the queued message twice"
            }
        } finally {
            poll.closeNative()
            runCatching { withContext(Dispatchers.Main.immediate) { vm.conversationAction(chat, "/api/session/delete", done = "Deleted") }.join() }
        }
    }
}
