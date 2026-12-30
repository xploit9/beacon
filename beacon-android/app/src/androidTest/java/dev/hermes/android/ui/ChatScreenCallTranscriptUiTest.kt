package dev.hermes.android.ui

import android.os.Looper
import android.text.format.DateFormat
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.phone.isolateBidi
import dev.hermes.android.voice.CallTranscript
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import dev.hermes.android.BeaconTheme
import dev.hermes.android.preferences
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ChatScreenCallTranscriptUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun clock(seconds: Long) = isolateBidi(messageTimeLabel(seconds, java.util.TimeZone.getDefault(), uiLocaleFor("en", app.resources.configuration.locales[0]), is24Hour = DateFormat.is24HourFormat(app))!!.replace(' ', '\u00A0'))

    /** [fixture]'s "chat-a" with [transcript]'s call lines on the chat screen; runs [checks], then puts the phone back. [found] is a History search that opened it. */
    private fun inCallChat(fixture: NativeExperienceFixture, transcript: List<CallTranscript>, bootstrap: JSONObject = JSONObject(),
                           messages: List<Message> = emptyList(), found: String = "", checks: (BeaconViewModel) -> Unit) {
        assertFalse("Never replace an active real call", app.calls.state.value.active || app.calls.service != null)
        val priorOwnerScope = app.calls.ownerScope
        val priorPreferences = runBlocking { app.preferences.data.first() }
        val owner = fixture.scope
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = ""
                    it[stringPreferencesKey("assistant_profile")] = "default"
                }
            }
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", owner.session("chat-a"))
                app.calls.ownerScope = owner
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = owner.origin, authenticated = true, owner = owner.owner, profile = owner.profile,
                    chatProfile = owner.profile, tab = "Chat", connected = false, restoringSession = false, bootstrap = bootstrap,
                )
                flow<ChatState>(vm, "_chat").value = ChatState(
                    sessionId = "chat-a", title = "Two calls", messages = messages, callMessages = transcript, projectionReady = true,
                )
                // 1.2.10 has no setPendingFind: a case that hands a search over is red on an earlier 1.2.11 build, never on 1.2.10.
                if (found.isNotEmpty()) vm.setPendingFind("chat-a", owner.profile, found)
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme {
                    CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) {
                        ChatScreen(vm)
                    }
                } }
            }
            checks(vm)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative(); app.calls.ownerScope = priorOwnerScope }
            runBlocking {
                app.preferences.updateData { priorPreferences }
                app.auth.remove(owner.origin)
            }
        }
    }

    @Test fun meterChangesLeaveTheChatAloneAndTheNextCaptionSurvivesHangup() {
        val fixture = NativeExperienceFixture()
        inCallChat(fixture, emptyList()) { vm ->
            @Suppress("UNCHECKED_CAST")
            val calls = app.calls.javaClass.getDeclaredField("_state").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<dev.hermes.android.voice.CallState>
            val previous = calls.value
            val chat = flow<ChatState>(vm, "_chat")
            val call = dev.hermes.android.voice.CallState(active = true, state = "listening", callId = "meter-call",
                conversationScope = fixture.scope.session("chat-a"))
            try {
                compose.runOnUiThread { calls.value = call }
                compose.waitForIdle()
                val sentinel = CallTranscript("meter-call:user:0", "user", "Existing projection", turnId = "0")
                compose.runOnUiThread { chat.value = chat.value.copy(callMessages = listOf(sentinel)) }
                repeat(30) { n ->
                    compose.runOnUiThread { calls.value = call.copy(localAudioLevel = n / 30f, remoteAudioLevel = 1f - n / 30f) }
                }
                compose.waitForIdle()
                assertEquals(listOf(sentinel), chat.value.callMessages)
                val line = CallTranscript("meter-call:assistant:1", "assistant", "Caption after changing levels", turnId = "1")
                compose.runOnUiThread { calls.value = call.copy(transcripts = listOf(line)) }
                compose.waitUntil(10_000) { chat.value.callMessages == listOf(line) }
                compose.runOnUiThread { calls.value = call.copy(active = false, state = "idle", transcripts = listOf(line)) }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("call-transcript-row:meter-call").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("call-row-toggle:meter-call").performClick()
                compose.onNodeWithText("Caption after changing levels").assertIsDisplayed()
            } finally { compose.runOnUiThread { calls.value = previous } }
        }
    }

    @Test fun aSharingWarningStillStandsWhenTheCallPanelCloses() {
        val fixture = NativeExperienceFixture()
        inCallChat(fixture, emptyList()) { vm ->
            val previous = app.calls.state.value
            val warning = "Screen sharing stopped."
            try {
                compose.runOnUiThread { app.calls.update { it.copy(active = true, state = "listening", callId = "sharing-call",
                    conversationScope = fixture.scope.session("chat-a"), error = warning) } }
                compose.onNodeWithText(warning).assertIsDisplayed()
                assertTrue(vm.ui.value.notice.isBlank())
                compose.runOnUiThread { app.calls.update { it.copy(active = false, state = "idle") } }
                compose.waitUntil(10_000) { vm.ui.value.notice == warning }
            } finally { compose.runOnUiThread { app.calls.update { previous } } }
        }
    }

    private fun awaitCount(text: String) = compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("search-count") and hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    @Test fun aSearchOpenedFromHistoryContinuesTypingAtTheEnd() {
        inCallChat(NativeExperienceFixture(), emptyList(), found = "brief") {
            val find = compose.onNodeWithTag("find-in-conversation")
            find.assertTextContains("brief").performTextInput("s")
            find.assertTextContains("briefs")
        }
    }

    /** U-G: every letter reads the whole chat, never on the main thread. The hits before it stay meanwhile, and a late answer to earlier letters changes nothing. */
    @Test fun findReadsTheChatOffTheMainThreadAndKeepsTheEarlierHits() {
        val onMain = AtomicInteger(); val reading = AtomicInteger(); val read = AtomicInteger()
        val hold = AtomicReference<CountDownLatch?>()
        // The first row's tool, far above the screen: once the chat stands, only Find asks for its id.
        val tool = object : JSONObject("""{"id":"tool-1","name":"synthetic"}""") {
            override fun isNull(name: String?): Boolean {
                if (name == "tool_call_id") {
                    if (Looper.myLooper() == Looper.getMainLooper()) onMain.incrementAndGet()
                    else { reading.incrementAndGet(); hold.get()?.await(20, TimeUnit.SECONDS); read.incrementAndGet() }
                }
                return super.isNull(name)
            }
        }
        val words = mapOf(30 to "a synthetic orchid", 40 to "a synthetic orchard", 50 to "another synthetic orchid")
        val now = System.currentTimeMillis()
        val said = listOf(Message("m-0", "assistant", "Opening words", tools = listOf(tool), sessionId = "chat-a", recordedAt = now)) +
            (1..60).map { Message("m-$it", if (it % 2 == 1) "user" else "assistant", words[it] ?: "Synthetic line $it", sessionId = "chat-a", recordedAt = now + it) }
        inCallChat(NativeExperienceFixture(), emptyList(), messages = said) {
            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.waitForIdle()
            fun type(text: String) = compose.onNodeWithTag("find-in-conversation").performTextReplacement(text)
            // The chat's sources are read off the main thread too when it opens; that read counts in both numbers.
            onMain.set(0); val opened = reading.get()
            listOf("o", "or", "orc", "orch").forEach { type(it); compose.waitForIdle() }
            awaitCount("1 of 3")
            assertEquals("times four letters read the chat on the main thread", 0, onMain.get())
            assertTrue("the chat was read", reading.get() > opened)
            compose.onNodeWithTag("find-older").performClick()
            awaitCount("2 of 3")
            compose.waitUntil(10_000) { read.get() == reading.get() }
            val late = CountDownLatch(1)
            try {
                hold.set(late)
                val before = reading.get()
                type("orchi")
                compose.waitUntil(10_000) { reading.get() > before }
                compose.waitForIdle()
                compose.onNodeWithTag("search-count").assertTextEquals("2 of 3")
                hold.set(null)
                type("orcha")
                awaitCount("1 of 1")
            } finally { late.countDown() }
            compose.waitUntil(10_000) { read.get() == reading.get() }
            compose.waitForIdle()
            compose.onNodeWithTag("search-count").assertTextEquals("1 of 1")
        }
    }

    /** Row 107: he stands on the oldest hit when the chat gets shorter. One tap down shows the next hit. */
    @Test fun findStepsOnFromTheHitItShowsWhenHitsGo() {
        val now = System.currentTimeMillis()
        val said = (1..4).map { Message("m-$it", if (it % 2 == 1) "user" else "assistant", "Synthetic orchid $it", sessionId = "chat-a", recordedAt = now + it) }
        inCallChat(NativeExperienceFixture(), emptyList(), messages = said) { vm ->
            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.onNodeWithTag("find-in-conversation").performTextReplacement("orchid")
            awaitCount("1 of 4")
            for (step in 2..4) { compose.onNodeWithTag("find-older").performClick(); awaitCount("$step of 4") }
            compose.runOnIdle { flow<ChatState>(vm, "_chat").let { it.value = it.value.copy(messages = said.drop(2)) } }
            awaitCount("2 of 2")
            compose.onNodeWithTag("find-newer").performClick()
            awaitCount("1 of 2")
        }
    }

    /** Find shows the words themselves, also far down a reply longer than the screen, and follows while he types on. */
    @Test fun findShowsTheWordsFarDownALongReply() {
        val now = System.currentTimeMillis()
        val long = (1..200).joinToString(" ") { "Synthetic sentence number $it stands here." } + " The orchid blooms beside the orchard. " +
            (1..200).joinToString(" ") { "One more sentence, number $it." }
        val said = listOf(Message("m-1", "assistant", "A short start.\n\n$long\n\nA short end.", sessionId = "chat-a", recordedAt = now),
            Message("m-2", "user", "Where is the orchid?", sessionId = "chat-a", recordedAt = now + 1))
        inCallChat(NativeExperienceFixture(), emptyList(), messages = said) {
            fun inView(word: String): Boolean {
                val node = compose.onNodeWithText("The orchid blooms", substring = true, useUnmergedTree = true)
                val layouts = mutableListOf<TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val box = layouts.single().let { it.getBoundingBox(it.layoutInput.text.text.indexOf(word)) }
                val top = node.fetchSemanticsNode().positionInRoot.y
                val view = compose.onNodeWithTag("conversation-transcript").fetchSemanticsNode().boundsInRoot
                return top + box.top >= view.top && top + box.bottom <= view.bottom
            }
            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.onNodeWithTag("find-in-conversation").performTextReplacement("orchid")
            awaitCount("1 of 2")
            compose.onNodeWithTag("find-older").performClick()
            awaitCount("2 of 2")
            compose.waitUntil(10_000) { inView("orchid") }
            compose.onNodeWithTag("find-in-conversation").performTextReplacement("number 3 ")
            awaitCount("1 of 1")
            compose.onNodeWithTag("find-in-conversation").performTextReplacement("orchard")
            awaitCount("1 of 1")
            compose.waitUntil(10_000) { inView("orchard") }
        }
    }

    /** Row 107: History found the chat by two words that are not side by side; the chat opens on that match. */
    @Test fun aTwoWordHistorySearchOpensTheChatOnAMatch() {
        val said = Message("m-1", "user", "The invoice from Tuesday needs a receipt", sessionId = "chat-a", recordedAt = System.currentTimeMillis())
        inCallChat(NativeExperienceFixture(), emptyList(), messages = listOf(said), found = "invoice receipt") {
            awaitCount("1 of 1")
        }
    }

    @Test fun handedOverWordsStayMarkedInTheBubbleAndOpenCallBetweenLetters() {
        val pending = AtomicReference<CountDownLatch?>()
        val reading = AtomicInteger()
        val tool = object : JSONObject("""{"id":"tool-1","name":"synthetic"}""") {
            override fun isNull(name: String?): Boolean {
                if (name == "tool_call_id" && Looper.myLooper() != Looper.getMainLooper()) {
                    pending.get()?.let { reading.incrementAndGet(); it.await(15, TimeUnit.SECONDS) }
                }
                return super.isNull(name)
            }
        }
        val now = System.currentTimeMillis()
        val message = "The invoice from Tuesday needs a receipt"
        val spoken = "The invoice has a receipt attached"
        val said = listOf(Message("m-0", "assistant", "Opening words", tools = listOf(tool), sessionId = "chat-a", recordedAt = now),
            Message("m-1", "user", message, sessionId = "chat-a", recordedAt = now + 1))
        val lines = listOf(CallTranscript("call-find:user:1", "user", spoken, at = now + 2, turnId = "1"))
        val release = CountDownLatch(1)
        inCallChat(NativeExperienceFixture(), lines, messages = said, found = "invoice receip*") {
            fun assertMarks(text: String, vararg expected: String) {
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val words = layouts.single().layoutInput.text
                assertEquals(expected.toList(), words.spanStyles.map { words.text.substring(it.start, it.end) })
            }
            awaitCount("1 of 2")
            compose.onNodeWithTag("find-older").performClick()
            awaitCount("2 of 2")
            assertMarks(message, "invoice", "receip")
            compose.onNodeWithTag("find-newer").performClick()
            awaitCount("1 of 2")
            assertMarks(spoken, "invoice", "receip")
            try {
                pending.set(release)
                val find = compose.onNodeWithTag("find-in-conversation")
                find.performTextReplacement("invoice")
                compose.waitUntil(10_000) { reading.get() > 0 }
                assertMarks(spoken, "invoice", "receip")
                val before = reading.get()
                find.performTextReplacement("invoic")
                compose.waitUntil(10_000) { reading.get() > before }
                assertMarks(spoken, "invoice", "receip")
                pending.set(null)
                release.countDown()
                compose.waitUntil(10_000) { runCatching { assertMarks(spoken, "invoic"); true }.getOrDefault(false) }
            } finally { pending.set(null); release.countDown() }
        }
    }

    /** Row 107: as Hermes, the chat opens on the row with all the words, not on a newer one with only "the". */
    @Test fun aHistorySearchOpensOnTheRowWithAllItsWords() {
        val now = System.currentTimeMillis()
        val said = listOf(Message("m-1", "user", "The invoice for Tuesday needs a receipt", sessionId = "chat-a", recordedAt = now - 60_000),
            Message("m-2", "assistant", "the calendar is clear", sessionId = "chat-a", recordedAt = now))
        inCallChat(NativeExperienceFixture(), emptyList(), messages = said, found = "the invoice for Tuesday") {
            awaitCount("1 of 1")
        }
    }

    /** Row 503: the receipt of an ended call opens its chat before the chat is read. The page waits for the call's rows and then shows them. */
    @Test fun aCallsChatThatIsNotReadYetShowsTheCallOnceItIs() {
        val fixture = NativeExperienceFixture()
        val now = System.currentTimeMillis()
        val said = (1..40).map { Message("m-$it", if (it % 2 == 1) "user" else "assistant", "Synthetic row $it", sessionId = "chat-a", recordedAt = now + it) }
        CallHistoryMemory.open(fixture.scope, "chat-a", "call-early")
        inCallChat(fixture, emptyList(), messages = said) { vm ->
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Synthetic row 40").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle {
                assertNull("nothing is known of the call yet", vm.firstCallTranscript("call-early"))
                val chat = flow<ChatState>(vm, "_chat")
                chat.value = chat.value.copy(callMessages = listOf(CallTranscript("call-early:user:1", "user", "Synthetic words", at = now - 60_000, turnId = "1")),
                    raw = json("session_id" to "chat-a", "profile" to fixture.scope.profile, "voice_transcripts" to JSONArray()))
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("call-transcript-row:call-early").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("call-transcript-row:call-early").assertIsDisplayed()
        }
    }

    /** Row 69: a call saved before compaction keeps its duration and provider in the listed newest chat. */
    @Test fun aCallSavedUnderTheFirstIdKeepsItsCardInTheListedCompactedChat() {
        val fixture = NativeExperienceFixture()
        val startedAt = System.currentTimeMillis() / 1000 - 600
        fixture.callHistoryResponse = json("calls" to JSONArray().put(json("id" to "call-old", "conversation_id" to "chat-old",
            "started_at" to startedAt, "state" to "completed", "duration_s" to 180, "provider" to "gemini")), "next" to "")
        inCallChat(fixture, listOf(CallTranscript("call-old:user:1", "user", "Synthetic words", at = startedAt * 1000, turnId = "1"))) { vm ->
            compose.runOnIdle {
                val ui = flow<AppState>(vm, "_ui")
                ui.value = ui.value.copy(sessions = listOf(json("id" to "chat-new", "session_id" to "chat-new",
                    "profile" to "default", "_lineage_root_id" to "chat-old")))
                val chat = flow<ChatState>(vm, "_chat")
                chat.value = chat.value.copy(sessionId = "chat-new")
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("call-transcript-row:call-old").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Call · 3 min · ${clock(startedAt)} · Gemini").fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    /** Row 69: a call that did not happen says when it was and offers Call back, with words or without. */
    @Test fun aFailedAndAMissedCallShowTheirTimeAndCallBack() {
        val fixture = NativeExperienceFixture()
        val startedAt = System.currentTimeMillis() / 1000 - 600
        fixture.callHistoryResponse = json("calls" to JSONArray()
            .put(json("id" to "call-silent", "conversation_id" to "chat-a", "started_at" to startedAt + 60, "state" to "missed", "direction" to "incoming"))
            .put(json("id" to "call-lost", "conversation_id" to "chat-a", "started_at" to startedAt, "state" to "failed", "direction" to "outgoing",
                "duration_s" to 600, "provider" to "gemini")), "next" to "")
        inCallChat(fixture, listOf(CallTranscript("call-lost:user:1", "user", "Synthetic words", at = startedAt * 1000, turnId = "1")),
            json("optional_features" to json("plugin" to "available"))) {
            compose.waitUntil(10_000) {
                fixture.requests.any { it.string("path") == "/api/plugins/beacon/mobile/calls" } &&
                    compose.onAllNodesWithTag("call-transcript-row:call-lost").fetchSemanticsNodes().isNotEmpty()
            }
            // The row was there before; it said neither when nor how to call back.
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Call failed · 10 min · ${clock(startedAt)} · Gemini").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("call-transcript-row:call-silent").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Missed call · ${clock(startedAt + 60)}").assertExists()
            compose.onAllNodesWithTag("call-row-call-back").assertCountEquals(2)
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun androidOrdersChatHeadingsWithTheirWordsBeforeTheComposer() {
        val now = System.currentTimeMillis()
        val mention = "Synthetic prompt for traversal."
        val answer = "Synthetic answer for traversal."
        val messages = listOf(Message("read-own", "user", mention, sessionId = "chat-a", recordedAt = now - 3_000),
            Message("read-reply", "assistant", answer, sessionId = "chat-a", recordedAt = now - 2_000))
        inCallChat(NativeExperienceFixture(), listOf(CallTranscript("read-call:user:1", "user", "Synthetic call words", at = now - 1_000)), messages = messages) {
            compose.onNodeWithText(mention).assertIsDisplayed()
            compose.onNodeWithText(answer).assertIsDisplayed()
            compose.onNodeWithTag("call-row-toggle:read-call").assertIsDisplayed()
            compose.onNodeWithTag("message-input").assertIsDisplayed()
            // Compose works out a reading order only for a running screen reader, which a test phone has not.
            val page = checkNotNull(compose.onNodeWithTag("message-input").fetchSemanticsNode().root)
            compose.runOnUiThread { page.forceAccessibilityForTesting(true) }
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun nodes(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
                yield(node)
                for (index in 0 until node.childCount) node.getChild(index)?.let { yieldAll(nodes(it)) }
            }
            fun label(node: AccessibilityNodeInfo): String? = when {
                node.contentDescription?.startsWith("You, ") == true -> "You"
                node.contentDescription?.startsWith("Beacon, ") == true -> "Beacon"
                node.text?.toString() == mention -> "prompt"
                node.text?.toString() == answer -> "reply"
                node.isClickable && (0 until node.childCount).any { node.getChild(it)?.text?.startsWith("Call · ") == true } -> "call"
                node.isEditable -> "composer"
                else -> null
            }
            val heading = nodes(requireNotNull(automation.rootInActiveWindow)).first { label(it) == "You" }
            val ordered = generateSequence(heading) { it.traversalBefore }.take(100).mapNotNull(::label).toList()
            assertEquals(listOf("You", "prompt", "Beacon", "reply", "call", "composer"), ordered)
            compose.assertReadingStops("Chat with two messages and a call")
        }
    }

    @Test fun chatShowsGroupedCallsAndSearchFindsATermInACollapsedLine() {
        val fixture = NativeExperienceFixture()
        val chatId = "chat-a"
        val startedAt = System.currentTimeMillis() / 1000
        fixture.callHistoryResponse = json("calls" to JSONArray()
            .put(json("id" to "call-one", "conversation_id" to chatId, "started_at" to startedAt,
                "duration_s" to 240, "provider" to "gemini"))
            .put(json("id" to "call-two", "conversation_id" to chatId, "started_at" to startedAt + 1,
                "duration_s" to 180, "provider" to "grok")), "next" to null)
        val transcript = buildList {
            (1..5).forEach { turn ->
                val role = if (turn % 2 == 1) "user" else "assistant"
                add(CallTranscript("call-one:$role:$turn", role,
                    if (turn == 1) "Hidden orchid clue" else "First call line $turn", at = startedAt * 1000 + turn, turnId = turn.toString()))
            }
            (1..5).forEach { turn ->
                val role = if (turn % 2 == 1) "user" else "assistant"
                add(CallTranscript("call-two:$role:$turn", role, "Second call line $turn", at = startedAt * 1000 + 100 + turn, turnId = turn.toString()))
            }
        }
        inCallChat(fixture, transcript) {
            compose.waitUntil(10_000) {
                fixture.requests.any { it.string("path") == "/api/plugins/beacon/mobile/calls" } &&
                    compose.onAllNodesWithTag("call-transcript-row:call-one").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("call-transcript-row:call-two").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Call · 4 min · ${clock(startedAt)} · Gemini").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("Call · 3 min · ${clock(startedAt + 1)} · Grok").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Call · 4 min · ${clock(startedAt)} · Gemini").assertExists()
            compose.onNodeWithText("Call · 3 min · ${clock(startedAt + 1)} · Grok").assertExists()
            compose.assertReadingStops("Chat call records")
            compose.onAllNodesWithContentDescription("Call transcript").assertCountEquals(0)
            compose.onNodeWithText("Hidden orchid clue").assertDoesNotExist()
            (2..5).forEach { compose.onNodeWithText("First call line $it").assertDoesNotExist() }
            compose.onNodeWithTag("call-row-toggle:call-one").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Hidden orchid clue").assertExists()
            compose.onNodeWithText("First call line 2").assertExists()
            val ownerTextLayout = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText("First call line 3", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(ownerTextLayout) }
            assertTrue("Owner line layout should be available", ownerTextLayout.isNotEmpty())
            assertTrue("Owner line should be start-aligned", ownerTextLayout.first().layoutInput.style.textAlign == TextAlign.Start)
            compose.onNodeWithTag("call-row-toggle:call-one").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("Hidden orchid clue").assertDoesNotExist()

            val firstTop = compose.onNodeWithTag("call-transcript-row:call-one").fetchSemanticsNode().boundsInRoot.top
            val secondTop = compose.onNodeWithTag("call-transcript-row:call-two").fetchSemanticsNode().boundsInRoot.top
            assertTrue("Call cards stay in first-event order", firstTop < secondTop)

            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.onNode(hasSetTextAction() and hasText("Find in chat")).performTextInput("orchid")
            compose.onNodeWithTag("call-transcript-row:call-one").assertIsDisplayed()
            awaitCount("1 of 1")
            // Release review 1.1.2: a search shows its matching line even when the card is collapsed.
            compose.onNodeWithText("Hidden orchid clue").assertExists()
        }
    }
}
