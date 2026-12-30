package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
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
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.preferences
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.data.historyCalendarRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Row 426: the chat calendar over the real History list, with synthetic chats. Pictures land in the app's external files, `history-calendar`. */
class HistoryCalendarUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val today = LocalDate.now()
    private val busy = today.minusDays(5)
    private val quiet = today.minusDays(12)
    private val began = today.minusDays(20)
    private var language by mutableStateOf("en")
    private var fontScale by mutableStateOf(1f)
    private var paneWidth by mutableStateOf(0)

    @Before fun prepare() = runBlocking<Unit> { app.readTranslations("ar"); app.readTranslations("de") }

    private fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(ZoneId.systemDefault()).toEpochSecond().toDouble()

    /** Three chats on [busy], one of them begun on [began]; one on [quiet]; and a spread over the quarter for the shades. */
    private fun seed(fixture: NativeExperienceFixture) {
        fixture.addListedChat("cal-1", "Trip to the coast", at(busy, 9))
        fixture.addListedChat("cal-2", "Garden notes", at(busy, 11))
        fixture.addListedChat("cal-3", "Book club", at(busy, 13))
        fixture.sessions.getValue("cal-3").getJSONObject("info").put("started_at", at(began, 8))
        fixture.addListedChat("cal-4", "Bread recipe", at(quiet, 9))
        for (index in 0 until 40) fixture.addListedChat("spread-$index", "Synthetic chat $index", at(today.minusDays(25L + index * 11 % 60), 8 + index % 10))
    }

    @Suppress("UNCHECKED_CAST")
    private fun withHistory(prepare: (NativeExperienceFixture) -> Unit = {}, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture("synthetic-calendar-${System.nanoTime()}").also(::seed).also(prepare)
        val store = ViewModelStore()
        fun field(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
        var made: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            compose.runOnUiThread { made = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            val vm = checkNotNull(made)
            compose.runOnIdle {
                field(vm, "originGeneration").set(vm, 100)
                field(vm, "client").set(vm, fixture.client)
                (field(vm, "_ui").get(vm) as MutableStateFlow<AppState>).value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = true, restoringSession = false, showSessions = true)
            }
            compose.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale), LocalPersistentNavigation provides true,
                    LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    NativeLocalization(language) { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
                        Box(if (paneWidth == 0) Modifier.fillMaxSize() else Modifier.width(paneWidth.dp).fillMaxHeight()) { SessionList(vm, Modifier.fillMaxSize()) }
                    } } }
                }
            }
            awaitTag("history-calendar")
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { made?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { shown(tag) }
    private fun words(day: LocalDate, locale: Locale) = day.inWords(platformBestPattern(locale, "dMMMM") ?: "d MMMM", locale)
    private fun openCalendar() {
        compose.onNodeWithTag("history-calendar").performClick()
        awaitTag("history-day:$today")
    }
    private fun awaitRead() = compose.waitUntil(30_000) { !shown("history-calendar-loading") }

    private fun picture(name: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        compose.waitForIdle()
        automation.waitForIdle(400, 4000)
        val bitmap = requireNotNull(automation.takeScreenshot()) { "No screenshot" }
        val folder = File(requireNotNull(app.getExternalFilesDir(null)), "history-calendar").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    @Test fun aDayOpensItsChatsAndTheChipOrBackGoesBackToAll() = withHistory { _, _ ->
        val locale = InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.locales[0]
        openCalendar(); awaitRead()
        compose.onNodeWithTag("history-day:$busy").assertContentDescriptionEquals("${words(busy, locale)}, 3 chats").assertHasClickAction()
        compose.onNodeWithTag("history-day:$quiet").assertContentDescriptionEquals("${words(quiet, locale)}, 1 chat")
        compose.onNodeWithTag("history-day:$began").performScrollTo().assertContentDescriptionEquals("${words(began, locale)}, 1 chat").assertHasClickAction()
        compose.onNodeWithTag("history-day:${today.minusDays(2)}").performScrollTo().assertContentDescriptionEquals("${words(today.minusDays(2), locale)}, 0 chats").assertHasNoClickAction()
        assertTrue(compose.onNodeWithTag("history-day:$today").fetchSemanticsNode().config.toString().contains("Today, "))
        assertTrue("days to come are blank", !shown("history-day:${today.plusDays(1)}"))
        picture("sheet")

        compose.onNodeWithTag("history-day:$busy").performClick()
        compose.waitUntil(10_000) { !shown("history-calendar-sheet") && shown("history-filter-chip:day") }
        for (id in listOf("cal-1", "cal-2", "cal-3")) awaitTag("history-row:$id")
        assertTrue(!shown("history-row:cal-4"))
        assertTrue(!shown("history-day-unread"))
        picture("day")

        openCalendar(); awaitRead()
        compose.onNodeWithTag("history-day:$busy").assertIsSelected()
        compose.onNodeWithTag("history-day:$quiet").performClick()
        compose.waitUntil(10_000) { shown("history-row:cal-4") && !shown("history-row:cal-1") }
        compose.onNodeWithTag("history-filter-chip:day").performClick()
        compose.waitUntil(10_000) { !shown("history-filter-chip:day") && shown("history-row:cal-1") }

        openCalendar(); awaitRead()
        compose.onNodeWithTag("history-day:$quiet").performClick()
        compose.waitUntil(10_000) { shown("history-filter-chip:day") && !shown("history-row:cal-1") }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(10_000) { !shown("history-filter-chip:day") && shown("history-row:cal-1") }
    }

    /** The open chat's own menu deletes through `action()`, not through the list's row actions. */
    @Test fun aChatDeletedFromItsOwnMenuLeavesTheSavedCalendarToo() = withHistory { vm, fixture ->
        val request = historyCalendarRequest(archived = false, threads = false, hidden = vm.preferences.value.historyHiddenSources.sorted().joinToString(","), allProfiles = false)
        fun saved() = vm.screens.exact(fixture.scope, "history-filter", request)?.value?.rows("sessions").orEmpty().map(::sessionRowId)
        compose.runOnUiThread { vm.selectSession("cal-2") }
        compose.waitUntil(20_000) { vm.authenticatedScope()?.session == "cal-2" && vm.chat.value.projectionReady }
        openCalendar(); awaitRead()
        compose.waitUntil(10_000) { "cal-2" in saved() }
        compose.runOnUiThread { vm.action("/api/session/delete", json("session_id" to "cal-2")) }
        compose.waitUntil(20_000) { !fixture.sessions.containsKey("cal-2") }
        compose.waitUntil(10_000) { "cal-2" !in saved() }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("history-day:$busy") and hasContentDescription("2 chats", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** The picked day goes along to Archived and back without opening the sheet again. */
    @Test fun aPickedDayShowsItsArchivedChatsInTheArchivedView() = withHistory(prepare = { fixture ->
        fixture.addListedChat("cal-old", "Old lease", at(busy, 15))
        fixture.sessions.getValue("cal-old").getJSONObject("info").put("archived", true)
    }) { _, _ ->
        openCalendar(); awaitRead()
        compose.onNodeWithTag("history-day:$busy").performClick()
        compose.waitUntil(10_000) { shown("history-filter-chip:day") && shown("history-row:cal-1") && !shown("history-row:cal-old") }
        compose.onNodeWithTag("history-filter").performScrollTo().performClick()
        compose.onNodeWithTag("history-filter-archived").performScrollTo().performClick()
        compose.waitUntil(30_000) { shown("history-row:cal-old") && !shown("history-row:cal-1") && !shown("history-day-unread") }
        openCalendar(); awaitRead()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("history-day:$busy") and hasContentDescription("1 chat", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-day:$quiet").assertHasNoClickAction()
    }

    @Test fun allProfilesCountsTheChatsOfEveryProfile() = withHistory(prepare = { fixture ->
        runBlocking { listOf("default", "coder").forEach { app.cache.delete(fixture.scope.copy(profile = it), "read:/api/profiles") } }
        fixture.profileSessionIds = mapOf("default" to fixture.sessions.keys.toSet())
        fixture.addProfileConversation("coder", "cal-coder", "Build notes")
        fixture.sessions.getValue("cal-coder").getJSONObject("info").put("started_at", at(busy, 16)).put("last_active", at(busy, 16))
    }) { _, _ ->
        fun count(words: String) = compose.waitUntil(30_000) { compose.onAllNodes(hasTestTag("history-day:$busy") and hasContentDescription(words, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        openCalendar(); awaitRead(); count("3 chats")
        compose.onNodeWithTag("history-calendar-close").performClick()
        compose.waitUntil(10_000) { !shown("history-calendar-sheet") }
        compose.onNodeWithTag("history-filter").performClick()
        compose.onNodeWithTag("history-all-profiles").performClick()
        openCalendar(); awaitRead(); count("4 chats")
        compose.onNodeWithTag("history-day:$busy").performClick()
        for (row in listOf("default:cal-1", "coder:cal-coder")) awaitTag("history-row:$row")
    }

    @Test fun aDayThatWasNotReadSaysSoAndTakesNoTapUntilRetryReadsIt() = withHistory(prepare = { it.sessionListFailures = mapOf("default" to (500 to "Synthetic failure")) }) { vm, fixture ->
        // The test's effects go on beside the main thread: an answer that comes while the sheet is drawn for the first time is not seen by it.
        fixture.restDelayMs = 1_500
        openCalendar()
        try {
            compose.waitUntil(60_000) { compose.onAllNodes(hasTestTag("history-day:$busy") and hasContentDescription("Not loaded", substring = true)).fetchSemanticsNodes().isNotEmpty() && !shown("history-calendar-loading") }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            picture("not-loaded-late")
            throw AssertionError("reading: ${shown("history-calendar-loading")}, sheet: ${shown("history-calendar-sheet")}, connected: ${vm.ui.value.connected}, list says '${vm.ui.value.historyError}', " +
                "the day: ${compose.onAllNodesWithTag("history-day:$busy").fetchSemanticsNodes().map { it.config.toString().take(200) }}, asked: ${fixture.sessionListQueries.size}", e)
        }
        compose.onNodeWithTag("history-day:$busy").assertHasNoClickAction()
        assertEquals("no day is called empty", 0, compose.onAllNodes(hasContentDescription("0 chats", substring = true)).fetchSemanticsNodes().size)
        picture("not-loaded")
        fixture.sessionListFailures = emptyMap(); fixture.restDelayMs = 0
        compose.onNodeWithText("Retry").performClick()
        compose.waitUntil(30_000) { compose.onAllNodes(hasTestTag("history-day:$busy") and hasContentDescription("3 chats", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun theCalendarMirrorsInArabicAndFitsLargeText() {
        language = "ar"; fontScale = 2f
        withHistory { _, _ ->
            openCalendar(); awaitRead()
            assertTrue(compose.onNodeWithTag("history-day:$today").fetchSemanticsNode().config.toString().contains("اليوم"))
            val week = historyCalendarWeeks(busy, java.time.DayOfWeek.MONDAY).last().map { "history-day:$it" }
            val row = week.zipWithNext().filter { (a, b) -> shown(a) && shown(b) }.map { (a, b) -> compose.onNodeWithTag(a).fetchSemanticsNode().boundsInRoot to compose.onNodeWithTag(b).fetchSemanticsNode().boundsInRoot }
                .filter { (a, b) -> a.top == b.top }
            assertTrue("two days side by side", row.isNotEmpty())
            assertTrue("a later day is to the left", row.all { (a, b) -> b.right <= a.left + 1f })
            picture("arabic-x20")
            compose.onNodeWithTag("history-day:${today.minusDays(80)}").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("history-calendar-close").assertIsDisplayed()
        }
    }

    @Test fun theGermanHeaderFitsANarrowFoldedPhoneWithLargerText() {
        language = "de"; fontScale = 1.3f; paneWidth = 320
        withHistory { _, _ ->
            compose.onNodeWithText("Verlauf").performScrollTo().assertIsDisplayed()
            val bounds = listOf("history-filter", "history-calendar", "history-search-toggle").map { compose.onNodeWithTag(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
            assertTrue("side by side, in this order", bounds.zipWithNext().all { (a, b) -> a.right <= b.left + 1f })
            val title = compose.onNodeWithText("Verlauf").fetchSemanticsNode().boundsInRoot
            assertTrue("the title keeps its own room and one line", title.right <= bounds.first().left + 1f && title.height < bounds.first().height)
            picture("header-de-x13")
        }
    }
}
