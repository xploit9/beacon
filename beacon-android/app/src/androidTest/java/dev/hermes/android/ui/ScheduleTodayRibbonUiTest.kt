package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.preferences
import dev.hermes.android.tasks.ScheduleFormat
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.showPage
import dev.hermes.android.uiux.gaps.useClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone

/** Row 425: the Today ribbon on the real Schedules page, over a synthetic Hermes. The phone's zone is set so that it is about noon. */
class ScheduleTodayRibbonUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private var language by mutableStateOf("en")
    private var fontScale by mutableStateOf(1f)

    private fun iso(at: Instant) = at.atZone(ZoneId.systemDefault()).toOffsetDateTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx", Locale.ROOT))
    private fun today(hour: Int, minute: Int = 0): Instant = ZoneId.systemDefault().let { zone -> Instant.now().atZone(zone).toLocalDate().atTime(hour, minute).atZone(zone).toInstant() }
    private fun every(minutes: Int) = json("kind" to "interval", "minutes" to minutes, "display" to "every ${minutes}m")
    private fun cron(expr: String) = json("kind" to "cron", "expr" to expr, "display" to expr)
    private fun run(at: Instant, reason: String = "cron_complete", active: Boolean = false) =
        json("id" to "chat-b", "title" to "Synthetic run", "started_at" to at.toEpochMilli() / 1000.0, "end_reason" to reason, "is_active" to active)

    private fun NativeExperienceFixture.job(id: String, name: String, schedule: JSONObject, next: Instant?, runs: List<JSONObject> = emptyList(), last: Instant? = null, vararg more: Pair<String, Any?>) {
        jobs[id] = json("id" to id, "name" to name, "state" to "scheduled", "enabled" to true, "schedule" to schedule, "schedule_display" to schedule.string("display"),
            "deliver" to "local", "next_run_at" to next?.let(::iso), "last_run_at" to last?.let(::iso), *more)
        cronRuns[id] = JSONArray(runs)
    }

    private fun tags(prefix: String) = compose.onAllNodes(SemanticsMatcher("tag starts with $prefix") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true }, useUnmergedTree = true)
        .fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag] }
    private fun shown(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(tag: String, ms: Long = 20_000) = compose.waitUntil("no $tag", ms) { shown(tag) }
    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()
    private fun spoken(id: String) = compose.onNodeWithTag("schedule-ribbon-lane:$id").fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
    /** The page's minute runs on the test clock, which is slower than the phone's. */
    private fun aMinuteLater() = compose.mainClock.advanceTimeBy(BeaconMinuteMs)
    private fun NativeExperienceFixture.reads(id: String) = requests.count { it.string("path") == "/api/cron/jobs/$id/runs" }

    private fun capture(name: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        compose.waitForIdle()
        automation.waitForIdle(400, 4000)
        val folder = File(requireNotNull(app.getExternalFilesDir(null)), "schedule-today-ribbon").apply { mkdirs() }
        val picture = requireNotNull(automation.takeScreenshot()) { "No screenshot" }
        File(folder, "$name-${compose.activity.resources.configuration.screenWidthDp}dp.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        picture.recycle()
    }

    private fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
    ).use { it.readBytes().decodeToString().trim() }

    @Test fun aScheduleLineTakesASecondLineAtOneAndAHalfTextSize() {
        val hours = shell("settings get system time_12_24")
        shell("settings put system time_12_24 12")
        try {
            onSchedules({
                val next = Instant.now().plusSeconds(21 * 60)
                job("daily", "Daily digest", cron("5 14 * * 1,3,5"), next, listOf(run(today(9))), today(9, 2)) // Fits one line at normal size, not at 1.5.
            }) { _, _ ->
                waitFor("schedule-card:daily")
                compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:daily"))
                val tag = "schedule-description:daily"
                waitFor(tag)
                waitFor("schedule-run-strip")
                fun layout(): androidx.compose.ui.text.TextLayoutResult {
                    val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                    compose.onNodeWithTag(tag, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    return layouts.single()
                }
                val normal = layout()
                assertEquals("at normal size the line stays one line", 1, normal.lineCount)
                val stripBefore = bounds("schedule-run-strip")
                val normalHeight = bounds(tag).height
                compose.runOnIdle { fontScale = 1.5f }
                compose.waitUntil("the schedule line wraps", 10_000) { bounds(tag).height > normalHeight }
                compose.waitForIdle()
                val wrapped = layout()
                val words = wrapped.layoutInput.text.text
                assertTrue("the words end with the full clock: $words", words.endsWith("at 2:05 PM"))
                assertEquals("the line takes a second line: $words", 2, wrapped.lineCount)
                assertEquals("nothing is cut off at the end", words.length, wrapped.getLineEnd(wrapped.lineCount - 1, visibleEnd = true))
                val stripAfter = bounds("schedule-run-strip")
                assertEquals("the small bars stay at the line's end", stripBefore.right.value, stripAfter.right.value, 1f)
                assertEquals("and keep their width", stripBefore.width.value, stripAfter.width.value, 1f)
            }
        } finally {
            shell(if (hours == "1" || hours == "2" || hours == "12" || hours == "24") "settings put system time_12_24 $hours" else "settings delete system time_12_24")
        }
    }

    private fun onSchedules(setup: NativeExperienceFixture.() -> Unit, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        val prior = runBlocking { app.preferences.data.first() }
        val previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.ofHours(12 - Instant.now().atZone(ZoneOffset.UTC).hour)))
        val fixture = NativeExperienceFixture("synthetic-ribbon-" + System.nanoTime())
        val store = ViewModelStore()
        try {
            fixture.jobs.clear()
            fixture.checkupCapabilities = json("timezone" to ZoneId.systemDefault().id, "random_checkups" to false)
            fixture.setup()
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it[booleanPreferencesKey("setup_complete")] = true; it[booleanPreferencesKey("setup_active")] = false }
                app.auth.persist(fixture.client.auth)
                dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
            }
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            lateinit var vm: BeaconViewModel
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                BeaconViewModel::class.java.getDeclaredField("originGeneration").apply { isAccessible = true }.set(vm, 100)
                BeaconViewModel::class.java.getDeclaredField("sourceScope").apply { isAccessible = true }.set(vm, fixture.scope.session("chat-a"))
                vm.useClient(fixture.client)
                // By its plain constructor and field by field: an app from before the round (the red run) has another list of fields.
                vm.appFlow.value = AppState::class.java.getDeclaredConstructor().newInstance().also { state ->
                    mapOf("origin" to fixture.scope.origin, "owner" to fixture.scope.owner, "profile" to fixture.scope.profile, "tab" to "Tasks", "authenticated" to true,
                        "connected" to true, "restoringSession" to false, "setupComplete" to true, "initialChatReady" to true)
                        .forEach { (name, value) -> AppState::class.java.getDeclaredField(name).apply { isAccessible = true }.set(state, value) }
                }
            }
            compose.showPage {
                CompositionLocalProvider(LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalDensity provides Density(LocalDensity.current.density, fontScale)) { NativeLocalization(language) { TasksScreen(vm) } }
            }
            compose.waitUntil("the schedules", 20_000) { vm.data.value["crons"]?.rows("jobs")?.size == fixture.jobs.size }
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
            TimeZone.setDefault(previousZone)
        }
    }

    @Test fun pausedCardShowsItsCadenceWithoutTheStaleNextRun() = onSchedules({
        val now = Instant.now()
        job("paused", "Paused schedule", every(1), now.minusSeconds(60), last = now.minusSeconds(120), more = arrayOf(
            "enabled" to false, "state" to "paused", "paused_at" to iso(now.minusSeconds(90)), "last_status" to "ok"))
    }) { _, _ ->
        val tag = "schedule-description:paused"
        waitFor(tag)
        val text = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        assertEquals("Paused · Every minute", text)
    }

    @Test fun aPausedCardsVisibleCadenceSaysRunningUntilItsExecutionEnds() = onSchedules({
        val now = Instant.now()
        job("paused", "Paused schedule", every(1), now.minusSeconds(60), last = now.minusSeconds(120), more = arrayOf(
            "enabled" to false, "state" to "paused", "paused_at" to iso(now.minusSeconds(90)),
            "live_execution" to json("run_id" to "running-one", "state" to "running")))
    }) { vm, fixture ->
        val tag = "schedule-description:paused"
        waitFor(tag)
        val line = compose.onNodeWithTag(tag, useUnmergedTree = true)
        line.assertTextEquals("Running · Every minute")
        fixture.jobs.getValue("paused").remove("live_execution")
        compose.runOnIdle { vm.load("crons", "/api/crons", quiet = true) }
        compose.waitUntil("the execution ended", 10_000) {
            runCatching { line.fetchSemanticsNode().config[SemanticsProperties.Text].single().text == "Paused · Every minute" }.getOrDefault(false)
        }
        line.assertTextEquals("Paused · Every minute")
    }

    @Test fun sixJobsOfTheDayFoldToFourLanes() = onSchedules({
        job("watch", "Beacon: what needs you", cron("*/15 7-21 * * *"), today(20), (28..46).map { run(today(it / 4, it % 4 * 15)) }, today(11, 31), "prompt" to "<!-- BEACON_PROACTIVE_JOB:watch_email -->")
        job("news", "Morning news digest", cron("0 8,18 * * *"), today(18), listOf(run(today(8))), today(8, 3))
        job("backup", "Backup check", every(180), today(15), listOf(run(today(6)), run(today(9), "cron_incomplete_no_output")), today(9, 2))
        job("report", "Weekly report for the whole team with a name too long for one line", cron("30 16 * * *"), today(16, 30))
        job("evening", "Evening review", cron("0 21 * * *"), today(21))
        job("gym", "Gym reminder", json("kind" to "once", "display" to "once at 10:00"), null, listOf(run(today(10))), today(10, 1), "state" to "completed", "enabled" to false)
        job("hidden", "Beacon check-in", every(15), today(13), more = arrayOf("script" to "beacon-checkups.py"))
    }) { vm, _ ->
        compose.waitUntil("the runs", 20_000) { listOf("watch", "news", "backup", "gym").all { vm.data.value["cron-history:$it"] != null } }
        assertEquals("the next run first", listOf("backup", "report", "news", "watch").map { "schedule-ribbon-lane:$it" }, tags("schedule-ribbon-lane:"))
        assertTrue(shown("schedule-ribbon-dot:watch:0") && shown("schedule-ribbon-ring:watch:0"))
        assertTrue(spoken("watch"), spoken("watch").startsWith("What needs you, Ran ") && spoken("watch").contains(", Completed, Next: "))
        assertTrue(spoken("backup"), spoken("backup").contains(", Failed, Next: "))
        capture("folded")
        compose.onNodeWithTag("schedule-ribbon-fold").assertContentDescriptionEquals("Expand").performClick().assertContentDescriptionEquals("Collapse")
        assertEquals("the finished job last, Beacon's own check-in not at all", listOf("evening", "gym").map { "schedule-ribbon-lane:$it" }, tags("schedule-ribbon-lane:").drop(4))
        capture("expanded")
        runBlocking(Dispatchers.IO) { app.readTranslations("ar") }
        compose.runOnIdle { language = "ar" }
        compose.waitUntil("Arabic", 15_000) { !spoken("watch").startsWith("What needs you") }
        capture("arabic")
        compose.runOnIdle { language = "en"; fontScale = 2f }
        compose.waitForIdle()
        assertTrue("a lane grows with its text", bounds("schedule-ribbon-lane:report").height.value > 48f)
        capture("text-2x")
    }

    @Test fun aDayWithoutRunsLeavesNoGapAndTheRibbonComesOnScreen() = onSchedules({
        job("later", "Next week", every(20_160), Instant.now().plusSeconds(604_800))
    }) { vm, fixture ->
        waitFor("schedule-card:later")
        assertFalse(shown("schedule-today-ribbon"))
        fun top(tag: String) = (bounds(tag).top - bounds("schedules-list").top).value
        assertEquals("an empty row above the Inbox", 16f, top("inbox-section"), 1f)
        fixture.jobs.getValue("later").put("next_run_at", iso(today(20)))
        compose.runOnIdle { vm.load("crons", "/api/crons", quiet = true) }
        waitFor("schedule-today-ribbon")
        assertEquals(16f, top("schedule-today-ribbon"), 1f)
    }

    @Test fun aLaneOpensItsCardBelowEveryHeaderRow() = onSchedules({
        checkupCapabilities = json("timezone" to if (ZoneId.systemDefault().rules == ZoneOffset.UTC.rules) "Asia/Tokyo" else "UTC", "random_checkups" to false)
        hermesSettings = json("timezone" to "")
        (1..20).forEach { job("job-$it", "Job $it", every(1440), today(20, it), more = arrayOf("scheduler_heartbeat_age_s" to 600)) }
        job("done", "Dentist reminder", json("kind" to "once", "display" to "once at 10:00"), null, listOf(run(today(10))), today(10, 1), "state" to "completed", "enabled" to false)
    }) { vm, _ ->
        waitFor("schedule-ribbon-lane:job-1")
        waitFor("profile-hermes:phone-time-zone")
        compose.runOnIdle {
            vm.storeData("schedule-blueprints", json("blueprints" to JSONArray().put(json("key" to "brief", "title" to "Synthetic brief", "scheduleHuman" to "daily at 08:00"))))
            vm.storeData("crons", JSONObject(vm.data.value.getValue("crons").toString()).put("cron_unavailable", true).put("_error", "Synthetic failure"))
        }
        compose.onNodeWithTag("schedule-ribbon-fold").performClick()
        for (id in listOf("job-20", "job-7", "job-7")) {
            compose.onNodeWithTag("schedules-list").performScrollToIndex(0)
            compose.onNodeWithTag("schedule-ribbon-lane:$id").performScrollTo().performClick()
            compose.waitUntil("$id is not open on screen", 10_000) { runCatching { compose.onNodeWithTag("schedule-last:$id", useUnmergedTree = true).assertIsDisplayed() }.isSuccess }
        }
        compose.onNodeWithTag("schedules-list").performScrollToIndex(0)
        compose.onNodeWithTag("schedule-ribbon-lane:done").performScrollTo().performClick()
        compose.waitUntil("the finished job is not on screen", 10_000) { runCatching { compose.onNodeWithTag("completed-schedule:done").assertIsDisplayed() }.isSuccess }
    }

    @Test fun anOpenCardShowsTheRunThatStartsAndItsStop() = onSchedules({
        job("daily", "Daily digest", cron("0 20 * * *"), today(20), listOf(run(today(9))), today(9, 2))
    }) { vm, fixture ->
        waitFor("schedule-card:daily")
        compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:daily"))
        compose.onNodeWithTag("schedule-card:daily").performClick()
        waitFor("schedule-last:daily")
        assertFalse(shown("schedule-stop:daily"))
        fixture.cronRuns["daily"] = JSONArray(listOf(run(Instant.now(), "", active = true), run(today(9))))
        fixture.jobs.getValue("daily").put("prompt", "Synthetic change, so the list is a new one")
        compose.runOnIdle { vm.load("crons", "/api/crons", quiet = true) }
        waitFor("schedule-stop:daily")
        compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-stop:daily"))
        compose.onNodeWithText(" · Running", substring = true, useUnmergedTree = true).assertExists()
        // 235: the run history has the Stop too, on the line of the run that is going.
        compose.onNodeWithTag("schedule-run-stop:daily").assertExists()
    }

    @Test fun runsThatCouldNotBeReadAreThereWhenTheCardOpensAgain() = onSchedules({
        cronRunsStatus = 503
        job("daily", "Daily digest", cron("0 20 * * *"), today(20), listOf(run(today(9))), today(9, 2))
    }) { vm, fixture ->
        compose.waitUntil("no failed read", 20_000) { vm.data.value["cron-history:daily"]?.has("_error") == true }
        fixture.cronRunsStatus = null
        compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:daily"))
        compose.onNodeWithTag("schedule-card:daily").performClick()
        compose.waitUntil("the runs are still missing", 20_000) { compose.onAllNodesWithTag("schedule-run-open:chat-b", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        waitFor("schedule-ribbon-dot:daily:0")
    }

    @Test fun aRunThatComesDueIsFollowedToItsDot() = onSchedules({
        job("due", "Hourly check", every(60), Instant.now())
    }) { vm, fixture ->
        waitFor("schedule-card:due")
        val started = Instant.now()
        // Into the run's log, passed or not: both clocks and what the page holds at each step, then the time of every read.
        val clock = compose.mainClock.currentTime
        val trail = mutableListOf<String>()
        fun note(step: String) {
            val job = vm.data.value["crons"]?.rows("jobs")?.singleOrNull()
            val runs = vm.data.value["cron-history:due"]
            trail += "phone +${Instant.now().toEpochMilli() - started.toEpochMilli()} ms, page clock +${compose.mainClock.currentTime - clock} ms: $step; stop shown ${shown("schedule-stop:due")}, " +
                "live ${job?.optJSONObject("live_execution") != null}, last run ${job?.string("last_run_at")}, next ${job?.string("next_run_at")}, " +
                "runs read +${(runs?.optLong("_cached_at") ?: 0L) - started.toEpochMilli()} ms, active ${runs?.rows("runs")?.map { it.optBoolean("is_active") }}"
        }
        try {
            note("card shown")
            fixture.jobs.getValue("due").put("next_run_at", iso(started.plusSeconds(3600)))
                .put("live_execution", json("status" to "running", "claimed_at" to iso(started), "started_at" to iso(started)))
            note("Hermes runs the job")
            aMinuteLater()
            note("a minute later")
            waitFor("schedule-stop:due")
            note("Stop is there")
            fixture.cronRuns["due"] = JSONArray(listOf(run(started)))
            fixture.jobs.getValue("due").put("last_run_at", iso(Instant.now().plusSeconds(1))).put("live_execution", JSONObject.NULL)
            note("Hermes ended the run")
            aMinuteLater()
            note("a minute later")
            compose.waitUntil("the run did not end", 20_000) {
                assertFalse("the bar flashes at each minute's read", shown("schedules-refreshing"))
                !shown("schedule-stop:due")
            }
            note("Stop is gone")
            compose.waitUntil("no finished dot", 20_000) { spoken("due").contains("Completed") }
            assertTrue(shown("schedule-ribbon-dot:due:0"))
        } finally {
            runCatching { note("end") }
            trail += "reads: " + fixture.requests.filter { it.string("path").startsWith("/api/cron/jobs") }.joinToString { "+${it.optLong("at") - started.toEpochMilli()} ms ${it.string("path")}" }
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("due-run", trail.joinToString("\n")) })
        }
    }

    @Test fun runsAreReadOnceAndAgainOnlyAfterANewRun() = onSchedules({
        job("hourly", "Hourly", every(60), today(20), listOf(run(today(10))), today(10, 1))
        job("daily", "Daily", cron("0 21 * * *"), today(21), listOf(run(today(9))), today(9, 1))
        job("old", "Old", cron("0 22 * * *"), today(22), listOf(run(today(9).minusSeconds(86_400))), today(9).minusSeconds(86_300))
    }) { vm, fixture ->
        waitFor("schedule-ribbon-dot:hourly:0"); waitFor("schedule-ribbon-dot:daily:0")
        compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:daily"))
        compose.onNodeWithTag("schedules-list").performScrollToIndex(0)
        compose.waitForIdle()
        assertEquals(1 to 1, fixture.reads("hourly") to fixture.reads("daily"))
        fun query(id: String) = fixture.requests.first { it.string("path") == "/api/cron/jobs/$id/runs" }.string("query")
        assertTrue(query("hourly"), query("hourly").contains("limit=100"))
        assertTrue(query("daily"), query("daily").contains("limit=20"))
        fixture.cronRuns["hourly"] = JSONArray(listOf(run(today(11)), run(today(10))))
        fixture.jobs.getValue("hourly").put("last_run_at", iso(Instant.now().plusSeconds(1)))
        compose.runOnIdle { vm.load("crons", "/api/crons", quiet = true) }
        waitFor("schedule-ribbon-dot:hourly:1")
        assertEquals(2 to 1, fixture.reads("hourly") to fixture.reads("daily"))
    }

    @Test fun marksAndNeedleStayInTheLaneAtBothEndsOfTheDay() {
        val zone = ZoneId.of("Asia/Dubai")
        val start = Instant.parse("2026-12-20T20:00:00Z")
        val end = start.plusSeconds(86_399)
        val lane = TodayLane("ends", "Synthetic job", listOf(TodayMark(start, 0f, RunTick.Failed)), listOf(TodayMark(end, todayFraction(end, zone))))
        var now by mutableStateOf(start)
        var jumped = ""
        compose.showPage {
            CompositionLocalProvider(LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                NativeLocalization(language) { ScheduleTodayRibbon(listOf(lane), now, zone, ScheduleFormat(is24Hour = true, locale = Locale.US)) { jumped = it } }
            }
        }
        val arabic = runBlocking(Dispatchers.IO) { app.readTranslations("ar") }
        for (shownLanguage in listOf("en", "ar")) {
            compose.runOnIdle { language = shownLanguage }
            fun word(text: String) = if (shownLanguage == "ar") arabic.getString(text.lowercase()) else text
            val words = listOf("Synthetic job", word("Ran {0}").replace("{0}", "00:00"), word("Failed"), word("Next: {0}").replace("{0}", "23:59")).joinToString(", ")
            compose.waitUntil("not spoken once as: $words", 15_000) { spoken("ends") == words }
            for (time in listOf(start, end)) {
                compose.runOnIdle { now = time }
                val whole = bounds("schedule-ribbon-lane:ends")
                assertTrue(whole.height.value >= 47.9f)
                for (tag in listOf("dot:ends:0", "ring:ends:0", "now:ends")) {
                    val mark = bounds("schedule-ribbon-$tag")
                    assertTrue("$shownLanguage $time $tag $mark outside $whole", mark.left >= whole.left && mark.right <= whole.right && mark.bottom <= whole.bottom)
                    assertTrue("$shownLanguage $tag crosses the name", mark.top >= bounds("schedule-ribbon-name:ends").bottom)
                }
            }
            assertEquals("the day starts at the reading side", shownLanguage == "en", bounds("schedule-ribbon-dot:ends:0").left < bounds("schedule-ribbon-ring:ends:0").left)
        }
        compose.onNodeWithTag("schedule-ribbon-lane:ends").performClick()
        assertEquals("ends", jumped)
    }
}
