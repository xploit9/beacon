package dev.hermes.android.ui

import androidx.compose.ui.graphics.Color
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.HISTORY_CALENDAR_PATH
import dev.hermes.android.data.ScreenCache
import dev.hermes.android.data.historyCalendarRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/** Row 426: the chat calendar counts, shades and picks History's own rows by day. */
class HistoryCalendarTest {
    private val zone = ZoneId.of("Asia/Qatar")
    private val today = LocalDate.of(2026, 12, 23)
    private fun seconds(day: LocalDate, hour: Int = 12, zone: ZoneId = this.zone) = day.atTime(hour, 0).atZone(zone).toEpochSecond().toDouble()
    private fun chat(id: String, began: LocalDate, used: LocalDate = began, profile: String = "default", source: String = "android") =
        json("session_id" to id, "title" to "Chat $id", "profile" to profile, "source" to source, "message_count" to 2, "started_at" to seconds(began, 9), "last_active" to seconds(used, 10))
    private fun record(rows: List<JSONObject>, readTo: Map<String, Double> = mapOf("default" to 0.0), failed: List<String> = emptyList(), prior: JSONObject? = null, on: LocalDate = today) =
        historyCalendarRecord(prior, rows, readTo, failed, seconds(on, 15).toLong() * 1000)
    private fun read(day: LocalDate, record: JSONObject?, vararg profiles: String = arrayOf("default"), now: LocalDate = today) = historyDayRead(day, record, profiles.toList(), now, zone)

    @Test fun ninetyOneDaysOfHistoryRowsMapToFiveShadeSteps() {
        val days = historyCalendarWeeks(today, DayOfWeek.MONDAY).flatten()
        assertEquals(91, days.size)
        assertEquals(91, days.toSet().size)
        assertTrue("this week is the last one", today in days.takeLast(7))
        // 0 to 8 chats a day, each in one day.
        val rows = days.flatMapIndexed { index, day -> List(index % 9) { chat("$index-$it", day) } }
        val counts = historyDayCounts(rows, zone)
        days.forEachIndexed { index, day -> assertEquals(index % 9, counts[day] ?: 0) }
        val shades = days.map { historyDayShade(counts[it] ?: 0, counts.values.max()) }
        assertEquals(setOf(0, 1, 2, 3, 4), shades.toSet())
        assertEquals(listOf(0, 1, 1, 2, 2, 3, 3, 4, 4), shades.take(9))
        assertEquals("a quiet quarter still shades its busiest day fully", 4, historyDayShade(1, 1))
        assertEquals("one chat beside a very busy day is still seen", 1, historyDayShade(1, 400))
    }

    @Test fun theWeekStartsOnTheLocalesFirstDay() {
        for (first in listOf(DayOfWeek.MONDAY, DayOfWeek.SUNDAY, DayOfWeek.SATURDAY)) {
            val weeks = historyCalendarWeeks(today, first)
            assertEquals(13, weeks.size)
            assertTrue(weeks.all { it.size == 7 && it.first().dayOfWeek == first })
            assertTrue(today in weeks.last())
        }
        assertEquals("a week that starts today holds today first", today, historyCalendarWeeks(today, today.dayOfWeek).last().first())
    }

    @Test fun aChatIsOnTheDayItBeganAndTheDayItWasLastUsed() {
        val tuesday = LocalDate.of(2026, 12, 15); val thursday = LocalDate.of(2026, 12, 17)
        assertEquals(setOf(tuesday, thursday), historyRowDays(chat("a", tuesday, thursday), zone))
        assertEquals("one day is one chat, not two", mapOf(tuesday to 1), historyDayCounts(listOf(chat("a", tuesday)), zone))
        assertEquals("no time, no day", emptySet<LocalDate>(), historyRowDays(json("session_id" to "a", "started_at" to JSONObject.NULL), zone))
    }

    @Test fun daysFollowThePhonesTimeZoneAndAClockChange() {
        val late = LocalDateTime.of(2026, 12, 16, 22, 30).atZone(ZoneId.of("UTC")).toEpochSecond()
        val row = json("session_id" to "a", "last_active" to late.toDouble())
        assertEquals(setOf(LocalDate.of(2026, 12, 16)), historyRowDays(row, ZoneId.of("UTC")))
        assertEquals(setOf(LocalDate.of(2026, 12, 17)), historyRowDays(row, zone))
        // Berlin's 25 October 2026 has 25 hours: its first and its last minute are the same day.
        val berlin = ZoneId.of("Europe/Berlin"); val change = LocalDate.of(2026, 10, 25)
        val start = change.atStartOfDay(berlin).toEpochSecond()
        assertEquals(setOf(change), historyRowDays(json("started_at" to start.toDouble(), "last_active" to (start + 25 * 3600 - 60).toDouble()), berlin))
        assertEquals(setOf(change.plusDays(1)), historyRowDays(json("last_active" to (start + 25 * 3600).toDouble()), berlin))
    }

    @Test fun theCountIsTheRowsTheDayShows() {
        val day = LocalDate.of(2026, 12, 1)
        val live = listOf(chat("today", today), chat("both", day, today).put("title", "New title"))
        val saved = record(listOf(chat("both", day).put("title", "Old title"), chat("old", day), chat("beacon", day), chat("thread", day, source = "beacon-thread")))
        val rows = historyRows(historyCalendarRows(live, saved, HistoryOrder.Recent, "default"), HistoryView.All, HistoryOrder.Recent, "default", "default", "beacon")
        val shown = rows.filter { day in historyRowDays(it, zone) }
        assertEquals("the assistant's own chat is no History row", setOf("both", "old", "thread"), shown.map(::sessionRowId).toSet())
        assertEquals(shown.size, historyDayCounts(rows, zone)[day])
        assertEquals("the list's own row is the newest word on a chat", "New title", shown.first { sessionRowId(it) == "both" }.string("title"))
        assertEquals("newest first", listOf("today", "both"), rows.take(2).map(::sessionRowId).sortedDescending())
    }

    @Test fun aDayIsReadOnlyWhenEveryProfileWasReadPastItsStart() {
        val day = LocalDate.of(2026, 12, 12)
        assertFalse("nothing read yet", read(day, null))
        assertTrue("the whole list", read(day, record(emptyList())))
        assertTrue("read back past its start", read(day, record(emptyList(), mapOf("default" to seconds(day.minusDays(1))))))
        assertFalse("read back to its noon only", read(day, record(emptyList(), mapOf("default" to seconds(day)))))
        val both = record(emptyList(), mapOf("default" to 0.0), failed = listOf("work"))
        assertTrue(read(day, both))
        assertFalse("a failed profile leaves the day unread", read(day, both, "default", "work"))
        assertFalse("a profile added since then was never read", read(day, both, "default", "home"))
        assertTrue("profile names differ in case only", read(day, record(emptyList(), mapOf("Default" to 0.0)), "default"))
    }

    @Test fun aChatHermesShortenedSinceTheReadIsListedOnce() {
        val day = LocalDate.of(2026, 12, 1)
        val listed = listOf(chat("tip", day, today).put("_lineage_ids", JSONArray(listOf("root", "middle", "tip"))).put("_lineage_root_id", "root"), chat("plain", day))
        val saved = record(listOf(chat("root", day), chat("middle", day), chat("root", day, profile = "work"), chat("plain", day), chat("old", day)))
        assertEquals(setOf("default:tip", "default:plain", "work:root", "default:old"), historyCalendarRows(listed, saved, HistoryOrder.Recent, "default").map { historyRowKey(it) }.toSet())
    }

    @Test fun aReadingOfTheLastMinuteIsNotAskedAgain() {
        val at = seconds(today, 15).toLong() * 1000
        val whole = record(emptyList())
        assertTrue(historyCalendarJustRead(whole, at + 59_000, zone))
        assertFalse(historyCalendarJustRead(whole, at + 60_000, zone))
        assertFalse("a clock set back", historyCalendarJustRead(whole, at - 1, zone))
        assertFalse(historyCalendarJustRead(null, at, zone))
        assertFalse("a profile that failed is asked again", historyCalendarJustRead(record(emptyList(), mapOf("default" to 0.0), failed = listOf("work")), at, zone))
        val midnight = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        assertFalse("a new day needs its own reading", historyCalendarJustRead(historyCalendarRecord(null, emptyList(), mapOf("default" to 0.0), emptyList(), midnight - 5_000), midnight + 5_000, zone))
        assertEquals("the reading starts at the calendar's first day", LocalDate.of(2026, 9, 28).atStartOfDay(zone).toEpochSecond(), historyCalendarSince(today, Locale.GERMANY, zone))
    }

    @Test fun aPartOfTheReadingAddsDaysAndTakesNoneAway() {
        val at = seconds(today, 15).toLong() * 1000
        val yesterday = today.minusDays(1); val lastWeek = today.minusDays(7)
        val first = historyCalendarPart(json("archived" to true), listOf(chat("a", yesterday)), seconds(yesterday, 0), "default", at)
        assertEquals(1, historyDayCounts(first.rows("sessions"), zone)[yesterday])
        assertFalse("not read so far", read(lastWeek, first))
        val second = historyCalendarPart(first, listOf(chat("b", lastWeek), chat("a", yesterday).put("title", "Renamed")), seconds(lastWeek.minusDays(1)), "default", at)
        assertTrue("its days stand as soon as they are in", read(lastWeek, second) && read(yesterday, second))
        assertEquals("newest first, renewed, none twice", listOf("Renamed", "Chat b"), second.rows("sessions").map { it.string("title") })
        assertFalse("a reading that stopped half way is no whole one", historyCalendarJustRead(second, at + 1, zone))
        val before = record(listOf(chat("old", lastWeek)))
        val renewed = historyCalendarPart(before, listOf(chat("a", yesterday)), seconds(yesterday), "default", at + 1)
        assertTrue("a day known from before stays known", read(lastWeek, renewed))
        assertEquals(setOf("old", "a"), renewed.rows("sessions").map(::sessionRowId).toSet())
    }

    @Test fun aSavedCopyKnowsNothingAfterItWasRead() {
        val monday = LocalDate.of(2026, 12, 21)
        val saved = record(emptyList(), on = monday)
        assertTrue(read(monday.minusDays(1), saved))
        assertFalse("that Monday went on after the read", read(monday, saved))
        assertFalse(read(today, saved))
        assertTrue("today is kept up by the list", read(monday, saved, now = monday))
    }

    @Test fun aFailedProfileKeepsWhatWasKnownOfIt() {
        val day = LocalDate.of(2026, 12, 12)
        val first = record(listOf(chat("mine", day), chat("theirs", day, profile = "work")), mapOf("default" to 0.0, "work" to 0.0))
        val second = record(listOf(chat("mine-2", day)), mapOf("default" to 0.0), failed = listOf("work"), prior = first)
        assertEquals(listOf("mine-2", "theirs"), second.rows("sessions").map(::sessionRowId))
        assertTrue(read(day, second, "default", "work"))
    }

    @Test fun aFullCalendarCopyDoesNotBuildRowsBeyondTheFirstOmission() {
        var titles = 0
        val rows = List(12) { index -> object : JSONObject() {
            init { put("session_id", "row-$index"); put("last_active", seconds(today.minusDays(index.toLong()))); put("title", "Title") }
            override fun has(key: String?): Boolean {
                if (key == "title") titles++
                return super.has(key)
            }
        } }
        val cut = historyCalendarCopy(record(rows.reversed()), maxBytes = 0)
        assertTrue(cut.rows("sessions").isEmpty())
        assertFalse(read(today, cut))
        assertEquals(1, titles)
    }

    @Test fun theSavedCopyKeepsTheNewestRowsThatFitAndSaysHowFarTheyReach() {
        val rows = (0L until 60L).map { chat("c$it", today.minusDays(it)) }.shuffled(java.util.Random(7))
        val whole = record(rows)
        assertEquals("a small one is saved whole", 60, historyCalendarCopy(whole).rows("sessions").size)
        val heavy = chat("heavy", today).put("last_read_at", 5.0).put("preview", "First words").put("pinned", true).put("model_config", "x".repeat(900)).put("cwd", "C:/fixture")
        val light = historyCalendarCopy(record(listOf(heavy))).rows("sessions").single()
        assertEquals("only what History draws is saved", setOf("session_id", "title", "preview", "profile", "source", "message_count", "started_at", "last_active", "last_read_at", "pinned"), light.keys().asSequence().toSet())
        assertEquals(historyRowKey(heavy), historyRowKey(light))
        assertEquals("the reading in memory keeps its rows", 900, heavy.string("model_config").length)
        val size = rows.maxOf { it.toString().toByteArray().size + 1 }
        val cut = historyCalendarCopy(whole, maxBytes = size * 20)
        val kept = cut.rows("sessions")
        assertTrue("${kept.size}", kept.size in 20..25)
        assertEquals((0 until kept.size).map { "c$it" }, kept.map(::sessionRowId))
        val oldest = today.minusDays(kept.size - 1L)
        assertTrue(read(oldest, cut))
        assertFalse("the first day left out is not an empty day", read(oldest.minusDays(1), cut))
        assertTrue("the live one still knows it", read(oldest.minusDays(1), whole))
    }

    @Test fun aDeletedArchivedOrRenamedChatChangesInItsDay() {
        val day = LocalDate.of(2026, 12, 1)
        val record = record(listOf(chat("a", day), chat("b", day), chat("a", day, profile = "work"))).put("archived", false)
        fun after(from: JSONObject, path: String, body: JSONObject, shown: JSONObject? = null) = historyCalendarAfter(from, "a", path, body, JSONObject(), "default", shown)
        fun keys(rows: List<JSONObject>) = rows.map { historyRowKey(it) }
        assertEquals(listOf("default:b", "work:a"), keys(after(record, "/api/session/delete", JSONObject())))
        assertEquals("New name", after(record, "/api/session/rename", json("title" to "New name")).first().string("title"))
        assertEquals("the same id in another profile is another chat", "Chat a", after(record, "/api/session/rename", json("title" to "New name")).last().string("title"))
        val gone = historyCalendarWith(record, after(record, "/api/session/archive", json("archived" to true)))
        assertEquals(listOf("default:b", "work:a"), keys(gone.rows("sessions")))
        val back = after(gone, "/api/session/archive", json("archived" to false), shown = chat("a", day))
        assertEquals("Undo brings it back once", listOf("default:b", "work:a", "default:a"), keys(back))
        assertEquals(3, after(historyCalendarWith(gone, back), "/api/session/archive", json("archived" to false), shown = chat("a", day)).size)
        assertEquals("the reading itself stays", record.getJSONObject("read").toString(), gone.getJSONObject("read").toString())
    }

    @Test fun theSavedCopyOutlivesOtherChatWritesAndHoldsNoPrivateChat() = runBlocking<Unit> {
        val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val scope = Scope("https://hermes.example.com", "owner-a", "default", "")
            val cache = ScreenCache({ null }, { _, _ -> }, { _ -> }, jobs, quietMs = 600_000)
            cache.open(scope)
            val request = historyCalendarRequest(archived = false, threads = false, hidden = "", allProfiles = false)
            fun saved() = cache.exact(scope, "history-filter", request)?.value
            cache.put(scope, "history-filter", request, 1L, record(listOf(chat("a", today), chat("secret", today))))
            cache.invalidate(scope, "/api/session/pin")
            assertNotNull("a write to some chat keeps the calendar", saved())
            cache.removePrivateChat(scope, "secret")
            assertEquals(listOf("a"), saved()?.rows("sessions")?.map(::sessionRowId))
            cache.invalidate(scope, HISTORY_CALENDAR_PATH)
            assertNull(saved())
            assertEquals("each view has its own copy", 4, setOf(request, historyCalendarRequest(true, false, "", false), historyCalendarRequest(false, true, "", false), historyCalendarRequest(false, false, "telegram", false)).size)
        } finally { jobs.cancel() }
    }

    @Test fun theDayNumberReadsOnEveryShadeInEverySkin() {
        val palettes = JSONObject(listOf("src/main/assets", "app/src/main/assets", "beacon-android/app/src/main/assets").map { File(it, "native-skins.json") }.first { it.isFile }.readText())
        val schemes = palettes.keys().asSequence().toList().flatMap { skin -> listOf("light", "dark").mapNotNull { mode ->
            palettes.optJSONObject(skin)?.optJSONObject(mode)?.let { "$skin $mode" to nativeSkinColorScheme(it, mode == "dark") }
        } } + ("glass light" to glassColorScheme(LightGlassTokens)) + ("glass dark" to glassColorScheme(DarkGlassTokens))
        assertTrue(schemes.size > 10)
        for ((name, scheme) in schemes) {
            val fills = (0..4).map { historyShadeFill(it, scheme.primary, scheme.surfaceContainerLow) }
            assertEquals("$name has five different steps", 5, fills.toSet().size)
            fills.drop(1).forEachIndexed { index, fill -> assertTrue("$name shade ${index + 1}", nativeContrast(historyShadeInk(fill), fill) >= 4.5f) }
            assertTrue("$name plain day", nativeContrast(scheme.onSurfaceVariant, scheme.surfaceContainerLow) >= 4.5f)
        }
        assertEquals(Color.Black, historyShadeInk(Color.White))
    }

    @Test fun theNewWordsAreInEveryLanguage() {
        val catalog = JSONObject(listOf("src/main/assets", "app/src/main/assets", "beacon-android/app/src/main/assets").map { File(it, "native-locales.json") }.first { it.isFile }.readText(Charsets.UTF_8))
        for (language in listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")) for (key in listOf("chat calendar", "not loaded", "{n} chats", "couldn't load chats", "retry", "today", "close")) {
            val value = catalog.getJSONObject(language).optString(key)
            assertTrue("$language misses \"$key\"", value.isNotBlank())
            assertFalse("$language \"$key\" lost its letters: $value", "??" in value || "Ã" in value)
        }
    }

    @Test fun datesUseTheLanguagesWords() {
        assertEquals("Wed 23 Dec", today.inWords("EEE d MMM", Locale.UK))
        assertEquals("Dezember", today.inWords("LLLL", Locale.GERMANY))
    }
}
