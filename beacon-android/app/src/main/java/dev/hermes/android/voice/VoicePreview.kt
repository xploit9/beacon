package dev.hermes.android.voice

import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.data.validVoiceToken
import dev.hermes.android.data.validVoiceOption
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Row 122: a short preview through each provider's documented speech endpoint, cached by the app after playback. */
internal object VoicePreview {
    /** The sample line in English; the voice cards speak its translation in the app's language. */
    const val TEXT = "Hi, this is how I sound."
    const val MAX_RESPONSE_BYTES = 6 * 1024 * 1024
    const val MAX_AUDIO_BYTES = 60 * 24000 * 2

    class Audio(val bytes: ByteArray, val extension: String)

    private fun validLanguage(value: String) =
        value.length in 2..16 && value.all { it.isLetterOrDigit() || it == '-' }

    fun request(provider: String, apiKey: String, voice: String, language: String = "en", text: String = TEXT): Request {
        require(provider in setOf("gemini", "grok")) { "Unsupported preview provider" }
        require(validVoiceToken(apiKey)) { "Invalid preview key" }
        require(validVoiceOption(voice)) { "Invalid preview voice" }
        return when (provider) {
            "gemini" -> GeminiSpeech.request(VoiceSessionCredentials("gemini", apiKey, voice = voice), text)
            else -> {
                val body = JSONObject().put("text", text).put("voice_id", voice)
                    .put("language", language.takeIf(::validLanguage) ?: "en")
                Request.Builder().url("https://api.grok.com/v1/tts").header("Authorization", "Bearer $apiKey")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            }
        }
    }

    fun readResponse(response: Response): ByteArray {
        require(response.isSuccessful) { "Preview refused" }
        val body = response.body ?: throw IllegalArgumentException("No preview audio")
        require(body.contentLength() <= MAX_RESPONSE_BYTES) { "Preview too large" }
        val source = body.source()
        require(!source.request(MAX_RESPONSE_BYTES + 1L)) { "Preview too large" }
        val data = source.buffer.readByteArray()
        require(data.isNotEmpty()) { "No preview audio" }
        return data
    }

    /** Raw provider audio stays MP3; Gemini's inline base64 PCM becomes a bounded, playable WAV. */
    fun decode(provider: String, bytes: ByteArray): Audio {
        if (provider == "grok") {
            require(bytes.isNotEmpty() && bytes.size <= MAX_AUDIO_BYTES) { "Invalid preview audio" }
            return Audio(bytes, "mp3")
        }
        require(provider == "gemini") { "Unsupported preview provider" }
        val value = try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { throw IllegalArgumentException("Invalid Gemini preview audio") }
        require(!value.has("error")) { "Gemini preview refused the request" }
        val pcm = try { GeminiSpeech.pcm(value) } catch (error: Exception) { throw IllegalArgumentException("Invalid Gemini preview audio", error) }
        return Audio(wav(pcm), "wav")
    }

    private fun wav(pcm: ByteArray, sampleRate: Int = 24000, channels: Int = 1, bits: Int = 16): ByteArray {
        val out = ByteArray(44 + pcm.size)
        val header = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII)); header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII)); header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16); header.putShort(1); header.putShort(channels.toShort()); header.putInt(sampleRate)
        header.putInt(sampleRate * channels * bits / 8); header.putShort((channels * bits / 8).toShort()); header.putShort(bits.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII)); header.putInt(pcm.size); header.put(pcm)
        return out
    }
}
