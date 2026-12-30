package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.RocketLaunch
import dev.hermes.android.core.FileCategory
import dev.hermes.android.core.rows
import dev.hermes.android.data.NativeBoardChoice
import dev.hermes.android.tasks.deliveryTargets
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.OffsetDateTime

/**
 * The lists' liveliness decisions, proved by value (round 3, rows 359 and 362-370). The drawings that need a screen are
 * captured by AliveListsShotsTest; everything a phone does not have to decide is here.
 */
class AliveListsTest {
    private fun runTicks(history: JSONObject?) = scheduleRunRows(history).map(::scheduleRunTick)

    private fun job(
        id: String = "j1", state: String = "scheduled", next: String = "", last: String = "",
        lastStatus: String = "", deliver: String = "local", provider: String = "", model: String = "",
    ) = JSONObject()
        .put("id", id).put("name", "Morning brief").put("state", state)
        .put("next_run_at", next).put("last_run_at", last).put("last_status", lastStatus)
        .put("deliver", deliver).put("provider", provider).put("model", model)

    // ---- 359: the drawer's live marks ----

    @Test fun theRingDrainsBetweenTheLastRunAndTheNext() {
        // Last run 09:00, next 12:00, now 10:30: half the wait is behind us.
        assertEquals(.5f, scheduleRingFraction("2026-12-15T09:00:00+04:00", "2026-12-15T12:00:00+04:00", OffsetDateTime.parse("2026-12-15T10:30:00+04:00").toInstant())!!, .001f)
        // Past the next run the arc is full, before the last it is empty: a ring never draws outside itself.
        assertEquals(1f, scheduleRingFraction("2026-12-15T09:00:00+04:00", "2026-12-15T12:00:00+04:00", OffsetDateTime.parse("2026-12-15T13:00:00+04:00").toInstant())!!, .001f)
        assertEquals(0f, scheduleRingFraction("2026-12-15T09:00:00+04:00", "2026-12-15T12:00:00+04:00", OffsetDateTime.parse("2026-12-15T08:00:00+04:00").toInstant())!!, .001f)
        assertNull("nothing to measure without both times", scheduleRingFraction("", "2026-12-15T12:00:00+04:00", Instant.now()))
        assertNull("a stale next time is no interval", scheduleRingFraction("2026-12-15T12:00:00+04:00", "2026-12-15T09:00:00+04:00", Instant.now()))
    }

    /** 359: the tile follows the soonest run that can still run, and a paused, ended or callback job never leads. */
    @Test fun theDrawerMarkFollowsTheSoonestRunThatCanStillRun() {
        val now = OffsetDateTime.parse("2026-12-15T10:00:00+04:00").toInstant()
        val jobs = listOf(
            job("soon", next = "2026-12-15T12:00:00+04:00", last = "2026-12-15T09:00:00+04:00"),
            job("later", next = "2026-12-16T08:00:00+04:00", last = "2026-12-15T08:00:00+04:00"),
            job("paused", state = "paused", next = "2026-12-15T10:30:00+04:00"),
            job("done", state = "completed", next = "2026-12-15T10:15:00+04:00"),
        )
        val mark = drawerScheduleMark(jobs, now)
        assertEquals("the soonest live run, not a paused or finished one", OffsetDateTime.parse("2026-12-15T12:00:00+04:00").toInstant(), mark.next)
        assertEquals("an hour of the three between the last run and the next", 1f / 3f, mark.fraction!!, .001f)
        assertEquals("nothing runs right now", false, mark.running)
    }

    /** 359: the group's own managed jobs and one-time callbacks are not the owner's routines. */
    @Test fun theDrawerMarkSkipsCallbacksAndManagedJobs() {
        val now = OffsetDateTime.parse("2026-12-15T10:00:00+04:00").toInstant()
        val callback = job("cb", next = "2026-12-15T10:05:00+04:00").put("name", "Beacon callback 0123456789abcdef")
        val managed = job("managed", next = "2026-12-15T10:10:00+04:00").put("script", "/synthetic/plugins/beacon-checkups.py")
        val owner = job("mine", next = "2026-12-15T12:00:00+04:00", last = "2026-12-15T09:00:00+04:00")
        assertEquals(OffsetDateTime.parse("2026-12-15T12:00:00+04:00").toInstant(), drawerScheduleMark(listOf(callback, managed, owner), now).next)
    }

    /** 359: a running job shows the core and a failed one the dot, whatever the soonest run says. */
    @Test fun theDrawerMarkSaysRunningAndFailed() {
        val now = OffsetDateTime.parse("2026-12-15T10:00:00+04:00").toInstant()
        assertTrue(drawerScheduleMark(listOf(job("r", state = "running", next = "2026-12-15T12:00:00+04:00")), now).running)
        assertTrue(drawerScheduleMark(listOf(job("f", lastStatus = "error", next = "2026-12-15T12:00:00+04:00")), now).failed)
    }

    /** 359: the Kanban tile counts running plus review over every board, and nothing else. */
    @Test fun theKanbanTileCountsRunningAndReviewAcrossBoards() {
        val boards = listOf(
            NativeBoardChoice("one", "One", counts = mapOf("running" to 2, "review" to 1, "done" to 9, "todo" to 4)),
            NativeBoardChoice("two", "Two", counts = mapOf("running" to 1, "review" to 3)),
            NativeBoardChoice("empty", "Empty"),
        )
        assertEquals(7, kanbanDrawerCount(boards))
        assertEquals(0, kanbanDrawerCount(emptyList()))
    }

    // ---- 362: delivery as chips ----

    /** 362: a thread wears its own title, not "A thread"; the Beacon chat and Save keep their own names. */
    @Test fun deliveryChipsNameEachTarget() {
        val threads = listOf(JSONObject().put("id", "phone:t1").put("title", "Launch notes").put("thread", true))
        val names = mapOf("phone:t1" to "A thread", "local" to "Save result in Beacon", "phone" to "Beacon chat")
        val chips = deliveryChips("phone:t1,phone,local", names, threads, "A thread")
        assertEquals(listOf("Launch notes", "Beacon chat", "Save result in Beacon"), chips.map { it.label })
        assertEquals(listOf(DeliveryChipKind.Thread, DeliveryChipKind.BeaconChat, DeliveryChipKind.Saved), chips.map { it.kind })
        assertEquals("t1", chips.first().threadId)
    }

    /** 362: Hermes lists its own targets beside the threads; being listed does not make one a thread. */
    @Test fun aListedTargetThatIsNotAThreadKeepsItsOwnKind() {
        val listed = listOf("local" to "Local (save only)", "telegram" to "Telegram").map { (id, name) -> JSONObject().put("id", id).put("name", name) }
        val chips = deliveryChips("local,telegram", mapOf("local" to "Save result in Beacon", "telegram" to "Telegram"), listed, "A thread")
        assertEquals(listOf(DeliveryChipKind.Saved, DeliveryChipKind.Named), chips.map { it.kind })
    }

    /** 362: a thread the plugin's list no longer names keeps its place under the app's own word, never a blank chip. */
    @Test fun anUnlistedThreadKeepsItsPlace() {
        val chips = deliveryChips("phone:gone,phone,local", mapOf("phone" to "Beacon chat", "local" to "Save result in Beacon"), emptyList(), "A thread")
        assertEquals(listOf("A thread", "Beacon chat", "Save result in Beacon"), chips.map { it.label })
        assertEquals(DeliveryChipKind.Thread, chips.first().kind)
        // Only the app's own words are dictionary keys: a thread titled "Done" keeps its title through every language.
        assertEquals(listOf(false, true, true), chips.map { it.fixedLabel })
        assertEquals(listOf("Its chat" to true), deliveryChips("origin", mapOf("origin" to "Its chat"), emptyList(), "A thread").map { it.label to it.fixedLabel })
        val untitled = deliveryTargets(JSONObject(), listOf(JSONObject().put("id", "t9"))).rows("targets")
        assertEquals("a thread without a title wears the app's own word", listOf("Untitled thread" to true), deliveryChips("phone:t9", emptyMap(), untitled, "A thread").map { it.label to it.fixedLabel })
        val nameless = deliveryChips("phone:t9", emptyMap(), listOf(JSONObject().put("id", "phone:t9")), "A thread")
        assertEquals("A thread", nameless.single().label)
        val titled = deliveryChips("phone:done", emptyMap(), listOf(JSONObject().put("id", "phone:done").put("title", "Done")), "A thread")
        assertEquals("Done", titled.single().label)
        assertEquals(false, titled.single().fixedLabel)
        // A dictionary that words every key as its own uppercase proves which labels it is allowed to reach.
        val shout = { key: String -> key.uppercase() }
        assertEquals("a thread's title is not a key", "Done", deliveryChipLabel(titled.single(), shout))
        assertEquals("the Beacon chat is the app's own word", "BEACON CHAT", deliveryChipLabel(chips[1], shout))
        assertEquals("the caller's own word for an unlisted thread is already translated", "A thread", deliveryChipLabel(chips[0], shout))
    }

    // ---- 363: the countdown ring's faces ----

    /** 363: every state picks its own face, so paused, failed, running and completed never look alike. */
    @Test fun everyScheduleStateHasItsOwnRingFace() {
        assertEquals(ScheduleRingFace.Running, scheduleRingFace(job(state = "running")))
        assertEquals(ScheduleRingFace.Paused, scheduleRingFace(job(state = "paused")))
        assertEquals(ScheduleRingFace.Failed, scheduleRingFace(job(lastStatus = "error")))
        assertEquals(ScheduleRingFace.Completed, scheduleRingFace(job(state = "completed", lastStatus = "ok")))
        assertEquals(ScheduleRingFace.Waiting, scheduleRingFace(job(next = "2026-12-15T12:00:00+04:00")))
        assertEquals("a waiting card draws no glyph, it holds the still mark", null, scheduleRingGlyph(ScheduleRingFace.Waiting))
        assertEquals("a running card holds the core, not a glyph", null, scheduleRingGlyph(ScheduleRingFace.Running))
        assertEquals("three faces draw a glyph; running holds the core and waiting the still mark", 3, ScheduleRingFace.entries.mapNotNull(::scheduleRingGlyph).size)
    }

    /** 363: a healthy countdown is not a warning: only a failed run draws red, a paused or finished one is quiet. */
    @Test fun aHealthyCountdownIsNotAWarning() {
        assertNull("waiting keeps the card's accent, whatever the fill", scheduleRingInk(ScheduleRingFace.Waiting))
        assertNull("a run in progress is not an error either", scheduleRingInk(ScheduleRingFace.Running))
        assertEquals(BeaconState.Off, scheduleRingInk(ScheduleRingFace.Paused))
        assertEquals(BeaconState.Off, scheduleRingInk(ScheduleRingFace.Completed))
        assertEquals(BeaconState.Error, scheduleRingInk(ScheduleRingFace.Failed))
        // The meter itself still warns at its own fill, which is what a download or a context ring wants.
        assertEquals(BeaconState.Attention, beaconMeterState(BeaconMeterAttention))
        assertEquals(BeaconState.Error, beaconMeterState(BeaconMeterDanger))
    }

    // ---- 364: the last ten runs ----

    /** 364: Hermes answers newest first, so the strip keeps the head of the list and draws it oldest last, never the tail. */
    @Test fun theStripKeepsTheNewestTenOldestLast() {
        val newestFirst = (1..15).map { index -> JSONObject().put("id", "run-$index").put("title", "COMPLETED · $index") }
        val history = JSONObject().put("runs", JSONArray(newestFirst))
        assertEquals("the ten newest, oldest last: run 15 is the oldest of them", (10 downTo 1).map { "run-$it" }, scheduleRunRows(history).map { it.getString("id") })
        assertEquals(BeaconRunStripMax, runTicks(history).size)
        assertEquals("a shorter list keeps its own order", listOf("run-2", "run-1"),
            scheduleRunRows(JSONObject().put("runs", JSONArray(newestFirst.take(2)))).map { it.getString("id") })
        assertEquals(emptyList<JSONObject>(), scheduleRunRows(null))
    }

    /** 364: an agent run is a chat's own session row, so its status is the end reason the scheduler booked, not its title. */
    @Test fun anAgentRunReadsItsOwnEndReason() {
        val history = JSONObject().put("runs", JSONArray(listOf(
            JSONObject().put("id", "a").put("title", "Morning brief").put("end_reason", "cron_complete"),
            JSONObject().put("id", "b").put("title", "Morning brief").put("end_reason", "cron_incomplete_no_output"),
            JSONObject().put("id", "c").put("title", "Morning brief").put("is_active", true),
            JSONObject().put("id", "d").put("title", "Ledger row without a session").put("end_reason", ""),
        )))
        assertEquals(
            "oldest last: the row with no session, the live one, the reply-less run, the finished one",
            listOf(RunTick.Skipped, RunTick.Running, RunTick.Failed, RunTick.Ok),
            runTicks(history),
        )
        assertEquals("a ledger row still reads its own title", RunTick.Failed, scheduleRunTick(JSONObject().put("title", "FAILED · 09:00")))
    }

    /**
     * Should 15: an agent run's title is the chat's own auto title, so a healthy run the owner called "Failed logins digest" is a
     * success, and only Hermes' `LABEL · …` form names the run before its `end_reason` does.
     */
    @Test fun aChatTitleThatStartsWithAStatusWordDoesNotDecideTheRun() {
        val history = JSONObject().put("runs", JSONArray(listOf(
            JSONObject().put("id", "a").put("title", "Failed logins digest").put("end_reason", "cron_complete"),
            JSONObject().put("id", "b").put("title", "Error budget report").put("end_reason", "cron_complete"),
            JSONObject().put("id", "c").put("title", "Done list").put("end_reason", "cron_incomplete_no_output"),
            JSONObject().put("id", "d").put("title", "FAILED · 09:00").put("end_reason", "cron_complete"),
            JSONObject().put("id", "e").put("title", "failed"),
        )))
        assertEquals(
            "oldest last: a bare word is no status line, the ledger's own FAILED is, the reply-less run is a failure whatever it is " +
                "called, and the two healthy runs stay healthy",
            listOf(RunTick.Skipped, RunTick.Failed, RunTick.Failed, RunTick.Ok, RunTick.Ok),
            runTicks(history),
        )
    }

    /** 364, 425: a card's runs are read when there is no answer, when the read failed, or when a run ended after it; never otherwise. */
    @Test fun aCardsRunsAreReadAgainOnlyWhenTheAnswerIsMissingFailedOrOlderThanTheLastRun() {
        val read = JSONObject().put("runs", JSONArray()).put("_cached_at", java.time.Instant.parse("2026-12-15T05:30:00Z").toEpochMilli())
        assertEquals("nothing read yet", true, scheduleHistoryWanted(null, ""))
        assertEquals("read after the run", false, scheduleHistoryWanted(read, "2026-12-15T09:00:00+04:00"))
        assertEquals("a job that never ran", false, scheduleHistoryWanted(read, ""))
        assertEquals("a run ended since", true, scheduleHistoryWanted(read, "2026-12-15T10:00:00+04:00"))
        assertEquals("the last read failed", true, scheduleHistoryWanted(JSONObject(read.toString()).put("_error", "x"), "2026-12-15T09:00:00+04:00"))
    }

    /** 364: a run titled "FAILED · …" is failed and a live one is running. */
    @Test fun runRowsMapToTicksByTheirOwnTitle() {
        val history = JSONObject().put("runs", JSONArray(listOf(
            JSONObject().put("id", "r1").put("title", "COMPLETED · 08:00"),
            JSONObject().put("id", "r2").put("title", "FAILED · 09:00"),
            JSONObject().put("id", "r3").put("title", "Running · 10:00").put("is_active", true),
            JSONObject().put("id", "r4").put("title", "MISSED · 09:30"),
        )))
        assertEquals("newest last: the missed run, the live one, the failure, the completion",
            listOf(RunTick.Skipped, RunTick.Running, RunTick.Failed, RunTick.Ok), runTicks(history))
        assertEquals("no history reads as no runs", emptyList<RunTick>(), runTicks(null))
    }

    // ---- 365: Up next ----

    /** 365: the run inside the hour carries the dust core; the ones after it do not. */
    @Test fun anAgendaRunSaysHowFarOffItIs() {
        val now = OffsetDateTime.parse("2026-12-15T09:00:00+04:00").toInstant()
        fun away(at: String) = dev.hermes.android.tasks.upNextAway(OffsetDateTime.parse(at).toInstant(), now, "in {0} min", "in {0} h", "Due now",
            java.time.ZoneId.of("+04:00"), java.util.Locale.ENGLISH)
        assertEquals("Due now", away("2026-12-15T09:00:00+04:00"))
        assertEquals("in 20 min", away("2026-12-15T09:20:00+04:00"))
        assertEquals("in 3 h", away("2026-12-15T12:00:00+04:00"))
        assertEquals("Fri", away("2026-12-18T12:00:00+04:00"))
    }

    @Test fun onlyTheRunInsideTheHourIsSoon() {
        val now = OffsetDateTime.parse("2026-12-15T10:00:00+04:00").toInstant()
        assertTrue(upNextWithinHour(OffsetDateTime.parse("2026-12-15T10:59:00+04:00").toInstant(), now))
        assertEquals(false, upNextWithinHour(OffsetDateTime.parse("2026-12-15T11:01:00+04:00").toInstant(), now))
        assertEquals("a run that already started is not soon", false, upNextWithinHour(OffsetDateTime.parse("2026-12-15T09:59:00+04:00").toInstant(), now))
    }

    // ---- 366: Kanban cards ----

    /** 366: a card keeps the run's start, its priority, its failures and its age, and draws them as small marks. */
    @Test fun aKanbanCardKeepsWhatItsFaceShows() {
        val card = dev.hermes.android.data.nativeBoardCard(JSONObject()
            .put("id", "t1").put("title", "Ship it").put("status", "running").put("assignee", "coder")
            .put("priority", 2).put("current_run_started_at", 1_766_500_000L).put("consecutive_failures", 2)
            .put("age", JSONObject().put("created_age_seconds", 4 * 86_400)))
        assertEquals(1_766_500_000L, card.runStartedAt)
        assertEquals(2, card.priority)
        assertEquals(2, card.failures)
        assertEquals(4L * 86_400, card.createdAgeSeconds)
    }

    /** 366: how urgent and how stale read as marks; a fresh card wears none. */
    @Test fun priorityAndAgeBecomeMarks() {
        assertEquals(0, kanbanPriorityMarks(0))
        assertEquals(1, kanbanPriorityMarks(1))
        assertEquals(2, kanbanPriorityMarks(2))
        assertEquals(2, kanbanPriorityMarks(9))
        assertEquals("the app's own day word", "3 T", kanbanStaleLabel(3 * 86_400, "todo", "{0} T"))
        assertEquals("a card under three days is not stale", "", kanbanStaleLabel(2 * 86_400, "todo", "{0} d"))
        assertEquals("a done card is not stale", "", kanbanStaleLabel(9 * 86_400, "done", "{0} d"))
        assertEquals("5:05", kanbanRunElapsed(1_000L, 1_305L))
        assertEquals("", kanbanRunElapsed(null, 1_305L))
    }

    /** 366: the run's start reads in the app's own clock: its 24-hour setting first, and its own language's digits. */
    @Test fun theRunStartFollowsTheAppsClock() {
        val started = 1_766_500_000L
        val dubai = java.time.ZoneId.of("Asia/Dubai")
        assertEquals("18:26", kanbanClock(started, is24Hour = true, locale = java.util.Locale.US, zone = dubai))
        assertEquals("6:26 PM", kanbanClock(started, is24Hour = false, locale = java.util.Locale.US, zone = dubai))
        assertTrue(
            "an Arabic app does not read the phone's Latin clock",
            kanbanClock(started, is24Hour = false, locale = java.util.Locale.forLanguageTag("ar"), zone = dubai) != "6:26 PM",
        )
    }

    // ---- 367: the empty board's hop ----

    /** 367: a saved step is a hop already played, so the empty board only hops once. */
    @Test fun theGhostCardHopsOnlyOnce() {
        // A saved step is a hop already played, so a return to the empty board, a rotation or a tier change does not hop again.
        assertEquals(true, kanbanGhostHopDue(0, motion = true))
        assertEquals(false, kanbanGhostHopDue(1, motion = true))
        assertEquals(false, kanbanGhostHopDue(2, motion = true))
        assertEquals(false, kanbanGhostHopDue(0, motion = false))
    }

    // ---- 368: Files ----

    /** 368: a row's glyph comes from the file's own type, so a PDF, a sheet and a photo look different. */
    @Test fun aFileRowDrawsItsOwnType() {
        assertEquals(Icons.Rounded.PictureAsPdf, fileCategoryGlyph(dev.hermes.android.core.receivedFileCategory("q3 report.pdf")))
        assertEquals("PDF", dev.hermes.android.core.receivedFileType("q3 report.pdf"))
        assertEquals(FileCategory.Spreadsheet, dev.hermes.android.core.receivedFileCategory("budget.xlsx"))
        assertEquals("XLSX", dev.hermes.android.core.receivedFileType("budget.xlsx"))
        assertEquals("a file with no extension is a file", "File", dev.hermes.android.core.receivedFileType("README"))
        assertEquals(FileCategory.Other, dev.hermes.android.core.receivedFileCategory("README"))
        assertEquals("every kind has its own glyph", FileCategory.entries.size, FileCategory.entries.map(::fileCategoryGlyph).distinct().size)
    }

    // ---- 369: Projects ----

    /** 369: a project draws the icon Hermes stored, and the gold folder when it stored none. */
    @Test fun aProjectDrawsHermesOwnIcon() {
        assertEquals(Icons.Rounded.RocketLaunch, projectGlyph(JSONObject().put("icon", "rocket")))
        assertEquals(Icons.Rounded.Folder, projectGlyph(JSONObject().put("icon", "not-a-codicon")))
        assertEquals(Icons.Rounded.Folder, projectGlyph(JSONObject()))
        assertEquals(Icons.Rounded.Folder, projectGlyph(null))
        assertTrue("every offered icon has a glyph", projectIconChoices.all { projectIconGlyphs.containsKey(it) })
        assertEquals("every Hermes icon name maps somewhere", projectIconChoices.size, projectIconChoices.toSet().size)
        // Nice 16: an icon is read out in words ("star full"), never as the id Hermes stores ("star-full").
        assertEquals("Star full", projectIconName("star-full"))
        assertEquals("Device desktop", projectIconName("device-desktop"))
        assertEquals("Terminal", projectIconName("terminal"))
        val names = projectIconChoices.map(::projectIconName)
        assertTrue("no name keeps the id's hyphen", names.none { '-' in it })
        assertTrue("every name starts a label", names.all { it.first().isUpperCase() })
        assertEquals("every icon is called something of its own", projectIconChoices.size, names.toSet().size)
        assertEquals("the label is looked up by its own words", names.map { it.lowercase() }, projectIconChoices.map { it.replace('-', ' ') })
    }

    /** 369: the colour is Hermes' own CSS colour, and it is only ever a dot: null when nothing is stored or it cannot be read. */
    @Test fun aProjectColourParsesHermesOwnValue() {
        assertEquals(0xFFFF0000.toInt(), projectColorArgb("#ff0000"))
        assertEquals(0xFFFF0000.toInt(), projectColorArgb("#f00"))
        assertEquals(0xFF000000.toInt(), projectColorArgb("#000"))
        assertNull(projectColorArgb("#12345"))
        assertNull(projectColorArgb("not a colour"))
        assertNull(projectColorArgb(""))
        // hsl(0 62% 52%) is a saturated red: the hue survives the round trip.
        val red = projectColorArgb("hsl(0 62% 52%)")!!
        val hsl = hslOf(androidx.compose.ui.graphics.Color(red))
        assertEquals(0f, hsl[0], 1f)
        assertTrue("a saturated dot stays saturated", hsl[1] > .4f)
        assertEquals("Hermes' own twelve swatches", (0 until 12).map { "hsl(${it * 30} 68% 58%)" }, projectColorChoices)
        assertTrue("every offered colour parses", projectColorChoices.all { projectColorArgb(it) != null })
        assertEquals("one name per swatch", projectColorChoices.size, projectColorNames.size)
        assertEquals("every name is its own word", projectColorNames.size, projectColorNames.toSet().size)
        assertEquals("a name for every swatch, wrapping", "Red", projectColorName(0))
        assertEquals("Pink", projectColorName(11))
        assertEquals("Red", projectColorName(12))
        assertTrue("no name is blank", projectColorNames.none(String::isBlank))
        assertNull(projectColor(JSONObject()))
    }

    // ---- 370: bot rows ----

    /** 370: the marks a bot row wears come from facts, and a bot with nothing to say shows nothing. */
    @Test fun aBotRowWearsOnlyWhatIsTrue() {
        val idle = botRowMarks(typing = false, spaces = 0, runAt = "")
        assertEquals(false, idle.typing)
        assertEquals(0, idle.spaces)
        assertEquals("", idle.runAt)
        val busy = botRowMarks(typing = true, spaces = 2, runAt = "12:00")
        assertEquals(true, busy.typing)
        assertEquals(2, busy.spaces)
        assertEquals("12:00", busy.runAt)
        assertEquals("a negative count is no count", 0, botRowMarks(false, -3, "").spaces)
    }

    /** 370: the run chip names the bot's own next run today, and nothing for a run tomorrow. */
    @Test fun theBotRunChipIsTodaysRunOnly() {
        val now = OffsetDateTime.parse("2026-12-15T09:00:00+04:00").toInstant()
        val zone = java.time.ZoneId.of("Asia/Dubai")
        fun run(profile: String, at: String) = dev.hermes.android.ui.UpNextRun("j-$profile", "Brief", profile, at, OffsetDateTime.parse(at).toInstant())
        val runs = listOf(
            run("coder", "2026-12-15T12:00:00+04:00"),
            run("coder", "2026-12-15T18:00:00+04:00"),
            run("writer", "2026-12-16T08:00:00+04:00"),
        )
        val today = botRunsToday(runs, now, zone) { hour, minute -> "%d:%02d".format(hour, minute) }
        assertEquals("12:00", today["coder"])
        assertEquals("a run tomorrow is no chip", null, today["writer"])
    }
}
