package dev.hermes.android.ui

import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.defaultVoiceModel
import dev.hermes.android.data.voiceModelId
import dev.hermes.android.voice.GeminiWire
import dev.hermes.android.voice.GrokWire
import dev.hermes.android.voice.OpenAiWire
import dev.hermes.android.voice.VoiceProviderRequest
import dev.hermes.android.voice.realtimeModelId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class VoiceCatalog(
    val models: List<String> = emptyList(),
    val voices: List<String> = emptyList(),
    val names: Map<String, String> = emptyMap(),
    val styles: Map<String, String> = emptyMap(),
    val speech: List<String> = emptyList(),
    val added: Map<String, Long> = emptyMap(),
    val readAt: Long = 0,
    val otherModels: Set<String> = emptySet(),
    val modelRefusedAt: Map<String, Long> = emptyMap(),
) {
    fun specialModels() = otherModels + models.filter { specialVoiceModel(it) || specialVoiceModel(names[it].orEmpty()) }
    fun recent(id: String, now: Long = System.currentTimeMillis()): Boolean =
        added[id]?.let { now - it in 0 until TimeUnit.DAYS.toMillis(14) } == true

    fun recorded(previous: VoiceCatalog?, now: Long): VoiceCatalog {
        val ids = models + voices
        val oldIds = (previous?.models.orEmpty() + previous?.voices.orEmpty()).toHashSet()
        val additions = if (previous == null) emptyMap() else ids.mapNotNull { id ->
            val since = previous.added[id]?.takeIf { previous.recent(id, now) } ?: now.takeIf { id !in oldIds }
            since?.let { id to it }
        }.toMap()
        return copy(added = additions, readAt = now)
    }

    fun encode() = JSONObject().put("models", JSONArray(models)).put("voices", JSONArray(voices))
        .put("names", JSONObject(names)).put("styles", JSONObject(styles)).put("speech", JSONArray(speech))
        .put("added", JSONObject(added)).put("readAt", readAt).put("otherModels", JSONArray(otherModels))
        .put("modelRefusedAt", JSONObject(modelRefusedAt)).toString()

    companion object {
        fun decode(raw: String): VoiceCatalog {
            val json = JSONObject(raw)
            fun list(key: String) = json.optJSONArray(key)?.let { rows -> (0 until rows.length()).map(rows::getString) }.orEmpty()
            fun words(key: String) = json.getJSONObject(key).let { obj -> obj.keys().asSequence().associateWith(obj::getString) }
            fun times(key: String) = json.optJSONObject(key)?.let { obj -> obj.keys().asSequence().associateWith(obj::optLong) }.orEmpty()
            return VoiceCatalog(list("models"), list("voices"), words("names"), words("styles"), list("speech"),
                times("added"), json.getLong("readAt"), list("otherModels").toSet(), times("modelRefusedAt"))
        }
    }
}

internal fun voiceCatalogIdentity(source: String): String =
    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(source.toByteArray()))

internal object VoiceCatalogCache {
    private const val MINUTE = 60_000L
    const val STARTUP_AGE = 6 * 60 * MINUTE
    private data class Key(val provider: String, val identity: String)
    private val lock = Any()
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures)
    private val catalogs = LinkedHashMap<Key, VoiceCatalog>()
    private val attempts = HashMap<Key, Long>()
    private val inFlight = HashMap<Key, Deferred<VoiceCatalog?>>()
    private val catalogWriteLock = Any()
    data class VoiceRefusal(val provider: String, val identity: String, val model: String, val voice: String)
    internal val refusedVoices = kotlinx.coroutines.flow.MutableStateFlow<Set<VoiceRefusal>>(emptySet())

    fun voiceRefused(provider: String, identity: String, model: String, voice: String) = synchronized(lock) {
        val refusal = VoiceRefusal(provider, identity, voiceModelId(provider, model), voice)
        refusedVoices.value = (refusedVoices.value + refusal).toList().takeLast(32).toSet()
    }

    fun voiceWorked(provider: String, identity: String, model: String, voice: String) = synchronized(lock) {
        val refusal = VoiceRefusal(provider, identity, voiceModelId(provider, model), voice)
        if (refusal in refusedVoices.value) refusedVoices.value -= refusal
    }

    @Volatile var loader: suspend (String, String) -> VoiceCatalog = ::loadVoiceCatalog
    @Volatile var clock: () -> Long = System::currentTimeMillis

    fun get(provider: String, identity: String): VoiceCatalog? = synchronized(lock) { catalogs[Key(provider, identity)] }

    fun saved(provider: String, identity: String, store: VoiceKeyStore?): VoiceCatalog? =
        get(provider, identity) ?: store?.readCatalog(provider, identity)?.let { value ->
            synchronized(lock) { catalogs[Key(provider, identity)] ?: value.also { keep(Key(provider, identity), it) } }
        }

    private fun keep(key: Key, value: VoiceCatalog) {
        catalogs.remove(key)
        catalogs[key] = value
        while (catalogs.size > 32) {
            val oldest = catalogs.keys.first()
            catalogs.remove(oldest)
            attempts.remove(oldest)
        }
    }

    fun clear(provider: String) = synchronized(lock) {
        catalogs.keys.removeAll { it.provider == provider }
        attempts.keys.removeAll { it.provider == provider }
        refusedVoices.value = refusedVoices.value.filterNot { it.provider == provider }.toSet()
        inFlight.filterKeys { it.provider == provider }.keys.forEach { inFlight.remove(it)?.cancel() }
    }

    private fun VoiceCatalog.automaticModels() = automaticVoiceModels(models, added.keys, specialModels())
    private fun VoiceCatalog.eligibleIds(provider: String) = automaticModels().mapTo(mutableSetOf()) { voiceModelId(provider, it) }

    // Persist the latest snapshot under the same per-identity entry even when a refresh and a refusal overlap.
    private fun persist(key: Key, store: VoiceKeyStore) = synchronized(catalogWriteLock) {
        get(key.provider, key.identity)?.let { store.writeCatalog(key.provider, key.identity, it) }
    }

    fun forgetModelRefusals(provider: String, identity: String, store: VoiceKeyStore) {
        val key = Key(provider, identity)
        saved(provider, identity, store)
        synchronized(lock) {
            val current = catalogs[key]?.takeIf { it.modelRefusedAt.isNotEmpty() } ?: return
            keep(key, current.copy(modelRefusedAt = emptyMap()))
        }
        persist(key, store)
    }

    fun automatic(provider: String, identity: String, catalog: VoiceCatalog?, rejected: String? = null,
                  onExhausted: (() -> Unit)? = null, store: VoiceKeyStore? = null): String? {
        val key = Key(provider, identity)
        var recorded = false
        var exhausted = false
        val selected = synchronized(lock) {
            val cached = catalogs[key]
            val current = cached ?: catalog ?: VoiceCatalog()
            val now = clock()
            val prior = current.modelRefusedAt.filterValues { now - it in 0 until TimeUnit.DAYS.toMillis(1) }
            val offered = current.automaticModels().ifEmpty { listOf(defaultVoiceModel(provider)) }
            val refusedId = rejected?.let { voiceModelId(provider, it) }
            if (cached != null && refusedId != null && offered.any { voiceModelId(provider, it) == refusedId }) {
                keep(key, cached.copy(modelRefusedAt = prior + (refusedId to (prior[refusedId] ?: now))))
                recorded = true
            }
            offered.firstOrNull { voiceModelId(provider, it).let { id -> id != refusedId && id !in prior } }
                ?: offered.first().takeIf { rejected == null }?.also { exhausted = true }
        }
        if (recorded && store != null) background.launch { persist(key, store) }
        if (exhausted) onExhausted?.invoke()
        return selected
    }

    suspend fun refresh(
        provider: String,
        apiKey: String,
        store: VoiceKeyStore? = null,
        identity: String = voiceCatalogIdentity(apiKey),
        minAge: Long = MINUTE,
        force: Boolean = false,
        load: suspend (String, String) -> VoiceCatalog = loader,
    ): VoiceCatalog? = withContext(Dispatchers.IO) {
        val key = Key(provider, identity)
        val previous = saved(provider, identity, store)
        val job = synchronized(lock) {
            inFlight[key] ?: run {
                val now = clock()
                if (!force && (attempts[key]?.let { now - it in 0 until MINUTE } == true ||
                        previous?.let { now - it.readAt in 0 until minAge } == true)) return@withContext previous
                if (attempts.size >= 64) attempts.entries.removeAll { now - it.value >= MINUTE }
                attempts[key] = now
                background.async(start = CoroutineStart.LAZY) {
                    val value = try { load(provider, apiKey) } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { return@async previous }
                    if (value.models.isEmpty() || provider != "openai" && value.voices.isEmpty()) return@async previous
                    val updated = synchronized(lock) {
                        val latest = catalogs[key] ?: previous
                        val read = value.recorded(latest?.takeIf { it.readAt != 0L || it.models.isNotEmpty() }, clock())
                        val refusals = latest?.takeIf { it.eligibleIds(provider) == read.eligibleIds(provider) }?.modelRefusedAt.orEmpty()
                        read.copy(modelRefusedAt = refusals).also { keep(key, it) }
                    }
                    store?.let { persist(key, it) }
                    updated
                }.also { task ->
                    inFlight[key] = task
                    task.invokeOnCompletion { synchronized(lock) { if (inFlight[key] === task) inFlight.remove(key) } }
                    task.start()
                }
            }
        }
        job.await()
    }

    fun prefetch(provider: String, apiKey: String, store: VoiceKeyStore? = null) = background.launch { refresh(provider, apiKey, store) }

    fun refreshAfterExhaustion(provider: String, identity: String, apiKey: String, store: VoiceKeyStore, plugin: PluginVoice?) {
        if (apiKey.isBlank() && plugin == null) return
        background.launch {
            refresh(provider, apiKey, store, identity, minAge = 0) { p, key ->
                if (key.isNotBlank()) loader(p, key) else plugin?.catalog(p, identity) ?: VoiceCatalog()
            }
        }
    }
}

internal fun providerVoiceCatalog(provider: String, models: JSONObject, voices: JSONObject): VoiceCatalog = when (provider) {
    "gemini" -> VoiceCatalog(GeminiWire.models(models), GeminiWire.voices(voices), GeminiWire.modelNames(models) + GeminiWire.voiceNames(voices),
        GeminiWire.voiceStyles(voices), GeminiWire.speechModels(models))
    "grok" -> GrokWire.modelInventory(models).let { (ids, other) ->
        VoiceCatalog(ids, GrokWire.voices(voices), GrokWire.voiceNames(voices), GrokWire.voiceStyles(voices), otherModels = other)
    }
    "openai" -> OpenAiWire.models(models).let { ids ->
        VoiceCatalog(ids, otherModels = ids.filterNot { realtimeModelId(it) || "live" in it.lowercase() }.toSet())
    }
    else -> VoiceCatalog()
}

internal suspend fun <T> voiceCatalogHttp(read: suspend ((VoiceProviderRequest) -> JSONObject?) -> T): T = withContext(Dispatchers.IO) {
    val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false).followSslRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS).build()
    fun get(request: VoiceProviderRequest): JSONObject? = client.newCall(request.rawRequest()).execute().use { response ->
        if (!response.isSuccessful) return@use null
        val source = response.body?.source() ?: return@use null
        if (source.request(1_000_001)) return@use null
        JSONObject(source.readUtf8())
    }
    try { read(::get) } finally { client.connectionPool.evictAll() }
}

internal fun voiceCatalogPages(rows: String, token: String, get: (String?) -> JSONObject?): JSONObject? {
        val values = JSONArray()
        val seen = HashSet<String>()
        var next: String? = null
        do {
            val page = get(next)?.let { it.optJSONArray(rows) to it.optString(token) } ?: return null
            val entries = page.first ?: return null
            for (index in 0 until entries.length()) values.put(entries.get(index))
            next = page.second.takeIf(String::isNotBlank)
            if (next != null && !seen.add(next)) return null
        } while (next != null)
        return JSONObject().put(rows, values)
}

internal suspend fun loadVoiceCatalog(provider: String, apiKey: String): VoiceCatalog = voiceCatalogHttp { get ->
        when (provider) {
            "gemini", "grok" -> coroutineScope {
                val voices = async {
                    if (provider == "gemini") voiceCatalogPages("voices", "next_page_token") { get(GeminiWire.voiceRequest(apiKey, it)) }
                    else get(GrokWire.voiceRequest(apiKey))
                }
                val models = if (provider == "gemini") voiceCatalogPages("models", "nextPageToken") { get(GeminiWire.modelRequest(apiKey, it)) }
                    else get(GrokWire.modelRequest(apiKey))
                val offered = voices.await()
                if (models == null || offered == null) VoiceCatalog() else providerVoiceCatalog(provider, models, offered)
            }
            "openai" -> providerVoiceCatalog(provider, get(OpenAiWire.modelRequest(apiKey)) ?: JSONObject(), JSONObject())
            else -> VoiceCatalog()
        }
}
