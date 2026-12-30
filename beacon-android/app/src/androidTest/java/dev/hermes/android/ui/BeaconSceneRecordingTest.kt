package dev.hermes.android.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Motion 475 phase 1 real-time evidence: the cold opening and setup forward/back at Full and Still, recorded at the device's own
 * frame rate over synthetic data. Raw gfxinfo dumps and their janky numbers are saved for the report; the 5% target is assessed
 * there because the pooled emulator renders in software.
 */
@RunWith(AndroidJUnit4::class)
class BeaconSceneRecordingTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val args get() = InstrumentationRegistry.getArguments()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    private fun scope() = Scope("https://synthetic.example", "synthetic-owner", "default", nativeProvider = "hermes-dashboard").session("motion-scene")

    private fun rows(): JSONArray = JSONArray().apply {
        repeat(8) { index ->
            put(json("row_id" to 300 + index, "role" to if (index % 2 == 0) "user" else "assistant",
                "content" to "Synthetic motion scene row ${index + 1}.", "timestamp" to 1_764_000_000.0 + index * 30))
        }
    }

    private fun setupState(step: String = "connect") = AppState(
        origin = "https://hermes.example", setupOrigin = "https://hermes.example", setupWizard = true,
        setupStep = step, restoringSession = false, setupComplete = false,
    )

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
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("motion475", "$kind $value") })
    }

    private fun recording(name: String, block: () -> Unit) {
        val path = "/data/local/tmp/motion-475-$name.mp4"
        shell("rm -f $path")
        val recorder = Thread { runCatching { shell("screenrecord --bit-rate 4000000 --time-limit 30 $path") } }.apply {
            isDaemon = true
            start()
        }
        Thread.sleep(800)
        try {
            block()
        } finally {
            Thread.sleep(300)
            shell("pkill -2 screenrecord")
            recorder.join(5_000)
            val bytes = shell("stat -c %s $path").toLongOrNull() ?: 0L
            assertTrue("screenrecord saved $path ($bytes bytes)", bytes > 0)
            report("video=$path", name)
        }
    }

    private fun resetGfx() {
        shell("dumpsys gfxinfo ${app.packageName} reset")
    }

    private fun readGfx(name: String) {
        val raw = shell("dumpsys gfxinfo ${app.packageName}")
        val file = File(app.getExternalFilesDir(null) ?: app.filesDir, "motion-475-gfx-$name.txt")
        file.writeText(raw)
        val total = Regex("""Total frames rendered:\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            ?: error("$name: gfxinfo has no total frames: ${raw.take(400)}")
        val jank = Regex("""Janky frames:\s*(\d+)\s*\(([\d.]+)%\)""").find(raw)
            ?: error("$name: gfxinfo has no janky summary: ${raw.take(400)}")
        val janky = jank.groupValues[1].toInt()
        val percent = if (total > 0) janky * 100.0 / total else jank.groupValues[2].toDouble()
        report("gfx=$name", "total=$total janky=$janky percent=${String.format(java.util.Locale.US, "%.2f", percent)}")
        report("gfxfile=${file.absolutePath}", name)
        assertTrue("$name: no frames measured", total > 0 || name == "opening-still")
    }

    private fun opening(name: String, playMillis: Long) {
        assertFalse("Never replace an active real call", app.calls.state.value.active || app.calls.service != null)
        val target = scope()
        val owner = target.copy(session = "")
        val store = ViewModelStore()
        val raw = json("session_id" to target.session, "profile" to target.profile, "messages" to rows())
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0xFF07151E.toInt())) }
            recording(name) {
                resetGfx()
                scenario.onActivity { activity ->
                    val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                    field(vm, "originGeneration", 100)
                    field(vm, "client", null)
                    field(vm, "cachedOwnerScope", owner)
                    field(vm, "sourceScope", target)
                    val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
                    saved["beacon:${owner.key}"] = target.session
                    flow<AppState>(vm, "_ui").value = AppState(origin = target.origin, authenticated = true, owner = target.owner, profile = target.profile,
                        chatProfile = target.profile, tab = "Beacon", connected = true, loading = false, restoringSession = false,
                        initialChatReady = true, setupComplete = true)
                    flow<ChatState>(vm, "_chat").value = ChatState(sessionId = target.session, title = "Motion scene", raw = raw,
                        messages = raw.rows("messages").mapIndexed { index, row -> Message.from(row, index, target.session) }, projectionReady = true)
                    activity.setContent {
                        NativeLocalization("en") { BeaconTheme { NativeWindowLayout(activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm, coldStart = true) } } } }
                    }
                }
                Thread.sleep(playMillis)
                readGfx(name)
            }
        }
        store.clear()
    }

    private fun setup(name: String, steps: List<String>) {
        val state = mutableStateOf(setupState())
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    NativeLocalization("en") {
                        BeaconTheme(dark = true) {
                            SetupWizardScreen(
                                state = state.value,
                                onProbe = {}, onSignIn = {}, onAdvancePermission = {}, onFinish = {}, onReopen = {}, onCancel = {},
                            )
                        }
                    }
                }
            }
            Thread.sleep(800)
            recording(name) {
                resetGfx()
                steps.forEach { step ->
                    scenario.onActivity { state.value = state.value.copy(setupStep = step) }
                    Thread.sleep(650)
                }
                readGfx(name)
            }
        }
    }

    @Test fun coldOpeningFullRecordsWithGfxinfo() {
        assumeTrue(args.getString("motion475") == "1")
        animations("1") { opening("opening-full", playMillis = 2_000) }
    }

    @Test fun coldOpeningStillSkipsOverlayWithGfxinfo() {
        assumeTrue(args.getString("motion475") == "1")
        animations("0") { opening("opening-still", playMillis = 2_000) }
    }

    @Test fun setupForwardBackFullRecordsWithGfxinfo() {
        assumeTrue(args.getString("motion475") == "1")
        animations("1") {
            setup("setup-full", listOf("signin", "voice-provider", "voice-customize", "voice-provider", "signin"))
        }
    }

    @Test fun setupForwardBackStillSwapsWithGfxinfo() {
        assumeTrue(args.getString("motion475") == "1")
        animations("0") {
            setup("setup-still", listOf("signin", "voice-provider", "voice-customize", "voice-provider", "signin"))
        }
    }
}
