package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 148: the chats a reply names, as Hermes writes them. Synthetic ids only. */
class SessionReferencesTest {
    private val at = "${'@'}session:"
    private val titles = mapOf("a1" to SessionLook("Sea_animals [2]"), "gone" to SessionLook(opens = false))
    private fun names(text: String) = withSessionNames(text, "Earlier chat", inCode = false) { titles[it.session] ?: SessionLook() }
    private fun links(text: String) = withSessionLinks(text, "Earlier chat", "work", "42") { titles[it.session] ?: SessionLook() }

    @Test fun aNamedChatIsReadWithOrWithoutAProfileAndPunctuationStaysOutside() {
        assertEquals(listOf("work" to "a1", "" to "20261223_101112_ab12cd", "home" to "b:2"),
            sessionReferences("See ${at}work/a1, (${at}20261223_101112_ab12cd). And **${at}\"home/b:2\"**!").map { it.profile to it.session })
        assertTrue(sessionReferences("mail me${at}a1 or https://example.com/${at}a1 or ${at}<id>").isEmpty())
    }

    @Test fun codeStaysAsItIsWritten() {
        val text = "Type `${at}a1` or\n\n```\n${at}a1\n```\n\n    ${at}a1\n"
        assertEquals(text, links(text))
        assertEquals(text, names(text))
    }

    @Test fun copySpeechAndNoticesCarryTitlesNeverIds() {
        assertEquals("In Sea_animals [2], Earlier chat and Earlier chat.", names("In ${at}work/a1, ${at}gone and ${at}other/new."))
    }

    @Test fun aReplyLinksTheTitleAndAChatThatCannotOpenIsOnlyWords() {
        assertEquals("[Sea\\_animals \\[2\\]](session://a1?profile=work&reply=42), Earlier chat, [Earlier chat](session://new?profile=home&reply=42)",
            links("${at}a1, ${at}gone, ${at}home/new"))
        assertEquals("[the walrus](session://a1?profile=work&reply=42)", links("[the walrus](${at}a1)"))
        assertEquals("See the walrus.", links("See [the walrus](${at}work/gone)."))
        assertEquals("See the walrus.", names("See [the walrus](${at}work/a1)."))
        assertEquals(SessionLink("work", "a1", "42"), sessionLink("session://a1?profile=work&reply=42"))
        assertEquals(null, sessionLink("session://a1"))
        assertEquals("an address that is no text", null, sessionLink("session://a%zz?profile=work&reply=1"))
    }

    /** Chinese is written without a space, and an Arabic word may lean on the name; neither is a mail address. */
    @Test fun aNameRightAfterAWordOfAnotherScriptIsRead() {
        assertEquals("看[Sea\\_animals \\[2\\]](session://a1?profile=work&reply=42)吧", links("看${at}work/a1吧"))
        assertEquals("فيSea_animals [2]", names("في${at}a1"))
        assertEquals("看", withoutHalfSession("看${at}wor"))
        assertEquals("في", withoutHalfSession("في${'@'}sess"))
    }

    @Test fun aHalfWrittenNameWaits() {
        for (half in listOf("${'@'}", "${'@'}sess", at, "${at}wor", "${at}work/a1")) assertEquals("See ", withoutHalfSession("See $half"))
        for (whole in listOf("See ${at}work/a1 now", "me${'@'}sess", "ask ${'@'}sam")) assertEquals(whole, withoutHalfSession(whole))
    }

    @Test fun onlyTheUnfinishedLastWordCanBeAHalfName() {
        val answer = "See ${at}work/abc " + "more words ".repeat(2_000)
        assertEquals(answer, withoutHalfSession(answer))
        assertEquals(answer, withoutHalfSession(answer + "${'@'}se"))
        for (prefix in listOf("x", "_", "/", "0")) {
            val literal = "$prefix${at}work/abc"
            assertEquals(literal, withoutHalfSession(literal))
        }
        assertEquals("", withoutHalfSession("${at}work/abc"))
        assertEquals("中", withoutHalfSession("中${at}work/abc"))
    }

    @Test fun theMessageComesFromTheSearchsOwnAnswer() {
        val answer = """{"results": [{"session_id": "a1", "snippet": "say \"session_id\": \"b2\"", "match_message_id": 7}, {"session_id": "b2", "match_message_id": 9, "snip"""
        assertEquals(listOf(7L, 9L, 0L), listOf("a1", "b2", "c3").map { searchedMessage(answer, it) })
    }

    @Test fun onlyTheReplysOwnTurnIsAsked() {
        fun row(id: Int, role: String, tool: String = "", kind: String = "") = json("id" to id, "role" to role, "tool_name" to tool, "display_kind" to kind)
        val rows = listOf(row(1, "user"), row(2, "tool", "session_search"), row(3, "assistant"), row(4, "user"), row(5, "tool", "session_search"),
            row(6, "user", kind = "steer"), row(7, "tool", "web_search"), row(8, "tool", "session_search"), row(9, "assistant"))
        assertEquals(listOf(8, 5), searchesBefore(rows, "9").map { it.getInt("id") })
        assertEquals(emptyList<Int>(), searchesBefore(rows, "").map { it.getInt("id") })
    }

    @Test fun speechAndNoticesNameAChatInCodeToo() =
        assertEquals("`Sea_animals [2]`", withSessionNames("`${at}work/a1`", "Earlier chat", inCode = true) { titles[it.session] ?: SessionLook() })
}
