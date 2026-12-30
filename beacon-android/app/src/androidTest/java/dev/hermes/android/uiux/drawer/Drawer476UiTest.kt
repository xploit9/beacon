package dev.hermes.android.uiux.drawer

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.preferences
import dev.hermes.android.ui.INBOX_DATA_KEY
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.SidebarNavigation
import dev.hermes.android.ui.navigationTiles
import dev.hermes.android.ui.navigationTilesFor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Row 476: five equal tiles stay inside the drawer, never scroll, and keep every label. */
class Drawer476UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val languages = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")

    private data class Look(val width: Dp = 360.dp, val fontScale: Float = 1f, val language: String = "en")
    private data class Case(val look: Look, val botMode: Boolean = false)

    @Suppress("UNCHECKED_CAST")
    private fun ui(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as MutableStateFlow<AppState>

    private fun withDrawer(
        look: Look = Look(),
        state: AppState = AppState(origin = "", tab = "Chat", tasksTab = "Schedules", connected = false, initialChatReady = true, restoringSession = false, setupComplete = true),
        block: (BeaconViewModel, androidx.compose.runtime.MutableState<Look>) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val savedPreferences = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        val current = mutableStateOf(look)
        try {
            runBlocking {
                languages.forEach { app.readTranslations(it) }
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = ""
                    it[booleanPreferencesKey("setup_complete")] = true
                    it[booleanPreferencesKey("setup_active")] = false
                }
            }
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                ui(vm).value = state
            }
            compose.setContent {
                val presentation = current.value
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, presentation.fontScale),
                    LocalLayoutDirection provides if (presentation.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    NativeLocalization(presentation.language) { BeaconTheme {
                        Surface(Modifier.requiredSize(presentation.width, 900.dp).testTag("drawer476-frame")) { SidebarNavigation(vm) }
                    } }
                }
            }
            compose.waitForIdle()
            block(vm, current)
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking { app.preferences.updateData { savedPreferences } }
        }
    }

    private fun assertFiveTiles(tags: List<String>, botMode: Boolean = false) {
        assertEquals(5, tags.size)
        compose.onNodeWithTag("navigation-tiles").assertExists().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.ScrollBy))
        assertEquals("one row of five clickable tiles", 5,
            compose.onAllNodes(hasAnyAncestor(hasTestTag("navigation-tiles")) and hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes().size)
        for (tag in tags) {
            compose.onNodeWithTag(tag).assertExists().assertHasClickAction().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).assertIsDisplayed()
        }
        val frame = compose.onNodeWithTag("drawer476-frame").getUnclippedBoundsInRoot()
        val row = compose.onNodeWithTag("navigation-tiles").getUnclippedBoundsInRoot()
        val bounds = tags.map { compose.onNodeWithTag(it).getUnclippedBoundsInRoot() }
        assertEquals("tile row fills the drawer width", (frame.right - frame.left).value - 24f, (row.right - row.left).value, 1f)
        assertTrue("tile row stays inside the drawer: $row in $frame", row.left >= frame.left && row.right <= frame.right)
        val width = bounds.first().right - bounds.first().left
        val height = bounds.first().bottom - bounds.first().top
        for (i in bounds.indices) {
            val tile = bounds[i]
            assertEquals("tile $i shares the row top", bounds[0].top.value, tile.top.value, 0.5f)
            assertEquals("tile $i shares the row bottom", bounds[0].bottom.value, tile.bottom.value, 0.5f)
            assertEquals("tile $i is equal width", width.value, (tile.right - tile.left).value, 0.5f)
            assertEquals("tile $i is equal height", height.value, (tile.bottom - tile.top).value, 0.5f)
            assertTrue("tile $i stays inside the drawer: $tile in $frame", tile.left >= frame.left && tile.right <= frame.right && tile.top >= frame.top && tile.bottom <= frame.bottom)
            assertTrue("tile $i stays inside the tile row: $tile in $row", tile.left >= row.left && tile.right <= row.right)
        }
        val ltr = bounds.zipWithNext().all { (a, b) -> a.right <= b.left }
        val rtl = bounds.zipWithNext().all { (a, b) -> b.right <= a.left }
        assertTrue("tiles stay in one reading direction in order", ltr || rtl)
        listOf("navigation-skills", "navigation-files", "navigation-projects", "navigation-more", "navigation-more-sheet").forEach {
            compose.onAllNodesWithTag(it).assertCountEquals(0)
        }
        if (!botMode) compose.onAllNodesWithTag("navigation-memory").assertCountEquals(0)
    }

    private fun assertTileLabels(tags: List<String>, fontScale: Float, context: String) {
        var fontSize: TextUnit? = null
        for (tag in tags) {
            val labels = compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true,
            )
            assertEquals("$context: one label on $tag", 1, labels.fetchSemanticsNodes().size)
            val layouts = mutableListOf<TextLayoutResult>()
            labels[0].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            val shown = layout.layoutInput.text.toString()
            assertTrue("$context: $tag uses one or two lines, not ${layout.lineCount} for '$shown'", layout.lineCount in 1..2)
            assertFalse("$context: $tag must not ellipsize '$shown'", (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
            assertEquals("$context: $tag shows every character of '$shown'", shown.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
            val size = layout.layoutInput.style.fontSize
            if (fontSize == null) fontSize = size else assertEquals("$context: $tag shares the label size", fontSize, size)
            val realSize = size.value * fontScale
            assertTrue("$context: $tag is never smaller than 10dp (${realSize}dp)", realSize >= 9.85f)
            if (layout.lineCount > 1) assertEquals("$context: multi-line labels use the 10dp floor", 10f, realSize, 0.15f)
            val tile = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            val label = labels[0].getUnclippedBoundsInRoot()
            assertTrue("$context: $tag label stays inside its tile: $label in $tile", label.left >= tile.left && label.right <= tile.right && label.top >= tile.top && label.bottom <= tile.bottom)
        }
    }

    @Test fun allFiveTilesStayInsideAtEveryWidthLanguageScaleAndBotMode() = withDrawer { vm, look ->
        val first = Case(Look(width = 360.dp))
        val cases = mutableListOf(first)
        for (bot in listOf(false, true)) for (width in listOf(336.dp, 360.dp)) for (language in languages) {
            for (scale in listOf(1f, 1.3f, 2f)) {
                val next = Case(Look(width = width, fontScale = scale, language = language), bot)
                if (next != first) cases += next
            }
        }
        for (case in cases) {
            val name = "${if (case.botMode) "bot" else "normal"} ${case.look.width.value.toInt()}dp ${case.look.language} ${case.look.fontScale}x"
            compose.runOnIdle {
                look.value = case.look
                ui(vm).value = ui(vm).value.copy(botModeEnabled = case.botMode)
            }
            compose.waitForIdle()
            val tags = navigationTilesFor(case.botMode).map { "navigation-${it.lowercase()}" }
            assertFiveTiles(tags, case.botMode)
            assertTileLabels(tags, case.look.fontScale, name)
        }
    }

    @Test fun iconsGrowWithTextSizeUpTo28dp() = withDrawer { _, look ->
        val tags = navigationTiles.map { "navigation-${it.lowercase()}-glyph" }
        fun icon(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
        var small = 0f
        for (scale in listOf(1f, 1.3f, 1.6f, 2f)) {
            compose.runOnIdle { look.value = Look(fontScale = scale) }
            compose.waitForIdle()
            val expected = minOf(28f, 20f * scale)
            for (tag in tags) {
                val bounds = icon(tag).getUnclippedBoundsInRoot()
                assertEquals("$tag icon width at ${scale}x", expected, (bounds.right - bounds.left).value, 0.6f)
                assertEquals("$tag icon height at ${scale}x", expected, (bounds.bottom - bounds.top).value, 0.6f)
            }
            if (scale == 1f) small = icon(tags.first()).getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
        }
        val capped = icon(tags.first()).getUnclippedBoundsInRoot().let { it.bottom - it.top }
        assertTrue("icons grow from 1.0 to 2.0", capped.value > small)
        assertEquals("the 2.0 icon is capped at 28dp", 28f, capped.value, 0.6f)
    }

    @Test fun unfoldedWidthShowsTheSameFiveTilesInOneRow() = withDrawer(Look(width = 600.dp)) { _, _ ->
        val tags = navigationTiles.map { "navigation-${it.lowercase()}" }
        assertFiveTiles(tags)
        assertTileLabels(tags, 1f, "unfolded")
    }

    @Test fun botModeSwapsKanbanForMemoryAndKeepsFiveTilesInOneRow() = withDrawer(
        state = AppState(origin = "", tab = "More", morePage = "Bots", tasksTab = "Schedules", connected = false, initialChatReady = true, restoringSession = false, setupComplete = true, botModeEnabled = true),
    ) { _, _ ->
        val tags = navigationTilesFor(true).map { "navigation-${it.lowercase()}" }
        assertFiveTiles(tags, botMode = true)
        assertTileLabels(tags, 1f, "bot mode")
        assertEquals(listOf("navigation-vault", "navigation-schedules", "navigation-bots", "navigation-memory", "navigation-settings"), tags)
        compose.onNodeWithTag("navigation-bots").assertIsSelected().assertTextContains("Bots")
        compose.onNodeWithTag("navigation-memory").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected)).assertTextContains("Memory")
        compose.onAllNodesWithTag("navigation-kanban").assertCountEquals(0)
    }

    @Test fun talkBackKeepsNameSelectedAndCount() = withDrawer { vm, _ ->
        compose.runOnIdle {
            vm.storeData(KANBAN_BOARDS_KEY, json("boards" to JSONArray(listOf(json("slug" to "default", "name" to "Default", "counts" to json("running" to 2, "review" to 1)))), "current" to "default"))
            vm.storeData(INBOX_DATA_KEY, json("unread_count" to 2, "items" to JSONArray()))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-kanban").assertTextContains("Kanban").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        compose.onNodeWithTag("navigation-inbox-count").assertContentDescriptionContains("Unread results: 2")
        compose.runOnIdle { ui(vm).value = ui(vm).value.copy(tab = "Tasks", tasksTab = "Board") }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-kanban").assertIsSelected()
    }

    /** Row 359: TalkBack hears what the tile marks show, and the ring goes around the icon, not across it. */
    @Test fun talkBackHearsRunningFailedAndTheCountAndTheRingClearsTheIcon() = withDrawer { vm, _ ->
        fun job(id: String, extra: org.json.JSONObject.() -> Unit) = json("id" to id, "enabled" to true, "state" to "scheduled",
            "next_run_at" to java.time.OffsetDateTime.now().plusHours(1).toString()).apply(extra)
        compose.runOnIdle {
            ui(vm).value = ui(vm).value.copy(showSessions = true)
            vm.storeData("crons", json("jobs" to JSONArray(listOf(job("live") { put("live_execution", json("id" to "run")) }, job("broken") { put("last_status", "error") }))))
            vm.storeData(KANBAN_BOARDS_KEY, json("boards" to JSONArray(listOf(json("slug" to "default", "name" to "Default", "counts" to json("running" to 2, "review" to 1)))), "current" to "default"))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-schedules").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Running, Failed"))
        compose.onNodeWithTag("navigation-kanban").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "3"))
        val ring = compose.onNode(hasTestTag("beacon-ring") and hasAnyAncestor(hasTestTag("navigation-schedules")), useUnmergedTree = true).getUnclippedBoundsInRoot()
        val icon = compose.onNodeWithTag("navigation-icon-schedules", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("The ring goes around the icon", ring.right - ring.left > icon.right - icon.left)
    }

    @Test fun theBoardCountSitsOnKanbanOrInBotModeOnSchedulesAndTheUnreadResultsAlwaysOnSchedules() = withDrawer { vm, _ ->
        compose.runOnIdle {
            vm.storeData(KANBAN_BOARDS_KEY, json("boards" to JSONArray(listOf(json("slug" to "default", "name" to "Default", "counts" to json("running" to 2, "review" to 1)))), "current" to "default"))
            vm.storeData(INBOX_DATA_KEY, json("unread_count" to 2, "items" to JSONArray()))
        }
        compose.waitForIdle()
        fun marksOn(mark: String, tile: String) =
            compose.onAllNodes(hasTestTag(mark) and hasAnyAncestor(hasTestTag(tile)), useUnmergedTree = true).fetchSemanticsNodes().size
        assertEquals(1, marksOn("navigation-kanban-count", "navigation-kanban"))
        assertEquals(0, marksOn("navigation-inbox-count", "navigation-kanban"))
        assertEquals(0, marksOn("navigation-kanban-count", "navigation-schedules"))
        assertEquals(1, marksOn("navigation-inbox-count", "navigation-schedules"))
        compose.onAllNodes(hasText("3") and hasAnyAncestor(hasTestTag("navigation-kanban-count")), useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasText("2") and hasAnyAncestor(hasTestTag("navigation-inbox-count")), useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("navigation-inbox-count").assertContentDescriptionContains("Unread results: 2")

        compose.runOnIdle { ui(vm).value = ui(vm).value.copy(tab = "More", morePage = "Bots", botModeEnabled = true) }
        compose.waitForIdle()
        assertEquals(1, marksOn("navigation-kanban-count", "navigation-schedules"))
        assertEquals(1, marksOn("navigation-inbox-count", "navigation-schedules"))
        assertEquals(0, marksOn("navigation-kanban-count", "navigation-memory"))
        assertEquals(0, marksOn("navigation-inbox-count", "navigation-memory"))
    }

    @Test fun tappingTilesSelectsTheirPageAndRepeatedTasksTapsChangeTheSelectedTab() = withDrawer { vm, _ ->
        compose.onNodeWithTag("navigation-vault").performClick()
        compose.runOnIdle { assertTrue(vm.ui.value.tab == "More" && vm.ui.value.morePage == "Vault") }
        compose.onNodeWithTag("navigation-settings").performClick()
        compose.runOnIdle { assertTrue(vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank()) }
        compose.onNodeWithTag("navigation-schedules").performClick()
        compose.runOnIdle { assertTrue(vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Schedules") }
        compose.onNodeWithTag("navigation-kanban").performClick()
        compose.runOnIdle { assertTrue(vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Board") }
        compose.onNodeWithTag("navigation-schedules").performClick()
        compose.runOnIdle { assertTrue(vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Schedules") }
        compose.onNodeWithTag("navigation-kanban").performClick()
        compose.runOnIdle { assertTrue(vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Board") }
    }

    @Test fun botTileReturnsToBotsFromAnotherBotModePage() = withDrawer(
        state = AppState(origin = "", tab = "More", morePage = "Vault", tasksTab = "Schedules", connected = false, initialChatReady = true, restoringSession = false, setupComplete = true, botModeEnabled = true),
    ) { vm, _ ->
        compose.onNodeWithTag("navigation-bots").performClick()
        compose.runOnIdle { assertTrue(vm.ui.value.botModeEnabled && vm.ui.value.tab == "More" && vm.ui.value.morePage == "Bots") }
    }

    @Test fun drawerCapturesEnglishGermanItalianAndArabicAtNormalAndLargeText() = withDrawer { _, look ->
        val directory = File(requireNotNull(ApplicationProvider.getApplicationContext<BeaconApplication>().getExternalFilesDir(null)), "drawer-476-r3").apply { mkdirs() }
        fun capture(name: String) {
            compose.waitForIdle()
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            File(directory, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
        }
        for (language in listOf("en", "de", "it", "ar")) for (scale in listOf(1f, 1.3f)) {
            compose.runOnIdle { look.value = Look(width = 336.dp, fontScale = scale, language = language) }
            capture("drawer-476-336dp-$language-${if (scale == 1f) "1.0" else "1.3"}")
        }
    }
}
