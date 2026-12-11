package dev.hermes.android

import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test

/**
 * perf-f's frame evidence, synthetic and deterministic: 300 stored rows scrolled both ways, and 30 s
 * of live words at a token cadence. Both run the real ChatScreen against the real view model with no
 * network; `dumpsys gfxinfo` is read inside the process that draws, so the harness cannot hide frames.
 */
class PerfFDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).readBytes().toString(Charsets.UTF_8)
    }

    private fun publish(tag: String, value: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString(tag, value) })
    }

    /** The frame totals and percentiles `dumpsys gfxinfo` reports, small enough to print in the status line. */
    private fun gfxSummary(raw: String): String {
        fun value(pattern: String) = Regex(pattern).find(raw)?.groupValues?.getOrNull(1)
        return json(
            "janky" to value("Janky frames: (\\d+)")?.toIntOrNull(),
            "janky_pct" to value("Janky frames: \\d+ \\(([\\d.]+)%\\)")?.toDoubleOrNull(),
            "total" to value("Total frames rendered: (\\d+)")?.toIntOrNull(),
            "p50" to value("50th percentile: (\\d+)ms")?.toIntOrNull(),
            "p90" to value("90th percentile: (\\d+)ms")?.toIntOrNull(),
            "p95" to value("95th percentile: (\\d+)ms")?.toIntOrNull(),
            "p99" to value("99th percentile: (\\d+)ms")?.toIntOrNull(),
            "missed_vsync" to value("Number Missed Vsync: (\\d+)")?.toIntOrNull(),
            "slow_ui" to value("Number Slow UI thread: (\\d+)")?.toIntOrNull(),
            "slow_draw" to value("Number Slow issue draw commands: (\\d+)")?.toIntOrNull(),
        ).toString()
    }

    private fun rows(count: Int): List<org.json.JSONObject> = (0 until count).map { i ->
        json(
            "id" to "m$i", "row_id" to (i + 1), "role" to if (i % 2 == 0) "user" else "assistant",
            "content" to "Message $i: " + "the quick brown fox jumps over the lazy dog. ".repeat(2),
            "timestamp" to "2026-12-07T09:00:00Z",
        )
    }

    @Test(timeout = 300_000) fun scroll300Messages() = withClientlessVm(compose) { vm ->
        val stored = rows(300)
        compose.runOnIdle {
            vm.openSyntheticChat("perf-f-scroll", "Perf scroll", json("messages" to JSONArray(stored)), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = stored.mapIndexed { i, row -> Message.from(row, i, "perf-f-scroll") }, projectionReady = true)
            vm.appFlow.update { it.copy(tab = "Chat") }
        }
        compose.setContent { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } } }
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("conversation-transcript").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        Thread.sleep(1_500)
        shell("dumpsys gfxinfo dev.hermes.android.debug reset")
        repeat(18) { step ->
            compose.onNodeWithTag("conversation-transcript").performTouchInput {
                if (step % 2 == 0) swipeDown(durationMillis = 260) else swipeUp(durationMillis = 260)
            }
            compose.waitForIdle()
        }
        publish("perf_gfx_scroll", gfxSummary(shell("dumpsys gfxinfo dev.hermes.android.debug")))
    }

    @Test(timeout = 300_000) fun streamLiveReply30s() = withClientlessVm(compose) { vm ->
        val prompt = json("id" to "u1", "row_id" to 1, "role" to "user", "content" to "Tell me a long story.", "timestamp" to "2026-12-07T09:00:00Z")
        compose.runOnIdle {
            vm.openSyntheticChat("perf-f-stream", "Perf stream", json("messages" to JSONArray().put(prompt)), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(
                messages = listOf(Message.from(prompt, 0, "perf-f-stream")), streamId = "runtime-f", status = "Responding", projectionReady = true,
            )
            vm.appFlow.update { it.copy(tab = "Chat") }
        }
        compose.setContent { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } } }
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("live-reply").fetchSemanticsNodes().isNotEmpty() }
        Thread.sleep(1_000)
        shell("dumpsys gfxinfo dev.hermes.android.debug reset")
        val autoAdvance = compose.mainClock.autoAdvance
        compose.mainClock.autoAdvance = false
        try {
            val piece = "The river turned beneath a pale sky and carried the morning light past the empty bridge. "
            val words = StringBuilder()
            // Ten seconds at 60 Hz of live words: one drawn frame per token, the way a streamed reply lands.
            repeat(600) {
                words.append(piece)
                vm.chatFlow.update { it.copy(liveText = words.toString(), status = "Responding") }
                compose.mainClock.advanceTimeByFrame()
            }
        } finally {
            compose.mainClock.autoAdvance = autoAdvance
        }
        publish("perf_gfx_stream", gfxSummary(shell("dumpsys gfxinfo dev.hermes.android.debug")))
    }
}
