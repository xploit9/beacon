package dev.hermes.android.ui

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.voice.CallState
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Motion 475 phase 2 real-time evidence for the calls area: chat -> call -> View chat -> call -> chat,
 * at Full and Still on the phone and unfolded. Synthetic rows and synthetic call state only.
 *
 * The activity is launched directly because ActivityScenario.onActivity waits for the main looper to go idle, which does
 * not happen while the Full-tier presence loop is drawing on the software-rendered pool emulator. Call state flows are
 * thread-safe, so the scene drives them directly, and screenrecord stops itself at a fixed window instead of pkill.
 */
@RunWith(AndroidJUnit4::class)
class CallSceneRecordingTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val args get() = InstrumentationRegistry.getArguments()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    @Suppress("UNCHECKED_CAST")
    private fun callFlow(): MutableStateFlow<CallState> = app.calls.javaClass.getDeclaredField("_state")
        .apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>

    private fun scope() = Scope("https://synthetic.example", "synthetic-owner", "default", nativeProvider = "hermes-dashboard").session("motion-calls")

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    private fun report(kind: String, value: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("motion475p2", "$kind $value") })
    }

    /** screenrecord stops itself at [seconds]; waiting for that keeps the file complete and leaves no stray capture behind. */
    private fun recording(name: String, seconds: Int, block: () -> Unit) {
        val path = "/data/local/tmp/motion-475-p2-calls-$name.mp4"
        shell("rm -f $path")
        val recorder = Thread { runCatching { shell("screenrecord --bit-rate 4000000 --time-limit $seconds $path") } }.apply {
            isDaemon = true
            start()
        }
        Thread.sleep(800)
        val started = SystemClock.elapsedRealtime()
        val outcome = runCatching { block() }
        val used = SystemClock.elapsedRealtime() - started
        val window = seconds * 1000L - 800L
        if (outcome.isSuccess) {
            assertTrue("$name: the ${seconds}s recording window must cover its ${used}ms sequence", used < window)
            recorder.join((window - used).coerceAtLeast(0L) + 10_000L)
            val bytes = shell("stat -c %s $path").toLongOrNull() ?: 0L
            assertTrue("screenrecord saved $path ($bytes bytes)", bytes > 0)
            report("video=$path", name)
        } else recorder.join(3_000L)
        outcome.getOrThrow()
    }

    private fun resetGfx() = shell("dumpsys gfxinfo ${app.packageName} reset")

    private fun readGfx(name: String) {
        val raw = shell("dumpsys gfxinfo ${app.packageName}")
        val file = File(app.getExternalFilesDir(null) ?: app.filesDir, "motion-475-p2-calls-gfx-$name.txt")
        file.writeText(raw)
        val total = Regex("""Total frames rendered:\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            ?: error("$name: gfxinfo has no total frames: ${raw.take(400)}")
        val jank = Regex("""Janky frames:\s*(\d+)\s*\(([\d.]+)%\)""").find(raw)
            ?: error("$name: gfxinfo has no janky summary: ${raw.take(400)}")
        val janky = jank.groupValues[1].toInt()
        val percent = if (total > 0) janky * 100.0 / total else jank.groupValues[2].toDouble()
        report("gfx=$name", "total=$total janky=$janky percent=${String.format(java.util.Locale.US, "%.2f", percent)}")
        report("gfxfile=${file.absolutePath}", name)
        assertTrue("$name: no frames measured", total > 0)
    }

    private data class WindowOverride(val size: String?, val density: String?)

    private fun readWindowOverride(): WindowOverride {
        val size = Regex("""Override size:\s*(\d+x\d+)""").find(shell("wm size"))?.groupValues?.get(1)
        val density = Regex("""Override density:\s*(\d+)""").find(shell("wm density"))?.groupValues?.get(1)
        return WindowOverride(size, density)
    }

    private fun applyWindow(wide: Boolean) {
        if (wide) {
            shell("wm size 2172x2352")
            shell("wm density 480")
        } else {
            shell("wm size reset")
            shell("wm density reset")
        }
        Thread.sleep(900)
    }

    private fun restoreWindow(prior: WindowOverride) {
        shell(if (prior.size != null) "wm size ${prior.size}" else "wm size reset")
        shell(if (prior.density != null) "wm density ${prior.density}" else "wm density reset")
        Thread.sleep(400)
    }

    private fun labelled(label: String): AccessibilityNodeInfo? {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        automation.rootInActiveWindow?.let(queue::add)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
        }
        return null
    }

    private fun clickByLabel(label: String, timeoutMs: Long = 10_000L): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        do {
            var target: AccessibilityNodeInfo? = labelled(label)
            while (target != null) {
                if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                target = target.parent
            }
            Thread.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return false
    }

    /** The software-rendered pool emulator can take more than one frame to show a new scene; poll its labelled control. */
    private fun waitForLabel(label: String, timeoutMs: Long = 15_000L): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (labelled(label) != null) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun scene(name: String, wide: Boolean, phoneAction: Boolean, block: () -> Unit) {
        assertFalse("Never replace an active real call", app.calls.state.value.active || app.calls.service != null)
        val prior = readWindowOverride()
        applyWindow(wide)
        val target = scope()
        val store = ViewModelStore()
        val raw = json("session_id" to target.session, "profile" to target.profile, "messages" to JSONArray())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            val activity = instrumentation.startActivitySync(
                Intent(instrumentation.targetContext, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as ComponentActivity
            try {
                lateinit var calls: MutableStateFlow<CallState>
                instrumentation.runOnMainSync {
                    activity.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0xFF07151E.toInt()))
                    calls = callFlow()
                    val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                    field(vm, "originGeneration", 100)
                    field(vm, "client", null)
                    field(vm, "sourceScope", target)
                    flow<AppState>(vm, "_ui").value = AppState(origin = target.origin, authenticated = true, owner = target.owner, profile = target.profile,
                        chatProfile = target.profile, tab = "Chat", connected = false, loading = false, restoringSession = false, initialChatReady = true)
                    flow<ChatState>(vm, "_chat").value = ChatState(sessionId = target.session, title = "Motion calls", raw = raw, messages = emptyList(), projectionReady = true)
                    activity.setContent {
                        NativeLocalization("en") {
                            BeaconTheme {
                                NativeWindowLayout(activity) {
                                    CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) {
                                        BeaconScene(Modifier.fillMaxSize()) {
                                            Box(Modifier.fillMaxSize()) { ChatScreen(vm) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Thread.sleep(1_000)
                val activeCall = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-p2-calls", conversationScope = target)
                recording(name, seconds = if (phoneAction) 35 else 20) {
                    resetGfx()
                    Thread.sleep(500)
                    calls.value = activeCall
                    assertTrue("$name: call controls never appeared", waitForLabel("End call"))
                    Thread.sleep(700)
                    if (phoneAction) {
                        assertTrue("$name: View chat control was not clickable", clickByLabel("View chat"))
                        assertTrue("$name: Return to call did not appear", waitForLabel("Return to call"))
                        Thread.sleep(700)
                        assertTrue("$name: Return to call control was not clickable", clickByLabel("Return to call"))
                        assertTrue("$name: call controls did not return", waitForLabel("View chat"))
                        Thread.sleep(700)
                    }
                    calls.value = CallState()
                    Thread.sleep(1_000)
                    if (phoneAction) {
                        calls.value = activeCall
                        assertTrue("$name: call controls did not return for hang-up", waitForLabel("View chat"))
                        Thread.sleep(700)
                        assertTrue("$name: View chat control was not clickable for hang-up", clickByLabel("View chat"))
                        assertTrue("$name: View chat did not show before hang-up", waitForLabel("Return to call"))
                        Thread.sleep(700)
                        calls.value = CallState()
                        Thread.sleep(1_000)
                    }
                    block()
                    readGfx(name)
                }
            } finally {
                runCatching { instrumentation.runOnMainSync { activity.finishAndRemoveTask() } }
                Thread.sleep(500)
            }
        } finally {
            runCatching { callFlow().value = CallState() }
            runCatching { store.clear() }
            restoreWindow(prior)
        }
    }

    @Test fun phoneFullRecordsChatCallViewChatAndBack() {
        assumeTrue(args.getString("motion475p2") == "1")
        animations("1") { scene("phone-full", wide = false, phoneAction = true) {} }
    }

    @Test fun phoneStillRecordsChatCallViewChatAndBack() {
        assumeTrue(args.getString("motion475p2") == "1")
        animations("0") { scene("phone-still", wide = false, phoneAction = true) {} }
    }

    @Test fun unfoldedFullRecordsChatCallAndBack() {
        assumeTrue(args.getString("motion475p2") == "1")
        animations("1") { scene("unfolded-full", wide = true, phoneAction = false) {} }
    }

    @Test fun unfoldedStillRecordsChatCallAndBack() {
        assumeTrue(args.getString("motion475p2") == "1")
        animations("0") { scene("unfolded-still", wide = true, phoneAction = false) {} }
    }
}
