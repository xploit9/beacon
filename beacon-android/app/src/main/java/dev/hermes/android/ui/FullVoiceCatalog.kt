package dev.hermes.android.ui

import android.content.Context
import dev.hermes.android.data.validVoiceOption
import dev.hermes.android.voice.GeminiWire
import dev.hermes.android.voice.GrokWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Collator
import java.util.Locale

internal data class CatalogVoice(val id: String, val name: String, val language: String = "", val gender: String = "",
                                 val description: String = "", val added: Long = 0) {
    fun recent(now: Long) = added > 0 && now - added in 0 until 14 * 86_400_000L
}

internal fun catalogVoiceRows(value: JSONObject): List<CatalogVoice> = value.optJSONArray("voices")?.let { rows ->
    (0 until rows.length()).mapNotNull(rows::optJSONObject).mapNotNull { row ->
        val id = row.optString("id").ifBlank { row.optString("voice_id") }
        if (!validVoiceOption(id)) return@mapNotNull null
        val name = row.optString("display_name").ifBlank { row.optString("name") }.ifBlank { id }.take(200)
        CatalogVoice(id, name, row.optString("language_code").take(35), row.optString("gender").take(40),
            row.optString("description").take(1500), row.optLong("added"))
    }.distinctBy { it.id }
}.orEmpty()

internal fun fullVoiceReply(response: JSONObject): List<CatalogVoice> = catalogVoiceRows(response.optJSONObject("voices") ?: response)

internal suspend fun loadAllVoices(provider: String, apiKey: String): List<CatalogVoice> = voiceCatalogHttp { get ->
    when (provider) {
        "gemini" -> {
            val response = voiceCatalogPages("voices", "next_page_token") { get(GeminiWire.voiceRequest(apiKey, it, all = true)) }
            if (response == null) throw IllegalStateException("Couldn't load voices")
            catalogVoiceRows(response)
        }
        "grok" -> {
            val response = get(GrokWire.voiceRequest(apiKey))
            if (response == null) throw IllegalStateException("Couldn't load voices")
            catalogVoiceRows(response)
        }
        else -> emptyList()
    }
}

internal fun fullVoicesFile(context: Context, provider: String, identity: String) =
    File(context.filesDir, "voice-catalogues/${voiceCatalogIdentity("$identity:$provider")}.json")

internal fun readFullVoices(file: File): List<CatalogVoice> = runCatching {
    if (file.length() > 16L * 1024 * 1024) emptyList() else catalogVoiceRows(JSONObject(file.readText()))
}.getOrDefault(emptyList())

private val fullVoiceWrites = Any()

internal fun writeFullVoices(file: File, voices: List<CatalogVoice>) {
    val folder = requireNotNull(file.parentFile)
    folder.mkdirs()
    val partial = Files.createTempFile(folder.toPath(), "voices-", ".tmp").toFile()
    try {
        val rows = JSONArray(voices.map { voice ->
            JSONObject().put("id", voice.id).put("name", voice.name).put("language_code", voice.language)
                .put("gender", voice.gender).put("description", voice.description).put("added", voice.added)
        })
        partial.writeText(JSONObject().put("voices", rows).toString())
        synchronized(fullVoiceWrites) {
            Files.move(partial.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            if (folder.name == "voice-catalogues") folder.listFiles { item -> item != file && item.isFile && item.extension == "json" }
                ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })?.drop(3)?.forEach { it.delete() }
        }
    } finally { partial.delete() }
}

internal object FullVoiceCatalog {
    @Volatile var loader: suspend (String, String) -> List<CatalogVoice> = ::loadAllVoices
    private val jobs = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lock = Any()
    private val readers = mutableMapOf<File, Deferred<List<CatalogVoice>>>()
    private val attempts = mutableMapOf<File, Long>()

    suspend fun refresh(file: File, previous: List<CatalogVoice>, retry: Boolean = false, load: suspend () -> List<CatalogVoice>): List<CatalogVoice> {
        val task = synchronized(lock) {
            readers[file]?.takeUnless { it.isCompleted } ?: run {
                val tick = System.nanoTime()
                val minute = 60_000_000_000L
                if (!retry && attempts[file]?.let { tick - it in 0 until minute } == true) return previous
                attempts.entries.removeAll { tick - it.value >= minute }
                attempts[file] = tick
                jobs.async(start = CoroutineStart.LAZY) {
                    val offered = load()
                    if (offered.isEmpty()) return@async previous
                    val old = previous.associateBy(CatalogVoice::id)
                    val now = System.currentTimeMillis()
                    val new = offered.map { voice ->
                        voice.copy(added = old[voice.id]?.added ?: if (old.isEmpty()) 0 else now)
                    }
                    runCatching { writeFullVoices(file, new) }
                    new
                }.also { reader ->
                    readers[file] = reader
                    reader.invokeOnCompletion { synchronized(lock) { if (readers[file] === reader) readers.remove(file) } }
                    reader.start()
                }
            }
        }
        return task.await()
    }
}

internal data class VoiceGroup(val code: String, val label: String, val voices: List<CatalogVoice>)

internal fun voiceGroups(voices: List<CatalogVoice>, locale: Locale): List<VoiceGroup> {
    val collator = Collator.getInstance(locale)
    fun priority(code: String) = when {
        code.equals(locale.toLanguageTag(), ignoreCase = true) -> 0
        Locale.forLanguageTag(code).language == locale.language -> 1
        Locale.forLanguageTag(code).language == "en" -> 2
        else -> 3
    }
    return voices.groupBy { it.language }.map { (code, rows) ->
        VoiceGroup(code, Locale.forLanguageTag(code).getDisplayName(locale).ifBlank { code }, rows)
    }.sortedWith(compareBy<VoiceGroup> { priority(it.code) }.thenComparator { a, b -> collator.compare(a.label, b.label) })
}

internal fun List<VoiceGroup>.filterVoices(locale: Locale, query: String, language: String?): List<VoiceGroup> {
    val groups = if (language == null) this else filter { it.code == language }
    if (query.isBlank()) return groups
    val terms = query.lowercase(locale).split(dev.hermes.android.data.HistoryWhitespace).filter(String::isNotBlank)
    if (terms.isEmpty()) return groups
    return groups.mapNotNull { group ->
        val matching = group.voices.filter { voice ->
            val text = "${voice.id} ${voice.name} ${group.label} ${group.code} ${voice.gender} ${voice.description}".lowercase(locale)
            terms.all { it in text }
        }
        matching.takeIf { it.isNotEmpty() }?.let { group.copy(voices = it) }
    }
}
