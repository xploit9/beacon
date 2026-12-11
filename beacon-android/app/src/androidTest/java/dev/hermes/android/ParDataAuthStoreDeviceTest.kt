package dev.hermes.android

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.data.AppCipher
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.AuthStore
import dev.hermes.android.data.NativeBearerRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Row 9: a plugin request reads one decrypted sign-in per credential version, and a sign-out clears it at once. */
class ParDataAuthStoreDeviceTest {
    @Test fun incidentAdmissionDecryptsOncePerVersionAndSignOutClearsIt() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val name = "par-data-auth-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) { override fun getSharedPreferences(ignored: String, mode: Int) = app.getSharedPreferences(name, mode) }
        val cipher = AppCipher()
        val store = AuthStore(context, cipher)
        val origin = "https://admission.example"
        val auth = AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("fixture-access", "fixture-refresh", 4_000_000_000L, origin, "owner", "default", "basic"))
        try {
            store.write(auth)
            val scope = auth.scope()
            cipher.decryptions.set(0)
            val first = requireNotNull(store.incidentAdmission(scope))
            val second = requireNotNull(store.incidentAdmission(scope))
            assertEquals("two plugin admissions share one decrypted record", first, second)
            assertEquals("the second admission does not decrypt the record again", 1, cipher.decryptions.get())

            store.write(auth)
            cipher.decryptions.set(0)
            val next = requireNotNull(store.incidentAdmission(scope))
            assertNotEquals("a fresh sign-in names a new admission", first, next)
            assertEquals("the new credential version is decrypted once", 1, cipher.decryptions.get())

            store.clear(origin)
            cipher.decryptions.set(0)
            assertNull(store.incidentAdmission(scope))
            assertEquals("a sign-out leaves nothing to decrypt", 0, cipher.decryptions.get())
        } finally {
            assertTrue(app.deleteSharedPreferences(name))
        }
    }
}
