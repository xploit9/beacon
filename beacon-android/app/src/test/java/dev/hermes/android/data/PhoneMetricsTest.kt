package dev.hermes.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture

/**
 * 204: the phone keeps its own week — the radio time, the bytes, the time awake, the jobs and the cold starts of each day — because every battery
 * and startup number used to need adb on a cable. The store is the part with a rule the owner relies on: seven days, no more, and
 * a launch is milliseconds on the day it happened. The radio stretch is the modem's own notion (a tail after the last byte), and a
 * socket on Wi-Fi is never modem time. The week lives in memory behind one lock and one background thread writes it, so two callers
 * never lose each other's counts.
 */
class PhoneMetricsTest {
    private val directory = Files.createTempDirectory("phone-metrics").toFile()
    private val file = File(directory, "phone-metrics.json")
    private val store = DayStore(file)
    private val noon = 1_797_000_000_000L
    private var now = noon

    private fun day(number: Int) = "2026-12-0$number"

    /** Noon of one day, so a change lands on the day the test is about. */
    private fun midday(day: String): Long =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).parse("$day 12:00")!!.time

    /** A ledger that writes as soon as it can, so every read here sees what was counted. */
    private fun ledger(gapMillis: Long = 0L, clock: () -> Long = { now }) = DayLedger(store, gapMillis, clock)

    private fun meter(ledger: DayLedger, mobile: () -> Boolean = { true }, counted: () -> Long? = { null }) =
        PhoneMeter(ledger, mobile, { now }, counted)

    @Test fun `a launch seen again after midnight keeps its first day`() {
        val ledger = ledger()
        val meter = meter(ledger)
        val first = ColdStart(at = 123_000_000L, millis = 240L)
        val next = ColdStart(at = 456_000_000L, millis = 380L)
        meter.launch(first, midday(day(1)))
        meter.launch(first, midday(day(2)))
        meter.launch(next, midday(day(2)))
        ledger.flush().get(5, TimeUnit.SECONDS)

        assertEquals(listOf(listOf(first), listOf(next)), ledger.read().map(DayMeasure::coldStarts))

        val previouslyCountedTwice = listOf(
            DayMeasure(day(1), coldStarts = listOf(first)),
            DayMeasure(day(2), coldStarts = listOf(first, next)),
        )
        assertEquals(2, measuredPhone(previouslyCountedTwice, day(2)).coldStarts)
    }

    @Test fun `the first measurement follows the stored read and cold start batch`() {
        val date = day(1)
        val launch = ColdStart(at = 123_000_000L, millis = 240L)
        store.write(listOf(DayMeasure(date, radioMillis = 600L)))
        val ledger = ledger()
        val meter = meter(ledger)
        val first = CompletableFuture<PhoneMeasurement>()

        ledger.initializeStarts(load = { meter.launch(launch, midday(date)) }, ready = {
            first.complete(meter.measurement(midday(date)))
        })

        val snapshot = first.get(5, TimeUnit.SECONDS)
        assertEquals(600L, snapshot.radioMillis)
        assertEquals(1, snapshot.coldStarts)
        assertEquals(240L, snapshot.medianStartMillis)
    }

    @Test fun `it keeps the last seven days and no more`() {
        val ledger = ledger()
        for (number in 1..9) ledger.record(midday(day(number))) { _, _ -> DayMeasure(day(number)) }

        ledger.flush().get(5, TimeUnit.SECONDS)
        val days = ledger.read()

        assertEquals(7, days.size)
        assertEquals(listOf(3, 4, 5, 6, 7, 8, 9).map(::day), days.map(DayMeasure::day))
    }

    @Test fun `the oldest day goes as the newest is written, and takes its figures with it`() {
        val ledger = ledger()
        ledger.record(midday(day(1))) { _, _ -> DayMeasure(day(1), radioMillis = 60_000L) }
        for (number in 2..8) ledger.record(midday(day(number))) { _, _ -> DayMeasure(day(number)) }
        ledger.flush().get(5, TimeUnit.SECONDS)

        val days = store.read(day(8))
        assertEquals(7, days.size)
        assertTrue("the eighth day still holds the first", days.none { it.day == day(1) })
        assertEquals("the dropped day took its sixty seconds with it", 0L, days.sumOf(DayMeasure::radioMillis))
        // A day is a whole date, so a store read twice keeps exactly what was written.
        assertEquals(days, store.read(day(8)))
    }

    @Test fun `radio time runs from the first word to the last plus the modem's tail`() {
        val spans = RadioSpans()

        assertNull(spans.spoke(1_000L))
        // Every later word lands inside the tail the last one left open, so the modem never went back to sleep.
        assertNull(spans.spoke(5_000L))
        assertNull(spans.spoke(9_000L))
        val stretch = spans.close(20_000L)

        // One stretch: the first word at 1 s to the last word at 9 s plus the tail after it.
        assertEquals(1_000L, stretch?.from)
        assertEquals(14_000L, stretch?.to)
        assertEquals(13_000L, stretch?.millis)
    }

    @Test fun `a silence longer than the tail ends the stretch and the next word opens another`() {
        val spans = RadioSpans()
        spans.spoke(1_000L)
        spans.spoke(2_000L)

        val first = spans.spoke(60_000L)

        assertEquals(1_000L, first?.from)
        assertEquals(7_000L, first?.to)
        assertEquals(60_000L, spans.close(60_000L)?.from)
    }

    @Test fun `a stretch closed as the app stops counts its tail but never a time that has not come`() {
        val early = RadioSpans().apply { spoke(1_000L) }
        val late = RadioSpans().apply { spoke(1_000L) }

        // Stopped a second after the last word: the tail has not passed yet, so only the second is radio time.
        assertEquals(2_000L, early.close(2_000L)?.to)
        // Stopped a minute later: the tail is over, and the radio is not counted up to now.
        assertEquals(6_000L, late.close(61_000L)?.to)
    }

    @Test fun `a day adds up across the writes it takes`() {
        val ledger = ledger()
        ledger.record(midday(day(4))) { _, _ -> DayMeasure(day(4), radioMillis = 30_000L) }
        ledger.record(midday(day(4))) { row, _ -> row.copy(radioMillis = row.radioMillis + 45_000L) }

        ledger.flush().get(5, TimeUnit.SECONDS)
        val today = ledger.read().single()

        assertEquals(75_000L, today.radioMillis)
    }

    @Test fun `the week reads as today's radio and this week's cold starts with their median`() {
        val days = listOf(
            DayMeasure(day(2), radioMillis = 600_000L, coldStarts = listOf(ColdStart(500L, 900L), ColdStart(900L, 5_000L))),
            DayMeasure(day(3), radioMillis = 240_000L, coldStarts = listOf(ColdStart(1_400L, 1_100L))),
        )

        val measured = measuredPhone(days, day(3))

        // Today is the radio figure; the launches are the week's, and the middle one is the median.
        assertEquals(240_000L, measured.radioMillis)
        assertEquals(3, measured.coldStarts)
        assertEquals(1_100L, measured.medianStartMillis)
        assertEquals(0L, medianOf(emptyList()))
        assertTrue("a phone that has measured nothing says so", PhoneMeasurement(0L, 0, 0L).empty)
        assertTrue("one figure is a measurement", !PhoneMeasurement(1L, 0, 0L).empty)
    }

    @Test fun `a file that cannot be read is no measurement rather than a wrong one`() {
        file.writeText("{\"days\": [ this is not the store }")
        val ledger = ledger()

        ledger.flush().get(5, TimeUnit.SECONDS)
        assertTrue(ledger.read().isEmpty())
        // And the next write replaces it with a day that reads, instead of failing forever.
        ledger.record(1_797_000_000_000L) { _, _ -> DayMeasure(day(5), radioMillis = 1_000L) }
        ledger.flush().get(5, TimeUnit.SECONDS)
        assertEquals(1_000L, store.read().single().radioMillis)
    }

    @Test fun `a day cannot keep more launches than the platform remembers`() {
        val ledger = ledger()
        val starts = (1..(COLD_STARTS_PER_DAY + 5)).map { index -> ColdStart(index * 1_000L, 900L + index) }

        for (start in starts) ledger.record(1_797_000_000_000L) { row, _ ->
            row.copy(coldStarts = (row.coldStarts + start).takeLast(COLD_STARTS_PER_DAY))
        }

        ledger.flush().get(5, TimeUnit.SECONDS)
        assertEquals(COLD_STARTS_PER_DAY, ledger.read().single().coldStarts.size)
        assertEquals(COLD_STARTS_PER_DAY + 5, starts.size)
    }

    @Test fun `a day the phone skipped is not invented`() {
        val ledger = ledger()
        ledger.record(midday(day(1))) { _, _ -> DayMeasure(day(1), radioMillis = 1_000L) }
        ledger.record(midday(day(3))) { _, _ -> DayMeasure(day(3), radioMillis = 2_000L) }

        ledger.flush().get(5, TimeUnit.SECONDS)
        assertEquals(listOf(day(1), day(3)), ledger.read().map(DayMeasure::day))
    }

    /**
     * Must 4 (review 16 Dec): `ApplicationStartInfo` names its timestamps in clock-monotonic **nanoseconds**. Read as milliseconds, a
     * 0.9 s start was stored as about 900,000,000 ms and dated decades ahead, and `kept` dropped today's row for the future ones, so
     * "Radio today" read 0. One plain function keeps the arithmetic.
     */
    @Test fun `a launch's nanoseconds become the milliseconds the store keeps`() {
        val began = 9_000_000_000_000L
        // A start that took 0.9 s, read 4.5 s after it began: the phone's clock said 12:00 that day.
        val launch = requireNotNull(launchOf(began, began + 900_000_000L, nowMillis = noon, nowNanos = began + 4_500_000_000L))

        assertEquals("0.9 s, not nine hundred million milliseconds", 900L, launch.start.millis)
        assertEquals("one launch is named once, by its own monotonic stamp", began, launch.start.at)
        assertEquals("it began four and a half seconds before it was read", noon - 4_500L, launch.at)
        assertEquals("the day is the day it happened on", dayKey(noon), dayKey(launch.at))
        // No frame after the start is no launch at all.
        assertNull(launchOf(began, began, noon, began + 1_000L))
        assertNull("a frame before the start is not a launch either", launchOf(began, began - 1L, noon, began + 1_000L))
    }

    /** Must 4: a day the store already holds from a wrongly dated launch must not push today out of the kept week. */
    @Test fun `a day later than today is dropped when the week is read`() {
        // A store written by the old, nanoseconds-as-milliseconds arithmetic: one row decades ahead, dated 2097.
        store.write(listOf(DayMeasure(day(4), radioMillis = 30_000L), DayMeasure("2097-01-01", radioMillis = 900_000_000L)))

        val today = dayKey(noon)
        val days = DayStore(file).read(today)

        assertEquals("only the real day is kept", listOf(day(4)), days.map(DayMeasure::day))
        assertTrue("the future row is not kept", days.none { it.day == "2097-01-01" })
        assertTrue("today is after the day that is kept", today > day(4))
        assertEquals(30_000L, measuredPhone(days, day(4)).radioMillis)
    }

    /**
     * Must 5: the day store was rewritten from several threads with no lock, through one shared `.part` file, so two writers could
     * interleave and leave unreadable JSON — and the whole week went with it. The counts are now applied under one lock, in memory.
     */
    @Test fun `two threads a thousand changes each lose nothing`() {
        val ledger = ledger(gapMillis = 0L)
        val threads = (1..2).map { index ->
            Thread {
                repeat(1_000) { ledger.record(now) { row, _ -> row.copy(radioMillis = row.radioMillis + 1L) } }
            }.apply { name = "fixture-producer-$index" }
        }

        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        ledger.flush().get(5, TimeUnit.SECONDS)

        val today = DayStore(file).read().single()
        assertEquals("2000 counts, whichever thread made them", 2_000L, today.radioMillis)
    }

    /** VERIFY 23 Dec: the day had no bytes. Android's counter runs since the phone started, so a day holds what moved and no more. */
    @Test fun `a day holds the bytes that moved in it, on Wi-Fi too and across a restart of the phone`() {
        var traffic = 900_000L
        val ledger = ledger()
        val counted = meter(ledger, mobile = { false }, counted = { traffic })

        counted.stop().get(5, TimeUnit.SECONDS)
        assertEquals("what moved before the first count is not today's", 0L, counted.measurement().bytes)
        traffic = 903_000L
        assertEquals("the page also reads what moved since the last write", 3_000L, counted.measurement().bytes)
        counted.stop().get(5, TimeUnit.SECONDS)
        counted.stop().get(5, TimeUnit.SECONDS)
        assertEquals("the same bytes are not counted twice", 3_000L, counted.measurement().bytes)
        traffic = 500L // the phone restarted and counts from zero
        counted.stop().get(5, TimeUnit.SECONDS)
        assertEquals(3_500L, DayStore(file).read(dayKey(noon)).single().bytes)

        now = noon + 24 * 3_600_000L
        traffic = 700L
        counted.stop().get(5, TimeUnit.SECONDS)
        assertEquals("the next day starts with its own bytes", 200L, counted.measurement().bytes)
    }

    @Test fun `a day adds up its jobs and the time the phone was kept awake`() {
        val ledger = ledger()
        val counted = meter(ledger)
        counted.jobRan(); counted.awake(1_500L); counted.jobRan(); counted.awake(500L)
        ledger.flush().get(5, TimeUnit.SECONDS)

        val today = measuredPhone(DayStore(file).read(dayKey(noon)), dayKey(noon))
        assertEquals(2, today.jobs)
        assertEquals(2_000L, today.awakeMillis)
        assertTrue("a day with only jobs is a measurement", !today.empty)
    }

    /** VERIFY 23 Dec: two of the nine background jobs said they ran, and what they said was thrown away. */
    @Test fun `every background job of Beacon counts itself`() {
        val sources = listOf(".", "app", "beacon-android/app").map { File(it, "src/main/java/dev/hermes/android") }.first(File::isDirectory)
        val silent = sources.walkTopDown().filter { it.extension == "kt" }.filter { source ->
            val text = source.readText()
            text.split(": JobService()").size != text.split("PhoneMetrics.jobRan()").size
        }.map(File::getName).toList()
        assertEquals("jobs that run uncounted", emptyList<String>(), silent)
    }

    /** Must 5: a cold start's twenty launches fold in memory and cost one write, so no launch pays disk time on the main thread. */
    @Test fun `a cold start's twenty launches cost one write`() {
        val ledger = ledger(gapMillis = DAY_WRITE_GAP_MILLIS)
        val counted = PhoneMeter(ledger, { true }, { now })
        val before = System.currentTimeMillis()

        repeat(COLD_STARTS_PER_DAY) { index -> counted.launch(ColdStart(before + index * 1_000L, 900L), at = noon) }

        assertEquals("nothing was written while the launches folded in", 0, ledger.writes)
        assertTrue("the file still holds nothing", DayStore(file).read().isEmpty())
        // The app stops being on screen: one write, and every launch is in it.
        counted.stop().get(5, TimeUnit.SECONDS)
        assertEquals("one write for the batch", 1, ledger.writes)
        assertEquals(COLD_STARTS_PER_DAY, DayStore(file).read().single().coldStarts.size)
    }

    /**
     * Should 6: "Radio today" must be the modem's time, as the phone's own "Mobile radio active" is. Counting Wi-Fi made the app's
     * figure larger than the phone's for the same day, so the 10% bar could never be met on a phone that is on Wi-Fi part of the day.
     */
    @Test fun `a socket counts as radio time only while the network is the modem`() {
        var mobile = false
        val ledger = ledger(gapMillis = 0L)
        val counted = PhoneMeter(ledger, { mobile }, { now })

        now = 1_000L; counted.socket(); now = 2_000L; counted.socket(); now = 9_000L; counted.stop().get(5, TimeUnit.SECONDS)
        assertEquals("a morning on Wi-Fi is no modem time", 0L, ledger.read().singleOrNull()?.radioMillis ?: 0L)

        mobile = true
        now = 60_000L; counted.socket(); now = 61_000L; counted.socket(); now = 68_000L; counted.stop().get(5, TimeUnit.SECONDS)
        // 60 s to the last word at 61 s plus the modem's own 5 s tail: the same stretch the phone's own counter reports.
        assertEquals(6_000L, ledger.read().single().radioMillis)
    }

}
