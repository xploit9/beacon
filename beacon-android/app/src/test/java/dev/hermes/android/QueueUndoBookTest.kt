package dev.hermes.android

import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * fixrev-queue (REVIEW-5LANES-129 MUST 5): the production holder of a box Remove, its Undo and the file hold, on virtual time. [write] stands in
 * for the view model's updateQueued under the draft lock and [restore] for rewriteQueue; both can be held mid-way, as storage holds them.
 * These run the class the view model runs; they cannot be red on the base build, which had no such holder (the device case is the red).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QueueUndoBookTest {
    private val chat = Scope("https://ui-fixture.invalid", "synthetic-owner", "default", "chat-a")
    private val other = chat.copy(session = "chat-b")
    private val item = QueuedMessage("Synthetic report check", createdAt = 100)
    private val released = mutableListOf<QueuedMessage>()
    private val restored = mutableListOf<QueuedMessage>()
    private var restoreGate: CompletableDeferred<Boolean>? = null

    private fun TestScope.book() = QueueUndoBook(backgroundScope,
        restore = { message, _ -> restored += message; restoreGate?.await() ?: true },
        release = { message, _ -> released += message },
        now = { currentTime })

    /** A Remove whose write took the message at once; the window then runs from now. */
    private suspend fun QueueUndoBook.removed() = remove(item, chat) { item }

    @Test fun aRowTheDrainClaimedDuringTheWriteIsNotOfferedOnceTheWriteSaysSo() = runTest {
        val book = book()
        val gate = CompletableDeferred<QueuedMessage?>()
        val removal = async { book.remove(item, chat) { gate.await() } }
        runCurrent()
        assertEquals("offered at the tap", QueueUndoOffer(item, chat, removed = false), book.offer.value)
        gate.complete(null)  // the write found it claimed: not in the box any more
        assertFalse("nothing removed", removal.await())
        assertNull("no Removed. left for it", book.offer.value)
        advanceTimeBy(QUEUE_UNDO_HOLD_MS * 2)
        assertEquals("its files are not touched", emptyList<QueuedMessage>(), released)
        assertFalse("and there is nothing to undo", book.undo(item.id, chat))
    }

    @Test fun undoDuringTheWriteLeavesTheMessageWhereItIs() = runTest {
        val book = book()
        val gate = CompletableDeferred<Unit>()
        val removal = async { book.remove(item, chat) { undone -> gate.await(); if (undone()) null else item } }
        runCurrent()
        assertTrue("Undo works while the Remove waits for storage", book.undo(item.id, chat))
        assertNull(book.offer.value)
        gate.complete(Unit)
        assertFalse(removal.await())
        advanceTimeBy(QUEUE_UNDO_HOLD_MS * 2)
        assertEquals("nothing to put back", emptyList<QueuedMessage>(), restored)
        assertEquals("its files stay", emptyList<QueuedMessage>(), released)
    }

    @Test fun undoAfterTheWriteTookItButBeforeItReturnedPutsItStraightBack() = runTest {
        val book = book()
        val gate = CompletableDeferred<Unit>()
        val stored = item.copy(text = "Synthetic report check, as saved")
        val removal = async { book.remove(item, chat) { _ -> gate.await(); stored } }  // the change already ran; the save is still on its way
        runCurrent()
        assertTrue(book.undo(item.id, chat))
        gate.complete(Unit)
        assertFalse(removal.await())
        assertEquals("the message as it left the saved queue goes back", listOf(stored), restored)
        advanceTimeBy(QUEUE_UNDO_HOLD_MS * 2)
        assertEquals(emptyList<QueuedMessage>(), released)
    }

    @Test fun theUndoAndTheFilesShareOneClock() = runTest {
        val book = book()
        assertTrue(book.removed())
        assertEquals(QueueUndoOffer(item, chat, removed = true), book.offer.value)
        advanceTimeBy(QUEUE_UNDO_HOLD_MS - 1)
        assertEquals("still offered", item, book.offer.value?.item)
        assertEquals(emptyList<QueuedMessage>(), released)
        advanceTimeBy(2)
        assertNull("the offer ends when the hold does", book.offer.value)
        assertEquals("then the files go, once", listOf(item), released)
        assertFalse("too late to undo", book.undo(item.id, chat))
        assertEquals(emptyList<QueuedMessage>(), restored)
    }

    @Test fun anUndoAtTheSixSecondEdgeClaimsTheFilesBeforeItWaits() = runTest {
        val book = book()
        assertTrue(book.removed())
        advanceTimeBy(QUEUE_UNDO_HOLD_MS - 1)
        val gate = CompletableDeferred<Boolean>().also { restoreGate = it }
        val undo = async { book.undo(item.id, chat) }
        runCurrent()
        advanceTimeBy(QUEUE_UNDO_HOLD_MS)  // the restore still waits for the draft lock, well past the window
        assertEquals("no file goes under a restore that may still commit", emptyList<QueuedMessage>(), released)
        gate.complete(true)
        assertTrue(undo.await())
        advanceUntilIdle()
        assertEquals(listOf(item), restored)
        assertEquals("the files stay with the message that came back", emptyList<QueuedMessage>(), released)
    }

    @Test fun aRestoreThatFailsReArmsTheCleanup() = runTest {
        val book = book()
        assertTrue(book.removed())
        advanceTimeBy(QUEUE_UNDO_HOLD_MS - 1)
        val gate = CompletableDeferred<Boolean>().also { restoreGate = it }
        val undo = async { book.undo(item.id, chat) }
        runCurrent()
        advanceTimeBy(1_000)
        assertEquals(emptyList<QueuedMessage>(), released)
        gate.complete(false)  // the chat changed under it, say: the message stays removed
        assertFalse(undo.await())
        advanceUntilIdle()
        assertEquals("its window is over, so its files go now", listOf(item), released)
    }

    @Test fun aRestoreThatThrowsReArmsTheCleanupToo() = runTest {
        val book = QueueUndoBook(backgroundScope, restore = { _, _ -> error("synthetic storage failure") }, release = { message, _ -> released += message }, now = { currentTime })
        assertTrue(book.remove(item, chat) { item })
        assertTrue(runCatching { book.undo(item.id, chat) }.isFailure)
        advanceTimeBy(QUEUE_UNDO_HOLD_MS + 1)
        assertEquals(listOf(item), released)
    }

    /** fixrev-queue2 (UX-REVIEW-FINAL-129 P2-6): the window is the one Android asks for (more time to act), read at each Remove. */
    @Test fun theWindowIsAsLongAsAndroidAsks() = runTest {
        var asked = 20_000L
        val book = QueueUndoBook(backgroundScope, restore = { message, _ -> restored += message; true }, release = { message, _ -> released += message },
            now = { currentTime }, holdMs = { asked })
        assertTrue(book.remove(item, chat) { item })
        advanceTimeBy(QUEUE_UNDO_HOLD_MS + 1_000)
        assertEquals("still offered past the default 6 s", item, book.offer.value?.item)
        advanceTimeBy(20_000)
        assertNull(book.offer.value)
        assertEquals(listOf(item), released)
        asked = QUEUE_UNDO_HOLD_MS
        val second = QueuedMessage("Synthetic second check", createdAt = 200)
        assertTrue(book.remove(second, chat) { second })
        advanceTimeBy(QUEUE_UNDO_HOLD_MS + 1)
        assertEquals("the next Remove reads it again", listOf(item, second), released)
    }

    @Test fun undoBelongsToTheChatTheMessageLeft() = runTest {
        val book = book()
        assertTrue(book.removed())
        assertFalse("another chat cannot take it back", book.undo(item.id, other))
        assertTrue(book.undo(item.id, chat))
        assertEquals(listOf(item), restored)
    }

    @Test fun aSecondTapWhileTheRemoveIsUnderWayDoesNothing() = runTest {
        val book = book()
        val gate = CompletableDeferred<QueuedMessage?>()
        var writes = 0
        val first = async { book.remove(item, chat) { writes++; gate.await() } }
        runCurrent()
        assertFalse(book.remove(item, chat) { writes++; item })
        gate.complete(item)
        assertTrue(first.await())
        assertEquals(1, writes)
        assertEquals(QueueUndoOffer(item, chat, removed = true), book.offer.value)
    }

    /** Advisor's case: Remove, Undo and Remove again, all while the first write still waits: the first write's end never takes the second's offer. */
    @Test fun aRemoveUndoneAndMadeAgainKeepsItsOwnOffer() = runTest {
        val book = book()
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val first = async { book.remove(item, chat) { undone -> firstGate.await(); if (undone()) null else item } }
        runCurrent()
        assertTrue(book.undo(item.id, chat))
        val second = async { book.remove(item, chat) { undone -> secondGate.await(); if (undone()) null else item } }
        runCurrent()
        assertEquals(QueueUndoOffer(item, chat, removed = false), book.offer.value)
        firstGate.complete(Unit)
        assertFalse("the first write left it (it was undone)", first.await())
        assertEquals("the second Remove keeps its offer", QueueUndoOffer(item, chat, removed = false), book.offer.value)
        secondGate.complete(Unit)
        assertTrue(second.await())
        assertEquals(QueueUndoOffer(item, chat, removed = true), book.offer.value)
        assertTrue("and its Undo works", book.undo(item.id, chat))
        assertEquals(listOf(item), restored)
    }

    @Test fun aNewerRemoveTakesTheOfferAndTheOlderKeepsItsOwnWindow() = runTest {
        val book = book()
        val second = QueuedMessage("Synthetic second check", createdAt = 200)
        assertTrue(book.removed())
        advanceTimeBy(1_000)
        assertTrue(book.remove(second, chat) { second })
        assertEquals(second, book.offer.value?.item)
        advanceTimeBy(QUEUE_UNDO_HOLD_MS - 1_000 + 1)
        assertEquals("the older one's files go on its own clock", listOf(item), released)
        assertEquals("the newer offer stays", second, book.offer.value?.item)
        advanceTimeBy(1_000)
        assertNull(book.offer.value)
        assertEquals(listOf(item, second), released)
    }
}
