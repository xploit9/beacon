package dev.hermes.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import dev.hermes.android.Message
import dev.hermes.android.core.Scope
import dev.hermes.android.core.rows
import dev.hermes.android.core.turnNotice
import dev.hermes.android.data.historyPageKey
import dev.hermes.android.foldRepeatedFinal
import dev.hermes.android.interleaveLearningNotes
import dev.hermes.android.keepTranscriptKeys
import dev.hermes.android.messageRowId
import dev.hermes.android.savedCompactionNotes
import dev.hermes.android.visibleTranscriptMessages
import dev.hermes.android.voice.CallTranscript
import org.json.JSONObject

/** A loaded prefix has its own render data; updates to the live window never walk its rows. */
internal class OlderTranscript(val scope: Scope, var boundary: String, val resolved: String, cursor: String, val translate: (String) -> String, val locale: java.util.Locale) {
    var cursor by mutableStateOf(cursor)
        private set
    private val keys = HashSet<String>()
    private val indices = HashMap<String, Int>()
    private val uidIndices = HashMap<String, Int>()
    private val captions = mutableStateMapOf<String, List<CallTranscript>>()
    private val durations = mutableStateMapOf<String, Long>()
    var insideCalls by mutableStateOf(emptyList<CallTranscript>())
    var captionBefore by mutableStateOf<Long?>(null)
    var captionRetry: CaptionPage? = null
    var captionRevision by mutableIntStateOf(0)
        private set

    fun addCaptions(lines: List<CallTranscript>, lengths: Map<String, Long> = emptyMap()) {
        durations.putAll(lengths)
        for ((id, page) in lines.groupBy { callTranscriptCallId(it.eventId) }) {
            if (id == null) continue
            captions[id] = dev.hermes.android.data.mergeVoiceTranscripts(captions[id].orEmpty(), page, emptySet())
        }
        if (lines.isNotEmpty()) captionRevision++
    }

    fun callDuration(id: String): Long? = durations[id]
    fun hasCallRow(id: String): Boolean = index("call:$id") != null

    fun callLines(id: String, shown: List<CallTranscript>): List<CallTranscript> = captions[id]?.let {
        dev.hermes.android.voice.orderCallTranscriptLines(dev.hermes.android.data.mergeVoiceTranscripts(it, shown, emptySet()))
    } ?: shown
    // Coordinates are stable when a page is added at either end.
    private val entries = HashMap<Int, OlderTranscriptRow>()
    private var start by mutableIntStateOf(0)
    private var end by mutableIntStateOf(0)
    val size get() = end - start
    var lastDay by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(false)
    var failed by mutableStateOf(false)

    fun joins(boundary: String, resolved: String) = this.boundary == boundary && this.resolved == resolved
    fun seen(key: String) = key in keys
    fun index(key: String) = indices[key]?.minus(start)
    fun uidIndex(uid: String) = uidIndices[uid]?.minus(start)
    fun row(index: Int): OlderTranscriptRow? = if (index in 0 until size) entries[start + index] else null
    fun rowAt(at: Int): OlderTranscriptRow? = entries[at]
    val firstNumber get() = start
    var earliestTime = 0L
        private set
    fun searchSnapshot(): List<OlderTranscriptRow> = (start until end).mapNotNull { at ->
        val row = entries[at] ?: return@mapNotNull null
        val call = row.call ?: return@mapNotNull row
        row.copy(call = call.copy(lines = callLines(call.callId, call.lines)))
    }
    fun dayStart(index: Int, row: OlderTranscriptRow): String? = row.day?.takeUnless {
        index > 0 && entries[start + index - 1]?.label == it
    }
    fun prepend(page: OlderTranscriptPage, next: String) {
        cursor = next
        start -= page.rows.size
        if (page.firstTime > 0L) earliestTime = page.firstTime
        put(page, start)
    }
    fun replaceHead(old: OlderTranscriptPage, page: OlderTranscriptPage) {
        if (old.rows.isEmpty() && page.rows.isEmpty()) return
        keys.removeAll(old.keys.toSet())
        repeat(old.rows.size) { offset ->
            val row = entries.remove(start + offset) ?: return@repeat
            indices.remove(row.message.id)
            indices.remove(row.message.transcriptKey)
            uidIndices.remove(row.message.messageUid)
        }
        start += old.rows.size - page.rows.size
        if (start + page.rows.size == end) lastDay = null
        put(page, start)
    }
    fun extend(page: OlderTranscriptPage, boundary: String) {
        this.boundary = boundary
        if (earliestTime == 0L) earliestTime = page.firstTime
        val at = end
        end += page.rows.size
        put(page, at)
    }
    private fun put(page: OlderTranscriptPage, at: Int) {
        keys.addAll(page.keys)
        if (page.rows.isEmpty()) return
        val latest = page.rows.lastOrNull()?.label
        if (latest != null && (lastDay == null || at + page.rows.size == end)) lastDay = latest
        page.rows.forEachIndexed { index, row ->
            entries[at + index] = row
            indices[row.message.id] = at + index
            indices[row.message.transcriptKey] = at + index
            if (row.message.messageUid.isNotBlank()) uidIndices[row.message.messageUid] = at + index
        }
    }
}

internal data class OlderTranscriptRow(val message: Message, val history: JSONObject?, val group: BubbleGroup, val day: String?, val label: String?,
    val prepared: PreparedMessage?, val tools: Map<String, FoldedToolResult>, val title: String, val answered: Boolean = false, val call: CallTranscriptGroup? = null)

internal class OlderTranscriptPage(val keys: List<String>, val rows: List<OlderTranscriptRow>, val firstTime: Long)

internal class CaptionPage(val from: Long, val before: Long, val textSeam: Long,
    val rows: List<JSONObject>, val preview: OlderTranscriptPage)

internal fun captionWindowBefore(newest: JSONObject, textSeam: Long, previous: Long?): Long = previous
    ?: if (newest.optBoolean("voice_transcripts_truncated")) {
        newest.optLong("_voice_transcripts_before").takeIf { it > 0L } ?: newest.rows("voice_transcripts").mapNotNull { row ->
            (row.optLong("caption_at_ms").takeIf { it > 0 } ?: dev.hermes.android.core.recordedMessageTime(row.opt("created_at"))).takeIf { it > 0 }
        }.minOrNull() ?: textSeam
    } else textSeam

internal fun prepareOlderTranscript(rows: List<JSONObject>, session: String, shared: Boolean, messenger: Boolean,
    seen: (String) -> Boolean, translate: (String) -> String, locale: java.util.Locale, calls: List<CallTranscript> = emptyList(),
    fromTime: Long? = null, beforeTime: Long = 0L, previous: List<Message> = emptyList(), replyNext: Boolean = false): OlderTranscriptPage {
    val keys = LinkedHashSet<String>()
    val selected = rows.filter { row -> historyPageKey(row).let { it.isNotBlank() && !seen(it) && keys.add(it) } }
    val byId = selected.withIndex().associate { (index, row) -> messageRowId(row, index) to row }
    val projected = selected.mapIndexed { index, row -> Message.from(row, index, session, messenger).namedIn(shared) }
    val messages = foldRepeatedFinal(visibleTranscriptMessages(keepTranscriptKeys(projected, previous)))
    val firstTime = rows.firstNotNullOfOrNull { dev.hermes.android.core.recordedMessageTime(it.opt("timestamp")).takeIf { at -> at > 0 } } ?: 0L
    val tools = foldToolResults(selected, messages)
    val titles = toolResultTitles(selected, translate)
    val callRows = groupCallTranscriptEvents(calls).filter { group ->
        val at = group.lines.firstOrNull()?.at ?: 0L
        val key = "call:${group.callId}"
        (at > 0 && at >= (fromTime ?: firstTime) && at < beforeTime && !seen(key)).also { if (it) keys.add(key) }
    }.associateBy { "call:${it.callId}" }
    val renderCalls = callRows.map { (id, group) -> Message(id, "assistant", "", sessionId = session, recordedAt = group.lines.firstOrNull()?.at ?: 0L) }
        .sortedBy(Message::recordedAt)
    val ordered = dev.hermes.android.voice.interleaveCallMessages(messages, renderCalls)
    val base = mergeToolOnlyRuns(ordered.withIndex().filterNot { it.value.id in tools.foldedMessageIds })
    val visible = interleaveLearningNotes(base.map { it.index to it.value }, savedCompactionNotes(selected)).map { IndexedValue(it.first, it.second) }
    val days = messageDayStarts(visible.filter { it.value.displayKind != "learning" }.map { it.value.id to it.value.recordedAt }, locale = locale)
    val labels = dayLabelsForTranscript(visible, days, Message::transcriptKey)
    val groups = bubbleGroups(visible.map { it.value }, days.keys, callRows.keys)
    val answered = answeredOwnMessageIds(messages, replyNext)
    return OlderTranscriptPage(keys.toList(), visible.map { (_, message) ->
        val title = titles[message.id].orEmpty()
        val body = if (message.displayKind == "failed_turn") translate(turnNotice(message.text) ?: message.text) else message.text
        OlderTranscriptRow(message, byId[message.id], groups.getValue(message.id), days[message.id], labels[message.transcriptKey],
            if (message.displayKind == "learning" || message.id in callRows) null else prepareMessage(message, body, title), tools.byCallId, title, message.id in answered, callRows[message.id])
    }, firstTime)
}
