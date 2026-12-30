package dev.hermes.android.voice

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 122: a voice preview uses each provider's documented speech request and local audio decoding, never a live provider. */
class VoicePreviewTest {
    private fun body(request: okhttp3.Request): JSONObject {
        val buffer = Buffer(); request.body!!.writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    @Test fun geminiPreviewUsesTheDocumentedTtsGenerateContentRequest() {
        val request = VoicePreview.request("gemini", "fixture-gemini-key", "Puck")
        assertEquals("generativelanguage.googleapis.com", request.url.host)
        assertEquals("/v1beta/models/gemini-3.8-flash-lite-tts:generateContent", request.url.encodedPath)
        assertEquals("fixture-gemini-key", request.header("x-goog-api-key"))
        assertNull(request.header("Authorization"))
        val value = body(request)
        assertEquals("AUDIO", value.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))
        assertEquals("AUDIO_L16", value.getJSONObject("generationConfig").getJSONObject("responseFormat").getJSONObject("audio").getString("mimeType"))
        assertEquals(24000, value.getJSONObject("generationConfig").getJSONObject("responseFormat").getJSONObject("audio").getInt("sampleRate"))
        assertEquals("Puck", value.getJSONObject("generationConfig").getJSONObject("speechConfig").getJSONObject("voiceConfig").getString("voice"))
        val part = value.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
        assertEquals("user", value.getJSONArray("contents").getJSONObject(0).getString("role"))
        assertEquals(VoicePreview.TEXT, part.getString("text"))
        assertEquals("natural", part.getJSONObject("speech_metadata").getString("style"))
        val arabic = body(VoicePreview.request("gemini", "fixture-gemini-key", "Puck", "ar", "مرحبًا"))
        assertEquals("مرحبًا", arabic.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
    }

    @Test fun grokPreviewUsesTheDocumentedTtsEndpoint() {
        val request = VoicePreview.request("grok", "fixture-xai-key", "ara")
        assertEquals("https://api.grok.com/v1/tts", request.url.toString())
        assertEquals("Bearer fixture-xai-key", request.header("Authorization"))
        val value = body(request)
        assertEquals("ara", value.getString("voice_id"))
        assertEquals("en", value.getString("language"))
        assertEquals(VoicePreview.TEXT, value.getString("text"))

        val arabic = VoicePreview.request("grok", "fixture-xai-key", "ara", "ar", "مرحبًا")
        assertEquals("ar", body(arabic).getString("language"))
        assertEquals("مرحبًا", body(arabic).getString("text"))
        val unsafe = VoicePreview.request("grok", "fixture-xai-key", "ara", "en;drop")
        assertEquals("en", body(unsafe).getString("language"))
    }

    @Test fun openAiPreviewIsHiddenUntilASupportedRealtimePreviewLands() {
        // OpenAI retired its speech model on 6 January 2027: its preview stays hidden until a Realtime replacement lands.
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.request("openai", "fixture-openai-key", "coral") }
    }

    @Test fun geminiPcmBecomesAPlayableMono24kMonoWavAndRawProviderAudioStaysMp3() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val encoded = java.util.Base64.getEncoder().encodeToString(pcm)
        val decoded = VoicePreview.decode("gemini", SpeechHttpFixture.pcm(encoded).toString().toByteArray())
        assertEquals("wav", decoded.extension)
        assertEquals("RIFF", String(decoded.bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(decoded.bytes, 8, 4, Charsets.US_ASCII))
        val header = java.nio.ByteBuffer.wrap(decoded.bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, header.getShort(22).toInt()) // mono
        assertEquals(24000, header.getInt(24)) // 24 kHz sample rate
        assertEquals(16, header.getShort(34).toInt()) // 16-bit samples
        assertArrayEquals(pcm, decoded.bytes.copyOfRange(44, decoded.bytes.size))

        val mp3 = byteArrayOf(0x49, 0x44, 0x33, 4, 0, 0)
        val raw = VoicePreview.decode("grok", mp3)
        assertEquals("mp3", raw.extension)
        assertArrayEquals(mp3, raw.bytes)
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.decode("openai", mp3) }
        val mpeg = JSONObject().put("candidates", JSONArray().put(JSONObject().put("content", JSONObject().put("parts", JSONArray()
            .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "audio/mpeg").put("data", encoded)))))))
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.decode("gemini", mpeg.toString().toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) {
            VoicePreview.decode("gemini", SpeechHttpFixture.pcm(encoded, mime = "audio/wav").toString().toByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.decode("grok", ByteArray(0)) }
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.decode("gemini", "{}".toByteArray()) }
    }

    @Test fun unsupportedOrUnsafePreviewInputsAreRefusedBeforeAnyNetworkUse() {
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.request("other", "fixture-key", "eve") }
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.request("grok", "", "eve") }
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.request("openai", "fixture key", "marin") }
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.request("grok", "fixture-key", "eve\n") }
        assertTrue(VoicePreview.TEXT.length in 1..200)
    }

    /** Row 122: the voice is heard in the app's language; the plugin takes at most 200 characters. */
    @Test fun theSampleLineIsTranslatedInEveryLanguage() {
        val file = listOf(".", "app", "beacon-android/app").map { java.io.File(it, "src/main/assets/native-locales.json") }.first { it.isFile }
        val catalog = JSONObject(file.readText())
        for (language in catalog.keys()) {
            val line = catalog.getJSONObject(language).optString(dev.hermes.android.ui.normalized(VoicePreview.TEXT))
            assertTrue("$language: $line", line.length in 1..200 && (language == "en") == (line == VoicePreview.TEXT))
        }
    }

    @Test fun previewResponseReadsASmallBodyAndRefusesOversizeOrFailedResponses() {
        val request = Request.Builder().url("https://voice-fixture.invalid/preview").build()
        fun response(code: Int, body: ByteArray) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(code).message("Fixture").body(body.toResponseBody("audio/mpeg".toMediaType())).build()

        val audio = byteArrayOf(0x49, 0x44, 0x33, 4)
        assertArrayEquals(audio, VoicePreview.readResponse(response(200, audio)))
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.readResponse(response(500, audio)) }
        assertThrows(IllegalArgumentException::class.java) { VoicePreview.readResponse(response(200, ByteArray(0))) }
        assertThrows(IllegalArgumentException::class.java) {
            VoicePreview.readResponse(response(200, ByteArray(VoicePreview.MAX_RESPONSE_BYTES + 1)))
        }
    }
}
