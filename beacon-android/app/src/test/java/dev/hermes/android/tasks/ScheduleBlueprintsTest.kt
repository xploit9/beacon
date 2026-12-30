package dev.hermes.android.tasks

import dev.hermes.android.core.json
import dev.hermes.android.ui.scheduleCardClock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** Idea 236: Hermes' own automations as the cards under Create schedule, and the fill a card hands the form. */
class ScheduleBlueprintsTest {

    /** One card exactly as Hermes' own `GET /api/cron/blueprints` sends it: `blueprint_catalog_entry` plus `blueprint_prefill`. */
    private fun card(key: String, title: String, human: String, schedule: String, prompt: String) = json(
        "key" to key, "title" to title, "scheduleHuman" to human, "source" to "builtin",
        "prefill" to json("name" to title, "prompt" to prompt, "schedule" to schedule, "deliver" to "origin"),
    )

    @Test fun aBlueprintCardFillsCreateSchedule() {
        val briefing = card("morning-brief", "Morning briefing", "daily at 08:00", "0 8 * * *", "Summarise my day and the news I follow.")
        val cards = blueprintCards(json("blueprints" to JSONArray(listOf(briefing))))
        assertEquals(1, cards.size)
        assertEquals("Hermes' own key names the card", "morning-brief", cards[0].key)
        assertEquals("Morning briefing", cards[0].title)
        fun timing(card: BlueprintCard, phone: String) = scheduleCardClock(scheduleObject(blueprintSchedule(card)), card.runs, "Asia/Dubai", java.time.ZoneId.of(phone), java.time.Instant.parse("2026-12-15T04:00:00Z"), ScheduleFormat(is24Hour = true, locale = java.util.Locale.US)).words("{0} ({1})")
        assertEquals("The timing reads as the schedules below it", "Every day at 08:00", timing(cards[0], "Asia/Dubai"))
        assertEquals("on the phone's own clock", "Every day at 04:00", timing(cards[0], "UTC"))
        assertEquals("only what Beacon cannot describe stays in Hermes' words", "at sunrise", timing(BlueprintCard("a", "A", "at sunrise", null), "Asia/Dubai"))
        val mail = blueprintCards(json("blueprints" to JSONArray(listOf(card("important-mail", "Important-mail monitor", "every 30 minutes", "*/30 * * * *", "Check my mail."))))).single()
        assertEquals("a cron the form has no mode for is still said in Beacon's words", "Every 30 minutes", timing(mail, "UTC"))
        // What the form opens with: the blueprint's name, instruction and delivery.
        assertEquals(mapOf("name" to "Morning briefing", "prompt" to "Summarise my day and the news I follow.", "deliver" to "phone"),
            blueprintFormWords(cards[0], phone = true))
        assertEquals("no Beacon chat listed", "local", blueprintFormWords(cards[0], phone = false)["deliver"])
        // And the timing is a schedule the builder really offers, not a string it cannot read.
        val state = parseScheduleString(blueprintSchedule(cards[0]))
        assertEquals(ScheduleMode.Daily, state.mode)
        assertEquals(8, state.hour)
        assertEquals(0, state.minute)
        assertEquals("An untouched save keeps Hermes' own cron", "0 8 * * *", scheduleToSave(state, blueprintSchedule(cards[0])))
        val seed = state.formSeed(LocalDate.of(2026, 12, 15))
        assertEquals("Daily", seed["_schedule_mode"])
        assertEquals(8, seed["_hour"])
    }

    @Test fun aScheduleThePhoneAddedDeliversToTheBeaconChatByName() {
        fun job(platform: String) = json("deliver" to "origin", "origin" to json("platform" to platform, "chat_id" to platform))
        assertEquals("phone", scheduleDeliver(job("phone")))
        assertEquals("made in another chat", "origin", scheduleDeliver(job("telegram")))
        assertEquals("local", scheduleDeliver(json()))
        assertEquals("before Hermes' list is read", "Beacon chat", deliveryNames(emptyList())["phone"])
    }

    @Test fun everyTimingHermesShipsIsOneTheBuilderReads() {
        // The cron shapes in Hermes' catalogue (cron/blueprint_catalog.py): a daily time, weekdays, one day, a step and a window. The
        // picker has no step-minute or hour-range mode, so those two open Custom holding Hermes' own cron instead of a wrong guess.
        val schedules = mapOf("0 8 * * *" to ScheduleMode.Daily, "0 9 * * 1-5" to ScheduleMode.Weekly, "0 18 * * 0" to ScheduleMode.Weekly,
            "*/30 * * * *" to ScheduleMode.Custom, "0 9-17/1 * * 1-5" to ScheduleMode.Custom)
        schedules.forEach { (schedule, mode) -> assertEquals(schedule, mode, parseScheduleString(schedule).mode) }
        // A shape the picker keeps verbatim survives an untouched save exactly: the owner never sees Beacon's words for it.
        listOf("*/30 * * * *", "0 9-17/1 * * 1-5").forEach { cron -> assertEquals(cron, scheduleToSave(parseScheduleString(cron), cron)) }
    }

    @Test fun aCardWithoutAFillStillOpensTheFormUnderItsOwnName() {
        // competitor-watch needs a topic before it can fill anything; the card is still Hermes' routine, so it keeps its title.
        val unfilled = json("key" to "competitor-watch", "title" to "Competitor news watch", "scheduleHuman" to "monday at 09:00", "prefill" to JSONObject.NULL)
        val cards = blueprintCards(json("blueprints" to JSONArray(listOf(unfilled))))
        assertEquals(1, cards.size)
        assertNull(cards[0].fill)
        assertEquals(mapOf("name" to "Competitor news watch"), blueprintFormWords(cards[0], phone = true))
        assertEquals("", blueprintSchedule(cards[0]))
    }

    @Test fun aRowThatIsNotACardIsNotShown() {
        val rows = JSONArray(listOf(json("key" to "", "title" to "No key"), json("key" to "no-title", "title" to " "), json("title" to "No key at all")))
        assertTrue(blueprintCards(json("blueprints" to rows)).isEmpty())
        assertTrue("No answer yet means no strip", blueprintCards(null).isEmpty())
        assertTrue("A failed read sends no list", blueprintCards(json("_error" to "Couldn't load")).isEmpty())
        assertFalse(blueprintCards(json("blueprints" to JSONArray(listOf(card("a", "A", "daily", "0 8 * * *", "Do A."))))).isEmpty())
    }
}
