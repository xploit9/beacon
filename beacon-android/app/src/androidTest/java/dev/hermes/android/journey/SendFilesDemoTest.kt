package dev.hermes.android.journey

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.liveTestChatBody
import dev.hermes.android.loginLiveTest
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * G14 (send-files S2, item 313): on the isolated demo Hermes, Edit on the first and the middle message of a three-turn chat
 * keeps the same chat, drops every turn after the edited row, and answers the new words; Branch from here opens a new chat.
 * Explicit opt-in (sendFilesDemo=1), emulator only, synthetic words only, and every chat this test made is deleted at the end.
 */
class SendFilesDemoTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private suspend fun await(ms: Long, what: String, ready: suspend () -> Boolean) {
        try { withTimeout(ms) { while (!ready()) delay(250) } } catch (e: TimeoutCancellationException) {
            throw AssertionError("Timed out waiting for " + what)
        }
    }

    @Test(timeout = 1_500_000) fun editsFirstAndMiddleThenBranches() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("sendFilesDemo") == "1")
        val app = compose.activity.application as BeaconApplication
        require(app.packageName.endsWith(".debug") && (android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))) { "emulator only" }
        require(!app.calls.state.value.active && app.calls.service == null)
        val file = File(app.filesDir, "live-auth.json")
        val credentials = JSONObject(file.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        check(file.delete() && credentials.getString("purpose") == "beacon_visual_tour_demo")
        val origin = trustedOrigin(credentials.getString("origin"))
        withClientlessVm(compose) { vm -> runBlocking { liveRun(vm, app, origin, credentials) } }
    }

    private suspend fun liveRun(vm: BeaconViewModel, app: BeaconApplication, origin: String, credentials: JSONObject) {
        loginLiveTest(app, origin, credentials)
        withContext(Dispatchers.Main.immediate) { vm.connect(origin) }.join()
        await(60_000, "the connection") { vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client != null }
        val client = checkNotNull(vm.client)
        check(client.nativeSessionAuthority()) { "The demo Hermes answers with a canonical gateway" }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } }
            }
        }
        val run = UUID.randomUUID().toString().take(6)
        // The demo's default model is often rate limited; the working one is set per chat.
        val body = liveTestChatBody(client, "Send-files demo " + run)
            .put("model", "command-code/deepseek-deepseek-v4.1-flash").put("provider", "custom:opencodex")
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) { vm.newChat(body) }.join()
        await(60_000, "the QA chat") { vm.chat.value.sessionId.let { it.isNotBlank() && it != previous } && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val chat = vm.chat.value.sessionId
        val scope = client.scope.copy(session = "")
        val made = mutableListOf(chat)
        fun ownChat() = vm.chat.value.sessionId == chat
        fun idle() = ownChat() && vm.chat.value.projectionReady && vm.chat.value.streamId.isBlank() &&
            vm.chat.value.queued.none { it.state in setOf("sending", "queued", "unknown") }
        fun saved() = vm.chat.value.raw.rows("messages").filter { it.opt("archived") != true }
        fun users() = vm.chat.value.messages.filter { it.role == "user" && it.text.isNotBlank() }
        fun lastPromptRow() = saved().lastOrNull { it.string("role") == "user" }?.string("row_id")?.toLongOrNull() ?: 0L
        fun answered(after: Long) = idle() && lastPromptRow() > after && saved().lastOrNull()?.string("role") == "assistant"
        suspend fun settled(what: String, after: Long) {
            try { await(240_000, what) { answered(after) } } catch (e: Throwable) {
                throw AssertionError(what + ": chat=" + vm.chat.value.sessionId + " stream=" + vm.chat.value.streamId +
                    " ready=" + vm.chat.value.projectionReady + " rows=" + saved().map { it.string("role") + ":" + it.string("row_id") } +
                    " notice=" + vm.ui.value.notice + " error=" + vm.ui.value.error, e)
            }
        }
        suspend fun send(words: String) {
            val before = lastPromptRow()
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(words)); vm.send() }
            settled("the reply to " + words.take(24), before)
            assertTrue("the new turn is saved", lastPromptRow() > before)
        }
        suspend fun longPress(id: String) {
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:" + id))
            await(30_000, "the message menu") {
                runCatching { compose.onNodeWithTag("message-bubble:" + id).performTouchInput { longClick() } }
                compose.onAllNodesWithTag("message-edit:" + id).fetchSemanticsNodes().isNotEmpty()
            }
        }
        suspend fun edit(row: Int, words: String, turnsAfter: Int) {
            val target = users().getOrNull(row) ?: throw AssertionError("no user row " + row + " in " + users().map { it.text.take(24) })
            val textBefore = users().getOrNull(row - 1)?.text.orEmpty()
            longPress(target.id)
            compose.onNodeWithTag("message-edit:" + target.id).performScrollTo().performClick()
            compose.onNodeWithTag("message-replacement-text").performTextReplacement(words)
            compose.onNodeWithTag("message-replacement-confirm").performClick()
            await(20_000, "the sheet to close") { compose.onAllNodesWithTag("message-replacement-confirm").fetchSemanticsNodes().isEmpty() }
            // Hermes rewinds the edited row and every turn after it; the same chat answers the new words.
            val deadline = System.currentTimeMillis() + 240_000
            while (System.currentTimeMillis() < deadline) {
                if (idle() && users().size == turnsAfter && users().getOrNull(row)?.text?.trim() == words.trim() &&
                    saved().lastOrNull()?.string("role") == "assistant") break
                delay(250)
            }
            assertEquals("editing keeps the same chat", chat, vm.chat.value.sessionId)
            assertEquals("the turns after the edit are gone", turnsAfter, users().size)
            assertEquals("the new words answer", words.trim(), users().getOrNull(row)?.text?.trim())
            assertEquals("the edited turn is answered", "assistant", saved().lastOrNull()?.string("role"))
            if (row > 0) assertEquals("the turn before the edit is untouched", textBefore, users().getOrNull(row - 1)?.text)
        }
        var failure: Throwable? = null
        try {
            send("S2 demo " + run + " first. In one short line, name a calm place for a morning walk. Do not use any tools.")
            send("S2 demo " + run + " second. In one short line, name a place for lunch. Do not use any tools.")
            send("S2 demo " + run + " third. In one short line, name a quiet place for an evening walk. Do not use any tools.")
            assertEquals("three turns before the edits", 3, users().size)
            assertEquals("the chat is the same before the edits", chat, vm.chat.value.sessionId)
            // Item 313: the first of three is editable in place; the two later turns go with it.
            edit(0, "S2 demo " + run + " first edited. In one short line, name one calm park for a morning walk. Do not use any tools.", 1)
            send("S2 demo " + run + " second again. In one short line, name a cafe for lunch. Do not use any tools.")
            send("S2 demo " + run + " third again. In one short line, name a quiet square for an evening walk. Do not use any tools.")
            assertEquals("three turns again", 3, users().size)
            // The middle of three, too: it keeps the first and drops the third.
            edit(1, "S2 demo " + run + " second edited. In one short line, name one bakery for lunch. Do not use any tools.", 2)
            // Branch from here is still a new chat, and the edited chat stays as it is.
            val middle = users()[1]
            longPress(middle.id)
            compose.onNodeWithTag("message-actions-more:" + middle.id).performClick()
            compose.onNodeWithTag("message-branch:" + middle.id).performClick()
            await(120_000, "the branch chat") { vm.chat.value.sessionId.let { it.isNotBlank() && it != chat && it != previous } }
            val branch = vm.chat.value.sessionId
            made += branch
            assertNotEquals("Branch from here opens a new chat", chat, branch)
            // The edited chat is untouched by branching.
            withContext(Dispatchers.Main.immediate) { vm.selectSession(chat) }
            withContext(Dispatchers.Main.immediate) { vm.awaitSelection() }
            assertEquals("the edited chat still has two turns", 2, vm.chat.value.messages.count { it.role == "user" && it.text.isNotBlank() })
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            if (vm.chat.value.sessionId != chat && vm.chat.value.streamId.isNotBlank()) withContext(Dispatchers.Main.immediate) { vm.cancel() }.join()
            runCatching { await(120_000, "the demo chats to go quiet") { vm.chat.value.sessionId != chat || idle() } }
            for (id in made.distinct()) {
                var deleted = ""
                for (attempt in 1..3) {
                    val remover = client.detached()
                    deleted = try {
                        remover.post("/api/session/delete", json("session_id" to id, "scope_key" to scope.session(id).key)).string("deleted")
                    } catch (e: Exception) { "failed:" + e.javaClass.simpleName + ":" + e.message.orEmpty().take(80) } finally { remover.closeNative() }
                    if (deleted == id) break
                    delay(5_000)
                }
                // A cleanup refusal never hides the failure it follows.
                if (failure == null) assertEquals("the demo chat " + id + " is gone", id, deleted)
            }
        }
    }
}

