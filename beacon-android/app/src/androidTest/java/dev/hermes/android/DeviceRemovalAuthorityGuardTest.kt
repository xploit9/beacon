package dev.hermes.android

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.digest
import dev.hermes.android.data.*
import dev.hermes.android.core.Scope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic isolated preferences and in-memory Room only; execution belongs to the coordinator. */
class DeviceRemovalAuthorityGuardTest {
    private class Fixture : AutoCloseable {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val prefix = "removal-fixture-${UUID.randomUUID()}"
        private val names = mutableSetOf<String>()
        // fix20b: the next pairing save holds while a test reads the generation, or fails to save.
        @Volatile var gate: PrefsGate? = null
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val isolated = "$prefix-$name"
                synchronized(names) { names += isolated }
                val prefs = base.getSharedPreferences(isolated, mode)
                val held = gate
                return if (name == "native-pairing" && held != null) GatedPrefs(prefs, held) else prefs
            }
        }
        val cipher = AppCipher()
        val auth = AuthContext("https://native.example", emptyList(), "alice", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("synthetic-access", "synthetic-refresh", 4_000_000_000, "https://native.example", "alice", "default", "basic"))
        val store = AuthStore(context, cipher)
        val transactions = ThreadPoolExecutor(0, 1, 100, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { task ->
            Thread(task, "removal-fixture-db").apply { isDaemon = true }
        }
        val db = Room.inMemoryDatabaseBuilder(context, ProjectionDb::class.java)
            .setTransactionExecutor(transactions).build()
        val cache = ProjectionCache(db, cipher)
        val pairing = context.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
        private val pairingField = NativePairing::class.java.getDeclaredField("store").apply { isAccessible = true }
        private val previousPairing = pairingField.get(NativePairing)
        init { pairingField.set(NativePairing, pairing); store.write(auth); pair("old-phone") }
        fun pair(id: String) { check(pairing.edit().putString(NativePairing.accountKey(auth.scope()), id).commit()) }
        /** A transient client with no store, so the link writer commits directly (admission null) and the fixture context owns its prefs. */
        fun linkClient(deviceId: String = "linked-phone"): BeaconClient = BeaconClient(auth, null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"device_id":"$deviceId"}""".toResponseBody("application/json".toMediaType())).build()
            }
        }
        fun admit(mode: String) {
            if (mode != "fresh") store.write(auth.copy(owner = "bob", bearer = auth.bearer?.copy(owner = "bob")))
            if (mode != "switch") store.write(auth)
        }
        fun client(beforeReply: () -> Unit = {}): BeaconClient = BeaconClient(auth, store, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                beforeReply()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("Fixture")
                    .body("""{"code":"device_removed"}""".toResponseBody("application/json".toMediaType())).build()
            }
        })
        override fun close() {
            // Room may enqueue transaction cleanup after close; its idle daemon worker retires itself.
            db.close()
            pairingField.set(NativePairing, previousPairing)
            synchronized(names) { names.forEach(base::deleteSharedPreferences) }
        }
    }

    @Test fun realStoredAdmissionRejectsSwitchAbaAndFreshSignInBeforeReply() = runBlocking {
        for (mode in listOf("switch", "aba", "fresh")) Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val removed = AtomicInteger()
            val oldRemoved = NativeDeviceRemoval.onRemoved
            val oldForget = NativeDeviceRemoval.onForgetScreens
            val account = fixture.auth.scope().copy(profile = "", session = "")
            val client = fixture.client { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            NativeDeviceRemoval.onRemoved = { captured -> captured.ifCurrent { removed.incrementAndGet(); NativePairing.clearDeviceId(fixture.context, captured.scope) } }
            NativeDeviceRemoval.onForgetScreens = { captured -> runBlocking { fixture.cache.deleteIfCurrent(account, "screens", captured) }; Unit }
            val reply = async(Dispatchers.IO) { runCatching { client.nativeRequest("/api/plugins/beacon/mobile/health") } }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.admit(mode); fixture.pair("fresh-phone"); fixture.cache.write(account, "screens", "fresh-row")
                release.countDown()
                val refusal = withTimeout(5_000) { reply.await() }.exceptionOrNull()
                assertTrue("A stale reply is refused before applying device removal", refusal is CachedIdentityMismatch || refusal is NativeAuthExpiredException || refusal is ApiFailure && refusal.status == 403)
                assertEquals(0, removed.get())
                assertEquals("fresh-phone", NativePairing.deviceId(fixture.context, fixture.auth.scope()))
                assertEquals("fresh-row", fixture.cache.read(account, "screens"))
            } finally {
                release.countDown(); reply.cancel(); client.closeNative()
                NativeDeviceRemoval.onRemoved = oldRemoved; NativeDeviceRemoval.onForgetScreens = oldForget
            }
        }
    }

    @Test fun admissionAfterValidationBeforeTargetMutationKeepsNewPairingAndScreens() = runBlocking {
        for (mode in listOf("aba", "fresh")) Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val oldRemoved = NativeDeviceRemoval.onRemoved
            val oldForget = NativeDeviceRemoval.onForgetScreens
            val account = fixture.auth.scope().copy(profile = "", session = "")
            NativeDeviceRemoval.onRemoved = { captured ->
                assertFalse(Thread.holdsLock(fixture.store))
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
                captured.ifCurrent { NativePairing.clearDeviceId(fixture.context, captured.scope) }
            }
            NativeDeviceRemoval.onForgetScreens = { captured -> runBlocking { fixture.cache.deleteIfCurrent(account, "screens", captured) }; Unit }
            val client = fixture.client()
            val reply = async(Dispatchers.IO) { runCatching { client.nativeRequest("/api/plugins/beacon/mobile/health") } }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.admit(mode); fixture.pair("fresh-phone"); fixture.cache.write(account, "screens", "fresh-row")
                release.countDown()
                val refusal = withTimeout(5_000) { reply.await() }.exceptionOrNull()
                assertTrue("A stale reply cannot apply device removal", refusal is CachedIdentityMismatch || refusal is NativeAuthExpiredException || refusal is ApiFailure && refusal.status == 403)
                assertEquals("fresh-phone", NativePairing.deviceId(fixture.context, fixture.auth.scope()))
                assertEquals("fresh-row", fixture.cache.read(account, "screens"))
            } finally {
                release.countDown(); reply.cancel(); client.closeNative()
                NativeDeviceRemoval.onRemoved = oldRemoved; NativeDeviceRemoval.onForgetScreens = oldForget
            }
        }
    }

    @Test fun actualRoomDeletionChecksAuthorityAfterAcquiringItsTransaction() = runBlocking {
        Fixture().use { fixture ->
            val account = fixture.auth.scope().copy(profile = "", session = "")
            val removal = requireNotNull(fixture.store.deviceRemovalAuthority(fixture.auth.scope()))
            fixture.cache.write(account, "screens", "old-row")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holding = async(Dispatchers.IO) { fixture.db.withTransaction {
                entered.complete(Unit); release.await()
                fixture.admit("fresh")
                val key = "${account.key}:${"screens".digest()}"
                val bytes = fixture.cipher.encrypt("fresh-row".toByteArray(), key)
                fixture.db.rows().put(Projection(key, account.key, bytes, System.currentTimeMillis(), false, bytes.size.toLong()))
            } }
            withTimeout(5_000) { entered.await() }
            val executor = fixture.db.transactionExecutor
            val executorLock = executor.javaClass.getDeclaredField("syncLock").apply { isAccessible = true }.get(executor)
            val pending = executor.javaClass.getDeclaredField("tasks").apply { isAccessible = true }.get(executor) as Collection<*>
            val queuedBefore = synchronized(executorLock) { pending.size }
            val deleting = async(Dispatchers.IO) { fixture.cache.deleteIfCurrent(account, "screens", removal) }
            try {
                // Room 2.8.2 queues here before it invokes the underlying transaction executor.
                withTimeout(5_000) { while (synchronized(executorLock) { pending.size <= queuedBefore }) delay(1) }
                release.complete(Unit)
                withTimeout(5_000) { holding.await(); assertFalse(deleting.await()) }
                assertEquals("fresh-row", fixture.cache.read(account, "screens"))
            } finally { release.complete(Unit); holding.cancel(); deleting.cancel() }
        }
    }

    @Test fun currentStoredAuthorityClearsOnlyItsPairingAndScreens() = runBlocking {
        Fixture().use { fixture ->
            val account = fixture.auth.scope().copy(profile = "", session = "")
            val removal = requireNotNull(fixture.store.deviceRemovalAuthority(fixture.auth.scope()))
            fixture.cache.write(account, "screens", "old-row")
            fixture.cache.write(fixture.auth.scope().session("synthetic-chat"), "draft", "keep-draft", protected = true)
            assertTrue(removal.ifCurrent { NativePairing.clearDeviceId(fixture.context, removal.scope) })
            assertTrue(fixture.cache.deleteIfCurrent(account, "screens", removal))
            assertNull(NativePairing.deviceId(fixture.context, fixture.auth.scope()))
            assertNull(fixture.cache.read(account, "screens"))
            assertEquals("keep-draft", fixture.cache.read(fixture.auth.scope().session("synthetic-chat"), "draft"))
            assertEquals(fixture.auth.scope(), fixture.store.read(fixture.auth.origin).scope())
        }
    }

    // fix20b (REVIEW-DELTA20 SHOULD 4): a projection transaction reads the pairing generation without the monitor, and both writers retire the old link before their prefs save.

    @Test fun aProjectionTransactionReadsTheRetiredLinkWithoutWaitingForTheRemovalSave() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val scope = fixture.auth.scope()
            withIsolatedGeneration(scope) {
                val account = scope.copy(profile = "", session = "")
                fixture.cache.write(account, "screens", "fix20b-row")
                val link = NativePairing.capture(scope)
                assertTrue(link.isCurrent())
                val gate = PrefsGate()
                fixture.gate = gate
                val removal = async(Dispatchers.IO) { NativePairing.clearDeviceId(fixture.context, scope) }
                val predicateRan = CountDownLatch(1)
                var current: Boolean? = null
                val commit = async(Dispatchers.IO) {
                    fixture.cache.delete(account, "screens", "fix20b-row", commitIf = {
                        current = link.isCurrent()
                        predicateRan.countDown()
                        current == true
                    })
                }
                var failure: Throwable? = null
                try {
                    assertTrue("the removal must reach its prefs save", gate.entered.await(10, TimeUnit.SECONDS))
                    assertTrue("commitIf waited for the removal monitor instead of reading the generation",
                        predicateRan.await(5, TimeUnit.SECONDS))
                    assertEquals("the link is retired before the removal's save begins", false, current)
                } catch (t: Throwable) { failure = t } finally { gate.release.countDown() }
                removal.await()
                assertFalse("a retired link keeps the row", withTimeout(10_000) { commit.await() })
                assertEquals("fix20b-row", fixture.cache.read(account, "screens"))
                failure?.let { throw it }
            }
        }
    }

    @Test fun aRelinkRetiresTheOldLinkBeforeItsPrefsSave() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val scope = fixture.auth.scope()
            withIsolatedGeneration(scope) {
                val old = NativePairing.capture(scope)
                assertTrue(old.isCurrent())
                val gate = PrefsGate()
                fixture.gate = gate
                val client = fixture.linkClient()
                val relink = async(Dispatchers.IO) { NativePairing.linkWithAuthority(fixture.context, client, explicit = true) }
                var failure: Throwable? = null
                try {
                    assertTrue("the relink must reach its prefs save", gate.entered.await(10, TimeUnit.SECONDS))
                    val read = withDeadline(5_000) { old.isCurrent() }
                    assertTrue("the old link's read waited for the relink save", read.first)
                    assertEquals("a relink retires the old link before its save", false, read.second)
                } catch (t: Throwable) { failure = t } finally { gate.release.countDown() }
                val linked = runCatching { withTimeout(10_000) { relink.await() } }.getOrNull()
                assertEquals("linked-phone", linked?.deviceId)
                client.closeNative()
                failure?.let { throw it }
            }
        }
    }

    @Test fun aFailedRelinkSaveStillRetiresTheOldLinkAndThrowsPairingFailure() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val scope = fixture.auth.scope()
            withIsolatedGeneration(scope) {
                val old = NativePairing.capture(scope)
                assertTrue(old.isCurrent())
                val gate = PrefsGate().apply { succeeds = false }
                fixture.gate = gate
                val client = fixture.linkClient()
                var failure: Throwable? = null
                try {
                    val relink = async(Dispatchers.IO) { runCatching { NativePairing.linkWithAuthority(fixture.context, client, explicit = true) } }
                    assertTrue("the relink must reach its prefs save", gate.entered.await(10, TimeUnit.SECONDS))
                    gate.release.countDown()
                    val outcome = withTimeout(10_000) { relink.await() }.exceptionOrNull()
                    assertTrue("a failed save must still throw PairingFailure: $outcome", outcome is PairingFailure)
                    assertEquals("This phone linked, but Beacon couldn't save its device ID.", outcome!!.message)
                    assertFalse("a failed save leaves old links retired", old.isCurrent())
                    assertEquals("the unsaved id is not kept", "old-phone", NativePairing.deviceId(fixture.context, scope))
                } catch (t: Throwable) { failure = t } finally { gate.release.countDown() }
                client.closeNative()
                failure?.let { throw it }
            }
        }
    }

    @Test fun ifCurrentStillWaitsForARemovalSave() = runBlocking<Unit> {
        Fixture().use { fixture ->
            val scope = fixture.auth.scope()
            withIsolatedGeneration(scope) {
                val link = NativePairing.capture(scope)
                val gate = PrefsGate()
                fixture.gate = gate
                val removal = async(Dispatchers.IO) { NativePairing.clearDeviceId(fixture.context, scope) }
                val started = CountDownLatch(1)
                val done = CountDownLatch(1)
                var ran = false
                var returned: Boolean? = null
                val caller = Thread({
                    started.countDown()
                    returned = link.ifCurrent { ran = true }
                    done.countDown()
                }, "fix20b-ifcurrent").apply { isDaemon = true; start() }
                var failure: Throwable? = null
                try {
                    assertTrue("the removal must reach its prefs save", gate.entered.await(10, TimeUnit.SECONDS))
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    assertFalse("ifCurrent must wait while the removal holds its save", done.await(500, TimeUnit.MILLISECONDS))
                } catch (t: Throwable) { failure = t } finally { gate.release.countDown() }
                assertTrue("ifCurrent returns after the removal's save", done.await(10, TimeUnit.SECONDS))
                caller.join(5_000)
                removal.await()
                assertFalse("a retired link's action never runs", ran)
                assertEquals(false, returned)
                failure?.let { throw it }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun linkGenerations(): MutableMap<String, Any> =
        NativePairing::class.java.getDeclaredField("linkGenerations").apply { isAccessible = true }
            .get(NativePairing) as MutableMap<String, Any>

    private suspend fun <T> withIsolatedGeneration(scope: Scope, block: suspend () -> T): T {
        val key = NativePairing.unlinkedKey(scope)
        val generations = linkGenerations()
        val previous = generations[key]
        try { return block() } finally { if (previous == null) generations.remove(key) else generations[key] = previous }
    }

    /** Reads on a helper thread, so a monitor-blocked read fails its deadline instead of hanging the test. */
    private fun <T> withDeadline(millis: Long, block: () -> T): Pair<Boolean, T?> {
        val done = CountDownLatch(1)
        var value: T? = null
        Thread({ value = block(); done.countDown() }, "fix20b-generation-read").apply { isDaemon = true; start() }
        val returned = done.await(millis, TimeUnit.MILLISECONDS)
        return returned to value
    }
}

internal class PrefsGate {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    @Volatile var succeeds = true
}

internal class GatedPrefs(private val base: android.content.SharedPreferences, private val gate: PrefsGate) :
    android.content.SharedPreferences by base {
    override fun edit(): android.content.SharedPreferences.Editor = GatedEditor(base.edit(), gate)
}

private class GatedEditor(private val base: android.content.SharedPreferences.Editor, private val gate: PrefsGate) :
    android.content.SharedPreferences.Editor {
    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor { base.putString(key, value); return this }
    override fun putStringSet(key: String?, values: MutableSet<String>?): android.content.SharedPreferences.Editor { base.putStringSet(key, values); return this }
    override fun putInt(key: String?, value: Int): android.content.SharedPreferences.Editor { base.putInt(key, value); return this }
    override fun putLong(key: String?, value: Long): android.content.SharedPreferences.Editor { base.putLong(key, value); return this }
    override fun putFloat(key: String?, value: Float): android.content.SharedPreferences.Editor { base.putFloat(key, value); return this }
    override fun putBoolean(key: String?, value: Boolean): android.content.SharedPreferences.Editor { base.putBoolean(key, value); return this }
    override fun remove(key: String?): android.content.SharedPreferences.Editor { base.remove(key); return this }
    override fun clear(): android.content.SharedPreferences.Editor { base.clear(); return this }
    override fun apply() { base.apply() }
    override fun commit(): Boolean {
        gate.entered.countDown()
        check(gate.release.await(30, TimeUnit.SECONDS)) { "the test did not release the pairing save" }
        return if (gate.succeeds) base.commit() else false
    }
}
