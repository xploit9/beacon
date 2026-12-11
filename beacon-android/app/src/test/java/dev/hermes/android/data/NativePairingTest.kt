package dev.hermes.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePairingTest {
    @Test fun deviceIdsSeparateProvidersAndKeepProfilesInOneAccount() {
        val legacy = dev.hermes.android.core.Scope("https://native.example", "alice", "default")
        val basic = legacy.copy(nativeProvider = "basic")
        val oidc = legacy.copy(nativeProvider = "oidc")
        assertTrue(NativePairing.accountKey(basic) != NativePairing.accountKey(oidc))
        assertTrue(NativePairing.accountKey(basic) != NativePairing.accountKey(legacy))
        assertEquals(NativePairing.accountKey(basic), NativePairing.accountKey(basic.copy(profile = "work")))
    }

    @Test fun deviceIdSavedByTheEarlierVersionIsCopiedToTheProviderKeyOnce() {
        val scope = dev.hermes.android.core.Scope("https://native.example", "alice", "default", nativeProvider = "basic")
        val oldKey = NativePairing.accountKey(scope.copy(nativeProvider = ""))
        val newKey = NativePairing.accountKey(scope)
        val values = mutableMapOf(oldKey to "phone-1")
        val writes = mutableListOf<Pair<String, String>>()
        fun lookup(forScope: dev.hermes.android.core.Scope = scope) =
            NativePairing.storedDeviceId(forScope, values::get) { key, id -> values[key] = id; writes += key to id }

        assertEquals("phone-1", lookup())
        assertEquals(listOf(newKey to "phone-1"), writes)
        assertEquals("phone-1", lookup())
        assertEquals(1, writes.size)
        // An id already under the provider key wins; another account or a provider-less scope never inherits the old one.
        values[newKey] = "phone-2"
        assertEquals("phone-2", lookup())
        assertNull(lookup(scope.copy(owner = "bob")))
        assertNull(lookup(scope.copy(nativeProvider = "")))
        // A damaged id is never copied.
        values.clear(); values[oldKey] = "not a device id"
        assertNull(lookup())
        assertEquals(1, writes.size)
    }

    @Test fun theLinkRequestNamesThisPhoneAndSendsItsStoredIdOnlyOnceItHasOne() {
        val first = deviceLinkBody("Pixel 9", null)
        assertEquals("Pixel 9", first.getString("device_name"))
        assertFalse("the first link lets Hermes create the record", first.has("device_id"))
        val later = deviceLinkBody("Pixel 9", "phone-1")
        assertEquals("phone-1", later.getString("device_id"))
        assertEquals(setOf("device_name", "device_id"), later.keys().asSequence().toSet())
    }

    /** The pairing prefs as the app keeps them: a device id per account, and the removal flags beside it. */
    private class PairingPrefs {
        val values = mutableMapOf<String, Any>()
        val prefs = java.lang.reflect.Proxy.newProxyInstance(android.content.SharedPreferences::class.java.classLoader,
            arrayOf(android.content.SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args!![0] as String] ?: args[1]
                "getBoolean" -> values[args!![0] as String] ?: args[1]
                "edit" -> {
                    val writes = mutableMapOf<String, Any?>()
                    lateinit var editor: android.content.SharedPreferences.Editor
                    editor = java.lang.reflect.Proxy.newProxyInstance(android.content.SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(android.content.SharedPreferences.Editor::class.java)) { _, edit, inputs ->
                        when (edit.name) {
                            "putString", "putBoolean" -> { writes[inputs!![0] as String] = inputs[1]; editor }
                            "remove" -> { writes[inputs!![0] as String] = null; editor }
                            "commit" -> { writes.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }; true }
                            else -> error("Unexpected editor operation: ${edit.name}")
                        }
                    } as android.content.SharedPreferences.Editor
                    editor
                }
                else -> error("Unexpected preference operation: ${method.name}")
            }
        } as android.content.SharedPreferences
        val context: android.content.Context = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getSharedPreferences(ignored: String, mode: Int) = prefs
        }
    }

    private fun pairingStore() = NativePairing::class.java.getDeclaredField("store").apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun linkGenerations() =
        NativePairing::class.java.getDeclaredField("linkGenerations").apply { isAccessible = true }
            .get(NativePairing) as MutableMap<String, Any>

    /**
     * R7A review finding 4: a link captured before a device removal names the device that removal took away, so the
     * account's later re-link must not read as "this link was relinked" — relinked() is what keeps work begun before a
     * removal on its feet, and that work belongs to a device Hermes no longer knows.
     */
    @Test fun aLinkCapturedBeforeADeviceRemovalIsNotRelinked() {
        val scope = dev.hermes.android.core.Scope("https://native.example", "alice", "default", nativeProvider = "basic")
        val prefs = PairingPrefs()
        val key = NativePairing.unlinkedKey(scope)
        val store = pairingStore()
        val previousStore = store.get(NativePairing)
        val generations = linkGenerations()
        val previousGeneration = generations[key]
        try {
            prefs.values[NativePairing.accountKey(scope)] = "phone-1"
            store.set(NativePairing, prefs.prefs)
            val captured = NativePairing.capture(scope)
            assertEquals("phone-1", captured.deviceId)

            NativePairing.clearDeviceId(prefs.context, scope)
            assertTrue("the removal marks the account unlinked", prefs.values[key] == true)
            assertFalse("a removal retires the link it removed", captured.relinked())

            // The owner linked the phone again on the PC: Hermes gives this account's phone a new record.
            prefs.values.remove(key)
            prefs.values[NativePairing.accountKey(scope)] = "phone-2"
            generations[key] = Any()
            assertFalse("a link captured before the removal is not relinked by the link after it", captured.relinked())

            // What relinked() is for: the first link the phone makes for the sign-in already on the wire.
            prefs.values.remove(NativePairing.accountKey(scope))
            generations.remove(key)
            val first = NativePairing.capture(scope)
            assertNull(first.deviceId)
            prefs.values[NativePairing.accountKey(scope)] = "phone-3"
            generations[key] = Any()
            assertTrue("the first link the phone makes for this sign-in keeps its turn-on", first.relinked())
        } finally {
            store.set(NativePairing, previousStore)
            if (previousGeneration == null) generations.remove(key) else generations[key] = previousGeneration
        }
    }
}
