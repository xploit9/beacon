package dev.hermes.android.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.LearningNote
import dev.hermes.android.core.json
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertTrue
import org.junit.Test

/** Device frame counts and PNGs for rows 421 and 424; no client or live Hermes is involved. */
class ChatB7FrameEvidenceTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "chat-b7").apply { mkdirs() } }

    private data class Reading(val window: Int, val platform: Int)

    private fun captureNow(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot for $name" }
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun totalFrames(instrumentation: android.app.Instrumentation, pkg: String): Int {
        val text = instrumentation.uiAutomation.executeShellCommand("dumpsys gfxinfo $pkg").use { out ->
            BufferedReader(InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(out))).readText()
        }
        return Regex("^Total frames rendered: (\\d+)$", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.toInt() ?: -1
    }

    private fun presenceFrames(presence: BeaconPresence, name: String, settleMs: Long, windowMs: Long): Reading {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pkg = instrumentation.targetContext.packageName
        val seen = AtomicInteger()
        // The fixture's presence is a snapshot state, so the test thread can return it to Idle without calling the main thread first.
        val live = mutableStateOf(presence)
        return ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    NativeLocalization("en") { BeaconTheme(dark = true) {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                BeaconPresenceMark("Beacon", live.value, size = 96.dp, description = "Beacon")
                            }
                        }
                    } }
                }
                activity.window.addOnFrameMetricsAvailableListener({ _, _, _ -> seen.incrementAndGet() }, Handler(Looper.getMainLooper()))
            }
            try {
                Thread.sleep(settleMs)
                captureNow(name)
                instrumentation.uiAutomation.executeShellCommand("dumpsys gfxinfo $pkg reset").close()
                seen.set(0)
                Thread.sleep(windowMs)
                val platform = totalFrames(instrumentation, pkg)
                val window = seen.get()
                val line = "presence=${presence.name} window=$window platform=$platform"
                Log.i("CHATB7_FRAMES", line)
                println("CHATB7_FRAMES $line")
                Reading(window, platform)
            } finally {
                // Root review of chat-b7: end the fixture turn back on Idle and wait for the drawing to stop before the
                // scenario closes. Closing while Thinking still animates starved the main-looper sync message (16-minute hang).
                live.value = BeaconPresence.Idle
                val quietBy = SystemClock.elapsedRealtime() + 5_000L
                do {
                    seen.set(0)
                    Thread.sleep(250)
                } while (seen.get() > 0 && SystemClock.elapsedRealtime() < quietBy)
                Thread.sleep(250)
            }
        }
    }

    @Test fun idlePresenceDrawsNoFramesAndCaptures() {
        val reading = presenceFrames(BeaconPresence.Idle, "presence-idle", settleMs = 600, windowMs = 2_500)
        assertTrue("idle draws no window frames: $reading", reading.window == 0)
        assertTrue("the platform counts no idle frames: $reading", reading.platform == 0)
    }

    @Test fun thinkingPresenceDrawsFramesAndCaptures() {
        val reading = presenceFrames(BeaconPresence.Thinking, "presence-thinking", settleMs = 600, windowMs = 1_200)
        assertTrue("thinking swirls live: $reading", reading.window > 0)
        assertTrue("the platform counts thinking frames: $reading", reading.platform > 0)
    }

    @Test fun callPresenceGrowsDrawsFramesAndCaptures() {
        val reading = presenceFrames(BeaconPresence.OnCall, "presence-call", settleMs = 600, windowMs = 1_200)
        assertTrue("the call state keeps drawing its dust: $reading", reading.window > 0)
        assertTrue("the platform counts call frames: $reading", reading.platform > 0)
    }

    @Test fun learnedDustFlightDrawsFramesAndCapturesMidFlight() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pkg = instrumentation.targetContext.packageName
        val seen = AtomicInteger()
        val flightStarted = AtomicLong(0L)
        var hostRef: LearnedDustFlightHost? = null
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity, viewModelFactory {
                    initializer { BeaconViewModel(activity.application as BeaconApplication, SavedStateHandle()) }
                })[BeaconViewModel::class.java]
                val notes = listOf(LearningNote("flight-1", "Skill 'example' created", 1_700_000_000_000L, "skill", json("name" to "example", "action" to "create")))
                activity.setContent {
                    val host = remember { LearnedDustFlightHost() }
                    hostRef = host
                    LaunchedEffect(host.flight.value?.id) {
                        if (host.flight.value != null) flightStarted.set(SystemClock.elapsedRealtime())
                    }
                    NativeLocalization("en") { BeaconTheme(dark = true) {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize()) {
                                Column(Modifier.fillMaxSize()) {
                                    Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Box(Modifier.onGloballyPositioned { host.headerBounds = it.boundsInRoot() }) {
                                            BeaconPresenceMark("Beacon", BeaconPresence.Idle, size = 48.dp, description = "Beacon")
                                        }
                                        Text("  Beacon")
                                    }
                                    Spacer(Modifier.weight(1f))
                                    Box(Modifier.fillMaxWidth().padding(18.dp)) {
                                        CompositionLocalProvider(LocalLearnedDustFlight provides host) {
                                            LearnedCard(notes, vm, null, live = true, maxWidth = 560.dp, tier = MotionTier.Full)
                                        }
                                    }
                                }
                                LearnedDustFlightLayer(host, MotionTier.Full, Modifier.matchParentSize())
                            }
                        }
                    } }
                }
                activity.window.addOnFrameMetricsAvailableListener({ _, _, _ -> seen.incrementAndGet() }, Handler(Looper.getMainLooper()))
            }
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            while (flightStarted.get() == 0L && SystemClock.elapsedRealtime() < deadline) Thread.sleep(10)
            assertTrue("the live Learned card starts its Full-motion flight", flightStarted.get() > 0L)
            instrumentation.uiAutomation.executeShellCommand("dumpsys gfxinfo $pkg reset").close()
            val startFrames = seen.get()
            Thread.sleep(260)
            captureNow("learned-flight")
            while ((hostRef?.flight?.value != null) && SystemClock.elapsedRealtime() < deadline) Thread.sleep(16)
            val elapsed = SystemClock.elapsedRealtime() - flightStarted.get()
            val window = seen.get() - startFrames
            val platform = totalFrames(instrumentation, pkg)
            val line = "flight elapsed=${elapsed}ms window=$window platform=$platform cleared=${hostRef?.flight?.value == null}"
            Log.i("CHATB7_FRAMES", line)
            println("CHATB7_FRAMES $line")
            assertTrue("the 0.9 s flight drew frames: $line", window > 0)
            assertTrue("the platform counted flight frames: $line", platform > 0)
            assertTrue("the flight clears after its 0.9 s window: $line", hostRef?.flight?.value == null)
            assertTrue("the flight duration is near 0.9 s: $line", elapsed in 700L..1_800L)
            scenario.onActivity { it.setContent {} }
            Thread.sleep(250)
        }
    }
}
