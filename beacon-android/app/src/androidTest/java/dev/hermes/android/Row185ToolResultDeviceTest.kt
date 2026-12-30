package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.historyRowId
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/**
 * Row 185, through the real view model and card: a stored result that came back as a bounded preview is read whole for the card
 * the owner opens, Copy carries every character of it, and the message he sends after it never throws that text away or reads it
 * again. Synthetic rows only.
 */
class Row185ToolResultDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val b = "chat-b"
    private val preview = "line one\n" + "z".repeat(2039)
    private val whole = "$preview\nthe end of the result"
    private val sent = "One more synthetic question"
    private val wholeReads = AtomicInteger()

    private fun withPhone(case: String, seed: (NativeExperienceFixture, Scope) -> Unit = { f, s -> seedFoldableResult(f, s) },
        check: (BeaconViewModel, NativeExperienceFixture, Scope) -> Unit) {
        val fixture = NativeExperienceFixture("synthetic-row185-$case")
        val scope = fixture.scope
        seed(fixture, scope)
        fixture.onWholeToolRowRead = { wholeReads.incrementAndGet() }
        fixture.persistTerminalMessages = true
        val previous = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        var vm: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit {
                    // No saved address: the view model finishes its restore without connecting, and the chat is shown below it.
                    it[stringPreferencesKey("origin")] = ""
                    it[booleanPreferencesKey("setup_complete")] = true
                    it[booleanPreferencesKey("setup_active")] = false
                    it[stringPreferencesKey("setup_step")] = "done"
                }
                app.auth.persist(fixture.client.auth)
            }
            val admission = app.auth.read(scope.origin).signInAdmission
            fixture.client.markAuthPersisted(admission)
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory {
                    initializer { BeaconViewModel(app, SavedStateHandle()) }
                })[BeaconViewModel::class.java]
                val type = BeaconViewModel::class.java
                type.getDeclaredField("client").apply { isAccessible = true }.set(vm, fixture.client)
                type.getDeclaredField("cachedOwnerAdmission").apply { isAccessible = true }.set(vm, admission)
            }
            val model = requireNotNull(vm)
            // The view model's own read of the saved setup replaces anything set before it; the chat is shown once that read settled.
            compose.waitUntil(10_000) { !model.ui.value.restoringSession }
            compose.runOnIdle {
                @Suppress("UNCHECKED_CAST")
                val ui = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(model) as kotlinx.coroutines.flow.MutableStateFlow<AppState>
                ui.value = model.ui.value.copy(origin = scope.origin, owner = scope.owner, profile = scope.profile,
                    authenticated = true, connected = true, setupWizard = false, setupComplete = true, tab = "Chat")
            }
            compose.setContent { BeaconTheme { Box(Modifier.fillMaxSize()) { BeaconRoot(model) } } }
            compose.runOnIdle { model.selectSession(b) }
            compose.waitUntil(20_000) {
                model.chat.value.let { it.sessionId == b && it.projectionReady && it.messages.any { row -> row.text.startsWith("line one") } }
            }
            check(model, fixture, scope)
        } finally {
            fixture.releaseMessages.countDown()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.auth.remove(scope.origin); app.preferences.updateData { previous } }
        }
    }

    /** A tool row whose stored result was cut short, its call still beside it: the card folds the preview into that call. */
    private fun seedFoldableResult(fixture: NativeExperienceFixture, scope: Scope) = seedChatResult(fixture, scope, b, preview, whole)

    private fun seedChatResult(fixture: NativeExperienceFixture, scope: Scope, chat: String, previewText: String, wholeText: String, callRow: Long = 21, resultRow: Long = 41) {
        val chars = wholeText.codePointCount(0, wholeText.length)
        fixture.sessions.getValue(chat).getJSONArray("messages")
            .put(json("role" to "assistant", "text" to "The command ran.", "row_id" to callRow, "timestamp" to 1_800_000_000.0,
                "tool_calls" to JSONArray().put(json("tool_call_id" to "call-1", "name" to "terminal", "args" to "sleep 15"))))
            .put(json("row_id" to resultRow, "role" to "tool", "tool_call_id" to "call-1", "tool_name" to "terminal", "profile" to scope.profile,
                "content" to previewText, "content_truncated" to true, "content_bytes" to wholeText.toByteArray().size, "content_chars" to chars))
        fixture.wholeToolRows[chat] = mapOf(resultRow to json("row_id" to resultRow, "role" to "tool", "tool_call_id" to "call-1",
            "tool_name" to "terminal", "profile" to scope.profile, "content" to wholeText, "content_bytes" to wholeText.toByteArray().size,
            "content_chars" to chars))
    }

    /** The cut result alone: the page never loaded the call it belonged to, so nothing folds it and it is its own row. */
    private fun seedCutToolRow(fixture: NativeExperienceFixture, scope: Scope) {
        fixture.sessions.getValue(b).getJSONArray("messages")
            .put(json("row_id" to 41L, "role" to "tool", "tool_call_id" to "call-missing", "tool_name" to "terminal", "profile" to scope.profile,
                "content" to preview, "content_truncated" to true, "content_bytes" to whole.toByteArray().size,
                "content_chars" to whole.codePointCount(0, whole.length)))
    }

    /** The one card of the synthetic chat, opened. */
    private fun openCard() {
        val cards = compose.onAllNodes(hasTestTag("tool-card"), useUnmergedTree = true).fetchSemanticsNodes().size
        val toggles = compose.onAllNodes(hasTestTag("tool-card-toggle"), useUnmergedTree = true)
        org.junit.Assert.assertTrue("tool-card=$cards toggles=${toggles.fetchSemanticsNodes().size}", cards == 1)
        toggles.onFirst().performScrollTo().performClick()
        compose.onNodeWithTag("tool-card-details", useUnmergedTree = true).assertExists()
    }

    private fun awaitWholeResult() = compose.waitUntil(20_000) {
        compose.onAllNodes(hasTestTag("tool-card-result") and hasText("the end of the result", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()
    }

    private fun clipboard(): String {
        compose.waitForIdle()
        val manager = app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        return manager.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
    }

    @Test(timeout = 180_000) fun anOpenedCardCopiesTheWholeResultAndTheMessageSentAfterItKeepsIt() = withPhone("send") { vm, fixture, scope ->
        openCard()
        awaitWholeResult()
        assertEquals("the whole row was read once", 1, wholeReads.get())
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals("Copy carries every character of the result", whole, clipboard())
        // The owner sends the next message, the turn ends, and the transcript is rebuilt from the saved rows.
        val listening = fixture.streamSubscriptions.get()
        compose.runOnIdle { vm.composer(TextFieldValue(sent)); vm.send() }
        compose.waitUntil(20_000) { fixture.streamSubscriptions.get() > listening }
        fun stored() = vm.chat.value.raw.rows("messages").firstOrNull { historyRowId(it) == 41L }
        val before = stored()
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply"))
        // A new object for the stored row is the proof that the transcript was rebuilt, the short preview included.
        compose.waitUntil(20_000) { stored().let { it != null && it !== before } && vm.chat.value.messages.any { it.text == sent } }
        awaitWholeResult()
        assertEquals("the saved turn reads nothing again", 1, wholeReads.get())
        compose.onAllNodes(hasText("Showing part of the result."), useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals("Copy still carries every character after the send", whole, clipboard())
    }

    @Test(timeout = 180_000) fun anOpenedCardCopiesTheWholeResultFromTheSameVisibleCard() = withPhone("copy") { _, _, _ ->
        openCard()
        // Both the saved old app and this one draw the stored preview first, then offer Copy.
        compose.onNodeWithTag("tool-card-result", useUnmergedTree = true).assertTextContains("line one", substring = true)
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("tool-card-result-copy"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals("Copy carries every character of the result", whole, clipboard())
    }

    @Test(timeout = 180_000) fun anotherChatNeverShowsThisChatsWholeResult() = withPhone("scope", seed = { fixture, scope ->
        seedFoldableResult(fixture, scope)
        // Hermes never gives two chats of a profile the same row id; a call id does repeat, as after "Branch from here".
        seedChatResult(fixture, scope, "chat-a", otherPreview, otherWhole, callRow = 121, resultRow = 141)
    }) { vm, _, _ ->
        openCard()
        awaitWholeResult()
        assertEquals("the first chat read its row once", 1, wholeReads.get())
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(20_000) {
            vm.chat.value.let { it.sessionId == "chat-a" && it.projectionReady && it.messages.any { row -> row.text.startsWith("other line") } }
        }
        compose.onAllNodes(hasTestTag("tool-card-details"), useUnmergedTree = true).assertCountEquals(0)
        openCard()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("tool-card-result") and hasText("the other end", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("tool-card-result", useUnmergedTree = true).assertTextContains("the other end", substring = true)
        compose.onAllNodes(hasText("the end of the result", substring = true), useUnmergedTree = true).assertCountEquals(0)
        assertEquals("each chat read its own stored row once", 2, wholeReads.get())
    }

    @Test(timeout = 180_000) fun changingAccountClearsTheWholeResultsAlreadyRead() = withPhone("account") { vm, fixture, scope ->
        openCard()
        awaitWholeResult()
        val row = vm.chat.value.raw.rows("messages").first { historyRowId(it) == 41L }
        val cardScope = scope.session(b)
        assertEquals(whole, vm.fullToolResultText(row, cardScope))
        val other = fixture.clientFor(AuthContext(scope.origin, emptyList(), "other-owner", scope.profile,
            backend = "hermes-dashboard", nativeProvider = scope.nativeProvider))
        try {
            compose.runOnIdle {
                BeaconViewModel::class.java.getDeclaredMethod("prepareClientInstall", BeaconClient::class.java)
                    .apply { isAccessible = true }.invoke(vm, other)
            }
            assertNull("another account never reads this account's loaded text", vm.fullToolResultText(row, cardScope))
        } finally { other.closeNative() }
    }

    @Test(timeout = 180_000) fun aCutResultWithoutItsCallIsDrawnByTheCardAndOffersNoCopy() =
        withPhone("cut", seed = { fixture, scope -> seedCutToolRow(fixture, scope) }) { vm, _, _ ->
            // Its call is not on the page: the preview is the same card, never a chat bubble carrying a message menu.
            compose.onAllNodes(hasTestTag("tool-card"), useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodes(hasTestTag("message-bubble:41"), useUnmergedTree = true).assertCountEquals(0)
            listOf("message-actions:41", "message-actions-more:41", "message-copy:41", "message-share:41",
                "message-read-aloud:41", "message-select:41", "message-quote:41", "copy-source-action").forEach { tag ->
                compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).assertCountEquals(0)
            }
            openCard()
            // The card still asks its own row for the whole text, and finds none here.
            compose.waitUntil(20_000) { wholeReads.get() == 1 }
            compose.onNodeWithTag("tool-card-truncated", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("tool-card-result", useUnmergedTree = true).assertTextContains("line one", substring = true)
            // The cut text is never offered as if it were the whole result.
            compose.onNodeWithTag("tool-card-result-copy", useUnmergedTree = true).assertDoesNotExist()
            // Last: with nothing to quote, this swipe opens History over the card, as on any tool card.
            compose.onNodeWithTag("message-row:41").performScrollTo().performTouchInput { swipeRight() }
            compose.waitForIdle()
            assertEquals("a cut result is never quoted by a swipe", "", vm.composer.value.text)
            compose.onAllNodes(hasTestTag("reply-bar"), useUnmergedTree = true).assertCountEquals(0)
        }

    private val otherPreview = "other line\n" + "y".repeat(2039)
    private val otherWhole = "$otherPreview\nthe other end"
}
