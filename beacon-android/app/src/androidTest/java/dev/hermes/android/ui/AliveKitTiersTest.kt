package dev.hermes.android.ui

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The motion tiers as frames, not as prose (round 3, ideas 320, 321 and 322).
 *
 * The kit's looping parts hold a frame clock only on the Full tier, so "Calm and Still draw no frames when idle" is a claim about
 * the window that the platform can count. This probes it the way the repo's other frames probe does: real time on the
 * software-rendered emulator, an [Window.OnFrameMetricsAvailableListener] for the window, and `dumpsys gfxinfo` reset and read
 * around a quiet window. The Full tier is the positive control: if the meter could not see motion it would read zero there too.
 *
 * Nothing here sets the tier on the device. The parts take their [MotionTier] as a parameter, so each test draws the tier it names.
 */
class AliveKitTiersTest {
    @Before fun prepare() {
        runBlocking { ApplicationProvider.getApplicationContext<BeaconApplication>().readTranslations("ar") }
    }

    /** The frames the window drew and the frames the platform counted for the app, both over the measured window. */
    private data class Reading(val window: Int, val platform: Int, val duringCycle: Int)

    /**
     * Draws the kit's looping parts at [tier], reads the frames drawn in the first [cycleMs] while the tier's one cycle runs, then
     * lets the screen settle for [settleMs], resets the platform's counter and counts what the next [windowMs] drew.
     */
    private fun framesAt(tier: MotionTier, working: Boolean, cycleMs: Long, settleMs: Long, windowMs: Long): Reading {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pkg = instrumentation.targetContext.packageName
        val seen = AtomicInteger()
        return ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    BeaconTheme(dark = true, skin = "default") {
                        NativeLocalization("en") {
                            Surface(Modifier.fillMaxSize()) {
                                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                        GoldThread(working = working, tier = tier, modifier = Modifier.width(120.dp))
                                        TypingDots(working = working, tier = tier)
                                        BeaconWorkingRing(28.dp, working = working, tier = tier)
                                        BeaconDustMark(48.dp)
                                        BeaconDustMarkIdle(48.dp)
                                    }
                                    StatusDot(BeaconState.Working, live = working, tier = tier)
                                    ScheduleRunStrip(json("runs" to JSONArray().put(json("end_reason" to "cron_complete")).put(json("end_reason" to "cron_incomplete_no_output")).put(json("is_active" to true))))
                                    Spark(listOf(1L, 4L, 2L))
                                }
                            }
                        }
                    }
                }
                activity.window.addOnFrameMetricsAvailableListener({ _, _, _ -> seen.incrementAndGet() }, Handler(Looper.getMainLooper()))
            }
            Thread.sleep(cycleMs)
            val duringCycle = seen.get()
            Thread.sleep(settleMs)
            // The platform's own counter starts at the reset, so it covers this settle and the measured window and nothing else.
            instrumentation.uiAutomation.executeShellCommand("dumpsys gfxinfo $pkg reset").close()
            Thread.sleep(500)
            seen.set(0)
            Thread.sleep(windowMs)
            val platform = totalFrames(instrumentation, pkg)
            val window = seen.get()
            val line = "tier=$tier working=$working cycle=$duringCycle window=$window platform=$platform"
            println("ALIVEKIT_FRAMES $line")
            Log.i("ALIVEKIT_FRAMES", line)
            // A Full-tier loop asks for a frame for ever, and closing the scenario waits for an idle main looper. Clear the screen
            // so the clocks stop and the scenario can be closed; the reading above is already taken.
            scenario.onActivity { it.setContent { } }
            Thread.sleep(300)
            Reading(window, platform, duringCycle)
        }
    }

    /** `Total frames rendered` from the platform's own gfxinfo summary, or -1 when the line is missing. */
    private fun totalFrames(instrumentation: android.app.Instrumentation, pkg: String): Int {
        val text = instrumentation.uiAutomation.executeShellCommand("dumpsys gfxinfo $pkg").use { out ->
            BufferedReader(InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(out))).readText()
        }
        return Regex("^Total frames rendered: (\\d+)$", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.toInt() ?: -1
    }

    /** Full is the control: a loop that keeps working keeps drawing. If this reads zero the meter, not the app, is broken. */
    @Test
    fun theFullTierKeepsDrawingWhileItWorks() {
        val reading = framesAt(MotionTier.Full, working = true, cycleMs = 500, settleMs = 500, windowMs = 1_500)
        assertTrue("the meter reads frames at all: $reading", reading.duringCycle > 0)
        assertTrue("a Full-tier loop keeps drawing: $reading", reading.window > 0)
        assertTrue("and the platform counts them too: $reading", reading.platform > 0)
    }

    /** Still: nothing moves at all, so the window draws nothing for three seconds while every part says it is working. */
    @Test
    fun theStillTierDrawsNoFramesWhileItWorks() {
        val reading = framesAt(MotionTier.Still, working = true, cycleMs = 500, settleMs = 500, windowMs = 3_000)
        assertEquals("Still draws no frame while it works: $reading", 0, reading.window)
        assertEquals("and the platform counts none: $reading", 0, reading.platform)
    }

    /** Calm: the one cycle is real feedback, and after it the screen is still - measured on the same screen, not on a new one. */
    @Test
    fun theCalmTierPlaysOneCycleAndThenHoldsStill() {
        val reading = framesAt(MotionTier.Calm, working = true, cycleMs = 800, settleMs = BeaconMotion.Breath + 1_200L, windowMs = 3_000)
        assertTrue("Calm plays its one cycle: $reading", reading.duringCycle > 0)
        assertEquals("and then draws nothing: $reading", 0, reading.window)
        assertEquals("the platform agrees: $reading", 0, reading.platform)
    }

    /** At rest nothing animates even on Full: the same parts with nothing to say draw not one frame. */
    @Test
    fun idlePartsDrawNoFramesEvenOnTheFullTier() {
        val reading = framesAt(MotionTier.Full, working = false, cycleMs = 500, settleMs = 500, windowMs = 3_000)
        assertEquals("an idle kit draws no frame: $reading", 0, reading.window)
        assertEquals("and the platform counts none: $reading", 0, reading.platform)
    }
}
