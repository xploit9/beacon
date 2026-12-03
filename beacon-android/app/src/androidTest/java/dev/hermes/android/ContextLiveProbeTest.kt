package dev.hermes.android

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.screenRequest
import dev.hermes.android.ui.composerContextUsage
import dev.hermes.android.ui.sessionUsageFigures
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * context-129, opt-in against the isolated demo Hermes (`--isolated --arg beaconContextLive=1`): the owner's path. A chat gets a reply, so Hermes reads its context;
 * the phone moves to another chat and loses its socket, and once Hermes' orphan grace has passed it closes the chat and evicts its agent (gateway/session_viewer_close.py,
 * ws_orphan_reap), so the chat's next usage answer has no window. Coming back, the ring must stay in every frame. Logs only figures, key names,
 * timings and this check's own session ids; both QA chats are deleted.
 */
class ContextLiveProbeTest {
    @get:Rule val compose = createAndroidComposeRule<BeaconActivity>()

    private fun say(line: String) {
        println("CONTEXT_LIVE $line")
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("contextLive", line) })
    }

    private fun pause(ms: Long) { val start = SystemClock.elapsedRealtime(); compose.waitUntil(ms + 10_000) { SystemClock.elapsedRealtime() - start >= ms } }

    /** Each drawn frame's ring sentence (null: no ring), from [action] until [until] holds plus [ms]. */
    private fun sample(ms: Long, until: () -> Boolean, action: () -> Unit): List<Pair<Long, String?>> {
        val view = compose.activity.window.decorView
        val frames = CopyOnWriteArrayList<Pair<Long, String?>>()
        val start = SystemClock.elapsedRealtime()
        val listener = ViewTreeObserver.OnDrawListener {
            var ring: String? = null
            fun node(n: SemanticsNode) {
                if (!n.layoutInfo.isPlaced) return
                if (n.config.getOrNull(SemanticsProperties.TestTag) == "composer-context") ring = n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
                n.children.forEach(::node)
            }
            fun walk(v: View) {
                if (v is ViewRootForTest) node(v.semanticsOwner.unmergedRootSemanticsNode)
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::walk)
            frames += (SystemClock.elapsedRealtime() - start) to ring
            view.postInvalidateOnAnimation()
        }
        try {
            compose.runOnIdle { view.viewTreeObserver.addOnDrawListener(listener); view.invalidate(); action() }
            // waitUntil drives the test's frame clock, so the composer recomposes and runs its own reads (a sleep would freeze them).
            runCatching { compose.waitUntil(60_000) { until() } }.onFailure { say("sample: condition not met in 60 s") }
            pause(ms)
        } finally { compose.runOnUiThread { view.viewTreeObserver.removeOnDrawListener(listener) } }
        return frames.toList()
    }
    private fun figures(record: JSONObject?) = record?.let { r ->
        listOf("context_used", "context_tokens", "context_length", "context_max", "context_percent", "context_source", "compression_count", "model", "input_tokens", "_error")
            .filter(r::has).associateWith { r.opt(it) }
    }
    private fun ring(record: JSONObject?) = record?.let { composerContextUsage(sessionUsageFigures(it), hasReplies = true) }

    @Test(timeout = 900_000) fun aChatsRingStaysAfterHermesRetiresItAndThePhoneComesBack() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("beaconContextLive") == "1")
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        require(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        require(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.FINGERPRINT.contains("emulator") || android.os.Build.MODEL.contains("sdk"))
        require(!app.calls.state.value.active && app.calls.service == null)
        val prior = app.preferences.data.first()
        require(prior[stringPreferencesKey("origin")].isNullOrBlank()) { "Use an isolated debug install without a saved connection" }
        val authFile = File(app.filesDir, "live-auth.json")
        val credentials = try { JSONObject(authFile.readText(Charsets.UTF_8).removePrefix("﻿")) } finally { if (authFile.exists()) check(authFile.delete()) }
        require(credentials.optString("purpose") in setOf("beacon_busy_send_demo", "beacon_visual_tour_demo")) { "A dedicated demo fixture is required" }
        val origin = trustedOrigin(credentials.getString("origin"))
        val existingAuth = app.auth.read(origin)
        require(existingAuth.owner.isBlank() && existingAuth.cookies.isEmpty() && existingAuth.bearer == null && existingAuth.loopbackSession == null) { "Use a debug install without saved credentials" }
        lateinit var vm: BeaconViewModel
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        // compose.waitUntil keeps the test's frame clock running, so the composer's own reads (on open and after a reply) happen while waiting.
        fun await(what: String, ms: Long = 150_000, ready: () -> Boolean) {
            try { compose.waitUntil(ms) { ready() } } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Timed out waiting for $what: chat=${vm.chat.value.sessionId.isNotBlank()} stream=${vm.chat.value.streamId.isNotBlank()} status='${vm.chat.value.status}'")
            }
        }
        val directory = File(requireNotNull(app.getExternalFilesDir(null)), "context-129-live").apply { mkdirs() }
        fun shot(name: String) {
            compose.waitForIdle()
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
            File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        val created = mutableListOf<Scope>()
        val model = json("model" to "command-code/deepseek-deepseek-v4.1-flash", "model_provider" to "custom:opencodex")
        suspend fun newQaChat(): Scope {
            val previous = vm.chat.value.sessionId
            val title = "Beacon context QA ${UUID.randomUUID()}"
            withContext(Dispatchers.Main.immediate) { vm.newChat(model.copy().put("title", title)) }.join()
            await("a QA chat") { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady &&
                vm.authenticatedScope()?.session == vm.chat.value.sessionId }
            return requireNotNull(vm.authenticatedScope()).also { require(app.cache.read(it, "client-created-shell") != null) { "Not proven newly created" }; created += it }
        }
        try {
            loginLiveTest(app, origin, credentials)
            withContext(Dispatchers.Main.immediate) { vm.connect(origin) }.join()
            await("connected") { vm.ui.value.connected && vm.client != null && !vm.ui.value.restoringSession }
            withContext(Dispatchers.Main.immediate) { vm.finishSetupWizard(keepConnected = false) }
            withContext(Dispatchers.Main.immediate) { vm.initialChatOpening() }?.join()
            await("setup selection to settle") { !vm.ui.value.newChatOpening && !vm.ui.value.restoringSession }
            val first = newQaChat()
            val key = "native-usage:${vm.ui.value.profile}:${first.session}"
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue("Reply with the single word: ok")); vm.send() }.join()
            await("the reply", 240_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.status.isBlank() && vm.chat.value.messages.lastOrNull()?.role == "assistant" }
            val replied = SystemClock.elapsedRealtime()
            await("the ring after the reply", 60_000) { ring(vm.data.value[key]) != null && key !in vm.refreshing.value }
            say("after reply: ringMs=${SystemClock.elapsedRealtime() - replied} ring=${ring(vm.data.value[key])} chatModel='${vm.chat.value.raw.string("model")}' record=${figures(vm.data.value[key])}")
            shot("1-after-reply")
            // The owner's path: leave the chat and lose the socket (the phone backgrounded, as MagicOS does, or the network dropped). Hermes closes a chat whose
            // viewer vanished after sessions.orphan_end_grace_s (300 s by default, hermes_cli/config_defaults.py) and evicts its agent (ws_orphan_reap).
            val second = newQaChat()
            compose.runOnUiThread { vm.client?.closeNative() }
            say("left for ${second.session.take(8)} and dropped the socket; waiting past Hermes' orphan grace for ${first.session.take(8)}")
            pause(320_000)
            // --arg beaconContextCase=firstUse: the first use after the update, when the phone has no saved reading for this chat either.
            val firstUse = InstrumentationRegistry.getArguments().getString("beaconContextCase") == "firstUse"
            if (firstUse) {
                vm.screens.remove(first.copy(session = ""), key, screenRequest("/api/session/usage", mapOf("session_id" to first.session)))
                @Suppress("UNCHECKED_CAST")
                val data = BeaconViewModel::class.java.getDeclaredField("_data").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<Map<String, JSONObject>>
                compose.runOnIdle { data.value = data.value - key }
            }
            val reads = SystemClock.elapsedRealtime()
            val frames = sample(2_000, until = { vm.chat.value.sessionId == first.session && key !in vm.refreshing.value && SystemClock.elapsedRealtime() - reads > 1_500 }) {
                vm.selectSession(first.session)
            }
            val back = frames.dropWhile { it.second == null }
            say("back: frames=${frames.size} firstRingMs=${frames.firstOrNull { it.second != null }?.first ?: -1} blankAfterFirst=${back.count { it.second == null }} " +
                "rings=${frames.map { it.second }.distinct()} record=${figures(vm.data.value[key])}")
            shot("2-back-after-retirement")
            // What one usage read costs (the composer's read: a detached client, as BeaconViewModel.load does), for both chats.
            for ((label, scope) in listOf("open" to first, "left" to second)) {
                val start = SystemClock.elapsedRealtime()
                val outcome = runCatching { requireNotNull(vm.client).detached().let { c -> try { c.get("/api/session/usage", mapOf("session_id" to scope.session)) } finally { c.closeNative() } } }
                say("usageReadMs[$label]=${SystemClock.elapsedRealtime() - start} ok=${outcome.isSuccess} record=${figures(outcome.getOrNull())}")
            }
            if (firstUse) {
                // Nothing saved and no agent: Hermes serves no occupancy, so the chat opens with no ring. Its first turn should bring one while it runs.
                say("first open with nothing saved: rings=${frames.map { it.second }.distinct()}")
                val assistants = vm.chat.value.messages.count { it.role == "assistant" }
                val sent = SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main.immediate) {
                    vm.composer(TextFieldValue("Use the todo tool to add one item named synthetic check, then reply with the single word: ok")); vm.send()
                }.join()
                var firstRingMs = -1L; var whileRunning = false; var endedMs = -1L
                val turn = sample(1_500, until = {
                    val now = SystemClock.elapsedRealtime() - sent
                    if (firstRingMs < 0 && ring(vm.data.value[key]) != null) { firstRingMs = now; whileRunning = vm.chat.value.streamId.isNotBlank() }
                    if (endedMs < 0 && vm.chat.value.streamId.isBlank() && vm.chat.value.messages.count { it.role == "assistant" } > assistants) endedMs = now
                    endedMs >= 0 && firstRingMs >= 0
                }) {}
                say("first turn: firstRingMs=$firstRingMs whileRunning=$whileRunning turnEndedMs=$endedMs rings=${turn.map { it.second }.distinct()} record=${figures(vm.data.value[key])}")
                shot("3-first-turn")
                assertEquals("no ring before the first turn: nothing saved and no agent", listOf<String?>(null), frames.map { it.second }.distinct())
                assertTrue("the ring came while the first turn ran (firstRingMs=$firstRingMs, turn ended at $endedMs)", whileRunning)
                return@runBlocking
            }
            assertEquals("frames with no ring after it first showed", 0, back.count { it.second == null })
            assertEquals("the ring is still there", true, ring(vm.data.value[key]) != null)
        } finally {
            for (scope in created.reversed()) try {
                withContext(Dispatchers.Main.immediate) { vm.selectSession(scope.session) }
                withTimeoutOrNull(20_000) { while (vm.chat.value.sessionId != scope.session || !vm.chat.value.projectionReady) delay(100) }
                if (vm.chat.value.streamId.isNotBlank()) withContext(Dispatchers.Main.immediate) { vm.cancel() }.join()
                withContext(Dispatchers.Main.immediate) { vm.action("/api/session/delete", json("session_id" to scope.session), refresh = false, successNotice = "") }.join()
                val error = runCatching { requireNotNull(vm.client).get("/api/session", mapOf("session_id" to scope.session)) }.exceptionOrNull()
                say("cleanup ${scope.session.take(8)} deleted=${error is ApiFailure && error.status == 404}")
                (listOf("draft", "pending", "session", "running-turn")).forEach { app.cache.delete(scope, it) }
            } catch (e: Throwable) { say("cleanup ${scope.session.take(8)} failed: ${e.javaClass.simpleName}") }
            try { app.auth.remove(origin) } finally { app.preferences.updateData { prior } }
        }
    }
}
