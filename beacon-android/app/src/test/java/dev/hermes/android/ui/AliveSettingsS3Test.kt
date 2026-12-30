package dev.hermes.android.ui

import dev.hermes.android.core.hermesStampMillis
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativeSkillUsage
import dev.hermes.android.data.PIN_PATH
import dev.hermes.android.data.NativeOperationPolicy
import dev.hermes.android.data.WaitingChange
import dev.hermes.android.data.memoryEntries
import dev.hermes.android.data.parseCurator
import dev.hermes.android.data.parseNativeSkills
import dev.hermes.android.data.parseWaitingChanges
import dev.hermes.android.data.pendingDecision
import dev.hermes.android.data.waitingChangeDetail
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rows 372, 375, 376, 377 and 378 (round 3, alive-settings S3 slice 2): the decisions behind the Skills and Memory pages.
 * The pages themselves are captured by AliveSettingsS3ShotsTest and driven by AliveSettingsS3RowsTest.
 */
class AliveSettingsS3Test {
    private val now = 1_795_000_000_000L
    private val day = 24L * 60L * 60L * 1_000L

    private fun stamp(millis: Long) = java.time.Instant.ofEpochMilli(millis).toString()

    private fun skill(name: String, createdDaysAgo: Long? = null, patchedDaysAgo: Long? = null, createdBy: String = "agent", state: String = "active") =
        NativeSkill(name, "Does one thing.", "code", true, "learned", usage = NativeSkillUsage(
            uses = if (patchedDaysAgo == null) 0 else 4,
            lastPatchedAt = patchedDaysAgo?.let { stamp(now - it * day) }.orEmpty(),
            createdAt = createdDaysAgo?.let { stamp(now - it * day) }.orEmpty(),
            createdBy = createdBy, state = state,
        ))

    // --- 375 ---

    /** Skills Hermes made or changed inside the window, newest first, and nothing else. */
    @Test fun aLongFirstLineRemainsWhole() {
        val line = "Long synthetic note ".repeat(12)
        assertEquals(line.trim(), noteTitle(line + "\nBody"))
    }

    @Test fun theStripHoldsWhatHermesMadeOrChangedLatelyNewestFirst() {
        val skills = listOf(
            skill("old", createdDaysAgo = 30),
            skill("yesterday", createdDaysAgo = 2, patchedDaysAgo = 1),
            skill("today", createdDaysAgo = 3, patchedDaysAgo = 0),
            skill("installed", createdDaysAgo = 1, createdBy = "installed"),
            NativeSkill("handwritten", "No record at all.", "code", true, "bundled"),
            skill("twoWeeksAgo", createdDaysAgo = 13),
        )
        // Newest moment first: today's patch, then yesterday's, then the one merely made inside the window.
        assertEquals(listOf("today", "yesterday", "twoWeeksAgo"), justLearnedSkills(skills, now).map { it.name })
        // The window is Hermes' own two weeks, and nothing older wears a dot.
        assertEquals(listOf("today", "yesterday", "twoWeeksAgo"), justLearnedSkills(skills, now, days = 14).map { it.name })
        // The window is inclusive at its own edge, and a day past it is out.
        assertEquals(listOf("edge"), justLearnedSkills(listOf(skill("edge", createdDaysAgo = 14)), now).map { it.name })
        assertEquals(emptyList<String>(), justLearnedSkills(listOf(skill("old", createdDaysAgo = 15)), now).map { it.name })
        // A patched skill counts even when Hermes did not make it: Hermes changed it.
        assertTrue(justLearnedSkills(listOf(skill("installed", patchedDaysAgo = 0, createdBy = "installed")), now).isNotEmpty())
    }

    /** With nothing to show the strip is gone, not an empty strip on the page. */
    @Test fun theStripHidesWhenNothingIsNew() {
        assertEquals(emptyList<NativeSkill>(), justLearnedSkills(listOf(skill("old", createdDaysAgo = 90)), now))
        assertEquals(emptyList<NativeSkill>(), justLearnedSkills(emptyList(), now))
        assertEquals("an unreadable clock draws no strip rather than every skill", emptyList<NativeSkill>(), justLearnedSkills(listOf(skill("today", createdDaysAgo = 0)), 0))
        assertEquals(JustLearnedMax, justLearnedSkills((1..12).map { skill("s$it", createdDaysAgo = it.toLong()) }, now).size)
    }

    /**
     * 1.5 s on screen is all the dot needs, and the marks are the phone's own cache, so a restart does not claim the same
     * skill is new again (the Honor phone kills the process, and process memory lost the marks on every launch).
     */
    @Test fun theUnseenDotFollowsThePhonesOwnMarks() {
        assertEquals(1_500L, JustLearnedDotMs)
        val learned = listOf(skill("today", createdDaysAgo = 0), skill("yesterday", patchedDaysAgo = 1))
        assertEquals(setOf("today", "yesterday"), unseenLearned(learned, emptySet()))
        assertEquals(setOf("yesterday"), unseenLearned(learned, setOf("today")))
        assertEquals(emptySet<String>(), unseenLearned(learned, setOf("today", "yesterday")))
        assertEquals("nothing learned, nothing dotted", emptySet<String>(), unseenLearned(emptyList(), setOf("today")))
    }

    // --- 376 ---

    /** A stale skill says so in Hermes' own word, and an active one stays quiet. */
    @Test fun aStaleOrArchivedSkillShowsItsOwnState() {
        assertEquals("Stale", skillStateLabel("stale"))
        assertEquals("Archived", skillStateLabel("archived"))
        assertNull("an active skill is the ordinary case", skillStateLabel("active"))
        assertNull(skillStateLabel(""))
        assertEquals("Made by Hermes", skillMaker("agent"))
        assertEquals("Made by Hermes", skillMaker("learn"))
        assertEquals("Installed", skillMaker("installed"))
        assertEquals("an unmarked record claims nothing", "", skillMaker(""))
        val figures = skillFigures(skill("today", createdDaysAgo = 3, patchedDaysAgo = 1))
        assertEquals(4, figures.uses)
        assertEquals(now - day, figures.updatedAt)
        assertEquals("Made by Hermes", figures.maker)
    }

    /** Lock is Hermes' own route, now open to the phone; Pin has no route upstream and goes through the plugin's. */
    @Test fun theTwoSwitchesReachHermesOwnRecords() {
        assertTrue("PUT /api/skills/lock is Hermes' route for the lock flag", NativeOperationPolicy.direct("/api/skills/lock", "PUT"))
        assertTrue("and reading the list stays open", NativeOperationPolicy.direct("/api/skills", "GET"))
        assertEquals("/api/plugins/beacon/mobile/skills/pin", PIN_PATH)
        assertTrue("the pin route is the plugin's own namespace", NativeOperationPolicy.direct(PIN_PATH, "PUT"))
        assertTrue("the curator's report and controls are Hermes' own routes", NativeOperationPolicy.direct("/api/curator", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/curator/paused", "PUT"))
        assertTrue(NativeOperationPolicy.direct("/api/curator/run", "POST"))
    }

    /** The phone reads the usage figures Hermes' sidecar holds, and never invents one it did not send. */
    @Test fun aSkillRowCarriesItsOwnUsageRecord() {
        val response = JSONObject(
            """{"items":[{"name":"deploy-watch","description":"Watches the deploy.","category":"code","enabled":true,
               "essential":false,"provenance":"learned","requirements":[],
               "usage":{"uses":12,"views":3,"patches":2,"last_used_at":"2026-12-14T10:00:00+00:00",
               "last_patched_at":"2026-12-13T09:00:00+00:00","created_at":"2026-12-01T08:00:00+00:00",
               "created_by":"agent","state":"stale","pinned":true,"locked":false}},
               {"name":"plain","description":"No record.","category":"code","enabled":true,"essential":false,
               "provenance":"bundled","requirements":[]}]}""",
        )
        val rows = parseNativeSkills(response)
        val watched = rows.single { it.name == "deploy-watch" }.usage
        assertEquals(12, watched.uses)
        assertEquals("stale", watched.state)
        assertTrue(watched.pinned)
        assertTrue(!watched.locked)
        assertEquals(hermesStampMillis("2026-12-13T09:00:00+00:00"), watched.newestAt)
        val plain = rows.single { it.name == "plain" }.usage
        assertEquals(0, plain.uses)
        assertEquals("active", plain.state)
        assertEquals("", plain.createdBy)
        assertEquals(0L, plain.newestAt)
    }

    /** Hermes writes its own records with a +00:00 offset, which Instant.parse alone refuses. */
    @Test fun aHermesStampIsReadInBothOfItsForms() {
        assertEquals(hermesStampMillis("2026-12-14T10:00:00Z"), hermesStampMillis("2026-12-14T10:00:00+00:00"))
        assertTrue(hermesStampMillis("2026-12-14T10:00:00+00:00") > 0)
        assertEquals("a stamp no one can read is not now", 0L, hermesStampMillis("not a date"))
        assertEquals(0L, hermesStampMillis(null))
        assertEquals(0L, hermesStampMillis(""))
    }

    // --- 377 ---

    /**
     * The next run is the last one plus Hermes' own interval: the two numbers it sends are all the page needs. The fixture is
     * exactly the seven fields `/api/curator` writes (status.py:854-868), which carry no stale or archived count at all.
     */
    @Test fun theTidyUpReportReadsLastAndNextRun() {
        val report = parseCurator(JSONObject(
            """{"enabled":true,"paused":false,"interval_hours":24,"last_run_at":"2026-12-14T03:00:00+00:00",
               "min_idle_hours":2,"stale_after_days":30,"archive_after_days":60}""",
        ))
        assertEquals(24, report.intervalHours)
        assertEquals(hermesStampMillis("2026-12-14T03:00:00+00:00"), report.lastRunMillis)
        assertEquals(hermesStampMillis("2026-12-15T03:00:00+00:00"), report.nextRunMillis)
        assertTrue(!report.paused)
        // A report with no interval or no run has no next run to promise.
        assertEquals(0L, parseCurator(JSONObject("""{"last_run_at":"2026-12-14T03:00:00+00:00"}""")).nextRunMillis)
        assertEquals(0L, parseCurator(JSONObject("""{"interval_hours":24}""")).nextRunMillis)
        // The stale count the card shows is Hermes' own lifecycle word on the skills the page already holds.
        val skills = listOf(skill("a", state = "stale"), skill("b", state = "stale"), skill("c"))
        assertEquals(2, skills.count { it.usage.state == "stale" })
        // Hermes' two switches parse as Hermes writes them.
        assertTrue(parseCurator(JSONObject("""{"paused":true}""")).paused)
        assertTrue(!parseCurator(JSONObject("""{"enabled":false}""")).enabled)
    }

    /**
     * Next run reads in Beacon's own words, not the phone's language: a moment already past is Due (the curator also waits for
     * idle time, agent/curator.py:168-178), a curator Hermes turned off promises no run, and the rest is the interval's wait.
     */
    @Test fun theNextRunRowSaysDueAndOff() {
        assertEquals("Due", nextRunKey(now, now - 60_000L, true))
        assertEquals("Due", nextRunKey(now, now, true))
        assertEquals("Off", nextRunKey(now, now + 3_600_000L, false))
        assertEquals("In {0}", nextRunKey(now, now + 3_600_000L, true))
        assertEquals("Not set", nextRunKey(now, 0L, true))
        assertEquals("Not set", nextRunKey(0L, now + 3_600_000L, true))
        // One number in one unit: a wait under a minute still reads a minute, never "0 min".
        assertEquals(1L, nextRunCount(now, now + 30_000L))
        assertEquals(5L, nextRunCount(now, now + 5 * 3_600_000L))
        assertEquals(3L, nextRunCount(now, now + 3 * day))
    }

    /** 376: Pin is offered only where Hermes would keep it; Lock is not curation-gated, so it stays on every skill. */
    @Test fun onlySkillsHermesMadeOfferPin() {
        assertTrue(skillCanPin(NativeSkill("a", "", "code", true, "agent")))
        assertTrue("Hermes refuses bundled skills", !skillCanPin(NativeSkill("b", "", "code", true, "bundled")))
        assertTrue("and hub-installed ones", !skillCanPin(NativeSkill("c", "", "code", true, "hub")))
        assertTrue("and externally authored ones", !skillCanPin(NativeSkill("d", "", "code", true, "external")))
        assertTrue("an unanswered origin offers nothing", !skillCanPin(NativeSkill("e", "", "code", true, "")))
        assertTrue(skillCanPin(NativeSkill("f", "", "code", true, " Agent ")))
    }

    // --- 378 ---

    /** The first line is the title, with the heading marks people type taken off, and the rest is the body. */
    @Test fun aNoteIsTitledByItsFirstLine() {
        assertEquals("Work hours", noteTitle("# Work hours\nCalls before 18:00. Keep Fridays free."))
        assertEquals("Work hours", noteTitle("## Work hours\nBody"))
        assertEquals("Prefers short replies.", noteTitle("Prefers short replies."))
        assertEquals("second line", noteTitle("\n\nsecond line\nthird"))
        assertEquals("Calls before 18:00. Keep Fridays free.", noteBody("# Work hours\nCalls before 18:00. Keep Fridays free."))
        assertEquals("", noteBody("Only a title."))
    }

    /** A note whose digest the phone has not cached is new; the same note twice is one digest. */
    @Test fun onlyUncachedNotesAreNew() {
        val entries = listOf("# Work hours\nCalls before 18:00.", "About me: Dubai.")
        val digest = noteDigest("About me: Dubai.")
        assertEquals(digest, noteDigest("  About me: Dubai.  "))
        assertTrue(digest != noteDigest("# Work hours\nCalls before 18:00."))
        assertEquals(setOf(0, 1), newNoteIndices(entries, emptySet()))
        assertEquals(setOf(0), newNoteIndices(entries, setOf(digest)))
        assertEquals(emptySet<Int>(), newNoteIndices(entries, entries.map(::noteDigest).toSet()))
        // No stored digests is the baseline, not a document whose every note is new: the visit records them and dots nothing.
        assertEquals(emptySet<Int>(), unseenNoteIndices(entries, null))
        assertEquals(setOf(0), unseenNoteIndices(entries, setOf(digest)))
        // The two notes a document holds are what its tab counts.
        assertEquals(2, memoryEntries("# Work hours\n§\nAbout me: Dubai.").size)
    }

    // --- 372 ---

    /** The plugin's waiting list parses into the two kinds of change Hermes stages. */
    @Test fun theWaitingListIsHermesOwnRecords() {
        val rows = parseWaitingChanges(JSONObject(
            """{"rows":[
               {"id":"mem_1","subsystem":"memory","action":"replace","summary":"Memory batch: 2 changes",
                "created_at":1765000000,"name":"","gist":""},
               {"id":"skl_2","subsystem":"skills","action":"patch","summary":"Skill patched: inbox-triage",
                "name":"inbox-triage","gist":"inbox-triage · SKILL.md"}],
               "profile":"default"}""",
        ))
        assertEquals(listOf("mem_1", "skl_2"), rows.map { it.id })
        // The card's one line names the skill; the diff Hermes wrote is the card's preview, not its title line.
        assertEquals("inbox-triage", waitingChangeDetail(rows[1]))
        assertEquals("Memory batch: 2 changes", waitingChangeDetail(rows[0]))
        // Anything that is not one of Hermes' two subsystems is not a waiting change.
        assertEquals(0, parseWaitingChanges(JSONObject("""{"rows":[{"id":"x","subsystem":"cron"}]}""")).size)
        assertEquals(0, parseWaitingChanges(JSONObject("{}")).size)
    }

    /** The tap sends the record's id, its subsystem and the one decision: the handler `/memory approve` runs. */
    @Test fun aTapsDecisionIsHermesOwnApprove() {
        val change = WaitingChange("mem_1", "memory", "replace", "Memory batch: 2 changes")
        assertEquals("mem_1", pendingDecision(change, true).getString("id"))
        assertEquals("memory", pendingDecision(change, true).getString("subsystem"))
        assertEquals("approve", pendingDecision(change, true).getString("decision"))
        assertEquals("discard", pendingDecision(change, false).getString("decision"))
        assertEquals(3, pendingDecision(change, true).length())
        assertTrue("the route is the plugin's own", NativeOperationPolicy.direct("/api/plugins/beacon/mobile/pending-changes/decision", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/beacon/mobile/pending-changes", "GET"))
    }

    /** The two Settings rows carry the count until nothing waits, and say nothing once the list is empty. */
    @Test fun theSettingsRowsCarryTheWaitingCount() {
        val two = settingsRowSummary(settingsSummary("Skills", SettingsSnapshot(waitingSkills = 2, skillsOn = 9))) { it }
        assertEquals("2 waiting", two.statusLabel)
        assertEquals(SettingsStatus.Attention, two.status)
        assertTrue("the other value is still there", two.value.startsWith("9"))
        val empty = settingsRowSummary(settingsSummary("Skills", SettingsSnapshot(waitingSkills = 0, skillsOn = 9))) { it }
        assertEquals("", empty.statusLabel)
        assertNull(empty.status)
        val memory = settingsRowSummary(settingsSummary("Memory", SettingsSnapshot(waitingMemory = 1))) { it }
        assertEquals("1 waiting", memory.statusLabel)
        assertNull(settingsRowSummary(settingsSummary("Memory", SettingsSnapshot(waitingMemory = 0))) { it }.status)
        assertNull("unread is not zero", settingsRowSummary(settingsSummary("Memory", SettingsSnapshot())) { it }.status)
    }
}
