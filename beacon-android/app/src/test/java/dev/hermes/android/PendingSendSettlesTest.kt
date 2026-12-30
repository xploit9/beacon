package dev.hermes.android

import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.data.DELETED_HISTORY_KIND
import dev.hermes.android.data.InMemoryProjectionCache
import dev.hermes.android.data.NativeOperationsTest.Fixture
import dev.hermes.android.data.NativeTurnNotSent
import dev.hermes.android.data.claimQueued
import dev.hermes.android.data.claimPendingComposer
import dev.hermes.android.data.decodeDeletedHistory
import dev.hermes.android.data.editDeleted
import dev.hermes.android.data.replacePending
import dev.hermes.android.ui.SendTick
import dev.hermes.android.ui.localSendTick
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * fixrev-send (REVIEW-5LANES-129 MUST 1): a pending send that can never settle must not hold the chat. Two records could: a file send the app died
 * while staging (no prompt was written, so nothing can match it), and a legacy send whose answer was lost (no row id, stamp or receipt names it).
 */
class PendingSendSettlesTest {
    private val scope = Scope("https://hermes.example.com", "tester", "default", "synthetic-chat")
    private val photo = json("id" to "0f6b7c1e-2a3d-4e5f-8a9b-0c1d2e3f4a5b", "name" to "sample.png", "mime" to "image/png",
        "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
    private val module: File by lazy { requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) }
    private val vm by lazy { File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n") }
    private fun body(start: String, end: String = "\n    }\n") = vm.substringAfter(start, "").substringBefore(end).also { assertTrue("found: $start", it.isNotBlank()) }

    /** The record a send saves before its files are staged says so on disk, and is never replayed: nothing of it was written. */
    @Test fun aSendSavedBeforeItsWriteIsNeverAskedAgain() {
        val words = PendingSend("send-a", scope, Draft("Synthetic words"), state = "preparing")
        val withPhoto = words.copy(draft = Draft("Synthetic words", attachments = listOf(photo)))
        assertFalse("a send cut before its write is never asked again", askableAgain(words))
        assertFalse(askableAgain(withPhoto))
        assertEquals("preparing", PendingSend.decode(scope, withPhoto.encode()).state)
        assertEquals(listOf(photo.toString()), PendingSend.decode(scope, withPhoto.encode()).draft.attachments.map { it.toString() })
    }

    /** F4: the time of the tap never changes. It is saved with the claim, so the prompt waits for no save of its own, now or before it is written. */
    @Test fun theTimeOfTheTapIsSavedOnceWithTheClaim() = runBlocking {
        val direct = InMemoryProjectionCache()
        val send = PendingSend.create(scope, Draft("Synthetic words"))
        assertTrue(direct.cache.replacePending(scope, null, send))
        assertEquals(send.sentAt.toString(), direct.read(scope, submissionTimeKey(send.submissionId)))
        direct.cache.edit { delete(scope, submissionTimeKey(send.submissionId)) }
        assertTrue(direct.cache.replacePending(scope, send.encode(), send.copy(state = "canonical")))
        assertNull("not a second time", direct.read(scope, submissionTimeKey(send.submissionId)))
        val row = QueuedMessage("Synthetic waiting words")
        for ((closed, saved) in listOf(false to true, true to false)) {
            val store = InMemoryProjectionCache()
            store.write(scope, "draft", Draft(queued = listOf(row)).encode(), protected = true)
            val queued = PendingSend.create(scope, Draft(row.text), row)
            assertTrue(store.cache.claimQueued(queued, closed)?.ready == true)
            assertEquals("a closed chat's send saves it with its answer", queued.sentAt.toString().takeIf { saved }, store.read(scope, submissionTimeKey(queued.submissionId)))
        }
        assertFalse("no save between the claim and the prompt", body("    private fun noteSavedPending(", "\n").contains("cache"))
    }

    @Test fun theDirectReceiptAndItsDraftRemainderCommitTogether() = runBlocking {
        val store = InMemoryProjectionCache()
        val words = Draft("first", attachments = listOf(photo))
        val row = QueuedMessage("already waiting")
        val later = json("id" to "file-b", "name" to "next.png")
        val checkpoint = Draft("first next", 10, 7, listOf(photo, later), listOf(row))
        store.write(scope, "draft", checkpoint.encode(), protected = true)
        val send = PendingSend.create(scope, words).copy(composerTaken = true)
        val writes = store.writeCount
        store.failAtWrite = writes + 2
        val rest = checkpoint.afterAccepted(words)
        val refused = runCatching { store.cache.claimPendingComposer(send, rest) { true } }
        assertTrue(refused.isFailure)
        assertEquals("The draft was written before the pending receipt failed", writes + 1, store.writeCount)
        assertNull(store.read(scope, "pending"))
        assertEquals(checkpoint.encode(), store.read(scope, "draft"))
        store.failAtWrite = null
        assertTrue(store.cache.claimPendingComposer(send, rest) { true } != null)
        val receipt = PendingSend.decode(scope, checkNotNull(store.read(scope, "pending")))
        assertTrue(receipt.composerTaken)
        assertEquals(words.encode(), receipt.draft.encode())
        val kept = Draft.decode(checkNotNull(store.read(scope, "draft")))
        assertEquals(" next", kept.text)
        assertEquals(listOf(5, 2), listOf(kept.selectionStart, kept.selectionEnd))
        assertEquals(later.toString(), kept.attachments.single().toString())
        assertEquals(row.id, kept.queued.single().id)
    }

    /** The phase ends only when the route and the staged payload are saved, after the staging and before the write; a failed save writes nothing. */
    @Test fun thePreWritePhaseEndsAfterStagingAndBeforeTheWrite() = runBlocking {
        val fixture = Fixture(canonical = true)
        try {
            val chat = fixture.client.scope.session("stored-a")
            val image = photo.copy().put("scope_key", chat.key)
            var seen = emptyList<String>()
            fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to "Describe this", "client_request_id" to "send-a",
                "attachments" to JSONArray().put(image))) { canonical, staged -> seen = fixture.methods.toList(); assertTrue(canonical); assertEquals(1, staged.length()) }
            assertTrue("the files were staged first", "image.attach_bytes" in seen)
            assertFalse("nothing was written yet", "prompt.submit" in seen)
            val written = fixture.methods.count { it == "prompt.submit" }
            val refused = runCatching {
                fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to "Describe this", "client_request_id" to "send-b",
                    "attachments" to JSONArray().put(image))) { _, _ -> throw java.io.IOException("Synthetic full store") }
            }.exceptionOrNull()
            assertTrue("a record that cannot be saved stops the send: $refused", refused is NativeTurnNotSent)
            assertEquals("and nothing more is written", written, fixture.methods.count { it == "prompt.submit" })
        } finally { fixture.client.closeNative() }
    }

    /** REREVIEW-FIXES-129 SHOULD 2: only a send nothing can name is kept and never sent; a send Hermes can name, or one never written, never is. */
    @Test fun onlyASendNothingCanNameIsKeptAndNeverSent() {
        fun send(state: String, saved: Boolean = true, row: String = "", admission: String = "") =
            PendingSend("send-a", scope, Draft("Synthetic words"), state = state, rowId = row, admissionId = admission, submissionSaved = saved)
        assertFalse("canonical: asked again under its id", sendNobodyCanName(send("canonical")) { false })
        assertFalse("preparing: never written, it goes back to the box", sendNobodyCanName(send(SEND_PREPARING)) { false })
        assertFalse("a row id names it", sendNobodyCanName(send("legacy", row = "12")))
        assertFalse("an admission names it", sendNobodyCanName(send("legacy", admission = "admission-a")))
        assertTrue("legacy: nothing can name it", sendNobodyCanName(send("legacy")))
        assertTrue("an older record without a saved submission id", sendNobodyCanName(send("uncertain", saved = false)) { true })
        assertFalse("an older record on a Hermes with session authority", sendNobodyCanName(send("uncertain")) { true })
        assertTrue("an older record on a Hermes without it", sendNobodyCanName(send("uncertain")) { false })
    }

    /** A cold open puts a send still in that phase back in the box as Not sent (words and files), unless this app is staging it now; it is never uncertain. */
    @Test fun theColdOpenReturnsASendCutBeforeItsWriteToTheBox() {
        val send = body("private inner class Delivery(", "private fun refusedFileLine(")
        val start = send.substringBefore("private suspend fun checkHistory(")
        val post = send.substringAfter("private suspend fun post(").substringBefore("private suspend fun handleAnswer(")
        assertTrue("the first record is the pre-write phase", send.contains("state = SEND_PREPARING"))
        assertTrue("the phase belongs to this app while it runs", send.contains("sendsBeforeWrite.add(send.submissionId)") && send.contains("sendsBeforeWrite -= send.submissionId"))
        assertTrue("a queued send must win the shared claim", send.indexOf("app.cache.claimQueued(send,") in 0 until send.indexOf("c.post(\"/api/chat/start\""))
        assertTrue("the shared claim guards the post", start.contains("if (claim(::queuedMayWrite, unlistedPrivate)) post("))
        assertTrue("the route is saved before the write", post.indexOf("savePending(prepared)") in 0 until post.indexOf("answer = o"))
        assertTrue("the wire is released after posting", start.indexOf("post(::queuedMayWrite") in 0 until start.indexOf("sendsOnTheirWay -= send.submissionId"))
        val restore = body("    private suspend fun restoreCachedConversation(")
        val back = restore.indexOf("returnedBeforeWrite(scope, send)")
        assertTrue("the cold open returns it before marking anything uncertain", back in 0 until restore.indexOf("uncertain = send.id"))
        assertTrue(restore.contains("send.state == SEND_PREPARING && send.submissionId !in sendsBeforeWrite"))
        val returned = body("    private suspend fun returnedBeforeWrite(")
        assertTrue("a box row waits again", returned.contains("it.copy(state = \"queued\")"))
        assertTrue("a direct send waits in the box as Not sent", returned.contains("returnUnsentWords(scope, send, offline = offline)") &&
            vm.contains("private suspend fun returnedBeforeWrite(scope: Scope, send: PendingSend, offline: Boolean = true,"))
        // REREVIEW-FIXES-129 MUST 1: a copy of the send held in memory goes with it, and reconcile settles a stale 'preparing' copy from its record first.
        assertTrue(returned.contains("dropPending(send, matchingAttempt = true)") &&
            vm.contains("it.id == send.id && it.submissionId == send.submissionId } ?: return false"))
        // REVIEW-DELTA2-129 (4): the restore decides from a fresh read, and a sender still before its write is never boxed under it.
        assertTrue(restore.contains("val latest = app.cache.readMany(scope, listOf(\"draft\", \"pending\"))") &&
            restore.contains("val receipt = if (pairing) app.cache.read(scope, \"pending\") else latest[\"pending\"]"))
        assertTrue(returned.contains("val free = { own || send.submissionId !in sendsBeforeWrite }") &&
            returned.contains("if (!free()) return false") && returned.contains("app.cache.finishQueued(send, expected, deletedRetryAccepted = false)"))
        // The sender is checked before the record is read again, so an unchanged preparing record proves the send was never written.
        assertTrue(restore.contains("send.submissionId !in sendsBeforeWrite && app.cache.read(scope, \"pending\") == receipt &&"))
        assertTrue("the sender returns its own attempt with its id still held", send.contains("returnedBeforeWrite(scope, send, offline = !refused, own = true)"))
        val reconcile = body("    private suspend fun reconcile(")
        assertTrue(reconcile.indexOf("settledPreparing(scope, held)") in 0 until reconcile.indexOf("watchPendingReceipt(scope, active, send.id)"))
        assertTrue("the words are saved before the record goes", returned.indexOf("returnUnsentWords") in 0 until returned.indexOf("deletePending(send)"))
    }

    private val kept = QueuedMessage("Synthetic legacy words", id = "legacy-send", state = "settled", outcome = "unconfirmed", afterRowId = "10",
        submissionId = "legacy-send", sentAt = 1_700_000_000_000)

    /** A legacy send nothing can name keeps its copy where it was sent, with one grey tick; nothing sends it again and nothing waits behind it. */
    @Test fun anUnnamedLegacySendKeepsItsCopyAndHoldsNothing() {
        assertEquals(SendTick.Pending, localSendTick(kept, answered = false))
        assertEquals(SendTick.Pending, localSendTick(kept, answered = true))
        assertFalse("no Retry: it may have arrived", kept.notSent())
        assertFalse(kept.inBox())
        assertFalse(boxHoldsWaiting(listOf(kept)))
        val later = QueuedMessage("Synthetic later words", state = "queued", outcome = OFFLINE_OUTCOME)
        assertEquals("the next message goes", later.id, nextOutboxToSend(Draft(queued = listOf(kept, later)))?.id)
        assertFalse(receiptSweepCandidate(kept))
        assertEquals(kept, QueuedMessage.decode(kept.encode()))
        val timeline = chatTimelineMessages(listOf(Message("10", "assistant", "Earlier"), Message("12", "user", "Later")), listOf(kept))
        assertEquals(listOf("10", "queued:legacy-send", "12"), timeline.map { it.id })
        // Once Hermes' history shows its row after the same place, the copy is that row.
        val rows = listOf(json("row_id" to 10, "role" to "assistant", "content" to "Earlier"), json("row_id" to 11, "role" to "user", "content" to kept.text))
        assertEquals(mapOf(kept.id to "11"), acceptedRowPairs(listOf(kept), rows))
    }

    /** It is kept only for a send nothing can name, once Hermes says the turn is over and history was read again; the record goes after the copy is saved. */
    @Test fun anUnnamedSendIsKeptOnlyOnceTheTurnIsOver() {
        val reconcile = body("    private suspend fun reconcile(")
        assertTrue(reconcile.indexOf("keepUnconfirmedCopy(") in 0 until reconcile.indexOf("_chat.update { it.copy(uncertain = send.id, status = \"\") }"))
        assertTrue(reconcile.contains("sendNobodyCanName(send)"))
        val keep = body("    private suspend fun keepUnconfirmedCopy(")
        assertTrue("asks Hermes, closing nothing", keep.contains("recoveredNativeSessionStatus(scope.session, LostTurnClose.Never) == \"idle\""))
        val history = keep.indexOf("\"/api/session\"")
        assertTrue("reads history after the idle answer", history > keep.indexOf("LostTurnClose.Never"))
        val boxSave = keep.indexOf("finishClaim(send)")
        val composerSave = keep.indexOf("returnUnsentWords(scope, send, offline = false, unconfirmed = true)")
        assertTrue("the queued copy and receipt settle together", boxSave in history until composerSave && keep.contains("it.keepUnconfirmed(send)"))
        assertTrue("the composer copy is saved before the record goes", composerSave in history until keep.indexOf("deletePending(send)"))
        assertFalse("never sends it", listOf("/api/chat/start", "askAgainUnconfirmed", "rememberOutbox").any { it in keep })
        // fixrev-send-129 part 5 (NIT 6): a kept box row takes its record's place in the chat, as the composer's copy does, so it can pair with its row.
        val keptRow = body("private fun QueuedMessage.keepUnconfirmed(", "\n\n")
        assertTrue(keptRow.contains("outcome = UNCONFIRMED_OUTCOME") && keptRow.contains("afterRowId = afterRowId ?: send.afterRowId"))
        val watch = body("    private fun watchPendingReceipt(")
        assertTrue("the open chat keeps looking until the turn is over", watch.contains("sendNobodyCanName(send)"))
    }

    /** The reads share the slow line with the send itself: none leaves while a send of two and a half seconds is on its way. */
    @Test fun aSlowSendHasNoHistoryReadBesideIt() {
        val watch = body("    private fun watchPendingReceipt(")
        val (least, most) = checkNotNull(Regex("""val pause = waited\.coerceIn\(([\d_]+)L, ([\d_]+)L\)""").find(watch)).destructured
        assertTrue(watch.contains("delay(pause)") && watch.contains("waited += pause"))
        fun String.ms() = replace("_", "").toLong()
        val reads = generateSequence(least.ms()) { waited -> waited + waited.coerceIn(least.ms(), most.ms()) }
        assertEquals("reads beside a send of 2.5 s", 0, reads.takeWhile { it < 2_500 }.count())
        assertEquals("a lost answer is looked for soon after", listOf(3_000L, 6_000L, 12_000L, 24_000L, 44_000L), reads.take(5).toList())
    }

    @Test fun aChatThatIsNotDeletedOpensWhileAnotherSaveHoldsTheStore() = runBlocking {
        val cache = InMemoryProjectionCache().cache
        val owner = Scope("https://open.example", "synthetic-owner", "default")
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val saving = launch(Dispatchers.Default) { cache.edit { entered.complete(Unit); gate.await() } }
        entered.await()
        try { assertNull(withTimeout(5_000) { cache.editDeleted<String>(owner, "chat-a") { error("this chat is not deleted") } }) }
        finally { gate.complete(Unit); saving.join() }
        cache.write(owner, DELETED_HISTORY_KIND, """{"chats":[{"session_id":"chat-a","title":"Synthetic"}]}""", protected = true)
        assertEquals("Synthetic", cache.editDeleted(owner, "chat-a") { decodeDeletedHistory(read(owner, DELETED_HISTORY_KIND)).single().title })
    }
}
