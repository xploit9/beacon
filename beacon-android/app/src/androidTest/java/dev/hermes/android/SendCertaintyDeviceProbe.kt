package dev.hermes.android

import android.os.SystemClock.elapsedRealtime
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.lifecycle.Lifecycle
import dev.hermes.android.core.Scope
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** One real submission on the isolated demo. Only the selected test socket loses a frame. */
internal class SendCertaintyDeviceProbe(private val case: String,
    private val compose: AndroidComposeTestRule<ActivityScenarioRule<BeaconActivity>, BeaconActivity>, private val record: (String) -> Unit) {
    private val sockets = ConcurrentHashMap.newKeySet<WebSocket>()
    private val armed = AtomicBoolean()
    @Volatile private var reply = ""
    @Volatile private var tap = 0L
    @Volatile private var words = ""
    @Volatile private var submission = ""
    @Volatile private var cut = false
    @Volatile private var visibleMs = -1L

    /** Clock the first draw placing this send's pending bubble inside the viewport. */
    private fun tapSend(vm: BeaconViewModel): Long {
        val windows = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown }
        check(windows.isNotEmpty())
        val action = requireNotNull(compose.onNodeWithTag("message-send").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        var pendingId = ""
        fun visible(n: SemanticsNode, height: Int): Boolean {
            if (!n.layoutInfo.isPlaced) return false
            val tag = n.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
            if (tag == "sending-message" || tag == "unconfirmed-send" || pendingId.isNotBlank() && tag == "queued-message:$pendingId") {
                val rect = n.boundsInRoot
                if (rect.width > 0 && rect.height > 0 && rect.bottom > 0 && rect.top < height) return true
            }
            return n.children.any { visible(it, height) }
        }
        fun drawn(v: View): Boolean = v is ViewRootForTest && visible(v.semanticsOwner.unmergedRootSemanticsNode, v.height) ||
            v is ViewGroup && (0 until v.childCount).any { drawn(v.getChildAt(it)) }
        lateinit var listener: ViewTreeObserver.OnDrawListener
        listener = ViewTreeObserver.OnDrawListener {
            val frame = elapsedRealtime()
            if (tap > 0 && visibleMs < 0 && windows.any(::drawn)) {
                visibleMs = frame - tap
                windows.forEach { v -> v.post { if (v.viewTreeObserver.isAlive) v.viewTreeObserver.removeOnDrawListener(listener) } }
            } else if (visibleMs < 0 && frame - tap < 2000) windows.forEach(View::postInvalidateOnAnimation)
        }
        val sentAt = compose.runOnUiThread {
            windows.forEach { it.viewTreeObserver.addOnDrawListener(listener) }
            tap = elapsedRealtime()
            val at = System.currentTimeMillis()
            check(action())
            pendingId = vm.chat.value.uncertain
            windows.forEach(View::postInvalidateOnAnimation)
            at
        }
        // Compose may redraw only a child layer. The synchronized UI-test observation gives an upper bound in that case.
        if (visibleMs < 0) {
            val tags = listOf("sending-message", "queued-message:$pendingId", "unconfirmed-send")
            val end = tap + if (case == "send-kill") 400L else 1500L
            while (visibleMs < 0 && elapsedRealtime() < end) {
                if (tags.any { compose.onNodeWithTag(it).isDisplayed() }) {
                    if (visibleMs < 0) visibleMs = elapsedRealtime() - tap
                    break
                }
                android.os.SystemClock.sleep(10)
            }
        }
        return sentAt
    }

    fun outgoing(ws: WebSocket, frame: JSONObject): Boolean {
        sockets.add(ws)
        val method = frame.string("method")
        val params = frame.optJSONObject("params") ?: return true
        if (tap != 0L && method in setOf("session.resume", "session.events.since", "prompt.submit"))
            record("send_rpc method=$method ms=${elapsedRealtime() - tap}")
        if (case == "send-check" && tap != 0L && method == "prompt.receipt") {
            ws.cancel()
            return false
        }
        if (method != "prompt.submit" || params.string("text") != words) return true
        val id = params.string("submission_id")
        if (submission.isNotBlank()) check(id == submission) { "Submission id changed on retry" }
        submission = id
        if (!armed.compareAndSet(true, false) && case != "send-check") return true
        record("send_route canonicalId=${id.isNotBlank()}")
        if (case == "send-before" || case == "send-silent") {
            cut = true
            if (case == "send-before") ws.cancel()
            return false
        }
        if (case in setOf("send-ack", "send-check", "send-kill")) reply = frame.string("id")
        return true
    }

    fun incoming(ws: WebSocket, frame: JSONObject): Boolean {
        if (reply.isBlank() || frame.string("id") != reply) return true
        reply = ""
        check(frame.has("result")) { "No Hermes acknowledgment to drop" }
        cut = true
        if (case != "send-kill") ws.cancel()
        return false
    }

    suspend fun run(vm: BeaconViewModel, scope: Scope, inspectBubble: () -> Unit) {
        val owner = requireNotNull(vm.client)
        check(owner.scope == scope.copy(session = ""))
        val reader = owner.detached()
        suspend fun send(text: String) = withContext(Dispatchers.Main.immediate) {
            vm.composer(TextFieldValue(text))
            vm.send()
        }
        suspend fun history() = reader.get("/api/session", mapOf("session_id" to scope.session)).also {
            check(it.string("session_id") == scope.session && it.string("profile") == scope.profile)
        }
        record("send_case=$case session=${scope.session}")
        if (case == "send-reap" || case == "send-silent") {
            send("Reply with the single word ALPHA.").join()
            withTimeout(100_000) {
                while (vm.chat.value.streamId.isNotBlank() || vm.chat.value.messages.none { it.role == "assistant" && it.text.isNotBlank() }) delay(150)
            }
        }
        if (case == "send-reap") {
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            try {
                sockets.forEach(WebSocket::cancel)
                withTimeout(390_000) {
                    while (owner.nativeGet("/api/sessions/${scope.session}", mapOf("profile" to scope.profile)).string("end_reason") != "ws_orphan_reap") delay(2000)
                }
                record("send_reap observed=true")
            } finally { compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED) }
        }
        words = "Reply only with SYNTHETIC BETA."
        armed.set(true)
        withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(words)) }
        val sentAt = tapSend(vm)
        if (case == "send-kill") {
            withTimeout(25_000) { while (!cut) delay(10) }
            withContext(Dispatchers.Main.immediate) { vm.foreground(false) }
            val pending = PendingSend.decode(scope, requireNotNull(vm.app.cache.read(scope, "pending")))
            check(pending.submissionId == submission && pending.draft.text == words)
            val marker = json("session" to scope.session, "profile" to scope.profile, "origin" to scope.origin, "title" to vm.chat.value.title,
                "submission" to submission, "tap" to pending.sentAt, "pid" to android.os.Process.myPid())
            java.io.File(vm.app.filesDir, "send-129-restart.json").writeText(marker.toString())
            record("send_kill_staged pending=true cut=true canonical=true pid=${android.os.Process.myPid()} visibleMs=$visibleMs")
            return
        }
        var savedMs = -1L
        var pairedMs = -1L
        var stale = false
        var rows = emptyList<JSONObject>()
        while (elapsedRealtime() - tap < 45_000 && pairedMs < 0) {
            rows = history().rows("messages").filter { it.string("role") == "user" && Message.from(it, 0).text == words }
            if (rows.isNotEmpty() && savedMs < 0) savedMs = elapsedRealtime() - tap
            val state = vm.chat.value
            val shown = state.messages.singleOrNull { it.role == "user" && it.text == words }
            val local = state.queued.firstOrNull { it.text == words }
            if (savedMs >= 0 && (state.uncertain.isNotBlank() || local?.state == "unknown")) stale = true
            if (shown != null && rows.singleOrNull()?.string("row_id") == shown.id && state.uncertain.isBlank() &&
                (local == null || local.rowId == shown.id)) pairedMs = elapsedRealtime() - tap
            if (pairedMs < 0) delay(200)
        }
        val state = vm.chat.value
        val dt = state.messages.singleOrNull { it.role == "user" && it.text == words }?.recordedAt?.minus(sentAt)
        record("send_result case=$case cut=$cut rows=${rows.size} savedMs=$savedMs pairedMs=$pairedMs stale=$stale timeDeltaMs=$dt visibleMs=$visibleMs")
        if (case == "send-check" && rows.size == 1) inspectBubble()
        check((case == "send-reap" || cut) && rows.size == 1 && pairedMs in 0..12_000)
        check(dt != null && dt in 0..1000) { "The saved row changed the send time" }
        check(visibleMs in 0 until 400L) { "The submitted bubble was not drawn within 400 ms" }
        delay(2000)
        check(history().rows("messages").count { it.string("role") == "user" && Message.from(it, 0).text == words } == 1)
    }
}
