package dev.hermes.android.updates

import java.security.PublicKey
import java.security.Signature
import java.util.Base64

/**
 * 279: the release metadata's own signature. [ReleaseSigner] pins Beacon's release certificate and every build type verifies
 * `Beacon-<version>.json.sig` against it. The metadata names the plugin commit, so the phone installs only a commit Beacon's
 * release key named.
 *
 * The signature is a detached `<metadata>.sig` asset over the exact bytes of `Beacon-<version>.json`: no canonical form to
 * disagree about. Beacon's release key is RSA, so the format is SHA-256 with RSA.
 */
internal object ReleaseSignature {

    /** Beacon's release key is RSA; any other key type has no format the app verifies, so nothing it signed verifies. */
    private const val ALGORITHM = "SHA256withRSA"

    /** True only for a signature [key] itself made over exactly [payload]; a missing key never verifies anything. */
    fun verify(payload: ByteArray, signature: ByteArray, key: PublicKey?): Boolean {
        if (key == null || signature.isEmpty() || signature.size > MAX_SIGNATURE_BYTES) return false
        return runCatching {
            Signature.getInstance(ALGORITHM).run {
                initVerify(key)
                update(payload)
                verify(signature)
            }
        }.getOrDefault(false)
    }

    const val MAX_SIGNATURE_BYTES = 8 * 1024
}

/**
 * The trust anchor for release metadata: Beacon's pinned stable release certificate. Every build type uses this public key, so
 * debug and owner-key builds can install the same signed public release as a stable build without weakening the signature check.
 * When the pinned certificate cannot be parsed, nothing verifies and nothing is installed.
 */
internal object ReleaseSigner {
    /** Test key for release fixtures; null uses the pinned stable key. */
    @Volatile
    internal var key: PublicKey? = null

    /** Public X.509 DER of the stable release certificate, Base64. SHA-256: 034a424397622cb8cf9784ef19a3855930cb637abd844a0dfbf4f5a84b3b94ac. */
    internal const val STABLE_CERTIFICATE_DER_BASE64 =
        "MIIE+DCCAuCgAwIBAgIJAJ/lAt5OFS1zMA0GCSqGSIb3DQEBDAUAMCkxDzANBgNVBAoTBkN5cGhlcjEWMBQGA1UEAxMNQ3lwaGVyIFN0YWJsZTAgFw" +
        "0yNjEwMjAwNTU2MzVaGA8yMTI2MDkyNjA1NTYzNVowKTEPMA0GA1UEChMGQ3lwaGVyMRYwFAYDVQQDEw1DeXBoZXIgU3RhYmxlMIICIjANBgkqhkiG" +
        "9w0BAQEFAAOCAg8AMIICCgKCAgEAwEMnnU4Gho/yeq65Z40KJLpH7LMuvTwwJ41nU71n/45SKQwTA3XKUzWF7juMywM32v4Ci3p/rqoPs1fNPHGFC2" +
        "ajwZA/4yX3HM4RftGJdaOUVoGWWddUtQX9Dlofkm1gHnw65+/ZNeYLcx+QZFMbR+1wib8tQfsh4q0kedeFn3DWw679SbfQMVn6HaWKNk5bi64vy23y" +
        "AkQNGHPcV2DVRzSjjrPhxZN+wfKRka+8HaIRMPoICn9MrOLwgtyeNzZjk4vggwHLArxzcx9qd7ZzK/VG1p7/IIxSLQID1rNZD8lvDthE3PJjWsBNck" +
        "54NoDaSa47uUv7ftdEleRs6X8asu08uw5mx0SMB3f+jHfmqi4dQjmTOPPT2h3GCSfPMJMochNsGHDX3GaVS76aB34q6NID1NZ2U7pygJq0F39h0cvn" +
        "Jai8FM+dNx69jNWtUhV2E06EXA6fJ2JeR5m52FstJQ7dQzeFp0aLonUPj0z3rK40hXAc4o9i64SCkloWImBqNftFGm5bdHxVXAIWiPrfSMwcfbCpr2" +
        "L/c9jcTcy88XuyoWA2a/XlDPWMSXVPFL9/qeg7GdcusL7gIu3YIG2rOEU7oZFay5GzUK3e3t3OsTs4aqoruhLM4gO0B0h5Llj7bCsaCxeMbp6lS/th" +
        "T4f/NKO0LkYNLtzU4sw8Lei5xpsCAwEAAaMhMB8wHQYDVR0OBBYEFFLLDBGyAHecMy2vqbOPZUa0OQEgMA0GCSqGSIb3DQEBDAUAA4ICAQAmsokWa/" +
        "rtXE8uD3LeRnma61/UKqI9RqflbPULdk+v5kB0Vf6S6JSg0uCwBiYwX03P8qm2hXOLMuvISWEgasddVxUVMJmht9mBAcsXsC8GHA0WhhUjXuptRsIm" +
        "JQIiTdrvVV93Cj8d+/msRDP6T8cXtZqgamOqyL/xyWhuBTymINJrQccIN1fVOM1ySeklaAv9m6oLnNBHFZwnEoIbokiMbhpOxt75NjlWMyfIehWPTZ" +
        "h9YNQNCFfYj44nSIqz7ILSjCdQ6SITM2JvRBV1dAmHd/1cQHVj/jC++BDUv0wmo4axjOy+qmzJGic+lcSCDdbJubbXNRuCYExXZUwxSDHnGDS20o+r" +
        "58AMk2nmLWSaKfBBTbXWs5G+X2+4/P0y05bU0VRy6VUzvnIr365eBwwfYcUXe1LW+PzMnt7H726sOzLnEOIKq/2XKbMZPpnEnYs6CmVDtkXhHqatMT" +
        "vbFYvRiKfmzd6GIiwrqEhUBmrQT+/tmZxvE+1rdheuitFK/6ybh1Za2PTtfI1KQYYG8e52KsEbTUQkUN/KOcmFBBQfCsILS5D55k8NnZJSM0prTapS" +
        "b1EDVuXEHMhE05Tf4ASCYqr+jC03U0u0f//CTX4k/DwpjWsYmLQwLW/h7OKlbG0MtdXr+Jh0ZD8TP+KzKZ40FzE8fF5HFehafM35uQyNqg=="

    private val pinnedKey: PublicKey? by lazy {
        runCatching {
            val certificate = java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(Base64.getDecoder().decode(STABLE_CERTIFICATE_DER_BASE64).inputStream())
            (certificate as java.security.cert.X509Certificate).publicKey
        }.getOrNull()
    }

    /** The pinned stable key, or the test override while a fixture runs. */
    fun releaseKey(): PublicKey? = key ?: pinnedKey
}
