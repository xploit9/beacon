package dev.hermes.android.push

import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.inBox
import dev.hermes.android.notSent
import dev.hermes.android.waitingRowsTaken
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/** Words typed in the chat bubble are never lost on the way into Beacon, and never go to Hermes twice. */
class BubbleWordsTest {
    private val there = Draft(text = "half typed in Beacon", queued = listOf(QueuedMessage("waiting before", id = "older")))

    @Test fun theSameWordsKeepTheirRequestIdAndEditedWordsGetANewOne() {
        val first = bubbleAttempt(null, "call mum")
        assertEquals(first.id, bubbleAttempt(first, "call mum").id)
        assertNotEquals(first.id, bubbleAttempt(first, "call dad").id)
        assertTrue("a lost answer is still remembered", bubbleAttempt(first.copy(lost = true), "call mum").lost)
    }

    @Test fun unsentWordsStandBehindWhatTheBoxAlreadyHoldsAndOnlyOnce() {
        val attempt = bubbleAttempt(null, "call mum")
        val box = requireNotNull(bubbleBox(there, attempt, "9"))
        assertEquals(there.text, box.text)
        assertEquals(listOf("older", attempt.id), box.queued.map { it.id })
        assertTrue(box.queued.last().notSent())
        assertEquals("call mum", box.queued.last().text)
        assertNull("a second Open writes nothing", bubbleBox(box, attempt, "9"))
    }

    @Test fun theBubbleGoesOnlyOnceTheWordsStandInTheBox() = runBlocking {
        val attempt = bubbleAttempt(null, "call mum")
        assertFalse("sign-in ended: no box to write", bubbleWordsStand(null, attempt, "9"))
        assertFalse("the store refused the write", bubbleWordsStand({ change -> change(there); null }, attempt, "9"))
        assertTrue("written", bubbleWordsStand({ change -> change(there) }, attempt, "9"))
        assertTrue("there already", bubbleWordsStand({ change -> change(bubbleBox(there, attempt, "9")) }, attempt, "9"))
    }

    @Test fun whoeverIsFirstWithASendDecidesWhetherHermesMayHaveIt() {
        val open = AtomicBoolean()
        assertFalse("Open came before the post: it never left", mayHaveGone(true, open))
        assertFalse("and the cut send can no longer post", open.compareAndSet(false, true))
        val post = AtomicBoolean(true) // the post asked first
        assertTrue("Hermes may have it", mayHaveGone(true, post))
        val kept = AtomicBoolean()
        assertTrue("a state save that cuts nothing keeps the guess", mayHaveGone(true, kept, cuts = false))
        assertTrue("and leaves the post its turn", kept.compareAndSet(false, true))
        assertFalse("nothing under way", mayHaveGone(false, AtomicBoolean()))
    }

    @Test fun wordsWhoseAnswerWasLostAreNeverOfferedAgainAndPairWithHermesCopy() {
        val attempt = bubbleAttempt(null, "call mum").copy(lost = true)
        val row = requireNotNull(bubbleBox(null, attempt, "9")).queued.single()
        assertFalse("nothing offers Retry or blocks the chat", row.inBox())
        assertEquals("9", row.afterRowId)
        val history = listOf(JSONObject().put("role", "user").put("row_id", "10").put("content", "call mum")
            .put("display_metadata", JSONObject().put("submission_id", attempt.id)))
        assertEquals("sent", waitingRowsTaken(listOf(requireNotNull(bubbleBox(null, attempt.copy(lost = false), "9")).queued.single()), history).single().state)
    }
}
