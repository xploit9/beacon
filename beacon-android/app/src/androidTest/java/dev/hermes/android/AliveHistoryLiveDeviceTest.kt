package dev.hermes.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Disposable synthetic chat on the exclusively leased demo. */
class AliveHistoryLiveDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()

    @Test(timeout = 600_000) fun runningChatAppearsInHistoryAndSettles() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        if (!vm.ui.value.connected) runBlocking { compose.runOnIdle { vm.connect(signIn.origin) }.join() }
        compose.waitUntil(180_000) { vm.ui.value.connected && vm.client != null && !vm.ui.value.restoringSession }
        runBlocking { withContext(Dispatchers.Main.immediate) { vm.awaitSelection() } }
        compose.runOnIdle { vm.tab("Chat") }
        if (vm.client == null) runBlocking { compose.runOnIdle { vm.connect(signIn.origin) }.join() }
        compose.waitUntil(90_000) { vm.ui.value.connected && vm.client != null && !vm.ui.value.restoringSession }
        val previous = vm.chat.value.sessionId
        val token = UUID.randomUUID().toString()
        val client = checkNotNull(vm.client).detached()
        var id = ""
        try {
            runBlocking { compose.runOnIdle { vm.newChat(json("title" to "Synthetic history $token", "request_id" to "alive-history-$token")) }.join() }
            compose.waitUntil(120_000) { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            id = vm.chat.value.sessionId
            runBlocking { compose.runOnIdle { vm.composer(TextFieldValue("Write a short fictional story about a blue lighthouse. Do not use tools.")); vm.send() }.join() }
            compose.runOnIdle { vm.toggleSessions(true) }
            compose.waitUntil(120_000) { vm.workingChats.value.values.any { it.containsKey(id) } }
            compose.waitUntil(30_000) { runCatching { compose.onNodeWithTag("history-row:$id").performScrollTo().assertTextContains("Thinking…") }.isSuccess }
            compose.waitUntil(240_000) { vm.workingChats.value.values.none { it.containsKey(id) } }
            compose.waitUntil(30_000) { runCatching { compose.onNodeWithTag("history-row:$id").performScrollTo().assert(!hasText("Thinking", substring = true)) }.isSuccess }
        } finally {
            try {
                if (id.isBlank()) id = vm.chat.value.sessionId.takeIf { it.isNotBlank() && it != previous }.orEmpty()
                if (id.isNotBlank()) {
                    compose.waitUntil(240_000) { vm.workingChats.value.values.none { it.containsKey(id) } && vm.chat.value.streamId.isBlank() }
                    val result = runBlocking { client.call("/api/session/delete", method = "POST", data = json("session_id" to id, "scope_key" to client.scope.session(id).key)) }
                    assertTrue("Synthetic chat deletion was not confirmed", result.optString("deleted") == id)
                }
            } finally { client.closeNative() }
        }
    }
}
