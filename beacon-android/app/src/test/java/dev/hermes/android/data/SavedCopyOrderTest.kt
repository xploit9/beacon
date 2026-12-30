package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** V-A: a saved chat copy is encrypted off the thread that draws, and one that is ready late never stands over a newer one. Synthetic data only. */
class SavedCopyOrderTest {
    private val scope = Scope("https://saved-copy.invalid", "synthetic-owner", "default", nativeProvider = "fixture").session("chat-a")
    private val memory = InMemoryProjectionCache()
    private val cipher = ProjectionCache::class.java.getDeclaredField("cipher").apply { isAccessible = true }.get(memory.cache) as AppCipher
    private val started = List(2) { CompletableDeferred<Unit>() }
    private val gates = List(2) { CountDownLatch(1) }

    /** The first two encryptions each wait for their gate. */
    private fun holdEncryptions() {
        val next = AtomicInteger()
        cipher.beforeEncryptForTest = {
            val turn = next.getAndIncrement()
            if (turn < gates.size) { started[turn].complete(Unit); gates[turn].await(5, TimeUnit.SECONDS) }
        }
    }
    private suspend fun save(title: String) = memory.cache.writeSession(scope, JSONObject().put("session_id", "chat-a").put("title", title).toString())
    private suspend fun onDisk() = memory.read(scope, "session")?.let { JSONObject(it).string("title") }

    @Test fun savingAChatEncryptsNothingOnTheCallersThread() = runBlocking {
        val caller = Thread.currentThread()
        val here = AtomicInteger()
        cipher.beforeEncryptForTest = { if (Thread.currentThread() === caller) here.incrementAndGet() }
        save("Only")
        assertEquals("encryptions on the caller's thread", 0, here.get())
        assertEquals("Only", onDisk())
    }

    @Test fun aSlowOlderCopyDoesNotReplaceTheNewerOne() = runBlocking {
        holdEncryptions()
        val older = launch { save("Older") }
        started[0].await()
        gates[1].countDown()
        save("Newer")
        gates[0].countDown()
        older.join()
        assertEquals("Newer", onDisk())
    }

    @Test fun anOlderCopyStillReachesTheDiskWhenTheNewerSaveWasCancelled() = runBlocking {
        holdEncryptions()
        val older = launch { save("Older") }
        started[0].await()
        val newer = launch { save("Newer") }
        started[1].await()
        newer.cancel()
        gates.forEach(CountDownLatch::countDown)
        newer.join(); older.join()
        assertEquals("Older", onDisk())
    }

    @Test fun aCopyStillBeingEncryptedDoesNotComeBackAfterItsChatIsRemoved() = runBlocking {
        holdEncryptions()
        val saving = launch { save("Removed") }
        started[0].await()
        memory.cache.edit { delete(scope, "session") }
        gates[0].countDown()
        saving.join()
        assertNull(onDisk())
    }

    @Test fun aSigningOutProfileCannotKeepOrRepaintItsChats() = runBlocking {
        save("Visible")
        assertTrue(memory.cache.recentSession(scope)?.contains("Visible") == true)
        holdEncryptions()
        val saving = launch { save("Late") }
        withTimeout(3_000) { started[0].await() }
        try {
            val profile = scope.copy(session = "")
            assertTrue(memory.cache.deleteUnprotected(profile, null, listOf(scope.session)))
        } finally { gates[0].countDown() }
        saving.join()
        assertNull(memory.cache.recentSession(scope))
        assertNull(onDisk())
    }

    /** S2: every other row, the list of all chats among them. */
    @Test fun aRowIsEncryptedElsewhereInOrderAndNoReadWaitsForIt() = runBlocking {
        val list = scope.copy(session = "")
        val kind = "conversation-index"
        val caller = Thread.currentThread()
        val here = AtomicInteger()
        cipher.beforeEncryptForTest = { if (Thread.currentThread() === caller) here.incrementAndGet() }
        memory.cache.write(list, kind, "First")
        assertEquals("encryptions on the caller's thread", 0, here.get())
        holdEncryptions()
        gates[1].countDown()
        val older = launch { memory.cache.write(list, kind, "Older") }
        started[0].await()
        val newer = launch { memory.cache.write(list, kind, "Newer") }
        assertEquals("First", withTimeout(3_000) { memory.cache.read(list, kind) })
        gates[0].countDown()
        older.join(); newer.join()
        assertEquals("Newer", memory.cache.read(list, kind))
    }

    /** Both saves change threads before they reach the store, so they can arrive the other way round. */
    @Test fun ofTwoSavesStartedOneAfterTheOtherTheLaterOneStays() = runBlocking {
        val wrong = (1..2_000).count { n ->
            listOf("older", "newer").map { launch { memory.cache.write(scope, "side-question", "$n $it") } }.joinAll()
            memory.read(scope, "side-question") != "$n newer"
        }
        assertEquals("times the older one stayed", 0, wrong)
    }

    @Test fun aSaveAskedForBeforeARemovalNeverBringsTheRowBack() = runBlocking {
        val back = (1..2_000).count { n ->
            listOf(launch { memory.cache.write(scope, "live-turn", "$n") }, launch { memory.cache.delete(scope, "live-turn") }).joinAll()
            memory.read(scope, "live-turn") != null
        }
        assertEquals("times the removed row was back", 0, back)
        memory.cache.write(scope, "live-turn", "Next turn")
        assertFalse("another value stays", memory.cache.delete(scope, "live-turn", "Last turn"))
        assertEquals("Next turn", memory.read(scope, "live-turn"))
    }

    @Test fun aRowSavedAfterItsRemovalWasAskedForStays() = runBlocking {
        val lost = (1..2_000).count { n ->
            listOf(launch { memory.cache.delete(scope, "live-turn") }, launch { memory.cache.write(scope, "live-turn", "$n") }).joinAll()
            memory.read(scope, "live-turn") != "$n"
        }
        assertEquals("times the newer row was removed", 0, lost)
    }

    @Test fun aRemovedChatStaysRemovedThoughACopyWasAskedForMeanwhile() = runBlocking {
        save("Saved")
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holding = launch { memory.cache.edit { held.complete(Unit); release.await() } }
        held.await()
        val removing = launch { memory.cache.delete(scope, "session") }
        val saving = launch { save("Meanwhile") }
        yield()
        release.complete(Unit)
        listOf(holding, removing, saving).joinAll()
        assertNull(onDisk())
    }

    /** Sign-out: a save asked for before it that reaches the store after it leaves nothing disposable behind; his own words stay. */
    @Test fun aSaveAskedForBeforeTheSignOutLeavesNothingBehind() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val waiting = AtomicInteger()
        val late = InMemoryProjectionCache(beforeUse = { if (waiting.incrementAndGet() == 3) asked.complete(Unit); go.await(); true })
        val saves = listOf(
            launch { late.cache.write(scope, "attachments:1", "Old") },
            launch { late.cache.write(scope, "side-question", "Old", protected = true) },
            launch { late.cache.write(scope, "phone-editors", "His words", protected = true) },
        )
        asked.await()
        val removal = DeviceRemovalAuthority(scope) { action -> action(); true }
        assertTrue(late.cache.deleteUnprotected(scope.copy(session = ""), removal, listOf(scope.session)))
        assertTrue(late.cache.deleteIfCurrent(scope, "side-question", removal))
        go.complete(Unit)
        saves.joinAll()
        assertNull("swept with the chat", late.read(scope, "attachments:1"))
        assertNull("removed by name", late.read(scope, "side-question"))
        assertEquals("His words", late.read(scope, "phone-editors"))
    }

    @Test fun aRowRemovedWhileItIsEncryptedStaysRemoved() = runBlocking {
        holdEncryptions()
        val saving = launch { memory.cache.write(scope, "live-turn", "Removed") }
        started[0].await()
        val removing = launch { memory.cache.edit { delete(scope, "live-turn") } }
        yield()
        gates[0].countDown()
        saving.join(); removing.join()
        assertNull(memory.read(scope, "live-turn"))
    }

    @Test fun aCopyThatCannotBeSavedThrowsNothingButACancellationPasses() = runBlocking {
        cipher.beforeEncryptForTest = { throw IOException("No space left on device") }
        persistSessionProjection("{}") { memory.cache.prepareWrite(scope, "live:s", it, false) }
        cipher.beforeEncryptForTest = { throw CancellationException() }
        assertTrue(runCatching { persistSessionProjection("{}") { memory.cache.prepareWrite(scope, "live:s", it, false) } }.exceptionOrNull() is CancellationException)
    }

    /** The reply's own copies: nothing is encrypted where the reply is drawn, and the late save stays cancellable until it is on disk. */
    @Test fun aReplysCopyIsEncryptedElsewhereAndTheLateOneCanStillBeCancelled() {
        val module = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val save = File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
            .substringAfter("private suspend fun saveFollowedFrame(").substringBefore("\n    }\n\n")
        val all = Regex("""app\.cache\.prepareWrite\(""").findAll(save).count()
        val elsewhere = Regex("""withContext\(Dispatchers\.IO\) \{ app\.cache\.prepareWrite\(""").findAll(save).count()
        assertEquals(2, all)
        assertEquals("encryptions on the thread that draws", 0, all - elsewhere)
        // Nor is a frame turned into text there: encodeProjection does that elsewhere.
        assertFalse(save.contains(".toString()"))
        // Each of the two saves goes through the guard below, so a full disk ends neither the reply nor the app.
        assertEquals(2, Regex("""persistSessionProjection\(.*\{ encoded ->\n *val prepared = """).findAll(save).count())
        assertFalse(save.substringAfter("delay(remaining)").substringBefore("app.cache.edit").contains("liveWriteFlushes.remove"))
    }
}
