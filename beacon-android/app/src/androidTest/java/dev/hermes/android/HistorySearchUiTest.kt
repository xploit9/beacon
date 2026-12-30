package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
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
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.encodeProjection
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.HighlightedMatchText
import dev.hermes.android.ui.NativeSkillsState
import dev.hermes.android.ui.encodeFor
import dev.hermes.android.ui.NativeWindowLayout
import dev.hermes.android.ui.fixUxShot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Row 148: one search over chats, messages and what the phone has saved. Synthetic chats only. */
class HistorySearchUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    /** How the app is drawn; the text size is the phone's own only for a picture. */
    private class Look(val language: String = "en", val dark: Boolean? = null, val fontScale: Float = 1f)
    private var look = Look()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Test fun previewShowsTheWholeLateMatchInBothDirectionsAndKeepsAnEarlyMatch() {
        val near = "Near harbour"
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                BeaconTheme {
                    Column(Modifier.width(180.dp)) {
                        val style = MaterialTheme.typography.bodyMedium
                        HighlightedMatchText(near, "harbour", style, Modifier.testTag("early-match"), maxLines = 1, overflow = TextOverflow.Ellipsis, frameMatch = true)
                        HighlightedMatchText("The village kept it lit out of habit and pride until the harbour was busy.", "harbour", style,
                            Modifier.testTag("late-match"), maxLines = 1, overflow = TextOverflow.Ellipsis, frameMatch = true)
                        val sender = "Long sender ".repeat(20) + ": "
                        HighlightedMatchText(sender + "The harbour was busy.", "harbour", style, Modifier.testTag("long-sender"),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, from = sender.length, frameMatch = true)
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                            HighlightedMatchText("احتفظ الناس بالضوء لسنوات طويلة حتى وصلوا إلى المرفأ القديم", "المرفأ", style,
                                Modifier.testTag("rtl-match"), maxLines = 1, overflow = TextOverflow.Ellipsis, frameMatch = true)
                        }
                    }
                }
            }
        }
        for ((tag, word) in listOf("early-match" to "harbour", "late-match" to "harbour", "long-sender" to "harbour", "rtl-match" to "المرفأ")) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(hasAnyAncestor(hasTestTag(tag)) and hasText(word, substring = true), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            val shown = layout.layoutInput.text
            val match = shown.spanStyles.single()
            assertEquals(word, shown.text.substring(match.start, match.end))
            assertTrue("$tag shows the full match on the first line", match.end <= layout.getLineEnd(0, visibleEnd = true))
            if (tag == "early-match") assertEquals(near, shown.text) else assertTrue(shown.text.startsWith("…"))
        }
    }

    @Test fun anOverwideMatchStartsTheFirstLineAtTwoTimesText() {
        val match = "walrus".repeat(25)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                BeaconTheme {
                    Box(Modifier.width(180.dp)) {
                        HighlightedMatchText("The summary begins with $match.", match, MaterialTheme.typography.bodyMedium,
                            Modifier.testTag("overwide-match"), maxLines = 1, overflow = TextOverflow.Ellipsis, frameMatch = true)
                    }
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasAnyAncestor(hasTestTag("overwide-match")) and hasText(match, substring = true), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertEquals(0, layout.layoutInput.text.spanStyles.single().start)
        assertTrue(layout.getLineEnd(0, visibleEnd = true) > 0)
        assertTrue(layout.layoutInput.text.text.startsWith(match))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(
        prepare: (BeaconViewModel, NativeExperienceFixture) -> Unit = { _, _ -> },
        content: @Composable (BeaconViewModel, NativeExperienceFixture) -> Unit = { vm, _ -> BeaconRoot(vm) },
        block: (BeaconViewModel, NativeExperienceFixture) -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        // Each case gets its own owner so saved drafts and shells from one case never leak into the next.
        val fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}")
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = ""
                    it[booleanPreferencesKey("setup_complete")] = true
                    it[booleanPreferencesKey("setup_active")] = false
                }
                app.auth.persist(fixture.client.auth)
                dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
                app.readTranslations(look.language)
            }
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            compose.runOnUiThread {
                constructed = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            val vm = constructed!!
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile,
                    tab = "Chat", authenticated = true, connected = true, restoringSession = false, setupComplete = true, initialChatReady = true)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
                prepare(vm, fixture)
            }
            compose.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, look.fontScale),
                    LocalLayoutDirection provides if (look.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    NativeLocalization(look.language) { BeaconTheme(dark = look.dark ?: isSystemInDarkTheme()) {
                        NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { content(vm, fixture) } }
                    } }
                }
            }
            compose.waitForIdle()
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)
    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    /** Words in the chat itself: the list behind it shows the same ones under the chat's title. */
    private fun said(words: String) = compose.onAllNodes(hasText(words, substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true)
    /** A page has opened over the search; its keyboard goes with it, or the first Back would only close that. */
    private fun keyboardGone() = await { compose.runOnUiThread { androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != true } }
    /** The row is in the list, wherever the keyboard and a low screen leave it. */
    private fun listed(tag: String) = runCatching { menu(tag) }.isSuccess
    private fun menu(tag: String) = compose.onNodeWithTag("navigation-menu").performScrollToNode(hasTestTag(tag))

    /** What the plugin's route answers (hermes-plugin/beacon/native.py search_messages). */
    private fun hit(id: Int, words: String, chat: String = "chat-a", title: String = "Travel planning") = json("id" to id, "chat_id" to chat, "session_id" to chat,
        "role" to "assistant", "snippet" to words, "title" to title, "timestamp" to 1_790_000_000.0, "source" to "android")
    private fun answer(vararg hits: JSONObject): (String, okhttp3.HttpUrl?) -> Pair<Int, JSONObject> = { _, _ -> 200 to json("results" to JSONArray(hits.toList())) }

    private fun type(vm: BeaconViewModel, words: String) {
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.sessions.isNotEmpty() && !vm.ui.value.historyLoading }
        compose.onNodeWithTag("history-search-toggle").performClick()
        await { shown("history-search") }
        compose.onNodeWithTag("history-search").performTextReplacement(words)
    }

    @Test fun aCronNameIsTheHighlightedTitleForBothKindsOfPost() = withFixture(prepare = { _, fixture ->
        val done = "[Cron delivery: Walrus brief]\nAll clear"
        val error = "[Cron delivery: Walrus brief]\n\u26A0\uFE0F Cron 'Walrus brief' failed: hidden diagnostics. " +
            "See the full run with `hermes cron runs job-1` (output saved under ~/.hermes/cron/output/job-1/)."
        fixture.messageSearch = answer(
            hit(10, "[Cron delivery: >>>Walrus<<< brief]\nAll clear").put("role", "user").put("kind", "cron_delivery").put("text", done),
            hit(11, "[Cron delivery: >>>Walrus<<< brief]\n").put("role", "user").put("kind", "cron_delivery").put("text", error),
        )
    }) { vm, _ ->
        type(vm, "Walrus")
        for (id in listOf(10, 11)) {
            val tag = "search-message:$id"
            await { listed(tag) }
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(hasAnyAncestor(hasTestTag(tag)) and hasText("Walrus brief"), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val title = layouts.single().layoutInput.text
            val mark = title.spanStyles.single()
            assertEquals("Walrus", title.text.substring(mark.start, mark.end))
        }
        compose.onNodeWithText("hidden diagnostics", substring = true).assertDoesNotExist()
    }

    @Test fun deletingALetterRestoresTheLastMessagesAnswerWithoutASkeleton() {
        val release = java.util.concurrent.CountDownLatch(1)
        val hold = java.util.concurrent.atomic.AtomicBoolean()
        try {
            withFixture(prepare = { _, fixture ->
                fixture.messageSearch = { _, _ ->
                    if (hold.get()) release.await(15, java.util.concurrent.TimeUnit.SECONDS)
                    200 to json("results" to JSONArray().put(hit(10, "The >>>walrus<<< swam.")))
                }
            }) { vm, _ ->
                type(vm, "walrus")
                await { shown("search-message:10") }
                hold.set(true)
                compose.onNodeWithTag("history-search").performTextReplacement("walrusx")
                await { shown("search-group:messages") && !shown("search-message:10") }
                compose.onNodeWithTag("search-messages-loading").assertDoesNotExist()
                compose.onNodeWithTag("history-search").performTextReplacement("walrus")
                await { shown("search-message:10") }
                compose.onNodeWithTag("search-messages-loading").assertDoesNotExist()
                release.countDown()
            }
        } finally { release.countDown() }
    }

    @Test fun aFoundMessageOpensItsChatAtThatMessageAndBackReturnsToTheSearch() = withFixture(prepare = { _, fixture -> fixture.messageSearch = answer(hit(10, "Compare the two >>>plans<<<.")) }) { vm, _ ->
        type(vm, "plans")
        await { shown("search-group:messages") && shown("search-message:10") }
        assertTrue(compose.onNodeWithTag("search-group:messages").fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        compose.onNodeWithTag("search-message:10").assertTextContains("Compare the two plans.", substring = true).performClick()
        await { !vm.ui.value.showSessions && vm.chat.value.sessionId == "chat-a" && vm.alertFocus.value == null }
        keyboardGone()
        assertTrue("The message is in the chat, so no sheet", !shown("earlier-messages"))
        compose.runOnIdle { vm.toggleSessions(true) }
        await { shown("search-message:10") }
        compose.onNodeWithTag("history-search").assertIsNotFocused()
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("history-search").assertIsFocused()
    }

    private fun closingFindFromAHistoryHitKeepsIt(byBack: Boolean) {
        withFixture(prepare = { vm, fixture ->
            longChat(fixture, "chat-a", 100, 100)
            show(vm, fixture, "chat-a")
        }) { vm, _ ->
            type(vm, "Synthetic line 100")
            // The words are searched a moment after the last letter; until then the old list stands, and its rows open as ordinary chats.
            await { vm.ui.value.query == "Synthetic line 100" && !vm.ui.value.historyLoading && listed("history-row:chat-a") }
            compose.onNodeWithTag("history-row:chat-a").performClick()
            await { !vm.ui.value.showSessions && vm.chat.value.sessionId == "chat-a" && shown("find-in-conversation") }
            keyboardGone()
            await { said("Synthetic line 100").fetchSemanticsNodes().isNotEmpty() && said("Synthetic line 100").onFirst().isDisplayed() && shown("find-navigator") }
            if (byBack) compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            // The list page stays built behind the chat, with a "Close search" of its own.
            else compose.onNode(hasContentDescription("Close search") and hasTestTag("history-search-close").not()).performClick()
            await { !shown("find-in-conversation") }
            Thread.sleep(1_000)
            compose.waitForIdle()
            assertTrue("the found message still stands on screen", said("Synthetic line 100").onFirst().isDisplayed())
            assertTrue("the chat is still near the start of its long transcript", (top() ?: 99) <= 1)
            assertTrue("Latest is offered to go to the end", shown("scroll-to-latest"))
        }
    }

    @Test fun closingFindByXFromAHistoryHitKeepsItsMessage() = closingFindFromAHistoryHitKeepsIt(byBack = false)

    @Test fun closingFindByBackFromAHistoryHitKeepsItsMessage() = closingFindFromAHistoryHitKeepsIt(byBack = true)

    @Test fun aChatFoundByItsNameOpensWithoutFind() = withFixture { vm, _ ->
        type(vm, "Travel")
        await { listed("history-row:chat-a") }
        compose.onNodeWithTag("history-row:chat-a").performClick()
        await { !vm.ui.value.showSessions && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        keyboardGone()
        compose.onNodeWithTag("find-in-conversation").assertDoesNotExist()
    }

    @Test fun aStockIdSupplementOpensWithoutFind() = withFixture(prepare = { _, fixture ->
        val older = "older-seaside"
        fixture.addProfileConversation(fixture.scope.profile, older, "Seaside plans")
        fixture.cue = { path -> when (path) {
            "/api/sessions" -> 200 to json("sessions" to JSONArray().put(json("id" to "chat-a", "title" to "Travel planning",
                "profile" to fixture.scope.profile, "source" to "android", "message_count" to 2)))
            "/api/sessions/search" -> 200 to json("results" to JSONArray().put(json("session_id" to older, "profile" to fixture.scope.profile,
                "source" to "android", "role" to JSONObject.NULL, "title" to "Seaside plans", "snippet" to "Session ID: $older")))
            else -> null
        } }
    }) { vm, _ ->
        type(vm, "older-seaside")
        await { listed("history-row:older-seaside") }
        compose.onNodeWithTag("history-row:older-seaside").performClick()
        await { !vm.ui.value.showSessions && vm.chat.value.sessionId == "older-seaside" && vm.chat.value.projectionReady }
        compose.onNodeWithTag("find-in-conversation").assertDoesNotExist()
    }

    /** Opened by the test once the sheet stands: here an effect may go on beside the page's drawing, which in the app it cannot, and an answer in the middle of the sheet's first drawing was lost. */
    private val sheetStands = java.util.concurrent.CountDownLatch(1)
    private fun sheetAnswers() { await { shown("earlier-messages") }; sheetStands.countDown() }

    @Test fun aRecentSearchStandsWithTheCursorBehindIt() = withFixture { vm, _ ->
        compose.runOnIdle { vm.recordRecentSearch("travel") }
        type(vm, "")
        await { shown("history-recent-search:travel") }
        compose.onNodeWithTag("history-recent-search:travel").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        compose.onNodeWithTag("history-recent-search:travel").performClick()
        compose.onNodeWithTag("history-search").performTextInput(" plans")
        compose.onNodeWithTag("history-search").assertTextContains("travel plans")
    }

    @Test fun aMessageOlderThanTheChatsRowsIsShownInASheet() = withFixture(prepare = { _, fixture -> fixture.messageSearch = { message, _ ->
        if (message.isNotEmpty()) sheetStands.await(10, java.util.concurrent.TimeUnit.SECONDS)
        200 to if (message.isEmpty()) json("results" to JSONArray().put(hit(3, "An early >>>walrus<<<")))
        else json("chat_id" to "chat-a", "title" to "Travel planning", "messages" to JSONArray()
            .put(json("id" to 2, "role" to "user", "display_kind" to "", "content" to "What did we see?", "timestamp" to 1_780_000_000.0))
            .put(json("id" to 3, "role" to "assistant", "display_kind" to "", "content" to "An early walrus", "timestamp" to 1_780_000_010.0)))
    } }) { vm, _ ->
        type(vm, "walrus")
        await { shown("search-message:3") }
        compose.onNodeWithTag("search-message:3").performClick()
        sheetAnswers()
        await { shown("earlier-messages-list") }
        compose.onNodeWithText("What did we see?").assertIsDisplayed()
        compose.onNodeWithText("An early walrus").assertIsDisplayed()
        compose.onNodeWithTag("earlier-messages-open").performClick()
        await { !shown("earlier-messages") }
        assertEquals("chat-a", vm.chat.value.sessionId)
    }

    @Test fun savedThingsShowThreeAndAllAndBackFromOneReturnsToTheSearch() = withFixture { vm, _ ->
        type(vm, "notification")
        await { shown("search-group:settings") }
        val rows = { compose.onAllNodes(SemanticsMatcher("a settings row") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("search-row:settings:") == true }).fetchSemanticsNodes().size }
        menu("search-all:settings")
        assertEquals(3, rows())
        compose.onNodeWithTag("search-all:settings").performClick()
        await { !shown("search-all:settings") }
        compose.onNodeWithTag("search-row:settings:Notifications & Keep connected").performClick()
        await { vm.ui.value.tab == "More" && !vm.ui.value.showSessions }
        keyboardGone()
        androidx.test.espresso.Espresso.pressBack()
        await { vm.ui.value.showSessions && shown("history-search") }
        compose.onNodeWithTag("history-search").assertTextContains("notification")
    }

    @Test fun backFromASkillReturnsToTheSearch() = withFixture(prepare = { vm, _ ->
        vm.phoneSettings.bind()
        (NativePhoneSettings::class.java.getDeclaredField("_skills").apply { isAccessible = true }.get(vm.phoneSettings) as MutableStateFlow<NativeSkillsState>).value =
            NativeSkillsState(profile = vm.ui.value.profile, skills = listOf(NativeSkill("travel-planning", "Plan a trip", "travel", true, "local")))
    }) { vm, _ ->
        type(vm, "travel-planning")
        await { listed("search-row:skills:travel-planning") }
        compose.onNodeWithTag("search-row:skills:travel-planning").performClick()
        assertTrue("${vm.ui.value.tab} ${vm.ui.value.morePage} ${vm.ui.value.showSessions} ${vm.phoneSettings.skills.value}",
            runCatching { await { vm.ui.value.morePage == "Skills" && vm.phoneSettings.skills.value.selected != null } }.isSuccess)
        keyboardGone()
        androidx.test.espresso.Espresso.pressBack()
        await { vm.ui.value.showSessions && shown("history-search") }
        compose.onNodeWithTag("history-search").assertTextContains("travel-planning")
    }

    /** Red before the repair: the first Back went past the skills list to the search. */
    @Test fun backFromASkillOfTheSkillsListIsTheListAndThenTheSearch() = withFixture { vm, _ ->
        type(vm, "Installed skills")
        await { listed("search-row:settings:Skills") }
        compose.onNodeWithTag("search-row:settings:Skills").performClick()
        await { vm.ui.value.morePage == "Skills" && vm.phoneSettings.skills.value.skills.any { it.name == "travel-planning" } }
        keyboardGone()
        compose.onNodeWithTag("skills-page").performScrollToNode(hasText("Travel planning", substring = true, ignoreCase = true) and hasClickAction())
        compose.onNode(hasText("Travel planning", substring = true, ignoreCase = true) and hasClickAction() and hasAnyAncestor(hasTestTag("skills-page"))).performClick()
        await { vm.phoneSettings.skills.value.selected != null }
        androidx.test.espresso.Espresso.pressBack()
        await { vm.phoneSettings.skills.value.selected == null }
        compose.waitForIdle()
        assertEquals("More" to "Skills", vm.ui.value.tab to vm.ui.value.morePage)
        androidx.test.espresso.Espresso.pressBack()
        await { vm.ui.value.showSessions && shown("history-search") }
    }

    /** The first Back may go to the page the search was opened over; the search is never lost. */
    @Test fun aSearchOpenedOverASettingsPageIsThereAgainAfterBack() = withFixture { vm, _ ->
        compose.runOnIdle { vm.more("Appearance") }
        type(vm, "Installed skills")
        await { listed("search-row:settings:Skills") }
        compose.onNodeWithTag("search-row:settings:Skills").performClick()
        await { vm.ui.value.morePage == "Skills" }
        keyboardGone()
        androidx.test.espresso.Espresso.pressBack()
        compose.waitForIdle()
        if (vm.ui.value.tab == "More") androidx.test.espresso.Espresso.pressBack()
        await { shown("history-search") }
        compose.onNodeWithTag("history-search").assertTextContains("Installed skills")
    }

    /** Red before the repair: an empty bar stood over the field, and Archived in a row of its own. */
    @Test fun theFieldIsTheTopOfTheSearchAndArchivedIsInTheRowOfFolders() = withFixture { vm, _ ->
        type(vm, "travel")
        await { shown("history-folder:archived") }
        compose.onAllNodesWithText("History").assertCountEquals(0)
        compose.onAllNodesWithTag("history-filter").assertCountEquals(1)
        fun middle(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot().let { (it.top + it.bottom).value / 2 }
        assertEquals(middle("history-search"), middle("history-filter"), 6f)
        compose.onNodeWithTag("history-folder:archived").performScrollTo()
        assertEquals(middle("history-folder:all"), middle("history-folder:archived"), 1f)
        compose.onNodeWithTag("history-folder:archived").performClick().assertIsSelected()
        compose.onAllNodesWithTag("history-filter-chip:archived").assertCountEquals(0)
    }

    @Test fun aFailedSearchKeepsWhatStillMatchesAndRetryAsksAgain() {
        val works = java.util.concurrent.atomic.AtomicBoolean(true)
        withFixture(prepare = { _, fixture -> fixture.messageSearch = { _, _ -> if (works.get()) 200 to json("results" to JSONArray().put(hit(10, "Compare the two >>>plans<<< for the trip"))) else 500 to json("detail" to "down") } }) { vm, _ ->
            type(vm, "plans")
            await { shown("search-message:10") }
            compose.runOnIdle { works.set(false) }
            // Two words that stand apart in the message still hold it.
            compose.onNodeWithTag("history-search").performTextReplacement("trip plans")
            assertTrue("The hit went with the letter", shown("search-message:10"))
            await { shown("search-retry") }
            assertTrue(shown("search-message:10") && !shown("history-no-matches"))
            works.set(true)
            menu("search-retry")
            compose.onNodeWithTag("search-retry").performClick()
            await { !shown("search-retry") && shown("search-message:10") }
        }
    }

    @Test fun theChatsPlaceholderStaysWhileAFingerIsOnTheList() = withFixture(prepare = { _, fixture -> fixture.messageSearch = answer(hit(10, "The >>>walrus<<<")) }) { vm, fixture ->
        fixture.holdNextSearchList.set(true)
        try {
            type(vm, "walrus")
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            await { shown("history-searching") && shown("search-message:10") }
            compose.onNodeWithTag("search-message:10").performTouchInput { down(center) }
            fixture.releaseSessionList.countDown()
            await { !vm.ui.value.historyLoading }
            assertTrue("The rows below moved under the finger", shown("history-searching"))
            compose.onNodeWithTag("search-message:10").performTouchInput { cancel() }
            await { !shown("history-searching") }
        } finally { fixture.releaseSessionList.countDown() }
    }

    @Test fun anOlderPluginAndNoConnectionSaySoInOneLine() = withFixture { vm, _ ->
        type(vm, "travel")
        await { shown("search-note") }
        compose.onNodeWithTag("search-note").assertTextEquals("Update Beacon on Hermes to search messages")
        compose.onNodeWithTag("history-row:chat-a").assertExists()
        // A read that ends meanwhile says "connected" again.
        await { vm.ui.value.let { if (it.connected) flow<AppState>(vm, "_ui").value = it.copy(connected = false) }
            compose.onAllNodesWithText("You're offline").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun aHitThatComesInUnderAFingerWaitsUntilItLifts() {
        val hold = java.util.concurrent.CountDownLatch(1)
        withFixture(prepare = { _, fixture -> fixture.messageSearch = { _, _ -> hold.await(15, java.util.concurrent.TimeUnit.SECONDS); 200 to json("results" to JSONArray().put(hit(10, "Travel >>>plans<<<"))) } }) { vm, _ ->
            type(vm, "travel")
            await { shown("search-messages-loading") && shown("history-row:chat-a") }
            compose.onNodeWithTag("history-row:chat-a").performTouchInput { down(center) }
            hold.countDown()
            compose.mainClock.advanceTimeBy(300)
            Thread.sleep(1_000)
            compose.waitForIdle()
            assertTrue("A result came in under the finger", shown("search-messages-loading") && !shown("search-message:10"))
            compose.onNodeWithTag("history-row:chat-a").performTouchInput { cancel() }
            await { shown("search-message:10") }
        }
    }

    private val at = "${'@'}session:"
    /** A turn that searched the earlier chats, as Hermes saves it, in the chat on screen. */
    private fun searchedTurn(vm: BeaconViewModel, fixture: NativeExperienceFixture, reply: String) {
        fixture.sessions.getValue("chat-a").put("messages", JSONArray()
            .put(json("role" to "user", "text" to "Where did we list the books?", "row_id" to 30, "id" to 30))
            .put(json("role" to "tool", "tool_name" to "session_search", "tool_call_id" to "s1", "row_id" to 31, "id" to 31,
                "content" to json("results" to JSONArray().put(json("session_id" to "chat-b", "link" to "${at}default/chat-b", "match_message_id" to 20))).toString()))
            .put(json("role" to "assistant", "text" to reply, "row_id" to 32, "id" to 32)))
        val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id") }
        flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
            messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
    }

    /** Red before row 148: the reply showed "${'@'}session:default/chat-b". */
    @Test fun aChatNamedInAReplyIsALinkWithItsTitleAndOpensAtTheFoundMessage() = withFixture(prepare = { vm, fixture ->
        searchedTurn(vm, fixture, "It is in ${at}default/chat-b, not in ${at}default/gone-chat.") }) { vm, _ ->
        await { said("It is in Reading list, not in Earlier chat.").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(at, substring = true).assertCountEquals(0)
        said("It is in Reading list").onFirst().performFirstLinkClick { true }
        await { vm.chat.value.sessionId == "chat-b" && vm.alertFocus.value == null }
        assertTrue(!shown("earlier-messages"))
    }

    /** Chat [id] with [count] messages, rows [first] onwards, an answer after each question. */
    private fun longChat(fixture: NativeExperienceFixture, id: String, first: Int, count: Int = 40) {
        fixture.sessions.getValue(id).put("messages", JSONArray((0 until count).map {
            json("role" to if (it % 2 == 0) "user" else "assistant", "text" to "Synthetic line ${first + it}\nwith a second line", "row_id" to first + it, "id" to first + it, "timestamp" to 1_780_000_000.0 + it)
        }))
        // Hermes' row ids only grow: a row it saves after these stands after them. Saved below them, his own send is filed as an old row above the chat,
        // and the words he sent are drawn where he is not (ownSendRowIndex; BeaconViewModel.accepted places a row by its id).
        fixture.saveRowsAfterTheChat(first + count - 1)
    }
    private fun show(vm: BeaconViewModel, fixture: NativeExperienceFixture, id: String) {
        val snapshot = fixture.snapshot(id).apply { remove("runtime_session_id") }
        flow<ChatState>(vm, "_chat").value = ChatState(sessionId = id, title = "Travel planning", raw = snapshot,
            messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, id) })
    }
    private fun top() = dev.hermes.android.ui.TranscriptScrollProbe.state?.firstVisibleItemIndex
    /** The chat stands at row [index] and still does a second later, when every place that was saved has had its turn. */
    private fun standsAt(vm: BeaconViewModel, index: Int) {
        await { vm.alertFocus.value == null && top() == index }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals("the chat was pulled away", index, top())
    }

    /** Red before the repair: the saved place, or the end of the chat, won. */
    @Test fun aHitIsThePlaceTheChatStandsAtWithASavedPlaceASecondHitAndANewMessage() = withFixture(prepare = { vm, fixture ->
        longChat(fixture, "chat-a", 100); show(vm, fixture, "chat-a") }) { vm, _ ->
        compose.runOnIdle { vm.anchor(30, 0, "130") }
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 105) }
        standsAt(vm, 5)
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 112) }
        standsAt(vm, 12)
        compose.runOnIdle { val chat = flow<ChatState>(vm, "_chat"); chat.value = chat.value.copy(messages = chat.value.messages + Message("999", "assistant", "A new line", sessionId = "chat-a")) }
        standsAt(vm, 12)
        assertTrue(!shown("earlier-messages"))
    }

    /** Chat-a has forty messages, the last ones unread since [SEEN]; chat-b is on screen. */
    private fun unreadChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, saved: IntRange = 32..39) {
        longChat(fixture, "chat-a", 100); longChat(fixture, "chat-b", 300); show(vm, fixture, "chat-b")
        field(vm, "sourceScope", fixture.scope.session("chat-b"))
        // The list is read again meanwhile, so Hermes says the same time as the row here.
        fixture.sessions.getValue("chat-a").getJSONObject("info").put("last_active", 1_780_000_039.0)
        val scope = fixture.scope.session("chat-a")
        // The phone holds only the [saved] rows, the newest as after the list's own look: the message he taps comes with Hermes' read.
        val newest = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("profile", scope.profile); val all = getJSONArray("messages"); put("messages", JSONArray(saved.map(all::getJSONObject))) }
        runBlocking { app.cache.writeSession(scope, encodeProjection(newest)) }
        flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(json("session_id" to "chat-a", "profile" to scope.profile, "title" to "Travel planning",
            "message_count" to 40, "started_at" to 1_780_000_000.0, "last_active" to 1_780_000_039.0)))
        val stored = dev.hermes.android.ui.ChatGlances(account = scope.copy(profile = "", session = "").key, base = mapOf(scope.profile to SEEN - 60_000L),
            rows = mapOf("${scope.profile}:chat-a" to dev.hermes.android.ui.ChatGlance(seen = SEEN, preview = "Older line", role = "assistant", at = SEEN)))
        runBlocking { app.cache.write(scope.copy(session = ""), "chat-glances", stored.encodeFor(scope.profile), protected = true) }
        vm.loadGlances()
    }
    private fun seen(vm: BeaconViewModel, fixture: NativeExperienceFixture) = vm.glances.value.rows["${fixture.scope.profile}:chat-a"]?.seen

    @Test fun aHitGoesBeforeTheUnreadMarkWhichStaysUnread() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 103) }
        standsAt(vm, 3)
        assertEquals("the unread messages were not seen", SEEN, seen(vm, fixture))
    }

    /** Red before the repair: the read failed, he never came to the message, and the chat counted as read. */
    @Test fun aChatThatDidNotComeToItsMessageStaysUnreadAndComesToItAfterRefresh() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        fixture.failSessionDetailWith = "chat-a" to java.io.IOException("synthetic")
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 103) }
        await { vm.chat.value.status.startsWith("Saved copy") }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals(SEEN, seen(vm, fixture))
        fixture.failSessionDetailWith = null
        compose.runOnIdle { vm.refreshOpenPage() }
        standsAt(vm, 3)
    }

    /** Red before the repair: the sheet with the old message opened over the chat as his own message went out. */
    @Test fun aSendAfterAFailedReadEndsTheWishForTheFoundMessage() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        openMessageWithAFailedRead(vm, fixture, 5_000)
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Book the train")); vm.send() }
        await { vm.alertFocus.value == null }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertTrue("The sheet opened over his message", !shown("earlier-messages"))
    }

    /** Red before the repair: the next good read pulled the chat to the old message. */
    @Test fun aScrollAfterAFailedReadEndsTheWishForTheFoundMessage() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        openMessageWithAFailedRead(vm, fixture, 103)
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp() }
        compose.waitForIdle()
        fixture.failSessionDetailWith = null
        compose.runOnIdle { vm.refreshOpenPage() }
        await { vm.chat.value.messages.size == 40 }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertTrue("The chat was pulled to the old message, row ${top()}", top()!! > 21)
        assertEquals(null, vm.alertFocus.value)
    }

    /** Red before the repair: without a connection the chat never says "Sending", so the wish stayed. */
    @Test fun aSendWithoutAConnectionEndsTheWishForTheFoundMessage() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        openMessageWithAFailedRead(vm, fixture, 5_000)
        compose.runOnIdle { field(vm, "client", null); vm.composer(androidx.compose.ui.text.input.TextFieldValue("Book the train")); vm.send() }
        try { await { vm.alertFocus.value == null } } finally { compose.runOnIdle { field(vm, "client", fixture.client) } }
    }

    /** Red before the repair: the missed messages came with the turn he sent, and the chat jumped up to them. */
    @Test fun hisOwnMessageIsNotLeftForTheMarkOfTheMissedOnes() = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20) }) { vm, fixture ->
        openWithAFailedRead(vm, fixture)
        sendAndGetTheAnswer(vm, fixture)
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertTrue("The chat left his message, row ${top()}", top()!! > 21)
        theLineStandsOverTheMissedOnes()
    }

    /** Red before the repair: the missed ones came below his waiting words and were taken for what follows them. */
    @Test fun aReadBeforeHermesHasTakenHisMessageKeepsTheLine() = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20) }) { vm, fixture ->
        openWithAFailedRead(vm, fixture)
        fixture.holdPromptAcknowledgement = true
        try {
            compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Book the train")); vm.send() }
            await { fixture.hasHeldAcknowledgement() }
            fixture.failSessionDetailWith = null
            compose.runOnIdle { vm.refreshOpenPage() }
            await { vm.chat.value.messages.size >= 40 }
            Thread.sleep(1_000)
            compose.waitForIdle()
        } finally { fixture.releasePromptAcknowledgement() }
        theLineStandsOverTheMissedOnes()
    }

    /** Red before the repair: nothing was missed and he read the answer, but the chat stayed unread until he opened it again. */
    @Test fun aChatHeHasAnsweredIsReadWhenNothingWasMissed() = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20); longChat(fixture, "chat-a", 100, 21) }) { vm, fixture ->
        openWithAFailedRead(vm, fixture)
        assertEquals(SEEN, seen(vm, fixture))
        sendAndGetTheAnswer(vm, fixture)
        await { seen(vm, fixture)!! > SEEN }
        assertTrue("nothing was missed", !shown("unread-divider"))
    }

    /** Red before the repair: Hermes' read held his words before its yes, and the line stood over them. */
    @Test fun hisSavedWordsAreNotMissedBeforeHermesSaysYes() = withFixture(prepare = { vm, fixture ->
        fixture.canonicalAuthority = true // only this Hermes writes the send's id on its row
        unreadChat(vm, fixture, 5..20); longChat(fixture, "chat-a", 100, 21) }) { vm, fixture ->
        openWithAFailedRead(vm, fixture)
        fixture.holdPromptAcknowledgement = true
        try {
            compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Book the train")); vm.send() }
            await { fixture.hasHeldAcknowledgement() }
            fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "user", "text" to "Book the train", "row_id" to 900, "id" to 900, "timestamp" to 1_780_000_090.0,
                "display_metadata" to json("submission_id" to fixture.lastSubmissionForTest())))
            fixture.failSessionDetailWith = null
            compose.runOnIdle { vm.refreshOpenPage() }
            await { vm.chat.value.messages.any { it.id == "900" } }
            Thread.sleep(1_000)
            compose.waitForIdle()
            assertTrue("his own words are marked as missed: ${ownSendForTest(vm)}", !shown("unread-divider"))
        } finally { fixture.releasePromptAcknowledgement() }
    }

    /**
     * F2 part 2 (25 Dec): a phone in use — the base its first full list stored, so a row newer than it reads unread, as on any phone that has used the
     * list before. No glance names the chat the case opens.
     */
    private fun usedPhone(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val scope = fixture.scope.session("chat-a")
        val stored = dev.hermes.android.ui.ChatGlances(account = scope.copy(profile = "", session = "").key, base = mapOf(scope.profile to SEEN - 60_000L))
        runBlocking { app.cache.write(scope.copy(session = ""), "chat-glances", stored.encodeFor(scope.profile), protected = true) }
        vm.loadGlances()
    }

    /**
     * The page of a new chat whose create Hermes holds, with his first words sent from it: the id arrives after the tap, so the page's send-before-read
     * flag starts again on the chat it brought (ChatScreen.kt:2445). Hermes writes his row from the admission's own event while its yes is still held.
     * Returns that chat, its yes still to come.
     */
    private fun aFirstSendOnANewChatPage(vm: BeaconViewModel, fixture: NativeExperienceFixture): String {
        fixture.holdCreateAcknowledgement = true
        compose.runOnIdle { vm.newChat() }
        await { fixture.hasHeldAcknowledgement() && vm.chat.value.sessionId.isBlank() }
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Book the train")); vm.send() }
        await { vm.chat.value.uncertain.isNotBlank() }
        // The release clears every hold, so the yes is held again before the phone can take the create's answer.
        compose.runOnIdle { fixture.releaseCreateAcknowledgement(); fixture.holdPromptAcknowledgement = true }
        await { vm.chat.value.sessionId.isNotBlank() && fixture.hasHeldAcknowledgement() }
        val id = vm.chat.value.sessionId
        fixture.sessions.getValue(id).getJSONArray("messages").put(json("role" to "user", "text" to "Book the train", "row_id" to 700, "id" to 700,
            "timestamp" to 1_780_000_040.0, "display_metadata" to json("submission_id" to fixture.lastSubmissionForTest())))
        // A message moves the chat's time: the list reads it newer than the base, whatever the count on its row says.
        fixture.sessions.getValue(id).getJSONObject("info").put("started_at", 1_780_000_000.0).put("last_active", 1_780_000_040.0)
        compose.runOnIdle { vm.refreshOpenPage() }
        await { vm.chat.value.messages.any { it.id == "700" } }
        return id
    }

    /**
     * F2 part 2 (25 Dec): red on the app without the flag's carry-over (caf5cea07), where a fresh page's base left the row unread and nothing named the
     * send: "New messages" stood over his own first words until Hermes' yes, on a phone that had used the list before.
     */
    @Test fun hisOwnFirstWordsOfANewChatAreNotMissedWhenHermesSaysYes() = withFixture(prepare = { vm, fixture ->
        fixture.canonicalAuthority = true // only this Hermes writes the send's id on its row
        usedPhone(vm, fixture) }) { vm, fixture ->
        val id = aFirstSendOnANewChatPage(vm, fixture)
        try {
            compose.runOnIdle { fixture.releasePromptAcknowledgement() }
            await { vm.ui.value.sessions.any { dev.hermes.android.ui.rowIsChat(it, id) } }
            Thread.sleep(1_000)
            compose.waitForIdle()
            assertTrue("New messages stands over his own first words: ${ownSendForTest(vm, "700")}",
                !shown("unread-divider") && said("Book the train").fetchSemanticsNodes().isNotEmpty())
        } finally { fixture.releasePromptAcknowledgement() }
    }

    /** ... and the same when a list read for another reason lands between Hermes writing his row and its yes. */
    @Test fun hisOwnFirstWordsOfANewChatAreNotMissedWhenTheListIsReadBeforeItsYes() = withFixture(prepare = { vm, fixture ->
        fixture.canonicalAuthority = true
        usedPhone(vm, fixture) }) { vm, fixture ->
        val id = aFirstSendOnANewChatPage(vm, fixture)
        try {
            compose.runOnIdle { vm.refreshSessions() } // the list's own tick, or his return to the app
            await { vm.ui.value.sessions.any { dev.hermes.android.ui.rowIsChat(it, id) } }
            Thread.sleep(1_000)
            compose.waitForIdle()
            assertTrue("New messages stands over his own first words: ${ownSendForTest(vm, "700")}",
                !shown("unread-divider") && said("Book the train").fetchSemanticsNodes().isNotEmpty())
        } finally { fixture.releasePromptAcknowledgement() }
    }

    /**
     * F3 (25 Dec): a send from up in a long chat he scrolled back by hand brings his own words on screen by itself, and the chat follows its end again.
     * Before the repair nothing moved: his hand had turned following off, so his row landed below the viewport he had left and only a tap on the
     * button the chat shows there could find it (caf5cea07 turned `follow` off at the scroll's stop and on only in the Latest button and the queue menu).
     */
    @Test fun aSendFromALongChatHeScrolledUpShowsHisOwnRowAndKeepsFollowing() = aSendFromUpInALongChat { vm, _ ->
        vm.composer(androidx.compose.ui.text.input.TextFieldValue("Book the train")); vm.send()
    }

    /**
     * ... also in a chat whose messages came after its page (25 Dec, live on Hermes 1.1.0): the page follows its end by a value made anew when they
     * stand, and Send turned on the one from before.
     */
    @Test fun aSendFromUpInAChatThatOpenedBeforeItsMessagesShowsHisOwnRowAndKeepsFollowing() = aSendFromUpInALongChat(messagesLater = true) { vm, _ ->
        vm.composer(androidx.compose.ui.text.input.TextFieldValue("Book the train")); vm.send()
    }

    /**
     * ... and so does a command that becomes a message (25 Dec, scene C on Hermes 1.1.0). Before the repair only a tap on the box's own Send told the page:
     * a /goal left it where it stood, and in a new chat "New messages" stood over his own first words.
     */
    @Test fun aGoalFromALongChatHeScrolledUpShowsHisOwnRowAndKeepsFollowing() = aSendFromUpInALongChat { vm, fixture ->
        // Hermes 1.1.0: a page of text for a terminal comes with the message, and the goal stands from here on.
        fixture.commandDispatchResult = json("type" to "send", "message" to "Work toward this goal: Book the train", "display" to "/goal Book the train",
            "notice" to "⊙ Goal set (250-turn budget): Book the train\nControls: /goal status · /goal pause · /goal resume · /goal clear")
        fixture.controlSnapshots["chat-a"] = json("goal" to json("title" to "Book the train", "status" to "active"), "revision" to "1")
        vm.composer(androidx.compose.ui.text.input.TextFieldValue("/goal Book the train")); vm.runSlashCommand("goal", "Book the train")
    }

    /** Live on Hermes 1.1.0 (25 Dec): the terminal's page stood over the chat, the bar came only with the reply's end, and the bubble said "/goal" until the chat was read again. */
    @Test fun aGoalIsToldByItsBarFromTheStart() = withFixture(prepare = { _, fixture ->
        fixture.canonicalAuthority = true // only on this Hermes a quiet chat holds a socket of its own
        fixture.persistCanonicalUserRows = true
    }) { vm, fixture ->
        fixture.commandDispatchResult = json("type" to "send", "message" to "Work toward this goal: Book the train", "display" to "/goal Book the train",
            "notice" to "⊙ Goal set (250-turn budget): Book the train")
        fixture.controlSnapshots["chat-a"] = json("goal" to json("title" to "Book the train", "status" to "active"), "revision" to "1")
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        val watch = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
            vm.ui.collect { if (it.notice.isNotBlank()) said += it.notice }
        }
        try {
            // Opening saved history is passive. Give this test the chat's own socket to exercise the goal read on it.
            compose.runOnIdle { vm.foreground(true); vm.selectSession("chat-a") }
            runBlocking(kotlinx.coroutines.Dispatchers.Main) {
                kotlinx.coroutines.withTimeout(20_000) { vm.awaitSelection() }
                assertTrue("The selected chat is ready", vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady)
                fixture.client.nativeSession("chat-a", lazy = true, omitMessages = true)
            }
            compose.runOnIdle {
                vm.composer(androidx.compose.ui.text.input.TextFieldValue("/goal Book the train")); vm.runSlashCommand("goal", "Book the train")
            }
            await { said("Book the train").fetchSemanticsNodes().isNotEmpty() && vm.chat.value.plan.goal?.optString("status") == "active" }
            // Hermes says nothing on its stream here: the bar stands while the reply runs.
            assertTrue("the reply still runs", vm.chat.value.streamId.isNotBlank() || vm.chat.value.uncertain.isNotBlank())
            await { compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher("sent as goal") { node ->
                node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("sent-as-goal:") == true }, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            assertEquals("the command stands in no bubble", 0, compose.onAllNodes(hasText("/goal Book", substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).fetchSemanticsNodes().size)
            assertEquals("no page of Hermes' own text", emptyList<String>(), said.toList())
        } finally { watch.cancel() }
    }

    private fun aSendFromUpInALongChat(messagesLater: Boolean = false, send: (BeaconViewModel, NativeExperienceFixture) -> Unit) = withFixture(prepare = { vm, fixture ->
        longChat(fixture, "chat-a", 100, 100)
        if (messagesLater) flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", reading = true) else show(vm, fixture, "chat-a")
    }) { vm, fixture ->
        if (messagesLater) { compose.runOnIdle { show(vm, fixture, "chat-a") }; await { said("Synthetic line 199").fetchSemanticsNodes().isNotEmpty() } }
        val transcript = compose.onNodeWithTag("conversation-transcript")
        // By hand, up and away from the end: nothing follows while he reads back, and the chat offers the way down instead.
        repeat(8) { transcript.performTouchInput { swipe(percentOffset(.5f, .25f), percentOffset(.5f, .85f), durationMillis = 300) }; compose.waitForIdle() }
        assertTrue("he is up in the chat, away from its end and offered the way back to it: top=${top()}, canScrollForward=${transcriptList().canScrollForward}, latest=${shown("scroll-to-latest")}",
            !atItsEnd() && transcriptList().canScrollForward && shown("scroll-to-latest"))
        compose.runOnIdle { send(vm, fixture) }
        // Hermes' row ids only grow, so his own row is the chat's newest. Filed above his history, the shape is this Hermes' fault, not his phone's:
        // said here in a second, instead of a page that goes down to its end and draws rows that are not his words.
        await { vm.chat.value.messages.any { it.role == "user" && it.text.contains("Book the train") } }
        compose.runOnIdle {
            val hisRow = vm.chat.value.messages.indexOfLast { it.role == "user" && it.text.contains("Book the train") }
            assertEquals("his own row stands at the chat's end, as Hermes saves it: row $hisRow of ${vm.chat.value.messages.size}",
                vm.chat.value.messages.lastIndex, hisRow)
        }
        await { said("Book the train").fetchSemanticsNodes().isNotEmpty() }
        val onScreen = { runCatching { said("Book the train").onFirst().isDisplayed() }.getOrDefault(false) }
        val came = runCatching { compose.waitUntil(10_000) { onScreen() } }.isSuccess
        val follows = runCatching { compose.waitUntil(10_000) { !transcriptList().canScrollForward && !shown("scroll-to-latest") } }.isSuccess
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertTrue("his own words stand on screen after Send, row ${top()} of ${vm.chat.value.messages.size}", came && onScreen())
        assertTrue("and the chat follows its end again: canScrollForward=${transcriptList().canScrollForward}, latest=${shown("scroll-to-latest")}",
            follows && !transcriptList().canScrollForward && !shown("scroll-to-latest"))
    }

    /**
     * Live on Hermes 1.1.0 (25 Dec): a card answered with the keyboard up left the page a little short of its end. The keyboard went, all of the chat stood
     * on the screen, and still the way down was offered and the next result stayed below.
     */
    @Test fun aChatThatStandsWholeToItsEndAgainFollowsWhatComes() = withFixture(prepare = { vm, fixture -> longChat(fixture, "chat-a", 100, 100); show(vm, fixture, "chat-a") }) { vm, _ ->
        // The message box as tall as with the keyboard's help it would be: it takes its lines from the chat above.
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("one\ntwo\nthree\nfour\nfive")) }
        await { atItsEnd() && !transcriptList().canScrollForward }
        val slop = with(compose.density) { androidx.compose.ui.unit.Dp(60f).toPx() }
        compose.onNodeWithTag("conversation-transcript").performTouchInput { down(center); repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(0f, slop / 6), 30) }; advanceEventTime(500); up() }
        await { shown("scroll-to-latest") }
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("")) }
        val lastRowWhole = { compose.runOnIdle { transcriptList().layoutInfo.let { page -> page.visibleItemsInfo.lastOrNull()?.let { it.index == page.totalItemsCount - 1 && it.offset + it.size <= page.viewportEndOffset } == true } } }
        await { lastRowWhole() }
        await { !shown("scroll-to-latest") }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.let { it.copy(messages = it.messages + dev.hermes.android.Message("300", "assistant", (1..6).joinToString("\n") { line -> "Teatime, line $line" }, sessionId = "chat-a")) } }
        await { said("Teatime, line 6").fetchSemanticsNodes().isNotEmpty() && !transcriptList().canScrollForward }
        assertTrue("the new row's end is on the screen", said("Teatime, line 6").onFirst().isDisplayed())
    }

    /**
     * Live on Hermes 1.1.0 (25 Dec): a card taller than the page held the reply's first line, the answer left all of a short chat on the screen, and the
     * chat still did not follow: he came back to its top, with the keyboard up and the result below.
     */
    @Test fun aShortChatFollowsItsEndAgainOnceItsCardIsAnswered() = withFixture(prepare = { vm, fixture -> longChat(fixture, "chat-a", 2, 2); show(vm, fixture, "chat-a") }) { vm, _ ->
        fun tall(name: String) = (1..60).joinToString("\n") { "$name, line $it" }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "run-1", liveText = "I proposed one job. Confirm the card to save it.",
            approval = json("approval_id" to "tall", "kind" to "approval", "description" to tall("Synthetic job"), "command" to "<synthetic write>", "choices" to org.json.JSONArray(listOf("once", "deny")))) }
        await { shown("scroll-to-latest") }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.let { it.copy(streamId = "", liveText = "", approval = null,
            messages = it.messages + dev.hermes.android.Message("300", "assistant", "I proposed one job. Confirm the card to save it.", sessionId = "chat-a")) } }
        await { !shown("scroll-to-latest") && !transcriptList().canScrollForward && !transcriptList().canScrollBackward }
        Thread.sleep(1_000)
        compose.waitForIdle()
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.let { it.copy(messages = it.messages + dev.hermes.android.Message("301", "assistant", tall("The result"), sessionId = "chat-a")) } }
        await { atItsEnd() }
        await { !transcriptList().canScrollForward }
        assertTrue("nothing is left to go down to", !shown("scroll-to-latest"))
    }

    /** The transcript's own list, as the phone drew it. */
    private fun transcriptList() = requireNotNull(dev.hermes.android.ui.TranscriptScrollProbe.state)
    /** The chat's newest row is among the ones he can see. */
    private fun atItsEnd() = transcriptList().layoutInfo.visibleItemsInfo.any { it.index == transcriptList().layoutInfo.totalItemsCount - 1 }

    /** Which value decided the case, for the next run: his send blank means Beacon lost its own id; his send named and his row not carrying it means
     *  the row's id is the wrong one; the row carrying his send and the line still standing means the cut it took (sentBeforeRead, its time, his seen). */
    private fun ownSendForTest(vm: BeaconViewModel, rowId: String = "900"): String {
        val row = vm.chat.value.messages.firstOrNull { it.id == rowId }
        return "his send '${dev.hermes.android.ui.ownSendSubmissionId(vm.chat.value)}', his row carries ${row?.submissions} at ${row?.recordedAt}"
    }

    private fun sendAndGetTheAnswer(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.persistTerminalMessages = true
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Book the train")); vm.send() }
        await { vm.chat.value.streamId.isNotBlank() && fixture.activeRuntimeForTest() != null }
        // Hermes gives each message its time; the fixture's own answer has none, and without one nothing counts as seen.
        fixture.persistTerminalMessages = false
        fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "assistant", "text" to "Booked.", "row_id" to 900, "id" to 900, "timestamp" to 1_780_000_100.0))
        fixture.failSessionDetailWith = null
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Booked.", "status" to "completed"))
        await { vm.chat.value.run { streamId.isBlank() && messages.size > 21 && messages.any { it.text == "Booked." } } }
    }

    private fun theLineStandsOverTheMissedOnes() {
        // By hand, slowly: a chat that follows its end takes every other scroll back there. Until the row itself stands there: the list prepares the next one, with its line, out of sight.
        fun list() = dev.hermes.android.ui.TranscriptScrollProbe.state!!.layoutInfo
        repeat(20) { if (list().visibleItemsInfo.none { it.key == "121" && it.offset >= 0 }) { compose.onNodeWithTag("conversation-transcript").performTouchInput { swipe(percentOffset(.5f, .3f), percentOffset(.5f, .7f), durationMillis = 600) }; compose.waitForIdle() } }
        val line = compose.onNodeWithTag("unread-divider").fetchSemanticsNode().boundsInRoot
        val top = line.top - compose.onNodeWithTag("conversation-transcript").fetchSemanticsNode().boundsInRoot.top + list().viewportStartOffset
        val over = list().visibleItemsInfo.firstOrNull { top >= it.offset && top < it.offset + it.size }?.key
        assertEquals("the line does not stand over the first missed message", "121", over)
    }

    /** Red before the repair: the good read on his return was not counted, so neither a sheet nor a word came. */
    @Test fun aMessageStillWantedAfterAFailedReadOpensOnTheReturnToBeacon() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        openMessageWithAFailedRead(vm, fixture, 5_000)
        fixture.failSessionDetailWith = null
        compose.runOnIdle { vm.foreground(false); vm.foreground(true) }
        await { shown("earlier-messages") }
        assertEquals(null, vm.alertFocus.value)
    }

    private fun openMessageWithAFailedRead(vm: BeaconViewModel, fixture: NativeExperienceFixture, message: Long) {
        fixture.failSessionDetailWith = "chat-a" to java.io.IOException("synthetic")
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", message) }
        await { vm.chat.value.status.startsWith("Saved copy") }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertTrue("The found message is no longer wanted", vm.alertFocus.value != null)
    }

    /** Red before the repair: the mark lies above the message, so he never comes past it. */
    @Test fun aChatOpenedBelowItsUnreadMarkAndReadToTheEndCountsAsRead() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 124) }
        standsAt(vm, 24)
        assertEquals("its end was not seen", SEEN, seen(vm, fixture))
        // Straight to the last row: a scroll that looks for it would start above the mark.
        compose.onNodeWithTag("conversation-transcript").performScrollToIndex(39)
        await { seen(vm, fixture) != SEEN }
    }

    @Test fun anUnreadChatOpenedFromTheListStandsAtItsFirstNewMessageAndCountsAsRead() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        compose.runOnIdle { vm.openConversation(json("session_id" to "chat-a", "profile" to "default", "title" to "Travel planning")) }
        await { shown("unread-divider") && seen(vm, fixture) != SEEN }
        compose.onNodeWithTag("unread-divider").assertIsDisplayed()
    }

    /** Red before the repair: the saved copy has nothing new, so the chat counted as read, and the "New messages" line never came. */
    @Test fun anUnreadChatWhoseNewMessagesAreNotOnThePhoneStaysUnreadUntilTheyCome() = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20) }) { vm, fixture ->
        fixture.failSessionDetailWith = "chat-a" to java.io.IOException("synthetic")
        compose.runOnIdle { vm.openConversation(json("session_id" to "chat-a", "profile" to "default", "title" to "Travel planning")) }
        await { vm.chat.value.status.startsWith("Saved copy") }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals("nothing new was on screen", SEEN, seen(vm, fixture))
        fixture.failSessionDetailWith = null
        compose.runOnIdle { vm.refreshOpenPage() }
        await { shown("unread-divider") && seen(vm, fixture) != SEEN }
    }

    /** Chat-a as a profile switch or a cold start draws it: from the phone's copy, before Hermes was asked for it. Red before the repair: it counted as read at once. */
    @Test fun aChatHermesWasNotAskedForYetStaysUnread() = copyBeforeItsRead { _, _ -> }
    @Test fun anotherChatsFinishedReadDoesNotMakeAChatRead() = copyBeforeItsRead { vm, _ ->
        compose.runOnIdle { vm.openConversation(json("session_id" to "chat-b", "profile" to "default", "title" to "Reading list")) }
        await { vm.chat.value.run { sessionId == "chat-b" && raw.has("_history_metadata_stamp") } }
    }
    private fun copyBeforeItsRead(before: (BeaconViewModel, NativeExperienceFixture) -> Unit) = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20) }) { vm, fixture ->
        before(vm, fixture)
        compose.runOnIdle {
            val copy = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); val all = getJSONArray("messages"); put("messages", JSONArray((5..20).map(all::getJSONObject))) }
            field(vm, "sourceScope", fixture.scope.session("chat-a"))
            flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = copy,
                messages = copy.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
        }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals("nothing new was on screen", SEEN, seen(vm, fixture))
        compose.runOnIdle { vm.refreshOpenPage() }
        await { shown("unread-divider") && seen(vm, fixture) != SEEN }
    }

    /** Red before the repair: the read ended while the list still glided, and the chat was sent to the mark. Behind the message box, the mark counted as seen. */
    @Test fun newMessagesDoNotStopAScrollThatRunsOut() = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20) }) { vm, fixture ->
        openWithAFailedRead(vm, fixture)
        fixture.failSessionDetailWith = null
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipe(center, center + androidx.compose.ui.geometry.Offset(0f, 150f), durationMillis = 100) }
            compose.mainClock.advanceTimeBy(48)
            assertTrue("the list does not glide", dev.hermes.android.ui.TranscriptScrollProbe.state!!.isScrollInProgress)
            compose.runOnUiThread { vm.refreshOpenPage() }
            val until = android.os.SystemClock.elapsedRealtime() + 15_000
            while (compose.runOnUiThread { vm.chat.value.messages.size } != 40 && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(20)
            // Frame by frame, with time for the reads beside them: the chat used to go to the mark within these.
            repeat(12) { compose.mainClock.advanceTimeByFrame(); Thread.sleep(20) }
            assertTrue("his scroll was cut short, row ${top()}", dev.hermes.android.ui.TranscriptScrollProbe.state!!.run { isScrollInProgress && layoutInfo.totalItemsCount >= 40 })
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitForIdle()
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals(40, vm.chat.value.messages.size)
        assertTrue("he was pulled to the mark, row ${top()}", top()!! < 21)
        assertEquals("the new messages were not on screen", SEEN, seen(vm, fixture))
    }

    /** Red before the repair: up and down again before the new messages came, and they all counted as read without their line. */
    @Test fun backAtTheEndHeIsBroughtToTheNewMessagesWhenTheyCome() = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20) }) { vm, fixture ->
        openWithAFailedRead(vm, fixture)
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown() }
        await { vm.chat.value.anchorId.isNotBlank() }
        repeat(3) { compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp() } }
        await { vm.chat.value.anchorId.isBlank() }
        compose.waitForIdle()
        fixture.failSessionDetailWith = null
        compose.runOnIdle { vm.refreshOpenPage() }
        await { shown("unread-divider") }
        compose.onNodeWithTag("unread-divider").assertIsDisplayed()
    }

    /** Red before the repair: the arrow is no touch, so the new messages all counted as read without their line. */
    @Test fun latestBeforeTheNewMessagesComeBringsHimToThem() = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20) }) { vm, fixture ->
        openWithAFailedRead(vm, fixture)
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown() }
        await { vm.chat.value.anchorId.isNotBlank() && shown("scroll-to-latest") }
        compose.onNodeWithTag("scroll-to-latest").performClick()
        await { vm.chat.value.anchorId.isBlank() }
        compose.waitForIdle()
        fixture.failSessionDetailWith = null
        compose.runOnIdle { vm.refreshOpenPage() }
        await { shown("unread-divider") }
        compose.onNodeWithTag("unread-divider").assertIsDisplayed()
    }

    private fun openWithAFailedRead(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.failSessionDetailWith = "chat-a" to java.io.IOException("synthetic")
        compose.runOnIdle { vm.openConversation(json("session_id" to "chat-a", "profile" to "default", "title" to "Travel planning")) }
        await { vm.chat.value.status.startsWith("Saved copy") }
        Thread.sleep(1_000)
        compose.waitForIdle()
    }

    /** Red before the repair: the list knew of the reply first, and the open chat counted it as read before it was on the phone. */
    @Test fun aReplyTheListKnowsOfFirstIsReadOnceTheChatHasIt() = withFixture(prepare = ::unreadChat) { vm, fixture ->
        compose.runOnIdle { vm.openConversation(json("session_id" to "chat-a", "profile" to "default", "title" to "Travel planning")) }
        await { shown("unread-divider") && seen(vm, fixture) == 1_780_000_039_000L }
        val moved = 1_780_000_100_000L
        fixture.failSessionDetailWith = "chat-a" to java.io.IOException("synthetic")
        fixture.sessions.getValue("chat-a").run {
            getJSONArray("messages").put(json("role" to "assistant", "text" to "A late reply", "row_id" to 140, "id" to 140, "timestamp" to 1_780_000_099.0))
            getJSONObject("info").put("last_active", 1_780_000_100.0)
        }
        fun row(count: Int) = compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(json("session_id" to "chat-a", "profile" to "default", "title" to "Travel planning",
            "message_count" to count, "started_at" to 1_780_000_000.0, "last_active" to 1_780_000_100.0))) }
        row(41)
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals("the reply is not on the phone", 1_780_000_039_000L, seen(vm, fixture))
        fixture.failSessionDetailWith = null
        compose.runOnIdle { vm.refreshOpenPage() }
        await { vm.chat.value.messages.size == 41 }
        compose.onNodeWithTag("conversation-transcript").performScrollToIndex(40)
        await { seen(vm, fixture) == moved }
    }

    @Test fun newMessagesThatComeLateDoNotPullHimAwayFromWhereHeReads() = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 5..20) }) { vm, fixture ->
        fixture.failSessionDetailWith = "chat-a" to java.io.IOException("synthetic")
        compose.runOnIdle { vm.openConversation(json("session_id" to "chat-a", "profile" to "default", "title" to "Travel planning")) }
        await { vm.chat.value.status.startsWith("Saved copy") }
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown() }
        await { vm.chat.value.anchorId.isNotBlank() }
        val place = vm.chat.value.anchorId
        fixture.failSessionDetailWith = null
        compose.runOnIdle { vm.refreshOpenPage() }
        await { vm.chat.value.messages.size == 40 }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals("he was pulled away", vm.chat.value.messages.indexOfFirst { it.id == place }, top())
        assertEquals("the new messages were not on screen", SEEN, seen(vm, fixture))
    }

    /** Red before the repair: a tapped alert that never comes keeps the chat at its end, below the mark, and reading there never counted. */
    @Test fun anAlertThatNeverComesLeavesTheUnreadMarkWorking() = readToTheEndBelowTheMark(40)

    /** Red before the repair: Hermes no longer has the first new message, so the chat could not be read in this stay. */
    @Test fun aChatWhoseFirstNewMessageIsGoneCountsAsReadAtItsEnd() = readToTheEndBelowTheMark(39) { fixture ->
        fixture.sessions.getValue("chat-a").getJSONArray("messages").remove(21)
    }

    private fun readToTheEndBelowTheMark(count: Int, change: (NativeExperienceFixture) -> Unit = {}) = withFixture(prepare = { vm, fixture -> unreadChat(vm, fixture, 20..39); change(fixture) }) { vm, fixture ->
        compose.runOnIdle {
            flow<Pair<dev.hermes.android.core.Scope, String>?>(vm, "_alertFocus").value = fixture.scope.session("chat-a") to "alert:gone"
            vm.openConversation(json("session_id" to "chat-a", "profile" to "default", "title" to "Travel planning"))
        }
        await { vm.chat.value.run { sessionId == "chat-a" && messages.size == count } && !compose.onNodeWithTag("conversation-transcript").fetchSemanticsNode().boundsInRoot.isEmpty }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals("the first new message was not on screen", SEEN, seen(vm, fixture))
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp() }
        await { seen(vm, fixture) != SEEN }
        // Ended in the middle of the pull, the case leaves the list stretched: it draws for ever, and the clean-up waits for ever for it to stop.
        compose.waitForIdle()
        assertEquals("alert:gone", vm.alertFocus.value?.second)
    }

    /** Red before the repair: the sheet came over the list, and the first chat jumped to the old message when he came back to it. */
    @Test fun aFoundMessageDoesNotFollowHimOutOfItsChat() = withFixture(prepare = { vm, fixture ->
        longChat(fixture, "chat-a", 100); show(vm, fixture, "chat-a") }) { vm, fixture ->
        fixture.holdEveryHistoryFor = "chat-a"
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 5_000) }
        // He goes back once the chat stands: its opening closes the list a moment after the tap.
        Thread.sleep(1_000)
        compose.waitForIdle()
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.showSessions }
        fixture.holdEveryHistoryFor = null
        fixture.releaseHeldHistory.countDown()
        await { vm.alertFocus.value == null }
        // Beside the chat the list covers nothing, so there the sheet is right.
        if (vm.navigationLayout.value != dev.hermes.android.ui.NavigationLayout.Beside) {
            Thread.sleep(1_000)
            compose.waitForIdle()
            assertTrue("The sheet stands over the list, list open ${vm.ui.value.showSessions}", vm.ui.value.showSessions && !shown("earlier-messages"))
        }
        compose.runOnIdle {
            vm.openMessage("default", "chat-a", "Travel planning", 5_001)
            vm.openConversation(json("session_id" to "chat-b", "profile" to "default", "title" to "Reading list"))
            assertEquals("The message waits for the next time he opens its chat", null, vm.alertFocus.value)
        }
    }

    @Test fun goingBackToThePlainListEndsTheSnippetHitsFindHandoff() = withFixture(prepare = { vm, fixture ->
        longChat(fixture, "chat-a", 100, 100)
        show(vm, fixture, "chat-b")
    }) { vm, fixture ->
        type(vm, "Synthetic line 100")
        await { vm.ui.value.query == "Synthetic line 100" && !vm.ui.value.historyLoading && listed("history-row:chat-a") }
        fixture.holdEveryHistoryFor = "chat-a"
        compose.onNodeWithTag("history-row:chat-a").performClick()
        await { !vm.ui.value.showSessions && vm.chat.value.sessionId == "chat-a" && !vm.chat.value.projectionReady }
        assertTrue("the stock snippet result hands Find to the opening chat", vm.pendingFind.value != null)
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.showSessions }
        fixture.holdEveryHistoryFor = null
        fixture.releaseHeldHistory.countDown()
        await { vm.chat.value.projectionReady }
        Thread.sleep(500)
        compose.waitForIdle()
        compose.onNodeWithTag("history-search-close").performClick()
        await { compose.onAllNodesWithTag("history-row:chat-a").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-row:chat-a").performClick()
        await { !vm.ui.value.showSessions && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        compose.waitForIdle()
        compose.onAllNodesWithTag("find-in-conversation").assertCountEquals(0)
    }

    /** Red before the repair: Hermes had gone on under another id, so the chat never came to the message. */
    @Test fun aHitInTheAssistantsChatLandsWhenHermesWentOnUnderAnotherId() = withFixture(prepare = { vm, fixture ->
        longChat(fixture, "chat-a", 100); show(vm, fixture, "chat-a")
        runBlocking { app.cache.write(fixture.scope, "beacon-session", "chat-a", protected = true) }
    }) { vm, _ ->
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(assistantSessionId = "chat-a",
                sessions = listOf(json("session_id" to "chat-a-newer", "_lineage_root_id" to "chat-a", "profile" to "default", "title" to "Beacon")))
            vm.openMessage("default", "chat-a-newer", "Beacon", 105)
        }
        await { vm.ui.value.tab == "Beacon" && vm.chat.value.sessionId == "chat-a" }
        standsAt(vm, 5)
    }

    /** The sheet is a window of its own: behind Beacon's lock it is not there (BeaconActivity takes the app away the same way), and it is back after it. */
    @Test fun theSheetIsNotOverTheLockAndIsBackAfterIt() {
        val locked = MutableStateFlow(false)
        withFixture(prepare = { vm, fixture -> longChat(fixture, "chat-a", 100); show(vm, fixture, "chat-a") }, content = { vm, _ ->
            val kept = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (!locked.collectAsState().value) kept.SaveableStateProvider("beacon") { BeaconRoot(vm) }
        }) { vm, _ ->
            compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 5_000) }
            await { shown("earlier-messages") }
            locked.value = true
            await { !shown("earlier-messages") }
            locked.value = false
            await { shown("earlier-messages") }
        }
    }

    /** Red before the repair: the sheet came after a second and a half, whatever Hermes was doing. */
    @Test fun aHitWaitsForTheEndOfTheChatsReadAndAFailedReadOpensNoSheet() = withFixture(prepare = { vm, fixture ->
        longChat(fixture, "chat-a", 100); show(vm, fixture, "chat-a") }) { vm, fixture ->
        fixture.holdEveryHistoryFor = "chat-a"
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 5_000) }
        Thread.sleep(3_000)
        compose.waitForIdle()
        assertTrue("The chat is still being read", !shown("earlier-messages") && vm.alertFocus.value != null)
        fixture.holdEveryHistoryFor = null
        fixture.releaseHeldHistory.countDown()
        await { shown("earlier-messages") }
        androidx.test.espresso.Espresso.pressBack()
        await { !shown("earlier-messages") }
        fixture.failSessionDetailWith = "chat-a" to java.io.IOException("synthetic")
        compose.runOnIdle { vm.openMessage("default", "chat-a", "Travel planning", 5_001) }
        await { vm.chat.value.status.startsWith("Saved copy") }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertTrue("A failed read opened the sheet", !shown("earlier-messages"))
    }

    /** Android's regular expressions take the letters of every language for a word, so only the phone can show this. */
    @Test fun aChatNamedRightAfterAChineseOrArabicWordIsALink() = withFixture(prepare = { vm, fixture ->
        searchedTurn(vm, fixture, "看${at}default/chat-b。 في${at}default/chat-b.") }) { vm, _ ->
        await { said("看Reading list。 فيReading list.").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(at, substring = true).assertCountEquals(0)
    }

    /** Hermes tells the title of a private chat; the plugin says that it is one. */
    @Test fun aPrivateChatNamedInAReplyKeepsItsTitleToItself() = withFixture(prepare = { vm, fixture ->
        fixture.addListedChat("chat-p", "Secret plans", 1_780_000_000.0)
        fixture.pluginPrivateChats += "chat-p"
        searchedTurn(vm, fixture, "It is in ${at}default/chat-p and ${at}default/chat-b.") }) { _, _ ->
        await { said("It is in Earlier chat and Reading list.").fetchSemanticsNodes().isNotEmpty() }
        said("Secret plans").assertCountEquals(0)
    }

    /** Only the reply on screen: the list reads the last words of its own chats, private ones too. */
    @Test fun hermesIsNotAskedForThePrivateChatAReplyNames() = withFixture(prepare = { _, fixture ->
        fixture.addListedChat("chat-p", "Secret plans", 1_780_000_000.0)
        fixture.addListedChat("chat-q", "Garden plans", 1_780_000_000.0)
        fixture.pluginPrivateChats += "chat-p"
    }, content = { vm, _ -> dev.hermes.android.ui.Markdown("It is in ${at}default/chat-p and ${at}default/chat-q.", vm) }) { _, fixture ->
        await { compose.onAllNodesWithText("It is in Earlier chat and Garden plans.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("Hermes was asked for a private chat's title", "chat-p" !in fixture.sessionRowReads)
    }

    /** Red before the repair: every word of a reply asked Hermes again for a chat it had no answer for yet. */
    @Test fun aReplyBeingWrittenAsksForAChatOnceAndNotOnceAWord() {
        val words = MutableStateFlow("It is in ${at}default/gone-chat")
        withFixture(content = { vm, _ -> dev.hermes.android.ui.Markdown(words.collectAsState().value, vm) }) { _, fixture ->
            repeat(30) { compose.runOnIdle { words.value += " word$it" }; compose.waitForIdle() }
            await { compose.onAllNodesWithText("It is in Earlier chat", substring = true).fetchSemanticsNodes().isNotEmpty() && "gone-chat" in fixture.sessionRowReads }
            Thread.sleep(500)
            assertEquals(1, fixture.sessionRowReads.count { it == "gone-chat" })
        }
    }

    @Test fun askYourHistoryKeepsItsWordsWhenNoChatOpensAndIsNotOfferedInBotMode() = withFixture { vm, fixture ->
        type(vm, "walrus")
        await { listed("search-ask") }
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(botModeEnabled = true) }
        await { !shown("search-ask") }
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(botModeEnabled = false) }
        await { listed("search-ask") }
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.onNodeWithTag("search-ask").performClick()
        await { vm.composer.value.text.startsWith("walrus") }
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    /** The page and the sheet, as fix-ux-shots/148-search-<name> and 148-sheet-<name>. Screen and text size are the phone's own: the sheet is a window of its own and takes them from there. */
    private fun pictures(name: String, size: String, drawn: Look) {
        val priorSize = shell("wm size").substringAfter("Override size: ", "reset"); val priorDensity = shell("wm density").substringAfter("Override density: ", "reset")
        val priorFont = shell("settings get system font_scale")
        look = drawn
        val words = if (drawn.language == "ar") "رأينا حيوان الفظ قرب الشاطئ، وسجلنا الموعد في الخطة." else "We saw the walrus near the shore and put its time in the plan for the second day."
        val query = if (drawn.language == "ar") "الفظ" else "walrus"
        try {
            shell("wm size $size"); shell("wm density 480"); shell("settings put system font_scale ${drawn.fontScale}")
            Thread.sleep(2_000)
            compose.activityRule.scenario.recreate()
            assertEquals("the screen's width", size.substringBefore('x').toInt() / 3, compose.activity.resources.configuration.screenWidthDp)
            assertEquals("the text size", drawn.fontScale, compose.activity.resources.configuration.fontScale, .01f)
            withFixture(prepare = { vm, fixture ->
                fixture.messageSearch = { message, _ -> if (message.isNotEmpty()) sheetStands.await(10, java.util.concurrent.TimeUnit.SECONDS); 200 to if (message.isEmpty()) json("results" to JSONArray()
                    .put(hit(3, words.replace(query, ">>>$query<<<"))).put(hit(4, words.replace(query, ">>>$query<<<"), "chat-b", "Reading list").put("role", "user").put("text", words)))
                else json("chat_id" to "chat-a", "title" to "Travel planning", "messages" to JSONArray((1..7).map {
                    json("id" to it, "role" to if (it % 2 == 0) "user" else "assistant", "display_kind" to "", "content" to if (it == 3) words else "Travel plan, step $it", "timestamp" to 1_780_000_000.0 + it * 60) })) }
                vm.storeData("native-projects", json("projects" to JSONArray().put(json("id" to "p1", "name" to "$query project", "description" to "Photos and notes"))))
                vm.storeData("crons", json("jobs" to JSONArray((1..4).map { json("id" to "j$it", "name" to "$query $it", "prompt" to "Count", "schedule_display" to "0 8 * * *") })))
            }) { vm, _ ->
                type(vm, query)
                // With large letters or sideways the keyboard leaves room for a row or two; the last one is there when all are.
                await { listed("search-ask") && listed("search-group:projects") && listed("search-message:3") }
                compose.onNodeWithTag("navigation-menu").performScrollToIndex(0)
                fixUxShot("148-search-keyboard-$name")
                androidx.test.espresso.Espresso.closeSoftKeyboard()
                fixUxShot("148-search-$name")
                menu("search-message:3")
                compose.onNodeWithTag("search-message:3").performClick()
                sheetAnswers()
                await { shown("earlier-messages-list") }
                fixUxShot("148-sheet-$name")
            }
        } finally {
            shell("wm size $priorSize"); shell("wm density $priorDensity")
            shell(if (priorFont == "null" || priorFont.isBlank()) "settings delete system font_scale" else "settings put system font_scale $priorFont")
            Thread.sleep(1_500)
        }
    }

    @Test fun picturesClosedDark() = pictures("353-dark", "1059x2340", Look(dark = true))
    @Test fun picturesClosedLight() = pictures("353-light", "1059x2340", Look(dark = false))
    @Test fun picturesClosedArabic() = pictures("353-ar-dark", "1059x2340", Look("ar", dark = true))
    @Test fun picturesClosedLargeText() = pictures("353-light-x2", "1059x2340", Look(dark = false, fontScale = 2f))
    @Test fun picturesUnfoldedDark() = pictures("724-dark", "2172x2352", Look(dark = true))
    @Test fun picturesUnfoldedArabicLight() = pictures("724-ar-light", "2172x2352", Look("ar", dark = false))
    @Test fun picturesSidewaysLight() = pictures("784-light", "2352x2172", Look(dark = false))
    @Test fun picturesSidewaysLargeText() = pictures("784-dark-x2", "2352x2172", Look(dark = true, fontScale = 2f))

    /** The live run of 25 Dec: under fifty found chats nobody met the row that answers a question. */
    @Test fun aQuestionPutsAskYourHistoryBeforeWhatWasFoundAndNewWordsStartAtTheTop() = withFixture(prepare = { _, fixture ->
        fixture.messageSearch = answer(*(1..30).map { hit(it, "The >>>walrus<<< on page $it") }.toTypedArray())
    }) { vm, _ ->
        type(vm, "walrus")
        await { listed("search-ask") }
        compose.onNodeWithTag("history-search").performTextReplacement("where did the walrus go")
        await { shown("search-ask") && shown("search-group:messages") }
        assertTrue("the question's row stands under what was found",
            compose.onNodeWithTag("search-ask").fetchSemanticsNode().positionInRoot.y < compose.onNodeWithTag("search-group:messages").fetchSemanticsNode().positionInRoot.y)
        compose.onAllNodesWithTag("search-ask").assertCountEquals(1)
    }

    @Test fun askYourHistoryOpensANewChatAndSendsWhatItShows() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("An unsent draft")) }
        type(vm, "walrus")
        await { listed("search-ask") }
        compose.onNodeWithTag("search-ask").assertTextContains("Ask your history: walrus").performClick()
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val sent = fixture.requests.single { it.string("method") == "prompt.submit" }
        assertEquals("walrus\n\nPlease look through our earlier chats for this, and link the ones you use.", (sent.optJSONObject("params") ?: sent).string("text"))
        await { vm.chat.value.sessionId.startsWith("new-") }
        compose.onAllNodesWithText("Please look through our earlier chats", substring = true).assertCountEquals(1)
    }
}

private const val SEEN = 1_780_000_020_000L
