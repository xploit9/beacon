package dev.hermes.android

import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.ui.BackgroundActivityItem
import dev.hermes.android.ui.fetchBackgroundActivity
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Sheet-open-to-rows on the demo, for the before/after comparison: the same synthetic chat runs `sleep 900`, then the
 * strip is tapped and the time until the process row offers its Stop is measured on the first and a later open.
 * Opt-in: `device-test.py --isolated --arg beaconLiveService=1` with the demo sign-in staged.
 */
class BackgroundActivityTimingTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    private fun status(key: String, value: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString(key, value) })
    }

    private fun openAndTime(id: String): Long {
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("chat-activity-strip").fetchSemanticsNodes().isNotEmpty() }
        val start = SystemClock.elapsedRealtime()
        compose.onNodeWithTag("chat-activity-strip").performClick()
        compose.waitUntil(60_000) {
            compose.onAllNodesWithTag("chat-activity-sheet").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("chat-activity-stop-$id").fetchSemanticsNodes().isNotEmpty()
        }
        return SystemClock.elapsedRealtime() - start
    }

    @Test(timeout = 480_000) fun sheetOpenToRunningRowsOnTheDemo() = runBlocking<Unit> {
        assumeTrue("Opt-in: device-test.py --isolated --arg beaconLiveService=1",
            InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        require(app.packageName.endsWith(".debug"))
        lateinit var vm: BeaconViewModel
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        withTimeout(120_000) { while (!(vm.ui.value.connected && vm.client != null && !vm.ui.value.restoringSession)) delay(100) }
        val tag = UUID.randomUUID().toString().take(6)
        val title = "Background timing $tag"
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) {
            vm.newChat(json("title" to title, "request_id" to "background-timing-$tag",
                "model" to "command-code/deepseek/deepseek-v4.1-flash", "model_provider" to "opencodex"))
        }.join()
        withTimeout(60_000) { while (!(vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening)) delay(100) }
        val session = vm.chat.value.sessionId
        val profile = vm.ui.value.profile
        val client = requireNotNull(vm.client)
        val prompt = "Run this exact shell command as a background process with the terminal tool, background=true: sleep 900. " +
            "Do not run it in the foreground. Do not wait on it. Reply with the process id only."
        withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(prompt)); vm.send() }.join()
        var item: BackgroundActivityItem? = null
        withTimeout(240_000) {
            while (item == null) {
                if (vm.chat.value.streamId.isBlank() && vm.chat.value.uncertain.isBlank()) {
                    item = fetchBackgroundActivity(client, profile, session).items.firstOrNull {
                        it.id.startsWith("process:") && it.title.contains("sleep 900") && it.running
                    }
                }
                if (item == null) delay(2_000)
            }
        }
        val target = requireNotNull(item)
        withTimeout(60_000) { while (vm.chat.value.streamId.isNotBlank()) delay(200) }
        val first = openAndTime(target.id)
        status("timing_first_open_ms", first.toString())
        compose.onNodeWithTag("chat-activity-close").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("chat-activity-sheet").fetchSemanticsNodes().isEmpty() }
        delay(800)
        val second = openAndTime(target.id)
        status("timing_second_open_ms", second.toString())
        status("timing_session", session)
        status("timing_process", target.id)
        status("timing_package", app.packageName)
        val dir = app.getExternalFilesDir("bg-timing") ?: app.filesDir
        dir.mkdirs()
        File(dir, "timing.json").writeText(JSONObject().put("first_open_ms", first).put("second_open_ms", second)
            .put("session", session).put("process", target.id).put("package", app.packageName).toString())
        status("timing_recorded", "true")
    }
}
