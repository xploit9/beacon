package dev.hermes.android.data

import dev.hermes.android.core.*
import dev.hermes.android.voice.CallTranscript
import org.json.JSONObject

internal fun archivedVoiceTranscripts(scope: Scope, archive: JSONObject): List<CallTranscript> {
    require(archive.string("session_id") == scope.session && archive.string("profile") == scope.profile) { "Voice history belongs to another native scope" }
    return archive.rows("events").mapNotNull { row ->
        require(row.string("session_id") == scope.session) { "Voice history row belongs to another session" }
        CallTranscript.from(row, scope.session, row.string("call_id"))
    }
}

internal fun withKeptVoiceTranscripts(archive: List<CallTranscript>, live: List<CallTranscript>, kept: List<CallTranscript>, messageIds: Set<String>): List<CallTranscript> {
    if (kept.isEmpty()) return mergeVoiceTranscripts(archive, live, messageIds)
    val confirmed = archive.filter { it.final }.mapTo(HashSet()) { it.eventId }
    return mergeVoiceTranscripts(archive, live + kept.filterNot { it.eventId in confirmed }, messageIds)
}

private val CallTranscript.historySlot: String
    get() = if (turnId.isBlank()) eventId else "${eventId.substringBeforeLast(':')}:$turnId"

internal fun mergeVoiceTranscripts(archived: List<CallTranscript>, live: List<CallTranscript>, messageIds: Set<String>): List<CallTranscript> {
    val merged = linkedMapOf<String, CallTranscript>()
    val archivedIds = archived.map { it.eventId }.toSet()
    val archivedSlots = archived.distinctBy { it.eventId }.groupingBy { it.historySlot }.eachCount()
    val liveIds = live.map { it.eventId }.toSet()
    for (event in archived + live) {
        val slot = event.historySlot
        // Older archives collapsed provider items into a role/turn slot. Explicit saved IDs and typed lines keep their own slots.
        val legacyOverlap = event.eventId !in archivedIds && event.eventId.substringAfterLast(':').startsWith("provider-") &&
            slot !in liveIds && archivedSlots[slot] == 1 && merged[slot]?.eventId == slot
        val key = if (legacyOverlap && event.eventId !in merged) slot else event.eventId
        val previous = merged[key]
        if (previous?.final == true && !event.final) continue
        val saved = previous?.takeIf { key in archivedIds }
        val timed = event.copy(at = saved?.at?.takeIf { it > 0 } ?: event.at.takeIf { it > 0 } ?: previous?.at ?: 0,
            turnId = saved?.turnId?.takeIf { it.isNotBlank() } ?: event.turnId)
        merged[key] = if (timed.interrupted && !timed.final) timed.copy(text = "", final = true) else timed
    }
    return merged.filter { (key, event) -> event.text.isNotBlank() && key !in messageIds && event.eventId !in messageIds && (event.messageId.isBlank() || event.messageId !in messageIds) }.values.toList()
}
