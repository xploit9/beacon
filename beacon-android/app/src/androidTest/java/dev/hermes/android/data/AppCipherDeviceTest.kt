package dev.hermes.android.data

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Anchors the chunked AppCipher to the bytes the one-shot path wrote: the same key alias and transformation, the same
 * IV || ciphertext || tag record, both directions, the same refusals, and the heap each direction needs.
 */
@RunWith(AndroidJUnit4::class)
class AppCipherDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val chunked = AppCipher()

    /** The ciphertext the build before the chunked seal wrote: one doFinal over the whole value. */
    private fun oneShotSeal(value: ByteArray, binding: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(binding.toByteArray()) }
        assertEquals(APP_CIPHER_IV_BYTES, cipher.iv.size)
        return cipher.iv + cipher.doFinal(value)
    }

    private fun oneShotOpen(sealed: ByteArray, binding: String): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed.copyOfRange(0, APP_CIPHER_IV_BYTES)))
            updateAAD(binding.toByteArray())
        }.doFinal(sealed.copyOfRange(APP_CIPHER_IV_BYTES, sealed.size))

    private fun key(): SecretKey = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("hermes-private-v1", null) as SecretKey

    private fun values(size: Int) = ByteArray(size) { index -> (index * 31 + 7).toByte() }

    @Test fun theChunkedCipherAndTheOneShotCipherOpenEachOthersRecords() {
        // Warm the key alias the same way the app does before the one-shot helper reads it.
        chunked.encrypt(ByteArray(0), "warm")
        val chunk = 1 shl 20
        for (size in listOf(0, 1, chunk - 1, chunk, chunk + 1, 3 * chunk + 17, 16 * chunk)) {
            val plain = values(size)
            val binding = "compat:$size"
            val newSealed = chunked.encrypt(plain, binding)
            assertEquals("record layout at $size", APP_CIPHER_IV_BYTES + size + 16, newSealed.size)
            assertArrayEquals("new output opens with the one-shot path at $size", plain, oneShotOpen(newSealed, binding))
            val oldSealed = oneShotSeal(plain, binding)
            assertArrayEquals("one-shot output opens with the chunked path at $size", plain, chunked.decrypt(oldSealed, binding))
        }
    }

    @Test fun aTamperedTruncatedOrForeignRecordNeverOpens() {
        chunked.encrypt(ByteArray(0), "warm")
        val plain = values(4096)
        val binding = "tamper"
        val sealed = chunked.encrypt(plain, binding)
        assertArrayEquals(plain, chunked.decrypt(sealed, binding))
        val tampered = sealed.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        assertTrue("a changed byte must not open", runCatching { chunked.decrypt(tampered, binding) }.isFailure)
        val truncated = sealed.copyOf(sealed.size - 3)
        assertTrue("a truncated tag must not open", runCatching { chunked.decrypt(truncated, binding) }.isFailure)
        assertTrue("another binding must not open it", runCatching { chunked.decrypt(sealed, "other") }.isFailure)
    }

    /** A damaged saved row is a miss, and the row stays for a build that can read it (protected rows are never retired). */
    @Test fun aDamagedSavedCopyIsAMissAndStaysOnDisk() {
        val cache = ProjectionCache(context, chunked)
        val scope = Scope("https://cipher-fixture.invalid", "owner", "default")
        chunked.encrypt(ByteArray(0), "warm")
        val id = scope.key + ":" + "cipher-probe".digest()
        val db = androidx.room.Room.databaseBuilder(context, ProjectionDb::class.java, "hermes-projections.db").build()
        try {
            kotlinx.coroutines.runBlocking { cache.write(scope, "cipher-probe", "saved words", true) }
            assertEquals("saved words", kotlinx.coroutines.runBlocking { cache.read(scope, "cipher-probe") })
            val damagedHex = kotlinx.coroutines.runBlocking {
                val rows = db.rows()
                val row = rows.get(id)
                assertNotNull("the row was written", row)
                val sealed = readProjectionBlob(row!!) { start, count -> rows.encryptedChunk(id, start, count) }
                sealed.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }.joinToString("") { byte -> "%02x".format(byte) }
            }
            db.openHelper.writableDatabase.execSQL("UPDATE projections SET encrypted = X'$damagedHex' WHERE `key` = ?", arrayOf<Any?>(id))
            assertNull("a damaged row is a miss", kotlinx.coroutines.runBlocking { cache.read(scope, "cipher-probe") })
            val stillThere = kotlinx.coroutines.runBlocking { db.rows().get(id) }
            assertNotNull("the protected row is kept for a build that can read it", stillThere)
        } finally {
            db.close()
            kotlinx.coroutines.runBlocking { cache.delete(scope, "cipher-probe") }
        }
    }

    /** The heap each direction adds over its own output: what one 16 MiB draft costs beyond the bytes it returns. */
    @Test fun theSixteenMiBDraftHeapForBothPaths() {
        chunked.encrypt(ByteArray(0), "warm")
        val size = 16 shl 20
        val plain = values(size)
        val binding = "peak"

        fun usedMb(): Int = ((Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1_048_576).toInt()
        fun measure(block: () -> Any?): Int {
            System.gc(); System.gc(); Thread.sleep(120)
            val before = usedMb()
            block()
            return usedMb() - before
        }

        val sealOld = measure { oneShotSeal(plain, binding) }
        System.gc(); Thread.sleep(120)
        val sealNew = measure { chunked.encrypt(plain, binding) }
        val oldSealed = oneShotSeal(plain, binding)
        val openOld = measure { oneShotOpen(oldSealed, binding) }
        System.gc(); Thread.sleep(120)
        val newSealed = chunked.encrypt(plain, binding)
        val openNew = measure { chunked.decrypt(newSealed, binding) }
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("cipher_peak", "size=${size}B seal_old=${sealOld}MB seal_new=${sealNew}MB open_old=${openOld}MB open_new=${openNew}MB")
        })
        assertTrue("the chunked seal is not heavier than the one-shot seal", sealNew <= sealOld)
        // Android's GCM decrypt holds the whole ciphertext until doFinal, so chunking cannot lower the open peak (measured on 5578: old 80-128 MB, chunked 81-87 MB).
    }
}
