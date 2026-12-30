package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.preferences
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.hypot

/** Row 371: the drawer glyphs and the selected chat glide between their two on-screen places. */
class SharedGlyphUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun existsText(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun bounds(tag: String): DpRect = compose.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun node(matcher: androidx.compose.ui.test.SemanticsMatcher, useUnmergedTree: Boolean = true) =
        compose.onAllNodes(matcher, useUnmergedTree = useUnmergedTree).fetchSemanticsNodes().isNotEmpty()

    private fun titleMatcher(text: String, ancestor: String) =
        hasText(text) and hasAnyAncestor(hasTestTag(ancestor))

    private fun titleBounds(text: String, ancestor: String): DpRect =
        compose.onNode(titleMatcher(text, ancestor), useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun center(rect: DpRect): Offset = Offset(
        (rect.left.value + rect.right.value) / 2f,
        (rect.top.value + rect.bottom.value) / 2f,
    )

    private fun between(start: DpRect, end: DpRect, middle: DpRect): Boolean {
        val a = center(start)
        val b = center(end)
        val m = center(middle)
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared < 16f) return false
        val t = ((m.x - a.x) * dx + (m.y - a.y) * dy) / lengthSquared
        val onLine = hypot((m.x - (a.x + t * dx)).toDouble(), (m.y - (a.y + t * dy)).toDouble())
        return t > 0.08f && t < 0.92f && onLine < 12.0
    }

    private fun inside(outer: DpRect, inner: DpRect, slackDp: Float = 2f): Boolean =
        inner.left.value >= outer.left.value - slackDp &&
            inner.right.value <= outer.right.value + slackDp &&
            inner.top.value >= outer.top.value - slackDp &&
            inner.bottom.value <= outer.bottom.value + slackDp

    private fun assertChatATitleStaysHome(label: String) {
        var seen = false
        val rowTitle = titleMatcher("Travel planning", "history-row:chat-a")
        if (node(rowTitle)) {
            seen = true
            val row = bounds("history-row:chat-a")
            val title = compose.onNode(rowTitle, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("$label: chat A's row title stayed inside its row: $title in $row", inside(row, title))
        }
        val headerTitle = titleMatcher("Travel planning", "chat-header-title")
        if (node(headerTitle)) {
            seen = true
            val header = bounds("chat-header-title")
            val title = compose.onNode(headerTitle, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("$label: chat A's header title stayed inside its header: $title in $header", inside(header, title))
        }
        assertTrue("$label: chat A's title was still present to check", seen)
    }

    /** Real-time frame pumping so the fixture's asynchronous chat read can arrive while the transition is mid-flight. */
    private fun pump(millis: Long) {
        val end = System.nanoTime() + millis * 1_000_000L
        while (System.nanoTime() < end) {
            Thread.sleep(16)
            compose.mainClock.advanceTimeByFrame()
        }
    }

    private fun withFixture(showSessions: Boolean, window: Pair<Float, Float>? = null, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        val store = ViewModelStore()
        val fixture = NativeExperienceFixture("lists-371-${System.nanoTime()}")
        val scope = fixture.scope.session("chat-a")
        var constructed: BeaconViewModel? = null
        try {
            runBlocking { app.auth.persist(fixture.client.auth) }
            compose.runOnUiThread {
                constructed = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            val vm = constructed!!
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true,
                    loading = false, restoringSession = false, setupComplete = true, initialChatReady = true,
                    tab = "Chat", showSessions = showSessions,
                    bootstrap = dev.hermes.android.core.json("voice" to dev.hermes.android.core.json("available" to false)),
                    sessions = fixture.sessions.keys.sorted().map(fixture::snapshot),
                )
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") }, projectionReady = true)
            }
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        NativeWindowLayout(compose.activity) {
                            if (window != null) CompositionLocalProvider(LocalDensity provides Density(1f), androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(window.first, window.second, 1f)) {
                                Box(Modifier.requiredSize(window.first.dp, window.second.dp)) { BeaconRoot(vm) }
                            } else Box(Modifier.fillMaxSize()) { BeaconRoot(vm) }
                        }
                    }
                }
            }
            compose.waitForIdle()
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking {
                app.preferences.updateData { prior }
                app.auth.remove(fixture.scope.origin)
            }
        }
    }

    @Test fun historyTapBGlidesItsTitleAndKeepsChatATitleHome() = historyTapB(wide = true)

    @Test fun historyTapBOnAPhoneGlidesItsTitleFromTheDrawer() = historyTapB(wide = false)

    /** Wide is the unfolded layout, side by side; otherwise the rows stand on the home page, which is gone once the chat covers it. */
    private fun historyTapB(wide: Boolean) = animations("1") {
        withFixture(showSessions = true, window = if (wide) 1000f to 1500f else null) { vm, _ ->
            await { exists("history-row:chat-a") && exists("history-row:chat-b") && exists("chat-header-title") }
            compose.onNodeWithTag("history-row:chat-b").performScrollTo()
            compose.waitForIdle()
            val rowStart = titleBounds("Reading list", "history-row:chat-b")
            compose.mainClock.autoAdvance = false
            try {
                compose.onNodeWithTag("history-row:chat-b").performClick()
                val samples = mutableListOf<DpRect>()
                fun capture() {
                    if (vm.chat.value.sessionId == "chat-b" && node(titleMatcher("Reading list", "chat-header-title"))) {
                        samples += titleBounds("Reading list", "chat-header-title")
                    }
                }
                // Every frame from the tap is sampled, so the first one that holds B's header title is seen.
                val deadline = System.nanoTime() + 5_000_000_000L
                while (samples.isEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(16)
                    compose.mainClock.advanceTimeByFrame()
                    capture()
                }
                assertTrue("chat B's header arrived during the handover", samples.isNotEmpty())
                assertChatATitleStaysHome("as chat B's header arrives")
                repeat(60) { frame ->
                    compose.mainClock.advanceTimeByFrame()
                    capture()
                    if (wide || compose.onNodeWithTag("history-row:chat-a", useUnmergedTree = true).fetchSemanticsNode().layoutInfo.isPlaced)
                        assertChatATitleStaysHome("while chat B's title glides, frame $frame")
                }
                val end = samples.last()
                val first = samples.first()
                assertTrue("B's title never shows at its end place $end before it moves: first $first",
                    hypot((center(first).x - center(end).x).toDouble(), (center(first).y - center(end).y).toDouble()) > 24.0)
                // The drawer slides away sideways under a phone's move, so there only the climb to the header is a straight measure.
                val middle = samples.firstOrNull {
                    if (wide) between(rowStart, end, it)
                    else (center(it).y - center(rowStart).y) / (center(end).y - center(rowStart).y) in 0.08f..0.92f
                }
                assertTrue("chat B's title glides between its row $rowStart and header $end over ${samples.size} frames", middle != null)
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
        }
    }

    /** On a phone unfolded upright, where the list is a drawer over the page. Folded it is home, which never lies over Vault (row 147). */
    @Test fun closingTheDrawerOverVaultGlidesTheLockBackToTheHeader() = animations("1") {
        withFixture(showSessions = true, window = 724f to 784f) { vm, _ ->
            await { exists("navigation-vault-glyph") }
            compose.onNodeWithTag("navigation-vault").performClick()
            await { vm.ui.value.morePage == "Vault" && !vm.ui.value.showSessions && exists("vault-page") }
            compose.waitForIdle()
            compose.runOnIdle { vm.toggleSessions(true) }
            await { vm.ui.value.showSessions && exists("navigation-vault-glyph") }
            compose.waitForIdle()
            val start = bounds("navigation-vault-glyph")
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { vm.toggleSessions(false) }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(96)
                val middle = bounds("page-glyph-vault")
                compose.mainClock.advanceTimeBy(400)
                val end = bounds("page-glyph-vault")
                assertTrue("closing the drawer glides the Vault lock from tile $start to header $end through $middle",
                    between(start, end, middle))
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
        }
    }

    @Test fun openingVaultFromItsTileGlidesTheLockToTheNewHeader() =
        openingFromTile("vault") { it.morePage == "Vault" && exists("vault-page") }

    @Test fun openingSettingsFromItsTileGlidesItsIconToTheNewHeader() =
        openingFromTile("settings") { it.tab == "More" && it.morePage == "" }

    @Test fun openingSchedulesFromItsTileGlidesItsIconToTheNewHeader() = openingFromTile("schedules") { it.tab == "Tasks" && it.tasksTab != "Board" }

    @Test fun openingKanbanFromItsTileGlidesItsIconToTheNewHeader() = openingFromTile("kanban") { it.tab == "Tasks" && it.tasksTab == "Board" }

    private fun openingFromTile(name: String, opened: (AppState) -> Boolean) = animations("1") {
        withFixture(showSessions = true) { vm, _ ->
            await { exists("navigation-$name-glyph") }
            compose.waitForIdle()
            val start = bounds("navigation-$name-glyph")
            compose.mainClock.autoAdvance = false
            try {
                compose.onNodeWithTag("navigation-$name").performClick()
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(96)
                assertTrue("the new $name page is on screen", opened(vm.ui.value) && exists("page-glyph-$name"))
                val middle = bounds("page-glyph-$name")
                compose.mainClock.advanceTimeBy(400)
                val end = bounds("page-glyph-$name")
                assertTrue("opening $name glides its icon from tile $start to header $end through $middle",
                    between(start, end, middle))
                // Folded, home takes the icon back out of the header it stood in.
                if (!exists("home-list")) return@withFixture
                compose.mainClock.autoAdvance = true
                compose.waitForIdle()
                compose.mainClock.autoAdvance = false
                compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(96)
                assertTrue("home is back", vm.ui.value.showSessions)
                val returning = bounds("navigation-$name-glyph")
                compose.mainClock.advanceTimeBy(400)
                val home = bounds("navigation-$name-glyph")
                assertTrue("Back glides the $name icon from header $end to tile $home through $returning", between(end, home, returning))
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
        }
    }

    @Test fun stillOpensVaultImmediately() = animations("0") {
        withFixture(showSessions = true) { vm, _ ->
            await { exists("navigation-vault-glyph") }
            compose.onNodeWithTag("navigation-vault").performClick()
            await { vm.ui.value.morePage == "Vault" && exists("vault-page") && exists("page-glyph-vault") }
            compose.waitForIdle()
            compose.onNodeWithTag("vault-page").assertIsDisplayed()
        }
    }

    @Test fun cachedVaultFirstFrameIsComposedAndInteractiveDuringMotion() = animations("1") {
        withFixture(showSessions = true) { vm, fixture ->
            val itemId = fixture.seedVaultLogin("default", "Synthetic mailbox", "https://mail.invalid", "owner@example.invalid")
            val itemTag = "vault-item:$itemId"
            // Warm Vault's saved snapshot once, so the measured open is the cached path.
            await { exists("navigation-vault-glyph") }
            compose.onNodeWithTag("navigation-vault").performClick()
            await {
                vm.ui.value.morePage == "Vault" && exists(itemTag) &&
                    runCatching { compose.onNodeWithTag(itemTag).assertIsEnabled(); true }.getOrDefault(false)
            }
            compose.waitForIdle()

            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            await { vm.ui.value.tab == "Chat" && exists("navigation-toggle") }
            compose.waitForIdle()
            // Folded, Back has gone to the list itself (row 147).
            if (!vm.ui.value.showSessions) compose.onNodeWithTag("navigation-toggle").performClick()
            await { vm.ui.value.showSessions && exists("navigation-vault-glyph") }
            compose.waitForIdle()

            compose.mainClock.autoAdvance = false
            var composedAt = 0
            try {
                compose.onNodeWithTag("navigation-vault").performClick()
                while (composedAt < 30 && !exists(itemTag)) {
                    compose.mainClock.advanceTimeByFrame()
                    composedAt++
                }
                assertTrue("cached Vault content must compose without waiting for a later frame (took $composedAt)", composedAt in 0..2)
                assertTrue("the cached page is on that first frame", exists("vault-page"))
                compose.onNodeWithTag(itemTag).assertIsEnabled().assertHasClickAction()
            } finally {
                compose.mainClock.autoAdvance = true
            }

            // The modal drawer scrim legitimately owns touches until its close animation settles.
            await {
                !vm.ui.value.showSessions &&
                    runCatching { compose.onNodeWithTag("navigation-vault").assertIsNotDisplayed() }.isSuccess
            }
            compose.waitForIdle()

            compose.mainClock.autoAdvance = false
            try {
                val clickAt = compose.mainClock.currentTime
                compose.onNodeWithTag(itemTag).performClick()
                var itemFrame = 0
                while (itemFrame < 30 && !existsText("Close")) {
                    compose.mainClock.advanceTimeByFrame()
                    itemFrame++
                }
                assertTrue("the cached item dialog must open", existsText("Close"))
                val dialogMs = compose.mainClock.currentTime - clickAt
                File(app.filesDir, "shared-glyph-first-frame.txt").writeText(
                    "composed_frame=$composedAt\nitem_frame=$itemFrame\ndialog_opened=true\ndialog_ms=$dialogMs\ntransition_ms=${BeaconMotion.Emphasis}\ndestination=Vault\n",
                )
                println("SHARED_GLYPH_FIRST_FRAME composed_frame=$composedAt item_frame=$itemFrame dialog_opened=true dialog_ms=$dialogMs destination=Vault")
            } finally {
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
        }
    }
}
