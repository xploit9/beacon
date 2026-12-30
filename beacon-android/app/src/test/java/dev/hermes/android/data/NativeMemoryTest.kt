package dev.hermes.android.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeMemoryTest {
    @Test fun selectedProviderOnlyAndExactSaveRevision() {
        val status = JSONObject("""{"active":"hindsight","providers":[{"name":"byterover","available":false,"configured":true},{"name":"hindsight","available":true,"configured":true}]}""")
        val notes = JSONObject("""{"documents":[{"target":"user","content":"My preferences","revision":"original","enabled":true,"limit":1375}]}""")
        val state = NativeMemoryState.parse("owner:profile", status, notes)
        assertEquals("hindsight", state.activeLabel)
        assertTrue(state.providerReady)
        val body = state.documents.single().saveBody("New preferences")
        assertEquals("original", body.getString("revision"))
        assertEquals("user", body.getString("target"))
        assertEquals("New preferences", body.getString("content"))
    }
    @Test fun missingSelectedProviderIsNotAdvertisedAsReady() {
        val state = NativeMemoryState.parse("scope", JSONObject("""{"active":"hindsight","providers":[]}"""), JSONObject("""{"documents":[]}"""))
        assertFalse(state.providerReady)
        assertEquals("hindsight", state.activeLabel)
    }

    @Test fun aReportedMemoryStatusTakesPrecedenceOverConfigurationFlags() {
        fun ready(status: String): Boolean {
            val payload = JSONObject("""{"active":"example-recall","providers":[{"name":"example-recall","available":true,"configured":true,"status":"$status"}]}""")
            return NativeMemoryState.parse("owner:profile", payload, JSONObject()).providerReady
        }
        assertFalse(ready("unavailable"))
        assertTrue(ready("ready"))
    }

    @Test fun editingOneNoteKeepsEveryOtherNoteTheCommentsAndCrLfSeparators() {
        val original = "<!-- managed -->\none\r\n§\r\ntwo\r\n§\r\nthree\r\n"
        val edited = memoryReplaceNote(original, 1, "new words")!!
        assertEquals("<!-- managed -->\none\r\n§\r\nnew words\r\n§\r\nthree\r\n", edited)
        assertEquals(listOf("one", "new words", "three"), memoryEntries(edited))
    }

    @Test fun deletingOneNoteRemovesOnlyThatNoteAndOneSeparator() {
        val original = "one\n§\ntwo\n§\nthree\n"
        assertEquals("one\n§\nthree\n", memoryDeleteNote(original, 1))
        assertEquals("two\n§\nthree\n", memoryDeleteNote(original, 0))
        assertEquals("one\n§\ntwo\n", memoryDeleteNote(original, 2))
        assertEquals("", memoryDeleteNote("only one\n", 0))
        assertNull(memoryDeleteNote(original, 3))
    }

    @Test fun aReplacementCannotAddAnotherSeparatorOrEraseTheNote() {
        val original = "one\n§\ntwo"
        assertNull(memoryReplaceNote(original, 0, "  "))
        assertNull(memoryReplaceNote(original, 0, "first\n§\nsecond"))
        assertNull(memoryReplaceNote(original, 2, "new"))
    }
}
