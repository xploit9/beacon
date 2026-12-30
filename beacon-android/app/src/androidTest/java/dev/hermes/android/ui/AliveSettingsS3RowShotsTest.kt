package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.Release
import dev.hermes.android.data.NativeBot
import dev.hermes.android.data.NativeBotSummary
import dev.hermes.android.data.NativeBotsState
import dev.hermes.android.data.NativeCheckpoint
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.PairedDevice
import dev.hermes.android.updates.AppUpdateContent
import dev.hermes.android.updates.AppUpdateUi
import dev.hermes.android.updates.PluginRow
import dev.hermes.android.updates.UpdatePhase
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * One capture per visible row of the round-3 liveliness pass, 383 to 397, on the page each row lives on: the row is the subject, so a
 * frame that loses it, draws it in the wrong ink or leaves its figure cut off fails its own review. Dark and English, the look a
 * reader opens a settings page in, at 1x, inside the system bars.
 *
 * Each frame is written under the app's external files `alive-settings-s3` as `row-<n>.png`, beside the four-look captures
 * [AliveSettingsS3ShotsTest] writes; nothing here touches a network or a Hermes connection.
 */
class AliveSettingsS3RowShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-settings-s3").apply { mkdirs() } }

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    /** Two frames: the second is the state this test set, not the one it replaced. */
    private fun capture(name: String) {
        compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(250)
        compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    /**
     * The page the row lives on, in the app's own glass theme, then one frame of it. [ready] runs once the page is drawn and before
     * the frame is taken: a page whose read runs on composition settles its own records there, and a hub row below the fold is
     * scrolled into view, so the frame shows the row rather than the top of its page. [name] writes a frame beside the row's own,
     * for a row whose ring or chip lives on a second page.
     */
    private fun rowShot(row: Int, ready: () -> Unit = {}, name: String = "row-$row", content: @Composable () -> Unit) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, 1f),
                LocalLayoutDirection provides LayoutDirection.Ltr,
            ) {
                NativeLocalization("en") {
                    BeaconTheme(dark = true, skin = "default") {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Box(Modifier.fillMaxSize().systemBarsPadding().testTag("alive-settings-s3-host")) { content() }
                        }
                    }
                }
            }
        }
        awaitTag("alive-settings-s3-host")
        ready()
        compose.waitForIdle()
        capture(name)
    }

    private val now = System.currentTimeMillis()

    private fun stamp(millis: Long) = java.time.Instant.ofEpochMilli(millis).toString()

    /** A line as Hermes writes it (hermes_logging.py `_LOG_FORMAT`), stamped against the phone's own clock like the page reads it. */
    private fun logLine(minutesAgo: Long, level: String, source: String, message: String): String {
        val at = java.time.LocalDateTime.now().minusMinutes(minutesAgo)
        return "%04d-%02d-%02d %02d:%02d:%02d,000 %s %s: %s".format(
            at.year, at.monthValue, at.dayOfMonth, at.hour, at.minute, at.second, level, source, message)
    }

    @Composable private fun serverPage(page: String, state: NativeServerState) {
        NativeServerSettings(page, state, onCheckUpdate = {}, onApplyUpdate = {}, onLogFile = {}, onLogSearch = {})
    }

    /** A Hermes that answered the logs: repeats to fold, a traceback under its own line, and one warning. */
    private fun logsState() = NativeServerState(
        asked = true, answered = setOf("Logs"), logFile = "errors",
        logs = listOf(
            logLine(2, "ERROR", "gateway.poll", "dropped the poll after 3 tries"),
            logLine(2, "ERROR", "gateway.poll", "dropped the poll after 3 tries"),
            logLine(3, "ERROR", "gateway.poll", "dropped the poll after 3 tries"),
            logLine(20, "WARNING", "gateway.telegram", "retrying the telegram connection"),
            logLine(41, "ERROR", "gateway.write", "Traceback (most recent call last):"),
            "  File \"gateway/state.py\", line 42, in write",
            "    raise PermissionError(refused)",
            "PermissionError: refused",
            logLine(90, "INFO", "gateway.run", "housekeeping tick"),
        ),
    )

    /** A day of plain errors across the strip's own hours: 384's subject is the strip, not the rows under it. */
    private fun busyDayState() = NativeServerState(
        asked = true, answered = setOf("Logs"), logFile = "errors",
        logs = (1..11).flatMap { hour -> (1..4).map { minute -> logLine(hour * 90L + minute, "ERROR", "gateway.poll", "dropped the poll in hour $hour") } } +
            (1..3).map { index -> logLine(index * 240L, "WARNING", "gateway.telegram", "retrying the telegram connection ($index)") },
    )

    /** 383: Hermes' log as rows, with the level edge, the hour, the source and the folded traceback. */
    @Test fun row383() = withClientlessVm(compose) { _ -> rowShot(383) { serverPage("Logs", logsState()) } }

    @Test fun row383RepeatsAndTraceback() = withClientlessVm(compose) { _ ->
        rowShot(383, ready = {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("dropped the poll after 3 tries"))
            compose.onAllNodesWithText("dropped the poll after 3 tries").assertCountEquals(1)
            compose.onNodeWithText("×3").assertExists()
            compose.onNodeWithText("raise PermissionError(refused)").assertDoesNotExist()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("log-traceback"))
            compose.onNodeWithTag("log-traceback").performClick()
            compose.onNodeWithText("raise PermissionError(refused)").assertExists()
        }) { serverPage("Logs", logsState()) }
    }

    @Test fun row82ProfileLetterAndModel() = withClientlessVm(compose) { _ ->
        rowShot(82, ready = {
            compose.onNodeWithText("W").assertExists()
            compose.onNodeWithText("Claude Opus 4", substring = true).assertExists()
            val row = compose.onNodeWithTag("profile-open:work").captureToImage().asAndroidBitmap()
            val y = row.height / 2
            val density = compose.density.density
            val tile = row.getPixel((4 * density).toInt(), y)
            val outside = row.getPixel((44 * density).toInt(), y)
            val difference = kotlin.math.abs(android.graphics.Color.red(tile) - android.graphics.Color.red(outside)) +
                kotlin.math.abs(android.graphics.Color.green(tile) - android.graphics.Color.green(outside)) +
                kotlin.math.abs(android.graphics.Color.blue(tile) - android.graphics.Color.blue(outside))
            assertTrue("The letter sits on a visible tile", difference > 8)
        }) {
            NativeBotSettings(
                state = NativeBotsState(profiles = listOf(NativeBotSummary("work", "Work", ""))),
                profileRows = listOf(JSONObject().put("name", "work").put("model", "claude-opus-4")),
                onOpen = {}, onBack = {}, onEditModel = {}, onModelDraft = { _, _ -> }, onSaveModel = {}, onCancel = {},
                onSettings = { _, _ -> }, onRefresh = {},
            )
        }
    }

    /** 384: the 24-hour strip of what went wrong, in the day that filled it. */
    @Test fun row384() = withClientlessVm(compose) { _ -> rowShot(384) { serverPage("Logs", busyDayState()) } }

    /**
     * 385: a receipt read mid-update — plan, back up, download and dependencies done, the build running, the restart still
     * waiting — under the version pair it is moving between. Hermes writes these stage names itself, so the frame is a shape
     * the phone can actually meet.
     */
    @Test fun row385() = withClientlessVm(compose) { _ ->
        val receipt = JSONObject()
            .put("action_id", "a1").put("started_at", stamp(now - 240_000))
            .put("pre_update", JSONObject().put("version", "0.9.3"))
            .put("stages", JSONArray()
                .put(JSONObject().put("name", "plan").put("outcome", "success"))
                .put(JSONObject().put("name", "snapshot").put("outcome", "success"))
                .put(JSONObject().put("name", "apply").put("outcome", "success").put("mode", "git"))
                .put(JSONObject().put("name", "deps").put("outcome", "success")))
        // Hermes' action status carries the receipt under its own `receipt` key (nativeUpdateStatus), and that is what the page reads.
        val state = NativeServerState(
            asked = true, answered = setOf("Server updates"),
            update = JSONObject().put("current_version", "0.9.3").put("latest_version", "0.9.4").put("update_available", true).put("can_apply", true),
            action = JSONObject().put("action_id", "a1").put("running", true).put("receipt", receipt)
                .put("lines", JSONArray().put("2026-12-15 14:19:02,000 INFO update: building the new version")),
            requestedActionId = "a1", requestedAt = stamp(now - 240_000), updateStatusFresh = true, hostBusy = true,
        )
        rowShot(385) { serverPage("Server updates", state) }
    }

    /**
     * 386: the hub's rows each carry their own small live state, and a row with no news draws nothing. The plan also names a
     * Memory ring, and the hub has no Memory row to hang it on (`settingsHubSections` lists none), so the ring moved to the row that
     * does open the page — the profile page's Memory row, captured beside this frame by [row386Memory]. This frame is the hub as it is.
     */
    @Test fun row386() = withClientlessVm(compose) { _ ->
        val snapshot = SettingsSnapshot(profile = "default", skillsOn = 62, waitingSkills = 0, serverOverall = "ok", updateReady = false)
        rowShot(386, ready = {
            // The row draws the short label its page carries ("Tools"), with the description under it, so its tag is the handle.
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("settings-row:Tools & commands"))
        }) {
            SettingsOverview(localizedSettingsSummaries(snapshot) + ("Profiles" to SettingsRowSummary(chipModelName(chatModelTitle("synthetic-provider/deepseek-deepseek-v4.1-flash", emptyList())))), {},
                visuals = hubRowVisuals(skillsOn = 62, learned = true, serverInk = SettingsStatus.Ok, updateReady = false))
        }
    }

    /**
     * 386's ring, on the row it belongs to: the profile page's "For this profile › Memory", the one Settings path into the page. The
     * fill is the 86% a document near its limit reaches; a profile the phone knows nothing about draws no ring at all.
     */
    @Test fun row386Memory() = withClientlessVm(compose) { _ ->
        rowShot(386, name = "row-386-memory", ready = {
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Memory"))
        }) {
            NativeBotSettings(
                state = NativeBotsState(selected = NativeBot("work", "Work", "Work profile", "# Work\nBe brief.", "anthropic", "claude-opus-4")),
                onOpen = {}, onBack = {}, onEditModel = {}, onModelDraft = { _, _ -> }, onSaveModel = {}, onCancel = {},
                onSettings = { _, _ -> }, onRefresh = {}, activeProfile = "work", memoryFill = 0.86f,
            )
        }
    }

    private fun toolset(name: String, label: String, description: String, enabled: Boolean, tools: List<String>) =
        JSONObject().put("name", name).put("label", label).put("description", description).put("enabled", enabled)
            .put("configured", true).put("tools", JSONArray(tools))

    private fun toolsRecord() = JSONObject().put("items", JSONArray()
        .put(toolset("files", "File tools", "read_file, write_file, list_dir", true, listOf("read_file", "write_file")))
        .put(toolset("browser", "Browser", "browser_navigate, browser_read", true, listOf("browser_navigate")))
        .put(toolset("cron", "Schedules", "cron_list, cron_run", false, listOf("cron_list"))))

    /** Hermes' own analytics rows: `{"tool", "count", "percentage"}` (agent/insights.py:326). */
    private fun toolUsage() = JSONObject().put("tools", JSONArray()
        .put(JSONObject().put("tool", "read_file").put("count", 11).put("percentage", 44.0))
        .put(JSONObject().put("tool", "write_file").put("count", 4).put("percentage", 16.0))
        .put(JSONObject().put("tool", "browser_navigate").put("count", 6).put("percentage", 24.0)))

    /** 387: the tool groups, their own glyphs and this week's counts from Hermes' analytics answer. */
    @Test fun row387() = withClientlessVm(compose) { vm ->
        val seed = {
            vm.storeData("native-tools", toolsRecord())
            vm.storeData(ToolUsageKey, toolUsage())
            Unit
        }
        compose.runOnIdle { seed() }
        // The page's own first read runs on composition; seeding again afterwards is the state a connected phone holds.
        rowShot(387, ready = { compose.runOnIdle { seed() } }) { NativeToolSettings(vm) }
    }

    /** Hermes' own command catalog: the categories with their pairs, and the command rows those pairs name. */
    private fun commandsCatalog() = JSONObject()
        .put("commands", JSONArray()
            .put(JSONObject().put("name", "/goal").put("description", "Set the goal").put("runs", true))
            .put(JSONObject().put("name", "/plan").put("description", "Plan the work").put("runs", true))
            .put(JSONObject().put("name", "/loop").put("description", "Repeat a task").put("runs", true))
            .put(JSONObject().put("name", "/compact").put("description", "Compress this chat").put("runs", true)))
        .put("categories", JSONArray()
            .put(JSONObject().put("name", "Session").put("pairs", JSONArray()
                .put(JSONArray().put("/goal").put("Set the goal"))
                .put(JSONArray().put("/plan").put("Plan the work"))))
            .put(JSONObject().put("name", "Hermes").put("pairs", JSONArray()
                .put(JSONArray().put("/loop").put("Repeat a task"))
                .put(JSONArray().put("/compact").put("Compress this chat")))))

    /** 388: Hermes' own command categories as sections, each command with its glyph. */
    @Test fun row388() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.storeData("slash:catalog", commandsCatalog()) }
        rowShot(388, ready = { compose.runOnIdle { vm.storeData("slash:catalog", commandsCatalog()) } }) {
            NativeAdministration(vm, "Commands")
        }
    }

    /** 389: the profile rows, each with Hermes' own gateway dot, skill count and ring on the active one. */
    @Test fun row389() = withClientlessVm(compose) { _ ->
        rowShot(389) {
            Column(Modifier.fillMaxSize()) {
                SettingsSection(testTag = "profiles-rows") {
                    ProfileListRow("work", ProfileFacts(gatewayRunning = true, skills = 62, description = "Work"), "", active = true, enabled = true) {}
                    SettingsDivider()
                    ProfileListRow("quiet", ProfileFacts(gatewayRunning = false, skills = null, description = ""), "Weekend", active = false, enabled = true) {}
                    SettingsDivider()
                    ProfileListRow("study", ProfileFacts(gatewayRunning = true, skills = 9, description = ""), "", active = false, enabled = true) {}
                }
            }
        }
    }

    /** 390: the connection line, measured and broken. */
    @Test fun row390() = withClientlessVm(compose) { _ ->
        rowShot(390) {
            Column(Modifier.fillMaxSize()) {
                ConnectionLinkRow(48L, false, "hermes.local:8080")
                ConnectionLinkRow(null, true, "")
            }
        }
    }

    /** 391: the colour styles, each tile in its own accent and background, drawn from the process's one read. */
    @Test fun row391() = withClientlessVm(compose) { _ ->
        rowShot(391, ready = {
            // The tiles come from the process's own read of native-skins.json; the frame is taken once that read has landed.
            compose.waitUntil(20_000) { AppearancePalettes.cached(darkTheme = true).size == NativeSkins.size - 1 }
        }) { AppearanceContent("system", "default", rememberAppearanceSwatches(), {}, {}) }
    }

    /** 392: this version's own notes above the plugin's version chip, on an app that is already the newest release. */
    @Test fun row392() = withClientlessVm(compose) { _ ->
        val notes = "- Answers keep their own headings\n- A phone seen minutes ago says so\n- Skills show where they came from\n- The log strip counts errors"
        val release = Release(1_200_011, "1.2.11", "dev.hermes.android", "https://example.invalid/Beacon-1.2.11.apk", "a".repeat(64), 1024,
            "signer", "1.2.11", notes, "2026-12-15T09:00:00Z")
        rowShot(392) {
            AppUpdateContent(
                state = AppUpdateUi(phase = UpdatePhase.Idle, latest = release, plugin = PluginRow(installed = "1.2.11")),
                installed = "1.2.11", callBusy = false, now = now,
                onCheck = {}, onUpdate = {}, onRetry = {}, onCancel = {}, onAllow = {},
            )
        }
    }

    /** 393: About, with the held-still dust mark and the licences folded by their own type. */
    @Test fun row393() = withClientlessVm(compose) { vm -> rowShot(393) { LicenseScreen(vm) } }

    /** 394: the paired phones, this phone's dust on its tile and the others' own freshness. */
    @Test fun row394() = withClientlessVm(compose) { _ ->
        val devices = listOf(
            PairedDevice("this", "Pixel 9", stamp(now - 30_000), createdAt = now - 20L * 24 * 3_600_000),
            PairedDevice("tablet", "Kitchen tablet", stamp(now - 2L * 60_000)),
            PairedDevice("old", "Old phone", stamp(now - 5L * 3_600_000)),
            PairedDevice("gone", "Drawer phone", stamp(now - 3L * 24 * 3_600_000)),
        )
        rowShot(394) { DevicesList(devices, thisDeviceId = "this", onRemove = {}) }
    }

    /** The usage record `/api/session/usage` answers, with the window occupancy and Hermes' own counters. */
    private fun usageRecord(percent: Int, counters: JSONObject) = JSONObject()
        .put("model", "anthropic/claude-opus-4")
        .put("context_max", 200_000L)
        .put("context_used", 200_000L * percent / 100)
        .put("context_breakdown", JSONObject().put("categories", JSONArray()
            .put(JSONObject().put("id", "system_prompt").put("label", "System prompt").put("tokens", 24_000).put("color", "var(--context-usage-system)"))
            .put(JSONObject().put("id", "tools").put("label", "Tool definitions").put("tokens", 40_000).put("color", "var(--context-usage-tools)"))
            .put(JSONObject().put("id", "conversation").put("label", "Conversation").put("tokens", 120_000).put("color", "var(--context-usage-conversation)"))))
        .apply { counters.keys().forEach { key -> put(key, counters.get(key)) } }

    /**
     * The chat the page reads, and its record: seeded before composition and again after the page's own first read, which fails on a
     * phone with no connection and would otherwise leave its "Reconnect" row under the figures.
     */
    private fun seedUsage(vm: dev.hermes.android.BeaconViewModel, percent: Int, counters: JSONObject): () -> Unit {
        val key = "native-usage:${vm.ui.value.profile}:s-1"
        val seed = {
            vm.chatFlow.value = vm.chatFlow.value.copy(sessionId = "s-1", title = "Deploy watch")
            vm.storeData(key, usageRecord(percent, counters))
            Unit
        }
        compose.runOnIdle { seed() }
        return { compose.runOnIdle { seed() } }
    }

    /** 395: the context ring split by Hermes' own categories, red at the end of the window. */
    @Test fun row395() = withClientlessVm(compose) { vm ->
        val ready = seedUsage(vm, percent = 92, counters = JSONObject().put("input_tokens", 1_234).put("output_tokens", 560))
        rowShot(395, ready = ready) { NativeAdministration(vm, "Session usage") }
    }

    /** 396: the chat's five figure cards, every one of them from a counter Hermes sent. */
    @Test fun row396() = withClientlessVm(compose) { vm ->
        val ready = seedUsage(vm, percent = 42, counters = JSONObject().put("input_tokens", 1_234).put("output_tokens", 560)
            .put("cache_read_tokens", 900_000).put("tokens_per_s", 42.37).put("api_calls", 12).put("compression_count", 2))
        rowShot(396, ready = ready) { NativeAdministration(vm, "Session usage") }
    }

    /** 397: the checkpoint meter, with the chats it does not name left as the bar's own track. */
    @Test fun row397() = withClientlessVm(compose) { _ ->
        val state = NativeServerState(
            asked = true, answered = setOf("Session checkpoints"),
            checkpoints = listOf(NativeCheckpoint("Deploy watch", 3, 1_500_000), NativeCheckpoint("Inbox triage", 1, 500_000), NativeCheckpoint("Paper digest", 2, 300_000)),
            checkpointBytes = 9_000_000,
        )
        rowShot(397) { serverPage("Session checkpoints", state) }
    }
}
