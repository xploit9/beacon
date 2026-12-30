package dev.hermes.android.data

import dev.hermes.android.CHAT_GONE_OUTCOME
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RefusedFirstJvmTest {
    private val owner = Scope("https://cache.example", "owner-refused-first", "default", nativeProvider = "fixture")
    private val chatA = owner.session("chat-a")
    private val chatB = owner.session("chat-b")

    private suspend fun InMemoryProjectionCache.box(scope: Scope): Draft? =
        read(scope, draftKind(scope))?.let(Draft::decodeStored)

    @Test fun aRefusedPromptSettlesInItsOwnChatWhileAnotherChatIsOpen() = runBlocking<Unit> {
        val store = InMemoryProjectionCache()
        val cache = store.cache
        val send = PendingSend.create(chatA, Draft("Left there"))
        val raw = send.encode()
        store.write(chatA, "pending", raw, protected = true)
        cache.changeBox(chatB) { Draft("other chat") }

        assertNotNull(cache.finishQueued(send, raw, deletedRetryAccepted = false) {
            it.copy(state = "settled", outcome = "cancelled", held = "")
        })

        assertNull(store.read(chatA, "pending"))
        val refused = requireNotNull(store.box(chatA)).queued.single()
        assertEquals("Left there", refused.text)
        assertEquals("settled", refused.state)
        assertEquals("cancelled", refused.outcome)
        assertEquals("other chat", store.box(chatB)?.text)
    }

    @Test fun aRefusalWithADifferentPendingReceiptChangesNothing() = runBlocking<Unit> {
        val store = InMemoryProjectionCache()
        val cache = store.cache
        val send = PendingSend.create(chatA, Draft("Left there"))
        val stored = send.copy(state = "sending").encode()
        store.write(chatA, "pending", stored, protected = true)
        cache.changeBox(chatA) { Draft("words typed later", queued = listOf(QueuedMessage("older", id = "row-old"))) }
        val before = store.read(chatA, "draft")

        assertNull(cache.finishQueued(send, send.encode(), deletedRetryAccepted = false) { it.copy(state = "settled") })

        assertEquals(stored, store.read(chatA, "pending"))
        assertEquals(before, store.read(chatA, "draft"))
    }

    @Test fun checkpointBoxesKeepsTheSavedOldScopeQueue() = runBlocking<Unit> {
        val store = InMemoryProjectionCache()
        val row = QueuedMessage("Unsent old chat", state = "settled", outcome = CHAT_GONE_OUTCOME)
        store.cache.changeBox(chatA) { Draft("visible earlier", queued = listOf(row)) }

        store.cache.checkpointBoxes(listOf(chatA to Draft("new typing", queued = listOf(QueuedMessage("not persisted")))))

        val kept = requireNotNull(store.box(chatA))
        assertEquals("new typing", kept.text)
        assertEquals(listOf(row.id), kept.queued.map { it.id })
        assertEquals(CHAT_GONE_OUTCOME, kept.queued.single().outcome)
    }

    @Test fun withOlderKeepsOlderWordsAboveAndEveryQueuedRowOnce() = runBlocking<Unit> {
        val oldRow = QueuedMessage("old row", id = "row-1")
        val newRow = QueuedMessage("new row", id = "row-2")

        val merged = Draft("new typing", queued = listOf(oldRow, newRow))
            .withOlder(Draft("old words", queued = listOf(oldRow)))

        assertEquals("old words\n\nnew typing", merged.text)
        assertEquals(listOf("row-1", "row-2"), merged.queued.map { it.id })
    }

    @Test fun aWaitingRowMovesFromThePageIntoItsOpenedChatOnce() = runBlocking<Unit> {
        val store = InMemoryProjectionCache()
        val opened = owner.session("new-chat")
        val waiting = QueuedMessage("Unsent old chat", attachments = listOf(json("id" to "file-1", "scope_key" to chatA.key)),
            state = "settled", outcome = CHAT_GONE_OUTCOME)
        store.cache.changeBox(owner) { Draft(queued = listOf(waiting)) }

        store.cache.edit { endPageBox(owner, opened) }

        val taken = requireNotNull(store.box(opened)).queued.single()
        assertEquals(waiting.id, taken.id)
        assertEquals(opened.key, taken.attachments.single().string("scope_key"))
        assertEquals("settled", taken.state)
        assertNull(store.box(owner))
    }
}
