package dev.hermes.android.chatqa

import dev.hermes.android.Message
import dev.hermes.android.ui.CallTranscriptGroup
import dev.hermes.android.ui.buildChatFindResult
import dev.hermes.android.voice.CallTranscript
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** CHATQA-121 D11 regression: ChatScreen trims the space a keyboard adds after a picked word. */
class FindQueryTrimTest {
    @Test fun aTrailingSpaceStillFindsAndMarksACallLineThatEndsWithTheWord() = runBlocking {
        val chat = File("src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText()
        assertTrue(chat.contains("val findQuery = search.trim()"))
        val text = "book a table for dinner"
        val group = CallTranscriptGroup("call-1", listOf(CallTranscript("call-1:user:1", "user", text)))
        val rows = listOf(IndexedValue(0, Message("anchor", "assistant", "")))
        for (input in listOf("dinner", "dinner ", "  dinner  ")) {
            val result = buildChatFindResult(rows, emptyMap(), mapOf("anchor" to "call-1"), listOf(group), input.trim())
            assertEquals(listOf("anchor"), result.ids)
            assertEquals(listOf(17..22), result.marks[text])
        }
    }
}
