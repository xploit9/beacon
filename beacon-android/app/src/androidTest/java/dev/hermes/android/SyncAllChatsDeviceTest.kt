package dev.hermes.android

import android.os.SystemClock
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.pinMutationIdentity
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * SYNC-129, live on the demo Hermes: every chat's row follows Hermes while the app is in front, without opening it, and
 * nothing reads the list while the app is away. A second client (its own connection and credentials, as another device has)
 * renames chat B and runs a turn in it; chat A stays open with its draft and transcript.
 * Opt-in: device-test.py --isolated --arg beaconSyncLive=1.
 */
class SyncAllChatsDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn("beaconSyncLive")
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()

    private fun status(key: String, value: String) =
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString(key, value) })

    @Test(timeout = 420_000) fun anotherChatsRowFollowsHermesWhileTheOpenChatKeepsItsOwn() = runBlocking<Unit> {
        assumeTrue("Opt-in: --arg beaconSyncLive=1", InstrumentationRegistry.getArguments().getString("beaconSyncLive") == "1" && signIn.staged)
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        require(BuildConfig.DEBUG && app.packageName.endsWith(".debug"))
        lateinit var vm: BeaconViewModel
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        withTimeout(90_000) { while (!(vm.ui.value.authenticated && vm.client != null && !vm.ui.value.restoringSession)) delay(150) }
        val original = requireNotNull(vm.client)
        val listReads = AtomicInteger()
        compose.runOnIdle {
            vm.profileSwitchClientFactoryForTest = { auth ->
                BeaconClient(auth, app.auth, persistContext = false, configureHttp = { http ->
                    http.addInterceptor { chain ->
                        val request = chain.request()
                        if (request.method == "GET" && request.url.encodedPath == "/api/sessions") listReads.incrementAndGet()
                        chain.proceed(request)
                    }
                })
            }
            vm.connect(signIn.origin)
        }
        withTimeout(90_000) {
            while (!vm.ui.value.authenticated || vm.client == null || vm.client === original || vm.ui.value.restoringSession) delay(150)
        }
        val profile = vm.ui.value.profile
        val second = BeaconClient(requireNotNull(app.auth.read(signIn.origin)), null, persistContext = false, configureHttp = {})
        val tag = UUID.randomUUID().toString().take(8)
        val created = mutableListOf<String>()
        try {
            // Hermes commits a sidebar change only with its revision precondition and a fresh request id, as the app's own pin sends.
            suspend fun rename(id: String, title: String) {
                val snapshot = second.nativeGet("/api/sessions/" + id + "/mutation-snapshot", mapOf("profile" to profile))
                second.nativeRequest("/api/sessions/" + id, "PATCH",
                    pinMutationIdentity(snapshot, UUID.randomUUID().toString()).put("title", title).put("profile", profile), timeoutMillis = 20_000)
            }
            // Start in Chat with a test-owned conversation even if the preceding emulator user left another tab open.
            status("sync129_stage", "open-a")
            compose.runOnIdle { vm.tab("Chat") }
            withTimeout(45_000) { while (vm.ui.value.newChatOpening) delay(150) }
            val previous = vm.chat.value.sessionId
            withContext(Dispatchers.Main.immediate) {
                vm.newChat(json("title" to "Sync A $tag", "request_id" to UUID.randomUUID().toString()))
            }.join()
            val a = withTimeout(60_000) {
                while (vm.chat.value.sessionId.let { it.isBlank() || it == previous } ||
                    !vm.chat.value.projectionReady || vm.ui.value.newChatOpening) delay(150)
                vm.chat.value.sessionId
            }
            created += a
            status("sync129_stage", "a-open")

            // Chat B: made by the other client with its first prompt, as another device's turn does; Hermes lists a chat once it
            // holds a message, while the app's own new chat shows from its confirmed row alone.
            val b = second.nativeCreate(json("title" to "Sync B $tag", "source" to "android",
                "model" to "command-code/deepseek-deepseek-v4.1-flash", "provider" to "custom:opencodex")).storedSessionId
            created += b
            val answer = "synced-$tag"
            val attached = second.nativeSession(b)
            val lease = second.nativeTurnLease(b, attached.runtimeSessionId)
            val replyStarted = SystemClock.elapsedRealtime()
            second.nativeTurnRpc(lease, "prompt.submit", json("session_id" to lease.binding.runtimeSessionId,
                "text" to "Reply with exactly this text and nothing else: $answer",
                "submission_id" to UUID.randomUUID().toString()))
            withTimeout(45_000) { while (vm.ui.value.sessions.none { sessionRowId(it) == b }) delay(150) }
            compose.runOnIdle { vm.toggleSessions(true) }
            withTimeout(15_000) { while (!vm.ui.value.showSessions) delay(100) }
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("history-row:" + b)).fetchSemanticsNodes().isNotEmpty()
            }
            // A is the chat open under the drawer; its id, box and transcript must not move on the tick.
            assertEquals("A is open before the external rename", a, vm.chat.value.sessionId)
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue("draft $tag")) }
            val transcript = vm.chat.value.messages.map { it.id to it.text }

            // A rename from the other client reaches B's row without opening B.
            val renamed = "Sync B renamed $tag"
            val readsBeforeRename = listReads.get()
            val renameStarted = SystemClock.elapsedRealtime()
            rename(b, renamed)
            withTimeout(30_000) { while (vm.ui.value.sessions.firstOrNull { sessionRowId(it) == b }?.string("title") != renamed) delay(100) }
            val listedAfter = SystemClock.elapsedRealtime() - renameStarted
            compose.waitUntil(20_000) {
                compose.onAllNodes(hasTestTag("history-row:" + b) and hasText(renamed, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            val renameReads = listReads.get() - readsBeforeRename
            assertTrue("The foreground transport counts the list read", renameReads > 0)
            status("sync129_rename_ms", "listed=$listedAfter painted=${SystemClock.elapsedRealtime() - renameStarted} list_reads=$renameReads")

            // The prompt also contains the marker, so require an assistant preview and the unread dot on B's row.
            withTimeout(120_000) {
                while (vm.glances.value.rows["$profile:$b"]?.let { it.role == "assistant" && it.preview.contains(answer) } != true) delay(250)
            }
            compose.waitUntil(15_000) {
                compose.onAllNodes(hasTestTag("history-row:$b") and hasText(answer, substring = true)).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasTestTag("history-row:$b") and hasAnyDescendant(hasTestTag("unread-dot")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            status("sync129_reply_ms", "submit_to_preview=${SystemClock.elapsedRealtime() - replyStarted}")

            // The open chat kept its own conversation, draft and transcript.
            assertEquals("The open chat is still A", a, vm.chat.value.sessionId)
            assertEquals("A's draft stays", "draft $tag", vm.composer.value.text)
            assertEquals("A's transcript is untouched", transcript, vm.chat.value.messages.map { it.id to it.text })

            // Opening B now shows the reply the row already named.
            val openStarted = SystemClock.elapsedRealtime()
            compose.onNodeWithTag("history-row:" + b).performClick()
            compose.waitUntil(30_000) {
                !vm.ui.value.showSessions && vm.chat.value.sessionId == b &&
                    vm.chat.value.messages.any { it.role == "assistant" && it.text.contains(answer) } &&
                    compose.onAllNodes(hasText(answer)).fetchSemanticsNodes().isNotEmpty()
            }
            status("sync129_open_ms", "tap_to_visible=${SystemClock.elapsedRealtime() - openStarted}")

            // Away: a rename made meanwhile waits until the app is back.
            compose.runOnIdle { vm.toggleSessions(false) }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            val stoppedAt = SystemClock.elapsedRealtime()
            val readsWhenStopped = listReads.get()
            val awayTitle = "Sync B away $tag"
            rename(b, awayTitle)
            delay(25_000)
            val backgroundMillis = SystemClock.elapsedRealtime() - stoppedAt
            assertEquals("The foreground client sends no list reads while stopped", readsWhenStopped, listReads.get())
            assertEquals("Nothing syncs while the app is away", renamed, vm.ui.value.sessions.firstOrNull { sessionRowId(it) == b }?.string("title"))
            val returnStarted = SystemClock.elapsedRealtime()
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            withTimeout(30_000) { while (vm.ui.value.sessions.firstOrNull { sessionRowId(it) == b }?.string("title") != awayTitle) delay(200) }
            val returnReads = listReads.get() - readsWhenStopped
            assertTrue("List reads resume on return", returnReads > 0)
            status("sync129_background", "stopped_ms=$backgroundMillis list_reads=0 return_to_listed_ms=${SystemClock.elapsedRealtime() - returnStarted} return_reads=$returnReads")
        } finally {
            second.closeNative()
            // The host deletes these ids from the demo (hermes sessions delete); naming them here keeps that exact.
            status("sync129_created", created.joinToString(","))
        }
    }
}
