package dev.hermes.android.voice

import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.data.defaultVoiceModel
import dev.hermes.android.data.defaultVoiceName
import dev.hermes.android.data.voiceKeyFromHermes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 121: a Hermes-minted voice token is used only when the phone has no key; a saved phone key always wins. */
class VoiceTokenFallbackTest {
    private fun phone(provider: String) = VoiceSessionCredentials(
        provider, "fixture-phone-key", defaultVoiceModel(provider), defaultVoiceName(provider), "balanced", 7,
    )

    private fun keyless(provider: String) = VoiceSessionCredentials(
        provider, "", defaultVoiceModel(provider), defaultVoiceName(provider), "balanced", 0,
    )

    private fun grant(token: String? = "fixture-ephemeral-token") = JSONObject().apply {
        token?.let { put("voice_token", it) }
    }

    private fun expiring(expiresAt: Long) = grant().put("voice_token_expires_at", expiresAt)

    @Test fun keySourceReportUsesHermesOnlyWhenThatProviderSaysSo() {
        val settings = JSONObject().put("providers", JSONArray()
            .put(JSONObject().put("id", "gemini").put("key_source", "hermes"))
            .put(JSONObject().put("id", "grok").put("key_source", "phone")))
        assertTrue(voiceKeyFromHermes(settings, "gemini"))
        assertFalse(voiceKeyFromHermes(settings, "grok"))
        assertFalse(voiceKeyFromHermes(settings, "openai"))
        assertFalse(voiceKeyFromHermes(JSONObject(), "gemini"))
        assertFalse(voiceKeyFromHermes(null, "gemini"))
    }

    @Test fun savedPhoneKeyAlwaysWinsOverAGrantToken() {
        val now = System.currentTimeMillis() / 1000
        for (offer in listOf(grant(), expiring(now + 3600), expiring(now - 1))) {
            val granted = phone("gemini").withGrant(offer)
            assertNull(granted.ephemeralToken)
            val request = liveProviderRequest(granted).rawRequest()
            assertEquals("fixture-phone-key", request.header("x-goog-api-key"))
            assertNull(request.header("Authorization"))
        }
    }

    @Test fun keylessGeminiCallUsesTheGrantTokenUntilItExpires() {
        val now = System.currentTimeMillis() / 1000
        val fresh = keyless("gemini").withGrant(expiring(now + 3600))
        assertNotNull(fresh.ephemeralToken)
        val tokenRequest = liveProviderRequest(fresh).rawRequest()
        assertEquals("generativelanguage.googleapis.com", tokenRequest.url.host)
        assertTrue(tokenRequest.url.encodedPath.endsWith("BidiGenerateContent"))
        assertEquals("Token fixture-ephemeral-token", tokenRequest.header("Authorization"))
        assertNull(tokenRequest.header("x-goog-api-key"))

        val expired = keyless("gemini").withGrant(expiring(now - 1))
        assertNull("a token past its expiry is dropped before connecting", expired.ephemeralToken)
        assertFalse(expired.usable)
        assertNotNull("a phone minutes fast reads a fresh token as over, its Hermes does not",
            keyless("gemini").withGrant(expiring(now - 60), hermesNow = (now - 180) * 1000).ephemeralToken)
        assertNotNull("a provider's own expiry is not dead because the PC runs minutes fast",
            keyless("gemini").withGrant(expiring(now + 60), hermesNow = (now + 600) * 1000).ephemeralToken)
        for (absent in listOf(grant(null), grant(""), grant("bad token"), grant("control\u0007token"), JSONObject())) {
            val resolved = keyless("gemini").withGrant(absent)
            assertNull(resolved.ephemeralToken)
            assertFalse("no token and no key leaves nothing usable", resolved.usable)
        }
    }

    @Test fun keylessGrokUsesItsTokenAndOpenAiHasNoTokenPath() {
        val grok = keyless("grok").withGrant(grant())
        val grokRequest = liveProviderRequest(grok).rawRequest()
        assertEquals("Bearer fixture-ephemeral-token", grokRequest.header("Authorization"))
        assertEquals(defaultVoiceModel("grok"), grokRequest.url.queryParameter("model"))

        val openAi = phone("openai").withGrant(grant())
        val openAiRequest = liveProviderRequest(openAi).rawRequest()
        assertEquals("Bearer fixture-phone-key", openAiRequest.header("Authorization"))
        assertNull(openAiRequest.header("Sec-WebSocket-Protocol"))
    }

    @Test fun aPhoneWithNoKeyCanCallWithAGrantTokenAndKeepsNoLongLivedKey() {
        val storage = linkedMapOf<String, String>()
        val store = VoiceKeyStore(storage, { bytes, _ -> bytes }, { bytes, _ -> bytes })
        assertNull(store.session("default", "gemini"))
        val noKey = keyless("gemini")
        val granted = noKey.withGrant(grant())
        assertNotNull(granted.ephemeralToken)
        assertEquals("Token fixture-ephemeral-token", liveProviderRequest(granted).rawRequest().header("Authorization"))
        assertTrue(storage.isEmpty())
        assertNull(store.session("default", "gemini"))
        assertFalse(noKey.withGrant(JSONObject()).usable)
    }

    @Test fun grantTokenIsNeverPersistedOrExposedByCredentials() {
        val storage = linkedMapOf<String, String>()
        val store = VoiceKeyStore(storage, { bytes, _ -> bytes }, { bytes, _ -> bytes })
        store.saveKey("gemini", "fixture-phone-key")
        val before = LinkedHashMap(storage)
        val phoneSession = checkNotNull(store.session("default", "gemini"))
        val phoneGranted = phoneSession.withGrant(grant())

        assertNull(phoneGranted.ephemeralToken)
        assertEquals(before, storage)
        assertEquals("fixture-phone-key", store.key("gemini"))
        assertNull(store.session("default", "gemini")!!.ephemeralToken)
        assertFalse(phoneGranted.toString().contains("fixture-ephemeral-token"))
        assertFalse(phoneGranted.toString().contains("fixture-phone-key"))

        val keylessGranted = keyless("gemini").withGrant(grant())
        assertEquals(before, storage)
        assertFalse(keylessGranted.toString().contains("fixture-ephemeral-token"))
        assertTrue(storage.values.none { it.contains("fixture-ephemeral-token") })
    }
}

