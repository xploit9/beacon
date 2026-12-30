package dev.hermes.android

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Opt-in, isolated demo: the process event must reach the same stream as its owning chat. */
class BackgroundProcessEventsLiveTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()

    @Test(timeout = 360_000) fun terminalOutputReachesTheOwningChat() = runBlocking<Unit> {
        assumeTrue("Opt in with device-test.py --isolated --arg beaconLiveService=1", InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        lateinit var vm: BeaconViewModel
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        withTimeout(120_000) { while (!(vm.ui.value.connected && vm.client != null && !vm.ui.value.restoringSession)) delay(100) }
        val tag = UUID.randomUUID().toString().take(8)
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) {
            vm.newChat(json("title" to "Synthetic process $tag", "request_id" to "bg-events-$tag",
                "model" to "command-code/deepseek/deepseek-v4.1-flash", "model_provider" to "opencodex"))
        }.join()
        withTimeout(60_000) { while (!(vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening)) delay(100) }
        val session = vm.chat.value.sessionId
        val seen = CompletableDeferred<Boolean>()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            vm.backgroundHelperEvents.collect { (scope, event) ->
                if (scope.session == session && event.string("event") == "agent.terminal.output" && event.string("process_id").isNotBlank()) seen.complete(true)
            }
        }
        try {
            val prompt = "Run a background terminal process using background=true. The command is: sh -c 'echo synthetic-$tag; sleep 2; echo synthetic-done-$tag'. Do not wait for it; reply briefly."
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(prompt)); vm.send() }.join()
            assertTrue(withTimeout(180_000) { seen.await() })
        } finally { watcher.cancelAndJoin() }
    }
}
