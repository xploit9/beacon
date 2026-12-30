package dev.hermes.android.journey

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
 * Item 164 on the isolated demo Hermes: a manage_connections turn's connection.request reaches the app as an open card,
 * and Done settles it so the turn goes on. Explicit opt-in (mcpConnectionDemo=1), emulator only, synthetic words only.
 */
class MCPConnectionDemoTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private suspend fun await(ms: Long, what: String, ready: suspend () -> Boolean) {
        try { withTimeout(ms) { while (!ready()) delay(250) } } catch (e: TimeoutCancellationException) {
            throw AssertionError("Timed out waiting for " + what)
        }
    }

    @Test(timeout = 900_000) fun doneAnswersTheCardAndTheTurnGoesOn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("mcpConnectionDemo") == "1")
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
        val body = liveTestChatBody(client, "Connection demo " + run)
            .put("model", "command-code/deepseek-deepseek-v4.1-flash").put("provider", "custom:opencodex")
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) { vm.newChat(body) }.join()
        await(60_000, "the QA chat") { vm.chat.value.sessionId.let { it.isNotBlank() && it != previous } && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val chat = vm.chat.value.sessionId
        val scope = client.scope.copy(session = "")
        fun ownChat() = vm.chat.value.sessionId == chat
        fun idle() = ownChat() && vm.chat.value.projectionReady && vm.chat.value.streamId.isBlank() &&
            vm.chat.value.queued.none { it.state in setOf("sending", "queued", "unknown") }
        fun saved() = vm.chat.value.raw.rows("messages").filter { it.opt("archived") != true }
        var failure: Throwable? = null
        try {
            val before = saved().lastOrNull { it.string("role") == "user" }?.string("row_id")?.toLongOrNull() ?: 0L
            withContext(Dispatchers.Main.immediate) {
                vm.composer(androidx.compose.ui.text.input.TextFieldValue("Call manage_connections exactly once with action \"authorize\" and connectors [{\"name\": \"personal\", \"mcp\": true}], then wait for me to finish the card. Do not use any other tools."))
                vm.send()
            }
            // The live event must reach the card now; a reopen-restored pending_connection would not prove the socket mapping.
            try {
                await(240_000, "the connection card") { vm.chat.value.connection != null }
            } catch (e: Throwable) {
                throw AssertionError("connection.request did not reach the app: status=" + vm.chat.value.status + " stream=" + vm.chat.value.streamId +
                    " rows=" + saved().map { it.string("role") + ":" + it.string("display_kind") } + " notice=" + vm.ui.value.notice +
                    " error=" + vm.ui.value.error, e)
            }
            val card = checkNotNull(vm.chat.value.connection)
            assertTrue("the card names its operation", card.string("op_id").isNotBlank())
            assertTrue("the card names its targets", card.rows("targets").isNotEmpty())
            // Answer the first row through the card's own per-row control, then settle the card with Done if Hermes leaves it open.
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("connection-skip:0"))
            compose.onNodeWithTag("connection-skip:0").performClick()
            await(90_000, "the row's skip to reach the card") {
                val now = vm.chat.value.connection
                now == null || now.rows("targets").firstOrNull()?.string("state") == "skipped"
            }
            if (vm.chat.value.connection != null) {
                compose.onNodeWithTag("connection-done").performClick()
                await(90_000, "the card to settle") { vm.chat.value.connection == null }
            }
            await(240_000, "the turn after the card") { idle() && saved().lastOrNull()?.string("role") == "assistant" }
            assertTrue("the answered turn is saved", saved().lastOrNull { it.string("role") == "user" }?.string("row_id")?.toLongOrNull() ?: 0L > before)
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            if (ownChat() && vm.chat.value.streamId.isNotBlank()) withContext(Dispatchers.Main.immediate) { vm.cancel() }.join()
            runCatching { await(120_000, "the demo chat to go quiet") { !ownChat() || idle() } }
            var deleted = ""
            for (attempt in 1..3) {
                val remover = client.detached()
                deleted = try {
                    remover.post("/api/session/delete", json("session_id" to chat, "scope_key" to scope.session(chat).key)).string("deleted")
                } catch (e: Exception) { "failed:" + e.javaClass.simpleName + ":" + e.message.orEmpty().take(80) } finally { remover.closeNative() }
                if (deleted == chat) break
                delay(5_000)
            }
            if (failure == null) assertEquals("the demo chat " + chat + " is gone", chat, deleted)
        }
    }
}
