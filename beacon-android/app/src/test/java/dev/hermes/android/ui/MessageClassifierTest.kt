package dev.hermes.android.ui

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class MessageClassifierTest {
    private val zone = ZoneId.of("America/Los_Angeles")

    @Test fun aDateOnlyRangeCoversTheLocalCalendarDayAcrossDst() {
        val date = LocalDate.of(2026, 3, 8)
        val range = requireNotNull(messageDateRange("8 Mar 2026", zone, date))
        assertTrue(range.allDay)
        assertEquals(date.atStartOfDay(zone).toInstant().toEpochMilli(), range.beginMs)
        assertEquals(date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), range.endMs)
    }

    @Test fun aDateRangeWithAParsedTimeKeepsItsOneHourSpan() {
        val date = LocalDate.of(2026, 12, 14)
        val range = requireNotNull(messageDateRange("14 Dec 2026 at 3 pm", zone, date))
        val begin = LocalDateTime.of(date, LocalTime.of(15, 0)).atZone(zone).toInstant().toEpochMilli()
        assertFalse(range.allDay)
        assertEquals(begin, range.beginMs)
        assertEquals(begin + 3_600_000L, range.endMs)
    }

    @Test fun aWeekdayTimeUsesTheNextMatchingLocalDay() {
        val monday = LocalDate.of(2026, 12, 21)
        val range = requireNotNull(messageDateRange("Fri 3 pm", zone, monday))
        assertEquals(LocalDateTime.of(2026, 12, 25, 15, 0).atZone(zone).toInstant().toEpochMilli(), range.beginMs)
        assertFalse(range.allDay)
    }

    @Test fun aDateTargetCarriesThePrefilledEventBeginAndEnd() {
        val target = requireNotNull(messageDateTarget("2026-12-14", zone, LocalDate.of(2026, 12, 14)))
        val range = requireNotNull(messageDateRange("2026-12-14", zone, LocalDate.of(2026, 12, 14)))
        assertEquals(Intent.ACTION_INSERT, target.action)
        assertEquals(range.beginMs, target.beginMs)
        assertEquals(range.endMs, target.endMs)
        assertTrue(target.allDay)
        assertTrue(target.uri.endsWith("/${range.beginMs}"))
    }

    @Test fun classifierTypesMapDateAndDateTimeToTheCalendarKind() {
        assertEquals(MessageLinkKind.DATE, classifiedEntityKind("date"))
        assertEquals(MessageLinkKind.DATE, classifiedEntityKind("datetime"))
        assertEquals(MessageLinkKind.ADDRESS, classifiedEntityKind("address"))
        assertEquals(MessageLinkKind.PHONE, classifiedEntityKind("phone"))
        assertEquals(MessageLinkKind.EMAIL, classifiedEntityKind("email"))
        assertNull(classifiedEntityKind("url"))
    }

    @Test fun classifierCandidatesMergeEachSupportedRangeWithoutDuplicatingRegexLinks() {
        val text = "Meet Fri 3 pm, call 2025550100, write office${'@'}example.com, go 123 Rue Exemple."
        fun at(value: String): Pair<Int, Int> = text.indexOf(value).let { it to it + value.length }
        val classified = listOf(
            MessageLinkKind.DATE to at("Fri 3 pm"),
            MessageLinkKind.PHONE to at("2025550100"),
            MessageLinkKind.EMAIL to at("office${'@'}example.com"),
            MessageLinkKind.ADDRESS to at("123 Rue Exemple"),
        ).map { (kind, range) -> ClassifiedMessageEntity(kind, range.first, range.second) }
        val links = mergeClassifiedMessageLinks(text, classified, zone, LocalDate.of(2026, 12, 21))
        assertEquals(setOf(MessageLinkKind.DATE, MessageLinkKind.PHONE, MessageLinkKind.EMAIL, MessageLinkKind.ADDRESS), links.map { it.kind }.toSet())
        assertEquals(4, links.size)
        assertEquals(1, mergeClassifiedMessageLinks("14 Dec 2026",
            listOf(ClassifiedMessageEntity(MessageLinkKind.DATE, 0, 11)), zone, LocalDate.of(2026, 12, 14)).size)
    }

    @Test fun classifierCandidatesInsideProtectedSpansStayPlain() {
        val text = "`Fri 3 pm` https://example.com"
        val links = mergeClassifiedMessageLinks(text, listOf(
            ClassifiedMessageEntity(MessageLinkKind.DATE, 1, 9),
            ClassifiedMessageEntity(MessageLinkKind.ADDRESS, text.indexOf("https"), text.length),
        ), zone, LocalDate.of(2026, 12, 21))
        assertTrue(links.isEmpty())
    }

    @Test fun aResolvedDateTimeEntityReplacesTheDateOnlyRegexLink() {
        val text = "Meet 14 Dec 2026 at 3 pm"
        val start = text.indexOf("14 Dec 2026")
        val end = text.indexOf("3 pm") + "3 pm".length
        val links = mergeClassifiedMessageLinks(text,
            listOf(ClassifiedMessageEntity(MessageLinkKind.DATE, start, end)), zone, LocalDate.of(2026, 12, 14))
        val link = links.single { it.kind == MessageLinkKind.DATE }
        assertEquals("14 Dec 2026 at 3 pm", link.text)
        assertEquals(LocalDateTime.of(2026, 12, 14, 15, 0).atZone(zone).toInstant().toEpochMilli(), link.target.beginMs)
    }

    @Test fun aClassifierDateCannotReplaceANonDateLinkOrAnUnresolvedPhrase() {
        val text = "14 Dec 2026 sometime soon"
        val overlappingNonDate = mergeClassifiedMessageLinks(text,
            listOf(ClassifiedMessageEntity(MessageLinkKind.ADDRESS, 0, text.length)), zone, LocalDate.of(2026, 12, 14))
        assertEquals("14 Dec 2026", overlappingNonDate.single().text)
        val unresolved = mergeClassifiedMessageLinks(text,
            listOf(ClassifiedMessageEntity(MessageLinkKind.DATE, 0, text.length)), zone, LocalDate.of(2026, 12, 14))
        assertEquals("14 Dec 2026", unresolved.single().text)
    }

    @Test fun aClassifiedDateSpanUsesThePlatformTargetBeforeTheRegexFallback() {
        val text = "Demain : 14. Dezember um 15 Uhr"
        val start = text.indexOf("14. Dezember um 15 Uhr")
        val end = start + "14. Dezember um 15 Uhr".length
        val begin = 1_700_000_000_000L
        val platform = MessageLinkTarget(Intent.ACTION_INSERT, "content://com.android.calendar/beacon-insert/$begin/${begin + 3_600_000L}/0",
            begin, begin + 3_600_000L)
        val links = mergeClassifiedMessageLinks(text, listOf(ClassifiedMessageEntity(MessageLinkKind.DATE, start, end)),
            zone, LocalDate.of(2026, 12, 14)) { _, _, value ->
            assertEquals("14. Dezember um 15 Uhr", value)
            platform
        }
        assertEquals(platform, links.single { it.kind == MessageLinkKind.DATE }.target)
        val fallback = mergeClassifiedMessageLinks("Meet 14 Dec 2026", listOf(ClassifiedMessageEntity(MessageLinkKind.DATE, 5, 16)),
            zone, LocalDate.of(2026, 12, 14)) { _, _, _ -> null }
        assertEquals("the English regex still resolves when the platform classifier has no action", 1, fallback.count { it.kind == MessageLinkKind.DATE })
    }

    @Test fun aPhraseTheAppCanReadKeepsTheReplysOwnDayWhateverThePhoneAnswers() {
        val written = LocalDate.of(2026, 12, 4) // a Friday
        val nextWeek = 1_700_000_000_000L
        val link = mergeClassifiedMessageLinks("Dentist Fri 3 pm", listOf(ClassifiedMessageEntity(MessageLinkKind.DATE, 8, 16)), zone, written) { _, _, _ ->
            MessageLinkTarget(Intent.ACTION_INSERT, "content://com.android.calendar/time/$nextWeek", nextWeek, nextWeek + 3_600_000L)
        }.single()
        assertEquals(LocalDateTime.of(2026, 12, 4, 15, 0).atZone(zone).toInstant().toEpochMilli(), link.target.beginMs)
    }

    @Test fun aClassifiedCalendarDestinationCarriesExtrasAndRejectsJunk() {
        val range = MessageDateTime(1_700_000_000_000L, 1_700_003_600_000L, allDay = false)
        val target = requireNotNull(classifiedDateTarget(range, "Dentist"))
        assertEquals(Intent.ACTION_INSERT, target.action)
        assertEquals("Dentist", target.title)
        assertEquals(target, requireNotNull(messageLinkTargetForDestination(target.uri)))
        val allDay = requireNotNull(classifiedDateTarget(MessageDateTime(range.beginMs, range.beginMs + 86_400_000L, allDay = true)))
        assertTrue(allDay.allDay)
        assertEquals(allDay, requireNotNull(messageLinkTargetForDestination(allDay.uri)))
        val unicodeTitle = "تذكير ".repeat(40).trim().take(200)
        val longEncoded = requireNotNull(classifiedDateTarget(range, unicodeTitle))
        assertEquals(unicodeTitle, requireNotNull(messageLinkTargetForDestination(longEncoded.uri)).title)
        assertNull(messageLinkTargetForDestination("content://com.android.calendar/beacon-insert/x/1/0"))
        assertNull(messageLinkTargetForDestination("content://com.android.calendar/beacon-insert/1/1/0"))
        assertNull(messageLinkTargetForDestination("content://com.android.calendar/beacon-insert/1/999999999999999/0"))
        assertNull(messageLinkTargetForDestination("content://com.android.calendar/beacon-insert/1/999999999999/0"))
        val platformAction = "content://com.android.calendar/beacon-date-action/demain%20%C3%A0%2015%20h"
        assertEquals(MessageLinkTarget(Intent.ACTION_INSERT, "content://com.android.calendar/beacon-date-action/demain%20%C3%A0%2015%20h"),
            messageLinkTargetForDestination(platformAction))
        assertNull(messageLinkTargetForDestination("content://com.android.calendar/beacon-date-action/"))
        assertNull(messageLinkTargetForDestination("content://com.android.calendar/beacon-date-action/a b"))
    }

    @Test fun aClassifiedOrderNumberIsNotAPhoneUnlessItReadsAsOne() {
        fun phones(text: String, number: String) = mergeClassifiedMessageLinks(text,
            listOf(ClassifiedMessageEntity(MessageLinkKind.PHONE, text.indexOf(number), text.indexOf(number) + number.length)))
            .filter { it.kind == MessageLinkKind.PHONE }.map { it.target.uri }
        assertEquals(emptyList<String>(), phones("Order 1234567890 is on its way", "1234567890"))
        assertEquals(listOf("tel:1234567890"), phones("Call 1234567890 about the order", "1234567890"))
        assertEquals(listOf("tel:2025550100"), phones("The desk: (202) 555-0100", "(202) 555-0100"))
        assertEquals(listOf("tel:0501234567"), phones("Ahmed: 0501234567", "0501234567"))
        assertEquals(listOf("tel:0501234567"), phones("Ahmed: 050 1234567", "050 1234567"))
        assertEquals(listOf("tel:0501234567"), phones("هذا رقمه 0501234567 وشكرا", "0501234567"))
        assertEquals(listOf("tel:0501234567"), phones("هذا رقمه ٠٥٠١٢٣٤٥٦٧ وشكرا", "٠٥٠١٢٣٤٥٦٧"))
        // A date or a network address is no number to call, whoever found it.
        for (other in listOf("100.101.102.103", "05.12.2026", "05-12-2026", "2026.06.01", "٠٥.١٢.٢٠٢٦")) {
            assertEquals(other, emptyList<String>(), phones("It is $other now", other))
            assertEquals("$other unasked", emptyList<MessageLinkKind>(), messageLinks("It is $other now").map { it.kind }.filter { it == MessageLinkKind.PHONE })
        }
        for (number in listOf("01.23.45.67.89", "050-123-4567", "044.123.45.67", "+49 30 12-12-2026")) assertEquals(number, 1, phones("It is $number now", number).size)
    }

    @Test fun aDayWithoutADigitIsNoLinkWhateverElseTheReplyHolds() {
        val platform = MessageLinkTarget(Intent.ACTION_INSERT, "content://com.android.calendar/time/1700000000000")
        fun dates(text: String, day: String) = mergeClassifiedMessageLinks(text,
            listOf(ClassifiedMessageEntity(MessageLinkKind.DATE, text.indexOf(day), text.indexOf(day) + day.length))) { _, _, _ -> platform }.map { it.text }
        assertEquals(emptyList<String>(), dates("See you tomorrow. Order 12 is ready", "tomorrow"))
        assertEquals(listOf("tomorrow at 9"), dates("See you tomorrow at 9", "tomorrow at 9"))
        assertEquals(listOf("next Friday 14:00"), dates("It is next Friday 14:00", "next Friday 14:00"))
    }
}
