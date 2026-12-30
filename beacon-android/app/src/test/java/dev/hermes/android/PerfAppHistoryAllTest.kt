package dev.hermes.android

import dev.hermes.android.data.HistoryAllRead
import dev.hermes.android.data.historyAllForDrawer
import dev.hermes.android.data.historyAllOutcome
import dev.hermes.android.core.string
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * perf-app x perf-be (10 Dec 2026): one read for History across every profile, and an ETag on every answer.
 *
 * The three statuses decide three different things, and each of them is the wrong answer if it is confused with
 * another: a 304 must keep the drawn rows exactly (never blank them), a 404 must be an older plugin rather than an
 * empty History, and anything else must fall back to the per-profile reads the app had before this call.
 */
class PerfAppHistoryAllTest {
    private val answer = """
        {"profiles":{
          "default":{"sessions":[{"id":"d-1","title":"First"},{"id":"d-2","title":"Second"}],"tag":"\"d1\""},
          "work":{"sessions":[{"id":"w-1","title":"Work chat"}],"tag":"\"w1\""}
        },"missing":["private","work"]}
    """.trimIndent()

    @Test fun aCleanAnswerIsOneSetOfRowsInTheCallersProfileOrder() {
        val read = historyAllOutcome(200, answer, listOf("default", "work"), "\"all-1\"")
        assertTrue("a 200 with profiles is rows, got $read", read is HistoryAllRead.Rows)
        read as HistoryAllRead.Rows
        assertEquals("every profile's rows, in the order the caller asked for them",
            listOf("d-1", "d-2", "w-1"), read.rows.map { it.string("id") })
        assertEquals("each row names its own profile, as the per-profile read's rows do",
            listOf("default", "default", "work"), read.rows.map { it.string("profile") })
        assertEquals("the answer's own tag is kept for the next read", "\"all-1\"", read.tag)
        assertEquals("only a profile the caller asked for can be named missing", listOf("work"), read.missing)
        assertEquals("the order used is reported, so a caller with no list of its own can still name the profiles", listOf("default", "work"), read.profiles)
    }

    @Test fun aRepeatedProfileKeepsItsOrderAndIndependentRowsAndCountsEverySlot() {
        val body = """{"profiles":{"work":{"sessions":[null,{"id":"w-1","profile":"elsewhere","tags":["one"]}]}}}"""
        val read = historyAllOutcome(200, body, listOf("work", "work"), "") as HistoryAllRead.Rows
        assertEquals(mapOf("work" to 2), read.counts)
        assertEquals(listOf("work", "work"), read.rows.map { it.string("profile") })
        read.rows.first().put("id", "changed").getJSONArray("tags").put("two")
        assertEquals("w-1", read.rows.last().string("id"))
        assertEquals(1, read.rows.last().getJSONArray("tags").length())
    }

    @Test fun aProfileThePluginDidNotAnswerAddsNoRowsAndIsNamed() {
        val partial = """{"profiles":{"default":{"sessions":[{"id":"d-1"}]}},"missing":["work"]}"""
        val read = historyAllOutcome(200, partial, listOf("default", "work"), "") as HistoryAllRead.Rows
        assertEquals(listOf("d-1"), read.rows.map { it.string("id") })
        assertEquals(listOf("work"), read.missing)
        assertEquals("an answer with no header tag falls back to the body's own", "", read.tag)
    }

    @Test fun aBodyTagIsUsedWhenTheHeaderIsMissing() {
        val withTag = """{"profiles":{"default":{"sessions":[]}},"etag":"\"body-1\""}"""
        assertEquals("\"body-1\"", (historyAllOutcome(200, withTag, listOf("default"), "") as HistoryAllRead.Rows).tag)
    }

    @Test fun anUnchangedListKeepsTheDrawnRowsAndIsNotAnEmptyHistory() {
        // 304 carries no body at all: reading it as rows would blank the drawer.
        assertEquals(HistoryAllRead.Unchanged, historyAllOutcome(304, "", listOf("default", "work"), "\"all-1\""))
        assertEquals(HistoryAllRead.Unchanged, historyAllOutcome(304, "", emptyList(), ""))
    }

    @Test fun aCallerWithNoSavedCatalogueTakesTheAnswersOwnOrder() {
        // A phone that has never listed profiles asks with nothing: the body is then both the set and the order, so no
        // catalogue read has to happen in front of the one read that replaces it.
        val read = historyAllOutcome(200, answer, emptyList(), "") as HistoryAllRead.Rows
        assertEquals("every profile the answer carried, and its rows with it",
            setOf("d-1", "d-2", "w-1"), read.rows.map { it.string("id") }.toSet())
        assertEquals("each profile's rows stay together, as one profile's read would have answered them",
            read.profiles, read.rows.map { it.string("profile") }.distinct())
        assertEquals("the order it used is the answer's own", 2, read.profiles.size)
        assertTrue("the answer's profiles are the ones it read", read.profiles.containsAll(listOf("default", "work")))
        assertEquals("nothing was asked for, so nothing the answer refused is hidden", listOf("private", "work"), read.missing)
    }

    @Test fun everyAnswerThisAppCannotUseFallsBackToThePerProfileReads() {
        // An older plugin has no such route: the loop is the answer, not an empty list.
        assertEquals(HistoryAllRead.Unsupported, historyAllOutcome(404, "", listOf("default"), ""))
        // A failure must not be read as "no chats".
        assertEquals(HistoryAllRead.Unsupported, historyAllOutcome(500, "", listOf("default"), ""))
        assertEquals(HistoryAllRead.Unsupported, historyAllOutcome(403, "", listOf("default"), ""))
        // A 200 this app cannot parse, or one with no profiles object, is not rows either.
        assertEquals(HistoryAllRead.Unsupported, historyAllOutcome(200, "not json", listOf("default"), ""))
        assertEquals(HistoryAllRead.Unsupported, historyAllOutcome(200, """{"sessions":[]}""", listOf("default"), ""))
        assertEquals(HistoryAllRead.Unsupported, historyAllOutcome(200, "", listOf("default"), ""))
    }

    @Test fun anAnswerWithNoRowsIsStillAnAnswer() {
        // An account whose profiles hold no chats: the drawer must draw its empty state, not fall back and read again.
        val empty = historyAllOutcome(200, """{"profiles":{"default":{"sessions":[]}},"missing":[]}""", listOf("default"), "\"e\"")
        assertTrue(empty is HistoryAllRead.Rows)
        assertTrue((empty as HistoryAllRead.Rows).rows.isEmpty())
        println("PERF_APP_HISTORY_ALL_OK")
    }

    /**
     * Root, 10 Dec round 4c: the drawer holds chats with messages, so a full page is only the drawer's list when every
     * row in it is one. A page holding a chat with no messages has pushed an older chat out of the window; drawing it
     * would show a chat the drawer hides and miss one it should show.
     */
    @Test fun aFullPageHoldingAChatTheDrawerHidesIsRefusedInsteadOfDrawn() {
        val page = (1..200).joinToString(",") { n ->
            if (n == 7) """{"id":"c-$n","message_count":0,"source":"cli"}""" else """{"id":"c-$n","message_count":3,"source":"cli"}"""
        }
        val read = historyAllOutcome(200, """{"profiles":{"default":{"sessions":[$page]}}}""", listOf("default"), "\"t\"") as HistoryAllRead.Rows
        assertEquals("a full page with an empty chat cannot be this drawer's list",
            HistoryAllRead.Unsupported, historyAllForDrawer(read, 200, emptySet()))
    }

    @Test fun aPageTheStoreCutShortKeepsItsChatsAndDropsTheRowsTheDrawerHides() {
        val short = historyAllOutcome(200,
            """{"profiles":{"default":{"sessions":[{"id":"a","message_count":2,"source":"cli"},
                {"id":"empty","message_count":0,"source":"cli"},{"id":"cron","message_count":4,"source":"cron"},
                {"id":"thread","message_count":0,"source":"android_thread"}]}}}""",
            listOf("default"), "\"s\"") as HistoryAllRead.Rows
        val kept = historyAllForDrawer(short, 200, setOf("cron")) as HistoryAllRead.Rows
        assertEquals("the complete page keeps its chats and its empty threads, and drops the rows this drawer hides",
            listOf("a", "thread"), kept.rows.map { it.string("id") })
        assertEquals("its tag still describes the answer it was", "\"s\"", kept.tag)
    }

    /**
     * The route caps every profile on its own, so two short pages together may pass the limit without either being cut
     * short. Reading the pages together as one would refuse a complete answer and pay the slow read for nothing.
     */
    @Test fun twoShortProfilesTogetherAreTheDrawersListEvenPastTheLimit() {
        val first = (1..120).joinToString(",") { n ->
            if (n == 5) """{"id":"a-$n","message_count":0,"source":"cli"}""" else """{"id":"a-$n","message_count":2,"source":"cli"}"""
        }
        val second = (1..120).joinToString(",") { n -> """{"id":"b-$n","message_count":2,"source":"cli"}""" }
        val read = historyAllOutcome(200,
            """{"profiles":{"default":{"sessions":[$first]},"work":{"sessions":[$second]}}}""",
            listOf("default", "work"), "\"t\"") as HistoryAllRead.Rows
        val kept = historyAllForDrawer(read, 200, emptySet()) as HistoryAllRead.Rows
        assertEquals("both profiles ended inside the window, so the answer is complete: one empty chat is dropped and nothing else",
            239, kept.rows.size)
    }

    @Test fun aFullPageOfTheDrawersOwnChatsIsTheDrawersList() {
        val page = (1..200).joinToString(",") { n -> """{"id":"c-$n","message_count":${n % 5 + 1},"source":"cli"}""" }
        val read = historyAllOutcome(200, """{"profiles":{"default":{"sessions":[$page]}}}""", listOf("default"), "\"t\"") as HistoryAllRead.Rows
        val kept = historyAllForDrawer(read, 200, emptySet()) as HistoryAllRead.Rows
        assertEquals("every chat in a full page is drawn, in the answer's order",
            (1..200).toList(), kept.rows.map { it.string("id").removePrefix("c-").toInt() })
        assertEquals("a 304 still means the drawn rows stay",
            HistoryAllRead.Unchanged, historyAllForDrawer(HistoryAllRead.Unchanged, 200, emptySet()))
        assertEquals("a failed read still falls back",
            HistoryAllRead.Unsupported, historyAllForDrawer(HistoryAllRead.Unsupported, 200, emptySet()))
    }
}
