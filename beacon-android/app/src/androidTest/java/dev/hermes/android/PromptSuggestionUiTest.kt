package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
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
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.MotionTier
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.rememberMotionTier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Next-message prediction in the chat: pale words in the empty box, put-in and glowing send, Tab, swipe and the 400 ms "/" rule. */
class PromptSuggestionUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var motion: MotionTier? = null
    private var shown: BeaconViewModel? = null
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(fontScale: Float = 1f, widthDp: Int = 0, language: String = "en", block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = true }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val cache = listOf("pending", "draft", "session", "running-turn", "live:chat-a", "live:runtime-chat-a")
            .map { scope to it }
        val priorCache = runBlocking { cache.associateWith { (savedScope, kind) -> app.cache.read(savedScope, kind) } }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                cache.forEach { (savedScope, kind) -> app.cache.delete(savedScope, kind) }
            }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            shown = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false,
                    bootstrap = json("optional_features" to json("plugin" to "available")))
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            compose.setContent {
                val density = LocalDensity.current
                val rtl = language == "ar"
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale),
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    NativeLocalization(language) { BeaconTheme(dark = true) {
                        Box(if (widthDp > 0) Modifier.requiredWidth(widthDp.dp).fillMaxHeight() else Modifier.fillMaxSize()) {
                            motion = rememberMotionTier()
                            ChatScreen(vm)
                        }
                    } }
                }
            }
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                cache.forEach { entry -> priorCache[entry]?.let { app.cache.write(entry.first, entry.second, it, true) } ?: app.cache.delete(entry.first, entry.second) }
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun openWatchedChat(vm: BeaconViewModel) {
        compose.runOnIdle { field(vm, "streamWatchMs", 150L); vm.selectSession("chat-a") }
        val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && (watcher.get(vm) as? kotlinx.coroutines.Job)?.isActive == true }
    }

    /** As in life: he asks, Hermes saves the question and its answer, and only the finished reply can bring a suggestion. */
    private fun answered(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String = "Where shall we meet?", row: Int = 9101) {
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        fun sent() = vm.chat.value.queued.lastOrNull { it.text == words }
        compose.waitUntil(15_000) { sent()?.let { it.state == "accepted" && it.admissionId.isNotBlank() } == true && vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        val send = requireNotNull(sent())
        fixture.startCanonicalTurn(send.admissionId, live = true)
        // The fixture tells only the reply's own stream; Hermes tells every connection that has the chat open.
        fixture.viewersOf("chat-a").forEach { fixture.deliverTo(it, json("method" to "event", "params" to json("session_id" to fixture.activeRuntimeForTest(), "type" to "message.start", "payload" to JSONObject()))) }
        fixture.sessions.getValue("chat-a").getJSONArray("messages")
            .put(json("id" to row, "role" to "user", "content" to words, "timestamp" to System.currentTimeMillis() / 1000.0, "display_metadata" to json("submission_id" to send.submissionId)))
            .put(json("id" to row + 1, "role" to "assistant", "content" to "At the kiosk by the lawn."))
        fixture.setCanonicalAdmission(send.admissionId, "terminal", "completed")
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "At the kiosk by the lawn.", "admission_id" to send.admissionId, "status" to "completed",
            "persisted_turn" to json("complete" to true, "submission_id" to send.submissionId, "user_row_id" to row, "user_row_ids" to JSONArray(listOf(row)),
                "final_assistant_row_id" to row + 1, "row_ids" to JSONArray(listOf(row, row + 1)))))
        compose.waitUntil(30_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.id == "${row + 1}" } }
    }

    private fun emitSuggestion(fixture: NativeExperienceFixture, text: String = "Add Sofia to the invite?", turn: String = "turn-1") {
        val event = fixture.retainNativeEvent(requireNotNull(fixture.activeRuntimeForTest()), "prompt.suggestion", json("text" to text, "turn_id" to turn))
        // As Hermes does: to every connection that has the chat open, and to no other.
        fixture.viewersOf("chat-a").forEach { fixture.deliverTo(it, json("method" to "event", "params" to event)) }
        try {
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-suggestion-hint", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        } catch (late: androidx.compose.ui.test.ComposeTimeoutException) {
            val chat = shown?.chat?.value
            throw AssertionError("No suggestion: heard=${shown?.client?.promptSuggestion?.value} viewers=${fixture.viewersOf("chat-a")} runtime=${chat?.raw?.string("runtime_session_id")} " +
                "waiting=${chat?.queued?.map { it.state }} stream=${chat?.streamId} last=${chat?.messages?.lastOrNull()?.let { "${it.id} ${it.role}" }} typed=${shown?.composer?.value?.text}", late)
        }
    }

    private fun submitted(fixture: NativeExperienceFixture, text: String) =
        fixture.requests.any { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == text }

    private fun pastSettle() = Thread.sleep(900)

    @Test fun theGlowingSendSendsTheWordsOnceAndTheBoxIsEmptyAgain() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        emitSuggestion(fixture)
        pastSettle()
        compose.onNodeWithTag("composer-suggestion-send").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { submitted(fixture, "Add Sofia to the invite?") }
        compose.waitUntil(15_000) { vm.composer.value.text.isEmpty() }
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == "Add Sofia to the invite?" })
    }

    /** Its first frame shows no word yet: with motion on, that frame once ended Beacon. */
    @Test fun theWordsArriveWithMotionOnAndStandWhole() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        assertEquals("this phone draws the arrival", MotionTier.Full, motion)
        emitSuggestion(fixture)
        compose.onNodeWithText("Add Sofia to the invite?", substring = true, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("composer-suggestion-send").assertIsDisplayed()
    }

    /** He opened the chat and sent nothing: the question and the reply came from his computer. */
    @Test fun aReplyAskedForOnTheComputerBringsItsSuggestionToo() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        fixture.nativeTurnStatus = "working"
        fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "user", "text" to "Sent from the computer", "row_id" to 12))
        fixture.holdUnseenTurn("chat-a")
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        compose.waitUntil(15_000) { requireNotNull(vm.client).nativeChatBound("chat-a") }
        fixture.endUnseenTurn("chat-a", prompt = "Sent from the computer", reply = "At the kiosk by the lawn.")
        compose.waitUntil(30_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "At the kiosk by the lawn." } }
        emitSuggestion(fixture)
        compose.onNodeWithTag("composer-suggestion-send").assertIsDisplayed()
    }

    @Test fun putInThenOneLetterMoreThenSend() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        emitSuggestion(fixture)
        pastSettle()
        compose.onNodeWithTag("composer-suggestion-edit").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { vm.composer.value.text == "Add Sofia to the invite?" }
        assertTrue("Put in never sends", !submitted(fixture, "Add Sofia to the invite?"))
        compose.onNodeWithTag("message-input").performTextInput(" Please")
        compose.waitUntil(15_000) { vm.composer.value.text == "Add Sofia to the invite? Please" }
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submitted(fixture, "Add Sofia to the invite? Please") }
    }

    @Test fun typingThenEmptyingBringsTheSuggestionBackWithoutSending() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        emitSuggestion(fixture)
        compose.onNodeWithTag("message-input").performTextInput("Other")
        compose.waitUntil(15_000) { vm.composer.value.text == "Other" }
        assertTrue(compose.onAllNodesWithTag("composer-suggestion-hint", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("message-input").performTextReplacement("")
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-suggestion-hint", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(!submitted(fixture, "Add Sofia to the invite?"))
    }

    /** The round button is Send while a guess stands and the call moves up beside the arrow; without a guess it is the call again. */
    @Test fun sendTakesTheRoundButtonsPlaceAndTheCallMovesUpUntilTheGuessGoes() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        val round = compose.onNodeWithTag("chat-call-beacon").fetchSemanticsNode().boundsInRoot
        emitSuggestion(fixture)
        val send = compose.onNodeWithTag("composer-suggestion-send").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(round.center.x, send.center.x, 2f)
        assertEquals(round.center.y, send.center.y, 2f)
        val call = compose.onNodeWithTag("chat-call-beacon").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
        assertTrue("$call stands above $send", call.bottom <= send.top + 2f)
        compose.onNodeWithTag("message-input").performTextInput("Other")
        val typed = compose.onNodeWithTag("message-send").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(send.center.x, typed.center.x, 2f)
        assertEquals(send.center.y, typed.center.y, 2f)
    }

    /** The call's sign stands where "/" did, the arrow over the end of the box: a tap on its way does the old thing there. */
    @Test fun aTapInTheFirstMomentsDoesWhatStoodThereBefore() = withFixture { vm, fixture ->
        val old = PromptSettleWindow.ms
        PromptSettleWindow.ms = 5_000L
        try {
            openWatchedChat(vm)
            answered(vm, fixture)
            val slash = compose.onNodeWithTag("composer-commands").fetchSemanticsNode().boundsInRoot
            emitSuggestion(fixture)
            compose.onNodeWithTag("composer-suggestion-edit").performClick()
            compose.onNodeWithTag("message-input").assertIsFocused()
            assertEquals("The arrow puts nothing in yet", "", vm.composer.value.text)
            val call = compose.onNodeWithTag("chat-call-beacon").assertIsDisplayed()
            assertEquals(slash.center.x, call.fetchSemanticsNode().boundsInRoot.center.x, 2f)
            call.performClick()
            compose.waitUntil(15_000) { vm.composer.value.text == "/" }
            assertTrue("A tap in the settle window never sends", !submitted(fixture, "Add Sofia to the invite?"))
            assertFalse("nor calls", app.calls.state.value.active)
        } finally { PromptSettleWindow.ms = old }
    }

    /** Audit 188: a Hermes without Beacon's plugin offers no calls, so nothing stood in the arrow's place: the first tap sends. */
    @Test fun whereNoCallStoodTheFirstTapSends() = withFixture { vm, fixture ->
        val old = PromptSettleWindow.ms
        PromptSettleWindow.ms = 5_000L
        try {
            compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(bootstrap = JSONObject()) }
            openWatchedChat(vm)
            answered(vm, fixture)
            emitSuggestion(fixture)
            compose.onNodeWithTag("composer-suggestion-send").assertIsDisplayed().performClick()
            compose.waitUntil(15_000) { submitted(fixture, "Add Sofia to the invite?") }
        } finally { PromptSettleWindow.ms = old }
    }

    @Test fun tabTakesTheGuessAndEnterSendsIt() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        emitSuggestion(fixture)
        compose.onNodeWithTag("message-input").performClick().performKeyInput { pressKey(Key.Tab) }
        compose.waitUntil(15_000) { vm.composer.value.text == "Add Sofia to the invite?" }
        compose.onNodeWithTag("message-input").performKeyInput { pressKey(Key.Enter) }
        compose.waitUntil(15_000) { submitted(fixture, "Add Sofia to the invite?") }
    }

    @Test fun swipeHidesTheGuessAndTheNextReplyShowsANewOne() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        emitSuggestion(fixture)
        compose.onNodeWithTag("composer-suggestion-hint", useUnmergedTree = true).performTouchInput { swipeLeft() }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-suggestion-hint", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        answered(vm, fixture, "And who comes?", row = 9103)
        emitSuggestion(fixture, "Book the table?", "turn-2")
        compose.onNodeWithText("Book the table?", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test fun aHermesWithNoGuessShowsTheOrdinaryComposer() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        assertTrue(compose.onAllNodesWithTag("composer-suggestion-hint", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithTag("composer-suggestion-edit").fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithTag("composer-suggestion-send").fetchSemanticsNodes().isEmpty())
    }

    @Test fun aLongGuessAtDoubleTextStaysWholeOrOffersOnlyPutIn() = withFixture(fontScale = 2f, widthDp = 360) { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        val long = "Can you add Sofia to the invitation and check whether the table is booked for Friday evening?"
        emitSuggestion(fixture, long)
        pastSettle()
        compose.waitForIdle()
        assertTrue("words he cannot read whole are never one tap from going", compose.onAllNodesWithTag("composer-suggestion-send").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("composer-suggestion-edit").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { vm.composer.value.text == long }
    }

    @Test fun anArabicGuessKeepsItsOwnDirectionWithThePairFollowingTheApp() = withFixture(language = "en") { vm, fixture ->
        openWatchedChat(vm)
        answered(vm, fixture)
        emitSuggestion(fixture, "أضف صوفيا إلى الدعوة؟")
        pastSettle()
        compose.onNodeWithTag("composer-suggestion-send").assertIsDisplayed()
        compose.onNodeWithTag("composer-suggestion-edit").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { vm.composer.value.text == "أضف صوفيا إلى الدعوة؟" }
        val laid = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("message-input").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(laid) }
        assertEquals("the words stand where they stood", ResolvedTextDirection.Rtl, laid.single().getParagraphDirection(0))
    }
}
