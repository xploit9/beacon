package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceRemovalSignOutTest {
    private fun account(owner: String) = Scope("https://native.example", owner, "default", nativeProvider = "basic")
    /** The mark of a confirmed erase goes with a new sign-in only, and a sign-in that could not take it away is not saved: a later start would wipe it. */
    @Test fun onlyANewSignInTakesTheMarkOfAConfirmedErase() = runBlocking<Unit> {
        val folder = java.nio.file.Files.createTempDirectory("erase-mark").toFile()
        val mark = java.io.File(folder, "mark")
        try {
            val store = CanonicalStoreFixture().newStore(softwareCipher(), mark)
            val origin = "https://native.example"
            val token = NativeBearerRecord("access-1", "refresh-1", 4_000_000_000, origin, "owner", "default", "basic")
            val auth = AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard", bearer = token, nativeProvider = "basic")
            store.write(auth)
            markErase(mark)
            assertTrue(store.replaceBearer(token, token.copy(accessToken = "access-2", refreshToken = "refresh-2"), store.read(origin).signInAdmission))
            assertTrue("a renewed token leaves it", mark.isFile)
            assertNotNull(store.persistWithAdmissionIfUnchanged(store.read(origin), store.authorityEpoch.readVersion(), snapshot = true))
            assertTrue("so does saving the profile he looks at", mark.isFile)
            store.clear(origin)
            assertTrue("and the sign-out itself", mark.isFile)
            store.write(auth)
            assertFalse("a new sign-in takes it", mark.exists())

            store.clear(origin)
            java.io.File(mark, "held").mkdirs() // A mark that cannot be deleted.
            assertTrue(runCatching { store.write(auth) }.isFailure)
            assertTrue("then nobody is signed in", store.read(origin).owner.isBlank())
        } finally { folder.deleteRecursively() }
    }

    /** The app's cipher with a software key: the JVM has no Android keystore to save a sign-in with. */
    private fun softwareCipher() = AppCipher().also {
        AppCipher::class.java.getDeclaredField("key\$delegate").apply { isAccessible = true }
            .set(it, lazyOf(javax.crypto.spec.SecretKeySpec(ByteArray(32) { index -> (index * 5 + 3).toByte() }, "AES")))
    }
    private fun auth(scope: Scope) = AuthContext(
        scope.origin,
        emptyList(),
        scope.owner,
        scope.profile,
        backend = "hermes-dashboard",
        bearer = NativeBearerRecord("access-${scope.owner}", "refresh-${scope.owner}", 4_000_000_000, scope.origin, scope.owner, scope.profile, scope.nativeProvider, issuedAt = 1_000),
    )

    @Test fun deviceRemovalRetiresStoredSignInAndKeepsCleanupFenceUntilReplacement() = runBlocking {
        val store = CanonicalStoreFixture().newStore(softwareCipher())
        val scope = account("alice")
        store.write(auth(scope))
        val expectedAdmission = store.read(scope.origin).signInAdmission
        assertNotNull(expectedAdmission)
        val retired = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { store.retiredSignIns.first() } }
        val removal = requireNotNull(store.deviceRemovalAuthority(scope))

        assertTrue(removal.retire())
        assertFalse(store.holdsRecord(scope.origin))
        val event = withTimeout(5_000) { retired.await() }
        assertTrue(event.deviceRemoved)
        assertSame(expectedAdmission, event.admission)
        assertSame(removal, event.authority)

        var cleaned = 0
        assertTrue(removal.ifCurrent { cleaned++ })
        assertEquals(1, cleaned)
        store.write(auth(scope))
        assertFalse(removal.ifCurrent { error("a replacement sign-in fences off the old cleanup") })
    }

    @Test fun deviceRemovalStillClearsTheSignInWhenStallRetirementFails() = runBlocking {
        val store = CanonicalStoreFixture().newStore(softwareCipher()) { _, _ ->
            error("Synthetic: the stall purge marker could not be saved")
        }
        val scope = account("alice")
        store.write(auth(scope))
        val removal = requireNotNull(store.deviceRemovalAuthority(scope))

        assertTrue(removal.retire())
        assertFalse(store.holdsRecord(scope.origin))
        assertTrue(removal.ifCurrent { })
    }

    /** Row 493: the answer to a lease request can arrive after the account has left this phone. */
    @Test fun aSignOutOrARemovedPhoneDuringTheRequestLeavesNoCacheLease() = runBlocking {
        val scope = account("alice")
        // A sign-out, a removed phone, and another account signed in at the same address.
        val leave = listOf<suspend (AuthStore) -> Unit>(
            { it.remove(scope.origin) },
            { assertTrue(requireNotNull(it.deviceRemovalAuthority(scope)).retire()) },
            { it.write(auth(account("bob"))) },
        )
        for ((case, action) in leave.withIndex()) {
            val store = CanonicalStoreFixture().newStore(softwareCipher())
            store.write(auth(scope))
            val saved = mutableMapOf<String, String>()
            val leases = CacheLeaseStore(
                read = { saved[it] },
                write = { key, value -> if (value == null) saved.remove(key) else saved[key] = value; true },
                keys = { saved.keys.toSet() },
                encrypt = { value, _ -> value },
                decrypt = { value, _ -> value },
                whileSignedIn = store::whileSignedIn,
            )
            var now = 1_000L
            val requests = mutableListOf<suspend () -> Unit>()
            val manager = CacheLeaseManager(
                leases,
                wipe = { error("Nothing expired") },
                renew = { _, _ -> CacheLease("lease-alice", now, now + 99_000L) },
                clock = { now },
                launchRenewal = { requests += it },
            )
            assertTrue(manager.ensureUsable(scope))
            action(store)
            requests.removeAt(0).invoke()
            assertEquals("case $case", emptyMap<String, String>(), saved)

            store.write(auth(scope))
            now += 30_001L
            assertTrue(manager.ensureUsable(scope))
            requests.removeAt(0).invoke()
            assertNotNull("signed in again after case $case", leases.load(scope))
        }
    }

    @Test fun retiredRemovalWipesOnlyTheRemovedAccountCacheAndKeepsAnotherAccount() = runBlocking {
        val store = CanonicalStoreFixture().newStore(softwareCipher())
        val removed = account("alice")
        val kept = account("bob")
        store.write(auth(removed))
        val removal = requireNotNull(store.deviceRemovalAuthority(removed))
        assertTrue(removal.retire())

        val disk = InMemoryProjectionCache()
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val cache = ScreenCache(
            read = { account -> disk.read(account, "screens") },
            write = { account, value -> disk.write(account, "screens", value) },
            drop = { account -> disk.transactional { delete(account, "screens") } },
            jobs = jobs,
            quietMs = 60_000,
        )
        val removedAccount = removed.copy(profile = "", session = "")
        val keptAccount = kept.copy(profile = "", session = "")
        try {
            cache.open(removedAccount)
            cache.set(removed, "devices", json("value" to "removed-default"))
            cache.set(removed.copy(profile = "work"), "devices", json("value" to "removed-work"))
            cache.flush(removedAccount)
            cache.open(keptAccount)
            cache.set(kept, "devices", json("value" to "kept"))
            cache.flush(keptAccount)
            assertNotNull(cache.exact(removed, "devices"))
            assertNotNull(cache.exact(removed.copy(profile = "work"), "devices"))
            assertNotNull(cache.exact(kept, "devices"))
            assertNotNull(disk.read(removedAccount, "screens"))
            assertNotNull(disk.read(keptAccount, "screens"))

            cache.clear(removal) { account -> disk.transactional { delete(account, "screens") } }

            assertNull(cache.exact(removed, "devices"))
            assertNull(cache.exact(removed.copy(profile = "work"), "devices"))
            assertNull(disk.read(removedAccount, "screens"))
            assertNotNull(cache.exact(kept, "devices"))
            assertNotNull(disk.read(keptAccount, "screens"))
        } finally {
            jobs.cancel()
        }
    }
}
