package dev.hermes.android

import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Ten real History taps per case on the leased demo. The held-reply assertions use the synthetic fixture separately. */
class Fix21EChatSwitchTimingDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn("beaconFix21eTiming")
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()

    private fun status(key: String, value: String) =
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString(key, value) })

    private fun visibleHistory(vm: BeaconViewModel, id: String) {
        compose.runOnIdle { vm.toggleSessions(true) }
        val row = hasTestTag("history-row:$id")
        val anyHistory = SemanticsMatcher("a History row") { node ->
            node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("history-row:") == true
        }
        val drawer = hasScrollAction() and hasAnyDescendant(anyHistory)
        compose.waitUntil(30_000) {
            vm.ui.value.sessions.any { sessionRowId(it) == id } &&
                compose.onAllNodes(drawer).fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodes(row).fetchSemanticsNodes().isEmpty()) {
            compose.onNode(drawer).performScrollToNode(row)
        }
        compose.waitUntil(30_000) {
            compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private suspend fun measure(vm: BeaconViewModel, id: String, marker: String, sample: String) = kotlinx.coroutines.coroutineScope {
        visibleHistory(vm, id)
        val first = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
            val chat = vm.chat.first { it.sessionId == id }
            "rows=${chat.messages.size} target=${chat.messages.any { marker in it.text }} " +
                "ready=${chat.projectionReady} turning=${chat.streamId.isNotBlank()} status=${chat.status.isNotBlank()}"
        }
        val target = hasText(marker, substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript"))
        val start = SystemClock.elapsedRealtime()
        compose.onNodeWithTag("history-row:$id").performClick()
        compose.waitUntil(45_000) {
            vm.chat.value.sessionId == id && !vm.ui.value.showSessions &&
                compose.onAllNodes(target, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        status("fix21e_timing", "$sample tap_ms=${SystemClock.elapsedRealtime() - start} first=${first.await()}")
        vm.awaitSelection()
    }

    private suspend fun awaitCondition(pollMs: Long = 250, condition: suspend () -> Boolean) =
        // Demo turns can queue behind another lane's model work; only the tap measurements have a speed budget, not this wait.
        withTimeout(240_000) { while (!condition()) delay(pollMs) }

    @Test(timeout = 2_700_000) fun historyTapsAroundAnOpenChatAndATurn() = runBlocking {
        assumeTrue(signIn.staged)
        lateinit var vm: BeaconViewModel
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        awaitCondition { vm.client?.scope?.origin == signIn.origin && vm.ui.value.authenticated && !vm.ui.value.restoringSession }
        compose.runOnIdle { vm.tab("Chat") }
        awaitCondition { !vm.ui.value.newChatOpening }
        val active = requireNotNull(vm.client)
        val other = active.detached()
        val created = mutableListOf<String>()
        val tag = UUID.randomUUID().toString().take(8)
        suspend fun create(label: String): String {
            val b = other.nativeCreate(liveTestChatBody(active, "Switch $tag $label"))
            created += b.storedSessionId
            return b.storedSessionId
        }
        suspend fun ask(id: String, marker: String) {
            val b = other.nativeSession(id)
            val lease = other.nativeTurnLease(id, b.runtimeSessionId)
            other.nativeTurnRpc(lease, "prompt.submit", json("session_id" to b.runtimeSessionId,
                "text" to "Reply with exactly $marker", "submission_id" to UUID.randomUUID().toString()))
        }
        suspend fun settled(id: String, marker: String) {
            // The model may capitalise the marker, and the words it adds around it are not this harness's concern.
            awaitCondition(pollMs = 1_000) {
                other.get("/api/session", mapOf("session_id" to id)).rows("messages")
                    .any { it.string("role") == "assistant" && (it.toString().contains(marker, ignoreCase = true) ||
                        it.toString().contains("This turn did not complete")) }
            }
        }
        try {
            val a = create("known")
            val known = "known-$tag"
            ask(a, known)
            settled(a, known)
            val turning = create("turns")
            val opening = "opening-$tag"
            ask(turning, opening)
            settled(turning, opening)
            compose.runOnIdle { vm.selectSession(a) }
            awaitCondition { vm.chat.value.sessionId == a && vm.chat.value.projectionReady && vm.chat.value.messages.any { it.role == "assistant" && known in it.text } }
            vm.awaitSelection()
            awaitCondition { vm.preferences.value.busySendLoaded }
            repeat(10) { index ->
                val b = create("unopened $index")
                val unseen = "unseen-$tag-$index"
                ask(b, unseen)
                // A wait that runs out names what it last saw, so a demo stall shows whether Hermes' reply or the app's preview held it.
                try { settled(b, unseen) } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    status("fix21e_stall", "settled-$index last=${other.get("/api/session", mapOf("session_id" to b)).rows("messages").lastOrNull { it.string("role") == "assistant" }?.string("content").orEmpty().take(120)}")
                    throw e
                }
                status("fix21e_stage", "settled-$index")
                visibleHistory(vm, b)
                status("fix21e_stage", "listed-$index")
                try {
                    awaitCondition {
                        vm.glances.value.rows["${active.scope.profile}:$b"]?.let { it.role == "assistant" && unseen in it.preview } == true
                    }
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    val glance = vm.glances.value.rows["${active.scope.profile}:$b"]
                    status("fix21e_stall", "glance-$index role=${glance?.role} preview=${glance?.preview.orEmpty().take(120)}")
                    throw e
                }
                measure(vm, b, unseen, "unopened-$index")
                measure(vm, a, known, "known-$index")

                val away = "away-$tag-$index"
                compose.runOnIdle { vm.selectSession(turning) }
                vm.awaitSelection()
                status("fix21e_stage", "sending-$index")
                withContext(Dispatchers.Main.immediate) {
                    vm.composer(TextFieldValue("Write the word $away as a heading, followed by three sentences about a park."))
                    vm.send()
                }.join()
                status("fix21e_stage", "sent-$index active=${vm.chat.value.streamId.isNotBlank()} status=${vm.chat.value.status} notice=${vm.ui.value.notice}")
                // Leave once Hermes took the prompt: a fast model can finish the reply while the drawer and the other chat are open
                // (measured on the slow link), so a stream still running here is not required; the settled reply below proves it ran away.
                status("fix21e_stage", "turning-$index")
                visibleHistory(vm, b)
                compose.onNodeWithTag("history-row:$b").performClick()
                awaitCondition { vm.chat.value.sessionId == b && vm.chat.value.projectionReady }
                status("fix21e_stage", "away-$index")
                settled(turning, away)
                measure(vm, turning, away, "progressed-$index")
            }
        } finally {
            other.closeNative()
            withContext(kotlinx.coroutines.NonCancellable) {
                for (id in created) withContext(Dispatchers.Main.immediate) {
                    vm.conversationAction(id, "/api/session/delete", done = "Deleted")
                }.join()
                status("fix21e_demo_created", created.joinToString(","))
            }
        }
    }
}
