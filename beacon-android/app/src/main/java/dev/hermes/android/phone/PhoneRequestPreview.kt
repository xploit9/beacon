package dev.hermes.android.phone

import org.json.JSONObject
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

sealed interface PhoneRequestPreviewModel {
    data class Calendar(val day: String, val month: String, val time: String) : PhoneRequestPreviewModel
    data class Alarm(val time: String) : PhoneRequestPreviewModel
    data class Contact(val initial: String, val name: String) : PhoneRequestPreviewModel
    data object None : PhoneRequestPreviewModel
}

internal fun phoneRequestPreview(
    tool: String, args: JSONObject, card: PhoneCard,
    zone: ZoneId = ZoneId.systemDefault(), locale: Locale,
): PhoneRequestPreviewModel {
    if (tool in setOf("phone_calendar_create", "phone_calendar_update", "phone_calendar_delete", "phone_reminder_create")) {
        card.eventStartMillis?.let { millis ->
            val date = if (card.eventAllDay) PhoneTime.utcDate(millis) else java.time.Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
            return PhoneRequestPreviewModel.Calendar(
                day = date.dayOfMonth.toString(),
                month = DateTimeFormatter.ofPattern("MMM", locale).format(date),
                time = if (card.eventAllDay) "" else PhoneTime.clock(millis, zone, locale),
            )
        }
    }
    if (tool == "phone_alarm_set" && args.has("hour") && args.has("minute")) {
        val hour = args.optInt("hour", -1)
        val minute = args.optInt("minute", -1)
        if (hour in 0..23 && minute in 0..59) return PhoneRequestPreviewModel.Alarm(PhoneTime.time(hour, minute, locale))
    }
    if (tool == "phone_call" && card.savedContact) {
        val name = card.headline.args.firstOrNull()?.trim()?.takeIf(String::isNotBlank)
        if (name != null) {
            val initial = name.firstOrNull { it.isLetter() }?.uppercaseChar()?.toString() ?: "#"
            return PhoneRequestPreviewModel.Contact(initial, name)
        }
    }
    return PhoneRequestPreviewModel.None
}

/** The preview as the approval event's phone_card carries it to a live call card. */
internal fun PhoneRequestPreviewModel.toJson(): JSONObject = when (this) {
    is PhoneRequestPreviewModel.Calendar -> JSONObject().put("kind", "calendar").put("day", day).put("month", month).put("time", time)
    is PhoneRequestPreviewModel.Alarm -> JSONObject().put("kind", "alarm").put("time", time)
    is PhoneRequestPreviewModel.Contact -> JSONObject().put("kind", "contact").put("initial", initial).put("name", name)
    PhoneRequestPreviewModel.None -> JSONObject()
}

internal fun phoneRequestPreviewFromJson(value: JSONObject?): PhoneRequestPreviewModel {
    if (value == null) return PhoneRequestPreviewModel.None
    return when (value.optString("kind")) {
        "calendar" -> PhoneRequestPreviewModel.Calendar(value.optString("day").take(20), value.optString("month").take(20), value.optString("time").take(40))
        "alarm" -> PhoneRequestPreviewModel.Alarm(value.optString("time").take(40))
        "contact" -> PhoneRequestPreviewModel.Contact(value.optString("initial").take(2), value.optString("name").take(120))
        else -> PhoneRequestPreviewModel.None
    }
}
