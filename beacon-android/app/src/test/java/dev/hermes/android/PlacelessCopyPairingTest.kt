package dev.hermes.android

import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * fixrev-send-129 part 5 (REREVIEW-FIXES-129 NIT 6): a send saved before 1.1.33 (or sent by the outbox) never named the row the chat ended on, so the copy
 * the chat keeps of it (one grey tick) had no place to look for its row and showed beside Hermes' own. It now pairs only with the one unpaired row with its
 * words that Hermes saved within two minutes of the tap, after the last row this phone itself sent before the tap. Anything less certain keeps the copy.
 */
class PlacelessCopyPairingTest {
    private val tap = 1_800_000_000_000L
    private val words = "Synthetic words from before 1.1.33"
    private val copy = QueuedMessage(words, id = "old-send", createdAt = tap, state = "settled", outcome = UNCONFIRMED_OUTCOME, afterRowId = null, sentAt = tap)
    private fun row(id: String, text: String, at: Long?, role: String = "user", stamp: String? = null) = json("row_id" to id, "role" to role, "content" to text).apply {
        if (at != null) put("timestamp", at / 1000.0)
        if (stamp != null) put("display_metadata", json("submission_id" to stamp))
    }
    private val earlier = listOf(row("1", "Synthetic earlier question", tap - 600_000), row("2", "Synthetic earlier answer", tap - 590_000, "assistant"))
    private fun pairs(vararg later: JSONObject, item: QueuedMessage = copy, sentHere: Map<String, String> = emptyMap()) =
        acceptedRowPairs(listOf(item), earlier + later, sentHere)
    private val none = emptyMap<String, String>()

    @Test fun theOneRowWithItsWordsInsideItsWindowIsItsRow() {
        val own = row("3", words, tap + 4_000)
        assertEquals(mapOf("old-send" to "3"), pairs(own))
        val messages = (earlier + own).mapIndexed { i, r -> Message.from(r, i, "chat-a") }
        assertEquals("before: Hermes' row and the copy", 2, chatTimelineMessages(messages, listOf(copy)).count { it.text == words })
        assertEquals("after: Hermes' row once", listOf("1", "2", "3"), chatTimelineMessages(messages, listOf(pairedCopy(copy, "3"))).map { it.id })
        // A queued record from then saved no send time: its tap is when it was written.
        assertEquals(mapOf("old-send" to "3"), pairs(own, item = copy.copy(sentAt = 0)))
        assertEquals("the window's last moment", mapOf("old-send" to "3"), pairs(row("3", words, tap + LEGACY_COPY_WINDOW_MS)))
    }

    @Test fun twoRowsWithItsWordsInsideItsWindowKeepTheCopy() {
        assertEquals(none, pairs(row("3", words, tap + 4_000), row("4", "Synthetic reply", tap + 6_000, "assistant"), row("5", words, tap + 30_000)))
    }

    @Test fun aRowOutsideItsWindowKeepsTheCopy() {
        assertEquals("saved too late", none, pairs(row("3", words, tap + LEGACY_COPY_WINDOW_MS + 1_000)))
        assertEquals("saved before the tap", none, pairs(row("3", words, tap - 1_000)))
        // One row inside and one outside: the one inside is its row.
        assertEquals(mapOf("old-send" to "5"), pairs(row("3", words, tap - 60_000), row("5", words, tap + 4_000)))
    }

    @Test fun aRowThisPhoneSentBeforeTheTapIsNeverItsRowWhateverTheClocksSay() {
        // Hermes' clock runs ahead: an earlier identical message this phone sent (its receipt is before the tap) reads as inside the window.
        val earlierSame = row("3", words, tap + 2_000)
        val own = row("5", words, tap + 6_000)
        assertEquals("unknown which: kept", none, pairs(earlierSame, own))
        assertEquals(mapOf("old-send" to "5"), pairs(earlierSame, own, sentHere = mapOf("message-time:user:3" to (tap - 5_000).toString())))
        // A row this phone sent after the tap is another send's, never this copy's.
        assertEquals(none, pairs(row("5", words, tap + 6_000), sentHere = mapOf("message-time:user:5" to (tap + 1_000).toString())))
    }

    @Test fun anUndatedOrStampedRowWithItsWordsKeepsTheCopy() {
        assertEquals("no time", none, pairs(row("3", words, null)))
        assertEquals("one dated, one not", none, pairs(row("3", words, tap + 4_000), row("5", words, null)))
        assertEquals("stamped: that send's row", none, pairs(row("3", words, tap + 4_000, stamp = "another-send")))
        assertEquals("other words", none, pairs(row("3", "Synthetic other words", tap + 4_000)))
    }

    @Test fun onlyACopyKeptWithoutAPlacePairsThisWay() {
        val own = row("3", words, tap + 4_000)
        assertEquals("no tap known", none, pairs(own, item = copy.copy(createdAt = 0, sentAt = 0)))
        assertEquals("not a kept copy", none, pairs(own, item = copy.copy(state = "accepted", outcome = "")))
        assertEquals("already has its row", none, pairs(own, item = copy.copy(rowId = "9")))
        // A copy that knows where the chat ended keeps the rule it had: the first user row after that one.
        assertEquals(mapOf("old-send" to "3"), pairs(row("3", words, tap + LEGACY_COPY_WINDOW_MS * 10), item = copy.copy(afterRowId = "2")))
    }
}
