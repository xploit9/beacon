package dev.hermes.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VoiceKeyStoreTest {
    private val storage = linkedMapOf<String, String>()
    private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    private val store = VoiceKeyStore(storage, ::encrypt, ::decrypt)

    @Test fun aMissingProviderKeyDoesNotProduceCallCredentials() {
        assertNull(store.session("default"))
        assertFalse(store.hasKey("gemini"))
    }

    @Test fun providerKeysRoundTripAsAuthenticatedCiphertextAndExposeOnlyLastFour() {
        val secret = "fixture-provider-key-6403"
        store.saveKey("openai", secret)
        assertEquals(secret, store.key("openai"))
        assertEquals(8, store.maskedKey("openai")?.length)
        assertTrue(checkNotNull(store.maskedKey("openai")).endsWith("6403"))
        assertTrue(storage.values.all { !it.contains(secret) })
        assertFalse(store.toString().contains(secret))
        assertFalse(checkNotNull(store.session("default", "openai")).toString().contains(secret))
    }

    @Test fun keysAreProviderBoundReplaceableAndRemovable() {
        store.saveKey("gemini", "fixture-google-key")
        assertTrue(store.hasKey("gemini"))
        val original = storage.getValue("key.gemini")
        storage["key.grok"] = original
        assertNull(store.key("grok"))
        assertFalse(store.hasKey("grok"))
        store.saveKey("gemini", "fixture-google-key-new")
        assertEquals("fixture-google-key-new", store.key("gemini"))
        store.removeKey("gemini")
        assertNull(store.key("gemini"))
        assertFalse(store.hasKey("gemini"))
        assertFalse(storage.containsKey("key.gemini"))
    }

    @Test fun everyProvidersKeyStaysEncryptedAndSavedWhileSwitchingProviders() {
        store.saveKey("grok", "fixture-grok-key-1111")
        store.saveKey("gemini", "fixture-gemini-key-2222")
        store.saveKey("openai", "fixture-openai-key-3333")
        listOf("gemini", "openai", "grok", "gemini").forEach { store.setSelection("default", store.settings("default", it)) }
        val reopened = VoiceKeyStore(storage, ::encrypt, ::decrypt)
        assertEquals("fixture-grok-key-1111", reopened.key("grok"))
        assertEquals("fixture-gemini-key-2222", reopened.key("gemini"))
        assertEquals("fixture-openai-key-3333", reopened.key("openai"))
        // Only ciphertext is stored, and each key is bound to its own provider.
        assertTrue(storage.values.none { it.contains("fixture-") })
        storage["key.grok"] = storage.getValue("key.gemini")
        assertNull(reopened.key("grok"))
    }

    @Test fun localProviderModelVoiceAndPersonalitySurviveAStoreReopen() {
        store.setSelection("default", VoicePreferences("openai", "gpt-realtime-2.1", "marin", "warm"))
        val reopened = VoiceKeyStore(storage, ::encrypt, ::decrypt)
        assertEquals(VoicePreferences("openai", "gpt-realtime-2.1", "marin", "warm"), reopened.settings("default"))
    }

    @Test fun aProfileSpeaksWithItsOwnPickAndOneWithoutWithThePhones() {
        // The pick of an app from before the profiles had their own.
        storage += mapOf("provider" to "gemini", "voice.gemini" to "Kore", "personality.gemini" to "warm")
        val phones = store.settings("default")
        assertEquals("Kore", phones.voice)
        store.setSelection("work", VoicePreferences("grok", voice = "ara"))
        assertEquals("ara", store.settings("work").voice)
        assertEquals(phones, store.settings("default"))
        assertEquals("a provider it never picked", phones, store.settings("work", "gemini"))
        store.moveProfile("work", "office")
        assertEquals("ara", store.settings("office").voice)
        assertEquals(phones, store.settings("work"))
        store.setSelection("work", VoicePreferences("grok", voice = "rex"))
        store.moveProfile("work", "office", late = true)
        assertEquals("what was picked under the new name stays", "ara", store.settings("office").voice)
        store.moveProfile("office", null)
        assertEquals(phones, store.settings("office"))
        store.setSelection("office", VoicePreferences("grok", voice = "ara"))
        store.moveProfile("bare", "office")
        assertEquals("a renamed profile without a pick takes none from an earlier one of that name", phones, store.settings("office"))
    }

    @Test fun theFirstPickOnAPhoneIsAlsoItsOtherProfiles() {
        store.setSelection("default", VoicePreferences("grok", voice = "ara"))
        store.setSelection("default", VoicePreferences("grok", voice = "rex"))
        assertEquals(VoicePreferences("grok", voice = "ara"), store.settings("work"))
    }

    @Test fun aFirstPickLeavesTheProfilesThatAlreadyCallOnGemini() {
        val grok = VoicePreferences("grok", voice = "ara")
        val untouched = VoicePreferences(voicePicked = false)
        store.saveKey("gemini", "fixture-key")
        store.setSelection("work", grok)
        assertEquals("a key on the phone", untouched, store.settings("default"))
        storage.clear()
        store.rememberHermesKeySources("default", JSONObject("""{"providers":[{"id":"gemini","key_source":"hermes"}]}"""))
        store.setSelection("work", grok)
        assertEquals("a key on Hermes", untouched, store.settings("default"))
        assertEquals(grok, store.settings("work"))
    }

    @Test fun hermesKeyStateIsRememberedPerProfileAndProvider() {
        assertNull(store.hermesKeyState("work", "gemini"))
        store.rememberHermesKeySources("work", JSONObject().put("providers", JSONArray()
            .put(JSONObject().put("id", "gemini").put("key_source", "hermes"))
            .put(JSONObject().put("id", "grok").put("key_source", "phone"))))
        assertEquals(true, store.hermesKeyState("work", "gemini"))
        assertEquals(false, store.hermesKeyState("work", "grok"))
        assertNull("another profile has no cached answer", store.hermesKeyState("personal", "gemini"))
        assertTrue(store.hermesKey("work", "gemini"))
        assertFalse(store.hermesKey("personal", "gemini"))
    }

    @Test fun aKeyAddedOnHermesCountsAtTheNextPressAlthoughTheLastAnswerWasNo() = runBlocking {
        store.rememberHermesKeySources("default", sources("phone"))
        assertEquals("the remembered answer is no", false, store.hermesKeyState("default", "gemini"))
        val asked = AtomicInteger()
        hermes("late-key", asked) { answer(it, "hermes") }.use { client ->
            assertTrue("Hermes holds a key now, so the call may start", store.callKeyAvailable("gemini", "default", client))
            assertTrue(store.callKeyAvailable("gemini", "default", client))
        }
        assertEquals("a remembered yes asks nothing", 1, asked.get())
        assertEquals(true, store.hermesKeyState("default", "gemini"))
    }

    @Test fun aRememberedNoStaysNoWhileHermesHasNoKey() = runBlocking {
        store.rememberHermesKeySources("default", sources("phone"))
        val asked = AtomicInteger()
        hermes("no-key", asked) { answer(it, "phone") }.use { client ->
            assertFalse(store.callKeyAvailable("gemini", "default", client))
        }
        assertEquals(1, asked.get())
        assertEquals(false, store.hermesKeyState("default", "gemini"))
    }

    @Test fun aHermesThatStaysSilentLetsTheCallStart() = runBlocking {
        store.rememberHermesKeySources("default", sources("phone"))
        val asked = AtomicInteger()
        hermes("silent", asked) { chain ->
            while (!chain.call().isCanceled()) Thread.sleep(5)
            throw IOException("Canceled")
        }.use { client -> assertTrue("the call may start and says itself that Hermes is silent", store.callKeyAvailable("gemini", "default", client)) }
        assertEquals("Hermes was asked", 1, asked.get())
        assertEquals("silence is not remembered as an answer", false, store.hermesKeyState("default", "gemini"))
    }

    @Test fun aSwitchRequiresAKnownKeyAndChecksHermesAgainWhenNoPhoneKeyExists() = runBlocking {
        val asked = AtomicInteger()
        store.rememberHermesKeySources("default", sources("hermes"))
        hermes("switch-key-removed", asked) { answer(it, "phone") }.use { client ->
            assertEquals(VoiceKeyAvailability.Missing, store.callKeyAvailability("gemini", "default", client))
        }
        hermes("switch-key-on-hermes", asked) { answer(it, "hermes") }.use { client ->
            assertEquals(VoiceKeyAvailability.Available, store.callKeyAvailability("gemini", "default", client))
        }
        hermes("switch-key-unreachable", asked) { throw IOException("Unreachable") }.use { client ->
            assertEquals(VoiceKeyAvailability.Unanswered, store.callKeyAvailability("gemini", "default", client))
            assertEquals(VoiceKeyAvailability.Unanswered, store.callKeyAvailability("gemini", "default", client))
            store.saveKey("gemini", "fixture-phone-key")
            assertEquals(VoiceKeyAvailability.Available, store.callKeyAvailability("gemini", "default", client))
        }
        assertEquals(3, asked.get())
    }

    @Test fun silenceCountsForTheWholePressOfOneSignInOnly() = runBlocking {
        store.rememberHermesKeySources("default", sources("phone"))
        val asked = AtomicInteger()
        var now = 0L
        val unreachable = { _: Interceptor.Chain -> throw IOException("Unreachable") }
        suspend fun mayStart(client: BeaconClient) = store.callKeyAvailable("gemini", "default", client) { now }
        hermes("away", asked, unreachable).use { client -> hermes("away-too", asked, unreachable).use { other ->
            assertTrue(mayStart(client))
            now = 9_999
            assertTrue(mayStart(client))
            assertEquals("the next checks of the same press ask nothing", 1, asked.get())
            assertTrue(mayStart(other))
            assertEquals("another sign-in is asked for itself", 2, asked.get())
            now = 19_999
            assertTrue(mayStart(other))
            assertEquals("a later press asks again", 3, asked.get())
            store.rememberHermesKeySources("default", sources("phone"))
            assertTrue(mayStart(other))
            assertEquals("an answer ends the silence", 4, asked.get())
        } }
    }

    private fun sources(gemini: String) = JSONObject().put("providers", JSONArray().put(JSONObject().put("id", "gemini").put("key_source", gemini)))

    private fun answer(chain: Interceptor.Chain, gemini: String): Response =
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
            .body(sources(gemini).toString().toResponseBody("application/json".toMediaType())).build()

    /** A Hermes that meets the question about its keys with [wire] and counts it in [asked]; any other request, a reach probe say, finds nobody. */
    private fun hermes(owner: String, asked: AtomicInteger, wire: (Interceptor.Chain) -> Response) =
        BeaconClient(AuthContext("https://native.example", emptyList(), owner, "default", backend = "hermes-dashboard"), null, persistContext = false) {
            it.addInterceptor { chain ->
                if (chain.request().url.encodedPath != VOICE_SETTINGS_PATH) throw IOException("Unreachable")
                asked.incrementAndGet()
                wire(chain)
            }
        }

    private inline fun BeaconClient.use(block: (BeaconClient) -> Unit) = try { block(this) } finally { closeNative() }

    private fun encrypt(plain: ByteArray, binding: String): ByteArray {
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(binding.toByteArray(Charsets.UTF_8))
        return iv + cipher.doFinal(plain)
    }

    private fun decrypt(encrypted: ByteArray, binding: String): ByteArray {
        require(encrypted.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOfRange(0, 12)))
        cipher.updateAAD(binding.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(encrypted.copyOfRange(12, encrypted.size))
    }
}
