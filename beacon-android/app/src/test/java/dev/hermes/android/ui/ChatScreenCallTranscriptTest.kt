package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.voice.CallTranscript
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatScreenCallTranscriptTest {
    @Test fun findCountsMessagesAndCallAnchorsAndMarksTheirVisibleText() = runBlocking {
        val groups = groupCallTranscriptEvents(listOf(
            CallTranscript("call-one:user:1", "user", "Hidden orchid clue", turnId = "1"),
            CallTranscript("call-one:assistant:2", "assistant", "First reply", turnId = "2"),
            CallTranscript("call-one:user:3", "user", "Second question", turnId = "3"),
            CallTranscript("call-one:assistant:4", "assistant", "Second reply", turnId = "4"),
            CallTranscript("call-one:user:5", "user", "Third question", turnId = "5"),
        ) + listOf(
            CallTranscript("call-two:user:1", "user", "Another call", turnId = "1"),
        ))

        val rows = listOf(
            Message("message", "user", "An orchid reply"),
            Message("anchor-one", "assistant", ""),
            Message("anchor-two", "assistant", ""),
        ).withIndex().toList()
        val result = buildChatFindResult(
            rows, emptyMap(), mapOf("anchor-one" to "call-one", "anchor-two" to "call-two"), groups, "ORCHID",
        )

        assertEquals(2, result.ids.size)
        assertEquals(listOf("message", "anchor-one"), result.ids)
        assertEquals(listOf(3..8), result.marks["An orchid reply"])
        assertEquals(listOf(7..12), result.marks["Hidden orchid clue"])
        assertEquals(null, result.marks["Third question"])
        assertEquals(null, result.marks["Another call"])
    }
}
