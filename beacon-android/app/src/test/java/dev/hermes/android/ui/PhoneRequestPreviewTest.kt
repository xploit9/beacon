package dev.hermes.android.ui

import dev.hermes.android.phone.PhoneCard
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.phone.PhoneRequestPreviewModel
import dev.hermes.android.phone.phoneRequestPreview
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

class PhoneRequestPreviewTest {
    @Test fun calendarAlarmAndContactRequestsGetTheirOwnTargetPreview() {
        val start = Instant.parse("2026-11-04T15:00:00Z").toEpochMilli()
        val calendar = phoneRequestPreview("phone_calendar_create",
            JSONObject().put("title", "Dentist").put("start", "2026-11-04T15:00:00"),
            PhoneCard(listOf(PhoneLine("Add '{0}' {1}", listOf("Dentist", "Wed 4 Nov 3:00 PM"))), eventStartMillis = start),
            ZoneId.of("UTC"), Locale.US) as PhoneRequestPreviewModel.Calendar
        assertEquals("4", calendar.day)
        assertEquals("Nov", calendar.month)
        assertTrue(calendar.time.contains("3:00"))
        val reminder = phoneRequestPreview("phone_reminder_create",
            JSONObject().put("title", "Call the dentist").put("at", "2026-11-04T15:00:00"),
            PhoneCard(listOf(PhoneLine("Remind me to {0}", listOf("Call the dentist"))), eventStartMillis = start),
            ZoneId.of("UTC"), Locale.US) as PhoneRequestPreviewModel.Calendar
        assertEquals("4", reminder.day)
        assertEquals("Nov", reminder.month)
        assertTrue(reminder.time.contains("3:00"))
        assertEquals("A raw argument is not parsed a second way",
            PhoneRequestPreviewModel.None,
            phoneRequestPreview("phone_calendar_create", JSONObject().put("start", "2026-11-04T15:00:00"),
                PhoneCard(listOf(PhoneLine("Add '{0}'", listOf("Dentist")))), ZoneId.of("UTC"), Locale.US))

        val alarm = phoneRequestPreview("phone_alarm_set", JSONObject().put("hour", 9).put("minute", 30),
            PhoneCard(listOf(PhoneLine("Set an alarm for {0}", listOf("9:30 AM")))),
            ZoneId.of("UTC"), Locale.US) as PhoneRequestPreviewModel.Alarm
        assertTrue(alarm.time.contains("9:30"))

        val name = "Maya Chen"
        val contact = phoneRequestPreview("phone_call", JSONObject().put("number", "+15550100"),
            PhoneCard(listOf(PhoneLine("Call {0}", listOf(name))), target = "+15550100",
                headline = PhoneLine("Call {0}", listOf(name)), savedContact = true),
            ZoneId.of("UTC"), Locale.US) as PhoneRequestPreviewModel.Contact
        assertEquals("M", contact.initial)
        assertEquals(name, contact.name)
        assertEquals(PhoneRequestPreviewModel.None, phoneRequestPreview("phone_timer_set", JSONObject(), PhoneCard(listOf(PhoneLine("Timer"))),
            ZoneId.of("UTC"), Locale.US))
    }

    @Test fun deleteAndTitleOnlyUpdatePreviewThePreparedEventDate() {
        val start = Instant.parse("2026-11-04T15:00:00Z").toEpochMilli()
        val card = PhoneCard(listOf(PhoneLine("Delete '{0}'", listOf("Dentist"))), eventStartMillis = start)
        val delete = phoneRequestPreview("phone_calendar_delete", JSONObject().put("id", "5"), card,
            ZoneId.of("UTC"), Locale.US) as PhoneRequestPreviewModel.Calendar
        assertEquals("4", delete.day)
        assertEquals("Nov", delete.month)
        assertTrue(delete.time.contains("3:00"))
        val update = phoneRequestPreview("phone_calendar_update", JSONObject().put("id", "5").put("title", "Doctor"), card,
            ZoneId.of("UTC"), Locale.US) as PhoneRequestPreviewModel.Calendar
        assertEquals("4", update.day)
        assertEquals("Nov", update.month)
        assertTrue(update.time.contains("3:00"))
        val allDayStart = LocalDate.of(2026, 11, 4).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val allDay = phoneRequestPreview("phone_calendar_delete", JSONObject().put("id", "5"),
            card.copy(eventStartMillis = allDayStart, eventAllDay = true), ZoneId.of("America/New_York"), Locale.US) as PhoneRequestPreviewModel.Calendar
        assertEquals("4", allDay.day)
        assertEquals("Nov", allDay.month)
        assertEquals("", allDay.time)
    }
}
