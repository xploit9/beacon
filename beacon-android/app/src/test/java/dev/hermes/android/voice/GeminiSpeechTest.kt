package dev.hermes.android.voice

import dev.hermes.android.data.VoiceSessionCredentials
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeminiSpeechTest {
    private fun credentials() = VoiceSessionCredentials("gemini", "fixture-key", "models/gemini-3.8-live", "Aoede", "balanced")
    @Test fun requestSeparatesLiteralTextStyleAndListeningModel() {
        val text = "He said \"hi\".\nRead C:\\work\\file and 2+3 exactly."
        val credentials = credentials(); val request = GeminiSpeech.request(credentials, text)
        val buffer = okio.Buffer(); request.body!!.writeTo(buffer); val body = JSONObject(buffer.readUtf8())
        assertEquals("generativelanguage.googleapis.com", request.url.host)
        assertEquals("/v1beta/models/gemini-3.8-flash-lite-tts:generateContent", request.url.encodedPath)
        assertEquals("fixture-key", request.header("x-goog-api-key")); assertNull(request.header("Cookie"))
        assertEquals("models/gemini-3.8-live", credentials.model)
        val part = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0)
        assertEquals(text, part.getString("text")); assertEquals("natural", part.getJSONObject("speech_metadata").getString("style"))
        assertFalse(body.has("tools")); assertFalse(body.has("systemInstruction"))
        assertEquals("AUDIO_L16", body.getJSONObject("generationConfig").getJSONObject("responseFormat").getJSONObject("audio").getString("mimeType"))
        assertEquals("Aoede", body.getJSONObject("generationConfig").getJSONObject("speechConfig").getJSONObject("voiceConfig").getString("voice"))
    }
    @Test fun unaryPcmCanExceedAWebSocketFrameButNotTheAggregateBudget() {
        val pcm = ByteArray(240000) { 1 }; val encoded = java.util.Base64.getEncoder().encodeToString(pcm)
        assertArrayEquals(pcm, GeminiSpeech.pcm(SpeechHttpFixture.pcm(encoded)))
        val samples = byteArrayOf(82, 73, 70, 70)
        assertArrayEquals(samples, GeminiSpeech.pcm(SpeechHttpFixture.pcm(java.util.Base64.getEncoder().encodeToString(samples))))
        val huge = java.util.Base64.getEncoder().encodeToString(ByteArray(GeminiSpeech.MAX_PCM_BYTES + 2))
        assertThrows(IllegalArgumentException::class.java) { GeminiSpeech.pcm(SpeechHttpFixture.pcm(huge)) }
    }
    @Test fun blockedPartialNonAudioAndInvalidFormatsNeverBecomeSpeech() {
        val invalid = listOf(
            SpeechHttpFixture.pcm(finish = "MAX_TOKENS"), SpeechHttpFixture.pcm(data = ""), SpeechHttpFixture.pcm(data = "AA=="),
            SpeechHttpFixture.pcm(mime = "audio/wav"), SpeechHttpFixture.pcm(mime = "audio/l16;rate=16000"),
            SpeechHttpFixture.pcm(mime = "audio/l16;rate=24000;channels=2"), SpeechHttpFixture.pcm(data = "UklGRg==", mime = "audio/wav"),
            SpeechHttpFixture.pcm().put("promptFeedback", JSONObject().put("blockReason", "SAFETY")),
        )
        for (value in invalid) assertThrows(RuntimeException::class.java) { GeminiSpeech.pcm(value) }
        val tool = SpeechHttpFixture.pcm()
        tool.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts").getJSONObject(0)
            .put("functionCall", JSONObject().put("name", "not-permitted"))
        assertThrows(IllegalArgumentException::class.java) { GeminiSpeech.pcm(tool) }
    }
}
