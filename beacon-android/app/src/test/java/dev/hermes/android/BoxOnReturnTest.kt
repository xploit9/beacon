package dev.hermes.android

import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.queueProofRows
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 210 (Root's 15 Dec follow-up to REVIEW-LIVE-CHAT-S2): after the owner leaves Beacon, the phone's own job sends the row they left and writes what it did to
 * the saved box. On the return the composer paints that box, not the copy memory kept from before the app went away: the row stops reading "Not sent" beside a
 * box that reads accepted, a row the box still holds waiting is untouched, and a saved steer the chat already draws is that row rather than a second copy.
 *
 * The JVM view model cannot build one (no Robolectric here: `AcceptedRowPaintTest` says why), so the rule is held at its helper and the return path that
 * publishes it is pinned in the source: `paintSavedBox` after `paintSavedChat`, before the return's first network read.
 */
class BoxOnReturnTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run from the Beacon app, Android project or repository root."
    }
    private val vm by lazy { File(module(), "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n") }

    private fun body(from: String, to: String): String {
        val start = vm.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = vm.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return vm.substring(start, end)
    }

    /** The row the job took: queued while the owner was away, accepted (Hermes' row, an admission with no row yet) once it posted it. */
    private val left = QueuedMessage("Synthetic outbox sample", id = "row-1", submissionId = "sub-1", state = "queued", outcome = OFFLINE_OUTCOME)

    @Test fun aRowTheJobSentWhileAwayStopsWaitingOnTheReturn() {
        val adopted = queuePairedOnRender(listOf(left.copy(state = "accepted", outcome = "")), emptyList())
        assertTrue("the box paints nothing for a row the job already sent", queueBoxItems(adopted).isEmpty())
        assertFalse("and the composer no longer says it waits", adopted.any { it.waitingForConnection() })
        assertEquals("it keeps what the box says it is", "accepted", adopted.single().state)
        assertEquals("under the submission id the message went out with", "sub-1", adopted.single().submissionId)
    }

    @Test fun aRowTheBoxStillHoldsWaitingStaysInTheBox() {
        val adopted = queuePairedOnRender(listOf(left), emptyList())
        assertEquals("the waiting row is the box's whole list", listOf(left), queueBoxItems(adopted))
        assertTrue("and still says it waits", adopted.single().waitingForConnection())
    }

    @Test fun aSavedTurnOutranksAnOlderWaitingBox() {
        val next = left.copy(id = "row-2", submissionId = "sub-2")
        val row = json("row_id" to 41, "role" to "user", "text" to left.text,
            "display_metadata" to json("submission_id" to left.submissionId))
        val adopted = queuePairedOnRender(listOf(left, next), listOf(row))
        assertEquals(listOf(next), queueBoxItems(adopted))
        assertEquals("41", adopted.first().rowId)
        assertEquals("sent", adopted.first().state)
    }

    @Test fun matchingWordsOrAnotherProfilesStampDoNotSettleAQueueRow() {
        val scope = Scope("https://hermes.example.com", "owner", "work", "chat-a")
        val sameWords = json("row_id" to 41, "role" to "user", "text" to left.text)
        val stamped = json("row_id" to 42, "role" to "user", "text" to left.text,
            "display_metadata" to json("submission_id" to left.submissionId))
        val foreign = json("session_id" to scope.session, "profile" to "personal", "messages" to JSONArray(listOf(stamped)))
        assertEquals(listOf(left), queueBoxItems(queuePairedOnRender(listOf(left), listOf(sameWords) + queueProofRows(scope, foreign))))
        foreign.put("profile", scope.profile).put("session_id", "chat-b").put("stored_session_id", scope.session)
        assertTrue(queueProofRows(scope, foreign).isEmpty())
    }

    @Test fun aCompressedChatsHistorySettlesTheOriginalPhoneQueue() {
        val scope = Scope("https://hermes.example.com", "owner", "work", "chat-a")
        val row = json("row_id" to 41, "role" to "user", "text" to left.text,
            "display_metadata" to json("submission_id" to left.submissionId))
        val history = json("session_id" to scope.session, "stored_session_id" to "chat-child",
            "profile" to scope.profile, "messages" to JSONArray(listOf(row)))
        val settled = queuePairedOnRender(listOf(left), queueProofRows(scope, history)).single()
        assertEquals("sent", settled.state)
        assertEquals("41", settled.rowId)
        assertEquals(left.submissionId, settled.submissionId)
    }

    @Test fun historyWithoutProofKeepsTheSameQueueInstance() {
        val queue = listOf(left)
        val sameWords = json("row_id" to 41, "role" to "user", "text" to left.text)
        assertTrue(queue === queuePairedOnRender(queue, listOf(sameWords)))
    }

    @Test fun theBoxOnAReturnKeepsEveryRowItSaysNothingAbout() {
        val held = left.copy(id = "row-2", submissionId = "sub-2", held = "That reply failed. Send it again.")
        val accepted = left.copy(id = "row-3", submissionId = "sub-3", state = "accepted", outcome = "")
        val adopted = queuePairedOnRender(listOf(held, accepted), emptyList())
        assertEquals("a held row and a sent one are both the box's, as it saved them", listOf(held, accepted), adopted)
        assertEquals("only the held one is still in the box", listOf(held), queueBoxItems(adopted))
    }

    @Test fun aSavedSteerTheChatAlreadyDrawsIsThatRowNotASecondCopy() {
        val steer = QueuedMessage("More detail, please", id = "steer-1", submissionId = "steer-1", state = "accepted", kind = "steer", createdAt = 0L)
        val rows = listOf(
            json("row_id" to "1", "role" to "user", "text" to "Start the guide"),
            json("row_id" to "2", "role" to "user", "text" to "More detail, please", "display_kind" to "steer"),
        )
        val adopted = queuePairedOnRender(listOf(steer), rows)
        assertEquals("the steer is the row the chat draws", "2", adopted.single().rowId)
        assertEquals("so it is not waiting again", "sent", adopted.single().state)
        assertTrue("and the box paints nothing for it", queueBoxItems(adopted).isEmpty())
    }

    @Test fun theReturnPaintsTheSavedBoxBeforeItReadsHermes() {
        // The whole in-front block, up to the branch the app leaves it by (`return@launch` earlier in it is not that branch).
        val resume = body("fun foreground(active: Boolean) {", "if (!changed) return\n")
        val chat = resume.indexOf("paintSavedChat(generation)")
        val box = resume.indexOf("paintSavedBox(generation)")
        val recovery = resume.indexOf("recoverForeground()")
        assertTrue("the return paints the saved chat", chat >= 0)
        assertTrue("and the saved box", box >= 0)
        assertTrue("the box is painted after the saved chat", box > chat)
        assertTrue("and before the return's read of Hermes", box < recovery)
        val paint = body("private suspend fun paintSavedBox(", "private suspend fun discardChatSwitchCopy(")
        assertTrue("it reads the open chat's own saved box", paint.contains("app.cache.read(scope, draftKind(scope))"))
        assertTrue("and paints the box that box holds now", paint.contains("queuePairedOnRender(saved.queued, rows)"))
        assertTrue("into the chat on screen", paint.contains("shown.copy(queued = adopted)"))
        assertTrue("under the return's fence", paint.contains("generation != originGeneration || selection != sessionGeneration || sourceScope != scope || !foreground"))
    }
}
