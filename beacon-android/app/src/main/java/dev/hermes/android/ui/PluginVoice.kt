package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.voice.VoicePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/** Hermes-key voice catalog and previews for a phone with no provider key of its own. */
internal class PluginVoice(private val client: () -> BeaconClient?) {
    fun catalogIdentity(): String? = client()?.scope?.session("")?.key

    suspend fun catalog(provider: String, identity: String): VoiceCatalog {
        val response = readCatalog(provider, identity, all = false) ?: return VoiceCatalog()
        return providerVoiceCatalog(provider, response.optJSONObject("models") ?: JSONObject(), response.optJSONObject("voices") ?: JSONObject())
    }

    suspend fun allVoices(provider: String, identity: String): List<CatalogVoice> =
        readCatalog(provider, identity, all = true, strict = true)?.let(::fullVoiceReply)?.also {
            if (it.isEmpty()) throw IOException("Voice list unavailable")
        }.orEmpty()

    private suspend fun readCatalog(provider: String, identity: String, all: Boolean, strict: Boolean = false): JSONObject? {
        val active = client()?.detached() ?: return null
        return try {
            if (active.scope.session("").key != identity) return null
            val params = mapOf("provider" to provider, "wait" to "1") + if (all) mapOf("all" to "1") else emptyMap()
            val response = withTimeoutOrNull(35_000) { active.nativeRequest("/api/plugins/beacon/mobile/voice-catalog", "GET", null, params) }
            if (strict && response == null) throw IOException("Voice list unavailable")
            response
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: ApiFailure) { if (strict && error.status !in setOf(400, 404, 405)) throw error else null }
        catch (error: Exception) { if (strict) throw error else null }
        finally { active.closeNative() }
    }

    suspend fun preview(provider: String, voice: String, language: String, text: String): VoicePreview.Audio? {
        val active = client()?.detached() ?: return null
        return try {
            val response = withTimeoutOrNull(25_000) {
                active.nativeRequest("/api/plugins/beacon/mobile/voice-preview", "POST",
                    JSONObject().put("provider", provider).put("voice", voice).put("language", language).put("text", text))
            } ?: return null
            val bytes = Base64.getDecoder().decode(response.optString("audio"))
            withContext(Dispatchers.Default) { VoicePreview.decode(provider, bytes) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        finally { active.closeNative() }
    }
}
