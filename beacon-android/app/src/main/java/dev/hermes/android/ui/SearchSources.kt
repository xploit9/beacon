package dev.hermes.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.Message
import dev.hermes.android.isNoteCompletion
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

private fun searchHost(url: String): String = runCatching { URI(url).host.orEmpty() }.getOrDefault("")

data class SearchSource(val title: String, val url: String, val host: String = searchHost(url))

internal fun safeSearchUrl(value: String): String? {
    if (value.length !in 1..2048 || value.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null) return null
    return value
}

private fun jsonValue(value: String): Any? = value.trim().takeIf { it.length <= 200_000 && (it.startsWith("{") || it.startsWith("[")) }?.let {
    runCatching { if (it.startsWith("{")) JSONObject(it) else JSONArray(it) }.getOrNull()
}

private fun searchArrays(value: Any?, depth: Int, found: MutableList<JSONArray>) {
    if (depth > 5 || found.size >= 16) return
    when (value) {
        is JSONObject -> {
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val child = value.opt(key)
                if (key.lowercase() in setOf("web", "results", "organic", "items") && child is JSONArray) {
                    found += child
                    if (found.size >= 16) return
                } else if (child is JSONObject || child is JSONArray || child is String) {
                    searchArrays(if (child is String) jsonValue(child) else child, depth + 1, found)
                }
            }
        }
        is JSONArray -> for (index in 0 until value.length()) searchArrays(value.opt(index), depth + 1, found)
        is String -> searchArrays(jsonValue(value), depth + 1, found)
    }
}

/** Safe web hits from the result envelopes Hermes actually saves; other schemes and credentialed URLs stay plain. */
fun parseSearchSources(toolName: String, raw: String): List<SearchSource> {
    if (!toolName.substringAfterLast('.').contains("search", ignoreCase = true) || raw.length > 200_000) return emptyList()
    val root = jsonValue(raw) ?: return emptyList()
    val arrays = ArrayList<JSONArray>()
    searchArrays(root, 0, arrays)
    val sources = ArrayList<SearchSource>()
    val seen = HashSet<String>()
    for (array in arrays) {
        for (index in 0 until array.length()) {
            val hit = array.optJSONObject(index) ?: continue
            val url = listOf("url", "link", "href").firstNotNullOfOrNull { key -> hit.optString(key).takeIf(String::isNotBlank) } ?: continue
            val safe = safeSearchUrl(url) ?: continue
            if (!seen.add(safe)) continue
            val title = listOf("title", "name", "label").firstNotNullOfOrNull { key -> hit.optString(key).takeIf(String::isNotBlank) }
                ?.filter { it.code >= 32 && it.code != 127 }?.take(160).orEmpty().ifBlank { searchHost(safe) }
            sources += SearchSource(title, safe, searchHost(safe))
            if (sources.size >= 12) return sources
        }
    }
    return sources
}

/** Tool-only rounds pass their sources to the next answer, never to a later unrelated turn. */
internal fun searchSourcesByMessage(messages: List<Message>, folded: Map<String, FoldedToolResult>, runningMessageIds: Set<String> = emptySet()): Map<String, List<SearchSource>> {
    if (folded.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, List<SearchSource>>()
    val pending = ArrayList<SearchSource>()
    for (message in messages) {
        if (message.role == "user" || message.isNoteCompletion) {
            pending.clear()
            continue
        }
        if (message.role != "assistant") continue
        message.tools.forEach { tool ->
            val callId = toolCallResultId(tool)
            val content = folded[callId]?.content ?: return@forEach
            pending += parseSearchSources(tool.rawToolName(), content)
        }
        if (message.text.isNotBlank() && message.id !in runningMessageIds) {
            if (pending.isNotEmpty()) result[message.id] = pending.distinctBy { it.url }.take(12)
            pending.clear()
        }
    }
    return result
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchSourceChips(sources: List<SearchSource>, onOpen: (String) -> Unit = {}) {
    if (sources.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        sources.take(12).forEachIndexed { index, source ->
            AssistChip(
                onClick = { onOpen(source.url) },
                label = { Text(source.title.ifBlank { source.host }.take(80), Modifier.widthIn(max = 240.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                modifier = Modifier.testTag("search-source:$index"),
            )
        }
    }
}
