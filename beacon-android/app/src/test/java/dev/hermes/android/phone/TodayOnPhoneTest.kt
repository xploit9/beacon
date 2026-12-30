package dev.hermes.android.phone

import dev.hermes.android.data.AgentPhoneActivity
import dev.hermes.android.ui.TodayEntry
import dev.hermes.android.ui.TodaySource
import dev.hermes.android.ui.mergeTodayOnPhone
import dev.hermes.android.ui.filterAgentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** 157: the phone's own activity and the agent phone's log become one day-ordered timeline. */
class TodayOnPhoneTest {
    private val utc = ZoneId.of("UTC")
    private fun at(day: Int, hour: Int, minute: Int = 0) = ZonedDateTime.of(2025, 11, day, hour, minute, 0, 0, utc).toInstant().toEpochMilli()
    private fun phone(time: Long, tool: String = "phone_timer_set", line: PhoneLine = PhoneLine("Start a timer for {0}", listOf("5 min")), origin: PhoneOrigin = PhoneOrigin.Hermes) =
        PhoneActivityEntry(time, origin, tool, line, "done")
    private fun agent(time: Long, seq: Long, action: String = "tap", app: String = "Kanto", label: String = "Pay") =
        AgentPhoneActivity(time, app, action, label, approved = true, outcome = "done", seq = seq)

    @Test fun mergingOrdersBothLogsNewestFirstAndTiesKeepAStableOrder() {
        val phoneEntries = listOf(phone(2_000L), phone(1_000L), phone(2_000L, tool = "phone_alarm_set"))
        val agentRows = listOf(agent(3_000L, 3), agent(2_000L, 1), agent(2_000L, 2))
        val merged = mergeTodayOnPhone(phoneEntries, agentRows)
        assertEquals(listOf(3_000L, 2_000L, 2_000L, 2_000L, 2_000L, 1_000L), merged.map { it.at })
        fun label(item: TodayEntry) = when (item.source) {
            TodaySource.Phone -> "phone:" + item.phone?.tool
            TodaySource.AgentPhone -> "agent:" + item.agent?.seq
        }
        assertEquals(listOf("agent:3", "phone:phone_timer_set", "phone:phone_alarm_set", "agent:2", "agent:1", "phone:phone_timer_set"), merged.map(::label))
        assertTrue("every input row appears once", merged.size == phoneEntries.size + agentRows.size)
        assertTrue(mergeTodayOnPhone(emptyList(), emptyList()).isEmpty())
    }

    @Test fun theTimelineGroupsByLocalDayNewestFirstAndKeepsEveryEntry() {
        val phoneEntries = listOf(phone(at(4, 10)), phone(at(3, 22), origin = PhoneOrigin.LiveCall), phone(at(4, 12), tool = "phone_contacts_search"))
        val agentRows = listOf(agent(at(4, 12), 5), agent(at(2, 9), 4), agent(at(4, 10), 1))
        val days = groupActivityByDay(mergeTodayOnPhone(phoneEntries, agentRows), utc) { it.at }
        assertEquals(listOf(LocalDate.of(2025, 11, 4), LocalDate.of(2025, 11, 3), LocalDate.of(2025, 11, 2)), days.map { it.day })
        assertEquals(listOf(4, 1, 1), days.map { it.entries.size })
        assertEquals(phoneEntries.size + agentRows.size, days.sumOf { it.entries.size })
        val day4 = days.first().entries
        assertEquals(TodaySource.Phone to "phone_contacts_search", day4[0].source to day4[0].phone?.tool)
        assertEquals(TodaySource.AgentPhone to 5L, day4[1].source to day4[1].agent?.seq)
        assertEquals(TodaySource.Phone to "phone_timer_set", day4[2].source to day4[2].phone?.tool)
        assertEquals(TodaySource.AgentPhone to 1L, day4[3].source to day4[3].agent?.seq)
        assertTrue(groupActivityByDay(mergeTodayOnPhone(emptyList(), emptyList()), utc) { it.at }.isEmpty())
        // 23:30 UTC is already the next day in Riyadh (UTC+3), and still the same day in UTC.
        val late = agent(at(4, 23, 30), 9)
        assertEquals(LocalDate.of(2025, 11, 5), groupActivityByDay(mergeTodayOnPhone(emptyList(), listOf(late)), ZoneId.of("Asia/Riyadh")) { it.at }.single().day)
        assertEquals(LocalDate.of(2025, 11, 4), groupActivityByDay(mergeTodayOnPhone(emptyList(), listOf(late)), utc) { it.at }.single().day)
        assertEquals("the timezone does not drop or duplicate entries", 2, groupActivityByDay(mergeTodayOnPhone(listOf(phone(at(4, 23, 30))), listOf(late)), ZoneId.of("Asia/Riyadh")) { it.at }.sumOf { it.entries.size })
    }

    @Test fun onePagedTimelineCombinesBothSources() {
        val phoneEntries = (1..15).map { phone(1_000L * it) }
        val agentRows = (1..15).map { agent(1_500L * it, it.toLong()) }
        val merged = mergeTodayOnPhone(phoneEntries, agentRows)
        assertEquals(30, merged.size)
        val first = activityPage(merged, 1)
        assertEquals(ACTIVITY_PAGE, first.size)
        assertEquals(setOf(TodaySource.Phone, TodaySource.AgentPhone), first.map { it.source }.toSet())
        assertEquals(30, activityPage(merged, 2).size)
    }

    @Test fun todaySearchMatchesPhoneAndAgentRowsAndPhoneOnlyFiltersHideAgents() {
        val dentist = phone(at(4, 10), tool = "phone_calendar_create", line = PhoneLine("Add '{0}'", listOf("Dentist")))
        val call = phone(at(4, 9), tool = "phone_call", line = PhoneLine("Call {0}", listOf("Mona")))
        val phoneEntries = listOf(dentist, call)
        val agents = listOf(
            agent(at(4, 11), 2, app = "Kanto", label = "Pay"),
            agent(at(4, 11), 1, app = "Kanto", label = "Dentist"),
        )
        val phoneText: (PhoneLine) -> String = PhoneLine::text
        val agentText: (dev.hermes.android.data.AgentPhoneActivity) -> String = { "Tapped ${it.label} at ${it.app}" }
        fun visible(filter: PhoneActivityFilter) = filterActivity(phoneEntries, filter, phoneText) to filterAgentActivity(agents, filter, agentText)

        val dentistFilter = PhoneActivityFilter(query = "dentist")
        val (phoneMatches, agentMatches) = visible(dentistFilter)
        assertEquals(listOf(dentist), phoneMatches)
        assertEquals(listOf(1L), agentMatches.map { it.seq })
        assertEquals("both sources survive the same search", listOf(TodaySource.AgentPhone, TodaySource.Phone),
            groupActivityByDay(mergeTodayOnPhone(phoneMatches, agentMatches), utc) { it.at }.single().entries.map { it.source })

        val (noPhone, kantoAgents) = visible(PhoneActivityFilter(query = "kanto"))
        assertTrue("the search applies to the agent row too", noPhone.isEmpty())
        assertEquals(listOf(2L, 1L), kantoAgents.sortedByDescending { it.seq }.map { it.seq })
        val (noPhone2, noAgents) = visible(PhoneActivityFilter(query = "zzz"))
        assertTrue(noPhone2.isEmpty() && noAgents.isEmpty())
        assertTrue(groupActivityByDay(mergeTodayOnPhone(noPhone2, noAgents), utc) { it.at }.isEmpty())

        for (filter in listOf(PhoneActivityFilter(capability = PhoneCapability.Calendar), PhoneActivityFilter(result = PhoneResult.Done), PhoneActivityFilter(origin = PhoneOrigin.Hermes))) {
            assertEquals("phone-only filters hide every agent row", emptyList<Long>(), filterAgentActivity(agents, filter, agentText).map { it.seq })
        }
        assertEquals("Type still narrows phone rows", listOf(dentist), visible(PhoneActivityFilter(capability = PhoneCapability.Calendar)).first)
        assertEquals("Result still narrows phone rows", listOf(dentist, call), visible(PhoneActivityFilter(result = PhoneResult.Done)).first)
        assertEquals("Asked by still narrows phone rows", listOf(dentist, call), visible(PhoneActivityFilter(origin = PhoneOrigin.Hermes)).first)

        val german = agents.filter { it.seq == 1L }.map { it.copy(app = "Kanto", label = "Bestellung") }
        val germanText: (dev.hermes.android.data.AgentPhoneActivity) -> String = { "Tippte ${it.label} bei ${it.app}" }
        assertEquals(listOf(1L), filterAgentActivity(german.take(1), PhoneActivityFilter(query = "bestellung"), germanText).map { it.seq })
        assertTrue("the English template is not searched when a localized row is shown", filterAgentActivity(german.take(1), PhoneActivityFilter(query = "tapped"), germanText).isEmpty())
    }
}
