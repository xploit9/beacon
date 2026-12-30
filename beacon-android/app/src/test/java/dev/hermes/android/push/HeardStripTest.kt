package dev.hermes.android.push

import dev.hermes.android.ui.heardLine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HeardStripTest {
    private val root = listOf(File("src/main/java/dev/hermes/android"), File("app/src/main/java/dev/hermes/android"),
        File("beacon-android/app/src/main/java/dev/hermes/android")).first { it.isDirectory }
    private fun source(path: String) = File(root, path).readText().replace("\r\n", "\n")

    @Test fun fortyEightHalfHourSlotsRecordHeardQuietAndDroppedAcrossRestarts() {
        val now = 48 * HeardStripRing.SLOT_MS
        var ring = HeardStripRing.empty(now)
        assertEquals(HeardStripRing.SLOTS, ring.marks.size)
        ring = ring.record(HeardMark.Heard, now)
        ring = ring.record(HeardMark.Dropped, now + 2 * HeardStripRing.SLOT_MS)
        assertEquals(HeardMark.Dropped, ring.marks.last())
        assertEquals(HeardMark.Quiet, ring.marks[46])
        assertEquals(HeardMark.Heard, ring.marks[45])
        assertEquals(ring, HeardStripRing.decode(ring.encode(), now + 2 * HeardStripRing.SLOT_MS))
        assertEquals("a drop stays visible when another mark arrives in its slot", HeardMark.Dropped,
            ring.record(HeardMark.Heard, now + 2 * HeardStripRing.SLOT_MS).marks.last())
        assertEquals("the oldest slot stays inside the 24-hour window", HeardMark.Dropped,
            ring.advance(now + 49 * HeardStripRing.SLOT_MS).marks.first())
        assertTrue(ring.advance(now + 50 * HeardStripRing.SLOT_MS).marks.all { it == HeardMark.Quiet })
    }

    /** 412: after a clock that was ahead is set right, the strip shows the 24 hours up to now again. */
    @Test fun aClockSetBackMovesTheMarksTheOtherWay() {
        val now = 1_000 * HeardStripRing.SLOT_MS
        val ahead = now + 480 * HeardStripRing.SLOT_MS
        val set = HeardStripRing.empty(ahead).record(HeardMark.Dropped, ahead).record(HeardMark.Heard, now)
        assertEquals("a drop of a day still to come does not stand for this half hour",
            List(HeardStripRing.SLOTS - 1) { HeardMark.Quiet } + HeardMark.Heard, set.marks)
        val hour = HeardStripRing.empty(now).record(HeardMark.Heard, now - 2 * HeardStripRing.SLOT_MS).record(HeardMark.Dropped, now)
            .advance(now - HeardStripRing.SLOT_MS)
        assertEquals("one half hour back, each mark stands one piece later", HeardMark.Heard, hour.marks[46])
        assertEquals(1, hour.marks.count { it != HeardMark.Quiet })
    }

    @Test fun theLineAboveTheStripSaysTheTilesReadingInWholeWords() {
        val now = 1_700_000_000_000L
        val connected = KeepConnectedService.STATUS_CONNECTED
        assertEquals("Heard 2 min ago", heardLine(connected, now - 120_000L, now) { it })
        assertEquals("Heard 5 h ago", heardLine(KeepConnectedService.STATUS_OFF, now - 5 * 3_600_000L, now) { it })
        assertEquals("nothing heard yet says what the tile says", "Connected", heardLine(connected, 0L, now) { it })
        assertEquals("Keep connected is off", heardLine(KeepConnectedService.STATUS_OFF, 0L, now) { it })
        val locales = JSONObject(File(root, "../../../../assets/native-locales.json").readText())
        assertEquals(16, locales.length())
        locales.keys().forEach { language ->
            val line = heardLine(connected, now - 120_000L, now) { locales.getJSONObject(language).getString(it.lowercase()) }
            assertTrue("$language: $line", line.contains("2") && !line.contains("{0}"))
        }
    }

    @Test fun theStripIsShownAndClearedWithTheAccountDeliveryLog() {
        val delivery = source("push/KeepConnectedService.kt")
        assertTrue(delivery.contains("HeardStrip.clear(delivery)"))
        val settings = source("ui/NotificationSettings.kt")
        assertTrue(settings.contains("KeepConnectedHeardStrip"))
        assertTrue(settings.contains("HeardStrip.marks"))
    }

    @Test fun twoRecordsInOneSlotLeaveTheEncodedStringUnchanged() {
        val now = 48 * HeardStripRing.SLOT_MS
        val first = HeardStripRing.empty(now).record(HeardMark.Heard, now)
        val second = first.record(HeardMark.Heard, now + 60_000)
        assertEquals(first, second)
        assertEquals(first.encode(), second.encode())
        val dropped = first.record(HeardMark.Dropped, now + 60_000)
        assertEquals(dropped, dropped.record(HeardMark.Dropped, now + 90_000))
    }
}
