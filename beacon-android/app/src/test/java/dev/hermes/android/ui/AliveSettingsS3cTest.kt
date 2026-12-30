package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import dev.hermes.android.core.Release
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeCheckpoint
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.memoryEntries
import dev.hermes.android.data.memorySeenFrom
import dev.hermes.android.data.parseServerLogLine
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.updates.AppUpdateUi
import dev.hermes.android.updates.PluginRow
import dev.hermes.android.updates.RELEASE_NOTES_TEASER_BULLETS
import dev.hermes.android.updates.UpdatePhase
import dev.hermes.android.updates.pluginVersionChip
import dev.hermes.android.updates.releaseNotesFor
import dev.hermes.android.updates.releaseNotesTeaser
import dev.hermes.android.updates.releaseNotesText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.util.Locale

/**
 * Rows 383, 384, 385, 387, 388, 389, 391, 392, 393, 394, 395, 396 and 397 (round 3, alive-settings S3): the parts of those pages that
 * can be decided without a phone. Every figure is read from a payload shaped as Hermes writes it — its log format
 * (hermes_logging.py `_LOG_FORMAT`), its update receipt stages, `/api/analytics/usage`'s `tools` rows, `/api/commands/catalog`'s
 * `categories`, `/api/profiles`' three fields, `/api/ops/checkpoints`' rows and `session.stats`' counters — so a row cannot pass by
 * agreeing with a default the phone invented.
 */
class AliveSettingsS3cTest {
    private val now = 1_795_000_000_000L
    private val utc: ZoneId = ZoneId.of("UTC")

    private fun log(time: String, level: String, source: String, message: String) = "2026-12-15 $time,123 $level $source: $message"

    // --- 383 ---

    /** Three identical lines are one row that says ×3, and the indented lines under a record are its traceback, kept whole. */
    @Test fun theLogRowsFoldRepeatsAndTracebacks() {
        val repeated = List(3) { log("09:12:33", "ERROR", "gateway.poll", "dropped the poll") }
        val folded = serverLogRows(repeated)
        assertEquals("three identical consecutive lines are one row", 1, folded.size)
        assertEquals(3, folded.single().repeats)
        assertEquals("dropped the poll", folded.single().entry?.message)

        val failing = listOf(
            log("09:13:01", "ERROR", "gateway.write", "Traceback (most recent call last):"),
            "  File \"gateway/state.py\", line 42, in write",
            "    raise PermissionError(refused)",
            "PermissionError: refused",
            log("09:13:02", "INFO", "gateway.run", "retrying in 2s"),
        )
        val rows = serverLogRows(failing)
        assertEquals("a traceback folds under its own line", 2, rows.size)
        assertEquals(3, rows.first().traceback.size)
        assertEquals("a plain ERROR is red: it is what the Logs page is for", SettingsStatus.Error, logLevelStatus(rows.first().entry))
        assertEquals("an ordinary line keeps the quiet hairline", SettingsStatus.Off, logLevelStatus(parseServerLogLine("2026-12-15 09:13:05,000 INFO gateway.run: ordinary")))
        assertEquals("a refused write is an alarm", SettingsStatus.Error, logLevelStatus(parseServerLogLine("2026-12-15 09:13:03,000 ERROR gateway.write: FATAL: disk is full")))
        assertEquals("a warning is amber", SettingsStatus.Attention, logLevelStatus(parseServerLogLine("2026-12-15 09:13:04,000 WARNING gateway.run: slow")))
        assertEquals("the row says the hour and minute Hermes wrote", "09:13", logRowClock(rows.first().entry!!))
        assertEquals("a continuation with no head is dropped rather than drawn as a line", 0, serverLogRows(listOf("  orphan near the cut")).size)
    }

    // --- 384 ---

    /** Hermes' own timestamps bucket into the 24 hours ending now, and a day with nothing in it says so instead of a flat line. */
    @Test fun theLogStripBucketsTwentyFourHoursAndSaysQuietDay() {
        // The strip's own clock: Hermes' local stamps against the phone's now, both on the same machine.
        val evening = java.time.Instant.parse("2026-12-15T23:45:00Z").toEpochMilli()
        val entries = listOf(
            parseServerLogLine("2026-12-15 23:30:00,123 WARNING gateway.run: slow")!!,
            parseServerLogLine("2026-12-15 23:40:00,001 ERROR gateway.write: FATAL: disk is full")!!,
            parseServerLogLine("2026-12-15 00:05:00,000 WARNING gateway.run: slow again")!!,
            parseServerLogLine("2026-12-15 23:20:00,000 INFO gateway.run: ordinary")!!,
            parseServerLogLine("2026-12-15 22:10:00,000 ERROR gateway.poll: dropped")!!,
        )
        val buckets = logHourBuckets(entries, evening, utc)
        assertEquals(LogStripHours, buckets.size)
        assertEquals("warnings and every error, plain ones included; not the ordinary lines", 4, buckets.sum())
        assertEquals("two lines in one hour share its bucket", 2, buckets[23])
        assertEquals("the oldest hour of the strip is its first bucket", 1, buckets[0])
        assertEquals("an hour holding only a plain ERROR is not a quiet hour", 1, buckets[22])
        assertEquals(2, logStripPeak(buckets))
        assertFalse(logStripQuiet(buckets))
        assertTrue("no warnings at all is a quiet day, not an empty chart", logStripQuiet(logHourBuckets(emptyList(), evening, utc)))
        assertEquals("an hour outside the 24 has no bar", -1, logHourIndex(parseServerLogLine("2026-12-12 08:00:00,000 WARNING gateway.run: old")!!, evening, utc))
    }

    // --- 385 ---

    /** A receipt's stages are Hermes' own words: recorded ones are done, the first unrecorded one runs, and the rest wait. */
    @Test fun aReceiptDrawsItsOwnStagesAndAVersionPair() {
        // A real run: plan, snapshot and apply recorded by update_cmd.py, deps by update_completion.py, then build and restart.
        val receipt = JSONObject().put("stages", JSONArray()
            .put(JSONObject().put("name", "plan").put("outcome", "success"))
            .put(JSONObject().put("name", "snapshot").put("outcome", "success"))
            .put(JSONObject().put("name", "apply").put("outcome", "success"))
            .put(JSONObject().put("name", "deps").put("outcome", "success")))
            .put("pre_update", JSONObject().put("version", "0.9.3"))
            .put("post_update", JSONObject().put("version", "0.9.4"))
        val steps = updateSteps(receipt, running = true)
        assertEquals(listOf("plan", "snapshot", "apply", "deps", "build", "restart"), HermesUpdateSteps)
        assertEquals(HermesUpdateSteps.size, steps.size)
        assertEquals(UpdateStepState.Done, steps[0].state)
        assertEquals("the first stage Hermes has not recorded yet is the one it works on", "build", steps[4].name)
        assertEquals(UpdateStepState.Running, steps[4].state)
        assertEquals(UpdateStepState.Pending, steps[5].state)
        assertEquals("a stage Hermes never names stays pending, never guessed", UpdateStepState.Pending, updateSteps(null, running = false).first().state)
        assertEquals("snapshot" to "Back up", "snapshot" to updateStepWord("snapshot"))
        assertEquals("apply is the stage that fetches and installs, so it reads Download", "Download", updateStepWord("apply"))
        assertEquals("no step is invented for a stage Hermes never records", -1, HermesUpdateSteps.indexOf("download"))
        assertEquals(Pair("0.9.3", "0.9.4"), updateVersionPair(receipt, null))
        assertNull(updateVersionPair(null, null))
    }

    // --- 387 ---

    /** Hermes' per-tool counts sum per toolset, and the groups a reader can use come first and in order of use. */
    @Test fun toolUseStaysUnknownUntilHermesReportsAWeek() {
        val tools = listOf("read_file")
        org.junit.Assert.assertNull(toolGroupUses(tools, null))
        assertEquals(0, toolGroupUses(tools, emptyMap()))
        assertEquals(11, toolGroupUses(tools, mapOf("read_file" to 11)))
    }

    @Test fun hermesWeeklyCountsSumPerToolset() {
        // Hermes' own row shape: agent/insights.py:326 writes {"tool", "count", "percentage"}, sent as-is at analytics.py:110.
        val usage = JSONObject().put("tools", JSONArray()
            .put(JSONObject().put("tool", "read_file").put("count", 11).put("percentage", 52.4))
            .put(JSONObject().put("tool", "write_file").put("count", 4).put("percentage", 19.0))
            .put(JSONObject().put("tool", "browser_navigate").put("count", 6).put("percentage", 28.6)))
        val counts = weeklyToolCounts(usage)
        assertTrue("a row named tool_name is not Hermes' shape and counts for nothing",
            weeklyToolCounts(JSONObject().put("tools", JSONArray().put(JSONObject().put("tool_name", "read_file").put("count", 11)))).isEmpty())
        assertEquals(11, counts["read_file"])
        assertEquals(15, toolGroupUses(listOf("read_file", "write_file"), counts))
        assertEquals("a toolset Hermes never counted has no invented use", 0, toolGroupUses(listOf("cron_list"), counts))
        assertTrue("an answer without rows is empty, not a zero", weeklyToolCounts(JSONObject()).isEmpty())
        val ordered = toolRowsByUse(
            rows = listOf("files" to false, "browser" to true, "cron" to true),
            counts = counts,
            names = { (name) -> if (name == "files") listOf("read_file", "write_file") else if (name == "browser") listOf("browser_navigate") else listOf("cron_list") },
            enabled = { (_, enabled) -> enabled },
            label = { (name) -> name },
        )
        assertEquals("enabled groups first, then by what they did this week", listOf("browser", "cron", "files"), ordered.map { it.first })
        assertEquals("Used 15× this week", toolUsageWords(15).replace("{0}", "15"))
        assertEquals("Not used lately", toolUsageWords(0))
        assertEquals("Beacon's own group says what it does", "Agent phone", toolGroupLabel(JSONObject().put("name", "beacon-agent-phone").put("label", "Beacon-Agent-Phone")))
        assertEquals("every other group keeps Hermes' name", "Cron Jobs", toolGroupLabel(JSONObject().put("name", "cronjob").put("label", "Cron Jobs")))
    }

    // --- 388 ---

    /** Hermes' catalog categories become the sections in Hermes' order, nothing it did not place is dropped, and the well-known ones get a glyph. */
    @Test fun theCommandsTakeHermesOwnCategoriesAndGlyphs() {
        val catalog = JSONObject().put("categories", JSONArray()
            .put(JSONObject().put("name", "Session").put("pairs", JSONArray()
                .put(JSONArray().put("/goal").put("Set the goal"))
                .put(JSONArray().put("/plan").put("Plan it"))))
            .put(JSONObject().put("name", "Hermes").put("pairs", JSONArray()
                .put(JSONArray().put("/loop").put("Repeat")))))
        val commands = listOf("/goal", "/plan", "/loop", "/yolo").map { JSONObject().put("name", it).put("description", "x") }
        val sections = commandSections(catalog, commands)
        assertEquals(listOf("Session", "Hermes", ""), sections.map { it.first })
        assertEquals(listOf("/goal", "/plan"), sections[0].second.map { it.optString("name") })
        assertEquals("a command the catalog does not place keeps its own last section", listOf("/yolo"), sections[2].second.map { it.optString("name") })
        assertSame(Icons.Rounded.Flag, commandGlyph("/goal"))
        assertSame("an unknown command keeps the terminal tile", Icons.Rounded.Terminal, commandGlyph("/yolo"))
    }

    // --- 389 ---

    /** The three fields `/api/profiles` sends are read as Hermes writes them, and an absent one stays absent rather than false. */
    @Test fun theProfileRowReadsHermesOwnGatewaySkillsAndDescription() {
        val rows = listOf(
            JSONObject().put("name", "work").put("gateway_running", true).put("skill_count", 62).put("description", "Work"),
            JSONObject().put("name", "quiet").put("gateway_running", false),
        )
        val work = profileFacts(rows, "work")
        assertEquals(true, work.gatewayRunning)
        assertEquals(62, work.skills)
        assertEquals("Work", work.description)
        val quiet = profileFacts(rows, "quiet")
        assertEquals(false, quiet.gatewayRunning)
        assertNull("a profile Hermes did not count has no skill figure", quiet.skills)
        assertEquals("a profile the page does not hold says nothing", ProfileFacts(null, null, ""), profileFacts(rows, "missing"))
    }

    // --- 391 ---

    /** The colour styles' own inks are read once and then drawn from memory, so a second visit paints its tiles on the first frame. */
    @Test fun theColourStylesAreReadOncePerProcess() {
        AppearancePalettes.clear()
        assertTrue("nothing is cached before the first read", AppearancePalettes.cached(darkTheme = true).isEmpty())
        assertNull(AppearancePalettes.ink("default", darkTheme = true))
        val inks = NativeSkins.associateWith { Color(0xFF102030) to Color(0xFF203040) }
        AppearancePalettes.fill(true, inks)
        assertEquals(NativeSkins.size, AppearancePalettes.cached(darkTheme = true).size)
        assertEquals(Color(0xFF102030), AppearancePalettes.ink("default", darkTheme = true)?.first)
        assertTrue("the light theme keeps its own read", AppearancePalettes.cached(darkTheme = false).isEmpty())
        AppearancePalettes.clear()
        AppearancePalettes.clear()
        assertTrue(AppearancePalettes.cached(darkTheme = true).isEmpty())
    }

    // --- 392 ---

    /** Once this build is the newest release its own notes stay on the screen, cut after their first three bullets, and the plugin version sits beside it. */
    @Test fun anUpToDateAppKeepsItsOwnNotesAndThePluginChip() {
        val notes = (1..6).joinToString("\n") { "- Change $it" }
        val release = Release(1_200_011, "1.2.11", "dev.hermes.android", "https://example.invalid/Beacon-1.2.11.apk", "a".repeat(64), 1024,
            "signer", "1.2.11", notes, "2026-12-15T09:00:00Z")
        val current = AppUpdateUi(phase = UpdatePhase.Idle, latest = release, plugin = PluginRow(installed = "1.2.11"))
        assertEquals("the notes of the version already installed are kept", notes, releaseNotesFor(current))
        assertNull("mid-update the checklist is the screen, not the changelog", releaseNotesFor(current.copy(phase = UpdatePhase.Downloading)))
        assertNull(releaseNotesFor(current.copy(latest = null)))
        val teaser = releaseNotesTeaser(releaseNotesText(notes, Color.Unspecified) {})
        val bullets = teaser.text.lines().filter { it.startsWith("• ") }
        assertEquals(RELEASE_NOTES_TEASER_BULLETS, bullets.size)
        assertEquals(listOf("• Change 1", "• Change 2", "• Change 3"), bullets)
        assertFalse("nothing after the third bullet survives the cut", teaser.text.contains("Change 4"))
        assertEquals("1.2.11", pluginVersionChip(UpdatePhase.Idle, current.plugin))
        assertEquals("", pluginVersionChip(UpdatePhase.Downloading, current.plugin))
        assertEquals("", pluginVersionChip(UpdatePhase.Idle, PluginRow()))
    }

    // --- 393 ---

    /** The licences fold by their own id, in the order each first appears, and every work is in exactly one group. */
    @Test fun theLicencesFoldByTheirOwnType() {
        val works = listOf(
            LicensedWork("Beacon", "GPL-3.0-only", "notice"),
            LicensedWork("Mermaid", "MIT", "notice"),
            LicensedWork("KaTeX", "MIT", "notice"),
            LicensedWork("core-js", "MIT", "notice"),
        )
        val groups = licenseGroups(works)
        assertEquals(listOf("GPL-3.0-only", "MIT"), groups.map { it.license })
        assertEquals(listOf("Mermaid", "KaTeX", "core-js"), groups[1].works.map { it.name })
        assertEquals("every notice is in exactly one group", works.size, groups.sumOf { it.works.size })
    }

    // --- 394 ---

    /** A phone's own last-seen stamp becomes the dot's colour and the chip's short words; a stamp the phone never had says nothing. */
    @Test fun aSeenPhoneWearsItsFreshnessAndChip() {
        val minute = 60_000L
        // The acceptance: three minutes ago is green Now, five hours is gold 5 h, three days is grey 3 d.
        assertEquals(DeviceFreshness.Now, deviceFreshness(now - 30_000L, now))
        assertEquals("Now", deviceSeenChip(now - 30_000L, now))
        assertNull(deviceSeenCount(now - 30_000L, now))
        assertEquals("a phone the plugin stamped two minutes ago is working, not an hour stale", DeviceFreshness.Now, deviceFreshness(now - 2 * minute, now))
        assertEquals("Now", deviceSeenChip(now - 2 * minute, now))
        assertEquals(SettingsStatus.Ok, deviceFreshnessStatus(DeviceFreshness.Now))
        assertEquals("minutes are the unit under the hour", DeviceFreshness.Minutes, deviceFreshness(now - 3 * minute - DeviceNowSeconds * 1_000L, now))
        assertEquals("{0} min", deviceSeenChip(now - 3 * minute - DeviceNowSeconds * 1_000L, now))
        assertEquals(8L, deviceSeenCount(now - 3 * minute - DeviceNowSeconds * 1_000L, now))
        assertEquals(SettingsStatus.Attention, deviceFreshnessStatus(DeviceFreshness.Minutes))
        assertEquals(DeviceFreshness.Today, deviceFreshness(now - 5 * 60 * minute, now))
        assertEquals("{0} h", deviceSeenChip(now - 5 * 60 * minute, now))
        assertEquals(5L, deviceSeenCount(now - 5 * 60 * minute, now))
        assertEquals(SettingsStatus.Attention, deviceFreshnessStatus(DeviceFreshness.Today))
        assertEquals(DeviceFreshness.Older, deviceFreshness(now - 3 * 24 * 60 * minute, now))
        assertEquals("{0} d", deviceSeenChip(now - 3 * 24 * 60 * minute, now))
        assertEquals(3L, deviceSeenCount(now - 3 * 24 * 60 * minute, now))
        assertEquals(SettingsStatus.Off, deviceFreshnessStatus(DeviceFreshness.Older))
        assertEquals(DeviceFreshness.Unknown, deviceFreshness(0, now))
        assertEquals("", deviceSeenChip(0, now))
        assertNull("a phone with no stamp wears no dot at all", deviceFreshnessStatus(DeviceFreshness.Unknown))
    }

    // --- Root's review of 7fa81cdc, item 1 ---

    /**
     * The seen marks are read per document, so a store that has never held marks for one of them must not fail the visit: the
     * cache only holds the tabs that have been on screen, and USER.md is normally the one it has never shown. Before this, the
     * non-null `JSONArray.strings()` threw on the missing array, the outer catch drew the page's error row, and the fresh notes
     * never landed on any visit after the first.
     */
    @Test fun aDocumentWithNoStoredMarksLoadsAndDotsNothing() {
        val memory = NativeMemoryDocument("memory", "# Work hours\nCalls before 18:00.", "r1", true, 4_000)
        val user = NativeMemoryDocument("user", "About me: Dubai on weekdays.", "r2", true, 4_000)
        val stored = JSONObject().put("memory", JSONArray().put(noteDigest(memory.content)))

        val seen = memorySeenFrom(listOf(memory, user), stored)

        assertEquals(setOf("memory"), seen.keys)
        assertEquals(setOf(noteDigest(memory.content)), seen["memory"])
        assertNull("a document with no stored array has no entry, not an empty one", seen["user"])
        assertTrue("the tab that has never been read dots nothing", unseenNoteIndices(memoryEntries(user.content), seen["user"]).isEmpty())
        assertTrue("the document that was read keeps its own baseline", unseenNoteIndices(memoryEntries(memory.content), seen["memory"]).isEmpty())
        // A first visit has no store at all, and that is a page with no dots rather than a failure.
        assertTrue(memorySeenFrom(listOf(memory, user), null).isEmpty())
        assertTrue(memorySeenFrom(listOf(memory, user), JSONObject()).isEmpty())
    }

    @Test fun anEmptyStoredVisitMarksTheFirstLaterNoteNew() {
        val note = NativeMemoryDocument("memory", "A new note", "r1", true, 4000)
        val seen = memorySeenFrom(listOf(note), JSONObject().put("memory", JSONArray()))
        assertEquals(emptySet<String>(), seen["memory"])
        assertEquals(setOf(0), unseenNoteIndices(memoryEntries(note.content), seen["memory"]))
    }

    // --- Root's review of 7fa81cdc, item 7 ---

    /**
     * The switch moves in the record before Hermes answers, so a page that re-sorted on every record would hand the next tap to
     * whichever group slid into the row the owner just used. The order is settled once for the visit; a refresh asks for a new one.
     */
    @Test fun aToggledGroupKeepsItsPlaceForTheVisit() {
        fun group(name: String, enabled: Boolean, tools: List<String>) =
            JSONObject().put("name", name).put("label", name).put("enabled", enabled).put("tools", JSONArray(tools))
        val counts = mapOf("read_file" to 11, "browser_navigate" to 6)
        val before = listOf(group("files", true, listOf("read_file")), group("browser", true, listOf("browser_navigate")), group("cron", true, listOf("cron_list")))
        val order = toolGroupOrder(before, counts)
        assertEquals(listOf("files", "browser", "cron"), order)

        // The same list one moment later, with files switched off: exactly the record a fresh sort would move.
        val after = listOf(group("files", false, listOf("read_file")), group("browser", true, listOf("browser_navigate")), group("cron", true, listOf("cron_list")))
        assertNotEquals("a fresh sort would hand the next tap to another group", order, toolGroupOrder(after, counts))
        assertEquals(listOf("files", "browser", "cron"), rowsInOrder(after, order).map { it.string("name") })

        // A group Hermes added since keeps its place at the end instead of disappearing behind the frozen order.
        val added = after + group("newer", true, listOf("newer_tool"))
        assertEquals(listOf("files", "browser", "cron", "newer"), rowsInOrder(added, order).map { it.string("name") })
        // The next visit (or a refresh) sorts again, and now the disabled group is last.
        assertEquals(listOf("browser", "cron", "files"), toolGroupOrder(after, counts))
    }

    // --- the two slips the row captures found ---

    /**
     * The capture of 393 read "1 works": English never reads a catalogue, so its own singulars are written in the app. Every
     * catalogue language keeps its own forms, and the ones it does not carry fall back to its own base phrase.
     */
    @Test fun anEnglishCountSaysOneWorkNotOneWorks() {
        // The category the phone names comes from ICU, which the JVM unit tests cannot reach; the row's own case is the "one" form.
        val english = Locale.ENGLISH
        assertEquals("1 work", pluralText(EmptyUiStrings, "{n} works", 1, english, category = "one"))
        assertEquals("6 works", pluralText(EmptyUiStrings, "{n} works", 6, english, category = "other"))
        assertEquals("1 skill", pluralText(EmptyUiStrings, "{n} skills", 1, english, category = "one"))
        assertEquals("1 chat working", pluralText(EmptyUiStrings, "{n} chats working", 1, english, category = "one"))
        assertEquals("1 marked line", pluralText(EmptyUiStrings, "{n} marked lines", 1, english, category = "one"))
        assertEquals("1 phone not seen in 30 days · Remove", pluralText(EmptyUiStrings, "{n} phones not seen in 30 days · Remove", 1, english, category = "one"))
        assertEquals("6 phones not seen in 30 days · Remove", pluralText(EmptyUiStrings, "{n} phones not seen in 30 days · Remove", 6, english, category = "other"))
        assertEquals("a category the phone cannot name keeps the app's own plural", "2 works",
            pluralText(EmptyUiStrings, "{n} works", 2, english, category = ""))
        val arabic = JSONObject().put("{n} works", "{n} أعمال").put("{n} works|one", "عمل واحد")
        assertEquals("عمل واحد", pluralText(arabic, "{n} works", 1, Locale.forLanguageTag("ar"), category = "one"))
        assertEquals("7 أعمال", pluralText(arabic, "{n} works", 7, Locale.forLanguageTag("ar"), category = "few"))
    }

    /** The capture of 396 showed five counters as five ellipses: past three, the figures take a second line. */
    @Test fun fiveCountersWrapInsteadOfEllipsing() {
        assertEquals(listOf(listOf(0, 1, 2), listOf(3, 4)), metricLines(5))
        assertEquals(listOf(listOf(0, 1)), metricLines(2))
        assertEquals(listOf(listOf(0, 1, 2)), metricLines(3))
        // Root's re-review Nice 1: a Hermes that omits one counter leaves four, and four figures are two and two, never three and
        // one lonely figure that makes the row read as a leftover.
        assertEquals(listOf(listOf(0, 1), listOf(2, 3)), metricLines(4))
        assertEquals("no line is ever wider than the row allows", listOf(listOf(0, 1, 2), listOf(3, 4), listOf(5, 6)), metricLines(7))
        assertTrue("no figures is no line", metricLines(0).isEmpty())
    }

    /** A figure wider than its share is drawn smaller until every character shows, and never below 11 sp. */
    @Test fun aFigureTooWideForItsShareIsDrawnSmallerNotCut() {
        val named = 22.sp
        assertEquals("a value that fits keeps its own size", named, fitFigureSize(drawn = 200f, room = 260f, named = named))
        assertEquals("no room measured yet keeps the named size", named, fitFigureSize(drawn = 300f, room = 0f, named = named))
        assertEquals("a quarter too wide is drawn at about three quarters", 15.9f, fitFigureSize(drawn = 300f, room = 225f, named = named).value, 0.2f)
        assertEquals("a value squeezed into nothing stays legible", 11f, fitFigureSize(drawn = 900f, room = 100f, named = named).value, 0.01f)
        assertTrue("a shrinking never enlarges the figure", fitFigureSize(drawn = 10f, room = 500f, named = named).value == named.value)
    }

    // --- 395 ---

    /** The ring's arcs are Hermes' own categories over the used share of the window, its reading is the share of the window, and a full one goes red. */
    @Test fun theContextRingSplitsHermesOwnCategories() {
        val categories = listOf(
            ContextUsageCategory("system_prompt", "System prompt", 40_000, "var(--context-usage-system)"),
            ContextUsageCategory("tools", "Tool definitions", 40_000, "var(--context-usage-tools)"),
            ContextUsageCategory("conversation", "Conversation", 120_000, "var(--context-usage-conversation)"),
        )
        val arcs = contextRingArcs(percent = 21, categories = categories)
        assertEquals(listOf("system_prompt", "tools", "conversation"), arcs.map { it.id })
        assertEquals("the arcs fill the used share and no more", 0.21f, arcs.sumOf { it.share.toDouble() }.toFloat(), 0.001f)
        assertEquals("the biggest category takes the biggest arc", 0.126f, arcs[2].share, 0.001f)
        assertEquals("42% of 200K", contextRingReading("{0}% of {1}", 42, 200_000, Locale.US))
        assertEquals("a breakdown of nothing leaves one plain arc for the occupancy", 1, contextRingArcs(21, emptyList()).size)
        assertTrue("a fresh window has no arc to draw", contextRingArcs(0, categories).isEmpty())
        assertTrue("the track turns red at the end of the road", contextRingFull(90))
        assertTrue(contextRingFull(100))
        assertFalse(contextRingFull(89))
        assertFalse(contextRingFull(null))
    }

    // --- 396 ---

    /** Hermes' own counters become five figure cards, an unsent one gets no card, and the sentence that used to sit under them is gone. */
    @Test fun theFiveFigureCardsReadHermesOwnCounters() {
        val usage = JSONObject()
            .put("input_tokens", 1_234).put("output_tokens", 560)
            .put("cache_read_tokens", 900_000).put("tokens_per_s", 42.37).put("api_calls", 12).put("compression_count", 2)
        val counters = sessionUsageCounters(usage)
        assertEquals(900_000L, counters.cached)
        assertEquals(42.37, counters.tokensPerSecond!!, 0.001)
        assertEquals(12L, counters.calls)
        assertEquals(2L, counters.compressions)
        val cards = usageFigureCards(counters, sessionUsageFigures(usage), Locale.US, unreported = false) { it }
        assertEquals("in/out, cached, speed, calls and compressions are five cards", 5, cards.size)
        assertEquals(listOf("Tokens in / out", "Cached", "Speed", "Calls", "Compressions"), cards.map { it.first })
        assertEquals("1.2K / 560", cards[0].second)
        assertEquals("900K", cards[1].second)
        assertEquals("42.4 t/s", cards[2].second)
        assertEquals("12", cards[3].second)
        assertEquals("2×", cards[4].second)

        // What Hermes did not send has no card: no invented zeros, and 0 compressions is still a real answer when the field is there.
        val bare = JSONObject().put("input_tokens", 40).put("output_tokens", 8)
        val bareCards = usageFigureCards(sessionUsageCounters(bare), sessionUsageFigures(bare), Locale.US, unreported = false) { it }
        assertEquals(1, bareCards.size)
        assertEquals("40 / 8", bareCards.single().second)
        val uncompressed = JSONObject().put("compression_count", 0)
        assertEquals(0L, sessionUsageCounters(uncompressed).compressions)
        val page = File(sourceRoot(), "src/main/java/dev/hermes/android/ui/NativeCatalog.kt").readText().replace("\r\n", "\n")
        assertFalse("the cumulative sentence went with the linear bar", page.contains("Cumulative tokens for this chat."))
        assertFalse("the bar the ring replaced is gone", page.contains("usage-context-bar"))
        assertTrue("the ring is Hermes' categories", page.contains("usage-context-ring"))
    }

    // --- 397 ---

    /** The meter's widths come from Hermes' own totals, and nothing stored draws no meter and no metric card at all. */
    @Test fun theStorageMeterSplitsByChatAndEmptiesToNothing() {
        val empty = NativeServerState()
        assertTrue("a Hermes with no backups shows its empty state instead of a zero meter", checkpointIsEmpty(empty))
        assertEquals(0f, checkpointShare(0, 0), 0f)

        val state = NativeServerState(
            checkpoints = listOf(NativeCheckpoint("a", 3, 1_500_000), NativeCheckpoint("b", 1, 500_000), NativeCheckpoint("c", 0, 0)),
            checkpointBytes = 2_000_000,
        )
        assertEquals("Hermes' own total wins when it is the larger of the two", 2_000_000L, checkpointTotal(state))
        assertFalse(checkpointIsEmpty(state))
        assertEquals(0.75f, checkpointShare(1_500_000, checkpointTotal(state)), 0.001f)
        assertEquals("a chat with no bytes holds no segment", listOf("a", "b"), checkpointSegments(state.checkpoints, checkpointTotal(state)).map { it.session })
        assertEquals("a total of nothing draws no width", 0f, checkpointShare(10, 0), 0f)
        assertEquals("the sum of the rows stands in for a total Hermes did not send", 2_000_000L,
            checkpointTotal(state.copy(checkpointBytes = 0)))
    }

    private fun sourceRoot(): File = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }
        .firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
}
