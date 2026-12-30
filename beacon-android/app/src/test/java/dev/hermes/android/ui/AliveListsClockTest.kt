package dev.hermes.android.ui

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * The counting marks' clock (round 3, rows 359, 363 and 366; Root review, 15 Dec): a countdown and a run clock step in real time on a
 * delay and never on a frame clock, and every screen that draws one asks this clock instead of freezing the time it was read at.
 */
class AliveListsClockTest {
    /** Both marks step by the wall clock, a minute for a countdown and a second for a run clock, under a virtual clock here. */
    @Test fun theCountingClockStepsInRealTime() = runTest {
        val start = Instant.parse("2026-12-15T09:00:00Z")
        val wall = { start.plusMillis(testScheduler.currentTime) }
        suspend fun steps(stepMs: Long): List<Long> {
            val read = nowEvery(stepMs, wall).take(3).toList()
            return listOf(0L, read[1].toEpochMilli() - read[0].toEpochMilli(), read[2].toEpochMilli() - read[0].toEpochMilli())
        }
        assertEquals("a countdown steps a minute at a time", listOf(0L, 60_000L, 120_000L), steps(BeaconMinuteMs))
        assertEquals("a run clock steps a second at a time", listOf(0L, 1_000L, 2_000L), steps(BeaconSecondMs))
        assertEquals("the first value arrives at once, before any delay", 1, nowEvery(BeaconMinuteMs, wall).take(1).toList().size)
    }

    /** The drawer and every list that counts ask the clock: a frozen read is the bug the review found in all of them. */
    @Test fun everyScreenThatCountsAsksTheClock() {
        for (name in listOf("SidebarNavigation.kt", "TasksScreen.kt", "ThreadSchedules.kt", "NativeBotMode.kt")) {
            val source = source(name)
            assertTrue("$name counts on the clock", source.contains("rememberNowEvery("))
            assertFalse("$name does not freeze the time its list was read at", source.contains("remember(crons) { java.time.Instant.now() }"))
        }
        assertFalse(
            "the drawer's mark is not frozen",
            source("SidebarNavigation.kt").contains("remember(scheduleJobs) { drawerScheduleMark"),
        )
    }

    /** The run clock counts on every tier and never reads a frame clock: under Still a running task must not look hung. */
    @Test fun theRunClockNeverReadsAFrameClock() {
        val source = source("AliveLists.kt")
        assertTrue("the run clock steps on the delay clock", source.contains("rememberNowEvery(BeaconSecondMs)"))
        assertFalse("no frame clock drives a counting mark", source.contains("rememberBeaconClock"))
    }

    /** Both header rows word their span in Beacon's language: no phone-locale span survives in either. A device row says it with 394's chip. */
    @Test fun noRowWordsItsSpanInThePhonesLanguage() {
        for ((path, words) in listOf("src/main/java/dev/hermes/android/ui/BeaconSettings.kt" to "deviceSeenChip(", "src/main/java/dev/hermes/android/updates/UpdateScreen.kt" to "agoText(")) {
            val source = File(appRoot(), path).readText(Charsets.UTF_8)
            assertFalse("$path does not read the phone's relative span", source.contains("getRelativeTimeSpanString"))
            assertTrue("$path words the span itself", source.contains(words))
        }
    }

    private fun source(name: String): String =
        File(appRoot(), "src/main/java/dev/hermes/android/ui/$name").readText(Charsets.UTF_8)

    /** The app module: the first folder above the working directory that carries the shipped catalog. */
    private fun appRoot(): File {
        var dir = File("").absoluteFile
        while (dir.parentFile != null && !File(dir, "src/main/assets/native-locales.json").isFile) dir = dir.parentFile
        return dir
    }
}
