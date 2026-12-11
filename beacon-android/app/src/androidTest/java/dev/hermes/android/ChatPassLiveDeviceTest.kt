package dev.hermes.android

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.core.json
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * chat-pass live proof: a real memory write in the demo Hermes reaches the chat as a quiet line, and reopening the chat draws
 * the same line from the plugin's durable per-session record. The demo sign-in is staged by demo-fixture.py; every chat this
 * test makes is synthetic and deleted before it ends.
 */
class ChatPassLiveDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()

    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val args get() = InstrumentationRegistry.getArguments()
    private val current = AtomicReference<BeaconActivity?>()
    private val callback = ActivityLifecycleCallback { activity, stage ->
        if (activity is BeaconActivity && stage == Stage.RESUMED) current.set(activity) else if (activity is BeaconActivity && stage == Stage.STOPPED && current.get() === activity) current.set(null)
    }
    private val vm get() = requireNotNull(current.get()) { "BeaconActivity has not started" }.let { activity ->
        BeaconActivity::class.java.getDeclaredField("vm").apply { isAccessible = true }.get(activity) as BeaconViewModel
    }

    @Before fun open() { ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(callback) }
    @After fun close() { ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(callback) }

    private fun waitFor(what: String, timeoutMs: Long, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition() && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
        assertTrue(what, condition())
    }

    private fun capture(vm: BeaconViewModel, name: String) {
        // State reaches the VM a frame before the row is drawn: settle so the capture shows the line, not the frame before it.
        Thread.sleep(1_500)
        val bitmap = automation.takeScreenshot() ?: return
        val directory = File(app.getExternalFilesDir(null), "chat-pass").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val notes = vm.chat.value.learningNotes.joinToString(" | ") { "${it.kind}:${it.text}" }
        File(directory, "$name.txt").writeText("session=${vm.chat.value.sessionId}\nnotes=$notes\n")
    }

    @Test(timeout = 600_000) fun aMemoryLineIsDrawnLiveAndAfterTheChatReopens() = runBlocking<Unit> {
        assumeTrue("Requires the coordinator's staged demo sign-in", args.getString("beaconLiveService") == "1")
        ActivityScenario.launch(BeaconActivity::class.java).use {
            waitFor("Beacon signed in", 180_000) {
                current.get() != null && vm.client != null && vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.loading && !vm.ui.value.restoringSession
            }
            withContext(Dispatchers.Main.immediate) { vm.awaitSelection() }
            val previous = vm.chat.value.sessionId
            withContext(Dispatchers.Main.immediate) {
                vm.newChat(json("title" to "Chat pass " + UUID.randomUUID().toString().take(8),
                    "request_id" to "chat-pass-" + UUID.randomUUID(),
                    "model" to "command-code/deepseek-deepseek-v4.1-flash", "model_provider" to "custom:opencodex"))
            }.join()
            waitFor("the synthetic chat opens", 120_000) {
                vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous &&
                    vm.chat.value.projectionReady && !vm.ui.value.newChatOpening
            }
            val chat = vm.chat.value.sessionId
            val marker = "CHATPASS_" + UUID.randomUUID().toString().replace("-", "")
            val prompt = "Use the memory tool exactly once to add this synthetic preference: '$marker = teal'. " +
                "Do not use any other tool. Then reply with exactly DONE."
            try {
                withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(prompt)); vm.send() }.join()
                waitFor("the memory write's quiet line", 240_000) {
                    vm.chat.value.sessionId == chat && vm.chat.value.learningNotes.any { it.kind in setOf("memory", "skill") }
                }
                val note = vm.chat.value.learningNotes.first { it.kind in setOf("memory", "skill") }
                capture(vm, "live-chat-pass")
                // A new chat, then the old one: the line is read back from the plugin's per-session record (not left in memory).
                withContext(Dispatchers.Main.immediate) {
                    vm.newChat(json("title" to "Chat pass away " + UUID.randomUUID().toString().take(6),
                        "request_id" to "chat-pass-away-" + UUID.randomUUID(),
                        "model" to "command-code/deepseek-deepseek-v4.1-flash", "model_provider" to "custom:opencodex"))
                }.join()
                waitFor("the away chat opens", 120_000) { vm.chat.value.sessionId != chat && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
                val away = vm.chat.value.sessionId
                try {
                    withContext(Dispatchers.Main.immediate) { vm.selectSession(chat) }
                    waitFor("the line after reopen", 120_000) {
                        vm.chat.value.sessionId == chat && vm.chat.value.projectionReady &&
                            vm.chat.value.learningNotes.any { it.id == note.id && it.text == note.text }
                    }
                    capture(vm, "reopened-chat-pass")
                } finally {
                    runCatching { withContext(Dispatchers.Main.immediate) { vm.conversationAction(away, "/api/session/delete", done = "Deleted") }.join() }
                }
            } finally {
                runCatching { withContext(Dispatchers.Main.immediate) { vm.conversationAction(chat, "/api/session/delete", done = "Deleted") }.join() }
            }
        }
    }
}
