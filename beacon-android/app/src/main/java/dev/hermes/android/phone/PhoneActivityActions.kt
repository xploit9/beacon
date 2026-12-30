package dev.hermes.android.phone

import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

/*
 * 138: what an activity row touched, and how a calendar change is put back. The private activity log keeps only the target id or
 * normalized number and, for calendar undo, the calendar fields the provider needs to restore the event. Message bodies, card
 * details and other secrets never reach it.
 */

internal object PhoneTargetKind {
    const val CalendarEvent = "calendar_event"
    const val Call = "call"
    const val Message = "message"
}

internal object PhoneUndoKind {
    const val CalendarCreate = "calendar_create"
    const val CalendarUpdate = "calendar_update"
    const val CalendarDelete = "calendar_delete"
}

internal data class PhoneActivityTarget(val kind: String, val value: String)

/** [event] is the event before an update or delete; a create needs only its new [eventId]. */
internal data class PhoneUndo(val kind: String, val eventId: Long = 0L, val event: EventInfo? = null)

internal const val PHONE_UNDO_WINDOW_MS = 10 * 60 * 1000L

/** An undo is offered once, for a done calendar change, from its own stamp until ten minutes have passed. */
internal fun phoneUndoAvailable(entry: PhoneActivityEntry, now: Long): Boolean =
    entry.undo != null && !entry.undone && entry.outcome == "done" && entry.at > 0 && now >= entry.at && now - entry.at < PHONE_UNDO_WINDOW_MS

internal fun phoneActivityTargetJson(target: PhoneActivityTarget): JSONObject =
    JSONObject().put("kind", target.kind).put("value", target.value.take(40))

internal fun phoneActivityTargetFrom(value: JSONObject?): PhoneActivityTarget? {
    if (value == null) return null
    val kind = value.optString("kind")
    if (kind !in setOf(PhoneTargetKind.CalendarEvent, PhoneTargetKind.Call, PhoneTargetKind.Message)) return null
    val raw = (value.opt("value") as? String)?.filterNot(Char::isISOControl)?.trim() ?: return null
    val limit = if (kind == PhoneTargetKind.CalendarEvent) 24 else 40
    val text = raw.take(limit)
    if (text.isBlank()) return null
    if (kind == PhoneTargetKind.CalendarEvent && text.toLongOrNull() == null) return null
    return PhoneActivityTarget(kind, text)
}

internal fun phoneUndoJson(undo: PhoneUndo): JSONObject = JSONObject().put("kind", undo.kind).apply {
    if (undo.eventId > 0) put("event_id", undo.eventId)
    undo.event?.let { put("event", eventJson(it)) }
}

private fun eventJson(event: EventInfo): JSONObject = JSONObject()
    .put("id", event.id).put("calendar_id", event.calendarId).put("title", event.title.take(PhoneLimits.TITLE))
    .put("start", event.startMillis).put("end", event.endMillis).put("all_day", event.allDay)
    .put("location", event.location.take(PhoneLimits.LOCATION)).put("notes", event.notes.take(PhoneLimits.NOTES))
    .put("alerts", JSONArray(event.alertMinutes.take(PhoneLimits.ALERTS))).put("repeating", event.repeating)

private fun eventFrom(value: JSONObject?): EventInfo? {
    if (value == null) return null
    val id = value.optLong("id", 0L).takeIf { it > 0 } ?: return null
    val calendarId = value.optLong("calendar_id", 0L).takeIf { it > 0 } ?: return null
    val start = value.optLong("start", 0L).takeIf { it > 0 } ?: return null
    val end = value.optLong("end", 0L).takeIf { it >= start } ?: return null
    val title = (value.opt("title") as? String)?.filterNot(Char::isISOControl)?.take(PhoneLimits.TITLE).orEmpty()
    val location = (value.opt("location") as? String)?.filterNot(Char::isISOControl)?.take(PhoneLimits.LOCATION).orEmpty()
    val notes = (value.opt("notes") as? String)?.take(PhoneLimits.NOTES).orEmpty()
    val alerts = value.optJSONArray("alerts")?.let { rows -> (0 until minOf(rows.length(), PhoneLimits.ALERTS)).map { rows.optInt(it) } }.orEmpty()
    return EventInfo(id, calendarId, title, start, end, value.optBoolean("all_day"), location, notes, alerts, value.optBoolean("repeating"))
}

internal fun phoneUndoFrom(value: JSONObject?): PhoneUndo? {
    if (value == null) return null
    val kind = value.optString("kind")
    if (kind !in setOf(PhoneUndoKind.CalendarCreate, PhoneUndoKind.CalendarUpdate, PhoneUndoKind.CalendarDelete)) return null
    val eventId = value.optLong("event_id", 0L).takeIf { it > 0 } ?: 0L
    val event = eventFrom(value.optJSONObject("event"))
    return when (kind) {
        PhoneUndoKind.CalendarCreate -> eventId.takeIf { it > 0 }?.let { PhoneUndo(kind, it) }
        PhoneUndoKind.CalendarUpdate -> if (eventId > 0 && event != null) PhoneUndo(kind, eventId, event) else null
        else -> if (eventId > 0 && event != null && !event.repeating) PhoneUndo(kind, eventId, event) else null
    }
}

private fun restorePatch(event: EventInfo, zone: ZoneId): EventPatch = if (event.repeating) {
    EventPatch(title = event.title, location = event.location, notes = event.notes, alertMinutes = event.alertMinutes)
} else {
    EventPatch(title = event.title, startMillis = event.startMillis, endMillis = event.endMillis, allDay = event.allDay,
        timeZone = if (event.allDay) "UTC" else zone.id, location = event.location, notes = event.notes, alertMinutes = event.alertMinutes)
}

/** Puts a calendar change back through the same provider; false when expired, already undone, or the event cannot be restored. */
internal fun undoPhoneActivity(entry: PhoneActivityEntry, calendar: CalendarBackend, log: PhoneLog, zone: ZoneId, now: Long): Boolean {
    val undo = entry.undo ?: return false
    if (!phoneUndoAvailable(entry, now)) return false
    // Claim before touching the provider: two quick taps cannot both apply the same change.
    if (!log.claimUndo(entry)) return false
    val done = try {
        when (undo.kind) {
            PhoneUndoKind.CalendarCreate -> calendar.delete(undo.eventId)
            PhoneUndoKind.CalendarUpdate -> {
                val old = undo.event
                if (old == null || calendar.event(undo.eventId) == null) false else { calendar.update(undo.eventId, restorePatch(old, zone)); true }
            }
            PhoneUndoKind.CalendarDelete -> {
                val old = undo.event
                if (old == null || old.repeating) false else {
                    calendar.insert(NewEvent(old.calendarId, old.title, old.startMillis, old.endMillis, old.allDay,
                        if (old.allDay) "UTC" else zone.id, old.location.takeIf { it.isNotBlank() }, old.notes.takeIf { it.isNotBlank() }, old.alertMinutes))
                    true
                }
            }
            else -> false
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        log.releaseUndo(entry)
        throw cancelled
    } catch (_: Exception) {
        false
    }
    if (!done) log.releaseUndo(entry)
    return done
}

/** The Settings screen's undo, on the provider and the private log this process uses. */
internal suspend fun undoPhoneActivity(context: Context, entry: PhoneActivityEntry): Boolean = withContext(Dispatchers.IO) {
    undoPhoneActivity(entry, CalendarProviderBackend(context.applicationContext), PhoneActivityLog.of(context), ZoneId.systemDefault(), System.currentTimeMillis())
}

/**
 * Opens what the row touched through an explicit allow-list of intents; nothing from the log is treated as an arbitrary URI or component.
 * Missing apps or handlers return false so the row never crashes.
 */
internal fun openPhoneActivityTarget(context: Context, entry: PhoneActivityEntry): Boolean {
    val target = entry.target ?: return false
    if (entry.undone) return false
    val intent = when (target.kind) {
        PhoneTargetKind.CalendarEvent -> Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, target.value.toLongOrNull() ?: return false))
        PhoneTargetKind.Call -> Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", target.value, null))
        PhoneTargetKind.Message -> Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", target.value, null))
        else -> return false
    }
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent); true }.getOrDefault(false)
}
