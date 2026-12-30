package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeOperationPolicy
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.profileNameProblem
import dev.hermes.android.data.ProfileNameProblem
import dev.hermes.android.data.suggestedProfileName
import dev.hermes.android.data.typedProfileName
import dev.hermes.android.tasks.scheduleRunLive
import dev.hermes.android.tasks.ScheduleFormat
import androidx.compose.ui.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Wave S3 of the settings lane: the rows' own rules, as plain functions, without a screen. */
class SettingsS3Test {
    // 76 + 471: three groups, every row a page.

    @Test fun theHubIsThreeGroupsAndEveryRowOpensItsOwnPage() {
        assertEquals(listOf("Assistant", "Knowledge", "Abilities", "Work", "This phone", "Server"), settingsHubSections.keys.toList())
        for (row in settingsHubRoutes) assertFalse("$row opens a page, not a category list", settingsRoute(row).startsWith("category:"))
        assertEquals("A saved category opens the page it held", "System", normalizeSettingsPage("category:Server"))
        assertEquals("Profiles", normalizeSettingsPage("Models & tools"))
        assertEquals("", normalizeSettingsPage("category:NoSuchPage"))
    }

    // 80: what this computer cannot run is one section at the end.

    @Test fun theSkillsThisComputerCannotRunFoldIntoOneSectionAtTheEnd() {
        fun skill(name: String, category: String, unavailable: Boolean = false) =
            NativeSkill(name, "", category, false, "agent", if (unavailable) listOf("Host platform does not match macOS") else emptyList())
        val sections = skillSections(listOf(skill("notes", "apple", unavailable = true), skill("search", "general"),
            skill("imessage", "apple"), skill("slides", "apple", unavailable = true)))
        assertEquals("The runnable Apple skill keeps its category, and the two macOS-only ones fold together last",
            listOf("apple" to listOf("imessage"), "general" to listOf("search"), UnavailableSkillsSection to listOf("notes", "slides")),
            sections.map { section -> section.first to section.second.map { it.name } })
        assertEquals("Nothing unusable leaves the list", 4, sections.sumOf { it.second.size })
        assertEquals("One category alone needs no heading", listOf(null), skillSections(listOf(skill("search", "general"))).map { it.first }.take(1))
    }

    // 235: Stop only while a run is live, and the route is Hermes' own cancel.

    @Test fun stopIsOnlyOfferedWhileARunIsLiveAndCallsHermesCancel() {
        assertTrue(scheduleRunLive(json("state" to "running")))
        assertTrue(scheduleRunLive(json("state" to "claimed")))
        assertTrue("A live run in the history is a live run", scheduleRunLive(json("state" to "scheduled"), json("runs" to JSONArray(listOf(json("is_active" to true))))))
        assertFalse(scheduleRunLive(json("state" to "scheduled")))
        assertFalse(scheduleRunLive(json("state" to "scheduled"), json("runs" to JSONArray(listOf(json("is_active" to false))))))
        assertFalse("A paused schedule is not a live run", scheduleRunLive(json("state" to "paused")))
        assertTrue(NativeOperationPolicy.direct("/api/cron/jobs/job-1/cancel", "POST"))
        assertFalse("An unknown cron route stays closed", NativeOperationPolicy.direct("/api/cron/jobs/job-1/cancel-now", "POST"))
    }

    // 223: Hermes' own pressure, and no line when it is fine or unknown.

    @Test fun onlyAPressureHermesCallsAboveOkDrawsALine() {
        assertEquals(listOf("Disk"), serverPressureLines(NativeServerState(diskPressure = "elevated")).map { it.label })
        assertEquals(SettingsStatus.Attention, serverPressureLines(NativeServerState(diskPressure = "elevated")).single().status)
        assertEquals(SettingsStatus.Error, serverPressureLines(NativeServerState(memoryPressure = "critical")).single().status)
        assertEquals(listOf("Memory"), serverPressureLines(NativeServerState(memoryPressure = "elevated")).map { it.label })
        assertEquals("Hermes' four words are ok, elevated, critical and unknown: there is no \"high\"", emptyList<String>(),
            serverPressureLines(NativeServerState(diskPressure = "high", memoryPressure = "high")).map { it.label })
        assertEquals(emptyList<String>(), serverPressureLines(NativeServerState(diskPressure = "ok", memoryPressure = "unknown")).map { it.label })
        assertEquals(emptyList<String>(), serverPressureLines(NativeServerState()).map { it.label })
        assertEquals("3.1 GB", serverFreeSpace(3174, java.util.Locale.ROOT))
        assertEquals("900 MB", serverFreeSpace(900, java.util.Locale.ROOT))
        assertEquals("Both pressure names reach uiText through a variable, so both must be translated", listOf("Disk", "Memory"), ServerPressureStrings)
    }

    // 241: what the update waits for, and how long Hermes has left.

    @Test fun anUpdateSaysWhatItWaitsForAndHowLongIsLeft() {
        val status = json("waiting_for_idle" to true, "wait_remaining_s" to 250,
            "active_work" to JSONArray(listOf(json("kind" to "chat"), json("kind" to "session"), json("kind" to "cron"))))
        val wait = updateWait(status)!!
        assertEquals(2, wait.chats)
        assertEquals(1, wait.jobs)
        assertEquals(250, wait.remainingSeconds)
        assertTrue(wait.waiting)
        assertEquals("4:10", updateWaitClock(250))
        assertEquals("A wait with no cap says no time", "", updateWaitClock(-1))
        assertNull("An update that does not wait has nothing to say", updateWait(json("waiting_for_idle" to false, "active_work" to JSONArray(listOf(json("kind" to "chat"))))))
        assertNull(updateWait(null))
        assertEquals(UpdateWait(0, 0, 12).waiting, false)
        // Fail-open on an older Hermes: Cancel is offered only when Hermes' own status says it can cancel (no route, no button).
        assertTrue(updateWait(json("waiting_for_idle" to true, "can_cancel" to true, "active_work" to JSONArray(listOf(json("kind" to "chat")))))!!.canCancel)
        assertFalse("A Hermes without the cancel route sends no can_cancel", updateWait(json("waiting_for_idle" to true, "active_work" to JSONArray(listOf(json("kind" to "chat")))))!!.canCancel)
    }

    // 289: Hermes' own suggestion rule, applied as a name is typed.

    @Test fun aTypedProfileNameIsFixedTheWayHermesFixesIt() {
        assertEquals("work-bot", suggestedProfileName("Work Bot!"))
        assertEquals("work_bot", suggestedProfileName("  Work_bot  "))
        assertEquals("Hermes keeps its dashes: only the run of illegal characters becomes one", "a-b-----c", suggestedProfileName("a &*() b --- c"))
        for (none in listOf("", "!!!", "عمل")) assertEquals("Nothing usable is no name: $none", ProfileNameProblem.Empty, profileNameProblem(suggestedProfileName(none), emptyList()))
        assertEquals(64, suggestedProfileName("x".repeat(80)).length)
        assertEquals("Cuts after the ends are stripped, like Hermes", 64, suggestedProfileName("_" + "x".repeat(80)).length)
        assertNull(profileNameProblem(suggestedProfileName("Work Bot!"), listOf("default")))
        assertEquals("Beacon's reserved names still apply after the fix", ProfileNameProblem.Reserved, profileNameProblem(suggestedProfileName("Default"), emptyList()))
        assertEquals("A typed name keeps its trailing dash so the next word is not glued on", "work-", typedProfileName("Work "))
        assertEquals("Every character outside the rule becomes one dash", "a-b", typedProfileName("a!b"))
    }

    // 287 and 288: the words a field shows, and when a form counts as edited.

    @Test fun aFieldSaysWhatIsWrongUnderItselfBeforeSave() {
        val required = Field("name", "Name", required = true)
        assertEquals("Required", formFieldProblem(required, "", locale = java.util.Locale.ROOT))
        assertNull(formFieldProblem(required, "Maya", locale = java.util.Locale.ROOT))
        val count = Field("pinned_sessions_limit", "Pinned chats", type = FieldType.INTEGER, help = "")
        assertNull(formFieldProblem(count, "10", locale = java.util.Locale.ROOT))
        assertEquals("Enter a whole number.", formFieldProblem(count, "ten", locale = java.util.Locale.ROOT))
        assertEquals("The sentence is the phone's, and only the bounds are data", "Pinned chats must be between 1 and 99.", formFieldProblem(count, "200", locale = java.util.Locale.ROOT))
        assertEquals("A range is help text before anything is typed", "Between 1 and 99", settingHelp(count, "Between {0} and {1}", java.util.Locale.ROOT))
        assertEquals("A field without a bound keeps its own help", "Pick one", settingHelp(Field("x", "X", help = "Pick one"), "Between {0} and {1}", java.util.Locale.ROOT))
    }

    @Test fun aFormWithNothingTypedInItAsksNothing() {
        val form = ActionForm("New server", "/api/mcp/servers", listOf(Field("url", "URL")), seed = json("url" to ""))
        assertFalse(formHasEdits(form))
        assertTrue(formHasEdits(form.copy(values = mapOf("url" to "https://example.com"))))
        assertFalse("A seeded value the owner did not touch is not an edit", formHasEdits(form.copy(seed = json("url" to "https://example.com"), values = mapOf("url" to "https://example.com"))))
        assertFalse("A blank is never an edit", formHasEdits(form.copy(values = mapOf("url" to "   "))))
        val saved = form.copy(seed = json("url" to "https://example.com"), values = mapOf("url" to "https://example.com"))
        assertTrue("Clearing a saved value is an edit, so leaving the form asks", formHasEdits(saved.copy(values = mapOf("url" to ""))))
        assertFalse("A key the form does not draw is not compared with the seed", formHasEdits(saved.copy(values = mapOf("url" to "https://example.com", "_mode" to "other"))))
    }

    // 285: Android's own contrast answers, and the grey a light backdrop can hold.

    @Test fun androidContrastTurnsGlassSolidAndItsGreyClearsTheTextRule() {
        assertFalse("The default level keeps the glass", androidContrast(dark = false, level = 0f).solid)
        assertTrue("Medium is where surfaces go solid", androidContrast(false, 0.5f).solid)
        assertTrue(androidContrast(false, 1f).solid)
        assertTrue("High-contrast text alone is enough", androidContrast(false, 0f, highText = true).solid)
        assertTrue("A solid surface parts from the one beside it", androidContrast(false, 1f).strongBorders)
        assertFalse(androidContrast(false, 0f).strongBorders)
        assertEquals("The dark theme keeps its own grey", DarkGlassTokens.textSecondary, androidContrast(true, 1f).grey)
        assertEquals(LightOnBackdropGrey, androidContrast(false, 0f).grey)
        val sea = Color(0xFF86B4D2)
        assertTrue("The light grey clears 4.5:1 over the sea band, the lightest stop it sits on",
            nativeContrast(LightOnBackdropGrey, sea) >= 4.5f)
        assertTrue("The ink this row replaced is the one that failed it",
            nativeContrast(Color(0xFF49453F), sea) < 4.5f)
    }

    // 233: the model picker's own gauge and cooldowns.

    @Test fun thePickerReadsHermesOwnUsageAndCooldowns() {
        val provider = json("slug" to "openai-codex",
            "usage" to json("windows" to JSONArray(listOf(json("label" to "5 h", "used_percent" to 43.0, "resets_at" to "2026-12-15T14:10:00Z")))),
            "limit" to json("scope" to "models", "models" to json("gpt-5" to "2026-12-15T15:00:00Z")))
        val before = java.time.Instant.parse("2026-12-15T09:00:00Z")
        val usage = pickerUsage(provider, before)!!
        assertEquals(43, usage.usedPercent)
        assertEquals("The plan's own window label", "5 h", usage.label)
        assertEquals("A cooled model is cooled until Hermes says", "2026-12-15T15:00:00Z", pickerCooldown(provider, "gpt-5", before))
        assertNull(pickerCooldown(provider, "other", before))
        assertEquals("A limit whose reset has passed is over, so the model reopens by itself",
            null, pickerCooldown(provider, "gpt-5", java.time.Instant.parse("2026-12-15T15:00:01Z")))
        assertEquals("An account-wide cooldown passes the same way", null,
            pickerCooldown(json("limit" to json("resets_at" to "2026-12-15T10:00:00Z")), "any", java.time.Instant.parse("2026-12-15T11:00:00Z")))
        assertNull("A provider that reports nothing draws no gauge", pickerUsage(json("slug" to "custom"), before))
        val plan = pickerUsage(json("plan_usage" to json("gauges" to JSONArray(listOf(json("label" to "Monthly", "left_fraction" to 0.1, "resets_at_ms" to before.plusSeconds(3_600).toEpochMilli()))))), before)
        assertEquals("A left fraction is the other side of a used percentage", 90, plan!!.usedPercent)
        // Should 4: the tightest live window is the one the header shows, and a rolled-over window is no window at all.
        val two = json("usage" to json("windows" to JSONArray(listOf(
            json("label" to "5 h", "used_percent" to 12.0, "resets_at" to "2026-12-15T14:10:00Z"),
            json("label" to "Week", "used_percent" to 71.0, "resets_at" to "2026-12-18T14:10:00Z")))))
        assertEquals("Week", pickerUsage(two, before)!!.label)
        assertEquals(71, pickerUsage(two, before)!!.usedPercent)
        val rolledOver = json("usage" to json("windows" to JSONArray(listOf(
            json("label" to "Expired", "used_percent" to 99.0, "resets_at" to "2026-12-14T14:10:00Z"),
            json("label" to "5 h", "used_percent" to 30.0, "resets_at" to "2026-12-15T14:10:00Z")))))
        assertEquals("A passed reset drops out, as in Hermes' own picker", "5 h", pickerUsage(rolledOver, before)!!.label)
    }

    // 233 and Should 4: a reset wears the phone's clock, and the day whenever it is not today.

    @Test fun aResetWearsThePhoneClockAndTheDayItHappens() {
        val zone = java.time.ZoneId.systemDefault()
        fun stamp(day: Int, hour: Int, minute: Int) = java.time.LocalDateTime.of(2026, 12, day, hour, minute).atZone(zone).toInstant().toString()
        val now = java.time.LocalDateTime.of(2026, 12, 15, 9, 0).atZone(zone).toInstant()
        val format = ScheduleFormat(is24Hour = true, locale = java.util.Locale.ROOT, dayPattern = "d MMM", dateTimePattern = "d MMM, HH:mm")
        assertEquals("A reset later today is the clock alone", "14:10", pickerResetClock(stamp(15, 14, 10), format, now))
        assertEquals("A reset days away says its day too, never as if it were today", "19 Dec, 14:10",
            pickerResetClock(stamp(19, 14, 10), format, now))
        assertEquals("A stamp this phone cannot read stays exactly as Hermes wrote it", "when it resets", pickerResetClock("when it resets", format, now))
    }
}
