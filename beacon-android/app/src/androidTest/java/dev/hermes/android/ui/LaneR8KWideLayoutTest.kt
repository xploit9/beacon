package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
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
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import dev.hermes.android.BeaconTheme
import dev.hermes.android.preferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LaneR8KWideLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Suppress("UNCHECKED_CAST")
    private fun ui(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("_ui")
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<AppState>

    private fun withViewModel(block: (BeaconViewModel) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val savedPreferences = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = ""
                    it[booleanPreferencesKey("setup_complete")] = true
                    it[booleanPreferencesKey("setup_active")] = false
                }
            }
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory {
                    initializer { BeaconViewModel(app, SavedStateHandle()) }
                })[BeaconViewModel::class.java]
                ui(vm).value = AppState(
                    origin = "", tab = "More", connected = false,
                    initialChatReady = true, restoringSession = false,
                    setupComplete = true, morePage = "App updates",
                )
            }
            block(vm)
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking { app.preferences.updateData { savedPreferences } }
        }
    }

    @androidx.compose.runtime.Composable
    private fun targetWindow(fontScale: Float = 1f, width: Int = 870, content: @androidx.compose.runtime.Composable () -> Unit) {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale), androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(width.toFloat(), 940f)) {
            Box(Modifier.requiredSize(width.dp, 940.dp).testTag("lane-r8k-window")) { content() }
        }
    }

    private fun widthDp(tag: String): Float = compose.onNodeWithTag(tag)
        .fetchSemanticsNode().boundsInRoot.width / compose.activity.resources.displayMetrics.density

    @Suppress("UNCHECKED_CAST")
    private fun data(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("_data")
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<Map<String, JSONObject>>

    private fun assertSingleUnclippedLine(text: String) {
        val nodes = compose.onAllNodesWithText(text, useUnmergedTree = true)
        val count = nodes.fetchSemanticsNodes().size
        assertTrue("Expected a label $text", count > 0)
        for (index in 0 until count) {
            val layouts = mutableListOf<TextLayoutResult>()
            nodes[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals("Expected one layout for $text #$index", 1, layouts.size)
            assertEquals("$text #$index wraps", 1, layouts.single().lineCount)
            assertTrue("$text #$index is ellipsized", !layouts.single().isLineEllipsized(0))
        }
    }

    @Test fun settingsUsesAListAndCappedDetailAtTheTargetWindow() = withViewModel { vm ->
        compose.setContent {
            NativeLocalization("en") { BeaconTheme {
                targetWindow { MoreScreen(vm) }
            } }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("lane-r8k-window").assertExists()
        compose.onNodeWithTag("settings-wide-list").assertIsDisplayed()
        compose.onNodeWithTag("settings-wide-detail").assertExists()
        compose.onNodeWithTag("settings-row:App updates").assertIsSelected()
        val appUpdateTitles = compose.onAllNodesWithText("App updates", useUnmergedTree = true).fetchSemanticsNodes()
        // The 870 dp window can overflow a phone-sized test screen, so compare with the list's right edge, not x = 0.
        val listRight = compose.onNodeWithTag("settings-wide-list").fetchSemanticsNode().boundsInRoot.right
        assertTrue("Selected Settings page did not render in the detail pane", appUpdateTitles.any { it.boundsInRoot.left >= listRight })
        assertTrue("Settings hub exceeds 360 dp: ${widthDp("settings-wide-list")}", widthDp("settings-wide-list") <= 360f)
        assertTrue("Settings detail exceeds 640 dp: ${widthDp("settings-wide-detail")}", widthDp("settings-wide-detail") <= 640f)
    }

    @Test fun drawerLabelsFitAtDefaultAndLargeText() = withViewModel { vm ->
        val fontScale = mutableFloatStateOf(1f)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme {
                targetWindow(fontScale.floatValue, width = 1000) {
                    AdaptiveCallNavigation(
                        drawer = rememberDrawerState(DrawerValue.Open),
                        showNavigation = true,
                        navigation = {
                            SessionList(vm, Modifier.fillMaxSize().testTag("navigation-menu"), beforeHistory = { SidebarNavigation(vm) })
                        },
                        content = { Box(Modifier.fillMaxSize()) },
                    )
                }
            } }
        }
        fun assertDrawer(fontScaleValue: Float, panelTag: String) {
            if (fontScaleValue > 1f) {
                // Large text keeps every tile in the one row, with no More path.
                compose.onAllNodesWithTag("navigation-more").assertCountEquals(0)
                compose.onNodeWithTag("navigation-bots").assertExists()
            }
            compose.onNodeWithTag("navigation-bots").assertTextContains("Bots")
            compose.onNodeWithTag("history-folder:all").assertTextEquals("All")
            compose.onNodeWithTag("history-folder:pinned").assertTextEquals("Pinned")
            compose.onNodeWithTag("history-folder:threads").assertTextEquals("Threads")
            val labels = listOf("Vault", "Bots", "All", "Unread", "Pinned", "Threads")
            labels.forEach(::assertSingleUnclippedLine)
            compose.onNodeWithTag(panelTag).assertIsDisplayed()
            val panelWidth = widthDp(panelTag)
            assertTrue("Drawer is narrower than 320 dp at font scale $fontScaleValue: $panelWidth", panelWidth >= 320f)
            assertTrue("Drawer exceeds 360 dp at font scale $fontScaleValue: $panelWidth", panelWidth <= 360f)
        }
        compose.waitForIdle()
        assertDrawer(1f, "beacon-persistent-navigation")
        compose.runOnIdle { fontScale.floatValue = 1.3f }
        compose.waitForIdle()
        assertDrawer(1.3f, "beacon-persistent-navigation")
    }

    @Test fun filesKeepsItsWideBrowserWithinTheContentCap() = withViewModel { vm ->
        compose.setContent {
            NativeLocalization("en") { BeaconTheme {
                targetWindow { SpacesScreen(vm) }
            } }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("files-content").assertIsDisplayed()
        assertTrue("Files content exceeds 720 dp: ${widthDp("files-content")}", widthDp("files-content") <= 720f)
    }

    @Test fun filesPathStaysOneScrollableRowAtPhoneWidth() = withViewModel { vm ->
        val path = "C:\\Users\\someone\\Documents\\very-long-project-name\\nested\\last-folder"
        val scope = Scope("https://synthetic.invalid", "someone", "default")
        BeaconViewModel::class.java.getDeclaredField("cachedOwnerScope").apply { isAccessible = true }.set(vm, scope)
        data(vm).value = mapOf("files" to JSONObject().put("_scope_key", scope.key).put("_requested_path", "")
            .put("path", path).put("parent", "C:\\Users\\someone\\Documents\\very-long-project-name\\nested")
            .put("root", JSONObject.NULL).put("locked_root", JSONObject.NULL).put("can_change_path", true).put("entries", JSONArray()))
        compose.setContent {
            NativeLocalization("en") { BeaconTheme {
                CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(360f, 740f)) { Box(Modifier.requiredSize(360.dp, 740.dp)) { SpacesScreen(vm) } }
            } }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("files-path", useUnmergedTree = true).assertIsDisplayed()
        // The trail is one row that scrolls sideways and opens at its end, so the folder above the open one stays on screen.
        compose.onNodeWithTag("files-crumb:5", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun settingsClosesTheDrawerWhenLeaving() = withViewModel { vm ->
        compose.runOnIdle {
            ui(vm).value = ui(vm).value.copy(tab = "Chat", morePage = "", showSessions = true)
            vm.more("App updates")
            assertFalse(vm.ui.value.showSessions)
            vm.backFromSettings()
            assertEquals("Chat", vm.ui.value.tab)
            assertFalse(vm.ui.value.showSessions)
        }
    }

    @Test fun settingsShowsBothPanesAtFoldWidth() = withViewModel { vm ->
        compose.setContent {
            NativeLocalization("en") { BeaconTheme {
                CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(740f, 900f)) {
                    Box(Modifier.requiredSize(740.dp, 900.dp)) { MoreScreen(vm) }
                }
            } }
        }
        compose.onNodeWithTag("settings-wide-list").assertExists()
        compose.onNodeWithTag("settings-wide-detail").assertExists()
    }

    @Test fun filesCloseTheDrawerWhenLeaving() = withViewModel { vm ->
        compose.runOnIdle {
            ui(vm).value = ui(vm).value.copy(tab = "Chat", morePage = "", showSessions = true)
            vm.tab("Spaces")
            assertFalse(vm.ui.value.showSessions)
            vm.tab("Chat")
            assertFalse(vm.ui.value.showSessions)
        }
    }

    @Test fun callAndFilesFitKeepTheComposedDraftAndScroll() {
        val inCall = androidx.compose.runtime.mutableStateOf(false)
        val listWidth = androidx.compose.runtime.mutableStateOf<Float?>(null)
        lateinit var draft: androidx.compose.runtime.MutableState<androidx.compose.ui.text.input.TextFieldValue>
        lateinit var list: androidx.compose.foundation.lazy.LazyListState
        compose.setContent {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(800f, 900f)) {
                Box(Modifier.requiredSize(800.dp, 900.dp)) {
                    AdaptiveCallNavigation(
                        drawer = rememberDrawerState(DrawerValue.Closed), showNavigation = true,
                        fitCall = inCall.value, listWidthDp = listWidth.value,
                        navigation = {},
                    ) {
                        draft = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(
                            androidx.compose.ui.text.input.TextFieldValue("example draft", androidx.compose.ui.text.TextRange(2, 5))) }
                        list = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = 4)
                        androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                            androidx.compose.foundation.text.BasicTextField(draft.value, { draft.value = it })
                            androidx.compose.foundation.lazy.LazyColumn(state = list) {
                                items(50) { androidx.compose.material3.Text("Line $it") }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("beacon-persistent-navigation").assertCountEquals(0)
        val initialDraft = compose.runOnIdle { draft.value }
        val initialScroll = compose.runOnIdle { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
        compose.runOnIdle { inCall.value = true }
        compose.onNodeWithTag("beacon-persistent-navigation").assertExists()
        compose.runOnIdle { assertEquals(initialDraft, draft.value); assertEquals(initialScroll, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset); inCall.value = false; listWidth.value = FILES_LIST_WIDTH_DP }
        compose.onAllNodesWithTag("beacon-persistent-navigation").assertCountEquals(0)
        compose.runOnIdle { assertEquals(initialDraft, draft.value); assertEquals(initialScroll, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset); listWidth.value = null }
        compose.onAllNodesWithTag("beacon-persistent-navigation").assertCountEquals(0)
        compose.runOnIdle { assertEquals(initialDraft, draft.value); assertEquals(initialScroll, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset) }
    }

    @Test fun viewModelDoesNotRestoreDrawerOnItsOwn() = withViewModel { vm ->
        val handle = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
        val replacementStore = ViewModelStore()
        try {
            compose.runOnIdle {
                vm.toggleSessions(true)
                val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
                val replacement = ViewModelProvider(replacementStore, viewModelFactory {
                    initializer { BeaconViewModel(app, handle) }
                })[BeaconViewModel::class.java]
                assertFalse(replacement.ui.value.showSessions)
            }
        } finally { compose.runOnIdle { replacementStore.clear() } }
    }
}
