package dev.hermes.android.voice

import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.core.string
import dev.hermes.android.data.CallRetireFixture
import dev.hermes.android.data.InMemoryProjectionCache
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REVIEW-DELTA6-129 SHOULD 1 (Root, msg_5a569fb2c4c6). A failed call start never deletes a chat that holds the owner's words.
 *
 * Canonical: the delete is fenced on the revision its snapshot read, so a first message that lands in between makes Hermes refuse and the chat stays.
 * Legacy: no authority means no revision fence, so the row is read again immediately before the delete, and the owner's own activity for that chat
 * since the tap (a send, a draft's waiting rows, an outbox row) aborts before any read. Both paths still retire a truly empty prepared chat.
 */
class CallRetireFenceTest {
    private val scope = Scope("https://retire-fixture.invalid", "synthetic-owner", "default")
    /** Nothing of the owner's waits for this chat: the retire may go ahead. Every caller says which it is. */
    private val NO_WORDS = PreparedShellWords(send = false, drafts = 0, outbox = false)

    /** The cache's own rows, read through its Edit (a JVM fixture cannot start Room's transaction executor). */
    private fun InMemoryProjectionCache.shellWords(): ShellWordsReader = { scope, kinds ->
        buildMap { for (kind in kinds) read(scope, kind)?.let { put(kind, it) } }
    }

    @Test fun aMessageThatLandsBetweenTheSnapshotAndTheDeleteIsKeptOnTheCanonicalPath() {
        val fixture = CallRetireFixture().apply { wordLandsAfterSnapshot = true }
        try {
            runBlocking { retireFreshConversation(fixture.client, fixture.attach(), mustStayHidden = false, words = NO_WORDS) }
            assertEquals("a word landed after the read", 1, fixture.wordsLanded.get())
            assertFalse("the chat with the owner's first message stays", fixture.deletedRow)
            val writes = fixture.calls.filter { it.string("method") == "session.mutate" }
            assertEquals("one delete, fenced", 1, writes.size)
            assertEquals("delete", writes.single().getJSONObject("params").string("operation"))
        } finally { fixture.close() }
    }

    @Test fun aRefusedFencedDeleteIsNeverRetried() {
        val fixture = CallRetireFixture().apply { refuseDelete = true }
        try {
            runBlocking { retireFreshConversation(fixture.client, fixture.attach(), mustStayHidden = false, words = NO_WORDS) }
            assertEquals("the delete was tried once and refused", 1, fixture.calls.count { it.string("method") == "session.mutate" })
            assertFalse(fixture.deletedRow)
        } finally { fixture.close() }
    }

    @Test fun anEmptyPreparedChatIsRetiredOnTheCanonicalPath() {
        val fixture = CallRetireFixture()
        try {
            runBlocking { retireFreshConversation(fixture.client, fixture.attach(), mustStayHidden = false, words = NO_WORDS) }
            assertTrue("a truly empty prepared chat goes", fixture.deletedRow)
        } finally { fixture.close() }
    }

    @Test fun wordsTheAppHoldsForTheChatKeepItWithoutAnyDelete() {
        val fixture = CallRetireFixture()
        try {
                        for (words in listOf(PreparedShellWords(send = true, drafts = 0, outbox = false), PreparedShellWords(send = false, drafts = 1, outbox = false),
                PreparedShellWords(send = false, drafts = 0, outbox = true))) {
                runBlocking { retireFreshConversation(fixture.client, fixture.attach(), mustStayHidden = false, words = words) }
            }
            assertFalse("a send, a waiting row or an outbox row aborts the retire", fixture.deletedRow)
            assertEquals("nothing was even written for the delete", 0, fixture.calls.count { it.string("method") == "session.mutate" })
        } finally { fixture.close() }
    }

    @Test fun aLegacyChatIsReadAgainJustBeforeItsDeleteAndAWordAborts() {
        val fixture = CallRetireFixture(legacy = true, rowShowsWordLater = true)
        try {
            runBlocking { retireFreshConversation(fixture.client, fixture.attach(), mustStayHidden = false, words = NO_WORDS) }
            assertEquals("the row was read again right before the delete", 2, fixture.rowReads.get())
            assertFalse("the re-read found the owner's words, so nothing was deleted", fixture.deletedRow)
            assertEquals("no revision fence is asked of a legacy gateway", 0, fixture.calls.count { it.string("method") == "session.mutate" })
        } finally { fixture.close() }
    }

    @Test fun anEmptyLegacyChatIsStillRetired() {
        val fixture = CallRetireFixture(legacy = true)
        try {
            runBlocking { retireFreshConversation(fixture.client, fixture.attach(), mustStayHidden = false, words = NO_WORDS) }
            assertTrue(fixture.deletedRow)
        } finally { fixture.close() }
    }

    @Test fun theAppSOwnActivityForTheChatAbortsBeforeAnyRead() {
        val fixture = CallRetireFixture(legacy = true)
        try {
            runBlocking { retireFreshConversation(fixture.client, fixture.attach(), mustStayHidden = false, words = preparedShellWordsFrom(
                sendRaw = "{\"id\":\"a-send\"}", draftRaw = null, queuedIds = emptyList(), offlineIds = emptyList(), chat = "stored-prep")) }
            assertEquals("no read for a chat the app already has words for", 0, fixture.rowReads.get())
            assertFalse(fixture.deletedRow)
        } finally { fixture.close() }
    }

    @Test fun eachKindOfAppWordIsRecognised() {
        val draft = Draft(queued = listOf(QueuedMessage("Waiting here"))).encode()
        assertFalse("a saved send", preparedShellWordsFrom("{}", null, emptyList(), emptyList(), "stored-prep").none)
        assertFalse("a draft with typed words", preparedShellWordsFrom(null, Draft(text = "half a thought").encode(), emptyList(), emptyList(), "stored-prep").none)
        assertFalse("a draft holding a waiting row", preparedShellWordsFrom(null, draft, emptyList(), emptyList(), "stored-prep").none)
        assertTrue("an empty draft row alone is not a waiting message", preparedShellWordsFrom(null, Draft().encode(), emptyList(), emptyList(), "stored-prep").none)
        assertFalse("the chat named in the queued list", preparedShellWordsFrom(null, null, listOf("stored-prep"), emptyList(), "stored-prep").none)
        assertFalse("the chat named in the offline list", preparedShellWordsFrom(null, null, emptyList(), listOf("stored-prep"), "stored-prep").none)
        assertTrue("another chat's rows are not this chat's words", preparedShellWordsFrom(null, null, listOf("other-chat"), listOf("another"), "stored-prep").none)
        assertTrue("an untouched shell", preparedShellWordsFrom(null, null, emptyList(), emptyList(), "stored-prep").none)
    }

    // REVIEW-FIX6-129 MUST 1: the production predicate reads the prepared chat's own rows, through a real ProjectionCache.
    @Test fun aDraftSavedForThePreparedChatsOwnScopeKeepsIt() {
        val fixture = CallRetireFixture()
        val cache = InMemoryProjectionCache()
        try {
            val entry = fixture.attach()
            runBlocking {
                cache.write(entry.scope.session(entry.storedSessionId), "draft", Draft(text = "half a thought").encode())
                retireFreshConversation(fixture.client, entry, mustStayHidden = false, words = preparedShellWords(entry, cache.shellWords()))
            }
            assertFalse("the chat holds the owner's draft", fixture.deletedRow)
            assertEquals("no read for a chat the app already has words for", 0, fixture.rowReads.get())
        } finally { fixture.close() }
    }

    @Test fun aQueuedSendSavedAtThePreparedChatsOwnScopeKeepsIt() {
        val fixture = CallRetireFixture()
        val cache = InMemoryProjectionCache()
        try {
            val entry = fixture.attach()
            runBlocking {
                cache.write(entry.scope.session(entry.storedSessionId), "pending", "{\"id\":\"a-send\"}")
                retireFreshConversation(fixture.client, entry, mustStayHidden = false, words = preparedShellWords(entry, cache.shellWords()))
            }
            assertFalse("the chat holds the owner's send", fixture.deletedRow)
            assertEquals("no read for a chat the app already has words for", 0, fixture.rowReads.get())
        } finally { fixture.close() }
    }

    @Test fun anOutboxRowThatNamesThePreparedChatKeepsIt() {
        val fixture = CallRetireFixture()
        val cache = InMemoryProjectionCache()
        try {
            val entry = fixture.attach()
            runBlocking {
                cache.write(entry.scope, QUEUED_OUTBOX_KIND, JSONArray().put(entry.storedSessionId).toString())
                retireFreshConversation(fixture.client, entry, mustStayHidden = false, words = preparedShellWords(entry, cache.shellWords()))
            }
            assertFalse("the account's outbox names this chat", fixture.deletedRow)
            assertEquals("no read for a chat the app already has words for", 0, fixture.rowReads.get())
        } finally { fixture.close() }
    }

    // REVIEW-FIX6-129 MUST 2: the ordinary failed tap (CS:649) goes through the same word check as the other legs.
    @Test fun theFailedTapPathKeepsThePreparedChatThatHoldsADraft() {
        val fixture = CallRetireFixture()
        val cache = InMemoryProjectionCache()
        try {
            val entry = fixture.attach()
            runBlocking {
                cache.write(entry.scope.session(entry.storedSessionId), "draft", Draft(text = "half a thought").encode())
                retireUnstartedPreparedChat(fixture.client, entry, read = cache.shellWords())
            }
            assertFalse("the failed tap never deletes the chat holding the owner's draft", fixture.deletedRow)
            assertEquals("no read for a chat the app already has words for", 0, fixture.rowReads.get())
        } finally { fixture.close() }
    }
}
