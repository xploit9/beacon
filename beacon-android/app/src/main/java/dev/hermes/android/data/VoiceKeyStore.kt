package dev.hermes.android.data

import android.content.Context
import android.content.SharedPreferences
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.ui.PluginVoice
import dev.hermes.android.ui.VoiceCatalogCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

internal const val VOICE_SETTINGS_PATH = "/api/plugins/beacon/mobile/voice-settings"

internal enum class VoiceKeyAvailability { Available, Missing, Unanswered }

internal fun voiceProviderSupported(provider: String) = provider in VOICE_PROVIDERS

/** Whether the plugin reported that the profile's Hermes holds this provider's key and mints the call token. */
internal fun voiceKeyFromHermes(settings: JSONObject?, provider: String): Boolean {
    val providers = settings?.optJSONArray("providers") ?: return false
    for (index in 0 until providers.length()) {
        val row = providers.optJSONObject(index) ?: continue
        if (row.optString("id") == provider) return row.optString("key_source") == "hermes"
    }
    return false
}

internal fun validVoiceToken(value: String) =
    value.isNotBlank() && value.length <= 8192 && value.none { it.isWhitespace() || it.isISOControl() }

/** Every provider the phone can keep a key for; 278's erase takes all of them. */
internal val VOICE_PROVIDERS = setOf("gemini", "grok", "openai")

internal const val AUTOMATIC_VOICE_MODEL = "@automatic"
internal const val GEMINI_SPEECH_SEED = "gemini-3.8-flash-lite-tts"

internal fun validVoiceOption(value: String) =
    value.isNotBlank() && value.codePointCount(0, value.length) <= 200 &&
        value.codePoints().noneMatch { Character.isISOControl(it) || it in 0xD800..0xDFFF }

internal data class VoicePreferences(
    val provider: String = "gemini",
    val model: String = AUTOMATIC_VOICE_MODEL,
    val voice: String = defaultVoiceName(provider),
    val personality: String = "balanced",
    val voiceLabel: String = "",
    val voicePicked: Boolean = true,
) {
    /** Google lists "aoede" where Beacon's default and older picks say "Aoede". */
    fun offeredVoice(voices: List<String>): String = voice.takeIf { it in voices }
        ?: voices.firstOrNull { it.equals(voice, ignoreCase = true) }
        ?: voices.firstOrNull().takeUnless { voicePicked } ?: voice

    fun offeredModel(models: List<String>): String? =
        models.firstOrNull { voiceModelId(provider, it) == voiceModelId(provider, model) }
}

internal fun voiceModelId(provider: String, model: String) = if (provider == "gemini") model.removePrefix("models/") else model

internal fun defaultVoiceModel(provider: String): String = when (provider) {
    "grok" -> "grok-voice-latest"
    "openai" -> "gpt-realtime-2.1"
    else -> "models/gemini-3.8-live"
}

internal fun defaultVoiceName(provider: String): String = when (provider) {
    "grok" -> "eve"
    "openai" -> "marin"
    else -> "Aoede"
}

/** The API key stays out of generated value representations and Hermes request bodies. */
internal data class VoiceSessionCredentials(
    val provider: String,
    internal val apiKey: String,
    val model: String = defaultVoiceModel(provider),
    val voice: String = defaultVoiceName(provider),
    val personality: String = "balanced",
    /** Changes whenever a phone key is saved or removed, so greetings rendered under the old key are not reused. */
    val keyRevision: Long = 0,
    /** The Hermes-minted, call-scoped token from this call's grant; kept in memory only, never written to the key store. */
    val ephemeralToken: String? = null,
    val automaticModel: Boolean = false,
    val fallbackVoice: String? = null,
) {
    val usable: Boolean get() = apiKey.isNotBlank() || ephemeralToken != null

    /** A saved phone key always wins; only a phone with no key uses the grant's token, dead only when Hermes' clock and this phone's both say so. */
    fun withGrant(grant: JSONObject?, hermesNow: Long = System.currentTimeMillis(), now: Long = System.currentTimeMillis()): VoiceSessionCredentials {
        if (apiKey.isNotBlank()) return if (ephemeralToken == null) this else copy(ephemeralToken = null)
        val base = copy(ephemeralToken = null)
        val token = grant?.optString("voice_token")?.takeIf(::validVoiceToken) ?: return base
        val expiresAt = grant.optLong("voice_token_expires_at", 0L)
        if (expiresAt > 0 && expiresAt * 1000L <= minOf(hermesNow, now)) return base
        return copy(ephemeralToken = token)
    }

    val personalityInstruction: String
        get() = when (personality) {
            "concise" -> "Speak concisely and directly. Prefer short answers unless detail is requested."
            "warm" -> "Speak warmly and patiently, with a friendly conversational tone."
            else -> "Use a natural, balanced conversational tone."
        }

    override fun toString() = "VoiceSessionCredentials(provider=$provider, model=$model, voice=$voice, apiKey=<redacted>, ephemeralToken=<redacted>)"
}

internal const val MISSING_VOICE_KEY_MESSAGE = "Add a key to call"
internal class MissingVoiceKeyException : IllegalStateException(MISSING_VOICE_KEY_MESSAGE)

internal class VoiceKeyStore private constructor(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Boolean,
    private val encrypt: (ByteArray, String) -> ByteArray,
    private val decrypt: (ByteArray, String) -> ByteArray,
) {
    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
        (context.applicationContext as BeaconApplication).cipher,
    )

    private constructor(prefs: SharedPreferences, cipher: AppCipher) : this(
        { prefs.getString(it, null) },
        { name, value ->
            val editor = prefs.edit()
            if (value == null) editor.remove(name) else editor.putString(name, value)
            editor.commit()
        },
        cipher::encrypt,
        cipher::decrypt,
    )

    internal constructor(
        storage: MutableMap<String, String>,
        encrypt: (ByteArray, String) -> ByteArray,
        decrypt: (ByteArray, String) -> ByteArray,
    ) : this(
        { storage[it] },
        { name, value -> if (value == null) storage.remove(name) else storage[name] = value; true },
        encrypt,
        decrypt,
    )

    fun key(provider: String): String? {
        require(voiceProviderSupported(provider)) { "Unsupported voice provider" }
        val stored = read("key.$provider") ?: return null
        return runCatching {
            String(decrypt(Base64.getDecoder().decode(stored), "voice-key:$provider"), StandardCharsets.UTF_8)
                .takeIf { it.isNotBlank() && it.none { char -> char.isISOControl() } }
        }.getOrNull()
    }

    fun hasKey(provider: String): Boolean = key(provider) != null

    fun maskedKey(provider: String): String? = key(provider)?.takeLast(4)?.let { "••••$it" }

    fun saveKey(provider: String, value: String) {
        require(voiceProviderSupported(provider)) { "Unsupported voice provider" }
        val normalized = value.trim()
        require(normalized.isNotEmpty() && normalized.length <= 8192 && normalized.none { it.isWhitespace() || it.isISOControl() }) {
            "Enter a valid API key"
        }
        val encrypted = encrypt(normalized.toByteArray(StandardCharsets.UTF_8), "voice-key:$provider")
        check(write("key.$provider", Base64.getEncoder().encodeToString(encrypted))) { "Voice key could not be saved" }
        keyChanged()
    }

    fun removeKey(provider: String) {
        require(voiceProviderSupported(provider)) { "Unsupported voice provider" }
        check(write("key.$provider", null)) { "Voice key could not be removed" }
        keyChanged()
    }

    fun keyRevision(): Long = read("key.revision")?.toLongOrNull() ?: 0

    private fun hermesKeys(): JSONObject = runCatching { JSONObject(read(HERMES_KEYS) ?: "{}") }.getOrElse { JSONObject() }

    /** What the last voice-settings read said about the profile's Hermes keys; null until one has been read. */
    fun hermesKeyState(profile: String, provider: String): Boolean? {
        val all = hermesKeys()
        if (!all.has(profile)) return null
        return all.optJSONObject(profile)?.optBoolean(provider) == true
    }

    fun hermesKey(profile: String, provider: String): Boolean = hermesKeyState(profile, provider) == true

    /** For a page's first frame: a saved phone key or a remembered Hermes key, without unlocking anything. */
    fun keyNoted(profile: String, provider: String): Boolean = read("key.$provider") != null || hermesKey(profile, provider)

    /** The cached Hermes key source for one profile, refreshed from each voice-settings answer; never a key. */
    fun rememberHermesKeySources(profile: String, settings: JSONObject?) {
        val rows = settings?.optJSONArray("providers") ?: return
        val flags = JSONObject()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val id = row.optString("id")
            if (id.isNotBlank() && row.optString("key_source") == "hermes") flags.put(id, true)
        }
        val all = hermesKeys()
        all.put(profile, flags)
        write(HERMES_KEYS, all.toString())
        silent = null
    }

    /**
     * Phone key or Hermes key. Only a remembered yes answers at once: a key added on Hermes since the last look must count, so a remembered no asks again.
     * A Hermes that says nothing lets the call start, and is not asked again for [SILENCE_MS]: one press passes several of these checks.
     */
    internal suspend fun callKeyAvailable(provider: String, profile: String, client: BeaconClient, cached: JSONObject? = null,
        clock: () -> Long = { System.nanoTime() / 1_000_000 }): Boolean =
        callKeyAvailability(provider, profile, client, cached, useRemembered = true, clock = clock) != VoiceKeyAvailability.Missing

    internal suspend fun callKeyAvailability(provider: String, profile: String, client: BeaconClient, cached: JSONObject? = null,
        useRemembered: Boolean = false, clock: () -> Long = { System.nanoTime() / 1_000_000 }): VoiceKeyAvailability {
        if (hasKey(provider)) return VoiceKeyAvailability.Available
        if (voiceKeyFromHermes(cached, provider)) {
            rememberHermesKeySources(profile, cached)
            return VoiceKeyAvailability.Available
        }
        if (useRemembered && hermesKey(profile, provider)) return VoiceKeyAvailability.Available
        val asked = client.scope.copy(profile = profile)
        if (silent?.let { (scope, since) -> scope == asked && clock() - since < SILENCE_MS } == true) return VoiceKeyAvailability.Unanswered
        var fresh: BeaconClient? = null
        val settings = try {
            val caller = if (client.scope.profile == profile) client else client.forAuthorizedProfile(profile).also { fresh = it }
            withTimeoutOrNull(4_000) { caller.nativeRequest(VOICE_SETTINGS_PATH, "GET", null, mapOf("profile" to profile)) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        finally { fresh?.closeNative() }
        if (settings == null || !useRemembered && settings.optJSONArray("providers") == null) {
            silent = asked to clock()
            return VoiceKeyAvailability.Unanswered
        }
        rememberHermesKeySources(profile, settings)
        return if (voiceKeyFromHermes(settings, provider)) VoiceKeyAvailability.Available else VoiceKeyAvailability.Missing
    }

    private fun keyChanged() {
        write("key.revision", (keyRevision() + 1).toString())
        changes.value++
    }

    private fun picks(): JSONObject = runCatching { JSONObject(read(PICKS) ?: "{}") }.getOrElse { JSONObject() }

    /** The call voice picked for [profile]; one without its own speaks with the phone's. */
    fun settings(profile: String, providerOverride: String? = null): VoicePreferences {
        val own = picks().optJSONObject(profile)
        fun kept(name: String) = own?.optString(name)?.takeIf(String::isNotBlank) ?: read(name)
        val provider = providerOverride?.also { require(voiceProviderSupported(it)) }
            ?: kept("provider")?.takeIf(::voiceProviderSupported) ?: "gemini"
        val field = "model.$provider"
        val storedModel = own?.optString(field)?.takeIf(String::isNotBlank) ?: read(field)
        val explicit = if (own?.optString(field).isNullOrBlank()) read("$field.explicit") else own?.optString("$field.explicit")
        val voiceField = "voice.$provider"
        val ownVoice = own?.optString(voiceField)?.takeIf(::validVoiceOption)
        val voice = ownVoice ?: read(voiceField)?.takeIf(::validVoiceOption)
        val voiceLabel = if (ownVoice != null) own?.optString("voiceLabel.$provider").orEmpty()
            else if (voice != null) read("voiceLabel.$provider").orEmpty() else ""
        return VoicePreferences(
            provider,
            storedModel?.takeIf { validVoiceOption(it) && (it.removePrefix("models/") != defaultVoiceModel(provider).removePrefix("models/") || explicit == "1") } ?: AUTOMATIC_VOICE_MODEL,
            voice ?: defaultVoiceName(provider),
            kept("personality.$provider")?.takeIf { it in VOICE_PERSONALITIES } ?: "balanced",
            voiceLabel,
            voicePicked = voice != null,
        )
    }

    fun setSelection(profile: String, value: VoicePreferences) {
        require(voiceProviderSupported(value.provider)) { "Unsupported voice provider" }
        require(validVoiceOption(value.model) && validVoiceOption(value.voice)) { "Invalid voice selection" }
        require(value.personality in VOICE_PERSONALITIES) { "Invalid voice personality" }
        val fields = buildMap {
            put("provider", value.provider)
            put("model.${value.provider}", value.model)
            put("model.${value.provider}.explicit", "1")
            if (value.voicePicked || value.voice != defaultVoiceName(value.provider)) {
                put("voice.${value.provider}", value.voice)
                put("voiceLabel.${value.provider}", value.voiceLabel.take(200))
            }
            put("personality.${value.provider}", value.personality)
        }
        // Without a Gemini key no profile could call yet: the first pick is then also the phone's, or the others would ask for one.
        if (read("provider") == null && read("key.gemini") == null && hermesKeys().run { keys().asSequence().none { hermesKey(it, "gemini") } })
            fields.forEach { (name, choice) -> check(write(name, choice)) { "Voice choice could not be saved" } }
        val all = picks()
        val own = all.optJSONObject(profile) ?: JSONObject()
        fields.forEach { (name, choice) -> own.put(name, choice) }
        check(write(PICKS, all.put(profile, own).toString())) { "Voice choice could not be saved" }
        changes.value++
    }

    /** Hermes renamed [old] to [new], or deleted it (null). A [late] move leaves what was picked under the new name since. */
    fun moveProfile(old: String, new: String?, late: Boolean = false) {
        val all = if (new == null) read(PICKS)?.let(::JSONObject) ?: JSONObject() else picks()
        val own = all.remove(old)
        if (new != null && !(late && all.has(new))) all.put(new, own)
        if (!write(PICKS, all.toString())) throw java.io.IOException("Could not save profile voice picks")
        changes.value++
    }

    fun session(profile: String, provider: String = settings(profile).provider): VoiceSessionCredentials? {
        require(voiceProviderSupported(provider)) { "Unsupported voice provider" }
        val apiKey = key(provider) ?: return null
        return credentials(profile, provider, apiKey)
    }

    /** The call start's credentials, with an empty phone key when Hermes is the source; its grant supplies the token. */
    fun callSession(profile: String, provider: String = settings(profile).provider, scope: Scope? = null,
                    client: BeaconClient? = null, recover: Boolean = true): VoiceSessionCredentials {
        require(voiceProviderSupported(provider)) { "Unsupported voice provider" }
        return credentials(profile, provider, key(provider).orEmpty(), scope, recover, client)
    }

    fun readCatalog(provider: String, identity: String): dev.hermes.android.ui.VoiceCatalog? =
        read("catalog.$provider.$identity")?.let { runCatching { dev.hermes.android.ui.VoiceCatalog.decode(it) }.getOrNull() }

    fun writeCatalog(provider: String, identity: String, catalog: dev.hermes.android.ui.VoiceCatalog) {
        write("catalog.$provider.$identity", catalog.encode())
    }

    private fun credentials(profile: String, provider: String, apiKey: String, scope: Scope? = null,
                            recover: Boolean = false, client: BeaconClient? = null): VoiceSessionCredentials {
        val selection = settings(profile, provider)
        val identity = voiceCatalogSource(apiKey, scope)
        val catalog = identity?.let { VoiceCatalogCache.saved(provider, it, this) }
        val models = catalog?.models.orEmpty()
        val explicit = selection.model.takeUnless { it == AUTOMATIC_VOICE_MODEL || models.isNotEmpty() && selection.offeredModel(models) == null }
        val model = explicit ?: if (identity == null) defaultVoiceModel(provider) else {
            val refresh: (() -> Unit)? = if (recover) ({
                VoiceCatalogCache.refreshAfterExhaustion(provider, identity, apiKey, this, client?.let { PluginVoice { it } })
            }) else null
            checkNotNull(VoiceCatalogCache.automatic(provider, identity, catalog, onExhausted = refresh))
        }
        val voices = catalog?.voices.orEmpty()
        val voice = selection.offeredVoice(voices)
        val refused = VoiceCatalogCache.refusedVoices.value
        val fallbackVoice = voices.firstOrNull { candidate ->
            candidate != voice && refused.none {
                it.provider == provider && it.identity == identity && it.model == voiceModelId(provider, model) && it.voice == candidate
            }
        } ?: voices.firstOrNull { it != voice }
        return VoiceSessionCredentials(provider, apiKey, model, voice, selection.personality, keyRevision(),
            automaticModel = explicit == null, fallbackVoice = fallbackVoice)
    }

    companion object {
        const val PREFS = "voice-private"
        private const val HERMES_KEYS = "hermes-keys"
        private const val PICKS = "profile-picks"
        private const val SILENCE_MS = 10_000L
        /** The sign-in and profile whose Hermes last said nothing about its keys, and when; any answer clears it. */
        @Volatile private var silent: Pair<Scope, Long>? = null
        /** Counts key and voice selection changes in this process; the call greeting cache refreshes on it. */
        internal val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)
        private val VOICE_PERSONALITIES = setOf("balanced", "concise", "warm")
    }
}

internal fun voiceCatalogSource(apiKey: String, scope: Scope?): String? = when {
    apiKey.isNotEmpty() -> dev.hermes.android.ui.voiceCatalogIdentity(apiKey)
    else -> scope?.session("")?.key
}
