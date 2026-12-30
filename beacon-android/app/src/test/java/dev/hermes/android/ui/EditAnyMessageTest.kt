package dev.hermes.android.ui

import dev.hermes.android.ChatState
import dev.hermes.android.attachmentPreparationBlocksReplace
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.Scope
import dev.hermes.android.replacementUndoBody
import dev.hermes.android.shownTailRow
import dev.hermes.android.shownUserRow
import dev.hermes.android.undoWaits
import dev.hermes.android.data.TurnFix
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Item 313 (owner, 14 Dec 2026): Edit is offered on every live message the owner sent, each rewinding to its own row and
 * the chat's current tail; the newest turn keeps its Try again, and a message carrying files has no in-place Edit.
 */
class EditAnyMessageTest {
    private val rows = listOf(
        json("row_id" to 11, "role" to "user", "content" to "Plan a quiet Friday."),
        json("row_id" to 12, "role" to "assistant", "content" to "Walk by the river."),
        json("row_id" to 21, "role" to "user", "content" to "Book a table."),
        json("row_id" to 22, "role" to "assistant", "content" to "Booked for seven."),
        json("row_id" to 31, "role" to "user", "content" to "Send the address."),
        json("row_id" to 32, "role" to "assistant", "content" to "Sent."),
    )

    private fun chat(vararg extra: org.json.JSONObject) = ChatState(
        sessionId = "chat-a",
        raw = json("messages" to JSONArray(rows + extra.toList())),
        messages = (rows + extra.toList()).mapIndexed { index, row -> dev.hermes.android.Message.from(row, index, "chat-a") },
    )

    private fun chatRows(list: List<org.json.JSONObject>) = ChatState(
        sessionId = "chat-a",
        raw = json("messages" to JSONArray(list)),
        messages = list.mapIndexed { index, row -> dev.hermes.android.Message.from(row, index, "chat-a") },
    )

    /** Row 238: Undo names the chat's last saved row, and none while the owner's own newest turn has no saved row on the page yet. */
    @Test fun undoNamesTheLastRowShownUnlessHisOwnTurnIsNewer() {
        val sent = dev.hermes.android.core.QueuedMessage("Just sent", state = "sent")
        assertEquals(32L, shownTailRow(chat()))
        assertEquals("a paired copy is on the page", 32L, shownTailRow(chat().copy(queued = listOf(sent.copy(rowId = "31")))))
        assertEquals("a waiting message is not on Hermes", 32L, shownTailRow(chat().copy(queued = listOf(sent.copy(state = "queued")))))
        assertNull(shownTailRow(chat().copy(queued = listOf(sent))))
        assertNull(shownTailRow(chat().copy(streamId = "run")))
        assertNull(shownTailRow(chat(json("role" to "assistant", "content" to "Just answered."))))
        assertNull("the reply is not read back yet", shownTailRow(chat(json("row_id" to 41, "role" to "user", "content" to "Just asked."))))
        assertNull("the page shows more than its saved rows", shownTailRow(chat().let { it.copy(messages = it.messages + dev.hermes.android.Message("live-1", "assistant", "Just answered.")) }))
    }

    /** Row 238: without a saved answer at the end, Undo names the newest message he sees; while his own has no row it waits, never taking the one before. */
    @Test fun undoNamesTheNewestMessageHeSeesAndWaitsWhileHisOwnHasNoRow() {
        val sent = dev.hermes.android.core.QueuedMessage("Just sent", state = "accepted")
        val asked = json("row_id" to 41, "role" to "user", "content" to "Just asked.")
        assertEquals("right after the reply", 41L, shownUserRow(chat(asked)))
        assertTrue(undoWaits(chat().copy(queued = listOf(sent))))
        assertTrue("the first message of a chat", undoWaits(chatRows(emptyList()).copy(queued = listOf(sent))))
        assertEquals("a running reply, and one that is only read back", listOf(true, false), listOf("Responding", "Finishing").map { undoWaits(chat().copy(streamId = "run", status = it)) })
        assertTrue("Hermes has not answered his send yet", undoWaits(chat().copy(uncertain = "send-1")))
        for ((why, other) in listOf("a waiting message is not on Hermes" to sent.copy(state = "queued"), "one Hermes took off the list has no row to wait for" to sent.copy(state = "settled"),
            "a steer belongs to the turn" to sent.copy(kind = "steer"), "a message with its row" to sent.copy(rowId = "31"))) assertFalse(why, undoWaits(chat().copy(queued = listOf(other))))
        assertEquals("rows that are not his", 41L, shownUserRow(chat(asked, json("row_id" to 42, "role" to "user", "content" to "Scaffold", "display_kind" to "hidden"),
            json("row_id" to 43, "role" to "user", "content" to "[System: model switched]"), json("row_id" to 44, "role" to "user", "content" to "Old", "archived" to true))))
        val older = chatRows(listOf(json("role" to "user", "content" to "Hello."), json("role" to "assistant", "content" to "Hi.")))
        assertEquals("an older Hermes gives no rows, and Undo goes on", 0L to false, shownUserRow(older) to undoWaits(older.copy(queued = listOf(sent))))
        assertEquals("a steer is a turn of its own, as in Hermes' /undo", 42L, shownUserRow(chat(asked, json("row_id" to 42, "role" to "user", "content" to "Shorter", "display_kind" to "steer"))))
        assertNull("a turn stopped in a tool", shownTailRow(chat(asked, json("row_id" to 42, "role" to "tool", "content" to "{}"))))
    }

    @Test fun everyTurnIsEditableAtItsOwnRowAndTheChatsCurrentTail() {
        val turns = savedTurnsForMessageMenu(chat())
        val first = turns.values.first { it.userRowId == 11L }
        assertEquals(32L, first.tailRowId)
        assertEquals("Plan a quiet Friday.", first.text)
        assertEquals(5, first.afterCount)
        val middle = turns.values.first { it.userRowId == 21L }
        assertEquals(32L, middle.tailRowId)
        assertEquals(3, middle.afterCount)
        val newest = turns.values.first { it.userRowId == 31L }
        assertEquals(1, newest.afterCount)
        assertTrue("the newest reply still gets Try again", turns.containsKey(newest.tailRowId.toString()))
    }

    @Test fun anArchivedOrFileBearingMessageHasNoInPlaceEdit() {
        val archived = json("row_id" to 5, "role" to "user", "content" to "Gone.", "archived" to true)
        val file = json("row_id" to 6, "role" to "user", "content" to "Read this.", "attachments" to JSONArray().put(json("name" to "report.pdf")))
        val turns = savedTurnsForMessageMenu(chat(archived, file))
        assertFalse(turns.values.any { it.text == "Gone." })
        assertFalse(turns.values.any { it.text == "Read this." })
    }

    @Test fun anOlderFailedReplyWithLaterTurnsHasNoRetryTarget() {
        val failed = listOf(
            json("row_id" to 11, "role" to "user", "content" to "Plan a quiet Friday."),
            json("row_id" to 12, "role" to "assistant", "content" to "The model failed.", "display_kind" to "failed_turn",
                "display_metadata" to json("error_surface" to json("code" to "server_error", "retryable" to true))),
            json("row_id" to 21, "role" to "user", "content" to "Try something else."),
            json("row_id" to 22, "role" to "assistant", "content" to "Done."),
        )
        val chat = ChatState(sessionId = "chat-a", raw = json("messages" to JSONArray(failed)),
            messages = failed.mapIndexed { index, row -> dev.hermes.android.Message.from(row, index, "chat-a") })
        val turns = savedTurnsForMessageMenu(chat)
        assertFalse("a retry on an older failed reply would silently drop the later turns", turns.containsKey("12"))
        assertTrue("the older prompt itself is still editable with its replacement warning", turns.containsKey("11"))
    }

    /** Hermes writes the failed line exactly when a tool ran first: user, assistant(tool_calls), tool, failed_turn (REVIEW-SEND-FILES-S2-FIX2 1). */
    private fun toolThenFailed(vararg later: org.json.JSONObject): ChatState {
        val list = listOf(
            json("row_id" to 11, "role" to "user", "content" to "What's on my calendar today?"),
            json("row_id" to 12, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(
                json("id" to "call_1", "type" to "function", "function" to json("name" to "calendar_list", "arguments" to "{}")))),
            json("row_id" to 13, "role" to "tool", "tool_call_id" to "call_1", "content" to "{\"events\": []}"),
            json("row_id" to 14, "role" to "assistant", "content" to "The model failed.", "display_kind" to "failed_turn",
                "display_metadata" to json("error_surface" to json("code" to "server_error", "retryable" to true))),
        ) + later.toList()
        return chatRows(list)
    }

    @Test fun aFailedTurnThatRanAToolKeepsItsTryAgain() {
        val chat = toolThenFailed()
        val turns = savedTurnsForMessageMenu(chat)
        val failedId = newestFailedTurnId(chat.messages)
        assertEquals("14", failedId)
        assertTrue("the failed line of the last turn is the retry target", turns.containsKey("14"))
        assertTrue(failedTurnFixVisible("14", failedId, TurnFix.TryAgain, turns["14"], authority = true))
        assertEquals("a tool-only row draws steps, not a message the edit replaces", 1, turns.getValue("11").afterCount)
    }

    @Test fun aFailedTurnThatRanAToolHasNoTryAgainOnceALaterTurnFollows() {
        val chat = toolThenFailed(json("row_id" to 21, "role" to "user", "content" to "Never mind."),
            json("row_id" to 22, "role" to "assistant", "content" to "Okay."))
        val turns = savedTurnsForMessageMenu(chat)
        assertFalse("retrying would silently drop the later turn", turns.containsKey("14"))
        assertFalse(failedTurnFixVisible("14", newestFailedTurnId(chat.messages), TurnFix.TryAgain, turns["14"], authority = true))
    }

    @Test fun aLongChatCountsReplacementBubblesInOnePass() {
        val turns = 4_000
        val rows = ArrayList<org.json.JSONObject>(turns * 2)
        for (turn in 0 until turns) {
            rows += json("row_id" to turn * 2 + 1, "role" to "user", "content" to "Question $turn")
            rows += json("row_id" to turn * 2 + 2, "role" to "assistant", "content" to "Answer $turn")
        }
        val messages = rows.mapIndexed { index, row -> dev.hermes.android.Message.from(row, index, "chat-a") }
        val chat = ChatState(sessionId = "chat-a", raw = json("messages" to JSONArray(rows)), messages = messages)
        val started = System.nanoTime()
        val menu = savedTurnsForMessageMenu(chat)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(turns * 2 - 1, menu.values.first { it.userRowId == 1L }.afterCount)
        assertEquals(3, menu.values.first { it.userRowId == (turns - 2) * 2L + 1 }.afterCount)
        assertEquals(1, menu.values.first { it.userRowId == (turns - 1) * 2L + 1 }.afterCount)
        assertTrue("counting a ${turns}-turn chat took ${elapsedMs} ms", elapsedMs < 2_000)
    }

    @Test fun theReplacementWarningCountsOnlyBubbles() {
        val rows = listOf(
            json("row_id" to 11, "role" to "user", "content" to "First."),
            json("row_id" to 12, "role" to "assistant", "content" to "Answer."),
            json("row_id" to 13, "role" to "tool", "content" to "step"),
            json("row_id" to 14, "role" to "assistant", "content" to "hidden", "display_kind" to "hidden"),
            json("row_id" to 15, "role" to "user", "content" to "Second."),
            json("row_id" to 16, "role" to "assistant", "content" to "Answer two."),
        )
        val turns = savedTurnsForMessageMenu(chatRows(rows))
        assertEquals(3, turns.values.first { it.userRowId == 11L }.afterCount)
        assertEquals(1, turns.values.first { it.userRowId == 15L }.afterCount)
    }

    @Test fun onlyTheNewestFailedLineGetsAFixAndARetryNeedsATargetThatCanRun() {
        val failed = listOf(
            json("row_id" to 11, "role" to "user", "content" to "First."),
            json("row_id" to 12, "role" to "assistant", "content" to "One failed.", "display_kind" to "failed_turn",
                "display_metadata" to json("error_surface" to json("code" to "server_error", "retryable" to true))),
            json("row_id" to 21, "role" to "user", "content" to "Second."),
            json("row_id" to 22, "role" to "assistant", "content" to "Two failed.", "display_kind" to "failed_turn",
                "display_metadata" to json("error_surface" to json("code" to "server_error", "retryable" to true))),
        )
        val messages = failed.mapIndexed { index, row -> dev.hermes.android.Message.from(row, index, "chat-a") }
        val newest = newestFailedTurnId(messages)
        assertEquals("22", newest)
        val target = SavedTurnForMenu(21, 22, "21", "Second.", 1, 22, failedLastTurn = true)
        assertTrue(failedTurnFixVisible("22", newest, TurnFix.TryAgain, target, authority = false))
        assertFalse("a retry under a failed reply with later bubbles is withheld",
            failedTurnFixVisible("22", newest, TurnFix.TryAgain, target.copy(failedLastTurn = false), authority = true))
        assertFalse("an older failure is history", failedTurnFixVisible("12", newest, TurnFix.TryAgain, target, authority = true))
        assertFalse("a photo or voice prompt has no retry target", failedTurnFixVisible("22", newest, TurnFix.TryAgain, null, authority = true))
        assertFalse("a legacy undo only takes the newest turn", savedTurnCanRetry(target.copy(replyRowId = 21, tailRowId = 30), authority = false))
        assertTrue("session authority can rewind the named row", savedTurnCanRetry(target, authority = true))
        assertTrue("a non-retry fix needs no target", failedTurnFixVisible("22", newest, TurnFix.NewChat, null, authority = false))
    }

    @Test fun aFailedLineIsLastOnlyWhileNoLaterBubbleFollowsIt() {
        val rows = listOf(
            json("row_id" to 11, "role" to "user", "content" to "First."),
            json("row_id" to 12, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(
                json("id" to "call_1", "type" to "function", "function" to json("name" to "noop", "arguments" to "{}")))),
            json("row_id" to 13, "role" to "tool", "tool_call_id" to "call_1", "content" to "{}"),
            json("row_id" to 14, "role" to "assistant", "content" to "The model failed.", "display_kind" to "failed_turn",
                "display_metadata" to json("error_surface" to json("code" to "server_error", "retryable" to true))),
        )
        fun messages(extra: List<org.json.JSONObject> = emptyList()) =
            (rows + extra).mapIndexed { index, row -> dev.hermes.android.Message.from(row, index, "chat-a") }
        assertTrue("a tool row before the failed line does not make it older", failedTurnIsLast(messages(), "14"))
        val later = messages(listOf(json("row_id" to 21, "role" to "user", "content" to "Later."),
            json("row_id" to 22, "role" to "assistant", "content" to "Done.")))
        assertFalse("a later reply makes the old failure history", failedTurnIsLast(later, "14"))
    }

    @Test fun aPhotoOrVoicePromptOffersNoRetryTarget() {
        val failed = json("row_id" to 12, "role" to "assistant", "content" to "It failed.", "display_kind" to "failed_turn",
            "display_metadata" to json("error_surface" to json("code" to "server_error", "retryable" to true)))
        val photo = json("row_id" to 11, "role" to "user", "content" to "Look\n[Image attached at: /tmp/native-inputs/0123456789abcdef/upload_a.png]")
        assertFalse("a photo prompt has no replay protocol", savedTurnsForMessageMenu(chatRows(listOf(photo, failed))).containsKey("12"))
        val voice = json("row_id" to 21, "role" to "user", "content" to "[The user sent a voice message: /tmp/voice.ogg]", "display_metadata" to json("channel" to "voice"))
        val failedVoice = failed.copy().put("row_id", 22)
        assertFalse("a voice prompt has no replay protocol", savedTurnsForMessageMenu(chatRows(listOf(voice, failedVoice))).containsKey("22"))
    }

    @Test fun aLegacyRetryOnlyNamesTheNewestTurn() {
        val scope = Scope("https://hermes.example", "owner", "default", "chat-a")
        val legacy = requireNotNull(replacementUndoBody(scope, 11, 22, authority = false, newest = true, prefixRowId = 9))
        assertEquals(setOf("session_id"), legacy.keys().asSequence().toSet())
        assertNull(replacementUndoBody(scope, 11, 22, authority = false, newest = false, prefixRowId = 9))
        val canonical = requireNotNull(replacementUndoBody(scope, 11, 22, authority = true, newest = false, prefixRowId = 9))
        assertEquals(11, canonical.getLong("target_message_id").toInt())
        assertEquals(22, canonical.getLong("expected_tail_row_id").toInt())
        assertEquals(9, canonical.getLong("expected_prefix_row_id").toInt())
    }

    @Test fun aFailedOrAttachAgainRowDoesNotBlockReplacingATurn() {
        assertFalse(attachmentPreparationBlocksReplace(emptyList()))
        assertFalse(attachmentPreparationBlocksReplace(listOf(json("id" to "1", "status" to "error"))))
        assertTrue(attachmentPreparationBlocksReplace(listOf(json("id" to "1", "status" to "preparing"))))
        assertTrue(attachmentPreparationBlocksReplace(listOf(json("id" to "1", "status" to "error"), json("id" to "2", "status" to "preparing"))))
    }
}
