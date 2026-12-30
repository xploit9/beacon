package dev.hermes.android.data

import dev.hermes.android.OFFLINE_OUTCOME
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.nextOutboxToSend
import dev.hermes.android.notSent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheLeaseTest {
    private class StoreFixture {
        val values = mutableMapOf<String, String>()
        private fun crypt(bytes: ByteArray, binding: String): ByteArray {
            val key = binding.toByteArray()
            return bytes.copyOf().also { out -> for (index in out.indices) out[index] = (out[index].toInt() xor key[index % key.size].toInt()).toByte() }
        }
        fun store(whileSignedIn: (Scope, () -> Unit) -> Unit = { _, save -> save() }) = CacheLeaseStore(
            read = { values[it] },
            write = { key, value -> if (value == null) values.remove(key) else values[key] = value; true },
            keys = { values.keys.toSet() },
            encrypt = ::crypt,
            decrypt = ::crypt,
            whileSignedIn = whileSignedIn,
        )
    }

    private val a = Scope("https://cache.example", "owner-a", "default", nativeProvider = "fixture")
    private val b = Scope("https://cache.example", "owner-b", "default", nativeProvider = "fixture")
    private val c = Scope("https://cache.example", "owner-c", "default", nativeProvider = "fixture")
    private val expired = CacheLease("lease-old", 1L, 100L)
    private val current = CacheLease("lease-current", 1_000L, 1_000L + 30L * 24 * 60 * 60 * 1000)
    private fun account(scope: Scope) = scope.copy(profile = "", session = "")

    @Test fun expiredUnrenewedPluginKeyCacheIsWipedAtStartAndUnrelatedCacheSurvives() = runBlocking<Unit> {
        val fixture = StoreFixture()
        val store = fixture.store()
        assertTrue(store.save(a, CacheLease("lease-owner-a", 1L, 100L)))
        assertTrue(store.save(b, CacheLease("lease-owner-b", 1L, 10_000L)))
        val cache = mutableSetOf("owner-a:session", "owner-a:screens", "owner-b:session")
        val wiped = mutableListOf<String>()
        val manager = CacheLeaseManager(
            store,
            wipe = { scope -> wiped += scope.key; cache.removeAll { it.startsWith(scope.owner + ":") } },
            renew = { _, _ -> null },
            clock = { 1_000L },
        )
        manager.reconcileStartup(a)
        assertEquals(listOf(account(a).key), wiped)
        assertEquals(setOf("owner-b:session"), cache)
        assertNull(store.load(a))
        assertNotNull(store.load(b))
    }

    @Test fun renewedLeaseKeepsTheCacheAndIsSavedAfterOnlineRenewal() = runBlocking<Unit> {
        val store = StoreFixture().store()
        assertTrue(store.save(a, CacheLease("lease-owner-a", 1L, 100L)))
        val events = mutableListOf<String>()
        val renewed = CacheLease("lease-owner-a", 1L, 1_000L + 30L * 24 * 60 * 60 * 1000)
        val manager = CacheLeaseManager(
            store,
            wipe = { events += "wipe" },
            renew = { scope, previous ->
                events += "renew:${scope.key}:${previous?.pluginKey}"
                renewed
            },
            clock = { 1_000L },
        )
        manager.reconcileStartup(a)
        assertEquals(listOf("renew:${account(a).key}:lease-owner-a"), events)
        assertTrue(manager.allows(a))
        assertEquals(renewed, store.load(a))
    }

    @Test fun onlineRenewalIsAttemptedBeforeAnExpiredCacheIsWiped() = runBlocking<Unit> {
        val store = StoreFixture().store()
        assertTrue(store.save(a, CacheLease("lease-owner-a", 1L, 100L)))
        val events = mutableListOf<String>()
        val manager = CacheLeaseManager(
            store,
            wipe = { events += "wipe" },
            renew = { _, _ -> events += "renew"; null },
            clock = { 1_000L },
        )
        assertTrue("what the wipe leaves is read", manager.ensureUsable(a))
        assertEquals(listOf("renew", "wipe"), events)
        assertTrue(manager.allows(a))
        assertNull(store.load(a))
    }

    @Test fun missingLeaseDoesNotWipeAnUpgradedCacheAndIsAcquiredOnline() = runBlocking<Unit> {
        val store = StoreFixture().store()
        var wiped = 0
        var online = false
        var now = 1_000L
        val acquired = CacheLease("lease-new", 1L, 99_000L)
        val jobs = mutableListOf<suspend () -> Unit>()
        val manager = CacheLeaseManager(
            store,
            wipe = { wiped++ },
            renew = { _, _ -> if (online) acquired else null },
            clock = { now },
            launchRenewal = { jobs += it },
        )
        assertTrue(manager.ensureUsable(a))
        jobs.removeAt(0).invoke()
        assertEquals(0, wiped)
        online = true
        now = 40_000L
        assertTrue(manager.ensureUsable(a))
        jobs.removeAt(0).invoke()
        assertEquals(0, wiped)
        assertEquals(acquired, store.load(a))
    }

    /** What a saved read is told at once; null while it still waits. */
    private fun CoroutineScope.answerNow(manager: CacheLeaseManager, scope: Scope): Boolean? {
        var answer: Boolean? = null
        launch(start = CoroutineStart.UNDISPATCHED) { answer = manager.ensureUsable(scope) }
        return answer
    }

    @Test fun aFirstLeaseRequestThatHangsHoldsUpNoSavedRead() = runBlocking<Unit> {
        val hermes = CompletableDeferred<CacheLease?>()
        val asked = mutableListOf<String>()
        val manager = CacheLeaseManager(
            StoreFixture().store(),
            wipe = { error("Nothing expired") },
            renew = { scope, _ -> asked += scope.owner; hermes.await() },
            clock = { 1_000L },
            launchRenewal = { renewal -> launch(start = CoroutineStart.UNDISPATCHED) { renewal() } },
        )
        assertEquals("the account that asks", true, answerNow(manager, a))
        assertEquals("another account", true, answerNow(manager, b))
        assertEquals("the same account again", true, answerNow(manager, a))
        assertEquals("one request for each account", listOf("owner-a", "owner-b"), asked)
        hermes.complete(null)
    }

    @Test fun anExpiredLeaseStillHoldsTheReadUntilHermesAnswers() = runBlocking<Unit> {
        val store = StoreFixture().store()
        assertTrue(store.save(a, CacheLease("lease-owner-a", 1L, 100L)))
        val hermes = CompletableDeferred<CacheLease?>()
        val manager = CacheLeaseManager(
            store,
            wipe = { error("Hermes renewed it") },
            renew = { _, _ -> hermes.await() },
            clock = { 1_000L },
        )
        var answer: Boolean? = null
        val read = launch(start = CoroutineStart.UNDISPATCHED) { answer = manager.ensureUsable(a) }
        assertNull("nothing is shown before Hermes answers", answer)
        hermes.complete(CacheLease("lease-owner-a", 1L, 1_000L + 30L * 24 * 60 * 60 * 1000))
        read.join()
        assertEquals(true, answer)
    }

    /** Several accounts on one phone. Hermes answers an account's request only when the test says so. */
    private class Accounts(val store: CacheLeaseStore) {
        val asked = mutableListOf<String>()
        val wiped = mutableListOf<String>()
        private val answers = mutableMapOf<String, CompletableDeferred<CacheLease?>>()
        fun answer(scope: Scope): CompletableDeferred<CacheLease?> = answers.getOrPut(scope.owner) { CompletableDeferred() }
        val manager = CacheLeaseManager(
            store,
            wipe = { scope -> wiped += scope.owner },
            renew = { scope, _ -> asked += scope.owner; answer(scope).await() },
            clock = { 1_000L },
        )
    }

    @Test fun anotherAccountsExpiredLeaseHoldsUpNoSavedReadOfTheAccountInUse() = runBlocking<Unit> {
        val phone = Accounts(StoreFixture().store())
        assertTrue(phone.store.save(a, current))
        assertTrue(phone.store.save(b, expired))
        val start = launch(start = CoroutineStart.UNDISPATCHED) { phone.manager.reconcileStartup(a) }
        assertEquals("the other account waits for Hermes", listOf("owner-b"), phone.asked)
        assertEquals("the account in use reads at once", true, answerNow(phone.manager, a))
        start.cancelAndJoin()
    }

    @Test fun theAccountInUseIsRenewedFirstAndTheOthersOneAfterTheOther() = runBlocking<Unit> {
        val phone = Accounts(StoreFixture().store())
        for (scope in listOf(b, c, a)) assertTrue(phone.store.save(scope, expired))
        val start = launch(start = CoroutineStart.UNDISPATCHED) { phone.manager.reconcileStartup(a) }
        assertEquals(listOf("owner-a"), phone.asked)
        val read = async(start = CoroutineStart.UNDISPATCHED) { phone.manager.ensureUsable(a) }
        assertFalse("nothing expired is read before its own renewal", read.isCompleted)
        phone.answer(a).complete(current)
        assertTrue(read.await())
        assertEquals("one at a time", listOf("owner-a", "owner-b"), phone.asked)
        phone.answer(b).complete(null)
        phone.answer(c).complete(current)
        start.join()
        assertEquals(listOf("owner-a", "owner-b", "owner-c"), phone.asked)
        assertEquals("only the refused account", listOf("owner-b"), phone.wiped)
    }

    @Test fun aSwitchToAnotherAccountWaitsOnlyForThatAccountsRenewal() = runBlocking<Unit> {
        val phone = Accounts(StoreFixture().store())
        assertTrue(phone.store.save(a, current))
        for (scope in listOf(b, c)) assertTrue(phone.store.save(scope, expired))
        val start = launch(start = CoroutineStart.UNDISPATCHED) { phone.manager.reconcileStartup(a) }
        val readB = async(start = CoroutineStart.UNDISPATCHED) { phone.manager.ensureUsable(b) }
        phone.answer(c).complete(current)
        assertEquals("does not wait for the renewal before it", true, answerNow(phone.manager, c))
        assertFalse("still waits for its own", readB.isCompleted)
        phone.answer(b).complete(current)
        assertTrue(readB.await())
        start.join()
        assertEquals("one request for each account", listOf("owner-b", "owner-c"), phone.asked)
        assertEquals(emptyList<String>(), phone.wiped)
    }

    @Test fun aSignOutDuringARenewalBringsBackNeitherTheLeaseNorTheCopy() = runBlocking<Unit> {
        var signedIn = true
        val phone = Accounts(StoreFixture().store(whileSignedIn = { _, save -> if (signedIn) save() }))
        assertTrue(phone.store.save(b, expired))
        val start = launch(start = CoroutineStart.UNDISPATCHED) { phone.manager.reconcileStartup(null) }
        val read = async(start = CoroutineStart.UNDISPATCHED) { phone.manager.ensureUsable(b) }
        signedIn = false
        phone.answer(b).complete(current)
        start.join()
        assertTrue("the copy is gone, so nothing is refused", read.await())
        assertNull(phone.store.load(b))
        assertEquals(listOf("owner-b"), phone.wiped)
    }

    @Test fun aRenewalOrAWipeThatWasCutOffIsMadeUpForAtTheNextStart() = runBlocking<Unit> {
        val phone = Accounts(StoreFixture().store())
        assertTrue(phone.store.save(b, expired))
        launch(start = CoroutineStart.UNDISPATCHED) { phone.manager.reconcileStartup(null) }.cancelAndJoin()
        assertEquals("the app closed during the request", expired, phone.store.load(b))
        val closing = CacheLeaseManager(phone.store, wipe = { throw CancellationException("The app closed") }, renew = { _, _ -> null }, clock = { 1_000L })
        runCatching { closing.reconcileStartup(null) }
        var wipes = 0
        val next = CacheLeaseManager(phone.store, wipe = { wipes++ }, renew = { _, _ -> null }, clock = { 1_000L })
        assertTrue(next.ensureUsable(b))
        assertEquals("a copy that was not wiped yet is wiped before it is read", 1, wipes)
        assertNull(phone.store.load(b))
    }

    @Test fun aWipeThatFailsDoesNotMakeEveryReadAskHermesAgain() = runBlocking<Unit> {
        val store = StoreFixture().store()
        store.save(a, expired)
        var now = 1_000L
        var asked = 0
        val manager = CacheLeaseManager(store, wipe = { error("The storage refused") }, renew = { _, _ -> asked++; null }, clock = { now })
        assertTrue(runCatching { manager.ensureUsable(a) }.isFailure)
        val second = runCatching { manager.ensureUsable(a) }.getOrNull()
        assertEquals("Hermes was asked once", 1, asked)
        assertEquals("The expired copy is still not read", false, second)
        // The lease is still there for the next try, which wipes again.
        now += 30_000L
        assertTrue(runCatching { manager.ensureUsable(a) }.isFailure)
        assertEquals(2, asked)
    }

    /** Until 1.2.10 the account stayed refused until its new lease arrived, and a draft opened meanwhile was lost. */
    @Test fun anAccountIsRefusedOnlyUntilItsExpiredCopyIsWiped() = runBlocking<Unit> {
        val store = StoreFixture().store()
        var now = 1_000L
        assertTrue(store.save(a, CacheLease("lease-owner-a", 1L, 100L)))
        val hermes = CompletableDeferred<CacheLease?>()
        var request: Job? = null
        var requests = 0
        var wipes = 0
        lateinit var manager: CacheLeaseManager
        manager = CacheLeaseManager(
            store,
            wipe = { wipes++; assertFalse("while the wipe runs", manager.allows(a)) },
            renew = { _, previous -> if (previous != null) null else { requests++; hermes.await() } },
            clock = { now },
            launchRenewal = { renewal -> request = launch(start = CoroutineStart.UNDISPATCHED) { renewal() } },
        )
        assertEquals(true, answerNow(manager, a))
        assertEquals(true, answerNow(manager, a))
        assertEquals("Hermes is not asked at every read", 0, requests)
        now += 30_001L
        assertEquals("while the new request is under way", true, answerNow(manager, a))
        assertEquals(1, requests)
        assertTrue(manager.allows(a))
        val acquired = CacheLease("lease-new", now, now + 99_000L)
        hermes.complete(acquired)
        request?.join()
        assertEquals(true, answerNow(manager, a))
        assertEquals(acquired, store.load(a))
        assertEquals(1, wipes)
    }

    @Test fun aCancelledLeaseRequestCanBeTriedAgain() = runBlocking<Unit> {
        val store = StoreFixture().store()
        val day = 86_400_000L
        var now = 1_700_000_000_000L
        assertTrue(store.save(a, CacheLease("lease-owner-a", now - 20 * day, now + 10 * day)))
        val renewed = CacheLease("lease-owner-a", now, now + 30 * day)
        val jobs = mutableListOf<suspend () -> Unit>()
        var requests = 0
        val manager = CacheLeaseManager(
            store,
            wipe = { error("Nothing expired") },
            renew = { _, _ -> if (++requests == 1) throw CancellationException("timed out") else renewed },
            clock = { now },
            launchRenewal = { jobs += it },
        )
        assertTrue(manager.ensureUsable(a))
        runCatching { jobs.removeAt(0).invoke() }
        now += 30_001L
        assertTrue(manager.ensureUsable(a))
        assertEquals("asks again after the retry delay", 1, jobs.size)
        jobs.removeAt(0).invoke()
        assertEquals(renewed, store.load(a))
    }

    @Test fun aPluginWithoutTheLeaseRouteIsAskedAgainAfterAnHour() = runBlocking<Unit> {
        for ((status, wait) in listOf(404 to 3_600_000L, 500 to 30_000L)) {
            var now = 1_000L
            val jobs = mutableListOf<suspend () -> Unit>()
            val manager = CacheLeaseManager(StoreFixture().store(), wipe = { error("Nothing expired") },
                renew = { _, _ -> throw ApiFailure(status, "Not Found") }, clock = { now }, launchRenewal = { jobs += it })
            assertTrue(manager.ensureUsable(a))
            jobs.removeAt(0).invoke()
            now += wait - 1
            assertTrue(manager.ensureUsable(a))
            assertTrue("$status: not yet", jobs.isEmpty())
            now += 1
            assertTrue(manager.ensureUsable(a))
            assertEquals("$status: asked again", 1, jobs.size)
        }
    }

    @Test fun leaseStoreEncryptsThePluginKeyAndIsolatesAccounts() = runBlocking<Unit> {
        val fixture = StoreFixture()
        val store = fixture.store()
        val lease = CacheLease("synthetic-secret-lease-key", 12L, 34L)
        assertTrue(store.save(a, lease))
        val raw = fixture.values.values.single()
        assertFalse(raw.contains(lease.pluginKey))
        assertFalse(raw.contains(a.owner))
        assertEquals(lease, store.load(a))
        assertNull(store.load(b))
        val damaged = fixture.values.keys.single()
        fixture.values[damaged] = "not-base64-or-json"
        assertNull(fixture.store().load(a))
    }

    @Test fun pluginLeaseAnswerShapeIsParsedStrictly() {
        val issued = 1_700_000_000L
        val expires = issued + 30L * 86_400L
        assertEquals(CacheLease("lease-value", issued * 1_000L, expires * 1_000L),
            cacheLeaseOf(json("lease" to "lease-value", "issued_at" to issued, "expires_at" to expires, "days" to 30)))
        assertNull(cacheLeaseOf(json("lease" to "bad lease", "issued_at" to issued, "expires_at" to expires)))
        assertNull(cacheLeaseOf(json("lease" to "lease-value", "issued_at" to issued, "expires_at" to issued - 1L)))
        assertNull(cacheLeaseOf(json("lease" to "", "issued_at" to issued, "expires_at" to expires)))
    }

    @Test fun validLeaseStartsAheadRenewalWithoutBlockingTheReadOrWiping() = runBlocking<Unit> {
        val store = StoreFixture().store()
        val day = 86_400_000L
        var now = 1_700_000_000_000L
        val lease = CacheLease("lease-owner-a", now - 20 * day, now + 10 * day)
        assertTrue(store.save(a, lease))
        val jobs = mutableListOf<suspend () -> Unit>()
        var renewals = 0
        var wipes = 0
        val manager = CacheLeaseManager(
            store,
            wipe = { wipes++ },
            renew = { _, previous -> renewals++; assertEquals(lease, previous); null },
            clock = { now },
            launchRenewal = { jobs += it },
        )
        assertTrue(manager.ensureUsable(a))
        assertEquals(0, renewals)
        assertEquals(1, jobs.size)
        jobs.removeAt(0).invoke()
        assertEquals(1, renewals)
        assertEquals(0, wipes)
        assertTrue(manager.allows(a))
        assertTrue(manager.ensureUsable(a))
        assertTrue("throttled until the retry delay passes", jobs.isEmpty())
        now += 30_001L
        assertTrue(manager.ensureUsable(a))
        assertEquals(1, jobs.size)
        assertEquals(0, wipes)
    }

    @Test fun aheadRenewalFailureThenDayFifteenSuccessKeepsCachePastDayThirty() = runBlocking<Unit> {
        val store = StoreFixture().store()
        val day = 86_400_000L
        var now = 1_700_100_000_000L
        assertTrue(store.save(a, CacheLease("lease-owner-a", now - 20 * day, now + 10 * day)))
        val jobs = mutableListOf<suspend () -> Unit>()
        var online = false
        var wipes = 0
        val manager = CacheLeaseManager(
            store,
            wipe = { wipes++ },
            renew = { _, _ -> if (online) CacheLease("lease-owner-a", now, now + 30 * day) else null },
            clock = { now },
            launchRenewal = { jobs += it },
        )
        assertTrue(manager.ensureUsable(a))
        jobs.removeAt(0).invoke()
        assertEquals(0, wipes)
        now += 15 * day
        online = true
        assertTrue(manager.ensureUsable(a))
        assertEquals(now + 30 * day, store.load(a)?.expiresAt)
        now += 15 * day
        assertTrue(manager.ensureUsable(a))
        assertEquals(0, wipes)
        assertTrue(manager.allows(a))
    }

    @Test fun phoneThatCannotRenewForThirtyDaysIsStillWiped() = runBlocking<Unit> {
        val store = StoreFixture().store()
        val day = 86_400_000L
        var now = 1_700_200_000_000L
        assertTrue(store.save(a, CacheLease("lease-owner-a", now - 20 * day, now + 10 * day)))
        val jobs = mutableListOf<suspend () -> Unit>()
        var wipes = 0
        val manager = CacheLeaseManager(
            store,
            wipe = { wipes++ },
            renew = { _, _ -> null },
            clock = { now },
            launchRenewal = { jobs += it },
        )
        assertTrue(manager.ensureUsable(a))
        jobs.removeAt(0).invoke()
        now += 30 * day
        assertTrue(manager.ensureUsable(a))
        assertEquals(1, wipes)
        assertNull(store.load(a))
    }

    @Test fun aDraftAndAWaitingMessageOutliveAnExpiredLease() = runBlocking<Unit> {
        val leases = StoreFixture().store()
        var now = 1_000L
        var online = false
        val jobs = mutableListOf<suspend () -> Unit>()
        lateinit var saved: InMemoryProjectionCache
        val manager = CacheLeaseManager(
            leases,
            wipe = { saved.cache.wipeExpiredCache(it) },
            renew = { _, _ -> if (online) CacheLease("lease-new", now, now + 30L * 24 * 60 * 60 * 1000) else null },
            clock = { now },
            launchRenewal = { jobs += it },
        )
        saved = InMemoryProjectionCache(beforeUse = manager::ensureUsable, allows = manager::allows)
        assertTrue(leases.save(a, CacheLease("lease-old", 1L, 100_000L)))
        val chat = a.session("chat-a")
        assertTrue(manager.ensureUsable(chat))
        // The early renewal of the old lease ends without an answer.
        jobs.removeAt(0).invoke()
        saved.write(chat, "session", "transcript")
        saved.cache.changeBox(chat) { Draft("unsent words", queued = listOf(QueuedMessage("waiting words"))) }
        now = 200_000L
        val opened = saved.cache.read(chat, "draft")?.let(Draft::decodeStored) ?: Draft()
        assertNull("the expired copy is wiped", saved.cache.read(chat, "session"))
        online = true
        now += 30_001L
        manager.ensureUsable(chat)
        jobs.forEach { it() }
        assertNotNull("the lease is back", leases.load(a))
        // A scroll saves the chat with the box as it was opened.
        saved.cache.checkpointBoxes(listOf(chat to opened)).single()
        val kept = saved.cache.read(chat, "draft")?.let(Draft::decodeStored)
        assertEquals("unsent words", kept?.text)
        assertEquals(listOf("waiting words"), kept?.queued?.map { it.text })
    }

    @Test fun anAcceptedDraftCheckpointRollsBackWhenItsSignInEndsDuringTheWrite() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        val chat = a.session("chat-a")
        phone.cache.checkpointBoxes(listOf(chat to Draft("Question asked on the side")))
        phone.failAtWrite = phone.writeCount + 2
        var checks = 0
        val attempt = runCatching {
            phone.cache.checkpointBoxes(listOf(chat to Draft()), commitIf = { ++checks == 1 })
        }
        assertTrue(attempt.exceptionOrNull() is CancellationException)
        assertEquals("Question asked on the side", phone.cache.read(chat, "draft")?.let(Draft::decodeStored)?.text)
    }

    /** Hermes lost the empty chat a message waited in: its words go into the chat that opens instead, once, and only his Retry sends them there. */
    @Test fun aMessageThatWaitedOnTheNewChatPageGoesIntoItsChat() = runBlocking<Unit> {
        val cache = InMemoryProjectionCache().cache
        val opened = a.session("new-chat")
        val waiting = QueuedMessage("waiting words", listOf(json("id" to "file-1", "scope_key" to "the lost chat")), outcome = OFFLINE_OUTCOME)
        val unconfirmed = QueuedMessage("unconfirmed words", state = "unknown")
        fun box(scope: Scope) = runBlocking { cache.read(scope, draftKind(scope)) }?.let(Draft::decodeStored)
        cache.changeBox(a) { Draft("typed words", queued = listOf(waiting, unconfirmed)) }
        cache.checkpointBoxes(listOf(opened to checkNotNull(box(a))))
        cache.edit { endPageBox(a, opened) }
        val taken = checkNotNull(box(opened))
        assertEquals("typed words", taken.text)
        assertEquals(listOf(waiting.id to "settled", unconfirmed.id to "unknown"), taken.queued.map { it.id to it.state })
        assertTrue("Retry sends it", taken.queued.first().notSent())
        assertNull("nothing sends it by itself", nextOutboxToSend(taken))
        assertEquals(opened.key, taken.queued.first().attachments.single().getString("scope_key"))
        assertNull("the page's box is gone", box(a))
        // The same chat opens once more while the page still holds a copy.
        cache.changeBox(a) { Draft(queued = listOf(waiting)) }
        cache.edit { endPageBox(a, opened) }
        assertEquals("once, and still Not sent", taken.queued.map { it.id to it.state }, box(opened)?.queued?.map { it.id to it.state })
        // A damaged box of the page goes and stops nothing.
        cache.write(a, draftKind(a), "{damaged", protected = true)
        cache.edit { endPageBox(a, opened) }
        assertNull("the damaged box is gone", cache.read(a, draftKind(a)))
        assertEquals("the chat keeps its own", 2, box(opened)?.queued?.size)
    }

    @Test fun expiredWipeDeletesOnlyThatAccountsUnprotectedRows() = runBlocking<Unit> {
        val cache = InMemoryProjectionCache()
        cache.write(a.session("chat-a"), "session", "expired transcript")
        cache.write(a, "conversation-index", "{\"sessions\":[]}")
        cache.write(b.session("chat-b"), "session", "other account transcript")
        cache.write(a.session("chat-c"), "draft", "unsent words", protected = true)
        cache.cache.wipeExpiredCache(a)
        assertNull(cache.read(a.session("chat-a"), "session"))
        assertNull(cache.read(a, "conversation-index"))
        assertEquals("other account transcript", cache.read(b.session("chat-b"), "session"))
        assertEquals("unsent words", cache.read(a.session("chat-c"), "draft"))
    }

    @Test fun expiredWipeAlsoDropsLegacyRowsWithoutAnAccount() = runBlocking<Unit> {
        val legacy = Projection("legacy-chat", a.key, ByteArray(0), 1L, false, 0L, "")
        val legacyDraft = Projection("legacy-draft", a.key, ByteArray(0), 2L, true, 0L, "")
        val cache = InMemoryProjectionCache(initialSaved = mapOf(legacy.key to legacy, legacyDraft.key to legacyDraft))
        cache.cache.wipeExpiredCache(a)
        assertNull(cache.savedSnapshot[legacy.key])
        assertNotNull(cache.savedSnapshot[legacyDraft.key])
    }
}
