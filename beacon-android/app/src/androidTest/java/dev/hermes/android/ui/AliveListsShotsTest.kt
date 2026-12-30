package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.OffsetDateTime
import kotlinx.coroutines.runBlocking

/**
 * The alive lists' captures (round 3 lane alive-lists, rows 359 and 362-370): the schedule ring with its delivery chips and run strip,
 * the drawer's own marks, a Kanban card face with the ghost card, a bot row's marks with the new agenda row, file types and project
 * icons, and the notification rows that word their own span. PNGs are written under the app's external files `alive-lists`, dark,
 * light, Arabic and 1.3x text; no network or Hermes connection is touched.
 */
class AliveListsShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-lists").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f),
        Light("light", false, false, 1f),
        ArabicDark("ar", true, true, 1f),
        LargeLight("light-x13", false, false, 1.3f),
    }

    private val look = mutableStateOf(Look.Dark)

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    @Test fun theClosedCountSpeaksTheDeliveryProblem() {
        compose.setContent { BeaconTheme { Row { ScheduleDeliveryCount(2, "Its chat is gone.") } } }
        val description = compose.onNodeWithText("+2").fetchSemanticsNode().config
            .getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription)
        assertTrue(description == listOf("+2 \u00b7 Its chat is gone."))
    }

    @Test fun talkBackNamesOnlyTheThreadThatFailed() {
        val chips = deliveryChips("phone:t,phone:t2,local", emptyMap(), emptyList(), "A thread")
        val failures = dev.hermes.android.data.scheduleDeliveryTargets("delivery error: That thread is no longer available (target phone:t2)", chips.map { it.id })
        compose.setContent { BeaconTheme { ScheduleDeliveryChips(chips, failures, { it }) {} } }
        fun description(id: String) = compose.onNodeWithTag("schedule-delivery:$id", useUnmergedTree = true)
            .fetchSemanticsNode().config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription)
        assertTrue(description("local").isNullOrEmpty())
        assertTrue(description("phone:t").isNullOrEmpty())
        assertTrue(description("phone:t2") == listOf("A thread \u00b7 Its chat is gone."))
    }

    @Test fun completedThreadRowKeepsRunTimeAndDotsAreNotIndividualButtons() {
        compose.setContent {
            BeaconTheme {
                Column {
                    CompletedScheduleRow("done", "Finished", "", "Ran yesterday", null, false, {})
                    ScheduleRunStrip(history())
                }
            }
        }
        compose.onNodeWithText("Ran yesterday").assertExists()
        compose.onNodeWithTag("schedule-run:0", useUnmergedTree = true).assertHasNoClickAction()
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    /** Two frames: the second one is the state this test set, not the one it replaced. */
    private fun capture(name: String, still: Boolean = false) {
        if (!still) compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(250)
        if (!still) compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    /**
     * Every capture runs the real glass theme, the app's own language and the four looks. A part that loops forever is drawn from a
     * clock this test advances ([still]), because Compose never reports idle while a loop is running.
     */
    private fun shotsFor(name: String, still: Boolean = false, content: @androidx.compose.runtime.Composable () -> Unit) {
        if (still) compose.mainClock.autoAdvance = false
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, current.scale),
                LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (current.arabic) "ar" else "en") {
                    BeaconTheme(dark = current.dark, skin = "default") {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.fillMaxSize().padding(16.dp).testTag("alive-lists-host"), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                content()
                            }
                        }
                    }
                }
            }
        }
        if (still) compose.mainClock.advanceTimeBy(64)
        awaitTag("alive-lists-host")
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            if (still) compose.mainClock.advanceTimeBy(320) else compose.waitForIdle()
            capture("$name-${next.key}", still)
        }
        if (still) compose.mainClock.autoAdvance = true
    }

    private fun job(id: String, state: String = "", lastStatus: String = "ok", paused: Boolean = false) =
        JSONObject().put("id", id).put("name", "Morning brief").put("schedule", "0 8 * * *").put("schedule_display", "Every day at 08:00")
            .put("next_run_at", "2026-12-16T08:00:00+04:00").put("last_run_at", "2026-12-15T08:00:00+04:00").put("last_status", lastStatus)
            .put("state", state).put("paused", paused).put("deliver", "thread")

    /** Hermes answers newest first, and an agent run's status is the end reason its session was booked with. */
    private fun history() = JSONObject().put("runs", JSONArray((1..10).map { index ->
        JSONObject().put("id", "run-$index").put("title", "Morning brief").put("session_id", "chat-$index")
            .put("end_reason", if (index == 4) "cron_incomplete_no_output" else "cron_complete").put("is_active", index == 1)
    }))

    /** 363, 362 and 364: the countdown ring in four states, the delivery chips, and the run strip with its own ticks. */
    @Test fun theScheduleCardFace() = withClientlessVm(compose) { _ ->
        shotsFor("schedule") {
            val text = uiTextLookup()
            // Five faces, wrapped two rows deep so the last ring is never clipped by the screen edge.
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    ScheduleCountdownRing(job("waiting"), .62f, uiText("today {0}").replace("{0}", "08:00"), uiText("Schedules")) {}
                    ScheduleCountdownRing(job("running", state = "running"), .18f, uiText("due now"), uiText("Schedules")) {}
                    ScheduleCountdownRing(job("failed", lastStatus = "error"), .95f, uiText("in {0} min").replace("{0}", "25"), uiText("Schedules")) {}
                }
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    ScheduleCountdownRing(job("paused", state = "paused"), null, uiText("tomorrow {0}").replace("{0}", "08:00"), uiText("Schedules")) {}
                    ScheduleCountdownRing(job("done", state = "completed"), 1f, "", uiText("Schedules")) {}
                }
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val thread = JSONObject().put("id", "phone:t1").put("title", "Launch notes").put("thread", true)
                val names = mapOf("phone:t1" to "A thread", "phone" to "Beacon chat", "local" to "Save result in Beacon")
                // Row 362: a thread wears its own title and avatar, never the generic "A thread".
                ScheduleDeliveryChips(deliveryChips("phone:t1,phone,local", names, listOf(thread), text("A thread")), emptyMap(), text) {}
                // A thread the plugin's list no longer names keeps its place under the app's own word, never a blank chip.
                ScheduleDeliveryChips(deliveryChips("phone:t1,phone:gone,local", names, listOf(thread), text("A thread")), mapOf("phone:gone" to dev.hermes.android.data.CHAT_GONE_LINE), text) {}
            }
            ScheduleRunStrip(history())
        }
    }

    /** 359 and 364: the drawer's Schedules ring and corner marks, and the Kanban tile's count. */
    @Test fun theDrawerMarks() = withClientlessVm(compose) { _ ->
        shotsFor("drawer") {
            val now = OffsetDateTime.parse("2026-12-15T09:00:00+04:00").toInstant()
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                    NavigationScheduleMark(drawerScheduleMark(listOf(job("a")), now), Icons.Rounded.Schedule, null)
                    NavigationScheduleMark(drawerScheduleMark(listOf(job("b", state = "running")), now), Icons.Rounded.Schedule, null)
                    NavigationScheduleMark(drawerScheduleMark(listOf(job("c", lastStatus = "error")), now), Icons.Rounded.Schedule, null)
                    NavigationScheduleMark(null, Icons.Rounded.Schedule, null)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    NavigationCountMark(3)
                    NavigationCountMark(12)
                }
            }
        }
    }

    /** 366: a card's status edge, its run clock, its marks, and the ghost card that hops when the board is empty. */
    @Test fun theKanbanCardFace() = withClientlessVm(compose) { _ ->
        shotsFor("kanban", still = true) {
            val started = java.time.Instant.now().epochSecond - 95
            Column(Modifier.width(320.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf("running", "blocked", "todo").forEach { status ->
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(kanbanStatusEdge(status)))
                        Surface(Modifier.weight(1f), shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                            Column(Modifier.padding(start = 15.dp, end = 12.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(uiText("Plan the weekend trip"), style = MaterialTheme.typography.titleMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    ChatAvatar("Coder", "coder", size = 24.dp)
                                    Text(uiText("Coder"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    KanbanCardMarks(2, if (status == "blocked") "4 d" else "", if (status == "blocked") 1 else 0)
                                    if (status == "running") KanbanRunClock(started)
                                }
                            }
                        }
                    }
                }
                KanbanGhostCard()
            }
        }
    }

    /** 370 and 365: a bot row's live ring, its spaces count and today's run, then the agenda rows under it. */
    @Test fun theBotRowsAndAgenda() = withClientlessVm(compose) { _ ->
        shotsFor("rooms", still = true) {
            Column(Modifier.width(340.dp)) {
                TeammateRow("Coder", "coder", "Reviews code", false, emptyList(), "shot-bot-typing",
                    marks = botRowMarks(typing = true, spaces = 2, runAt = "12:00")) {}
                TeammateRow("Writer", "writer", "Drafts posts", false, emptyList(), "shot-bot-idle",
                    marks = botRowMarks(typing = false, spaces = 1, runAt = "")) {}
            }
            // The home screen puts the agenda in a lazy list, so its rows are measured with an unbounded height; the capture gives them
            // the same room, or the spine would stretch to fill the page.
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                UpNextAgendaRow("Morning brief", "Default", "default", "12:00", uiText("in {0} min").replace("{0}", "20"), true, "shot-agenda-soon") {}
                UpNextAgendaRow("Launch notes", "Coder", "coder", "14:00", uiText("in {0} h").replace("{0}", "2"), false, "shot-agenda-today") {}
                UpNextAgendaRow("Inbox sweep", "Writer", "writer", "21:30", uiText("in {0} h").replace("{0}", "10"), false, "shot-agenda-evening") {}
            }
        }
    }

    /** 368 and 369: a file row's own type glyph and label, and the project's icon tile with its colour dot. */
    @Test fun theFileTypesAndProjectIcons() = withClientlessVm(compose) { _ ->
        shotsFor("library") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf("Q3 report.pdf", "Trip map.png", "notes.md", "voice-note.m4a").forEach { name ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(fileCategoryGlyph(dev.hermes.android.core.receivedFileCategory(name)), null, Modifier.width(22.dp))
                        Text(name, style = MaterialTheme.typography.bodyLarge)
                        Text(dev.hermes.android.core.receivedFileType(name), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf("rocket" to "hsl(210 68% 58%)", "terminal" to "hsl(150 68% 58%)", "" to "").forEach { (icon, colour) ->
                    val project = JSONObject().put("icon", icon).put("color", colour)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        ProjectIconTile(project)
                        Text(uiText("Beacon phone"), style = MaterialTheme.typography.titleMedium)
                        ProjectColorDot(projectColor(project))
                    }
                }
                // Hermes' own twelve swatches, six to a row so none is clipped.
                projectColorChoices.chunked(6).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { ProjectColorDot(projectColor(JSONObject().put("color", it))) }
                    }
                }
            }
        }
    }

    /** 369: Edit project's own picker, in Hermes' icons and Hermes' twelve swatches, each one named for TalkBack. */
    @Test fun theProjectAppearancePicker() = withClientlessVm(compose) { _ ->
        shotsFor("picker") {
            var icon by remember { mutableStateOf("rocket") }
            var color by remember { mutableStateOf(projectColorChoices[7]) }
            Column(Modifier.width(330.dp)) {
                ProjectAppearancePicker(icon, color, onIcon = { icon = it }, onColor = { color = it })
            }
        }
    }

    /** The notification fix: the two rows word their own span in the app's language, never the phone's. */
    @Test fun theNotificationRows() = withClientlessVm(compose) { _ ->
        shotsFor("notify") {
            val now = OffsetDateTime.parse("2026-12-15T09:00:00+04:00").toInstant().toEpochMilli()
            val spans = listOf(now - 5_000L, now - 39 * 60_000L, now - 2 * 3_600_000L, now - 26 * 3_600_000L, 0L)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                spans.forEach { at -> Text(agoText(now, at), Modifier.testTag("shot-ago"), style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}
