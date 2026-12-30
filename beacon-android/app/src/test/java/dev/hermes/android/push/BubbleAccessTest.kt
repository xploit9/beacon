package dev.hermes.android.push

import dev.hermes.android.core.Scope
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.hermes.android.Message

/** Root Should 7: the bubble's authorization gate refuses before any cached chat text is read. */
class BubbleAccessTest {
    private val scope = Scope("https://hermes.example.com", "owner-1", "work", "chat-a")

    private fun cache(vararg texts: String): String = JSONObject().put("session_id", "chat-a").put("title", "Synthetic chat")
        .put("messages", JSONArray().apply {
            texts.forEachIndexed { i, text -> put(JSONObject().put("id", "m$i").put("role", if (i % 2 == 0) "assistant" else "user").put("content", text)) }
        }).toString()

    private suspend fun load(
        session: String = "chat-a", source: String = "source_1", event: String = "event_1",
        scopeFor: (String) -> Scope? = { scope }, admissionFor: (Scope) -> String? = { "admission_1" },
        authorized: (Scope, String) -> Boolean = { _, _ -> true }, read: suspend (Scope) -> String? = { cache("Synthetic answer") },
    ): BubbleChat? = loadChatBubble(session, source, event, scopeFor, admissionFor, authorized, read)

    @Test fun invalidIdsNeverReachTheScopeOrCache() = runTest {
        var calls = 0
        for ((session, source, event) in listOf(
            Triple("", "source_1", "event_1"), Triple("chat-a", "bad/ref", "event_1"), Triple("chat-a", "source_1", "."),
        )) {
            assertNull(loadChatBubble(session, source, event, { calls++; scope }, { calls++; "admission_1" }, { _, _ -> calls++; true }, { calls++; cache("Synthetic answer") }))
        }
        assertEquals(0, calls)
    }

    @Test fun aMissingBindingAdmissionOrRevokedAuthorityReturnsNothingAndReadsNoCache() = runTest {
        var reads = 0
        assertNull(load(scopeFor = { null }, read = { reads++; cache("Synthetic answer") }))
        assertNull(load(admissionFor = { null }, read = { reads++; cache("Synthetic answer") }))
        assertNull(load(authorized = { _, _ -> false }, read = { reads++; cache("Synthetic answer") }))
        assertEquals("no cache text is read before authority is proven", 0, reads)
    }

    @Test fun theBoundAuthorizedBubbleReadsOnlyItsOwnScopesSessionAndKeepsTheNewestTwenty() = runTest {
        val rows = (1..26).map { i -> "Synthetic reply $i" }.toTypedArray()
        var readScope: Scope? = null
        val chat = requireNotNull(load(read = { readScope = it; cache(*rows) }))
        assertEquals(scope, readScope)
        assertEquals("chat-a", chat.session)
        assertEquals("Synthetic chat", chat.title)
        assertEquals("source_1", chat.source)
        assertEquals("event_1", chat.event)
        assertEquals(20, chat.messages.size)
        assertEquals(listOf("Synthetic reply 7", "Synthetic reply 8", "Synthetic reply 9", "Synthetic reply 10"), chat.messages.take(4).map { it.text })
        assertEquals("Synthetic reply 26", chat.messages.last().text)
    }

    @Test fun hiddenBlankAndSteeringRowsStayOutOfTheBubble() = runTest {
        val raw = JSONObject().put("session_id", "chat-a").put("title", "Synthetic chat").put("messages", JSONArray().apply {
            put(JSONObject().put("id", "m1").put("role", "assistant").put("content", "Visible answer"))
            put(JSONObject().put("id", "m2").put("role", "assistant").put("content", "   "))
            put(JSONObject().put("id", "m3").put("role", "assistant").put("content", "Hidden row").put("display_kind", "hidden"))
            put(JSONObject().put("id", "m4").put("role", "user").put("content", "Synthetic follow-up"))
            put(JSONObject().put("id", "m5").put("role", "user").put("content", "[System: continue]"))
        }).toString()
        val chat = requireNotNull(load(read = { raw }))
        assertEquals(listOf("Visible answer", "Synthetic follow-up"), chat.messages.map { it.text })
    }

    @Test fun aScheduledPostStandsUnderItsJobsNameWithoutHermesLabel() = runTest {
        fun post(id: Int, words: String) = JSONObject().put("id", id).put("role", "user").put("display_kind", "cron_delivery")
            .put("content", "[Cron delivery: Tide times]$words").put("display_metadata", JSONObject().put("job", "Tide times"))
        val rows = JSONArray().put(post(1, "\nHigh tide is at 4:17 PM.")).put(post(2, ""))
        val chat = requireNotNull(load(read = { JSONObject().put("session_id", "chat-a").put("messages", rows).toString() }))
        assertEquals(listOf("Tide times" to "High tide is at 4:17 PM.", "" to "Tide times"), chat.messages.map { it.sender to it.text })
    }

    @Test fun toolResultsStayOutOfTheBubbleAndLeaveRoomForTheQuestion() = runTest {
        val rows = JSONArray().put(JSONObject().put("id", 1).put("role", "user").put("content", "Run it"))
        repeat(25) { step ->
            rows.put(JSONObject().put("id", 2 + 2 * step).put("role", "assistant").put("content", ""))
            rows.put(JSONObject().put("id", 3 + 2 * step).put("role", "tool").put("tool_name", "terminal").put("content", "{\"output\": \"started\", \"exit_code\": 0}"))
        }
        rows.put(JSONObject().put("id", 60).put("role", "assistant").put("content", "Done"))
        val chat = requireNotNull(load(read = { JSONObject().put("session_id", "chat-a").put("messages", rows).toString() }))
        assertEquals(listOf("Run it", "Done"), chat.messages.map { it.text })
    }

    @Test fun failedScheduleRowsUseTheProjectedNameAndCauseInTheBubble() = runTest {
        val name = "Daily [east]: résumé"
        val notice = "\u26A0 Cron '$name' failed: its script timed out. Synthetic report"
        val rows = JSONArray()
            .put(JSONObject().put("id", "typed").put("role", "user").put("display_kind", "cron_delivery").put("content", "[Cron delivery: $name]\n$notice"))
            .put(JSONObject().put("id", "mirror").put("role", "user").put("content", "[Cron delivery: $name]\n$notice"))
            .put(JSONObject().put("id", "diagnostic").put("role", "user").put("display_kind", "internal_notification")
                .put("content", notice).put("display_metadata", JSONObject().put("presentation", "notice")
                    .put("completion_note", "cron").put("display_text", "Stored diagnostic").put("job_name", name)))
        val chat = requireNotNull(load(read = { JSONObject().put("source", "telegram").put("messages", rows).toString() }))
        assertEquals(listOf("typed", "mirror", "diagnostic"), chat.messages.map { it.id })
        for (message in chat.messages) {
            assertEquals(name, message.sender)
            assertEquals("The script timed out.", message.text)
        }
    }

    @Test fun aPhotoWithoutWordsStaysAsItsCamera() = runTest {
        val raw = JSONObject().put("session_id", "chat-a").put("title", "Synthetic chat").put("messages", JSONArray()
            .put(JSONObject().put("id", "m1").put("role", "user").put("content", "What do you see in this image?\n\n[Image attached at: /home/example/up_1.jpg]\n[screenshot]"))
            .put(JSONObject().put("id", "m2").put("role", "assistant").put("content", "A synthetic harbour."))).toString()
        val rows = requireNotNull(load(read = { raw })).messages
        assertEquals(listOf("\uD83D\uDCF7", "A synthetic harbour."), rows.map { it.text })
        assertEquals("the chat list shows the same", "\uD83D\uDCF7" to "user", dev.hermes.android.ui.chatListLine(rows.first().copy(text = "")))
    }

    @Test fun aVoiceMessageWithoutWordsStaysAsItsMic() = runTest {
        val raw = JSONObject().put("session_id", "chat-a").put("title", "Synthetic chat").put("messages", JSONArray().put(
            JSONObject().put("id", "m1").put("role", "user")
                .put("content", "[voice message could not be transcribed automatically; the audio is available at: /home/example/aud_5f2a.ogg]"),
        )).toString()
        assertEquals(listOf(dev.hermes.android.ui.MIC), requireNotNull(load(read = { raw })).messages.map { it.text })
    }

    /** A bubble closed and opened again before Hermes answered still shows what was sent from it; the saved answer takes its place. */
    @Test fun whatWasSentStaysUntilTheSavedChatHasSomethingNew() {
        fun row(id: String) = Message(id, "user", "Synthetic $id", sessionId = "chat-a")
        val sent = listOf(row("local:1"), row("local:2"))
        val shown = listOf(row("m1"), row("m2")) + sent
        assertEquals("the older copy read again", sent, unansweredBubbleRows(shown, listOf(row("m1"), row("m2"))))
        assertEquals("the copy with the answer", emptyList<Message>(), unansweredBubbleRows(shown, listOf(row("m1"), row("m2"), row("m3"), row("m4"))))
        assertEquals("the first row of an empty chat", sent, unansweredBubbleRows(sent, emptyList()))
        assertEquals("nothing was sent", emptyList<Message>(), unansweredBubbleRows(listOf(row("m1")), listOf(row("m1"))))
    }

    @Test fun corruptAndMissingCacheEntriesHaveDifferentOutcomes() = runTest {
        assertTrue(runCatching { load(read = { "{not json" }) }.exceptionOrNull() is org.json.JSONException)
        assertNull(load(read = { null }))
    }
}
