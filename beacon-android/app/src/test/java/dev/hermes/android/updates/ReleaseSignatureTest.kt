package dev.hermes.android.updates

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyPair
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/**
 * 279: the release metadata is signed by Beacon's pinned stable release key, and the phone installs a plugin commit only when that key
 * names it. The format is a detached signature over the metadata's exact bytes, with the algorithm taken from the key's own type.
 * Every refusal here is fail-closed: no key, no signature, another key's signature, or bytes that changed after signing all refuse.
 */
class ReleaseSignatureTest {
    private val metadata = """{"artifact_filename":"Beacon-1.2.11.apk","plugin_commit":"0123456789abcdef0123456789abcdef01234567"}""".toByteArray()
    private val stableFingerprint = "034a424397622cb8cf9784ef19a3855930cb637abd844a0dfbf4f5a84b3b94ac"

    @Before fun clearOverride() { ReleaseSigner.key = null }
    @After fun clearOverrideAfter() { ReleaseSigner.key = null }

    private fun keyPair(): KeyPair = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun sign(keys: KeyPair, payload: ByteArray): ByteArray =
        Signature.getInstance("SHA256withRSA").run { initSign(keys.private); update(payload); sign() }

    @Test fun anRsaKeySignsAndVerifiesTheMetadataWithSha256withRsa() {
        val keys = keyPair()
        val signature = sign(keys, metadata)
        assertTrue(ReleaseSignature.verify(metadata, signature, keys.public))
    }

    @Test fun anotherKeysSignatureIsRefused() {
        val mine = keyPair()
        val stranger = keyPair()
        val signature = sign(stranger, metadata)
        // The bytes are a real signature, just not over this release by Beacon's release key.
        assertTrue(ReleaseSignature.verify(metadata, signature, stranger.public))
        assertFalse(ReleaseSignature.verify(metadata, signature, mine.public))
    }

    @Test fun bytesThatChangedAfterSigningAreRefused() {
        val keys = keyPair()
        val signature = sign(keys, metadata)
        val changed = metadata.decodeToString().replace("0123456789abcdef0123456789abcdef01234567", "fedcba9876543210fedcba9876543210fedcba98").toByteArray()
        assertFalse(ReleaseSignature.verify(changed, signature, keys.public))
        assertFalse(ReleaseSignature.verify(metadata + 0x0a, signature, keys.public))
    }

    @Test fun noKeyNoSignatureAndOversizedSignaturesNeverVerify() {
        val keys = keyPair()
        val signature = sign(keys, metadata)
        assertFalse("a phone that cannot read Beacon's release key verifies nothing", ReleaseSignature.verify(metadata, signature, null))
        assertFalse(ReleaseSignature.verify(metadata, ByteArray(0), keys.public))
        assertFalse(ReleaseSignature.verify(metadata, ByteArray(ReleaseSignature.MAX_SIGNATURE_BYTES + 1), keys.public))
        assertFalse("a truncated signature is not a signature", ReleaseSignature.verify(metadata, signature.copyOf(signature.size - 8), keys.public))
    }

    @Test fun thePinnedStableCertificateParsesAndMatchesItsFingerprint() {
        val der = Base64.getDecoder().decode(ReleaseSigner.STABLE_CERTIFICATE_DER_BASE64)
        assertEquals(1276, der.size)
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
        assertEquals(stableFingerprint, fingerprint)
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        assertArrayEquals(certificate.publicKey.encoded, requireNotNull(ReleaseSigner.releaseKey()).encoded)
    }

    @Test fun withoutAnOverrideADifferentKeyIsRefused() {
        val stranger = keyPair()
        val signature = sign(stranger, metadata)
        assertTrue(ReleaseSignature.verify(metadata, signature, stranger.public))
        assertFalse(ReleaseSignature.verify(metadata, signature, ReleaseSigner.releaseKey()))
        ReleaseSigner.key = stranger.public
        assertTrue(ReleaseSignature.verify(metadata, signature, ReleaseSigner.releaseKey()))
    }
}
