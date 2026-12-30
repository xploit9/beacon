package dev.hermes.android

import java.util.concurrent.atomic.AtomicInteger
import androidx.test.platform.app.InstrumentationRegistry
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.isNotSelected
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.*
import dev.hermes.android.data.AuthStore
import dev.hermes.android.data.DEVICE_REMOVED_ERROR
import dev.hermes.android.data.SIGN_IN_EXPIRED_ERROR
import dev.hermes.android.data.needsSignIn
import dev.hermes.android.data.screenRequest
import dev.hermes.android.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class NativeApprovalMenuUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(
        content: @Composable (BeaconViewModel) -> Unit = { NativeApprovalMenu(it, enabled = true) },
        prepare: (BeaconViewModel, NativeExperienceFixture) -> Unit = { _, _ -> },
        owner: String = "synthetic-owner",
        beforeStart: (NativeExperienceFixture) -> Unit = {},
        block: (BeaconViewModel, NativeExperienceFixture) -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        val store = ViewModelStore()
        val fixture = NativeExperienceFixture(owner)
        runBlocking { app.auth.persist(fixture.client.auth) }
        lateinit var vm: BeaconViewModel
        try {
            beforeStart(fixture)
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            diagnosticVm = vm; diagnosticFixture = fixture
            recordSheets(vm)
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = fixture.scope.origin, profile = fixture.scope.profile, authenticated = true,
                    owner = fixture.scope.owner, connected = true, restoringSession = false,
                    bootstrap = json("voice" to json("available" to false)),
                    sessions = fixture.sessions.keys.sorted().map(fixture::snapshot),
                )
                val snapshot = fixture.snapshot("chat-a")
                flow<ChatState>(vm, "_chat").value = ChatState(
                    sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") },
                )
            }
            compose.runOnIdle { prepare(vm, fixture) }
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { content(vm) } } }
            block(vm, fixture)
        } finally {
            fixture.releaseHistoryList.countDown()
            fixture.releaseReasoningOptions.countDown()
            fixture.releaseCreateAcknowledgement()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking {
                app.preferences.edit { prior[originKey]?.let { value -> it[originKey] = value } ?: it.remove(originKey) }
                app.auth.remove(fixture.scope.origin)
            }
        }
    }

    private var diagnosticVm: BeaconViewModel? = null
    private var diagnosticFixture: NativeExperienceFixture? = null
    private val sheetTrail = java.util.concurrent.ConcurrentLinkedQueue<String>()
    /** The sheet's own history: an open the screen never drew still leaves its name here, so a red says whether the tap arrived at all. */
    private fun recordSheets(vm: BeaconViewModel) {
        sheetTrail.clear()
        vm.viewModelScope.launch(Dispatchers.Unconfined) { vm.catalog.collect { sheetTrail += if (it.isBlank()) "closed" else it } }
    }
    private fun await(condition: () -> Boolean) = AwaitDiagnostics.await(compose, { waitState() }, condition)
    /** What a timed-out wait reports about the case: the chat, the sheet, the notice and the last calls Hermes (the fixture) received. */
    private fun waitState(): String {
        val vm = diagnosticVm ?: return "no case running"
        val chat = vm.chat.value; val ui = vm.ui.value
        // The notification poll asks every few milliseconds here and would push out every call the case is about.
        val now = System.currentTimeMillis()
        val calls = diagnosticFixture?.requests?.toList().orEmpty().filterNot { it.string("path").endsWith("/notifications/events") }.takeLast(16)
            .joinToString { "${it.string("method")} ${it.string("path")}".trim() + it.optLong("at").let { at -> if (at > 0) " -${now - at}ms" else "" } }
        val log = dev.hermes.android.data.AppLog.snapshot().takeLast(6).map { "-${now - it.at}ms ${it.event} ${it.detail.take(120)}" }
        // A sheet that never opened leaves the wait with nothing to look at, so the picker's own state is part of the report.
        val picker = vm.data.value["picker:reasoning"]
        val running = vm.refreshing.value.sorted()
        val loaded = vm.data.value.keys.sorted()
        val reasoningReads = diagnosticFixture?.requests?.filter {
            it.string("path") == "/api/plugins/beacon/admin/model-capabilities" ||
                it.string("method") in setOf("config.get", "config.set") && it.optJSONObject("params")?.string("key") == "reasoning"
        }?.takeLast(12)?.joinToString {
            if (it.has("path")) "${it.string("method")} ${it.string("path")}?${it.string("query")}"
            else "${it.string("method")} ${it.optJSONObject("params")}"
        }.orEmpty()
        // A frame the app never acts on is either unheard or unwanted: the socket that carries it and the one the app reads are both here, with the
        // chat's own level, model and kept-level state (`NativeApprovalMenuUiTest`'s speed-config cases are decided on exactly those).
        val wire = diagnosticFixture?.let { fixture ->
            " emit_socket=${fixture.emitSocketForReport()} collector_socket=${fixture.liveCollectorSocketId}" +
                " streams=${fixture.streamSubscriptions.get()} collectors=${fixture.liveCollectorSubscriptions.get()}" +
                " routed=${fixture.liveRoutedToCollector()} wire=${fixture.nativeSocketMethods.takeLast(10)}"
        }.orEmpty()
        // Every saved level this phone holds for the account, request and all: a level a later case shows without reading it is one of these.
        val saved = diagnosticFixture?.let { fixture ->
            runCatching {
                vm.screens.latest(fixture.scope).filter { it.key == "picker:reasoning" }.map { entry ->
                    "${entry.request.takeLast(48)}=${entry.value.opt("value")}${if (entry.value.has("options")) "+${entry.value.getJSONArray("options")}" else ""}${if (entry.value.has("_error")) "!error" else ""}"
                }
            }.getOrElse { listOf("unreadable: ${it.message}") }
        }.orEmpty()
        return "chat=${chat.sessionId} streamId='${chat.streamId}' status='${chat.status}' ready=${chat.projectionReady} level='${chat.sessionReasoningEffort}'" +
            " rawLevel='${chat.raw.opt("reasoning_effort")}' model='${chat.raw.string("model")}' deferred=${vm.reasoningDeferred.value}" +
            " pickError='${vm.reasoningPickError.value}'; notice='${ui.notice}' error='${ui.error}'; " +
            "catalog='${vm.catalog.value}' sheets=${sheetTrail.toList().takeLast(6)} modelSaving='${vm.modelSaving.value}' pending=${vm.conversationPending.value.map { it.substringAfterLast('|') }} reasoningSaving=${vm.reasoningSaving.value} refreshing=$running reasoning=$picker data=$loaded; saved: $saved; last calls: $calls; app log: $log; reasoning reads: $reasoningReads; wire:$wire"
    }
    /** High picked while Chat A replies, Chat B opened and Chat A again before the reply ends, and Hermes read once more. Returns the level Hermes runs. */
    private fun keptPickThenBackFromAnotherChat(vm: BeaconViewModel, fixture: NativeExperienceFixture): String {
        compose.runOnIdle { vm.openById("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        val committed = vm.chat.value.sessionReasoningEffort
        assertTrue("the chat shows the level Hermes runs before the pick: '$committed'", committed.isNotBlank() && committed != "high")
        fixture.deferNextReasoningPick = true
        compose.runOnIdle { vm.setReasoning("high") }
        await { vm.reasoningDeferred.value && !vm.reasoningSaving.value }
        compose.runOnIdle { vm.openById("chat-b") }
        runBlocking { vm.awaitSelection() }
        val collectors = fixture.liveCollectorSubscriptions.get()
        compose.runOnIdle { vm.openById("chat-a") }
        runBlocking { vm.awaitSelection() }
        compose.waitUntil(20_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > collectors }
        // The read the return makes, forced to land while Hermes still names the running level.
        refreshEffort(vm)
        return committed
    }

    /** A live read names the provider as `model_provider`; [stored] is Hermes' stored row of a chat no runtime was saved with, which names none. */
    /** The level the render left, read before any read it starts can answer. */
    private fun renderRow(vm: BeaconViewModel, fixture: NativeExperienceFixture, stored: Boolean = false, id: String = "chat-a"): String {
        val row = fixture.snapshot(id).apply {
            remove("runtime_session_id"); put("profile", fixture.scope.profile)
            if (stored) remove("provider") else put("model_provider", getString("provider"))
        }
        val level = runBlocking(Dispatchers.Main) { vm.renderSessionForTest(row, fixture.scope.session(id)); vm.chat.value.sessionReasoningEffort }
        compose.waitForIdle()
        return level
    }

    /**
     * Row 489: a level picked before the chat's provider is known stays on the chip when the provider arrives over an older answer saved
     * under that name: with the pick still on its way (chat-a), and answered (chat-b).
     */
    @Test fun aLevelPickedBeforeTheProviderIsKnownStaysWhenItArrives() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture ->
            fixture.canonicalAuthority = true
            for (id in listOf("chat-a", "chat-b")) fixture.sessions.getValue(id).getJSONObject("info").remove("provider")
        },
    ) { vm, fixture ->
        for (id in listOf("chat-a", "chat-b")) {
            val held = id == "chat-a"
            compose.runOnIdle { vm.openById(id) }
            runBlocking { vm.awaitSelection() }
            await { vm.chat.value.sessionId == id && vm.data.value["picker:reasoning"]?.string("value") == "medium" }
            val info = fixture.sessions.getValue(id).getJSONObject("info")
            // Saved under the provider's name by an earlier visit, before this pick.
            val named = mapOf("session_id" to id, "model" to info.getString("model"), "provider" to "fixture")
            compose.runOnIdle { vm.screens.set(fixture.scope, "picker:reasoning", json("value" to "low", "options" to "saved"), screenRequest("/api/reasoning", named)) }
            if (held) fixture.holdNextReasoningRead.set(true)
            compose.runOnIdle { vm.setReasoning("high") }
            if (held) await { fixture.reasoningReadHeld.count == 0L }
            else await { !vm.reasoningSaving.value }
            info.put("provider", "fixture")
            assertEquals("$id: the provider arrives and the pick stays", "high", renderRow(vm, fixture, id = id))
            if (held) {
                fixture.releaseHeldOnly()
                await { !vm.reasoningSaving.value }
                assertEquals("answered", "high", vm.chat.value.sessionReasoningEffort)
                assertEquals("and saved under the provider's name", "high", renderRow(vm, fixture, id = id))
            }
            val kept = compose.runOnIdle { vm.screens.exact(fixture.scope, "picker:reasoning", screenRequest("/api/reasoning", named)) }
            assertTrue("$id: the choices saved under that name stay", kept!!.value.has("options"))
        }
    }

    /** Row 489: a row that names no provider takes the newest level of its chat and model, also one saved under the provider's name. */
    @Test fun aRowWithoutAProviderShowsTheNewestSavedLevel() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture ->
            fixture.canonicalAuthority = true
            fixture.sessions.getValue("chat-a").getJSONObject("info").remove("provider")
        },
    ) { vm, fixture ->
        compose.runOnIdle { vm.openById("chat-a") }
        runBlocking { vm.awaitSelection() }
        await { vm.chat.value.sessionId == "chat-a" && vm.data.value["picker:reasoning"]?.string("value") == "medium" }
        val named = mapOf("session_id" to "chat-a", "model" to fixture.sessions.getValue("chat-a").getJSONObject("info").getString("model"), "provider" to "fixture")
        compose.runOnIdle { vm.screens.set(fixture.scope, "picker:reasoning", json("value" to "high"), screenRequest("/api/reasoning", named)) }
        assertEquals("high", renderRow(vm, fixture, stored = true))
    }

    /** Row 489: during a reply, once a newer level is picked the older one is never shown again, and a refused one goes back to the kept one. */
    @Test fun aNewerPickIsNeverReplacedByTheOlderOneDuringAReply() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        val committed = vm.chat.value.sessionReasoningEffort
        fun writes() = fixture.requests.count { it.string("method") == "session.mutate" && it.optJSONObject("params")?.string("operation") == "reasoning" }
        val levels = java.util.concurrent.CopyOnWriteArrayList<String>()
        var watch: Job? = null
        fixture.deferNextReasoningPick = true
        fixture.holdNextReasoningRead.set(true)
        compose.runOnIdle { vm.setReasoning("low") }
        await { fixture.reasoningReadHeld.count == 0L }
        compose.runOnIdle {
            vm.setReasoning("high")
            watch = CoroutineScope(Dispatchers.Main.immediate).launch { vm.chat.collect { levels += it.sessionReasoningEffort } }
        }
        // The first is answered, kept for the next reply, while the second is still on its way.
        fixture.deferNextReasoningPick = true
        fixture.holdNextReasoningRead.set(true)
        fixture.releaseHeldOnly()
        await { writes() == 2 && !fixture.holdNextReasoningRead.get() && vm.reasoningDeferred.value }
        fixture.emitNativeEvent("message.delta", json("text" to "more of the reply"))
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("more of the reply", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("a row keeps the newer pick", "high", renderRow(vm, fixture))
        fixture.releaseHeldOnly()
        await { !vm.reasoningSaving.value }
        assertEquals("high", vm.chat.value.sessionReasoningEffort)
        assertFalse("the first pick is never shown again: $levels", "low" in levels)
        compose.runOnIdle { levels.clear() }
        val request = effortRequest(vm)
        val before = vm.screens.exact(fixture.scope, "picker:reasoning", request)
        fixture.failNextReasoningUpdate = 4001 to "not_found"
        compose.runOnIdle { vm.setReasoning("xhigh") }
        await { !vm.reasoningSaving.value && vm.reasoningPickError.value.isNotBlank() }
        // The level is read back after a refusal, and Hermes names the running one: looked at once that answer has landed.
        await { vm.screens.exact(fixture.scope, "picker:reasoning", request) !== before }
        compose.waitForIdle()
        assertTrue("Hermes still keeps the earlier pick", vm.reasoningDeferred.value)
        assertEquals("a refused newer pick goes back to the kept one", "high", vm.chat.value.sessionReasoningEffort)
        assertFalse("and never to the level from before both: $levels", committed in levels)
        watch?.cancel()
    }

    /** Row 489: a level kept for the next reply is the chat's level through every read, also after the chat was left. */
    @Test fun aKeptLevelIsStillTheChatsLevelAfterAnotherChat() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        keptPickThenBackFromAnotherChat(vm, fixture)
        assertEquals("the kept level is shown after the return", "high", vm.chat.value.sessionReasoningEffort)
        assertTrue("with its mark", vm.reasoningDeferred.value)
        fixture.commitDeferredPicks()
        // A render that still holds the pick settles it from Hermes' row; the one after it has only the saved answer to go by.
        renderRow(vm, fixture)
        await { !vm.reasoningDeferred.value }
        renderRow(vm, fixture)
        assertEquals("the level that applied stays", "high", vm.chat.value.sessionReasoningEffort)
    }

    @Test fun aLevelRefusedAfterAnotherChatDoesNotComeBack() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        val committed = keptPickThenBackFromAnotherChat(vm, fixture)
        val reads = reasoningReads(fixture)
        fixture.refuseDeferredPicks()
        await { reasoningReads(fixture) > reads }
        // As in aRefusedKeptReasoningPickDropsItsMarkAtHermesOwnNextFrame: the next reply's stream carries Hermes' next word for the chat.
        fixture.setCanonicalAdmission(fixture.latestCanonicalAdmission(), "terminal", "completed")
        compose.waitForIdle()
        await { vm.conversationPending.value.isEmpty() }
        val collectors = fixture.liveCollectorSubscriptions.get()
        compose.runOnIdle {
            vm.composer(TextFieldValue("The reply the refused level waited for"))
            vm.send()
        }
        compose.waitUntil(20_000) { fixture.liveCollectorSubscriptions.get() > collectors && vm.chat.value.streamId.isNotBlank() }
        fixture.emitNativeEvent("session.info", fixture.sessions.getValue("chat-a").getJSONObject("info").copy())
        await { !vm.reasoningDeferred.value && vm.reasoningPickError.value.isNotBlank() }
        await { vm.data.value["picker:reasoning"]?.string("value") == committed }
        renderRow(vm, fixture)
        assertEquals("the refused level does not come back", committed, vm.chat.value.sessionReasoningEffort)
    }

    /** A refused kept level is saved at once: a render before any read does not bring it back. */
    @Test fun aRefusedKeptLevelIsNotBroughtBackByARender() {
        val dark = androidx.compose.runtime.mutableStateOf(true)
        withFixture(content = { BeaconTheme(dark = dark.value) { ChatScreen(it) } }, prepare = { _, fixture -> fixture.canonicalAuthority = true }) { vm, fixture ->
            compose.runOnIdle { vm.openById("chat-a") }
            runBlocking { vm.awaitSelection() }
            startFollowedTurn(vm, fixture)
            val committed = vm.chat.value.sessionReasoningEffort
            assertTrue("the chat shows the level Hermes runs before the pick: '$committed'", committed.isNotBlank() && committed != "high")
            fixture.deferNextReasoningPick = true
            compose.runOnIdle { vm.setReasoning("high") }
            await { vm.reasoningDeferred.value && !vm.reasoningSaving.value }
            // Any read from here on is held: only what the phone saved itself can be drawn.
            fixture.holdNextReasoningRead.set(true)
            fixture.emitNativeEvent("session.updated", json("operation" to "reasoning", "status" to "refused", "effort" to committed, "reason" to "synthetic"))
            await { !vm.reasoningDeferred.value }
            assertEquals("the refusal shows the level Hermes runs", committed, vm.chat.value.sessionReasoningEffort)
            renderRow(vm, fixture)
            assertEquals("the refused level does not come back", committed, vm.chat.value.sessionReasoningEffort)

            // Row 489: the chip after the refusal, in both looks. A screenshot can lag a look change by a frame or two.
            val shots = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "chat-489").apply { mkdirs() }
            for ((name, isDark) in listOf("dark" to true, "light" to false)) {
                dark.value = isDark
                compose.waitForIdle()
                Thread.sleep(700)
                val bitmap = requireNotNull(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
                java.io.File(shots, "refused-$name.png").outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                bitmap.recycle()
            }
        }
    }

    @Test fun aRefusedLevelsLineStaysWithItsChat() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.openById("chat-a") }
        runBlocking { vm.awaitSelection() }
        fixture.failNextReasoningUpdate = 4001 to "not_found"
        val target = if (vm.chat.value.sessionReasoningEffort == "high") "low" else "high"
        compose.runOnIdle { vm.setReasoning(target) }
        await { vm.reasoningPickError.value.isNotBlank() }
        compose.runOnIdle { vm.openById("chat-b") }
        runBlocking { vm.awaitSelection() }
        assertEquals("the next chat has no line of Chat A's", "", vm.reasoningPickError.value)
    }

    /** Row 489: Hermes' frame names the new level. Asked, it still answers the old one, as it answers a messenger chat with the profile's level. */
    @Test fun aLevelChangedElsewhereStaysWithoutAskingHermes() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.openById("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        val before = vm.chat.value.sessionReasoningEffort
        val changed = if (before == "high") "low" else "high"
        val info = fixture.sessions.getValue("chat-a").getJSONObject("info").copy().put("reasoning_effort", changed)
        val reads = reasoningReads(fixture)
        fixture.emitNativeEvent("session.info", info.copy())
        await { vm.chat.value.sessionReasoningEffort == changed && vm.data.value["picker:reasoning"]?.string("value") == changed }
        fixture.emitNativeEvent("session.info", info.copy().put("title", "Renamed on the PC"))
        await { vm.chat.value.title == "Renamed on the PC" }
        compose.waitForIdle()
        Thread.sleep(500)
        assertEquals("Hermes is not asked", reads, reasoningReads(fixture))
        renderRow(vm, fixture)
        assertEquals("the new level stays", changed, vm.chat.value.sessionReasoningEffort)
        renderRow(vm, fixture, stored = true)
        assertEquals("and over a stored row without a provider", changed, vm.chat.value.sessionReasoningEffort)
        fixture.emitNativeEvent("session.info", info.copy().put("model", "another-model").apply { remove("provider") })
        await { vm.chat.value.raw.optString("model") == "another-model" }
        assertEquals("another model keeps no provider: sends carry it", "", vm.chat.value.raw.optString("model_provider"))
    }

    private fun open(vm: BeaconViewModel) {
        compose.onNodeWithTag("composer-approvals").performClick()
        await { vm.data.value["picker:approvals"]?.string("session_id") == vm.chat.value.sessionId && "picker:approvals" !in vm.refreshing.value }
    }

    private fun modelRows() = json("groups" to JSONArray()
        .put(json("provider_id" to "other", "provider" to "Other provider", "models" to JSONArray().put(json("id" to "other-id", "label" to "Other model"))))
        .put(json("provider_id" to "fixture", "provider" to "Current provider", "models" to JSONArray()
            .put(json("id" to "synthetic-model", "label" to "synthetic-model"))
            .put(json("id" to "other-model", "label" to "Other choice")))))

    /** Checked, failed, asked again and answered: the title changes its words, and no row or edge moves. */
    @Test fun theApprovalsMenuStandsStillThroughAFailedRead() = withFixture { vm, fixture ->
        open(vm)
        fun places() = listOf("approvals-menu", "approval-ask", "approval-yolo").map { compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot }
        compose.runOnIdle { vm.storeData("picker:approvals", JSONObject()); vm.storeData("profile:approvals", JSONObject()) }
        await { compose.onAllNodesWithText("Couldn't load approvals").fetchSemanticsNodes().isNotEmpty() }
        val failed = places()
        fixture.holdNextApprovalModeRead = true
        compose.onNodeWithText("Couldn't load approvals").performClick()
        await { fixture.approvalModeReadHeld.count == 0L }
        compose.runOnIdle { vm.storeData("picker:approvals", JSONObject()) }
        await { compose.onAllNodesWithText("Checking…").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("while it is read again", failed, places())
        fixture.releaseCreateAcknowledgement()
        await { compose.onAllNodesWithText("Approvals in this chat").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("with the answer", failed, places())
    }

    @Test fun oneTapSetsYoloAndAskFirstOnlyClearsThisChatsBypass() = withFixture { vm, fixture ->
        open(vm)
        compose.onNodeWithText("Ask before actions", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Ask for risky ones", useUnmergedTree = true).assertIsDisplayed()
        // The chat menu only changes this chat: no profile-wide shortcuts in it.
        compose.onNodeWithText("Profile default", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Change for all chats").assertDoesNotExist()
        compose.onNodeWithText("Allowed toolsets").assertDoesNotExist()
        compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        await { vm.data.value["picker:approvals"]?.optBoolean("session_bypass") == true && vm.conversationPending.value.isEmpty() && "picker:approvals" !in vm.refreshing.value }
        compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
        open(vm)
        compose.onNodeWithTag("approval-yolo", useUnmergedTree = true).performScrollTo().assert(isSelected()).assert(hasAnyDescendant(hasContentDescription("Selected")))
        compose.onNodeWithTag("approval-ask").performScrollTo().performClick()
        await { vm.data.value["picker:approvals"]?.let { it.optBoolean("session_status_known") && !it.optBoolean("session_bypass") } == true }
        val writes = fixture.requests.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
        assertEquals(listOf("1", "0"), writes.map { it.string("value") })
        assertTrue(writes.all { it.string("key") == "yolo" && it.string("scope") == "session" && it.string("session_id") == "runtime-chat-a" })
        assertEquals("manual", fixture.approvalMode)
        compose.onNodeWithContentDescription("Approvals: Ask for risky ones").assertIsDisplayed()
    }

    // Live 2026-10-26: enabling YOLO in a just-created chat showed "Approvals: Unknown" for about 5 s while Hermes saved it.
    @Test fun enablingYoloShowsYoloAtOnceInsteadOfUnknownWhileItSaves() = withFixture { vm, fixture ->
        open(vm)
        fixture.holdConfigAcknowledgement = true
        compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        await { vm.conversationPending.value.isNotEmpty() }
        compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
        compose.onNodeWithContentDescription("Approvals: Unknown").assertDoesNotExist()
        fixture.releaseCreateAcknowledgement()
        await { vm.data.value["picker:approvals"]?.optBoolean("session_bypass") == true && vm.conversationPending.value.isEmpty() && "picker:approvals" !in vm.refreshing.value }
        compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
    }

    @Test fun newestApprovalTapWinsWhileTheFirstSaveIsHeld() = withFixture { vm, fixture ->
        open(vm)
        fixture.holdConfigAcknowledgement = true
        compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        await { vm.conversationPending.value.isNotEmpty() && fixture.requests.count { it.string("method") == "config.set" } == 1 }
        compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
        compose.onNodeWithTag("composer-approvals").performClick()
        await { compose.onAllNodesWithTag("approval-ask").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("approval-ask").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Approvals: Ask for risky ones").assertIsDisplayed()
        fixture.releaseCreateAcknowledgement()
        await { fixture.requests.count { it.string("method") == "config.set" } == 2 && vm.conversationPending.value.isEmpty() && vm.data.value["picker:approvals"]?.optBoolean("session_bypass") == false && "picker:approvals" !in vm.refreshing.value }
        val writes = fixture.requests.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
        assertEquals(listOf("1", "0"), writes.map { it.string("value") })
        assertTrue(writes.all { it.string("key") == "yolo" && it.string("scope") == "session" })
        compose.onNodeWithContentDescription("Approvals: Ask for risky ones").assertIsDisplayed()
    }

    @Test fun profileOffIsHonestAndHasNoChatOffChoice() = withFixture(prepare = { _, fixture -> fixture.approvalMode = "off" }) { vm, fixture ->
        open(vm)
        compose.onNodeWithText("Approvals are off").assertIsDisplayed()
        compose.onNodeWithTag("approval-yolo").assertDoesNotExist()
        compose.onNodeWithTag("approval-ask").assertDoesNotExist()
        compose.onNodeWithTag("approval-mode-off").assertDoesNotExist()
        assertTrue(fixture.requests.none { it.string("method") == "config.set" })
    }

    @Test fun autoLoadsBeforeTheMenuIsOpenedInsteadOfDefaultingToManual() = withFixture(prepare = { _, fixture -> fixture.approvalMode = "smart" }) { vm, fixture ->
        await { vm.data.value["picker:approvals"]?.string("profile_mode") == "smart" }
        compose.onNodeWithContentDescription("Approvals: Hermes decides").assertIsDisplayed()
        open(vm)
        compose.onNodeWithText("Hermes decides", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Ask only for risky actions", useUnmergedTree = true).assertDoesNotExist()
        val resumes = fixture.requests.filter { it.string("method") == "session.resume" }
        assertTrue(resumes.isNotEmpty() && resumes.all { it.getJSONObject("params").optBoolean("lazy") && it.getJSONObject("params").optBoolean("omit_messages") })
    }

    @Test fun passiveHistoryDoesNotResumeToPaintTheApprovalShield() = withFixture(prepare = { vm, _ ->
        flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().apply { remove("runtime_session_id") })
    }) { vm, fixture ->
        // A browsed chat shows its own saved choice (not YOLO), so the shield shows the profile's mode instead of Unknown.
        await { vm.data.value["picker:approvals"]?.string("profile_mode") == "manual" }
        compose.onNodeWithContentDescription("Approvals: Ask for risky ones").assertIsDisplayed()
        assertTrue("Browsing never resumes, creates or sends", fixture.requests.none {
            it.string("method") in setOf("session.resume", "session.history", "session.create", "prompt.submit")
        })
    }

    @Test fun largePhotoHistoryReachesTheRealWatcherAndReconcilesTheStartupRace() = withFixture(prepare = { vm, fixture ->
        flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().apply { remove("runtime_session_id") })
        val image = "data:image/jpeg;base64," + "A".repeat(12 * 1024 * 1024)
        val messages = JSONArray((1..3).map { i -> json("id" to 100 + i, "role" to "user", "content" to JSONArray()
            .put(json("type" to "text", "text" to "Photo $i\n@image:/workspace/photo-$i.jpg"))
            .put(json("type" to "image_url", "image_url" to json("url" to image)))) })
        val storedBytes = (0 until messages.length()).sumOf { messages.getJSONObject(it).toString().toByteArray().size.toLong() }
        assertTrue(storedBytes > 32L * 1024 * 1024)
        fixture.sessions.getValue("chat-b").put("messages", messages)
        (1..3).forEach { fixture.downloads["/workspace/photo-$it.jpg"] = byteArrayOf(it.toByte()) }
        fixture.afterNextHistoryPage = { messages.put(json("id" to 104, "role" to "assistant", "content" to "Arrived before watcher startup")) }
    }) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.messages.size == 3 && vm.chat.value.projectionReady }
        assertTrue(vm.chat.value.messages.first().text.contains("Photo 1"))
        assertTrue(vm.chat.value.raw.toString().length < 10_000)
        val receipt = vm.chat.value.messages.first().attachments.single()
        val reference = resolveAttachmentReference(receipt, fixture.scope.session("chat-b")) as NativeReference.HistoryImage
        assertEquals("chat-b", reference.sessionId)
        assertEquals(101L, reference.rowId)
        assertEquals(0, reference.imageIndex)
        val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        await { (watcher.get(vm) as? kotlinx.coroutines.Job)?.isActive == true }
        assertTrue("The actual selectSession chain must reach watchSession", (watcher.get(vm) as kotlinx.coroutines.Job).isActive)
        compose.waitUntil(25_000) { vm.chat.value.messages.any { it.text == "Arrived before watcher startup" } }
        assertEquals(4, vm.chat.value.messages.size)
        assertTrue(fixture.requests.none { it.string("method") in setOf("session.resume", "session.create", "prompt.submit") })
        assertEquals(500, vm.chat.value.raw.optInt("history_limit"))
        val history = fixture.sessions.getValue("chat-b").getJSONArray("messages")
        assertEquals(listOf(101L, 102L, 103L, 104L), history.objects().map { it.optLong("id") })
        val saved = runBlocking { fixture.client.historyImage(reference) }
        assertTrue(history === fixture.sessions.getValue("chat-b").getJSONArray("messages"))
        assertEquals(listOf(101L, 102L, 103L, 104L), history.objects().map { it.optLong("id") })
        assertEquals(4, vm.chat.value.messages.size)
        assertTrue((watcher.get(vm) as kotlinx.coroutines.Job).isActive)
        assertEquals("image/jpeg", saved.mime)
        assertEquals(9 * 1024 * 1024, saved.bytes.size)
        assertTrue("All bytes match the stored Base64 A fixture", saved.bytes.all { it == 0.toByte() })
        val imageRequest = fixture.requests.last { it.string("path") == "/api/sessions/chat-b/messages/around" }
        assertEquals(fixture.scope.profile, imageRequest.string("profile"))
    }

    @Test fun cachedUploadKeepsSavedImagesAndFileLabelsThroughModelChangeAndReopen() =
        savedImagesSurviveModelChangeAndReopen(cachedUpload = true)

    @Test fun modelChangeKeepsCanonicalAndLegacySavedImagesWithoutUploadCache() =
        savedImagesSurviveModelChangeAndReopen(cachedUpload = false)

    private fun savedImagesSurviveModelChangeAndReopen(cachedUpload: Boolean) {
        val priorCache = linkedMapOf<Pair<Scope, String>, String?>()
        try {
            withFixture(content = {}) { vm, fixture ->
                val scope = fixture.scope.session("chat-b")
                val photoPath = "/workspace/camera.png"
                val filePath = "/workspace/notes.txt"
                val originalPhoto = byteArrayOf(1, 2, 3)
                val originalLegacy = byteArrayOf(4, 5, 6)
                val replacementPhoto = byteArrayOf(9, 8, 7)
                val fileBytes = "Saved ordinary file".toByteArray()
                // Which step of the test each recorded request came from (the index into fixture.requests where the step began), for the resume assertion below.
                val steps = mutableListOf<Pair<Int, String>>()
                fun step(name: String) { steps += fixture.requests.size to name }
                step("setup")
                val assistantModel = vm.preferences.value.assistantModel
                val assistantProvider = vm.preferences.value.assistantProvider
                val photoCaption = if (cachedUpload) "Original photo caption" else "Canonical photo\n@image:$photoPath\n[image]"
                val photoName = if (cachedUpload) "Original camera.png" else "camera.png"
                val cacheKeys = listOf(
                    fixture.scope to listOf("selected-session", "read-invalidated-at", "conversation-index", "phone-editors"),
                    fixture.scope.copy(profile = "", session = "") to listOf("screens"),
                    fixture.scope.session("chat-a") to listOf("session", "draft", "side-question", "pending", "client-created-shell"),
                    scope to listOf("session", "draft", "side-question", "pending", "client-created-shell", "attachments:201", "attachments:202", "attachments:203"),
                )
                runBlocking {
                    for ((cacheScope, keys) in cacheKeys) for (key in keys) {
                        priorCache[cacheScope to key] = app.cache.read(cacheScope, key)
                        app.cache.delete(cacheScope, key)
                    }
                    if (cachedUpload) app.cache.write(scope, "attachments:201", json(
                        "display_text" to photoCaption,
                        "attachments" to JSONArray().put(json("path" to photoPath, "name" to photoName, "mime" to "image/png")),
                    ).toString(), protected = true)
                    app.cache.write(scope, "attachments:203", json(
                        "display_text" to "Original file caption",
                        "attachments" to JSONArray().put(json("path" to filePath, "name" to "Original notes.txt", "mime" to "text/plain")),
                    ).toString(), protected = true)
                }
                fixture.sessions.getValue("chat-b").put("messages", JSONArray()
                    .put(json("id" to 201, "row_id" to 201, "role" to "user", "content" to JSONArray()
                        .put(json("type" to "text", "text" to "Canonical photo\n@image:$photoPath"))
                        .put(json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,AQID")))))
                    .put(json("id" to 202, "row_id" to 202, "role" to "user", "content" to JSONArray()
                        .put(json("type" to "text", "text" to "Legacy inline photo"))
                        .put(json("type" to "image_url", "image_url" to json("url" to "data:image/jpeg;base64,BAUG")))))
                    .put(json("id" to 203, "row_id" to 203, "role" to "user", "content" to "Server file caption")))
                fixture.downloads[photoPath] = replacementPhoto
                fixture.downloads[filePath] = fileBytes
                assertArrayEquals(replacementPhoto, runBlocking { fixture.client.bytes("/api/file/raw", mapOf("path" to photoPath, "session_id" to "chat-b")) })
                assertFalse(originalPhoto.contentEquals(replacementPhoto))

                fun assertSavedRows() {
                    val chat = vm.chat.value
                    assertTrue(chat.projectionReady)
                    assertEquals("chat-b", chat.sessionId)
                    assertEquals(listOf("201", "202", "203"), chat.messages.map { it.id })
                    assertTrue(chat.messages.all { it.sessionId == "chat-b" })
                    val filesBeforeImages = fixture.fileRequests.size
                    for ((index, original) in listOf(originalPhoto, originalLegacy).withIndex()) {
                        val row = chat.messages[index]
                        assertEquals("Saved image row ${row.id} keeps its attachment", 1, row.attachments.size)
                        val reference = resolveAttachmentReference(row.attachments.single(), scope)
                        assertEquals(NativeReference.HistoryImage("chat-b", 201L + index, 0), reference)
                        val saved = runBlocking { fixture.client.historyImage(reference as NativeReference.HistoryImage) }
                        assertArrayEquals(original, saved.bytes)
                        assertEquals(if (index == 0) "image/png" else "image/jpeg", saved.mime)
                    }
                    assertEquals("Saved images must never read mutable files", filesBeforeImages, fixture.fileRequests.size)
                    assertEquals(fixture.scope.profile, chat.raw.string("profile"))
                    assertTrue(chat.raw.toString().length < 10_000)
                    assertEquals(500, chat.raw.optInt("history_limit"))
                    assertEquals(photoCaption, chat.messages[0].text)
                    assertEquals(photoName, chat.messages[0].attachments.single().string("name"))
                    assertEquals("Legacy inline photo\n[image]", chat.messages[1].text)
                    assertEquals("Image 1", chat.messages[1].attachments.single().string("name"))
                    val file = chat.messages[2]
                    assertEquals("Original file caption", file.text)
                    assertEquals("Original notes.txt", file.attachments.single().string("name"))
                    val fileReference = resolveAttachmentReference(file.attachments.single(), scope)
                    assertEquals(NativeReference.LocalMedia(filePath, "chat-b", null, "/api/file/raw"), fileReference)
                    val local = fileReference as NativeReference.LocalMedia
                    assertArrayEquals(fileBytes, runBlocking { fixture.client.bytes(local.endpoint, local.query()) })
                }

                step("1 open chat-b (passive history)")
                compose.runOnIdle { vm.selectSession("chat-b") }
                await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && vm.chat.value.messages.map { it.id } == listOf("201", "202", "203") }
                assertSavedRows()
                assertTrue("Opening history is passive", fixture.requests.none { it.string("method") == "session.resume" })

                step("2 pick the model (config.set held)")
                fixture.holdConfigAcknowledgement = true
                compose.runOnIdle { vm.pickModel("other-model", "fixture") }
                await { fixture.requests.any { it.string("method") == "config.set" } && vm.modelSaving.value.isNotBlank() }
                assertEquals("fixture:other-model", vm.modelSaving.value)
                assertTrue("The actual model action remains pending", vm.conversationPending.value.isNotEmpty())
                step("3 config.set released")
                fixture.releaseCreateAcknowledgement()
                await { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() && vm.chat.value.raw.string("model") == "other-model" }
                assertEquals("fixture", vm.chat.value.raw.string("model_provider"))
                assertEquals("runtime-chat-b", vm.chat.value.raw.string("runtime_session_id"))
                assertEquals("chat-b", vm.chat.value.raw.string("stored_session_id"))
                assertSavedRows()

                step("4 open chat-a")
                compose.runOnIdle { vm.selectSession("chat-a") }
                await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.any { it.id == "10" } }
                step("5 open chat-b again")
                compose.runOnIdle { vm.selectSession("chat-b") }
                await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && vm.chat.value.raw.string("model") == "other-model" }
                assertSavedRows()
                val writes = fixture.requests.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
                assertEquals(1, writes.size)
                assertEquals("model", writes.single().string("key"))
                assertEquals("other-model --provider fixture", writes.single().string("value"))
                assertEquals("session", writes.single().string("scope"))
                assertEquals("runtime-chat-b", writes.single().string("session_id"))
                // Hermes keeps a pick that names its provider only on a built agent, so the chat's agent is started first.
                val sent = fixture.requests.toList()
                assertTrue(sent.take(sent.indexOfFirst { it.string("method") == "config.set" })
                    .any { it.string("method") == "approval.pending" && it.getJSONObject("params").string("session_id") == "runtime-chat-b" })
                assertEquals("synthetic-model", fixture.profileModel)
                assertEquals("medium", fixture.reasoningEffort)
                assertEquals("manual", fixture.approvalMode)
                assertEquals(assistantModel, vm.preferences.value.assistantModel)
                assertEquals(assistantProvider, vm.preferences.value.assistantProvider)
                assertEquals("synthetic-model", fixture.sessions.getValue("chat-a").getJSONObject("info").string("model"))
                step("6 final checks")
                val resumes = fixture.requests.filter { it.string("method") == "session.resume" }
                // Every session.resume the fixture recorded, with the step of the test it came from (a failure here must say which request broke the rule).
                val resumeLog = fixture.requests.toList().withIndex().filter { it.value.string("method") == "session.resume" }.joinToString("; ") { (index, request) ->
                    val p = request.getJSONObject("params")
                    "#$index step='${steps.lastOrNull { it.first <= index }?.second}' session_id=${p.opt("session_id")} inline_images=${p.opt("inline_images")} omit_messages=${p.opt("omit_messages")} params=$p"
                }
                assertTrue("The chat was resumed at least once. Recorded session.resume requests: [$resumeLog]", resumes.isNotEmpty())
                assertTrue("Every session.resume must be chat-b with inline_images=false and omit_messages=false. Recorded session.resume requests (cachedUpload=$cachedUpload): [$resumeLog]",
                    resumes.all { it.getJSONObject("params").let { p -> p.string("session_id") == "chat-b" && p.opt("inline_images") == false && p.opt("omit_messages") == false } })
                assertTrue(fixture.requests.filter { it.has("params") && it.string("method") != "client.capabilities" }.all { it.getJSONObject("params").string("profile") == scope.profile })
                assertEquals("Every read names this profile", emptyList<String>(), fixture.requests.filter { it.has("path") && it.string("profile") != scope.profile }.map { it.string("path") + " profile=" + it.string("profile") })
                assertTrue(fixture.requests.none { it.string("method") in setOf("prompt.submit", "session.create", "session.history", "session.events.since") })
                assertTrue(vm.ui.value.error.isBlank())
            }
        } finally {
            // withFixture clears the ViewModel before restoring these exact synthetic checkpoints.
            runBlocking { priorCache.forEach { (entry, value) ->
                val (scope, key) = entry
                if (value == null) app.cache.delete(scope, key) else app.cache.write(scope, key, value, protected = true)
            } }
        }
    }

    @Test fun unreportedBypassStaysUnknownAndExplicitDefaultResetsThisSession() = withFixture(prepare = { _, fixture -> fixture.omitResumeYolo = true }) { vm, fixture ->
        await { vm.data.value["picker:approvals"] != null }
        // 1.1.34 (shieldDescription): a chat whose bypass is not reported has a plain shield with no mode word, never "Unknown".
        compose.onNodeWithContentDescription("Approvals").assertIsDisplayed()
        compose.onNodeWithContentDescription("Approvals: Unknown").assertDoesNotExist()
        open(vm)
        compose.onNodeWithTag("approval-ask").assert(isNotSelected())
        compose.onNodeWithTag("approval-yolo").assert(isNotSelected())
        compose.onNodeWithText("Ask for risky ones", useUnmergedTree = true).assertIsDisplayed()
        fixture.omitResumeYolo = false
        compose.onNodeWithTag("approval-ask").performClick()
        await { fixture.requests.any { it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "yolo" } }
        val reset = fixture.requests.last { it.string("method") == "config.set" }.getJSONObject("params")
        assertEquals("0", reset.string("value"))
        assertEquals("session", reset.string("scope"))
        assertEquals("runtime-chat-a", reset.string("session_id"))
        await { vm.data.value["picker:approvals"]?.optBoolean("session_status_known") == true && vm.conversationPending.value.isEmpty() && "picker:approvals" !in vm.refreshing.value }
        compose.onNodeWithContentDescription("Approvals: Ask for risky ones").assertIsDisplayed()
    }

    // Without the plugin an unsent chat stays unsaved: YOLO on is taken from Hermes' own confirmation, but YOLO off cannot be proven
    // and is refused, so the shield never claims approvals are back while a bypass may still be on.
    @Test fun withoutThePluginAnUnsentChatTakesYoloOnButNotAnUnprovenOff() = withFixture(prepare = { vm, fixture ->
        fixture.omitResumeYolo = true; fixture.approvalMode = "smart"; fixture.pluginStatus = 404
        flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = emptyList())
    }) { vm, fixture ->
        await { vm.data.value["picker:approvals"]?.string("profile_mode") == "smart" }
        fixture.unsavedRows += vm.chat.value.sessionId
        open(vm)
        compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        await { vm.conversationPending.value.isEmpty() && "picker:approvals" !in vm.refreshing.value && vm.data.value.keys.any { it.startsWith("approvals-chosen:") } }
        compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
        open(vm)
        compose.onNodeWithTag("approval-ask").performScrollTo().performClick()
        await { compose.onAllNodesWithTag("composer-approval-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-approval-error").assertIsDisplayed()
        compose.onNodeWithContentDescription("Approvals: Hermes decides").assertDoesNotExist()
        compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
    }

    @Test fun aSavedChatsYoloNeverUsesThePlugin() = withFixture(prepare = { _, fixture -> fixture.approvalMode = "smart" }) { vm, fixture ->
        await { vm.data.value["picker:approvals"]?.string("profile_mode") == "smart" }
        open(vm)
        compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        await { fixture.requests.any { it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "yolo" } && vm.conversationPending.value.isEmpty() }
        assertTrue(fixture.requests.none { it.string("path").endsWith("/reserve") })
    }

    // Live 2026-10-26 (1.1.5): YOLO enabled in an unsent chat that Hermes cannot report yet left the shield on "Unknown".
    @Test fun yoloChosenInAnUnsentChatStaysShownAfterTheSave() = withFixture(prepare = { vm, fixture ->
        fixture.omitResumeYolo = true; fixture.approvalMode = "smart"
        flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = emptyList())
    }) { vm, fixture ->
        await { vm.data.value["picker:approvals"]?.string("profile_mode") == "smart" }
        // Real Hermes has no saved row for an unsent chat, so it cannot read the choice back (live 27 Oct: the save failed).
        val chatId = vm.chat.value.sessionId
        fixture.unsavedRows += chatId
        open(vm)
        compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        await { vm.conversationPending.value.isEmpty() && "picker:approvals" !in vm.refreshing.value && vm.data.value.keys.any { it.startsWith("approvals-chosen:") } }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
        compose.onNodeWithContentDescription("Approvals: Unknown").assertDoesNotExist()
        // The chat is saved before YOLO is set, so Hermes keeps the choice on its row.
        val reserve = fixture.requests.indexOfFirst { it.string("path") == "/api/plugins/beacon/mobile/sessions/$chatId/reserve" }
        val set = fixture.requests.indexOfFirst { it.string("method") == "config.set" && it.optJSONObject("params")?.string("key") == "yolo" }
        assertTrue("reserve=$reserve set=$set", reserve in 0 until set)
    }

    // Hermes reports nothing for a chat that is not saved yet; it runs on the profile default, so the shield shows Auto and ticks it.
    @Test fun aNewUnsentChatShowsTheProfileDefaultSelected() = withFixture(prepare = { vm, fixture ->
        fixture.omitResumeYolo = true; fixture.approvalMode = "smart"
        flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = emptyList())
    }) { vm, _ ->
        await { vm.data.value["picker:approvals"]?.string("profile_mode") == "smart" }
        compose.onNodeWithContentDescription("Approvals: Hermes decides").assertIsDisplayed()
        open(vm)
        compose.onNodeWithTag("approval-ask").assert(isSelected())
        compose.onNodeWithTag("approval-yolo").assert(isNotSelected())
    }

    @Test fun savedTrueBypassIsShownWhenTheRuntimeDoesNotReportIt() = withFixture(prepare = { _, fixture ->
        fixture.omitResumeYolo = true
        fixture.sessions.getValue("chat-a").put("model_config", json("yolo_mode" to true).toString())
    }) { vm, _ ->
        await { vm.data.value["picker:approvals"]?.optBoolean("session_bypass") == true && vm.conversationPending.value.isEmpty() && "picker:approvals" !in vm.refreshing.value }
        compose.onNodeWithContentDescription("Approvals: Don't ask").assertIsDisplayed()
    }

    @Test fun changingChatAKeepsProfileDefaultsAndSwitchingLoadsChatBsValues() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelSaving.value.isBlank() && vm.chat.value.raw.string("model") == "other-model" }
        compose.runOnIdle { vm.setReasoning("high") }
        await { !vm.reasoningSaving.value && vm.chat.value.sessionReasoningEffort == "high" }
        open(vm)
        compose.onNodeWithTag("approval-yolo").performScrollTo().performClick()
        await { vm.data.value["picker:approvals"]?.optBoolean("session_bypass") == true && vm.conversationPending.value.isEmpty() && "picker:approvals" !in vm.refreshing.value }
        fixture.sessions.getValue("chat-b").getJSONObject("info").put("model", "chat-b-model").put("reasoning_effort", "low").put("yolo", false)
        compose.runOnIdle { vm.selectSession("chat-b") }
        // A cached chat B also sets projectionReady; wait for its live read.
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && vm.data.value["picker:approvals"]?.string("session_id") == "chat-b" && vm.chat.value.raw.string("model") == "chat-b-model" }
        assertEquals("low", vm.chat.value.sessionReasoningEffort)
        compose.onNodeWithContentDescription("Approvals: Ask for risky ones").assertIsDisplayed()  // chat B keeps its own setting: not YOLO
        val writes = fixture.requests.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
        assertEquals(setOf("model", "reasoning", "yolo"), writes.map { it.string("key") }.toSet())
        assertTrue(writes.all { it.string("scope") == "session" && it.string("session_id") == "runtime-chat-a" })
        assertEquals("synthetic-model", fixture.profileModel)
        assertEquals("medium", fixture.reasoningEffort)
        assertEquals("manual", fixture.approvalMode)
    }

    @Test fun aNewChatUsesProfileDefaultsInsteadOfThePreviousChatsOverrides() = withFixture(prepare = { _, fixture ->
        fixture.profileModel = "profile-model"; fixture.reasoningEffort = "low"
    }) { vm, fixture ->
        compose.runOnIdle { vm.setReasoning("max") }
        await { !vm.reasoningSaving.value && vm.chat.value.sessionReasoningEffort == "max" }
        compose.runOnIdle { vm.newChat() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady }
        assertEquals("profile-model", vm.chat.value.raw.string("model"))
        assertEquals("", vm.chat.value.sessionReasoningEffort)
        compose.runOnIdle { vm.load("profile-defaults", "/api/profile/defaults", mapOf("session_id" to vm.chat.value.sessionId)) }
        await { vm.data.value["profile-defaults"]?.string("session_id") == vm.chat.value.sessionId }
        assertEquals("low", vm.data.value["profile-defaults"]?.string("reasoning_effort"))
        assertEquals("low", fixture.reasoningEffort)
    }

    @Test fun aNewChatAcceptsOneSendBeforeHermesAnswers() = withFixture(content = { ChatScreen(it) }) { vm, fixture ->
        fixture.holdCreateAcknowledgement = true
        compose.runOnIdle { vm.newChat() }
        await { fixture.requests.any { it.string("method") == "session.create" } }
        // Root ruling: the empty chat offers the last chat as a starter button, so the header is what must stop naming it.
        compose.onNodeWithTag("chat-header-title").assert(!hasText("Travel planning"))
        val words = "Send only to the new chat"
        compose.onNodeWithTag("message-input").assertIsEnabled().performTextReplacement(words)
        assertEquals(words, vm.composer.value.text)
        compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
        compose.runOnIdle { vm.send() }
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        fixture.releaseCreateAcknowledgement()
        await { fixture.requests.any { it.string("method") == "prompt.submit" } && vm.composer.value.text.isBlank() }
        val submitted = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertTrue(vm.chat.value.sessionId.startsWith("new-"))
        assertEquals(fixture.sessions.getValue(vm.chat.value.sessionId).string("session_id"), submitted.string("session_id"))
        assertEquals(words, submitted.string("text"))
    }

    /** D4: the tap's empty chat and editable composer are on screen on the very next frame, with the create still held. */
    @Test fun aNewChatComposerIsReadyOnTheFrameAfterTheTap() = withFixture(content = { ChatScreen(it) }) { vm, fixture ->
        fixture.holdCreateAcknowledgement = true
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        val priorAuto = compose.mainClock.autoAdvance
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { vm.newChat() }
            assertEquals("the tap publishes the empty chat before a frame", "", vm.chat.value.sessionId)
            assertTrue("the tap publishes its composer before a frame", vm.canComposeInitialChat())
            compose.mainClock.advanceTimeByFrame()
            // Root ruling: the starter button names the last chat; the header must already name the new one.
            compose.onNodeWithTag("chat-header-title").assert(!hasText("Travel planning"))
            compose.onNodeWithTag("message-input").assertIsEnabled()
            // The empty composer offers voice; words turn it into Send on the next frame.
            compose.runOnUiThread { vm.composer(TextFieldValue("Typed on the tap frame")) }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("message-send").assertIsEnabled()
        } finally { compose.mainClock.autoAdvance = priorAuto }
        assertTrue("the create was still open across the checked frame", vm.ui.value.newChatOpening)
        assertEquals("the checked frame did not wait for the create", "", vm.chat.value.sessionId)
    }

    // Another case's words may wait in this account's box, where they belong.
    @Test fun aRefusedNewChatKeepsTheWordsOnItsEmptyScreen() = withFixture(content = { ChatScreen(it) },
        prepare = { _, fixture -> runBlocking { app.cache.delete(fixture.scope, "initial-draft") } }) { vm, fixture ->
        fixture.canonicalAuthority = true
        // Since row 498 the page names its create itself, so the refusal is Hermes' answer to that create, whatever its id.
        fixture.failNextCreate = 4001 to "not_found"
        val words = "Keep these words"
        compose.runOnIdle {
            vm.newChat()
            vm.composer(TextFieldValue(words))
            vm.send()
        }
        await { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
        // He was told, so nothing asks again or sends by itself.
        Thread.sleep(3_000)
        assertEquals("", vm.chat.value.sessionId)
        assertEquals(words, vm.composer.value.text)
        compose.onNodeWithText(vm.ui.value.newChatError).assertIsDisplayed()
        assertEquals(1, fixture.requests.count { it.string("method") == "session.create" })
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
    }

    @Test fun twoWindowsCreatingChatsSendOnlyIntoTheirOwnChats() = withFixture(content = {}) { first, fixture ->
        val store = ViewModelStore()
        val secondClient = fixture.client.detached()
        lateinit var second: BeaconViewModel
        try {
            compose.runOnIdle {
                second = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(second, "client", secondClient)
                field(second, "sourceScope", fixture.scope.session("chat-b"))
                flow<AppState>(second, "_ui").value = first.ui.value
                flow<ChatState>(second, "_chat").value = ChatState(sessionId = "chat-b", raw = fixture.snapshot("chat-b"))
                fixture.holdCreateAcknowledgement = true
                first.newChat()
                first.composer(TextFieldValue("Words from the first window"))
                first.send()
                second.newChat()
                second.composer(TextFieldValue("Words from the second window"))
                second.send()
            }
            await { fixture.requests.count { it.string("method") == "session.create" } == 2 }
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
            fixture.releaseCreateAcknowledgement()
            await { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
            assertTrue(first.chat.value.sessionId != second.chat.value.sessionId)
            val submitted = fixture.requests.filter { it.string("method") == "prompt.submit" }
                .associate { it.getJSONObject("params").let { params -> params.string("text") to params.string("session_id") } }
            assertEquals(fixture.sessions.getValue(first.chat.value.sessionId).string("session_id"), submitted["Words from the first window"])
            assertEquals(fixture.sessions.getValue(second.chat.value.sessionId).string("session_id"), submitted["Words from the second window"])
        } finally {
            compose.runOnIdle { store.clear(); secondClient.closeNative() }
        }
    }

    @Test fun switchingProfilesWhileNewChatIsHeldDoesNotSendItsWordsElsewhere() = withFixture(content = {}) { vm, fixture ->
        val auth = runBlocking { app.auth.read(fixture.scope.origin) }
        val signedIn = fixture.freshClientFor(auth, app.auth)
        val words = "Only in my original profile"
        try {
            compose.runOnIdle {
                field(vm, "client", signedIn)
                vm.profileSwitchClientFactoryForTest = { fixture.freshClientFor(it, app.auth) }
                fixture.holdCreateAcknowledgement = true
                vm.newChat()
                vm.composer(TextFieldValue(words))
                vm.send()
            }
            await { fixture.requests.any { it.string("method") == "session.create" } }
            compose.runOnIdle { vm.switchProfile("coder") }
            await { vm.client?.scope?.profile == "coder" }
            fixture.releaseCreateAcknowledgement()
            await { vm.ui.value.profile == "coder" && vm.chat.value.sessionId.isNotBlank() && vm.chat.value.projectionReady }
            assertEquals("coder", vm.authenticatedScope()?.profile)
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
            assertTrue(vm.composer.value.text != words)
        } finally {
            signedIn.closeNative()
        }
    }

    @Test fun profileSettingsOfferManualAndAutoWithoutChangingChatYolo() = withFixture(
        content = { ProfileApprovalSettings(it) }, prepare = { _, fixture -> fixture.sessions.getValue("chat-a").getJSONObject("info").put("yolo", true) },
    ) { vm, fixture ->
        await { vm.data.value["profile:approvals"] != null }
        assertTrue(compose.onAllNodesWithText("Ask for risky ones").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("Hermes decides").fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithTag("profile-approval-smart").performClick()
        await { fixture.approvalMode == "smart" && vm.data.value["profile:approvals"]?.string("value") == "smart" }
        compose.onNodeWithTag("profile-approval-smart").assert(isSelected())
        compose.onNodeWithTag("profile-approval-manual").assert(isNotSelected())
        assertTrue(fixture.sessions.getValue("chat-a").getJSONObject("info").getBoolean("yolo"))
        assertTrue(fixture.requests.filter { it.string("method") == "config.set" }.all { it.getJSONObject("params").string("key") == "approvals.mode" })
    }

    // Hermes can store "off", which is not a segment: the page says so and either segment turns approvals back on.
    @Test fun profileApprovalsOffIsShownAndEitherSegmentTurnsThemBackOn() = withFixture(
        content = { ProfileApprovalSettings(it) }, prepare = { _, fixture -> fixture.approvalMode = "off" },
    ) { vm, fixture ->
        await { vm.data.value["profile:approvals"] != null }
        compose.onNodeWithTag("profile-approvals-off").assertIsDisplayed()
        compose.onNodeWithText("Approvals off").assertIsDisplayed()
        compose.onNodeWithTag("profile-approval-manual").assert(isNotSelected())
        compose.onNodeWithTag("profile-approval-smart").assert(isNotSelected())
        compose.onNodeWithTag("profile-approval-manual").assertHeightIsAtLeast(48.dp).performClick()
        await { fixture.approvalMode == "manual" && vm.data.value["profile:approvals"]?.string("value") == "manual" }
        compose.onNodeWithTag("profile-approval-manual").assert(isSelected())
        compose.onNodeWithTag("profile-approvals-off").assertDoesNotExist()
    }

    /** [text] is laid out whole: its last visible line ends at its last character and nothing is ellipsized (as UxaLayoutUiTest reads it). */
    private fun assertWhole(text: String) {
        val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        val result = results.single(); val last = result.lineCount - 1
        assertEquals("\"$text\" shows every character", text.length, result.getLineEnd(last, visibleEnd = true))
        assertFalse("\"$text\" ends in an ellipsis", result.isLineEllipsized(last))
    }

    // UX re-check of F9, NEW-P1-1: at a large font the segment cut "Ask for risky ones"; the row now falls back to the dropdown when the words do not fit.
    @Test fun theProfilesApprovalsNeverCutAskForRiskyOnesAtLargeText() {
        var scale by mutableFloatStateOf(1f)
        withFixture(
            content = { vm -> val base = androidx.compose.ui.platform.LocalDensity.current
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(base.density, scale)) {
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(360.dp)) { ProfileApprovalSettings(vm) }
                } },
            prepare = { _, fixture -> fixture.approvalMode = "manual" },
        ) { vm, _ ->
            await { vm.data.value["profile:approvals"]?.string("value") == "manual" }
            for (size in listOf(1f, 1.3f, 2f)) {
                compose.runOnIdle { scale = size }
                compose.waitForIdle()
                assertWhole("Ask for risky ones")
            }
            // On a phone at the largest font the two words cannot sit side by side: it is the dropdown row, whose option tags appear only when it opens.
            compose.onNodeWithTag("profile-approval-manual").assertDoesNotExist()
        }
    }

    @Test fun approvalAndModelRemainSeparateTalkBackControlsInArabicAtLargeText() {
        var width by mutableIntStateOf(360)
        withFixture(content = { vm ->
            androidx.compose.foundation.layout.BoxWithConstraints {
                val density = androidx.compose.ui.platform.LocalDensity.current
                val scaled = androidx.compose.ui.unit.Density(maxWidth.value * density.density / width, 1.6f)
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides scaled,
                    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl) {
                    NativeLocalization("ar") { ChatScreen(vm) }
                }
            }
        }, prepare = { _, fixture -> fixture.approvalMode = "manual" }) { vm, _ ->
            await { vm.data.value["picker:approvals"]?.string("profile_mode") == "manual" }
            for (dpWidth in listOf(360, 720)) {
                compose.runOnIdle { width = dpWidth }
                val approval = compose.onNodeWithContentDescription("الموافقات: السؤال عند الإجراءات الخطرة").assertIsDisplayed()
                val model = compose.onNodeWithTag("composer-model-effort", useUnmergedTree = true).assertIsDisplayed()
                val shieldBounds = approval.fetchSemanticsNode().boundsInRoot
                val modelBounds = model.fetchSemanticsNode().boundsInRoot
                assertTrue("Separate touch targets at ${dpWidth}dp", !shieldBounds.overlaps(modelBounds))
            }
        }
    }

    @Test fun reconnectKeepsTheVisibleReasoningSheetOnlyForTheSameChat() = withFixture(content = { NativeCatalog(it) }) { vm, _ ->
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        await { vm.catalog.value == "Reasoning" && vm.data.value["picker:reasoning"]?.has("options") == true }
        compose.runOnIdle { vm.selectSession("chat-a", reopen = true) }
        runBlocking { vm.awaitSelection() }
        assertEquals("Reasoning", vm.catalog.value)
        compose.runOnIdle { vm.selectSession("chat-b") }
        runBlocking { vm.awaitSelection() }
        assertEquals("", vm.catalog.value)
    }

    // The F9 G3 crash: under this v1 rule a composition scope's coroutine resumes on the thread that woke it, so state written after a network call
    // could be written off the main thread. The approval scopes use the app's own UI dispatcher, which brings them back to the main thread.
    @Test fun theApprovalScopesResumeOnTheMainThreadAfterANetworkHop() {
        val fixed = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val plain = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        fun onMain() = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        compose.setContent {
            val appScope = rememberCoroutineScope { MainUiDispatcher }
            val defaultScope = rememberCoroutineScope()
            LaunchedEffect(Unit) {
                appScope.launch { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Thread.sleep(50) }; fixed.set(onMain()) }
                defaultScope.launch { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Thread.sleep(50) }; plain.set(onMain()) }
            }
        }
        compose.waitUntil(5_000) { fixed.get() != null && plain.get() != null }
        assertEquals("the approval scope resumes on the main thread", true, fixed.get())
        // The control (not asserted): the rule's own scope resumes where the IO call ended.
        println("R28F_DISPATCHER_CONTROL defaultScopeResumedOnMain=${plain.get()}")
    }

    @Test fun modelLoadingHidesTheCustomEntryAction() = withFixture(
        content = { NativeCatalog(it) }, prepare = { vm, _ -> flow<String>(vm, "_catalog").value = "Model & provider" },
    ) { _, _ ->
        compose.onNodeWithTag("models-loading").assertIsDisplayed()
        compose.onNodeWithText("Enter a configured model ID").assertDoesNotExist()
    }

    @Test fun theRowUnderTheFingerStaysOnTheFirstOpeningAfterAnAppStart() {
        val prefs = app.getSharedPreferences("beacon-model-picker", android.content.Context.MODE_PRIVATE)
        var key = ""
        try {
            withFixture(content = { NativeCatalog(it) }, owner = "synthetic-recent-owner", beforeStart = { fixture ->
                key = fixture.scope.session("").key
                prefs.edit().putString(key, "{\"recent\":[[\"fixture\",\"other-model\"]]}").commit()
            }, prepare = { vm, _ ->
                flow<ChatState>(vm, "_chat").value = ChatState()
                vm.storeData("picker:models", modelRows())
            }) { vm, _ ->
                Thread.sleep(500) // the time before a first tap
                compose.mainClock.autoAdvance = false
                compose.runOnUiThread { flow<String>(vm, "_catalog").value = "Model & provider" }
                val row = hasTestTag("model:other:other-id")
                var frames = 0
                while (compose.onAllNodes(row).fetchSemanticsNodes().isEmpty() && frames++ < 20) compose.mainClock.advanceTimeByFrame()
                fun top() = compose.onNode(row).fetchSemanticsNode().boundsInRoot.top - compose.onNodeWithTag("models-search").fetchSemanticsNode().boundsInRoot.top
                val first = top()
                Thread.sleep(300)
                compose.mainClock.advanceTimeBy(300)
                compose.mainClock.autoAdvance = true
                compose.waitForIdle()
                assertEquals("the row under the finger moved", first, top(), 4f)
                compose.onNodeWithTag("model-memory:model-recent:fixture:other-model").assertExists()
            }
        } finally {
            prefs.edit().remove(key).commit()
        }
    }

    @Test fun modelPickerHasOneIdLabelAndSelectedCheckWithCurrentProviderFirst() = withFixture(
        content = { NativeCatalog(it) }, prepare = { vm, _ -> vm.storeData("picker:models", modelRows()); flow<String>(vm, "_catalog").value = "Model & provider" },
    ) { vm, _ ->
        assertEquals("Exercises the provider fallback fixed in c24fd01", "", vm.chat.value.raw.string("model_provider"))
        compose.onAllNodesWithText("synthetic-model").assertCountEquals(1)
        compose.onNodeWithTag("model:fixture:synthetic-model", useUnmergedTree = true).assert(isSelected()).assert(hasAnyDescendant(hasContentDescription("Selected")))
        // Both groups need not fit on screen: scroll to each, then compare their places in the lazy list.
        val list = compose.onNodeWithTag("models-list")
        val places = listOf("Current provider" to "provider:fixture", "Other provider" to "provider:other").map { (label, key) ->
            list.performScrollToNode(hasText(label))
            compose.onNodeWithText(label).assertIsDisplayed()
            list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey](key)
        }
        assertTrue("the current provider group comes before Other provider (places=$places)", places[0] >= 0 && places[0] < places[1])
    }

    // Live 2026-10-26: a Copilot chat reports "github-copilot" while its picker group is "copilot", and another group offers the same model.
    @Test fun theModelPickerMarksTheRowHermesNamesForARunningChatWhoseProviderIsReportedDifferently() = withFixture(
        content = { NativeCatalog(it) }, prepare = { vm, _ ->
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().put("model", "synthetic-model").put("model_provider", "github-copilot").put("runtime_session_id", "runtime-chat-a"))
            vm.storeData("picker:models", json("groups" to JSONArray()
                .put(json("provider_id" to "other", "provider" to "Other provider", "models" to JSONArray().put(json("id" to "synthetic-model", "label" to "synthetic-model"))))
                .put(json("provider_id" to "copilot", "provider" to "GitHub Copilot", "models" to JSONArray().put(json("id" to "synthetic-model", "label" to "synthetic-model"))))))
            flow<String>(vm, "_catalog").value = "Model & provider"
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:model-current"]?.string("provider_id") == "copilot" }
        compose.onNodeWithTag("model:copilot:synthetic-model", useUnmergedTree = true).assert(isSelected()).assert(hasAnyDescendant(hasContentDescription("Selected")))
        compose.onNodeWithTag("model:other:synthetic-model", useUnmergedTree = true).assert(isNotSelected())
        assertTrue(compose.onNodeWithText("GitHub Copilot").fetchSemanticsNode().boundsInRoot.top < compose.onNodeWithText("Other provider").fetchSemanticsNode().boundsInRoot.top)
        assertTrue("Asking Hermes which row it means changes nothing", fixture.requests.none { it.string("method") in setOf("config.set", "prompt.submit") })
    }

    /** A Recent section from earlier picks can push a row below the list, where a tap picks nothing and the sheet closes. */
    private fun modelRow(id: String) = compose.onNodeWithTag("model:fixture:$id").performScrollTo()

    /** Controls-129: the sheet leaves and the composer moves at the tap; a second pick made while Hermes answers is sent next, never dropped. */
    @Test fun aModelPickClosesAtTheTapAndTheLatestPickWins() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.holdConfigAcknowledgement = true },
    ) { vm, fixture ->
        compose.onNodeWithTag("composer-model-effort").performClick()
        compose.onNodeWithTag("composer-choose-model").performClick()
        await { vm.catalog.value == "Model & provider" && vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        // Root, 10 Dec: a frame the screen was already drawing when the tap landed is not the tap's cost, so the screen settles first.
        // The window then runs from the tap to the closed sheet plus the picked model on the chip, in wall-clock time.
        modelRow("other-model")
        compose.waitForIdle()
        val tap = android.os.SystemClock.elapsedRealtime()
        modelRow("other-model").performClick()
        val closed = vm.catalog.value.isBlank()
        // hard-d round 2 (H7): the window is three parts now — the tap's own work, the dialog leaving the tree, and the chip being drawn — so a red
        // names the part that cost the budget instead of the whole window. The 2000 ms budget below is unchanged and still bounds the whole window.
        val pickMs = android.os.SystemClock.elapsedRealtime() - tap
        val shown = vm.chat.value.raw.string("model")
        assertTrue("the sheet closes at the tap, before Hermes answers", closed)
        compose.waitUntil(1_000) { compose.onAllNodesWithTag("catalog-sheet").fetchSemanticsNodes().isEmpty() }
        val sheetGoneMs = android.os.SystemClock.elapsedRealtime() - tap
        // The frame the owner feels: the chip already names the pick. A wait that times out reports through the budget below.
        val chipOnScreen = runCatching { compose.waitUntil(1_000) { compose.onAllNodes(hasContentDescription("Other Model", substring = true)).fetchSemanticsNodes().isNotEmpty() } }.isSuccess
        val ms = android.os.SystemClock.elapsedRealtime() - tap
        println("CONTROLS129_TIMING model closed=$closed pick_ms=$pickMs sheet_gone_ms=$sheetGoneMs window_ms=$ms composer=$shown composer_updated=${shown == "other-model"} chip_on_screen=$chipOnScreen")
        // The split also leaves through the instrumentation status stream, which the run's own evidence log keeps: a passing run's numbers are then
        // readable without a device shell, so which part costs the window is named by the run and not by a reproducer's guess.
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("h7_split", "pick_ms=$pickMs sheet_gone_ms=$sheetGoneMs window_ms=$ms chip_on_screen=$chipOnScreen")
        })
        assertEquals("the composer shows the tapped model at once", "other-model", shown)
        assertTrue("the tap settled in the UI within 2 s, not on the network (${ms} ms, chip_on_screen=$chipOnScreen)", chipOnScreen && ms < 2_000)
        assertTrue("Hermes has not answered the first pick yet", vm.modelSaving.value.isNotBlank())

        compose.runOnIdle { vm.openCatalog("Model & provider") }
        await { vm.catalog.value == "Model & provider" && vm.data.value["picker:models"] != null }
        // What the framework's own synchronisation costs here: the first pick's window includes it, so a red says which part was slow.
        val idleFrom = android.os.SystemClock.elapsedRealtime()
        compose.waitForIdle()
        val idleMs = android.os.SystemClock.elapsedRealtime() - idleFrom
        val second = android.os.SystemClock.elapsedRealtime()
        modelRow("synthetic-model").assertIsEnabled().performClick()
        println("CONTROLS129_TIMING second_pick idle_before_ms=$idleMs closed_ms=${android.os.SystemClock.elapsedRealtime() - second}")
        assertEquals("the newest pick is shown at once", "synthetic-model", vm.chat.value.raw.string("model"))
        assertEquals("it waits for the first answer instead of racing it", 1, fixture.requests.count { it.string("method") == "config.set" })
        fixture.releaseCreateAcknowledgement()
        await { vm.modelSaving.value.isBlank() && vm.chat.value.raw.string("model") == "synthetic-model" && vm.conversationPending.value.isEmpty() }
        assertEquals("the final server state is the last pick", "synthetic-model", fixture.sessions.getValue("chat-a").getJSONObject("info").string("model"))
        assertEquals("synthetic-model", vm.chat.value.raw.string("model"))
        assertEquals("both picks reached Hermes, in order", 2, fixture.requests.count { it.string("method") == "config.set" })
    }

    @Test fun aModelPickSurvivesAnOlderChatReadWhileHermesAnswers() = withFixture(content = { ChatScreen(it) }) { vm, fixture ->
        val older = runBlocking { fixture.client.get("/api/session", mapOf("session_id" to "chat-a")) }
        fixture.holdConfigAcknowledgement = true
        compose.onNodeWithTag("composer-model-effort").performClick()
        compose.onNodeWithTag("composer-choose-model").performClick()
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        modelRow("other-model").performClick()
        assertTrue(vm.catalog.value.isBlank())
        await { fixture.requests.any { it.string("method") == "config.set" } }
        runBlocking(Dispatchers.Main) { vm.renderSessionForTest(older, fixture.scope.session("chat-a")) }
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("Other Model", substring = true))
        assertTrue(vm.modelSaving.value.isNotBlank())
        fixture.releaseCreateAcknowledgement()
        await { vm.modelSaving.value.isBlank() }
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("Other Model", substring = true))
    }

    /** D4: the model row's tap closes the picker and puts the new name on the chip on the very next frame. */
    @Test fun aModelPickShowsItsChipOnTheFrameAfterTheTap() = withFixture(content = { ChatScreen(it) }) { vm, fixture ->
        fixture.holdConfigAcknowledgement = true
        compose.onNodeWithTag("composer-model-effort").performClick()
        compose.onNodeWithTag("composer-choose-model").performClick()
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        val pick = compose.onNodeWithTag("model:fixture:other-model").fetchSemanticsNode()
            .config.getOrNull(SemanticsActions.OnClick)?.action ?: error("The model row has no click action")
        val priorAuto = compose.mainClock.autoAdvance
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { pick() }
            assertEquals("the tap publishes the new model before a frame", "other-model", vm.chat.value.raw.string("model"))
            assertEquals("the tap closes the picker before a frame", "", vm.catalog.value)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("Other Model", substring = true))
            // The sheet closes with movement, so it is still composed here; it takes no TalkBack stop, and this tap is above the closing sheet.
            compose.onAllNodesWithTag("catalog-sheet").assertCountEquals(1)
            // The panel clears its own children's semantics while it is closed, so not one of its headings is a stop any more.
            compose.onAllNodesWithText("Model & provider").assertCountEquals(0)
            val sessionsShown = vm.ui.value.showSessions
            compose.onNodeWithTag("navigation-toggle").performClick()
            compose.mainClock.advanceTimeByFrame()
            assertTrue("a tap above the closing sheet reaches the chat", vm.ui.value.showSessions != sessionsShown)
        } finally { compose.mainClock.autoAdvance = priorAuto }
        assertTrue("the model save was still queued across the checked frame", vm.modelSaving.value.isNotBlank())
    }

    /** The panel must leave a slightly moved tap to the model row; consuming every movement cancels the row's click. */
    @Test fun aModelRowTapThatMovesTwoPixelsPicksTheModel() = withFixture(content = { ChatScreen(it) }) { vm, _ ->
        compose.onNodeWithTag("composer-model-effort").performClick()
        compose.onNodeWithTag("composer-choose-model").performClick()
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        modelRow("other-model").performTouchInput {
            down(center)
            moveBy(Offset(2f, 0f))
            up()
        }
        await { vm.chat.value.raw.string("model") == "other-model" && vm.catalog.value.isBlank() }
        assertTrue("the moved tap picked the model", vm.chat.value.raw.string("model") == "other-model")
    }

    @Test fun latestModelSupersedesAnEarlierConfirmation() = withFixture(content = {}) { vm, fixture ->
        fixture.holdConfigAcknowledgement = true
        compose.runOnIdle { vm.pickModel("confirm-model", "fixture"); vm.pickModel("other-model", "fixture") }
        await { fixture.requests.any { it.string("method") == "config.set" } }
        assertEquals("other-model", vm.chat.value.raw.string("model"))
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() && vm.modelSaving.value.isEmpty() }
        assertEquals("Hermes applied the latest pick", "other-model", fixture.sessions.getValue("chat-a").getJSONObject("info").string("model"))
        assertEquals("other-model", vm.chat.value.raw.string("model"))
        assertNull("The superseded model has no confirmation form", vm.form.value)
    }

    @Test fun lateReasoningReceiptCannotSupplyAnotherChatsRollback() = withFixture(content = {}) { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.sessionReasoning["chat-b"] = "low"
        fixture.sessions.getValue("chat-b").getJSONObject("info").put("reasoning_effort", "low")
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        val requestA = effortRequest(vm)
        fixture.holdNextReasoningRead.set(true)
        compose.runOnIdle { vm.setReasoning("high") }
        await { fixture.reasoningReadHeld.count == 0L && fixture.sessionReasoning["chat-a"] == "high" }
        compose.runOnIdle { vm.selectSession("chat-b") }
        runBlocking { vm.awaitSelection() }
        refreshEffort(vm)
        assertEquals("low", vm.chat.value.sessionReasoningEffort)
        fixture.holdConfigRefusals = true
        fixture.failNextReasoningUpdate = 4001 to "not_found"
        try {
            compose.runOnIdle { vm.setReasoning("medium") }
            await { fixture.heldRefusalCount() == 1 }
            fixture.releaseCreateAcknowledgement()
            await { vm.screens.exact(fixture.scope, "picker:reasoning", requestA)?.value?.string("value") == "high" &&
                vm.conversationPending.value.size == 1 }
            assertEquals("medium", vm.chat.value.sessionReasoningEffort)
        } finally { fixture.releaseHeldRefusals() }
        await { vm.conversationPending.value.isEmpty() && !vm.reasoningSaving.value }
        assertEquals("B restores its own accepted level", "low", vm.chat.value.sessionReasoningEffort)
        assertEquals("low", vm.chat.value.raw.string("reasoning_effort"))
        assertEquals("low", fixture.sessionReasoning["chat-b"])
    }

    @Test fun queuedModelReachesItsChatAfterNavigation() = withFixture(content = {}) { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.holdConfigAcknowledgement = true
        compose.runOnIdle { vm.pickModel("first-model", "fixture"); vm.pickModel("other-model", "fixture") }
        await { fixture.sessions.getValue("chat-a").getJSONObject("info").string("model") == "first-model" }
        compose.runOnIdle { vm.selectSession("chat-b") }
        runBlocking { vm.awaitSelection() }
        val modelB = vm.chat.value.raw.string("model")
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() &&
            fixture.sessions.getValue("chat-a").getJSONObject("info").string("model") == "other-model" }
        assertEquals("Hermes applied the queued model to A", "other-model", fixture.sessions.getValue("chat-a").getJSONObject("info").string("model"))
        assertEquals("Both model picks used Hermes' fenced mutation", 2,
            fixture.requests.count { it.string("method") == "session.mutate" && it.optJSONObject("params")?.string("operation") == "model" })
        assertTrue("A shared-gateway model pick does not use config.set",
            fixture.requests.none { it.string("method") == "config.set" && it.optJSONObject("params")?.string("key") == "model" })
        assertEquals("chat-b", vm.chat.value.sessionId)
        assertEquals(modelB, vm.chat.value.raw.string("model"))
        assertEquals(modelB, fixture.sessions.getValue("chat-b").getJSONObject("info").string("model"))
    }

    @Test fun queuedReasoningReachesItsChatAfterNavigation() = withFixture(content = {}) { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.holdConfigAcknowledgement = true
        val requestA = effortRequest(vm)
        compose.runOnIdle { vm.setReasoning("high"); vm.setReasoning("xhigh") }
        await { fixture.sessionReasoning["chat-a"] == "high" }
        compose.runOnIdle { vm.selectSession("chat-b") }
        runBlocking { vm.awaitSelection() }
        val effortB = vm.chat.value.sessionReasoningEffort
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() && fixture.sessionReasoning["chat-a"] == "xhigh" }
        assertEquals("Hermes applied the queued level to A", "xhigh", fixture.sessionReasoning["chat-a"])
        assertEquals("xhigh", vm.screens.exact(fixture.scope, "picker:reasoning", requestA)?.value?.string("value"))
        assertEquals("chat-b", vm.chat.value.sessionId)
        assertEquals(effortB, vm.chat.value.sessionReasoningEffort)
        assertNull(fixture.sessionReasoning["chat-b"])
    }

    @Test fun aRefusedModelPickRollsBackAndLeavesTheReasonOnScreen() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.failNextModelUpdate = 4001 to "not_found"
            vm.openCatalog("Model & provider")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        val before = vm.chat.value.raw.string("model")
        modelRow("other-model").performClick()
        await { vm.modelSaving.value.isBlank() }
        compose.waitUntil(2_000) { vm.chat.value.raw.string("model") == before }
        assertEquals("a refused pick returns to the model Hermes last accepted", before, vm.chat.value.raw.string("model"))
        assertEquals("the pickup refusal is one inline line, in the app's words", "Hermes couldn't do that. Try again.", vm.modelPickError.value)
        assertEquals("a pick refusal is not an app-wide error", "", vm.ui.value.error)
        compose.onNodeWithTag("composer-model-error", useUnmergedTree = true).assert(hasText("Hermes couldn't do that. Try again."))
        assertTrue(vm.catalog.value.isBlank())
    }

    /** Controls-129: the reasoning level reaches the composer at the tap, not after an action receipt. */
    @Test fun aReasoningPickUpdatesTheComposerAtTheTap() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.canonicalAuthority = true
            vm.openCatalog("Reasoning")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:reasoning"]?.has("options") == true && vm.chat.value.sessionReasoningEffort.isNotBlank() }
        // Hold only the tap's config.set (with the hold on from the start the picker did not load its levels in QA-129's runs).
        fixture.holdConfigAcknowledgement = true
        val before = vm.chat.value.sessionReasoningEffort
        val target = listOf("low", "high").first { it != before }
        val tap = android.os.SystemClock.elapsedRealtime()
        compose.onNodeWithTag("reasoning-level:$target").performClick()
        val closed = vm.catalog.value.isBlank()
        val shown = vm.chat.value.sessionReasoningEffort
        val ms = android.os.SystemClock.elapsedRealtime() - tap
        println("CONTROLS129_TIMING reasoning closed=$closed closed_ms=$ms composer=$shown composer_updated=${shown == target}")
        assertTrue("the reasoning sheet closes at the tap", closed)
        compose.waitUntil(1_000) { compose.onAllNodesWithTag("catalog-sheet").fetchSemanticsNodes().isEmpty() }
        assertEquals("the composer shows the tapped level at once", target, shown)
        assertTrue("the tap settled in the UI within 2 s (${ms} ms)", ms < 2_000)
        fixture.releaseCreateAcknowledgement()
        await { !vm.reasoningSaving.value && vm.conversationPending.value.isEmpty() }
        assertEquals(target, fixture.sessionReasoning["chat-a"])
    }

    @Test fun aRefusedReasoningPickRollsBackAndLeavesTheReasonOnScreen() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            // A socket with session authority names this chat's level. Without it the level comes from a process-wide inventory that
            // holds no chat before its first turn, so the chat shows none and a refusal has none to return to.
            fixture.canonicalAuthority = true
            fixture.failNextReasoningUpdate = 4001 to "invalid_params"
            fixture.nextReasoningRefusalField = "payload.effort"
            vm.openCatalog("Reasoning")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:reasoning"]?.has("options") == true && vm.chat.value.sessionReasoningEffort.isNotBlank() }
        val beforeRaw = vm.chat.value.raw.opt("reasoning_effort")
        val beforeShown = vm.chat.value.sessionReasoningEffort
        val target = listOf("low", "high").first { it != beforeShown }
        compose.onNodeWithTag("reasoning-level:$target").performClick()
        await { !vm.reasoningSaving.value }
        runCatching { compose.waitUntil(2_000) { vm.chat.value.raw.opt("reasoning_effort") == beforeRaw && vm.chat.value.sessionReasoningEffort == beforeShown } }
            .onFailure {
                throw AssertionError("a refused '$target' returns to the level the chat had: shown '${vm.chat.value.sessionReasoningEffort}'" +
                    " (was '$beforeShown'), raw '${vm.chat.value.raw.opt("reasoning_effort")}' (was '$beforeRaw'): ${it.message}")
            }
        assertEquals("a refused level returns to the one the chat had", beforeRaw, vm.chat.value.raw.opt("reasoning_effort"))
        assertEquals(beforeShown, vm.chat.value.sessionReasoningEffort)
        assertEquals("Hermes refused this level.", vm.reasoningPickError.value)
        assertEquals("a reasoning refusal is not an app-wide error", "", vm.ui.value.error)
        compose.onNodeWithTag("composer-model-error", useUnmergedTree = true).assert(hasText("Hermes refused this level."))
        assertTrue(vm.catalog.value.isBlank())
    }

    private fun aChatOnMax(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.reasoningOptionsByModel["synthetic-model"] = listOf("high", "xhigh", "max")
        fixture.reasoningEffort = "max"
        fixture.sessionReasoning["chat-a"] = "max"
        fixture.sessions.getValue("chat-a").getJSONObject("info").put("reasoning_effort", "max")
        flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(sessionReasoningEffort = "max", raw = vm.chat.value.raw.copy().put("reasoning_effort", "max"))
    }

    /** 60 and 233: the chip draws the level as a needle and says when the plan behind it is running out. */
    @Test fun theModelChipPointsAtTheLevelAndNamesASpentPlan() = withFixture(
        content = {
            dev.hermes.android.ui.ComposerModelMenu(it, it.authenticatedScope(), "Synthetic Model", "fixture", "high",
                dev.hermes.android.ui.ReasoningFacts(options = listOf("low", "high")),
                enabled = true, compact = true, unknown = false, loadFailed = false, error = "", note = "", deferred = false, planSpent = 85)
        },
    ) { _, _ ->
        compose.onNodeWithTag("composer-effort-needle:4", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("composer-model-effort-label", useUnmergedTree = true).assert(hasText("85%"))
        compose.onNodeWithTag("composer-model-effort").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "85% used"))
    }

    /**
     * 1225: a plan running out is worth more than the name's last letters. In the room a level's word would have to give up, the number
     * keeps the word's place with the long name shortened beside it (without that rule the chip draws the name whole and no number).
     */
    @Test fun theSpentPlansNumberStandsInTheRoomALongNameWouldTake() = withFixture(
        content = {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(140.dp)) {
                ComposerModelMenu(it, it.authenticatedScope(), "Deepseek V4.1 Flash", "fixture", "high",
                    dev.hermes.android.ui.ReasoningFacts(options = listOf("low", "high")),
                    enabled = true, compact = true, unknown = false, loadFailed = false, error = "", note = "",
                    deferred = false, planSpent = 85)
            }
        },
    ) { _, _ ->
        compose.onNodeWithTag("composer-model-effort-label", useUnmergedTree = true).assert(hasText("85%"))
        compose.onNodeWithTag("composer-model-effort").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "85% used"))
    }

    /** 84: the Language row opens Android's own app-language page for Beacon. */
    @Test fun theLanguageRowOpensAndroidsPage() = withFixture(
        content = { dev.hermes.android.ui.MoreScreen(it) },
        prepare = { vm, _ -> vm.more("Appearance") },
    ) { _, _ ->
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 33)
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val filter = android.content.IntentFilter(android.provider.Settings.ACTION_APP_LOCALE_SETTINGS).apply { addDataScheme("package") }
        val monitor = instrumentation.addMonitor(filter, android.app.Instrumentation.ActivityResult(0, null), true)
        try {
            await { compose.onAllNodesWithTag("appearance-settings").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("appearance-settings").performScrollToNode(hasTestTag("appearance-language"))
            compose.onNodeWithTag("appearance-language").performClick()
            await { monitor.hits == 1 }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    /** fix21c: the level the picked model offers stays, and Hermes keeps it. */
    @Test fun aModelSwitchToAModelThatOffersTheLevelKeepsIt() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("high", "xhigh", "max")
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
            vm.openCatalog("Model & provider")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        modelRow("other-model").performClick()
        await { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() && vm.chat.value.raw.string("model") == "other-model" }
        await {
            val sheet = vm.data.value["picker:reasoning"]
            sheet?.string("value") == "max" && sheet.optJSONArray("options")?.strings() == listOf("high", "xhigh", "max")
        }
        compose.waitForIdle()
        assertEquals("a level the new model offers is kept", "max", vm.chat.value.sessionReasoningEffort)
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("Max", substring = true)).assert(!hasContentDescription("High", substring = true))
        assertEquals("Hermes keeps the level", "max", fixture.sessionReasoning["chat-a"])
        assertTrue("a supported level is never rewritten", fixture.requests.none { it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning" })
    }

    /** fix21c: a level the picked model does not offer falls to the nearest level Hermes itself sends, and both agree. */
    @Test fun aModelSwitchFallsToALevelTheNewModelOffers() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
            vm.openCatalog("Model & provider")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        modelRow("other-model").performClick()
        await { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() && vm.chat.value.raw.string("model") == "other-model" }
        await {
            vm.chat.value.sessionReasoningEffort == "high" && fixture.sessionReasoning["chat-a"] == "high" &&
                vm.data.value["picker:reasoning"]?.optJSONArray("options")?.strings() == listOf("low", "medium", "high")
        }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("High", substring = true)).assert(!hasContentDescription("Max", substring = true))
        assertEquals("the chip shows the level Hermes got", "high", vm.chat.value.sessionReasoningEffort)
        assertEquals("high", fixture.sessionReasoning["chat-a"])
        // The next send is accepted with the level the chip shows.
        compose.runOnIdle { vm.composer(TextFieldValue("After the model switch")) }
        compose.runOnIdle { vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        assertEquals("", vm.ui.value.error)
    }

    @Test fun aModelSwitchUsesLiveCapabilitiesOverACachedAnswer() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
        },
    ) { vm, fixture ->
        val targetRequest = screenRequest("/api/reasoning", mapOf("session_id" to vm.chat.value.sessionId, "model" to "other-model", "provider" to "fixture"))
        runBlocking {
            vm.screens.open(fixture.scope)
            vm.screens.set(fixture.scope, "picker:reasoning",
                json("value" to "max", "options" to JSONArray(listOf("low")), "known" to true), targetRequest)
        }
        val readsBefore = capabilityReads(fixture)
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await {
            vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() &&
                vm.chat.value.raw.string("model") == "other-model"
        }
        await {
            vm.chat.value.sessionReasoningEffort == "high" && fixture.sessionReasoning["chat-a"] == "high" &&
                vm.data.value["picker:reasoning"]?.optJSONArray("options")?.strings() == listOf("low", "medium", "high")
        }
        assertTrue("the switch reads the live capability", capabilityReads(fixture) > readsBefore)
        assertTrue("Hermes receives the clamped level", fixture.requests.any {
            it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning"
        })
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("High", substring = true)).assert(!hasContentDescription("Max", substring = true))
        assertEquals("the cached low-only answer never decides", listOf("low", "medium", "high"),
            vm.screens.exact(fixture.scope, "picker:reasoning", targetRequest)?.value?.optJSONArray("options")?.strings())
    }

    @Test fun aModelSwitchUsesTheLiveLevelEvenWhenACachedCapabilityExists() = withFixture(
        content = {}, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            aChatOnMax(vm, fixture)
            fixture.sessionReasoning["chat-a"] = "low"
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
        },
    ) { vm, fixture ->
        val targetRequest = screenRequest("/api/reasoning", mapOf("session_id" to vm.chat.value.sessionId, "model" to "other-model", "provider" to "fixture"))
        runBlocking {
            vm.screens.open(fixture.scope)
            vm.screens.set(fixture.scope, "picker:reasoning",
                json("value" to "max", "options" to JSONArray(listOf("max")), "known" to true), targetRequest)
        }
        fun reasoningWrites() = fixture.requests.count {
            it.string("method") == "session.mutate" && it.getJSONObject("params").string("operation") == "reasoning" ||
                it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning"
        }
        val writes = reasoningWrites()
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await {
            vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() &&
                vm.chat.value.raw.string("model") == "other-model"
        }
        await {
            vm.chat.value.sessionReasoningEffort == "low" &&
                vm.data.value["picker:reasoning"]?.optJSONArray("options")?.strings() == listOf("low", "medium", "high")
        }
        assertEquals("the live level decides with no clamp write", writes, reasoningWrites())
        assertEquals("Hermes keeps the live level", "low", fixture.sessionReasoning["chat-a"])
        assertEquals("the cached options give way to the live ones", listOf("low", "medium", "high"),
            vm.screens.exact(fixture.scope, "picker:reasoning", targetRequest)?.value?.optJSONArray("options")?.strings())
    }

    @Test fun aModelSwitchClampsAfterAnOverlappingPickerReadOfTheOldLevel() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
        },
    ) { vm, fixture ->
        val levels = fixture.reasoningOptionsByModel.getValue("other-model")
        fixture.holdReasoningOptions.set(true)
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() && vm.chat.value.raw.string("model") == "other-model" }
        await { fixture.reasoningOptionsHeld.count == 0L }
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        await {
            val sheet = vm.data.value["picker:reasoning"]
            sheet?.string("value") == "max" && sheet.optJSONArray("options")?.strings() == levels &&
                "picker:reasoning" !in vm.refreshing.value
        }
        fixture.releaseReasoningOptions.countDown()
        val target = supportedReasoningEffort("max", levels)
        assertEquals("high", target)
        await {
            fixture.sessionReasoning["chat-a"] == target && vm.chat.value.sessionReasoningEffort == target &&
                vm.data.value["picker:reasoning"]?.string("value") == target
        }
        compose.waitForIdle()
        assertEquals(target, vm.chat.value.raw.string("reasoning_effort"))
        assertEquals(levels, vm.data.value.getValue("picker:reasoning").getJSONArray("options").strings())
        assertEquals(target, vm.screens.exact(fixture.scope, "picker:reasoning", effortRequest(vm))?.value?.string("value"))
    }

    @Test fun aModelSwitchKeepsNewerPickerCapabilitiesWhileClamping() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium")
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
        },
    ) { vm, fixture ->
        val oldLevels = fixture.reasoningOptionsByModel.getValue("other-model")
        val newerLevels = listOf("low", "medium", "high")
        fixture.holdReasoningOptions.set(true)
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() && vm.chat.value.raw.string("model") == "other-model" }
        await { fixture.reasoningOptionsHeld.count == 0L }
        fixture.reasoningOptionsByModel["other-model"] = newerLevels
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        await {
            val sheet = vm.data.value["picker:reasoning"]
            sheet?.string("value") == "max" && sheet.optJSONArray("options")?.strings() == newerLevels &&
                "picker:reasoning" !in vm.refreshing.value
        }
        fixture.releaseReasoningOptions.countDown()
        val target = supportedReasoningEffort("max", oldLevels)
        assertEquals("medium", target)
        await {
            fixture.sessionReasoning["chat-a"] == target && vm.chat.value.sessionReasoningEffort == target &&
                vm.data.value["picker:reasoning"]?.string("value") == target
        }
        compose.waitForIdle()
        assertEquals("the newer choices stay on screen", newerLevels, vm.data.value.getValue("picker:reasoning").getJSONArray("options").strings())
        val saved = vm.screens.exact(fixture.scope, "picker:reasoning", effortRequest(vm))?.value
        assertEquals("the newer choices stay saved", newerLevels, saved?.getJSONArray("options")?.strings())
        assertEquals(target, saved?.string("value"))
    }

    @Test fun deferredPicksShowAtTheTapAndDoNotWaitForTheNextTurn() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        fixture.deferNextModelPick = true
        fixture.deferNextReasoningPick = true
        compose.runOnIdle {
            vm.pickModel("other-model", "fixture")
            vm.setReasoning("high")
        }
        await { vm.modelSaving.value.isBlank() && !vm.reasoningSaving.value }
        await { vm.modelDeferred.value && vm.reasoningDeferred.value }
        assertEquals("other-model", vm.chat.value.raw.string("model"))
        assertEquals("high", vm.chat.value.sessionReasoningEffort)
        compose.onNodeWithTag("composer-model-effort").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Next reply"))
        compose.onNodeWithText("Confirm model change").assertDoesNotExist()
        assertEquals("", vm.ui.value.notice)
        fixture.finishDeferredPicks()
        await { !vm.modelDeferred.value && !vm.reasoningDeferred.value }
        assertEquals("other-model", fixture.sessions.getValue("chat-a").getJSONObject("info").string("model"))
        assertEquals("high", fixture.sessions.getValue("chat-a").getJSONObject("info").string("reasoning_effort"))
    }

    /** A turn the phone follows: the chat's stream is the one Hermes publishes a kept pick's answer on. */
    private fun startFollowedTurn(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.runOnIdle {
            vm.composer(TextFieldValue("A turn the pick lands in"))
            vm.send()
        }
        compose.waitUntil(20_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
    }

    /** How many levels this fixture has been asked for: a kept level's read-back is counted, not timed. */
    private fun reasoningReads(fixture: NativeExperienceFixture) =
        fixture.requests.count { it.string("method") == "config.get" && it.optJSONObject("params")?.string("key") == "reasoning" }

    @Test fun aRefusedDeferredPickShowsHermesReasonAndKeepsTheCommittedModel() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        val original = vm.chat.value.raw.string("model")
        fixture.deferNextModelPick = true
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelDeferred.value && vm.modelSaving.value.isBlank() }
        assertEquals("the kept pick is shown at once", "other-model", vm.chat.value.raw.string("model"))
        fixture.refuseDeferredPicks()
        await { !vm.modelDeferred.value && vm.modelPickError.value.isNotBlank() }
        assertEquals("the refused pick leaves the committed model shown", original, vm.chat.value.raw.string("model"))
        assertEquals("Hermes' own reason, in the app's words: ${vm.modelPickError.value}", "Hermes couldn't do that. Try again.", vm.modelPickError.value)
        assertEquals("", vm.ui.value.notice)
        assertEquals("the running turn is the one that sent", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    /** Row 489: a model Hermes keeps for the next reply stays when a newer pick is refused during the reply. */
    @Test fun aRefusedModelPickGivesBackTheOneHermesStillKeeps() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        fixture.deferNextModelPick = true
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelDeferred.value && vm.modelSaving.value.isBlank() }
        fixture.failNextModelUpdate = 4001 to "not_found"
        compose.runOnIdle { vm.pickModel("third-model", "fixture") }
        await { vm.modelSaving.value.isBlank() && vm.modelPickError.value.isNotBlank() }
        assertTrue("Hermes still keeps the earlier pick", vm.modelDeferred.value)
        assertEquals("other-model", vm.chat.value.raw.string("model"))
        renderRow(vm, fixture)
        assertEquals("a row naming the running model does not take it back", "other-model", vm.chat.value.raw.string("model"))
    }

    /** Row 489: Hermes keeps only the newest pick, so the model it says it took ends the wait: the kept one after a refused pick, and one picked on the PC. */
    @Test fun theModelHermesTookEndsTheWaitWhicheverItNames() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        fun takes(model: String, provider: String) {
            fixture.sessions.getValue("chat-a").getJSONObject("info").put("model", model).put("provider", provider)
            fixture.emitNativeEvent("session.updated", json("session_id" to "chat-a", "operation" to "model", "model" to model, "provider" to provider))
        }
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        fixture.deferNextModelPick = true
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelDeferred.value && vm.modelSaving.value.isBlank() }
        fixture.failNextModelUpdate = 4001 to "not_found"
        compose.runOnIdle { vm.pickModel("third-model", "fixture") }
        await { vm.modelSaving.value.isBlank() && vm.modelPickError.value.isNotBlank() && vm.modelDeferred.value }
        takes("other-model", "fixture")
        await { !vm.modelDeferred.value }
        assertEquals("the refused pick changes nothing about the kept one", "other-model", vm.chat.value.raw.string("model"))
        assertEquals("", vm.modelPickError.value)

        fixture.deferNextModelPick = true
        compose.runOnIdle { vm.pickModel("third-model", "fixture") }
        await { vm.modelDeferred.value && vm.modelSaving.value.isBlank() }
        takes("pc-model", "pc-provider")
        await { !vm.modelDeferred.value && vm.chat.value.raw.string("model") == "pc-model" }
        assertEquals("the provider is the one Hermes named", "pc-provider", vm.chat.value.raw.string("model_provider"))
    }

    /** Row 489: a pick refused after the reply ended brings back no "for the next reply": Hermes has applied the earlier one by then. */
    @Test fun aLevelRefusedAfterTheReplyEndedBringsNoKeptMarkBack() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        fixture.deferNextReasoningPick = true
        compose.runOnIdle { vm.setReasoning("high") }
        await { vm.reasoningDeferred.value && !vm.reasoningSaving.value }
        fixture.holdConfigRefusals = true
        fixture.failNextReasoningUpdate = 4001 to "not_found"
        compose.runOnIdle { vm.setReasoning("xhigh") }
        await { fixture.requests.count { it.string("method") == "session.mutate" && it.optJSONObject("params")?.string("operation") == "reasoning" } == 2 }
        fixture.emitNativeEvent("message.complete", json("session_id" to "chat-a", "status" to "completed", "text" to "Synthetic reply"))
        await { vm.chat.value.streamId.isBlank() }
        fixture.releaseHeldRefusals()
        await { !vm.reasoningSaving.value && vm.reasoningPickError.value.isNotBlank() }
        compose.waitForIdle()
        assertFalse(vm.reasoningDeferred.value)
    }

    /**
     * Hermes publishes nothing when it refuses a kept level (`gateway/session_deferred_pick.py:92-93`), so the level is read back. The read at the
     * turn's end can beat the commit `_claim_next` makes after it, so it says nothing; the next frame Hermes publishes for the chat still names the
     * level it runs, and that frame drops the mark, with one short line (REVIEW-SPEED-CONFIG-S1 S2, R2).
     *
     * A chat hears nothing between replies: the app's socket keeps the chat open but subscribes to no events, so Hermes' next word for it arrives on
     * the socket the next reply's stream opens (`NativeGateway.events`). That is the socket this case delivers it on, and it checks it is the one the
     * app reads before the frame is sent: a frame delivered anywhere else would leave the question of R2's fix untested.
     */
    @Test fun aRefusedKeptReasoningPickDropsItsMarkAtHermesOwnNextFrame() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        val committed = vm.chat.value.sessionReasoningEffort
        assertTrue("the chat shows the level Hermes runs before the pick", committed.isNotBlank())
        fixture.deferNextReasoningPick = true
        compose.runOnIdle { vm.setReasoning("high") }
        await { vm.reasoningDeferred.value && !vm.reasoningSaving.value }
        assertEquals("the kept level is shown at once", "high", vm.chat.value.sessionReasoningEffort)
        val reads = reasoningReads(fixture)
        fixture.refuseDeferredPicks()
        // The turn's end read finds the level Hermes still runs: the commit can still follow that frame, so nothing is said and the mark stays.
        await { reasoningReads(fixture) > reads }
        assertEquals("the kept level is still shown", "high", vm.chat.value.sessionReasoningEffort)
        assertEquals("the turn's end read says nothing", "", vm.reasoningPickError.value)
        assertEquals("a refused kept level raises no notice of its own", "", vm.ui.value.notice)
        assertTrue("the kept level keeps its mark", vm.reasoningDeferred.value)
        // Hermes' own next frame for the chat: the next reply's stream, the one socket the app hears the chat on. Hermes settles the picked-up
        // turn's admission when it ends it, so the phone's own send is free again.
        fixture.setCanonicalAdmission(fixture.latestCanonicalAdmission(), "terminal", "completed")
        compose.waitForIdle()
        await { vm.conversationPending.value.isEmpty() }
        val collectors = fixture.liveCollectorSubscriptions.get()
        val sends = fixture.requests.count { it.string("method") == "prompt.submit" }
        compose.runOnIdle {
            vm.composer(TextFieldValue("The reply the refused level waited for"))
            vm.send()
        }
        compose.waitUntil(20_000) { fixture.requests.count { it.string("method") == "prompt.submit" } > sends }
        compose.waitUntil(20_000) { fixture.liveCollectorSubscriptions.get() > collectors && vm.chat.value.streamId.isNotBlank() }
        assertTrue("Hermes' next frame reaches the socket the app reads: ${fixture.nativeSocketMethods.takeLast(12)}", fixture.liveRoutedToCollector())
        // Hermes' own word for the chat on that socket: the claim's session info, still naming the level it runs.
        fixture.emitNativeEvent("session.info", fixture.sessions.getValue("chat-a").getJSONObject("info").copy())
        await { !vm.reasoningDeferred.value && vm.reasoningPickError.value.isNotBlank() }
        assertEquals("the refused level is the one Hermes runs", committed, vm.chat.value.sessionReasoningEffort)
        assertEquals("Not applied.", vm.reasoningPickError.value)
        assertEquals("a level refusal never raises a notice of its own", "", vm.ui.value.notice)
        // Root ruling: the chip says the refusal to TalkBack while that line is on screen, and the kept mark went with it.
        compose.onNodeWithTag("composer-model-effort").assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Not applied."))
        assertFalse("the kept mark is gone once Hermes refused the level", vm.reasoningDeferred.value)
    }

    /**
     * `_claim_next` can commit a kept level after the turn's own `message.complete`, so the read at the turn's end returns the level Hermes still runs.
     * That read decides nothing: the kept level stays shown and unfailed, and Hermes' own session info for the commit settles it with no line (R2).
     */
    @Test fun aKeptLevelSurvivesTheReadThatBeatsHermesCommit() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        val committed = vm.chat.value.sessionReasoningEffort
        assertTrue("the chat shows the level Hermes runs before the pick", committed.isNotBlank())
        fixture.deferNextReasoningPick = true
        compose.runOnIdle { vm.setReasoning("high") }
        await { vm.reasoningDeferred.value && !vm.reasoningSaving.value }
        val reads = reasoningReads(fixture)
        fixture.endDeferredTurnBeforeTheCommit()
        await { reasoningReads(fixture) > reads }
        assertEquals("the turn's end read says nothing", "", vm.reasoningPickError.value)
        assertEquals("the kept level is still shown", "high", vm.chat.value.sessionReasoningEffort)
        assertTrue("the kept level keeps its mark", vm.reasoningDeferred.value)
        // Hermes' claim commits the pick and publishes the session info it now runs.
        fixture.commitDeferredPicks()
        await { !vm.reasoningDeferred.value }
        assertEquals("the level that applied is the one shown", "high", vm.chat.value.sessionReasoningEffort)
        assertEquals("no line under a level that applied", "", vm.reasoningPickError.value)
        assertEquals("", vm.ui.value.notice)
    }

    /**
     * M3's narrow window (R3): the tap reads the shown socket's binding before it hops on IO, so a chat the owner opens while the pick is in flight
     * must still not be rebound by the pick. The socket asks its own binding again as the call goes out, and the pick takes one of its own.
     *
     * The window is only real with a socket that really views the chat — a chat that is merely opened binds nothing to assert against — so this case
     * follows A's turn (its socket holds A), leaves A's pick on the wire unanswered, ends that turn, and opens B: the write that lands afterwards is
     * the pick's, and it must leave the socket on the chat the screen shows.
     */
    @Test fun aPickWhoseShownChatMovedOnIsNotRebound() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        compose.runOnIdle { vm.foreground(true) }
        startFollowedTurn(vm, fixture)
        val shown = requireNotNull(vm.client) { "the app's own connection" }
        assertTrue("the socket the pick takes views the chat on screen", shown.nativeChatBound("chat-a"))
        // A pick in flight: Hermes has the write and has not answered it yet.
        fixture.holdConfigAcknowledgement = true
        val writes = fixture.requests.size
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { fixture.requests.drop(writes).any { it.string("method") == "session.mutate" && it.getJSONObject("params").string("operation") == "model" } }
        // A's turn ends, so nothing holds the socket to A any longer, and the owner opens B while A's pick still waits for its answer.
        fixture.emitNativeEvent("message.complete", json("session_id" to "chat-a", "status" to "completed", "text" to "Synthetic reply"))
        await { vm.chat.value.streamId.isBlank() }
        compose.runOnIdle { vm.selectSession("chat-b") }
        runBlocking { vm.awaitSelection() }
        // The app's own socket binds B as its own open does (a resume on that socket); the pick for A is still on the wire.
        runBlocking { shown.nativeSession("chat-b") }
        await { shown.nativeChatBound("chat-b") }
        fixture.releaseCreateAcknowledgement()
        await { vm.modelSaving.value.isBlank() }
        assertEquals("Hermes got A's pick", "other-model", fixture.sessions.getValue("chat-a").getJSONObject("info").string("model"))
        assertTrue("the chat on screen keeps the socket", shown.nativeChatBound("chat-b"))
        assertFalse("the pick did not rebind it to A", shown.nativeChatBound("chat-a"))
        assertEquals("chat-b", vm.chat.value.sessionId)
        // The seam itself: A's pick taken on the socket the screen no longer shows leaves the screen's chat alone.
        runBlocking {
            shown.configCall("/api/session/update", "POST", json("session_id" to "chat-a", "model" to "another-model", "model_provider" to "fixture"))
        }
        assertEquals("Hermes got the late pick too", "another-model", fixture.sessions.getValue("chat-a").getJSONObject("info").string("model"))
        assertTrue("the chat on screen keeps the socket after a late pick", shown.nativeChatBound("chat-b"))
        assertFalse("the late pick did not rebind it to A", shown.nativeChatBound("chat-a"))
    }

    @Test fun aMessageSentDuringADeferredPickIsNotHeld() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        fixture.deferNextModelPick = true
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelDeferred.value && vm.modelSaving.value.isBlank() }
        val words = "Send while the kept pick waits for the claim"
        compose.runOnIdle {
            vm.composer(TextFieldValue(words))
            vm.send()
        }
        // Hermes applies the kept pick at the claim boundary this message's turn reaches, so nothing is held on the phone.
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        assertEquals(words, fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params").string("text"))
        assertFalse("the row is not waiting on a configuration", vm.chat.value.queued.any { it.text == words && it.notSent() })
    }

    @Test fun aGuardedModelAppliesFromTheSameTap() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        compose.runOnIdle { vm.pickModel("confirm-model", "fixture") }
        await { vm.modelSaving.value.isBlank() && fixture.sessions.getValue("chat-a").getJSONObject("info").string("model") == "confirm-model" }
        val mutations = fixture.requests.filter { it.string("method") == "session.mutate" }
        assertEquals(2, mutations.size)
        assertEquals(mutations[0].getJSONObject("params").string("request_id"), mutations[1].getJSONObject("params").string("request_id"))
        assertEquals("fixture-confirm", mutations[1].getJSONObject("params").getJSONObject("payload").string("confirm"))
        assertNull(vm.form.value)
        assertEquals("", vm.ui.value.notice)
        compose.onNodeWithText("Confirm model change").assertDoesNotExist()
        compose.onNodeWithTag("composer-model-effort").assert(hasText("Confirm Model"))
    }

    @Test fun aDeferredGuardedModelAlsoConfirmsFromTheTap() = withFixture(
        content = { ChatScreen(it) }, prepare = { _, fixture -> fixture.canonicalAuthority = true },
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        startFollowedTurn(vm, fixture)
        fixture.deferNextModelPick = true
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await { vm.modelDeferred.value && fixture.requests.count { it.string("method") == "session.mutate" } == 1 }
        fixture.askToConfirmDeferredModel()
        await { fixture.sessions.getValue("chat-a").getJSONObject("info").string("model") == "other-model" && !vm.modelDeferred.value }
        val mutations = fixture.requests.filter { it.string("method") == "session.mutate" }
        assertEquals(2, mutations.size)
        assertEquals("deferred-fixture-confirm", mutations[1].getJSONObject("params").getJSONObject("payload").string("confirm"))
        assertNull(vm.form.value)
        assertEquals("", vm.ui.value.notice)
    }

    /** fix21c: a model with no reasoning control shows no level, whatever the old model's level was. */
    @Test fun aModelSwitchToAModelWithoutReasoningControlHidesTheLevel() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = emptyList()
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
            vm.openCatalog("Model & provider")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        fun reasoningWrites() = fixture.requests.count { it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning" }
        val before = reasoningWrites()
        modelRow("other-model").performClick()
        await { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() && vm.chat.value.raw.string("model") == "other-model" }
        await {
            val sheet = vm.data.value["picker:reasoning"]
            sheet?.optBoolean("known") == true && sheet.optJSONArray("options")?.length() == 0
        }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-effort").assert(!hasContentDescription("Max", substring = true)).assert(hasText("Other Model"))
        assertEquals("no level is written for a model that has none", before, reasoningWrites())
    }

    /** fix21c control: re-picking the model the chat already runs keeps its level. */
    @Test fun pickingTheModelTheChatAlreadyRunsKeepsItsLevel() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["synthetic-model"] = listOf("high", "xhigh", "max")
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "synthetic-model", "fixture")
            vm.openCatalog("Model & provider")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        await {
            "picker:reasoning" !in vm.refreshing.value &&
                vm.data.value["picker:reasoning"]?.optJSONArray("options")?.strings() == listOf("high", "xhigh", "max")
        }
        val sheetBefore = vm.data.value["picker:reasoning"]
        val readsBefore = capabilityReads(fixture)
        modelRow("synthetic-model").performClick()
        await {
            vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() &&
                capabilityReads(fixture) > readsBefore && vm.data.value["picker:reasoning"] !== sheetBefore
        }
        compose.waitForIdle()
        assertEquals("max", vm.chat.value.sessionReasoningEffort)
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("Max", substring = true))
        assertTrue(fixture.requests.none { it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning" })
    }

    /** fix21c control: a level chosen before the model switch is still the chat's on the next cold start. */
    @Test fun aLevelChosenBeforeAModelSwitchShowsAfterAColdStart() {
        var restarted by mutableStateOf<BeaconViewModel?>(null)
        val store = ViewModelStore()
        withFixture(content = { ChatScreen(restarted ?: it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
            fixture.reasoningEffort = "high"
            fixture.sessionReasoning["chat-a"] = "high"
            fixture.sessions.getValue("chat-a").getJSONObject("info").put("reasoning_effort", "high")
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(sessionReasoningEffort = "high", raw = vm.chat.value.raw.copy().put("reasoning_effort", "high"))
            vm.openCatalog("Model & provider")
        }) { vm, fixture ->
            try {
                await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
                modelRow("other-model").performClick()
                await { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() }
                assertEquals("high", fixture.sessionReasoning["chat-a"])
                val fresh = compose.runOnIdle {
                    ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                }
                runBlocking { fresh.screens.open(fixture.scope) }
                compose.runOnIdle {
                    field(fresh, "cachedOwnerScope", fixture.scope)
                    field(fresh, "client", fixture.client)
                    field(fresh, "sourceScope", fixture.scope.session("chat-a"))
                    flow<AppState>(fresh, "_ui").value = vm.ui.value.copy(connected = true, restoringSession = false)
                    restarted = fresh
                    fresh.selectSession("chat-a")
                }
                runBlocking { fresh.awaitSelection() }
                compose.waitUntil(15_000) { fresh.chat.value.sessionReasoningEffort == "high" }
                compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("High", substring = true))
            } finally {
                compose.runOnUiThread { store.clear() }
            }
        }
    }

    /** A failed capability read leaves the chosen model in place and hides a level it cannot prove, normal and private chats alike. */
    @Test fun aModelSwitchWhoseReasoningReadFailsKeepsTheChosenModelAndStillSends() =
        modelSwitchWhoseReasoningReadFails(privateChat = false)

    @Test fun aPrivateChatModelSwitchWhoseReasoningReadFailsKeepsTheChosenModelAndStillSends() =
        modelSwitchWhoseReasoningReadFails(privateChat = true)

    private fun modelSwitchWhoseReasoningReadFails(privateChat: Boolean) = withFixture(
        // The phone keeps a chat's private mark for good and the fixture numbers new chats the same way every run: an account of its own keeps
        // the mark off the chats later tests create under the shared account.
        owner = if (privateChat) "private-switch-${System.nanoTime()}" else "synthetic-owner",
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            if (privateChat) {
                fixture.canonicalAuthority = true
                vm.newPrivateChat()
            } else {
                aChatOnMax(vm, fixture)
                vm.openCatalog("Model & provider")
            }
        },
    ) { vm, fixture ->
        if (privateChat) {
            await { vm.chat.value.privateChat && vm.chat.value.sessionId.isNotBlank() && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            val privateId = vm.chat.value.sessionId
            compose.runOnIdle {
                fixture.reasoningOptionsByModel["synthetic-model"] = listOf("high", "xhigh", "max")
                fixture.reasoningEffort = "max"
                fixture.sessionReasoning[privateId] = "max"
                fixture.sessions.getValue(privateId).getJSONObject("info").put("reasoning_effort", "max")
                flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(
                    sessionReasoningEffort = "max",
                    raw = vm.chat.value.raw.copy().put("reasoning_effort", "max"),
                )
                vm.openCatalog("Model & provider")
            }
        }
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        val sessionId = vm.chat.value.sessionId
        val acceptedModel = vm.chat.value.raw.string("model")
        forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
        fixture.failReasoningOptions = true
        val rollbacksBefore = modelWritesTo(fixture, acceptedModel)
        modelRow("other-model").performClick()
        await {
            vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() &&
                vm.chat.value.raw.string("model") == "other-model" &&
                fixture.sessions.getValue(sessionId).getJSONObject("info").string("model") == "other-model"
        }
        // A private chat's level can be back before this line, so only a normal chat is required to have dropped it.
        await { (privateChat || vm.chat.value.sessionReasoningEffort.isBlank()) && vm.data.value["picker:reasoning"]?.has("_error") == true }
        compose.waitForIdle()
        assertEquals("the old model is never written back", rollbacksBefore, modelWritesTo(fixture, acceptedModel))
        if (!privateChat) assertEquals("", vm.chat.value.sessionReasoningEffort)
        compose.onNodeWithTag("composer-model-effort").assert(hasText("Other Model")).assert(!hasContentDescription("Max", substring = true))
        if (privateChat) {
            // The chat's own read brings "max" back a moment after the refused one; only then does the chip show whether it is hidden.
            await { vm.chat.value.sessionReasoningEffort == "max" }
            compose.waitForIdle()
            compose.onNodeWithTag("composer-model-effort").assert(hasText("Other Model")).assert(!hasContentDescription("Max", substring = true))
            // A tap on the chip asks again; the old model's level stays away while that read is on its way.
            fixture.holdReasoningOptions.set(true)
            fixture.failReasoningOptions = false
            compose.onNodeWithTag("composer-model-effort").performClick()
            await { fixture.reasoningOptionsHeld.count == 0L }
            compose.waitForIdle()
            compose.onNodeWithTag("composer-model-effort").assert(hasText("Other Model")).assert(!hasContentDescription("Max", substring = true))
            fixture.releaseReasoningOptions.countDown()
        }
        compose.runOnIdle { vm.composer(TextFieldValue("After a failed reasoning read")) }
        compose.runOnIdle { vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        assertEquals("", vm.ui.value.error)
    }

    @Test fun aLateFullReasoningReadCannotTurnAFailedAlignmentIntoKnownChoices() = withFixture(
        content = {}, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
            fixture.holdConfigAcknowledgement = true
            fixture.holdReasoningOptions.set(true)
        },
    ) { vm, fixture ->
        compose.runOnIdle { vm.pickModel("other-model", "fixture") }
        await {
            vm.chat.value.raw.string("model") == "other-model" &&
                fixture.requests.any { it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "model" }
        }
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        await { fixture.reasoningOptionsHeld.count == 0L }
        fixture.failReasoningOptions = true
        fixture.releaseCreateAcknowledgement()
        await { vm.chat.value.sessionReasoningEffort.isBlank() && vm.data.value["picker:reasoning"]?.has("_error") == true }
        fixture.releaseReasoningOptions.countDown()
        await { "picker:reasoning" !in vm.refreshing.value }
        compose.waitForIdle()
        val sheet = vm.data.value.getValue("picker:reasoning")
        assertTrue("the failure stays on screen", sheet.has("_error"))
        assertFalse("no stale choices are merged", sheet.has("options"))
        assertFalse("the model is not promoted to known", sheet.has("known"))
        assertEquals("the failed model switch keeps no level", "", vm.chat.value.sessionReasoningEffort)
        val saved = vm.screens.exact(fixture.scope, "picker:reasoning", effortRequest(vm))?.value
        assertTrue("the saved failure remains", saved?.has("_error") == true)
        assertFalse("the saved record keeps no choices", saved?.has("options") == true)
        assertFalse("the saved record keeps no level", saved?.has("value") == true)
    }

    /**
     * fix21c, under REVIEW-SPEED-CONFIG-S1 R1: when the live capability read fails, the cached answer is what the app has. R1 is explicit that the
     * cache may paint but never decide or write, so the chat keeps the level it runs, the chip shows that real level (Max), the sheet still offers
     * the levels it lists, and Hermes is not written to: it clamps the level itself at the next claim, and the frame that follows says what it runs.
     * e5b33b38 changed the product to this rule and left this case asserting the rule before it (a write of the cached nearest level).
     */
    @Test fun aModelSwitchUsesACachedCapabilityWhenTheReasoningReadFails() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            aChatOnMax(vm, fixture)
            vm.openCatalog("Model & provider")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        await {
            "picker:reasoning" !in vm.refreshing.value &&
                vm.data.value["picker:reasoning"]?.optJSONArray("options")?.strings() == listOf("high", "xhigh", "max")
        }
        val targetRequest = screenRequest("/api/reasoning", mapOf("session_id" to vm.chat.value.sessionId, "model" to "other-model", "provider" to "fixture"))
        runBlocking {
            vm.screens.open(fixture.scope)
            vm.screens.set(fixture.scope, "picker:reasoning",
                json("value" to "low", "options" to JSONArray(listOf("low", "medium", "high")), "known" to true), targetRequest)
        }
        fixture.failReasoningOptions = true
        fun reasoningWrites() = fixture.requests.count {
            it.string("method") == "session.mutate" && it.getJSONObject("params").string("operation") == "reasoning" ||
                it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning"
        }
        val writes = reasoningWrites()
        modelRow("other-model").performClick()
        await { vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() && vm.chat.value.raw.string("model") == "other-model" }
        await {
            val sheet = vm.data.value["picker:reasoning"]
            sheet?.optJSONArray("options")?.strings() == listOf("low", "medium", "high") && sheet?.optString("value") == "max"
        }
        compose.waitForIdle()
        assertEquals("the chat keeps the level it runs", "max", vm.chat.value.sessionReasoningEffort)
        assertEquals("the cache never decides a write", writes, reasoningWrites())
        assertEquals("Hermes keeps the level it runs", "max", fixture.sessionReasoning["chat-a"])
        // The cached answer is what the app has: the chip says the real level Max, and the menu stands its slider on the supported stop High.
        compose.onNodeWithTag("composer-model-effort").assert(hasText("Other Model")).assert(hasContentDescription("Max", substring = true))
        val sheet = requireNotNull(vm.data.value["picker:reasoning"]) { "the reasoning record" }
        assertEquals("the cached levels are still offered, so the owner can pick one", listOf("low", "medium", "high"), sheet.optJSONArray("options")?.strings().orEmpty())
    }

    /** A failed level write keeps the model the owner chose and hides the unproved old level. */
    @Test fun aModelSwitchWhoseReasoningWriteFailsKeepsTheChosenModelAndStillSends() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["other-model"] = listOf("low", "medium", "high")
            aChatOnMax(vm, fixture)
            forgetSavedReasoningFor(vm, fixture, "other-model", "fixture")
            vm.openCatalog("Model & provider")
        },
    ) { vm, fixture ->
        await { vm.data.value["picker:models"]?.rows("groups")?.isNotEmpty() == true }
        val acceptedModel = vm.chat.value.raw.string("model")
        fixture.failNextReasoningUpdate = 503 to "Synthetic reasoning write refused"
        val rollbacksBefore = modelWritesTo(fixture, acceptedModel)
        modelRow("other-model").performClick()
        await {
            vm.modelSaving.value.isBlank() && vm.conversationPending.value.isEmpty() &&
                vm.chat.value.raw.string("model") == "other-model" &&
                fixture.sessions.getValue("chat-a").getJSONObject("info").string("model") == "other-model"
        }
        await {
            vm.chat.value.sessionReasoningEffort.isBlank() &&
                fixture.requests.any { it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning" }
        }
        compose.waitForIdle()
        assertEquals("the old model is never written back", rollbacksBefore, modelWritesTo(fixture, acceptedModel))
        assertEquals("", vm.chat.value.sessionReasoningEffort)
        compose.onNodeWithTag("composer-model-effort").assert(hasText("Other Model")).assert(!hasContentDescription("Max", substring = true))
        assertTrue(fixture.requests.any { it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning" })
        compose.runOnIdle { vm.composer(TextFieldValue("After a failed reasoning write")) }
        compose.runOnIdle { vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        assertEquals("", vm.ui.value.error)
    }

    /** Row 480: chat-a follows the profile's model, so it has none of its own and Hermes answers its level only. */
    private fun aChatWithoutItsOwnModel(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        // Without a model of its own the chat follows the profile, so Hermes' level-only answer is the profile's level.
        fixture.reasoningEffort = "medium"
        vm.storeData("profile-defaults", json("profile" to vm.ui.value.profile, "scope_key" to vm.client?.scope?.key,
            "session_id" to "chat-a", "model" to "synthetic-model", "reasoning_effort" to "medium"))
        val raw = JSONObject(vm.chat.value.raw.toString()).apply {
            remove("model"); remove("model_provider"); remove("reasoning_effort"); remove("reasoning")
        }
        flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = raw)
    }

    /** Row 480: the choices read failing is not the level read failing — the level this model runs stays on the chip and the menu still says why. */
    @Test fun aFailedChoicesReadKeepsTheLevelThatBelongsToThisModel() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            aChatOnMax(vm, fixture)
            forgetSavedReasoning(vm, fixture)
            fixture.failReasoningOptions = true
        },
    ) { vm, fixture ->
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-effort").performClick()
        await { "picker:reasoning" !in vm.refreshing.value && vm.data.value["picker:reasoning"]?.has("_error") == true }
        compose.waitForIdle()
        compose.onAllNodesWithTag("composer-effort-retry").assertCountEquals(1)
        val keepsLevel = runCatching { compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("Max", substring = true)) }.isSuccess
        assertTrue("a failed read of the choices keeps the level that belongs to this model", keepsLevel)
    }

    /** Row 480: a chat with no model of its own is answered with a level only, so the menu names the level instead of waiting on choices that never come. */
    @Test fun aChatWithoutItsOwnModelShowsItsLevelInsteadOfWorking() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture -> aChatWithoutItsOwnModel(vm, fixture) },
    ) { vm, _ ->
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-effort").performClick()
        await { "picker:reasoning" !in vm.refreshing.value && vm.data.value["picker:reasoning"]?.has("value") == true }
        compose.waitForIdle()
        val inMenu = hasAnyAncestor(hasTestTag("composer-model-menu"))
        val menus = compose.onAllNodes(hasTestTag("composer-model-menu"), useUnmergedTree = true).fetchSemanticsNodes().size
        val said = compose.onAllNodes(inMenu, useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { text -> text.text }.orEmpty() }
        assertTrue("a chat without its own model shows the level Hermes answered, not Working (menus=$menus said=$said record=${vm.data.value["picker:reasoning"]})",
            "Medium" in said && "Working..." !in said)
    }

    /** Row 480: while a chat with its own model waits for its choices, the level stays on the chip and the menu says Working. */
    @Test fun aNormalChatWithChoicesLoadingKeepsWorkingWithItsLevel() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["synthetic-model"] = listOf("high", "xhigh", "max")
            aChatOnMax(vm, fixture)
            forgetSavedReasoning(vm, fixture)
            fixture.holdReasoningOptions.set(true)
        },
    ) { vm, fixture ->
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-effort").performClick()
        await { fixture.reasoningOptionsHeld.count == 0L }
        compose.waitForIdle()
        val inMenu = hasAnyAncestor(hasTestTag("composer-model-menu"))
        val said = compose.onAllNodes(inMenu, useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { text -> text.text }.orEmpty() }
        assertTrue("a normal chat waiting for choices keeps Working... with Max (said=$said)",
            "Working..." in said && "Max" in said)
        fixture.releaseReasoningOptions.countDown()
    }

    /**
     * 522 D: while the chat's own answer is held, the small menu takes the levels from the kept model list, so its slider stands in the
     * menu's first frame on the level the chat runs — said with the same word the model page gives that level.
     */
    @Test fun theMenusSliderStandsOnTheKeptModelsLevelsWhileTheChatsAnswerIsHeld() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["synthetic-model"] = listOf("low", "high")
            fixture.modelCapabilities["synthetic-model"] = json(
                "reasoning_efforts" to JSONArray(listOf("none", "low", "medium", "high", "xhigh", "max")), "can_disable_reasoning" to true)
            fixture.sessionReasoning["chat-a"] = "high"
            fixture.sessions.getValue("chat-a").getJSONObject("info").put("reasoning_effort", "high")
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(sessionReasoningEffort = "high",
                raw = vm.chat.value.raw.copy().put("reasoning_effort", "high"))
            fixture.holdReasoningOptions.set(true)
        },
    ) { vm, fixture ->
        try {
            compose.waitForIdle()
            compose.onNodeWithTag("composer-model-effort").performClick()
            await { fixture.reasoningOptionsHeld.count == 0L }
            await { compose.onAllNodesWithTag("composer-effort-slider").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            // The level alone is read apart from the choices and may be there already.
            assertTrue("the chat's own choices are still on their way", vm.data.value["picker:reasoning"]?.has("options") != true)
            compose.onAllNodesWithTag("composer-effort-retry").assertCountEquals(0)
            // The chat runs "high"; the kept list's stop for that word says High, the word the page gives that level.
            compose.onNodeWithTag("composer-effort-slider")
                .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "High"))
        } finally { fixture.releaseReasoningOptions.countDown() }
        await { vm.data.value["picker:reasoning"]?.optJSONArray("options")?.strings() == listOf("low", "high") }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-effort-slider")
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "High"))
        compose.runOnIdle { vm.openCatalog("Model & provider") }
        await { compose.onAllNodesWithTag("reasoning-level:high").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("reasoning-level:high").assert(hasText("High"))
    }


    /** 522: the chat's own answer brings another list of levels while the finger is on the slider. What the finger chose is what Hermes gets. */
    @Test fun aSlideKeepsItsChoiceWhenTheChatsAnswerArrivesUnderTheFinger() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["synthetic-model"] = listOf("low", "high", "max")
            fixture.modelCapabilities["synthetic-model"] = json(
                "reasoning_efforts" to JSONArray(listOf("none", "low", "medium", "high", "xhigh", "max")), "can_disable_reasoning" to true)
            fixture.sessionReasoning["chat-a"] = "high"
            fixture.sessions.getValue("chat-a").getJSONObject("info").put("reasoning_effort", "high")
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(sessionReasoningEffort = "high",
                raw = vm.chat.value.raw.copy().put("reasoning_effort", "high"))
            fixture.holdReasoningOptions.set(true)
        },
    ) { vm, fixture ->
        val slider = compose.onNodeWithTag("composer-effort-slider")
        try {
            compose.waitForIdle()
            compose.onNodeWithTag("composer-model-effort").performClick()
            await { fixture.reasoningOptionsHeld.count == 0L }
            await { compose.onAllNodesWithTag("composer-effort-slider").fetchSemanticsNodes().isNotEmpty() }
            slider.performTouchInput { down(center); moveTo(centerRight - Offset(2f, 0f)) }
            slider.assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Max"))
        } finally { fixture.releaseReasoningOptions.countDown() }
        await { vm.data.value["picker:reasoning"]?.optJSONArray("options")?.strings() == listOf("low", "high", "max") }
        slider.assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Max"))
        slider.performTouchInput { up() }
        await { fixture.sessionReasoning["chat-a"] == "max" }
    }

    @Test fun theOpenChipMenuKeepsTheDragWhenTheChatNamesItsProvider() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            aChatOnMax(vm, fixture)
            fixture.reasoningEffort = "high"
            fixture.sessionReasoning["chat-a"] = "high"
            fixture.sessions.getValue("chat-a").getJSONObject("info").put("reasoning_effort", "high")
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(sessionReasoningEffort = "high",
                raw = vm.chat.value.raw.copy().put("reasoning_effort", "high"))
            for (provider in listOf("", "fixture")) forgetSavedReasoningFor(vm, fixture, "synthetic-model", provider)
        },
    ) { vm, fixture ->
        val slider = compose.onNodeWithTag("composer-effort-slider")
        assertEquals("", vm.chat.value.raw.string("model_provider"))
        compose.onNodeWithTag("composer-model-effort").performClick()
        await { compose.onAllNodesWithTag("composer-effort-slider").fetchSemanticsNodes().isNotEmpty() }
        slider.performTouchInput { down(center); moveTo(centerRight - Offset(2f, 0f)) }
        fixture.failReasoningOptions = true
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().put("model_provider", "fixture")) }
        await { vm.data.value["picker:reasoning"]?.has("_error") == true }
        slider.assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Max"))
        slider.performTouchInput { up() }
        await { fixture.sessionReasoning["chat-a"] == "max" }
    }

    @Test fun aHeldSliderNeedsANewTouchAfterTheProviderChanges() {
        val levels = listOf("low", "high", "max")
        fun provider(vm: BeaconViewModel, name: String) { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().put("model_provider", name)) }
        withFixture(content = { ChatScreen(it) }, prepare = { vm, fixture ->
            aChatOnMax(vm, fixture)
            fixture.reasoningOptionsByModel["synthetic-model"] = levels
            for (name in listOf("", "fixture", "other-fixture")) forgetSavedReasoningFor(vm, fixture, "synthetic-model", name)
            provider(vm, "fixture")
        }) { vm, fixture ->
            val slider = compose.onNodeWithTag("composer-effort-slider")
            fun says(level: String) = compose.onAllNodes(hasTestTag("composer-effort-slider") and
                androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, level)).fetchSemanticsNodes().isNotEmpty()
            fun saves() = fixture.requests.filter { it.string("method") == "config.set" && it.optJSONObject("params")?.string("key") == "reasoning" }
            compose.onNodeWithTag("composer-model-effort").performClick()
            await { says("Max") }
            // From its right end, as a finger takes "Max". Material's slider reports 10 dp more at each end than it takes touches on.
            slider.performTouchInput { down(centerRight - Offset(12.dp.toPx(), 0f)); moveTo(center) }
            compose.waitForIdle()
            assertTrue("the touch holds the slider", says("High"))
            compose.runOnIdle { provider(vm, "other-fixture") }
            await { says("Max") }
            slider.performTouchInput { moveTo(centerLeft + Offset(2f, 0f)); up() }
            compose.waitForIdle()
            assertEquals("max", vm.chat.value.sessionReasoningEffort)
            assertEquals("max", fixture.sessionReasoning["chat-a"])
            assertEquals("the old gesture must not start a save", emptyList<JSONObject>(), saves())
            slider.performTouchInput { click(centerLeft + Offset(12.dp.toPx(), 0f)) }
            await { fixture.sessionReasoning["chat-a"] == "low" }
            assertEquals("one save, by the new touch", 1, saves().size)
        }
    }

    /** 545: a model offering eight levels gives the slider eight stops, in Hermes' order, with Ultra at the right end. */
    @Test fun everyOfferedLevelIsItsOwnSliderStopAndTheRightEndIsUltra() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            aChatOnMax(vm, fixture)
            fixture.reasoningOptionsByModel["synthetic-model"] = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")
            for (name in listOf("", "fixture")) forgetSavedReasoningFor(vm, fixture, "synthetic-model", name)
        },
    ) { vm, fixture ->
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("Max", substring = true))
        compose.onNodeWithTag("composer-model-effort").performClick()
        await { compose.onAllNodesWithTag("composer-effort-slider").fetchSemanticsNodes().isNotEmpty() }
        val slider = compose.onNodeWithTag("composer-effort-slider")
        fun says(label: String) = compose.onAllNodes(hasTestTag("composer-effort-slider") and
            androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)).fetchSemanticsNodes().isNotEmpty()
        await { says("Max") }
        val labels = listOf("None", "Minimal", "Low", "Medium", "High", "XHigh", "Max", "Ultra")
        val range = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals("eight stops are seven steps from end to end", androidx.compose.ui.semantics.ProgressBarRangeInfo(6f, 0f..7f, 6), range)
        fun moveToStop(index: Int, first: Boolean = false) {
            slider.performTouchInput {
                val inset = 12.dp.toPx()
                val usable = centerRight.x - centerLeft.x - inset * 2
                val at = Offset(inset + usable * index / 7f, centerY)
                if (first) { down(center); moveTo(at) } else moveTo(at)
            }
        }
        moveToStop(0, first = true)
        await { says("None") }
        for (index in 1..labels.lastIndex) {
            moveToStop(index)
            await { says(labels[index]) }
        }
        slider.performTouchInput { up() }
        await { fixture.sessionReasoning["chat-a"] == "ultra" && !vm.reasoningSaving.value }
        assertEquals("Hermes receives the level at the right end", "ultra", vm.chat.value.sessionReasoningEffort)
        assertEquals("ultra", fixture.sessionReasoning["chat-a"])
    }

    /** 545: a chat on Ultra with a model ending at Max keeps its name and its level; only a slide sends the chosen High. */
    @Test fun savedUltraBeyondTheModelsLadderStaysUltraAndSendsOnlyAfterASlide() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningOptionsByModel["synthetic-model"] = listOf("low", "medium", "high", "max")
            fixture.reasoningEffort = "ultra"
            fixture.sessionReasoning["chat-a"] = "ultra"
            fixture.sessions.getValue("chat-a").getJSONObject("info").put("reasoning_effort", "ultra")
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(sessionReasoningEffort = "ultra",
                raw = vm.chat.value.raw.copy().put("reasoning_effort", "ultra"))
            for (name in listOf("", "fixture")) forgetSavedReasoningFor(vm, fixture, "synthetic-model", name)
        },
    ) { vm, fixture ->
        fun reasoningWrites() = fixture.requests.count {
            it.string("method") == "session.mutate" && it.getJSONObject("params").string("operation") == "reasoning" ||
                it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "reasoning"
        }
        val writesBefore = reasoningWrites()
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("Ultra", substring = true))
        compose.onNodeWithTag("composer-model-effort").performClick()
        await { compose.onAllNodesWithTag("composer-effort-slider").fetchSemanticsNodes().isNotEmpty() }
        val slider = compose.onNodeWithTag("composer-effort-slider")
        val inMenu = hasAnyAncestor(hasTestTag("composer-model-menu"))
        val said = compose.onAllNodes(inMenu, useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text)?.map { text -> text.text }.orEmpty() }
        assertTrue("the menu says the real level Ultra (said=$said)", "Ultra" in said)
        fun says(label: String) = compose.onAllNodes(hasTestTag("composer-effort-slider") and
            androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)).fetchSemanticsNodes().isNotEmpty()
        await { says("Ultra") }
        assertEquals("the slider stands at Max, the level Hermes really sends", 3f,
            slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current)
        assertEquals("nothing is sent before the finger moves it", writesBefore, reasoningWrites())
        fun slide(vararg places: Float) = slider.performTouchInput {
            val inset = 12.dp.toPx()
            val usable = centerRight.x - centerLeft.x - inset * 2
            down(Offset(inset + usable, centerY))
            for (place in places) moveTo(Offset(inset + usable * place, centerY))
            up()
        }
        slide(2 / 3f, 1f)
        compose.waitForIdle()
        assertTrue("back where it stood, the saved level stays", says("Ultra"))
        assertEquals("a slide away and back sends nothing", writesBefore, reasoningWrites())
        slide(2 / 3f)
        await { fixture.sessionReasoning["chat-a"] == "high" && !vm.reasoningSaving.value }
        assertEquals("sliding to High sends high", "high", vm.chat.value.sessionReasoningEffort)
        assertEquals("high", fixture.sessionReasoning["chat-a"])
        assertEquals("one level is sent, by the move", writesBefore + 1, reasoningWrites())
    }

    /** Row 480: that level answer is the whole answer, so the next open shows the record instead of asking Hermes again. */
    @Test fun aChatWithoutItsOwnModelAsksHermesOnce() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture -> aChatWithoutItsOwnModel(vm, fixture) },
    ) { vm, fixture ->
        fun levelReads() = fixture.requests.count { it.string("method") == "config.get" && it.optJSONObject("params")?.optString("key") == "reasoning" }
        compose.waitForIdle()
        compose.runOnIdle { forgetSavedReasoning(vm, fixture) }
        val before = levelReads()
        compose.runOnIdle { vm.loadComposerReasoning(force = false) }
        await { levelReads() > before }
        await { "picker:reasoning" !in vm.refreshing.value }
        compose.runOnIdle { vm.loadComposerReasoning(force = false) }
        compose.waitForIdle()
        val reads = levelReads() - before
        assertTrue("a chat without its own model asks Hermes at most once ($reads reads for two opens)", reads <= 1)
    }

    private fun modelWritesTo(fixture: NativeExperienceFixture, model: String) = fixture.requests.count {
        it.string("method") == "config.set" && it.getJSONObject("params").string("key") == "model" &&
            it.getJSONObject("params").string("value").substringBefore(" --provider ") == model
    }
    private fun capabilityReads(fixture: NativeExperienceFixture) = fixture.requests.count { it.string("path") == "/api/plugins/beacon/admin/model-capabilities" }
    private fun forgetSavedReasoning(vm: BeaconViewModel, fixture: NativeExperienceFixture) =
        runBlocking { vm.screens.open(fixture.scope); vm.screens.remove(fixture.scope, "picker:reasoning", effortRequest(vm)) }
    private fun forgetSavedReasoningFor(vm: BeaconViewModel, fixture: NativeExperienceFixture, model: String, provider: String) =
        runBlocking {
            vm.screens.open(fixture.scope)
            vm.screens.remove(fixture.scope, "picker:reasoning",
                screenRequest("/api/reasoning", mapOf("session_id" to vm.chat.value.sessionId, "model" to model, "provider" to provider)))
        }

    /** fix-ux P0-1: a reasoning read that fails says so in the sheet with Retry (no skeleton, no banner behind it), and a later level read keeps that. */
    @Test fun aFailedReasoningReadShowsRetryInTheReasoningSheet() = withFixture(content = { NativeCatalog(it) }) { vm, fixture ->
        forgetSavedReasoning(vm, fixture)
        fixture.failReasoningOptions = true
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        await { capabilityReads(fixture) >= 1 && "picker:reasoning" !in vm.refreshing.value }
        compose.waitForIdle()
        compose.onNodeWithText("Couldn't load reasoning").assertIsDisplayed()
        compose.onAllNodesWithTag("reasoning-skeleton").assertCountEquals(0)
        assertEquals("the sheet says it; no banner behind the sheet", "", vm.ui.value.error)
        // The chat screen asks for the chat's level on its own; that answer must not put the skeleton back.
        refreshEffort(vm)
        compose.waitForIdle()
        compose.onNodeWithText("Couldn't load reasoning").assertIsDisplayed()
        compose.onAllNodesWithTag("reasoning-skeleton").assertCountEquals(0)
        fixture.failReasoningOptions = false
        val before = capabilityReads(fixture)
        compose.onNodeWithText("Retry").performClick()
        await { capabilityReads(fixture) > before && vm.data.value["picker:reasoning"]?.has("options") == true }
        compose.onNodeWithTag("reasoning-level:low").assertIsDisplayed()
    }

    /** fix-ux P0-1: the model sheet's Current card says the same, and its Retry asks for the reasoning choices again (not only the models). */
    @Test fun aFailedReasoningReadInTheModelSheetRetriesTheReasoningRead() = withFixture(content = { NativeCatalog(it) }) { vm, fixture ->
        forgetSavedReasoning(vm, fixture)
        fixture.failReasoningOptions = true
        compose.runOnIdle { vm.openCatalog("Model & provider") }
        await { capabilityReads(fixture) >= 1 && "picker:reasoning" !in vm.refreshing.value && vm.data.value["picker:models"] != null }
        compose.waitForIdle()
        val inCurrent = androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("model-current"))
        compose.onNode(hasText("Couldn't load reasoning") and inCurrent).assertIsDisplayed()
        compose.onAllNodesWithTag("reasoning-loading").assertCountEquals(0)
        assertEquals("", vm.ui.value.error)
        fixture.failReasoningOptions = false
        val before = capabilityReads(fixture)
        compose.onNode(hasText("Retry") and inCurrent).performClick()
        await { capabilityReads(fixture) > before && vm.data.value["picker:reasoning"]?.has("options") == true }
        compose.onNodeWithTag("reasoning-level:low").assertIsDisplayed()
    }

    /** fix-ux P0-1: a chat on the profile's default model (none of its own, as in the review's repro): its level is the whole answer, so a Retry that works clears the failure. */
    @Test fun aChatOnTheProfileDefaultClearsItsReasoningFailureWhenRetryWorks() = withFixture(content = { NativeCatalog(it) }) { vm, fixture ->
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().put("model", "").put("model_provider", "")) }
        forgetSavedReasoning(vm, fixture)
        fixture.failingResumes.set(1)
        compose.runOnIdle { vm.openCatalog("Model & provider") }
        val inCurrent = androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("model-current"))
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("Couldn't load reasoning") and inCurrent).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("", vm.ui.value.error)
        compose.onNode(hasText("Retry") and inCurrent).performClick()
        await { "picker:reasoning" !in vm.refreshing.value && vm.data.value["picker:reasoning"]?.has("value") == true }
        compose.waitForIdle()
        compose.onAllNodes(hasText("Couldn't load reasoning") and inCurrent).assertCountEquals(0)
    }

    /**
     * fix-ux2 (review SHOULD #1): the owner picks another model, the chat's own read of that model's levels never lands, and the sheet's read fails too.
     * The Current card must say so; it must not offer the levels of the model the chat had before.
     */
    @Test fun aModelSheetAfterAModelChangeAndAFailedReadDoesNotOfferTheOldLevels() = withFixture(content = { NativeCatalog(it) }) { vm, fixture ->
        forgetSavedReasoning(vm, fixture)
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        await { vm.data.value["picker:reasoning"]?.has("options") == true && "picker:reasoning" !in vm.refreshing.value }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().put("model", "other-model")) }
        forgetSavedReasoning(vm, fixture)
        fixture.failReasoningOptions = true
        val before = capabilityReads(fixture)
        compose.runOnIdle { vm.openCatalog("Model & provider") }
        await { capabilityReads(fixture) > before && "picker:reasoning" !in vm.refreshing.value && vm.data.value["picker:models"] != null }
        compose.waitForIdle()
        val inCurrent = androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("model-current"))
        compose.onNode(hasText("Couldn't load reasoning") and inCurrent).assertIsDisplayed()
        for (level in fixture.reasoningOptions) compose.onAllNodesWithTag("reasoning-level:$level").assertCountEquals(0)
    }

    /** fix-ux2 (review NIT #4): the model sheet's Retry shows the same progress as opening it, not the old error, while the read runs. */
    @Test fun aModelSheetRetryShowsProgressWhileTheReadRuns() = withFixture(content = { NativeCatalog(it) }) { vm, fixture ->
        forgetSavedReasoning(vm, fixture)
        fixture.failReasoningOptions = true
        compose.runOnIdle { vm.openCatalog("Model & provider") }
        await { capabilityReads(fixture) >= 1 && "picker:reasoning" !in vm.refreshing.value && vm.data.value["picker:models"] != null }
        compose.waitForIdle()
        val inCurrent = androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("model-current"))
        compose.onNode(hasText("Couldn't load reasoning") and inCurrent).assertIsDisplayed()
        fixture.failReasoningOptions = false
        fixture.holdReasoningOptions.set(true)
        compose.onNode(hasText("Retry") and inCurrent).performClick()
        await { fixture.reasoningOptionsHeld.count == 0L }
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-loading").assertIsDisplayed()
        compose.onAllNodes(hasText("Couldn't load reasoning") and inCurrent).assertCountEquals(0)
        fixture.releaseReasoningOptions.countDown()
        await { "picker:reasoning" !in vm.refreshing.value && vm.data.value["picker:reasoning"]?.has("options") == true }
        compose.onNodeWithTag("reasoning-level:low").assertIsDisplayed()
    }

    /**
     * fix-ux P1-5: Hermes refuses to resume a chat whose working folder is gone (4001 invalid_params, field cwd). context-129 part 4 (A2, Root msg_f65105ce9376):
     * reading Usage never resumes a chat, so on Hermes' stock socket that refusal cannot come: the page opens as for any chat, with its title and what Hermes
     * stored, no folder error, no Retry that cannot work and no banner.
     */
    @Test fun usageOfAChatWhoseFolderIsGoneOpensWithoutResumingIt() {
        val shown = mutableStateOf(false)
        withFixture(content = { if (shown.value) NativeAdministration(it, "Session usage") }) { vm, fixture ->
            val key = "native-usage:${vm.ui.value.profile}:chat-a"
            runBlocking { vm.screens.open(fixture.scope); vm.screens.remove(fixture.scope, key, screenRequest("/api/session/usage", mapOf("session_id" to "chat-a"))) }
            fixture.missingFolderOnResume = "chat-a"
            compose.runOnIdle { flow<Map<String, JSONObject>>(vm, "_data").let { it.value = it.value - key }; shown.value = true }
            await { vm.data.value[key] != null && key !in vm.refreshing.value }
            compose.waitForIdle()
            compose.onNodeWithTag("usage-hero").assertIsDisplayed()
            compose.onNodeWithText("Travel planning").assertIsDisplayed()
            compose.onAllNodesWithText("This chat's folder is missing.").assertCountEquals(0)
            compose.onAllNodesWithText("Retry").assertCountEquals(0)
            val ringResumes = fixture.requests.zipWithNext().count { (one, next) -> one.string("method") == "session.resume" && next.string("method") in setOf("session.usage", "session.stats", "session.context_breakdown") }
            assertEquals("reading Usage resumed the chat: ${fixture.requests.map { it.string("method") }}", 0, ringResumes)
            assertEquals("no banner", "", vm.ui.value.error)
        }
    }

    private fun refreshEffort(vm: BeaconViewModel) = runBlocking { withContext(Dispatchers.Main) { vm.refreshChatEffort() } }

    private fun effortRequest(vm: BeaconViewModel) = screenRequest("/api/reasoning", mapOf(
        "session_id" to vm.chat.value.sessionId, "model" to vm.chat.value.raw.string("model"), "provider" to vm.chat.value.raw.string("model_provider")))

    @Test fun unboundLegacyInventoryDoesNotCacheAnotherProfilesEffort() = withFixture(content = {}) { vm, fixture ->
        val request = effortRequest(vm)
        runBlocking { vm.screens.open(fixture.scope); vm.screens.remove(fixture.scope, "picker:reasoning", request) }
        // Only the other profile's copy of chat-a is live. Legacy rows omit their owning profile.
        val foreign = "runtime-other-profile"
        fixture.legacyInventory = JSONArray().put(json("session_key" to "chat-a", "id" to foreign, "status" to "idle"))
        fixture.sessionReasoning["other-profile"] = "xhigh"
        refreshEffort(vm)
        assertTrue(fixture.requests.any { it.string("method") == "session.active_list" })
        assertFalse("queried another profile's runtime", fixture.requests.any { it.string("method") == "config.get" && it.optJSONObject("params")?.string("session_id") == foreign })
        assertNull(vm.screens.exact(fixture.scope, "picker:reasoning", request))
        assertEquals("", vm.chat.value.sessionReasoningEffort)
    }

    private fun overlappingEffortReads(pickerFinishesFirst: Boolean) = withFixture(content = {}) { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.sessionReasoning["chat-a"] = "low"
        val request = effortRequest(vm)
        runBlocking {
            vm.screens.open(fixture.scope)
            vm.screens.set(fixture.scope, "picker:reasoning",
                json("value" to "low", "options" to JSONArray(listOf("none")), "known" to true,
                    "reasoning_efforts_declared" to false, "can_disable_reasoning" to true), request)
        }
        fixture.holdReasoningOptions.set(true)
        compose.runOnIdle { vm.openCatalog("Reasoning") }
        await { fixture.reasoningOptionsHeld.count == 0L } // The picker has Low, but still needs its options.
        fixture.sessionReasoning["chat-a"] = "high"
        fixture.holdNextReasoningRead.set(pickerFinishesFirst)
        val passive = compose.runOnIdle { vm.viewModelScope.launch { vm.refreshChatEffort() } }
        if (pickerFinishesFirst) {
            await { fixture.reasoningReadHeld.count == 0L }
            fixture.releaseReasoningOptions.countDown()
            await { "picker:reasoning" !in vm.refreshing.value }
            fixture.releaseCreateAcknowledgement()
        } else {
            runBlocking { passive.join() }
            assertEquals("high", vm.chat.value.sessionReasoningEffort)
            fixture.releaseReasoningOptions.countDown()
        }
        runBlocking { passive.join() }
        await { "picker:reasoning" !in vm.refreshing.value }
        assertEquals("newer effort on chip", "high", vm.chat.value.sessionReasoningEffort)
        val sheet = vm.data.value.getValue("picker:reasoning")
        assertEquals("high", sheet.getString("value"))
        assertEquals(fixture.reasoningOptions, sheet.getJSONArray("options").strings())
        assertTrue("the full read replaces the cached disable flag", sheet.isNull("can_disable_reasoning"))
        assertTrue("the full read replaces the cached declaration flag", sheet.isNull("reasoning_efforts_declared"))
        assertEquals("high", vm.screens.exact(fixture.scope, "picker:reasoning", request)?.value?.string("value"))
    }

    @Test fun slowPickerCannotOverwriteTheForegroundEffort() = overlappingEffortReads(false)
    @Test fun foregroundEffortArrivingAfterPickerKeepsTheOptions() = overlappingEffortReads(true)

    @Test fun reloadingANewModelOrProviderLeavesEffortUnknownUntilItsOwnRead() = withFixture(content = {}) { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.sessionReasoning["chat-a"] = "xhigh"
        runBlocking { vm.screens.clear(fixture.scope); vm.screens.open(fixture.scope) }
        val info = fixture.sessions.getValue("chat-a").getJSONObject("info")
        for ((fieldName, value) in listOf("model" to "r5-model", "provider" to "r5-provider")) {
            compose.runOnIdle { vm.selectSession("chat-a", reopen = true) }
            runBlocking { vm.awaitSelection() }
            refreshEffort(vm)
            assertEquals("xhigh", vm.chat.value.sessionReasoningEffort)
            info.put(fieldName, value)
            compose.runOnIdle { vm.selectSession("chat-a", reopen = true) }
            runBlocking { vm.awaitSelection() }
            assertEquals(value, vm.chat.value.raw.string(if (fieldName == "provider") "model_provider" else fieldName))
            assertEquals("effort after changing $fieldName", "", vm.chat.value.sessionReasoningEffort)
        }
    }

    @Test fun confirmedEffortSurvivesLeavingTheChatBeforeReadback() = withFixture(content = {}) { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.persistReasoningInRow = false
        fixture.sessionReasoning["chat-a"] = "low"
        compose.runOnIdle { vm.selectSession("chat-a") }
        runBlocking { vm.awaitSelection() }
        refreshEffort(vm)
        val request = effortRequest(vm)
        assertEquals("low", vm.chat.value.sessionReasoningEffort)
        fixture.holdNextReasoningRead.set(true)
        compose.runOnIdle { vm.setReasoning("high") }
        await { fixture.reasoningReadHeld.count == 0L && fixture.sessionReasoning["chat-a"] == "high" }
        compose.runOnIdle { vm.selectSession("chat-b") }
        runBlocking { vm.awaitSelection() }
        val other = vm.chat.value.sessionReasoningEffort
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() }
        assertEquals("chat-b", vm.chat.value.sessionId)
        assertEquals(other, vm.chat.value.sessionReasoningEffort)
        // The save writes the phone's copy in a job of its own, after the action ends. Under either name: the provider can arrive with the pick.
        fun saved() = runBlocking { app.cache.read(fixture.scope.copy(profile = ""), "screens") }?.let(::JSONObject)?.rows("e").orEmpty()
            .filter { it.string("p") == fixture.scope.profile && it.string("r").startsWith(request.substringBeforeLast(',')) }
            .map { it.string("r") to it.optJSONObject("d")?.string("value") }
        runCatching { compose.waitUntil(10_000) { saved().any { it.second == "high" } } }
        assertTrue("durable chat A effort, asked $request, saved ${saved()}", saved().any { it.second == "high" })
        compose.runOnIdle {
            field(vm, "cachedOwnerScope", fixture.scope)
            field(vm, "client", null)
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
            vm.selectSession("chat-a")
        }
        runBlocking { vm.awaitSelection() }
        assertEquals("high", vm.chat.value.sessionReasoningEffort)
    }

    @Test fun coldPassiveRefreshReadsSavedSignInOffTheMainThread() = withFixture(content = {}) { vm, fixture ->
        fixture.canonicalAuthority = true
        val mainThread = android.os.Looper.getMainLooper().thread
        val reads = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val prefs = app.getSharedPreferences("r5-synthetic-auth", android.content.Context.MODE_PRIVATE)
        val context = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) = object : android.content.SharedPreferences by prefs {
                override fun getString(key: String?, defValue: String?): String? {
                    reads += Thread.currentThread() === mainThread
                    return prefs.getString(key, defValue)
                }
            }
        }
        val store = AuthStore(context, app.cipher)
        val auth = fixture.client.auth.copy(cookies = listOf("__Host-hermes_session_rt=fixture-cookie; Path=/; Secure; HttpOnly"))
        runBlocking { store.persist(auth) }
        val cold = fixture.clientFor(auth, store)
        try {
            compose.runOnIdle { field(vm, "client", cold) }
            reads.clear()
            refreshEffort(vm)
            assertEquals(fixture.reasoningEffort, vm.chat.value.sessionReasoningEffort)
            assertTrue("cold admission read the encrypted record", reads.isNotEmpty())
            assertFalse("saved sign-in read on the main thread", true in reads)
        } finally {
            cold.closeNative()
            runBlocking { store.remove(auth.origin) }
        }
    }

    @Test fun readbackFromAnEarlierSignInCannotChangeTheNewSignInsCache() = withFixture(content = {}) { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.persistReasoningInRow = false
        val auth = fixture.client.auth.copy(cookies = listOf("__Host-hermes_session_rt=fixture-cookie; Path=/; Secure; HttpOnly"))
        runBlocking { app.auth.persist(auth) }
        fixture.sessionReasoning["chat-a"] = "low"
        refreshEffort(vm)
        fixture.holdNextReasoningRead.set(true)
        compose.runOnIdle { vm.setReasoning("high") }
        await { fixture.reasoningReadHeld.count == 0L }
        assertEquals("high", fixture.sessionReasoning["chat-a"])
        runBlocking { app.auth.persist(auth) } // A fresh sign-in to the same account gets its own admission.
        fixture.sessionReasoning["chat-a"] = "medium"
        fixture.releaseCreateAcknowledgement()
        // The held answer still says high. Only a new read, which a pick that did not count starts, knows medium.
        await { vm.conversationPending.value.isEmpty() && vm.chat.value.sessionReasoningEffort == "medium" }
        assertEquals("medium", vm.screens.exact(fixture.scope, "picker:reasoning", effortRequest(vm))?.value?.string("value"))
    }

    @Test fun passiveComposerWaitsForTheLegacyRuntimeBeforeShowingAnEffort() = withFixture(
        content = { ChatScreen(it) }, prepare = { vm, fixture ->
            fixture.reasoningEffort = "max"
            fixture.sessionReasoning["chat-a"] = "xhigh"
            runBlocking { fixture.client.nativeSession("chat-a") }
            fixture.requests.clear()
            fixture.unseenTurns += "chat-a"
            fixture.holdActiveListAcknowledgement = true
            val raw = vm.chat.value.raw.copy().put("model_config", """{"provider":"fixture"}""").apply { remove("runtime_session_id") }
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = raw)
        },
    ) { vm, fixture ->
        await { fixture.requests.any { it.string("method") == "session.active_list" } && vm.data.value["profile-defaults"]?.string("reasoning_effort") == "max" }
        compose.onNodeWithTag("composer-model-effort").assert(!hasContentDescription("Max", substring = true))
        fixture.releaseCreateAcknowledgement()
        await { vm.chat.value.sessionReasoningEffort == "xhigh" }
        compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription("XHigh", substring = true))
        assertTrue(fixture.requests.any { it.string("method") == "config.get" && it.getJSONObject("params").let { p -> p.string("key") == "reasoning" && p.string("session_id") == "runtime-chat-a" } })
        // The full screen also reads approvals and usage; those live readers may resume. The effort refresh itself is what must stay passive.
        fixture.requests.clear()
        runBlocking { withContext(Dispatchers.Main) { vm.refreshChatEffort() } }
        assertTrue(fixture.requests.any { it.string("method") == "config.get" && it.getJSONObject("params").string("key") == "reasoning" })
        val resumed = fixture.requests.filter { it.string("method") in setOf("session.resume", "prompt.submit") }
        assertFalse("the effort refresh resumed: ${resumed.joinToString { it.toString() }}", resumed.isNotEmpty())
    }

    @Test fun runtimeEffortSurvivesAProviderOnlyHistoryRowAndAnOfflineColdOpen() {
        var restarted by mutableStateOf<BeaconViewModel?>(null)
        val store = ViewModelStore()
        withFixture(content = { ChatScreen(restarted ?: it) }, prepare = { _, fixture ->
            fixture.canonicalAuthority = true
            fixture.reasoningEffort = "max"
            fixture.reasoningOptions = listOf("high", "xhigh", "max")
            fixture.persistReasoningInRow = false
            fixture.sessions.getValue("chat-a").put("model_config", """{"provider":"fixture"}""")
            fixture.sessionReasoning["chat-a"] = "high"
        }) { vm, fixture ->
            fun chip(label: String) = compose.onNodeWithTag("composer-model-effort").assert(hasContentDescription(label, substring = true))
            try {
                compose.runOnIdle { vm.selectSession("chat-a") }
                await { vm.chat.value.sessionReasoningEffort == "high" }
                chip("High").performClick()
                // Root ruling: the levels are a slider now, and its state is what names the level. The opening ends under the open menu and names the
                // chat's provider; the menu must have the levels of that pair.
                runBlocking { vm.awaitSelection() }
                await { vm.chat.value.raw.string("model_provider") == "fixture" && compose.onAllNodes(hasTestTag("composer-effort-slider") and
                    androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "High")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("composer-effort-slider").performTouchInput { click(Offset(centerX, centerY)) }
                await { !vm.reasoningSaving.value && vm.chat.value.sessionReasoningEffort == "xhigh" }
                assertTrue("the selected level closes the sheet at once", vm.catalog.value.isBlank())
                compose.runOnIdle { vm.closeCatalog() }
                chip("XHigh")
                assertEquals("max", fixture.reasoningEffort)
                assertEquals("xhigh", fixture.sessionReasoning["chat-a"])
                assertEquals("""{"provider":"fixture"}""", fixture.sessions.getValue("chat-a").getString("model_config"))

                compose.runOnIdle { vm.selectSession("chat-a", reopen = true) }
                runBlocking { vm.awaitSelection() }
                chip("XHigh")
                compose.runOnIdle { vm.selectSession("chat-b") }
                await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.sessionReasoningEffort == "max" }
                chip("Max")
                compose.runOnIdle { vm.selectSession("chat-a") }
                runBlocking { vm.awaitSelection() }
                chip("XHigh")
                val diskRow = JSONObject(requireNotNull(runBlocking { app.cache.read(fixture.scope.session("chat-a"), "session") }))
                assertTrue((diskRow.optJSONObject("session") ?: diskRow).string("reasoning_effort").isBlank())

                val fresh = compose.runOnIdle {
                    ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                }
                // A new view model reads the encrypted screen cache with its connection still down.
                runBlocking { fresh.screens.open(fixture.scope) }
                compose.runOnIdle {
                    field(fresh, "cachedOwnerScope", fixture.scope)
                    flow<AppState>(fresh, "_ui").value = vm.ui.value.copy(connected = false)
                    restarted = fresh
                    fresh.selectSession("chat-a")
                }
                runBlocking { fresh.awaitSelection() }
                assertNull(fresh.client)
                chip("XHigh")
                fixture.sessionReasoning["chat-a"] = "high"
                val before = fixture.requests.size
                compose.runOnIdle {
                    field(fresh, "client", fixture.client)
                    flow<AppState>(fresh, "_ui").value = fresh.ui.value.copy(connected = true)
                    fresh.selectSession("chat-a", reopen = true)
                }
                await { fresh.chat.value.sessionReasoningEffort == "high" }
                chip("High")
                val reads = fixture.requests.toList().drop(before)
                assertTrue(reads.any { it.string("method") == "config.get" && it.getJSONObject("params").let { p -> p.string("key") == "reasoning" && p.string("session_id") == "chat-a" } })
                // The full screen also reads approvals and usage; those live readers may resume. The effort refresh itself is what must stay passive.
                fixture.requests.clear()
                runBlocking { withContext(Dispatchers.Main) { fresh.refreshChatEffort() } }
                assertTrue(fixture.requests.any { it.string("method") == "config.get" && it.getJSONObject("params").string("key") == "reasoning" })
                val resumed = fixture.requests.filter { it.string("method") in setOf("session.resume", "prompt.submit", "config.set") }
                assertFalse("the effort refresh resumed or wrote: ${resumed.joinToString { it.toString() }}", resumed.isNotEmpty())
            } finally { compose.runOnUiThread { store.clear() } }
        }
    }

    /**
     * H4: the list read leaves with the tap. It used to wait a frame behind a check that the sheet was still the one the tap opened,
     * so a sheet closed before its first frame loaded nothing at all. The saved list is fresh here, so the read answers from it
     * rather than from Hermes: what the tap must do is fill the picker's record, whichever way that read answers.
     */
    @Test fun aModelTapFillsTheListEvenWhenTheSheetIsClosedBeforeItsFirstFrame() {
        withFixture(content = { ChatScreen(it) }) { vm, _ ->
            compose.runOnIdle { vm.openCatalog("Model & provider"); vm.closeCatalog() }
            await { vm.data.value["picker:models"] != null }
        }
    }

    @Test fun projectNewChatTapCreatesTheSelectedProjectMembership() = withFixture(
        content = { NativeProjectsScreen(it) }, prepare = { vm, fixture ->
            fixture.canonicalAuthority = true
            val project = json("id" to "p_project_a", "name" to "Travel", "folders" to JSONArray())
            fixture.projects["p_project_a"] = project
            vm.storeData("projects-open", json("id" to "p_project_a", "at" to System.currentTimeMillis()))
            vm.storeData("native-project:p_project_a", json("project" to project))
            vm.foreground(true)
            vm.more("Projects")
        },
    ) { vm, fixture ->
        compose.onNodeWithTag("project-new-chat").assertIsDisplayed().performClick()
        await { fixture.requests.any { it.string("method") == "session.create" && it.getJSONObject("params").string("project_id") == "p_project_a" } }
        await { vm.chat.value.sessionId.startsWith("new-") }
        assertEquals("p_project_a", fixture.sessions.getValue(vm.chat.value.sessionId).getJSONObject("info").string("project_id"))
        // The new chat is the page now: its own reply raises no notice.
        await { dev.hermes.android.push.ShownChat.scope?.session == vm.chat.value.sessionId }
    }

    @Test fun reasoningPickerShowsCurrentLevelsAndPersistsThePick() = withFixture(
        content = { NativeCatalog(it) }, prepare = { vm, fixture ->
            // The sheet shows only a read made for this chat and model (the saved one counts), so the levels are seeded the way a first read leaves them.
            val raw = vm.chat.value.raw
            runBlocking { vm.screens.open(vm.client!!.scope) }
            vm.screens.set(vm.client!!.scope, "picker:reasoning", json("value" to "xhigh", "options" to JSONArray(listOf("xhigh", "max"))),
                dev.hermes.android.data.screenRequest("/api/reasoning", mapOf("session_id" to "chat-a", "model" to raw.string("model"), "provider" to raw.string("model_provider"))))
            fixture.sessionReasoning["chat-a"] = "xhigh"
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(sessionReasoningEffort = "xhigh")
            flow<String>(vm, "_catalog").value = "Reasoning"
        },
    ) { vm, fixture ->
        compose.onNodeWithText("XHigh", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Max", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("reasoning-level:xhigh").assert(isSelected())
        compose.onNodeWithTag("reasoning-level:max").assert(isNotSelected()).performClick()
        await { !vm.reasoningSaving.value && fixture.sessionReasoning["chat-a"] == "max" }
        assertEquals("max", vm.chat.value.sessionReasoningEffort)
    }

    // 2026-10-26: the chat's Toolsets sheet carries the same Tools and MCP servers controls as Settings, not a read-only list.
    @Test fun chatToolsetsSheetShowsTheSettingsToolsAndSendsTheSameToggle() = withFixture(
        content = { NativeCatalog(it) }, prepare = { vm, _ -> flow<String>(vm, "_catalog").value = "Toolsets" },
    ) { vm, fixture ->
        compose.onNodeWithTag("chat-toolsets").assertIsDisplayed()
        compose.onNodeWithTag("chat-toolsets-tools").assertHeightIsAtLeast(48.dp).assert(isSelected())
        compose.onNodeWithTag("chat-toolsets-mcp").assertHeightIsAtLeast(48.dp).assert(isNotSelected())
        await { vm.data.value["native-tools"] != null && "native-tools" !in vm.refreshing.value }
        compose.onNodeWithText("Web research").assertIsDisplayed()
        compose.onNodeWithText("Chat commands").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Change for all chats").assertDoesNotExist()
        compose.onNode(hasText("Web research") and isToggleable()).performClick()
        await { !fixture.toolEnabled && "native-tools" !in vm.refreshing.value }
        val write = fixture.requests.single { it.string("method") == "PUT" && it.string("path") == "/api/tools/toolsets/web" }
        assertEquals(false, write.getJSONObject("body").getBoolean("enabled"))
        assertEquals(fixture.client.auth.profile, write.getJSONObject("body").string("profile"))
        assertEquals(fixture.client.auth.profile, write.string("profile"))
    }

    @Test fun chatToolsetsSheetSwitchesToTheMcpServersPage() = withFixture(
        content = { NativeCatalog(it) }, prepare = { vm, _ -> flow<String>(vm, "_catalog").value = "Toolsets" },
    ) { vm, fixture ->
        compose.onNodeWithText("Changes apply to this profile's new chats.").assertDoesNotExist()
        compose.onNodeWithTag("chat-toolsets-mcp").performClick()
        compose.onNodeWithTag("chat-toolsets-mcp").assert(isSelected())
        compose.onNodeWithTag("chat-toolsets-tools").assert(isNotSelected())
        await { vm.data.value["native-mcp"] != null && "native-mcp" !in vm.refreshing.value }
        compose.onNodeWithText("fixture_mcp").assertIsDisplayed()
        compose.onNodeWithText("Changes apply to this profile's new chats.").assertIsDisplayed()
        compose.onNodeWithText("Web research").assertDoesNotExist()
        // 131: the switches need no Test first: opening the row asks Hermes for the tools.
        compose.onNodeWithTag("tool-expand:fixture_mcp").performScrollTo().performClick()
        await { vm.data.value["mcp-test:fixture_mcp"] != null }
        compose.onNodeWithText("1 tool").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("read_fixture").assertExists()
        compose.onNode(hasText("fixture_mcp") and isToggleable()).performClick()
        await { !fixture.connectionEnabled && "native-mcp" !in vm.refreshing.value }
        assertEquals(1, fixture.requests.count { it.string("method") == "POST" && it.string("path") == "/api/mcp/servers/fixture_mcp/test" })
        assertEquals(false, fixture.requests.single { it.string("method") == "PUT" && it.string("path") == "/api/mcp/servers/fixture_mcp/enabled" }.getJSONObject("body").getBoolean("enabled"))
        compose.onNodeWithTag("chat-toolsets-tools").performClick()
        compose.onNodeWithText("Web research").assertIsDisplayed()
    }

    /** 131: looking at the page starts no program on the computer; opening one server's row tests that server only. */
    @Test fun openingTheMcpPageTestsNothingAndOpeningARowTestsThatServerOnly() = withFixture(
        content = { NativeCatalog(it) }, prepare = { vm, fixture -> fixture.secondMcpServer = true; flow<String>(vm, "_catalog").value = "Toolsets" },
    ) { vm, fixture ->
        fun tested() = fixture.requests.filter { it.string("path").startsWith("/api/mcp/servers/") && it.string("path").endsWith("/test") }.map { it.string("path") }
        compose.onNodeWithTag("chat-toolsets-mcp").performClick()
        await { vm.data.value["native-mcp"] != null && "native-mcp" !in vm.refreshing.value }
        compose.onNodeWithText("fixture_other").assertExists()
        compose.waitForIdle()
        android.os.SystemClock.sleep(1_000)
        assertEquals(emptyList<String>(), tested())
        compose.onNodeWithTag("tool-expand:fixture_other").performScrollTo().performClick()
        await { vm.data.value["mcp-test:fixture_other"] != null }
        compose.onNodeWithText("write_fixture").assertExists()
        assertEquals(listOf("/api/mcp/servers/fixture_other/test"), tested())
    }

    /** Android's own regex engine matches Hermes' patterns (no JVM test sees it), and a server they filter shows fixed switches. */
    @Test fun aServerFilteredByPatternsShowsWhatTheyMatchWithFixedSwitches() = withFixture(
        content = { NativeCatalog(it) }, prepare = { vm, fixture ->
            // `read_{x}` holds no pattern sign and is matched by name; `open_{y}?` takes the braces through the regex.
            fixture.mcpFilter = json("include" to JSONArray().put("[a-c]*").put("read_{x}").put("open_{y}?"))
            fixture.mcpTested = listOf("browse", "open_{y}s", "zip")
            flow<String>(vm, "_catalog").value = "Toolsets"
        },
    ) { vm, _ ->
        compose.onNodeWithTag("chat-toolsets-mcp").performClick()
        await { vm.data.value["native-mcp"] != null && "native-mcp" !in vm.refreshing.value }
        compose.onNodeWithTag("tool-expand:fixture_mcp").performScrollTo().performClick()
        await { vm.data.value["mcp-test:fixture_mcp"] != null }
        compose.onNodeWithText("Set by a pattern in Hermes").performScrollTo().assertIsDisplayed()
        fun switch(tool: String) = compose.onNodeWithTag("mcp-tool:fixture_mcp:$tool").performScrollTo().assertIsNotEnabled()
        for (on in listOf("browse", "open_{y}s", "read_{x}")) switch(on).assertIsOn()
        switch("zip").assertIsOff()
        compose.onNodeWithTag("mcp-tool:fixture_mcp:[a-c]*").assertDoesNotExist()
    }

    @Test fun historyFiltersLoadedTitlesAndShowsNoMatchesWhileTheServerIsPending() = withFixture(
        content = { SessionList(it) }, prepare = { _, fixture -> fixture.holdNextHistoryList.set(true) },
    ) { vm, fixture ->
        await { fixture.historyListCaptured.count == 0L }
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.onNodeWithTag("history-search").performTextReplacement("Travel")
        compose.onNodeWithTag("history-row:chat-a").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("history-row:chat-b").assertDoesNotExist()
        compose.onNodeWithTag("history-search").performTextReplacement("no such title")
        await { vm.ui.value.query == "no such title" && !vm.ui.value.historyLoading }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-no-matches").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-no-matches").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("history-row:chat-a").assertDoesNotExist()
        fixture.releaseHistoryList.countDown()
    }

    @Test fun signInErrorsOfferSignInAndTheTapInvokesTheAction() {
        var signInTaps = 0
        withFixture(content = { vm ->
            val ui by vm.ui.collectAsState()
            val snackbar = remember { SnackbarHostState() }
            NativeFeedbackEffect(ui.error, ui.notice, false, snackbar,
                actionLabel = ui.error.takeIf(::needsSignIn)?.let { uiText("Sign in") },
                onAction = { signInTaps++ }, clearError = vm::clearError, clearMessage = vm::clearMessage)
            Column { SnackbarHost(snackbar) }
        }) { vm, _ ->
            compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = SIGN_IN_EXPIRED_ERROR) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(SIGN_IN_EXPIRED_ERROR).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(SIGN_IN_EXPIRED_ERROR).assertIsDisplayed()
            compose.onNodeWithText("Sign in").performClick()
            await { signInTaps == 1 }

            compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = DEVICE_REMOVED_ERROR) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(DEVICE_REMOVED_ERROR).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(DEVICE_REMOVED_ERROR).assertIsDisplayed()
            compose.onNodeWithText("Sign in").performClick()
            await { signInTaps == 2 }
        }
    }

    private val archiveSnackbar: @Composable (BeaconViewModel) -> Unit = { vm ->
        val ui by vm.ui.collectAsState()
        val undo by vm.archiveUndo.collectAsState()
        val snackbar = remember { SnackbarHostState() }
        NativeFeedbackEffect(ui.error, ui.notice, false, snackbar, actionLabel = "Undo".takeIf { undo != null && ui.notice == "Archived" }, onAction = vm::undoArchive, clearMessage = vm::clearMessage)
        Column { SnackbarHost(snackbar) }
    }

    /**
     * Hermes turns the row visible and the Undo offer is gone at the tap, yet the app has not been answered. The undo is over only when
     * its request has settled: the pending entry is gone and Hermes' row is visible again. The tap adds no narrated line.
     */
    @Test fun anUndoIsOverWhenThePendingEndsAndHermesHasTheRowBack() = withFixture(content = archiveSnackbar) { vm, fixture ->
        compose.runOnIdle { vm.conversationAction("chat-a", "/api/session/archive", json("archived" to true), "Archived") }
        await { vm.archiveUndo.value != null }
        fixture.holdHiddenAcknowledgement = true
        compose.onNodeWithText("Undo").performClick()
        await { !fixture.sessions.getValue("chat-a").getJSONObject("info").optBoolean("hidden") }
        assertNull(vm.archiveUndo.value)
        // A tap is the decision: "Archived" goes at once, and no "Updating" line stands until Hermes answers.
        assertEquals("", vm.ui.value.notice)
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() && !fixture.sessions.getValue("chat-a").getJSONObject("info").optBoolean("hidden") }
        assertFalse("Undo adds no narrated line", vm.ui.value.notice == "Unarchived")
    }

    @Test fun archivedSnackbarOffersUndoForTheOriginalConversation() = withFixture(content = archiveSnackbar) { vm, fixture ->
        compose.runOnIdle { vm.conversationAction("chat-a", "/api/session/archive", json("archived" to true), "Archived") }
        await { vm.archiveUndo.value != null }
        compose.onNodeWithText("Archived").assertIsDisplayed()
        compose.onNodeWithText("Undo").performClick()
        // Hermes' row turns visible, and the undo is over when its request has settled; the tap adds no narrated line.
        await { vm.conversationPending.value.isEmpty() && !fixture.sessions.getValue("chat-a").getJSONObject("info").optBoolean("hidden") }
        assertFalse(fixture.sessions.getValue("chat-a").getJSONObject("info").optBoolean("hidden"))
        assertNull(vm.archiveUndo.value)
        assertFalse("Undo adds no narrated line", vm.ui.value.notice == "Unarchived")
    }

    /** Row 237: chats picked together leave with one line, and its Undo brings every one of them back. */
    @Test fun chatsArchivedTogetherComeBackWithOneUndo() = withFixture(content = archiveSnackbar) { vm, fixture ->
        fun hidden(id: String) = fixture.sessions.getValue(id).getJSONObject("info").optBoolean("hidden")
        compose.runOnIdle { vm.archiveChats(listOf("chat-a", "chat-b").map { vm.ui.value.profile to it }, archived = true) }
        await { vm.archiveUndo.value != null }
        assertTrue("both are archived before the line stands", hidden("chat-a") && hidden("chat-b"))
        compose.onNodeWithText("Archived").assertIsDisplayed()
        compose.onNodeWithText("Undo").performClick()
        await { vm.conversationPending.value.isEmpty() && !hidden("chat-a") && !hidden("chat-b") }
        assertNull(vm.archiveUndo.value)
        compose.onNodeWithText("Archived").assertDoesNotExist()
    }

    @Test fun slowBranchShowsPendingAndIgnoresRepeatedTaps() = withFixture(content = { SessionList(it) }) { vm, fixture ->
        fixture.holdBranchAcknowledgement = true
        compose.runOnIdle { vm.sessionAction("/api/session/branch", json("keep_count" to 1)); vm.sessionAction("/api/session/branch", json("keep_count" to 1)) }
        await { fixture.requests.count { it.string("method") == "session.branch" } == 1 }
        assertTrue(vm.conversationPending.value.isNotEmpty())
        // Root ruling: the Branching toast is gone, so the row's own menu is where the owner sees the branch still out.
        compose.onNodeWithTag("history-row:chat-a").performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithTag("conversation-pin").assertIsDisplayed().assertIsNotEnabled()
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() }
        assertEquals("the second tap sent nothing", 1, fixture.requests.count { it.string("method") == "session.branch" })
    }

    @Test fun fixtureRetainsTerminalEventsOnTheMatchingConversation() {
        val fixture = NativeExperienceFixture()
        fixture.persistTerminalMessages = true
        try {
            val chatA = fixture.sessions.getValue("chat-a").getJSONArray("messages")
            val chatB = fixture.sessions.getValue("chat-b").getJSONArray("messages")
            val beforeA = chatA.length()
            val beforeB = chatB.length()
            val event = fixture.retainNativeEvent("runtime-chat-b", "message.complete", json("text" to "Only chat B finished"))
            assertEquals("runtime-chat-b", event.getString("session_id"))
            assertEquals(beforeA, chatA.length())
            assertEquals(beforeB + 1, chatB.length())
            assertEquals("Only chat B finished", chatB.getJSONObject(beforeB).getString("text"))
        } finally {
            fixture.client.closeNative()
        }
    }

    /** U1: the shield read the whole chat, so every streamed word ran it again. */
    @Test fun streamedWordsDoNotRedrawTheShield() = streamsWithoutRedrawing("dev.hermes.android.ui.NativeApprovalMenu (") {
        compose.onNodeWithTag("composer-approvals").assertIsEnabled()
    }

    /** U-F: so did the open model picker and its sheet. */
    @Test fun streamedWordsDoNotRedrawTheOpenModelPicker() = streamsWithoutRedrawing("dev.hermes.android.ui.NativeCatalog", "dev.hermes.android.ui.ModelPickerBody",
        content = { NativeCatalog(it) }, prepare = { vm, _ -> vm.storeData("picker:models", modelRows()); flow<String>(vm, "_catalog").value = "Model & provider" },
    ) { compose.onNodeWithTag("models-list").assertIsDisplayed() }

    /** U-F: the chip's name is looked up in the model list once, not for every letter. */
    @Test fun lettersDoNotLookUpTheModelsNameAgain() {
        val reads = AtomicInteger()
        val catalog = json("groups" to JSONArray().put(object : JSONObject(modelRows().rows("groups").last().toString()) {
            override fun optJSONArray(name: String?) = super.optJSONArray(name).also { if (name == "models") reads.incrementAndGet() }
        }))
        withFixture(content = { ChatScreen(it) }, prepare = { vm, _ ->
            vm.storeData("picker:models", catalog)
            val chat = flow<ChatState>(vm, "_chat")
            chat.value = chat.value.copy(raw = chat.value.raw.copy().put("model", "synthetic-model"), projectionReady = true)
        }) { vm, _ ->
            compose.waitForIdle()
            assertTrue("the chip looked its name up", reads.get() > 0)
            val before = reads.get()
            for (letters in 1..5) { compose.onNodeWithTag("message-input").performTextReplacement("words".take(letters)); compose.waitForIdle() }
            assertTrue("the list is still the counted one", vm.data.value["picker:models"] === catalog)
            assertEquals("looks at the model list for 5 letters", 0, reads.get() - before)
        }
    }

    @OptIn(InternalComposeTracingApi::class)
    private fun streamsWithoutRedrawing(vararg names: String, content: @Composable (BeaconViewModel) -> Unit = { NativeApprovalMenu(it, enabled = true) },
        prepare: (BeaconViewModel, NativeExperienceFixture) -> Unit = { _, _ -> }, stands: () -> Unit) {
        val runs = AtomicInteger()
        fun tracer(on: Boolean) = object : CompositionTracer {
            override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                if (names.any(info::startsWith)) runs.incrementAndGet()
            }
            override fun traceEventEnd() {}
            override fun isTraceInProgress() = on
        }
        Composer.setTracer(tracer(true))
        try {
            withFixture(content, prepare) { vm, _ ->
                val chat = flow<ChatState>(vm, "_chat")
                compose.runOnUiThread { chat.value = chat.value.copy(streamId = "synthetic-stream") }
                compose.waitForIdle()
                assertTrue("it is traced", runs.get() > 0)
                // One pass runs every nested block of the page: count the words that brought a pass, not the blocks.
                val redrawn = (1..20).filter { word ->
                    val before = runs.get()
                    compose.runOnUiThread { chat.value = chat.value.copy(liveText = "word ".repeat(word)) }
                    compose.waitForIdle()
                    runs.get() > before
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("stream", "${names.first()} streamed_words=20 redrawn=$redrawn\n")
                })
                assertTrue("words that redrew it: $redrawn", redrawn.size <= 3)
                stands()
            }
        } finally {
            Composer.setTracer(tracer(false))
        }
    }
}
