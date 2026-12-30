package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.Instant
import java.util.Locale
import java.util.TimeZone

/** The bubble's clock and the list row's day follow the shown language, not the phone's. */
class LocaleDatesTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val instant = Instant.parse("2026-03-12T15:05:00Z").toEpochMilli()
    private val now = Instant.parse("2026-03-12T20:00:00Z").toEpochMilli()
    private val olderDay = Instant.parse("2026-03-10T09:00:00Z").toEpochMilli()
    private val arabic = Locale.forLanguageTag("ar")
    private val german = Locale.GERMANY
    private val english = Locale.US

    @Test fun aBubblesTimeIsWrittenInTheShownLanguage() {
        assertEquals("٣:٠٥ م", messageTimeLabel(instant, utc, arabic))
        assertEquals("3:05 PM", messageTimeLabel(instant, utc, german))
        assertEquals("3:05 PM", messageTimeLabel(instant, utc, english))
        assertNotEquals(messageTimeLabel(instant, utc, arabic), messageTimeLabel(instant, utc, english))
    }

    @Test fun aListRowsDayAndTheDayDividerFollowTheShownLanguage() {
        assertEquals("الثلاثاء", chatListTime(olderDay, now, utc, arabic))
        assertEquals("Di.", chatListTime(olderDay, now, utc, german))
        assertEquals("Tue", chatListTime(olderDay, now, utc, english))
        assertEquals(mapOf("old" to "الثلاثاء, مارس ١٠"), messageDayStarts(listOf("old" to olderDay), now, utc, arabic))
        assertEquals(mapOf("old" to "Di., März 10"), messageDayStarts(listOf("old" to olderDay), now, utc, german))
        assertEquals(mapOf("old" to "Tue, Mar 10"), messageDayStarts(listOf("old" to olderDay), now, utc, english))
    }
}
