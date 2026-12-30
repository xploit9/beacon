package dev.hermes.android

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import android.view.Choreographer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.*
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import java.io.File
import org.json.JSONObject

/** Records one cheap snapshot per drawn frame, so the tap's own frame can be checked without test idling. */
private class Fix21bFrameProbe(private val vm: BeaconViewModel) {
    data class Mark(val at: Long, val composerReady: Boolean, val sessionId: String, val opening: Boolean, val catalogBlank: Boolean, val model: String)
    val marks = java.util.concurrent.CopyOnWriteArrayList<Mark>()
    @Volatile private var recording = true
    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!recording) return
            marks += Mark(frameTimeNanos, vm.canComposeInitialChat(), vm.chat.value.sessionId, vm.ui.value.newChatOpening,
                vm.catalog.value.isBlank(), vm.chat.value.raw.string("model"))
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    init { Choreographer.getInstance().postFrameCallback(callback) }
    fun stop() { recording = false }
    fun firstAfter(at: Long): Mark? = marks.filter { it.at >= at }.minByOrNull { it.at }
}

private fun ms(nanos: Long) = Math.round(nanos / 1_000_000.0 * 10) / 10.0

private suspend fun CoroutineScope.fix21bDemoTimings(rule: AndroidComposeTestRule<ActivityScenarioRule<BeaconActivity>, BeaconActivity>, vm: BeaconViewModel, origin: String) {
        val ids = mutableListOf<String>()
        val requests = mutableListOf<org.json.JSONObject>()
        fun report(timing: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("fix21b_timing", timing) })
        report("link origin=$origin")
        try {
            // One unmeasured create leaves a real chat open, so every sample takes the same plain New chat path.
            val warmRequest = "fix21b-timing-warmup-" + java.util.UUID.randomUUID()
            val warmBody = json("title" to warmRequest, "request_id" to warmRequest)
            requests += warmBody
            withContext(Dispatchers.Main.immediate) { vm.newChat(warmBody) }.join()
            rule.waitUntil(90_000) { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            ids += vm.chat.value.sessionId
            repeat(10) { sample ->
                val request = "fix21b-timing-" + java.util.UUID.randomUUID()
                val body = json("title" to request, "request_id" to request)
                requests += body
                val previous = vm.chat.value.sessionId
                val words = "Reply OK. Timing sample ${sample + 1}."
                var tapped = 0L
                var sentAt: Long? = null
                var send: Job? = null
                var probe: Fix21bFrameProbe? = null
                var tapAt = 0L
                var publishedAt = 0L
                val opened = withContext(Dispatchers.Main.immediate) {
                    tapped = elapsedRealtime()
                    probe = Fix21bFrameProbe(vm)
                    tapAt = System.nanoTime()
                    vm.newChat(body).also {
                        publishedAt = System.nanoTime()
                        if (vm.ui.value.newChatOpening && vm.canComposeInitialChat()) {
                            vm.composer(TextFieldValue(words))
                            sentAt = elapsedRealtime()
                            send = vm.send()
                        }
                    }
                }
                val createReceipt = async(Dispatchers.Default) { opened.join(); elapsedRealtime() - tapped }
                // A build that never shows a composer during the create records frame_ready=false instead of stalling the whole sample.
                val ready = if (runCatching { rule.waitUntil(20_000) {
                        (vm.canComposeInitialChat() || vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady) &&
                            runCatching { rule.onNodeWithTag("message-input").assertIsEnabled() }.isSuccess
                    } }.isSuccess) elapsedRealtime() - tapped else null
                val mark = probe?.firstAfter(publishedAt)
                probe?.stop()
                val receipt = createReceipt.await()
                // A create that never settles is recorded, so one bad sample cannot hide the ones around it.
                val settled = runCatching { rule.waitUntil(60_000) {
                        vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening
                    } }.isSuccess
                report("new ${sample + 1} settled=$settled error=${vm.ui.value.newChatError.take(60)}")
                val id = vm.chat.value.sessionId
                ids += id
                val submit = sentAt?.takeIf { id.isNotBlank() && settled }?.let { at -> runCatching { withTimeout(45_000) { send?.join(); elapsedRealtime() - at } }.getOrNull() }
                val delivered: Long? = sentAt?.takeIf { id.isNotBlank() && settled }?.let { at -> runCatching<Long> {
                    val c = requireNotNull(vm.client?.takeIf { it.scope.origin == origin }).detached()
                    try {
                        withTimeout(45_000) {
                            var copies: Int
                            do {
                                copies = c.nativeGet("/api/sessions/$id/messages", mapOf("profile" to c.scope.profile)).rows("messages")
                                    .count { it.string("role") == "user" && it.string("content", it.string("text")) == words }
                                if (copies == 0) delay(100)
                            } while (copies == 0)
                            check(copies == 1) { "The early send must appear exactly once in the new chat" }
                            elapsedRealtime() - at
                        }
                    } finally { c.closeNative() }
                } }?.getOrNull()
                report("new ${sample + 1} ready_ms=${ready ?: "timeout"} create_job_ms=$receipt early_send_job_ms=${submit ?: "unavailable"} delivered_ms=${delivered ?: "unavailable"} state_ms=${ms(publishedAt - tapAt)} next_frame_ms=${mark?.let { ms(it.at - publishedAt) } ?: "none"} frame_ready=${mark != null && mark.composerReady && mark.sessionId.isBlank()}")
            }

            rule.onNodeWithTag("composer-model-effort").performClick()
            rule.onNodeWithTag("composer-choose-model").performClick()
            val listed = runCatching { rule.waitUntil(60_000) { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true } }.isSuccess
            val currentModel = vm.chat.value.raw.string("model")
            val available = vm.data.value["picker:models"]?.rows("groups").orEmpty()
            val group = available.firstOrNull { it.rows("models").any { row -> row.string("id") == currentModel } && it.rows("models").size >= 2 }
            report("models listed=$listed groups=${available.size} current=$currentModel group=${group?.string("provider_id") ?: "none"}")
            rule.runOnIdle { vm.closeCatalog() }
            if (group != null) { val provider = group.string("provider_id"); val other = group.rows("models").first { it.string("id") != currentModel }.string("id")
            repeat(10) { sample ->
                val id = if (sample % 2 == 0) other else currentModel
                val showing = elapsedRealtime()
                rule.onNodeWithTag("composer-model-effort").performClick()
                rule.onNodeWithTag("composer-choose-model").performClick()
                val sheet = runCatching { rule.waitUntil(30_000) {
                        vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true &&
                            runCatching { rule.onNodeWithTag("models-search").fetchSemanticsNode() }.isSuccess
                    } }.isSuccess
                if (!sheet) { report("model_ui ${sample + 1} sheet=false catalog=${vm.catalog.value.take(40)}"); return@repeat }
                val list = elapsedRealtime() - showing
                rule.onNodeWithTag("models-search").performTextReplacement(id)
                val row = rule.onNodeWithTag("model:$provider:$id")
                row.performScrollTo()
                val pick = row.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.action ?: error("The model row has no click action")
                val tapped = elapsedRealtime()
                var probe: Fix21bFrameProbe? = null
                var tapAt = 0L
                var publishedAt = 0L
                withContext(Dispatchers.Main.immediate) {
                    probe = Fix21bFrameProbe(vm)
                    tapAt = System.nanoTime()
                    pick()
                    publishedAt = System.nanoTime()
                }
                rule.waitUntil(30_000) {
                    vm.chat.value.raw.string("model") == id && vm.catalog.value.isBlank() &&
                        runCatching { rule.onNodeWithTag("composer-model-effort").fetchSemanticsNode() }.isSuccess
                }
                val chip = elapsedRealtime() - tapped
                val mark = probe?.firstAfter(publishedAt)
                probe?.stop()
                report("model_ui ${sample + 1} picker_list_ms=$list chip_ms=$chip chip_state_ms=${ms(publishedAt - tapAt)} chip_next_frame_ms=${mark?.let { ms(it.at - publishedAt) } ?: "none"} chip_frame_ready=${mark != null && mark.catalogBlank && mark.model == id}")
                runCatching { rule.waitUntil(90_000) { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() } }
                // A refusal is the designed outcome too: the chip rolls back and the existing line shows. Record it, keep sampling.
                report("model ${sample + 1} picker_list_ms=$list chip_ms=$chip confirmed_job_ms=${elapsedRealtime() - tapped} settled=${vm.chat.value.raw.string("model") == id} error=${vm.ui.value.error.take(80)}")
            }
            }
        } finally {
            withContext(NonCancellable) {
                val c = vm.client?.takeIf { it.scope.origin == origin }?.detached()
                try {
                    requests.drop(ids.size).forEach { body ->
                        runCatching { withTimeout(20_000) { c?.post("/api/session/new", body)?.let { (it.optJSONObject("session") ?: it).getString("session_id") } } }
                            .getOrNull()?.let(ids::add)
                    }
                } finally { c?.closeNative() }
                ids.distinct().forEach { id ->
                    val deleted = runCatching { withTimeout(45_000) {
                        withContext(Dispatchers.Main.immediate) { vm.conversationAction(id, "/api/session/delete", done = "Deleted") }.join()
                        vm.ui.value.notice == "Deleted"
                    } }.getOrDefault(false)
                    report("cleanup deleted=$deleted")
                }
            }
        }
}

/** The staged demo sign-in, pointed at the lane's temporary HTTPS Serve route so every request crosses the delay proxy. */
class Fix21bProxySignIn(private val port: Int) : ExternalResource() {
    var origin = ""; private set
    val staged get() = origin.isNotBlank()

    override fun before() {
        if (InstrumentationRegistry.getArguments().getString("beaconInstantTiming") != "1") return
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val file = File(app.filesDir, "live-auth.json")
        if (!file.isFile) return
        val auth = JSONObject(file.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        check(file.delete()) { "The staged login must not stay on the phone" }
        val demo = Uri.parse(auth.getString("origin"))
        val address = demo.buildUpon().encodedAuthority("${demo.host}:$port").build().toString().trimEnd('/')
        require(Uri.parse(address).let { it.scheme == "https" && it.port == port }) { "Use the demo endpoint's HTTPS proxy" }
        runBlocking {
            loginLiveTest(app, address, auth)
            app.preferences.edit {
                it[stringPreferencesKey("origin")] = address
                it[booleanPreferencesKey("setup_complete")] = true
                it[booleanPreferencesKey("setup_active")] = false
                it[stringPreferencesKey("setup_step")] = "done"
            }
        }
        origin = address
    }
}

class Fix21bDemoTimingsDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<BeaconActivity>()

    @Test(timeout = 1_500_000) fun modelAndNewChatTimingsOnDemoHermes() = runBlocking<Unit> {
        assumeTrue("Opt-in demo timing run", InstrumentationRegistry.getArguments().getString("beaconInstantTiming") == "1" && signIn.staged)
        lateinit var vm: BeaconViewModel
        rule.runOnIdle { vm = ViewModelProvider(rule.activity)[BeaconViewModel::class.java] }
        rule.waitUntil(90_000) { vm.ui.value.connected && !vm.ui.value.restoringSession && !vm.ui.value.newChatOpening && vm.client?.scope?.origin == signIn.origin }
        fix21bDemoTimings(rule, vm, signIn.origin)
    }
}

/** Opt-in slow-link run: the same samples behind the lane's fault proxy on a temporary Tailscale Serve port. */
class Fix21bDelayFrameDeviceTest {
    private val port = InstrumentationRegistry.getArguments().getString("fix21bProxyPort")?.toIntOrNull() ?: 8448
    @get:Rule(order = 0) val signIn = Fix21bProxySignIn(port)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<BeaconActivity>()

    @Test(timeout = 1_500_000) fun modelAndNewChatTimingsOnDelayedDemoHermes() = runBlocking<Unit> {
        assumeTrue("Opt-in delayed demo timing run", InstrumentationRegistry.getArguments().getString("beaconInstantTiming") == "1" && signIn.staged)
        lateinit var vm: BeaconViewModel
        rule.runOnIdle { vm = ViewModelProvider(rule.activity)[BeaconViewModel::class.java] }
        rule.waitUntil(90_000) { vm.ui.value.connected && !vm.ui.value.restoringSession && !vm.ui.value.newChatOpening && vm.client?.scope?.origin == signIn.origin }
        fix21bDemoTimings(rule, vm, signIn.origin)
    }
}

/**
 * CHAT-121: a New chat asked the moment a cold start reads connected, before the start reopens the chat the app had open. Selecting that
 * restored chat over it made the new chat on Hermes and never opened it (device: 4 of 4 at 36c3959c). The new chat must open.
 * Opt-in, demo Hermes only: `device-test.py ... --isolated --arg beaconLiveService=1` (staged demo sign-in, [DemoCallSignIn]).
 * It leaves nothing on Hermes: its create carries a request id (Hermes' retry identity), so at the end Hermes is asked for the chat that
 * id made (it makes it now if the first create never arrived) and that chat is deleted through the app's own Delete.
 */
class NewChatOnConnectDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<BeaconActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Test(timeout = 300_000) fun aNewChatAskedAsTheAppConnectsOpens() = runBlocking<Unit> {
        assumeTrue("Opt-in: device-test.py --isolated --arg beaconLiveService=1", InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        require(app.packageName.endsWith(".debug"))
        lateinit var vm: BeaconViewModel
        rule.runOnIdle { vm = ViewModelProvider(rule.activity)[BeaconViewModel::class.java] }
        var previous = ""; var asked = false
        val title = "New chat on connect " + java.util.UUID.randomUUID().toString().take(6)
        val request = "new-chat-on-connect-" + java.util.UUID.randomUUID()
        val trigger = CompletableDeferred<Unit>()
        // On the main thread, in the same turn the app publishes connected: before the start goes on to reopen its saved chat.
        val watcher = launch(Dispatchers.Main.immediate) {
            vm.ui.collect { u ->
                if (!asked && u.connected && vm.client != null && !u.restoringSession) {
                    asked = true
                    previous = vm.chat.value.sessionId
                    vm.newChat(json("title" to title, "request_id" to request))
                    trigger.complete(Unit)
                }
            }
        }
        try {
            withTimeout(90_000) { trigger.await() }
            watcher.cancel()
            val opened = withTimeoutOrNull(30_000) {
                while (!(vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening)) {
                    runCatching { rule.mainClock.advanceTimeByFrame() }; delay(100)
                }
                true
            } == true
            val u = vm.ui.value
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("new_chat_on_connect", "opened=$opened previous=${previous.take(14)} now=${vm.chat.value.sessionId.take(14)} newChatError='${u.newChatError}' error='${u.error.take(120)}'")
            })
            assertTrue("The new chat asked as the app connected did not open (still ${vm.chat.value.sessionId.take(14)}, error '${u.error.take(120)}')", opened)
        } finally { withContext(NonCancellable) {
            watcher.cancel()
            // The id from Hermes' own answer, never from the chat on screen (which may be another one when the new chat did not open).
            val made = runCatching { withTimeoutOrNull(20_000) { vm.client?.detached()?.let { c ->
                try { c.post("/api/session/new", json("title" to title, "request_id" to request)).let { (it.optJSONObject("session") ?: it).getString("session_id") } }
                finally { c.closeNative() }
            } } }
            val id = made.getOrNull().orEmpty()
            // The conversation menu's own Delete (ConversationMenu): it says "Deleted" only after Hermes confirmed the deletion.
            val deleted = id.isNotBlank() && runCatching { withTimeoutOrNull(20_000) {
                withContext(Dispatchers.Main.immediate) { vm.conversationAction(id, "/api/session/delete", done = "Deleted") }.join()
                vm.ui.value.notice == "Deleted"
            } == true }.getOrDefault(false)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("new_chat_on_connect_cleanup", "title='$title' id=${id.take(14)} deleted=$deleted error='${made.exceptionOrNull()?.message.orEmpty().take(120)}'")
            })
        } }
    }
}
