package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.LiveAssistantBoundary
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.ReceiptRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * ROW 523 on the phone: the line about a schedule card is the chat's one line, it says the truth Hermes sent, it is still there after a reopen,
 * and it never slides over the reply. Synthetic text only.
 */
class ScheduleOutcomeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    private val notSaved = "Could not be saved (its first run passed, or it was refused): \"Lime\""
    private val notSavedLine = "Not saved · \"Lime\""
    private val replyWords = "Synthetic reply under the card"

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun card(target: String = "\"Lime\"", at: Long = 10) = LearningNote("approval-receipt:wire-lime", "Allowed once", at, "approval-receipt",
        json("choice" to "once", "target" to target, "kind" to "schedule"))

    /** The same receipt once Hermes said what became of it. */
    private fun withOutcome(note: LearningNote, line: String) = note.copy(detail = note.detail.put("outcome", line))

    @Test fun aLongMixedReceiptOpensAndClosesWithOneTap() {
        val many = (1..40).joinToString { "\"Morning update $it\"" }
        val line = "Saved: $many \u00b7 $notSaved"
        val receipt = scheduleOutcomeNotes(emptyList(), line, 1000).single()
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { ReceiptRow(receipt, 260.dp) } } }
        val row = compose.onNodeWithTag("receipt:" + receipt.id)
        val height = row.fetchSemanticsNode().size.height
        row.assertHasClickAction().performClick()
        assertTrue(row.fetchSemanticsNode().size.height > height)
        compose.onNodeWithText(line, useUnmergedTree = true).assertExists()
        row.performClick()
        assertEquals(height, row.fetchSemanticsNode().size.height)
    }

    // ---- the words and the icon, on the row itself -------------------------------------------------------------

    /**
     * A card Hermes kept wears the gold check; one it did not keep wears the warning instead. The two colours are read from swatches of the same
     * theme in the same frame, so the test knows nothing of the palette: it asks what the row really drew.
     */
    @Test fun aSavedCardWearsTheGoldCheckAndACardHermesDidNotKeepDoesNot() {
        val saved = card()
        val lost = withOutcome(card(), notSaved)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                        Column(Modifier.padding(12.dp)) {
                            Box(Modifier.size(15.dp).background(MaterialTheme.colorScheme.primary).testTag("swatch-gold"))
                            Box(Modifier.size(15.dp).background(MaterialTheme.colorScheme.error).testTag("swatch-error"))
                            ReceiptRow(saved)
                            ReceiptRow(lost)
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val gold = compose.onNodeWithTag("swatch-gold").captureToImage().toPixelMap().run { this[width / 2, height / 2] }
        val error = compose.onNodeWithTag("swatch-error").captureToImage().toPixelMap().run { this[width / 2, height / 2] }
        assertTrue("the swatches are two different colours", distance(gold, error) > 40)
        // One card, drawn twice: both rows carry its id.
        val rows = compose.onAllNodesWithTag("receipt:" + saved.id)
        val savedRow = rows[0].captureToImage().toPixelMap()
        val lostRow = rows[1].captureToImage().toPixelMap()
        assertTrue("a kept card wears the gold check", holds(savedRow, gold))
        assertFalse("and no warning", holds(savedRow, error))
        assertTrue("what Hermes did not keep wears the warning", holds(lostRow, error))
        assertFalse("and not the gold check", holds(lostRow, gold))
        // The one line about the card, and the reason under it.
        compose.onNodeWithText(notSavedLine).assertIsDisplayed()
        compose.onNodeWithText("Its time had passed, or Hermes refused it.").assertIsDisplayed()
        compose.onAllNodesWithText(notSaved).assertCountEquals(0)
        assertEquals("one line about the card", 1, compose.onAllNodesWithText(notSavedLine).fetchSemanticsNodes().size)
    }

    private fun distance(a: Color, b: Color) = (kotlin.math.abs(a.red - b.red) + kotlin.math.abs(a.green - b.green) + kotlin.math.abs(a.blue - b.blue)) * 255f

    /** Whether any pixel of a drawn row is this colour (a solid icon centre survives the anti-aliasing around it), give or take a shade. */
    private fun holds(pixels: androidx.compose.ui.graphics.PixelMap, colour: Color): Boolean {
        for (x in 0 until pixels.width) for (y in 0 until pixels.height) {
            val pixel = pixels[x, y]
            if (distance(pixel, colour) <= 12f && pixel.alpha > .9f) return true
        }
        return false
    }

    // ---- the whole chat: the tap, the line, the reopen, and the place -------------------------------------------

    private fun withFixture(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = true }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val cacheScopes = listOf(scope, fixture.scope.session("chat-b"))
        val cacheKinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a",
            "live:runtime-chat-b", "live:chat-b", dev.hermes.android.LEARNING_NOTES_KIND)
        val cacheEntries = cacheScopes.flatMap { savedScope -> cacheKinds.map { savedScope to it } }
        val priorCache = runBlocking { cacheEntries.associateWith { (savedScope, kind) -> app.cache.read(savedScope, kind) } }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                cacheEntries.forEach { (savedScope, kind) -> app.cache.delete(savedScope, kind) }
            }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Schedules", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { rendered.value?.let { current -> ChatScreen(current) } } } }
            block(vm, fixture)
        } finally {
            fixture.releasePromptAcknowledgement()
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                cacheEntries.forEach { entry -> priorCache[entry]?.let { app.cache.write(entry.first, entry.second, it, true) } ?: app.cache.delete(entry.first, entry.second) }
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

    private fun inTranscript(text: String) = hasText(text) and hasAnyAncestor(hasTestTag("conversation-transcript"))

    private fun bounds(what: String) = compose.onAllNodes(inTranscript(what), useUnmergedTree = true).fetchSemanticsNodes().let { nodes ->
        assertTrue("$what stands once, not ${nodes.size} times", nodes.size <= 1)
        nodes.singleOrNull()?.boundsInRoot
    }

    private fun assertUnderTheReply(phase: String, durationMs: Long) {
        compose.waitUntil(15_000) { bounds(notSavedLine) != null && bounds(replyWords) != null }
        val until = android.os.SystemClock.elapsedRealtime() + durationMs
        var samples = 0
        do {
            val receipt = bounds(notSavedLine)
            val reply = bounds(replyWords)
            if (receipt != null && reply != null) {
                samples++
                assertTrue("$phase: receipt top ${receipt.top} stands under the reply ending at ${reply.bottom}", receipt.top >= reply.bottom - 1f)
            }
            Thread.sleep(16)
        } while (android.os.SystemClock.elapsedRealtime() < until)
        assertTrue("$phase: sampled at least one layout with both rows", samples > 0)
    }

    /**
     * The chat's one line: Hermes' card is tapped Allow once while the reply still streams, and its own line takes the receipt's words and icon in
     * place. It says the same after a reopen, and its top never enters the reply's words from the answer to 500 ms after the turn ended.
     */
    @Test fun theLineAfterAllowOnceSaysNotSavedAndStillDoesAfterTheChatIsReopened() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val prompt = "Schedule Lime for tomorrow"
        compose.onNodeWithTag("message-input").performTextInput(prompt)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
        val submit = fixture.requests.last { it.string("method") == "prompt.submit" }
        fixture.savePhoneSend("chat-a", submit.getJSONObject("params").getString("submission_id"))
        val rows = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        rows.getJSONObject(rows.length() - 1).put("text", prompt).put("timestamp", System.currentTimeMillis() / 1000.0)
        val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
        runBlocking(kotlinx.coroutines.Dispatchers.Main) { vm.renderSessionForTest(snapshot, fixture.scope.session("chat-a")) }
        fixture.emitNativeEvent("message.delta", json("text" to replyWords))
        compose.waitUntil(15_000) { vm.chat.value.liveText.contains(replyWords) }
        val asked = json("request_id" to "wire-lime", "approval_kind" to "schedule", "description" to "Schedule \"Lime\": every day at 8",
            "choices" to JSONArray().put("once").put("deny"),
            "jobs" to JSONArray().put(json("index" to 1, "name" to "Lime", "summary" to "Every day at 8")))
        fixture.emitNativeServerRequest("approval", "wire-lime", asked)
        compose.waitUntil(15_000) { vm.chat.value.approval?.string("approval_id") == "wire-lime" }
        CardMoveProbe.answerWhenSettled(compose, "Allow once") { fixture.nativeServerResponses.any { it.string("id") == "wire-lime" } }
        compose.waitUntil(15_000) { vm.chat.value.approval == null }
        // Hermes' own frames, in the order its gateway prints them: the twin first, then the status kind the app keeps.
        compose.waitUntil(15_000) { vm.chat.value.learningNotes.any { it.id == "approval-receipt:wire-lime" } }
        fixture.emitNativeEvent("agent.print", json("text" to notSaved))
        fixture.emitNativeEvent("status.update", json("kind" to "schedule_outcome", "text" to notSaved))
        compose.waitUntil(15_000) { vm.chat.value.learningNotes.any { it.detail.string("outcome") == notSaved } }
        // The one line, in the app's own short words, with the reason under it, and nothing left over as a status.
        compose.waitUntil(15_000) { bounds(notSavedLine) != null }
        compose.onAllNodesWithText(notSavedLine).assertCountEquals(1)
        compose.onNodeWithText("Its time had passed, or Hermes refused it.").assertIsDisplayed()
        compose.onAllNodesWithText(notSaved).assertCountEquals(0)
        assertTrue("no status line about the card: ${vm.chat.value.status}", vm.chat.value.status in setOf("", "Responding"))
        assertTrue("the first samples belong to the live reply", vm.chat.value.streamId.isNotBlank())
        compose.onNode(inTranscript(replyWords) and hasAnyAncestor(hasTestTag("live-reply")), useUnmergedTree = true).assertIsDisplayed()
        assertUnderTheReply("live", 500)
        // A canonical completion proves the saved prompt and reply belong to this admission.
        fixture.endOwnTurn("chat-a", prompt, replyWords)
        compose.waitUntil(30_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.role == "assistant" && it.text == replyWords } }
        assertUnderTheReply("saved", 500)
        compose.onAllNodesWithText(notSavedLine).assertCountEquals(1)
        // Leaving the chat and coming back draws the same one line from the chat's own cache.
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        compose.waitUntil(15_000) { bounds(notSavedLine) != null }
        compose.onAllNodesWithText(notSavedLine).assertCountEquals(1)
        compose.onAllNodesWithText("Allowed once · \"Lime\"").assertCountEquals(0)
        compose.onNodeWithText("Its time had passed, or Hermes refused it.").assertIsDisplayed()
    }
}
