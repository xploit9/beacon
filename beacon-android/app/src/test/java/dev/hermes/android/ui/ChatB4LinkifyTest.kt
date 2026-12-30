package dev.hermes.android.ui

import android.content.Intent
import org.commonmark.node.Link
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

class ChatB4LinkifyTest {
    @Test fun finishedReplyEntitiesHaveSafeTargets() {
        val text = "Call +1 202 555 0100, email admin${'@'}example.com, visit 123 Example Street on 14 Dec 2026."
        val links = messageLinks(text)
        val phone = links.single { it.kind == MessageLinkKind.PHONE }
        val email = links.single { it.kind == MessageLinkKind.EMAIL }
        val address = links.single { it.kind == MessageLinkKind.ADDRESS }
        val date = links.single { it.kind == MessageLinkKind.DATE }
        assertEquals("android.intent.action.DIAL", phone.target.action)
        assertEquals("tel:+12025550100", phone.target.uri)
        assertEquals("android.intent.action.SENDTO", email.target.action)
        assertTrue(email.target.uri.startsWith("mailto:"))
        assertEquals("android.intent.action.VIEW", address.target.action)
        assertTrue(address.target.uri.startsWith("geo:0,0?q="))
        assertEquals(Intent.ACTION_INSERT, date.target.action)
        assertTrue("a date-only link is an all-day event", date.target.allDay)
        assertTrue(date.target.uri.startsWith("content://com.android.calendar/time/"))
        val begin = date.target.uri.substringAfterLast('/').toLong()
        assertEquals(begin, date.target.beginMs)
        assertEquals("a date alone lasts until the next local midnight", LocalDate.of(2026, 12, 15).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(), date.target.endMs)
    }

    @Test fun aCalendarDateUsesThePhonesLocalDayNotUtcMidnight() {
        val prior = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val expected = LocalDate.of(2026, 12, 14).atStartOfDay(ZoneId.of("America/Los_Angeles")).toInstant().toEpochMilli()
            val date = messageLinks("14 Dec 2026").single { it.kind == MessageLinkKind.DATE }
            assertEquals("content://com.android.calendar/time/$expected", date.target.uri)
        } finally {
            TimeZone.setDefault(prior)
        }
    }

    @Test fun aWeekdayLinkResolvesAgainstTheDayItsReplyWasWritten() {
        val zone = ZoneId.of("Europe/Paris")
        val older = LocalDate.of(2026, 12, 4) // a Friday
        val drawn = older.plusDays(9) // the Sunday the reply is read on
        assertEquals("a reply's own day, not the day it is drawn", older,
            replyLinksToday(older.atTime(9, 30).atZone(zone).toInstant().toEpochMilli(), zone))
        assertEquals("a reply with no recorded time falls back to today", LocalDate.now(zone), replyLinksToday(0L, zone))
        // "Fri 3 pm" is found by the phone's classifier and read by the app against the day it is given.
        val ownDay = requireNotNull(messageDateRange("Fri 3 pm", zone,
            replyLinksToday(older.atTime(9, 30).atZone(zone).toInstant().toEpochMilli(), zone)))
        assertEquals(older.atTime(15, 0).atZone(zone).toInstant().toEpochMilli(), ownDay.beginMs)
        val drawDay = requireNotNull(messageDateRange("Fri 3 pm", zone, drawn))
        assertEquals("read against the day it is drawn, the same phrase names another Friday",
            older.plusDays(14).atTime(15, 0).atZone(zone).toInstant().toEpochMilli(), drawDay.beginMs)
    }

    @Test fun codeExistingLinksAndAmbiguousNumbersStayPlain() {
        val text = "`+1 202 555 0100` [site](https://example.com) Order 1234567890 Version 1.2.3 2026-99-99 12/14/2026"
        assertTrue(messageLinks(text).toString(), messageLinks(text).isEmpty())
        val markdown = "Call +1 202 555 0100 on 2026-12-14.\n\n`+1 202 555 0100`\n\n```text\n123 Example Street\n```"
        val destinations = parseFinishedReplyMarkdown(markdown).descendants().filterIsInstance<Link>().map { it.destination }.toList()
        assertTrue(destinations.any { it.startsWith("tel:") })
        val date = requireNotNull(messageLinkTargetForDestination(destinations.single { it.startsWith("content://com.android.calendar/") }))
        assertTrue("a date without a time opens an all-day event from a Markdown reply too", date.allDay)
        assertEquals(LocalDate.of(2026, 12, 15).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(), date.endMs)
        assertEquals(2, destinations.size)
        assertTrue(parseNativeMarkdown(markdown).descendants().filterIsInstance<Link>().none { it.destination.startsWith("tel:") })
    }

    @Test fun phoneIntentSourceNeverUsesDirectCall() {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main").isDirectory }
        val source = File(root, "src/main/java/dev/hermes/android/ui/MessageLinkify.kt").readText()
        assertTrue("phone links use the dial intent", "Intent.ACTION_DIAL" in source)
        assertFalse("a reply link must never place a call", "Intent.ACTION_CALL" in source)
        val screen = File(root, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText()
        assertTrue("only the finished reply opts in", "finishedReply" in screen)
    }

    @Test fun finishedMarkdownTextNodesUseTheCallersClassifier() {
        val source = "Title\n\nMeet demain à 15 h"
        val destination = "content://com.android.calendar/beacon-insert/1700000000000/1700003600000/0"
        val parsed = parseFinishedReplyMarkdown(source) { literal ->
            if (literal == "Meet demain à 15 h") {
                listOf(MessageLink(MessageLinkKind.DATE, "demain à 15 h", 5, 18,
                    MessageLinkTarget(Intent.ACTION_INSERT, destination, 1_700_000_000_000L, 1_700_003_600_000L)))
            } else messageLinks(literal)
        }
        val destinations = parsed.descendants().filterIsInstance<Link>().map { it.destination }
        assertTrue("a multi-line Markdown reply reaches the classifier per text node: $destinations", destination in destinations)
        val plain = parseFinishedReplyMarkdown(source)
        assertTrue("the default regex parser still leaves a multilingual phrase plain", plain.descendants().filterIsInstance<Link>().none { it.destination == destination })
    }
}
