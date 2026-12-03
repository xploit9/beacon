package dev.hermes.android

import dev.hermes.android.data.changeBox

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.data.APP_CIPHER_OVERHEAD
import dev.hermes.android.data.MAX_PROJECTION_BYTES
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.fixUx3bLook
import dev.hermes.android.ui.LocalBeaconSettings
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The queue box and the ticks on a real screen with a synthetic native authority: what is on screen and what Hermes received (the fixture's
 * request log). Only what was sent to the agent is in the chat; what the phone holds, and what failed, is in the box above the composer.
 * Synthetic text only.
 */
class QueueBoxUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)
    private val profileSettings = mutableStateOf(org.json.JSONObject())
    private val checkpointOwner = "synthetic-checkpoint-process"
    private val checkpointReceipt get() = java.io.File(app.cacheDir, "fix14a-checkpoint-process.json")

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(canonical: Boolean = false, light: Boolean = false, skin: String = "default", language: String = "en",
        fontScale: Float = 1f, paintBackground: Boolean = false, owner: String = "synthetic-owner", keepCheckpoint: Boolean = false,
        block: ViewModelStore.(BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture(owner).apply { canonicalAuthority = canonical }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val cacheScopes = listOf(scope, fixture.scope.session("chat-b"))
        val cacheKinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a", "live:runtime-chat-b", "live:chat-b")
        val cacheEntries = cacheScopes.flatMap { savedScope -> cacheKinds.map { savedScope to it } } +
            listOf(fixture.scope to OFFLINE_OUTBOX_KIND, fixture.scope to QUEUED_OUTBOX_KIND)
        val priorCache = runBlocking { cacheEntries.associateWith { (savedScope, kind) -> app.cache.read(savedScope, kind) } }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        var finished = false
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                cacheEntries.forEach { (savedScope, kind) -> app.cache.delete(savedScope, kind) }
            }
            val admission = checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission)
            fixture.client.markAuthPersisted(admission)
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "cachedOwnerAdmission", admission)
                field(vm, "profileSwitchClientFactoryForTest", { auth: dev.hermes.android.data.AuthContext -> fixture.freshClientFor(auth, app.auth) })
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent {
                val density = androidx.compose.ui.platform.LocalDensity.current
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, fontScale),
                    // Arabic is drawn right to left, as the app does under an Arabic locale.
                    androidx.compose.ui.platform.LocalLayoutDirection provides if (language == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr) {
                    NativeLocalization(language) { BeaconTheme(dark = !light, skin = skin) {
                        // The capture tests paint the theme's background the app's root gives the chat (the bare harness leaves the window's light base).
                        androidx.compose.foundation.layout.Box(if (paintBackground) androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background) else androidx.compose.ui.Modifier) {
                            androidx.compose.runtime.CompositionLocalProvider(LocalBeaconSettings provides profileSettings.value) {
                                rendered.value?.let { current -> ChatScreen(current) }
                            }
                        }
                    } }
                }
            }
            store.block(vm, fixture)
            finished = true
        } finally {
            fixture.releasePromptAcknowledgement()
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                if (!keepCheckpoint || !finished) cacheEntries.forEach { entry ->
                    priorCache[entry]?.let { app.cache.write(entry.first, entry.second, it, true) } ?: app.cache.delete(entry.first, entry.second)
                }
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun startTurn(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        compose.waitUntil(15_000) { vm.chat.value.streamId == "runtime-chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
    }

    private fun openWatchedChat(vm: BeaconViewModel) {
        compose.runOnIdle { field(vm, "streamWatchMs", 150L); vm.selectSession("chat-a") }
        val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && (watcher.get(vm) as? kotlinx.coroutines.Job)?.isActive == true }
    }

    private fun typeAndSend(text: String) {
        compose.onNodeWithTag("message-input").performTextInput(text)
        compose.onNodeWithTag("message-send").performClick()
    }

    private fun submitted(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("text") }

    @Test fun aQueueCopyEntersAfterTheReplyWithMotionOn() = assertQueueCopyPlacement("1")

    @Test fun aQueueCopyEntersAfterTheReplyWithMotionOff() = assertQueueCopyPlacement("0")

    private fun assertQueueCopyPlacement(scale: String) {
        val shell = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shellRun(command: String) = shell.executeShellCommand(command).use {
            java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
        }
        val before = shellRun("settings get global animator_duration_scale")
        shellRun("settings put global animator_duration_scale $scale")
        try {
            val look = fixUx3bLook()
            withFixture(canonical = true, light = !look.dark, language = look.language, fontScale = look.fontScale, paintBackground = true) { vm, fixture ->
                val now = System.currentTimeMillis()
                val prompt = Message("901", "user", "Plan the picnic", recordedAt = now - 10_000)
                val reply = Message("902", "assistant", "The park opens at nine.", recordedAt = now - 5_000)
                val item = QueuedMessage("Bring a blanket", afterRowId = prompt.id)
                showChat(vm, listOf(prompt, reply), listOf(item))
                runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(item)) } }
                fixture.holdPromptAcknowledgement = true
                compose.runOnIdle { vm.send(item) }
                compose.waitUntil(15_000) { submitted(fixture) == listOf(item.text) }
                val copyTag = "queued-message:${item.id}"
                compose.onNodeWithTag(copyTag, useUnmergedTree = true).assertExists()
                dev.hermes.android.ui.fixUxShot("fixux3b-queue-motion-$scale")
                val state = vm.chat.value
                assertEquals(listOf(prompt.id, reply.id, "queued:${item.id}"), chatTimelineMessages(state.messages, state.queued).map { it.id })
                val savedReply = compose.onNodeWithTag("message-row:${reply.id}", useUnmergedTree = true).getUnclippedBoundsInRoot()
                val localCopy = compose.onNodeWithTag(copyTag, useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertTrue("The first local bubble is below the saved reply", savedReply.bottom <= localCopy.top)
            }
        } finally {
            if (before == "null") shellRun("settings delete global animator_duration_scale")
            else shellRun("settings put global animator_duration_scale $before")
        }
    }

    @Test fun ownTextPreservesLineBreaksWithFormattingOnAndOff() {
        val look = fixUx3bLook()
        withFixture(light = !look.dark, language = look.language, fontScale = look.fontScale, paintBackground = true) { vm, _ ->
            val typed = "Plan for Saturday 🌿\nهل نلتقي في المكتبة غدًا؟\nBring the **blue** folder\n- bread\n- milk"
            val paragraph = "Plan for Saturday 🌿\nهل نلتقي في المكتبة غدًا؟\nBring the blue folder"
            showChat(vm, listOf(Message("906", "user", typed)), emptyList())
            compose.onNodeWithText(typed, useUnmergedTree = true).assertIsDisplayed()
            dev.hermes.android.ui.fixUxShot("fixux3b-own-literal")
            compose.runOnIdle { profileSettings.value = json("render_user_markdown" to true) }
            compose.onNodeWithText(paragraph, useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("bread", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("milk", useUnmergedTree = true).assertIsDisplayed()
            dev.hermes.android.ui.fixUxShot("fixux3b-own-formatted")
        }
    }
    private fun tickIn(id: String, tick: String) = hasTestTag("send-tick:$tick") and hasAnyAncestor(hasTestTag("queued-message:$id"))

    @Test fun aProvenUnsentDirectSendJoinsTheReopenedChat() = offlineSendDuringSameChatReopen(withClient = true)

    @Test fun aSendWithoutAClientJoinsTheReopenedChat() = offlineSendDuringSameChatReopen(withClient = false)

    @Test fun reopeningDuringAnOfflineWriteDoesNotPutTheSentWordsBackInTheComposer() =
        offlineSendDuringSameChatReopen(withClient = false, edit = false)

    private fun offlineSendDuringSameChatReopen(withClient: Boolean, edit: Boolean = true) = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val committing = CompletableDeferred<PendingSend>()
        val commit = CompletableDeferred<Unit>()
        val restoring = CompletableDeferred<Unit>()
        val restore = CompletableDeferred<Unit>()
        val words = "Synthetic offline message"
        val newDraft = "New words during the reopen"
        vm.beforeUnsentBoxCommitForTest = { send -> if (committing.complete(send)) commit.await() }
        vm.restoreReadGateForTest = { if (it == scope && restoring.complete(Unit)) restore.await() }
        try {
            compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                if (withClient) {
                    // A resume refusal happens before the prompt can be written. The phone is offline for this send.
                    fixture.failingResumes.set(1)
                    field(vm, "networkValidated", false)
                } else field(vm, "client", null)
                vm.composer(TextFieldValue(words))
                vm.send()
            }
            try { compose.waitUntil(20_000) { committing.isCompleted } }
            catch (e: ComposeTimeoutException) {
                throw AssertionError("The direct/offline save never started: connected=${vm.ui.value.connected} status=${vm.chat.value.status} " +
                    "notice=${vm.ui.value.notice} error=${vm.ui.value.error} queue=${vm.chat.value.queued} " +
                    "methods=${fixture.requests.map { it.string("method") + " " + it.string("path") }}", e)
            }
            val attempt = runBlocking { committing.await() }
            assertEquals("Both send paths must reach the real save with these words", words, attempt.draft.text)
            if (withClient) assertEquals("The direct send was refused before writing the prompt", 0, fixture.failingResumes.get())
            assertEquals("No prompt left the phone", emptyList<String>(), submitted(fixture))
            compose.runOnIdle {
                if (withClient) fixture.refuseConnection = true
                vm.selectSession(scope.session, reopen = true)
                if (edit) vm.composer(TextFieldValue(newDraft))
            }
            assertFalse("The same-chat reopen began before the transaction committed", restoring.isCompleted)
            commit.complete(Unit)
            compose.waitUntil(15_000) { restoring.isCompleted }
            val rows = vm.chat.value.queued.filter { it.submissionId == attempt.submissionId }
            assertTrue("The reopened chat must already show the committed attempt: ${vm.chat.value.queued}", rows.singleOrNull()?.waitingForConnection() == true)
            assertEquals("The late save clears only the submitted input", if (edit) newDraft else "", vm.composer.value.text)
            compose.onNodeWithTag("queue-row:${attempt.id}").assertIsDisplayed()
            restore.complete(Unit)
            runBlocking { withTimeout(15_000) { vm.awaitSelection() } }
            assertEquals("Re-reading the box draws one copy per submission", 1, vm.chat.value.queued.count { it.submissionId == attempt.submissionId })
            val saved = runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)
            assertEquals("The same submission identity was persisted once", 1, saved?.queued?.count { it.submissionId == attempt.submissionId })
            assertEquals(if (edit) newDraft else "", saved?.text)
            assertEquals("Reopening offline never writes an unproven prompt", emptyList<String>(), submitted(fixture))
        } finally {
            commit.complete(Unit)
            restore.complete(Unit)
            vm.beforeUnsentBoxCommitForTest = null
            vm.restoreReadGateForTest = null
            dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
        }
    }

    /**
     * REVIEW-DELTA11-129 MUST 3: both box writes fail, so the waiting row exists only in memory. Opening another chat and reopening
     * this one must keep that attempt, while the disk queue still decides edits and deletions of the rows it holds.
     */
    @Test fun reopenPaintsRowsCommittedWhileItsEarlierReadWasHeld() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val older = QueuedMessage("First committed row", outcome = OFFLINE_OUTCOME)
        val later = QueuedMessage("Second writer committed this row", outcome = OFFLINE_OUTCOME)
        val read = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val painted = CompletableDeferred<List<String>>()
        vm.restoreReadGateForTest = { if (it == scope && read.complete(Unit)) resume.await() }
        vm.afterRestoredBoxPaintForTest = { if (it == scope) painted.complete(vm.chat.value.queued.map { row -> row.id }) }
        try {
            runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(older)) } }
            compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                field(vm, "sourceScope", null)
                flow<ChatState>(vm, "_chat").value = ChatState(projectionReady = false)
                vm.selectSession(scope.session, reopen = true)
            }
            runBlocking {
                withTimeout(15_000) { read.await() }
                app.cache.changeBox(scope) { checkNotNull(it).copy(queued = it.queued + later) }
                resume.complete(Unit)
                assertEquals("The first box paint includes the second writer's committed row",
                    listOf(older.id, later.id), withTimeout(15_000) { painted.await() })
                withTimeout(15_000) { vm.awaitSelection() }
            }
            assertEquals(listOf(older.id, later.id), vm.chat.value.queued.map { it.id })
        } finally {
            resume.complete(Unit)
            vm.restoreReadGateForTest = null
            vm.afterRestoredBoxPaintForTest = null
        }
    }

    @Test fun aRejectedOversizedBoxWriteDoesNotBlockTwoOlderSavedMessages() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val data = android.util.Base64.encodeToString(ByteArray(5 * 1024 * 1024), android.util.Base64.NO_WRAP)
        fun file(name: String) = json("id" to java.util.UUID.randomUUID().toString(), "name" to name,
            "mime" to "image/png", "staged_base64" to data, "scope_key" to scope.key)
        val older = QueuedMessage("Older saved words", listOf(file("first.png")), outcome = OFFLINE_OUTCOME)
        val later = QueuedMessage("Later saved words", listOf(file("second.png")), outcome = OFFLINE_OUTCOME, createdAt = older.createdAt + 1)
        val writing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        vm.beforeUnsentBoxCommitForTest = { if (writing.complete(Unit)) resume.await() }
        try {
            runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(older, later)) } }
            val send = compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                // This screen still has the first disk snapshot.
                flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(older))
                vm.composer(TextFieldValue("Third message exceeds the combined box budget"))
                flow<List<org.json.JSONObject>>(vm, "_attachments").value = listOf(file("third.png"))
                vm.send()
            }
            try { runBlocking { withTimeout(45_000) { writing.await() } } }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("The third enqueue did not reach the write: notice=${vm.ui.value.notice}, error=${vm.ui.value.error}", e)
            }
            compose.runOnIdle { vm.composer(TextFieldValue("Newer input")); resume.complete(Unit) }
            runBlocking { withTimeout(45_000) { send.join() } }
            assertEquals("Newer input", vm.composer.value.text)
            assertTrue("The rejected turn is never projected", vm.chat.value.queued.all { it.id == older.id || it.id == later.id })
            assertEquals(listOf(older.id, later.id), savedDraft(scope).queued.map(QueuedMessage::id))

            compose.runOnIdle {
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope.session("chat-b"))
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-b")
                vm.drainOfflineOutbox(openQueue = false)
            }
            try {
                // Reading and saving legacy inline photos can outlast the usual wait on a loaded emulator.
                compose.waitUntil(60_000) { fixture.canonicalAdmissions.size == 1 }
                fixture.setCanonicalAdmission(fixture.canonicalAdmissions.keys.single(), "terminal", "completed")
                runCatching { fixture.emitNativeEvent("message.complete", json("status" to "completed")) }
                compose.waitUntil(60_000) { submitted(fixture).size >= 2 }
            } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                val methods = fixture.requests.takeLast(16).map { it.string("method") }
                throw AssertionError("A rejected enqueue blocked delivery of the older rows: ${submitted(fixture)}. Requests: $methods", e)
            }
            assertEquals(listOf(older.text, later.text), submitted(fixture).map { it.substringBefore('\n') })
        } finally {
            resume.complete(Unit)
            vm.beforeUnsentBoxCommitForTest = null
            runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) }
        }
    }

    @Test fun aSavedFileTooLargeForThisConnectionDoesNotStopTheNextMessage() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val id = java.util.UUID.randomUUID().toString()
        val file = java.io.File(requireNotNull(dev.hermes.android.data.ChatAttachmentStore.dir), id)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(7L * 1024 * 1024) }
        val attachment = json("id" to id, "name" to "oversized.png", "mime" to "image/png", "staged_file" to true, "scope_key" to scope.key)
        val first = QueuedMessage("The oversized file", listOf(attachment), outcome = OFFLINE_OUTCOME, createdAt = 1)
        val next = QueuedMessage("Normal words after the file", outcome = OFFLINE_OUTCOME, createdAt = 2)
        try {
            runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(first, next)) } }
            // The open screen's list is deliberately empty. The foreground drain must consult the box.
            assertTrue(vm.chat.value.queued.isEmpty())
            compose.runOnIdle { field(vm, "foreground", true); vm.drainOfflineOutbox() }
            compose.waitUntil(20_000) { next.text in submitted(fixture) }
            val saved = runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode) }
            assertTrue(saved?.queued?.single { it.id == first.id }?.fileNotSent() == true)
            assertEquals(listOf(next.text), submitted(fixture))
            assertTrue(file.isFile)
        } finally {
            file.delete()
            runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) }
        }
    }

    @Test fun aNewMessageTooLargeForItsReceiptStaysInTheComposer() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "\"".repeat(4_300_000)
        val saved = QueuedMessage("Previously saved words", outcome = OFFLINE_OUTCOME)
        val file = json("id" to "note", "name" to "note.txt", "mime" to "text/plain", "scope_key" to scope.key)
        runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(saved)) } }
        val send = compose.runOnIdle {
            rendered.value = null // Avoid laying out millions of characters in Compose.
            field(vm, "cachedOwnerScope", fixture.scope)
            field(vm, "client", null)
            // Older saved drafts can restore text larger than the live editor accepts.
            flow<TextFieldValue>(vm, "_composer").value = TextFieldValue(words)
            flow<List<org.json.JSONObject>>(vm, "_attachments").value = listOf(file)
            vm.send()
        }
        runBlocking { withTimeout(45_000) { send.join() } }
        assertEquals(listOf(saved.id), savedDraft(scope).queued.map { it.id })
        assertTrue("Oversized words stay in the composer", words == vm.composer.value.text)
        assertEquals(listOf(file), vm.attachments.value)
        assertEquals("Too large to send.", vm.ui.value.notice)
        assertTrue(submitted(fixture).isEmpty())
    }

    @Test fun anUnclaimableSavedHeadDoesNotBlockTheOpenChat() = unclaimableSavedHead(closed = false)
    @Test fun anUnclaimableSavedHeadDoesNotBlockTheClosedChat() = unclaimableSavedHead(closed = true)

    private fun unclaimableSavedHead(closed: Boolean) = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val first = QueuedMessage("\"".repeat(4_300_000), outcome = OFFLINE_OUTCOME, createdAt = 1)
        val next = QueuedMessage("After the unclaimable message", outcome = OFFLINE_OUTCOME, createdAt = 2)
        runBlocking {
            // An older build admitted this row, so install its already-saved box directly.
            app.cache.write(scope, "draft", Draft(queued = listOf(first, next)).encode(), true)
            app.cache.write(fixture.scope, OFFLINE_OUTBOX_KIND, org.json.JSONArray(listOf(scope.session)).toString(), true)
        }
        assertEquals(listOf(first.id, next.id), savedDraft(scope).queued.map { it.id })
        compose.runOnIdle { rendered.value = null }
        startSavedDrain(vm, scope, closed)
        compose.waitUntil(60_000) { next.text in submitted(fixture) }
        assertTrue("Only the oversized row failed", savedDraft(scope).queued.single { it.id == first.id }.notSent())
        assertEquals(listOf(next.text), submitted(fixture))
    }

    @Test fun queueAcceptsWordsAtTheLimitWithTheVisibleBoundary() = queueAtReceiptLimit(extraBytes = 0)
    @Test fun queueRejectsWordsOverTheLimitWithTheVisibleBoundary() = queueAtReceiptLimit(extraBytes = 1)

    private fun queueAtReceiptLimit(extraBytes: Int) = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val boundary = "1234567"
        val state = vm.chat.value
        val row = QueuedMessage("", model = state.raw.string("model"), provider = state.raw.string("model_provider"))
        val emptyReceipt = PendingSend.create(scope, Draft(), row).copy(state = SEND_PREPARING, afterRowId = boundary)
        val available = MAX_PROJECTION_BYTES - APP_CIPHER_OVERHEAD - emptyReceipt.encode().toByteArray().size
        // A quote is escaped inside the draft and then again in the receipt. Fill the last few bytes with plain text.
        val words = "\"".repeat(available / 4) + "a".repeat(available % 4 + extraBytes)
        assertEquals(MAX_PROJECTION_BYTES + extraBytes,
            emptyReceipt.copy(draft = Draft(words)).encode().toByteArray().size + APP_CIPHER_OVERHEAD)
        val job = compose.runOnIdle {
            rendered.value = null
            flow<ChatState>(vm, "_chat").value = state.copy(streamId = "runtime-chat-a",
                messages = state.messages + Message(boundary, "assistant", "The latest visible row"))
            flow<TextFieldValue>(vm, "_composer").value = TextFieldValue(words)
            vm.queue()
        }
        runBlocking { withTimeout(45_000) { job.join() } }
        val savedRows = runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.queued.orEmpty()
        if (extraBytes == 0) {
            assertEquals(boundary, pendingSendBoundary(vm.chat.value.messages))
            assertTrue(words == savedRows.single().text)
            assertTrue(vm.composer.value.text.isEmpty())
        } else {
            assertTrue("The oversized message stayed out of the queue", savedRows.isEmpty())
            assertTrue(words == vm.composer.value.text)
            assertEquals("Too large to send.", vm.ui.value.notice)
        }
        assertTrue(submitted(fixture).isEmpty())
    }

    @Test fun aPickedPngNamedJpgSendsWithItsOriginalLabel() = withFixture(canonical = true) { vm, fixture ->
        fixture.stagedImageMime = { filename -> if (filename.endsWith(".jpg")) "image/jpeg" else "image/png" }
        val png = pickedPng()
        var kept: java.io.File? = null
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", png, "photo.jpg")
            assertEquals("image/png", app.contentResolver.getType(uri))
            val upload = compose.runOnIdle { vm.upload(uri) }
            runBlocking { withTimeout(15_000) { upload.join() } }
            val item = vm.attachments.value.single()
            assertEquals("photo.jpg", item.string("name"))
            assertFalse(item.has("staged_base64"))
            kept = requireNotNull(dev.hermes.android.data.ChatAttachmentStore.file(item, fixture.scope.session("chat-a")))
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("pending-attachment-thumbnail", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            typeAndSend("Look at the picked PNG")
            compose.waitUntil(20_000) { submitted(fixture).isNotEmpty() }
            val stage = fixture.requests.single { it.string("method") == "image.attach_bytes" }.getJSONObject("params")
            assertEquals("photo.png", stage.string("filename"))
            assertArrayEquals(png.readBytes(), android.util.Base64.decode(stage.string("content_base64"), android.util.Base64.DEFAULT))
            val prompt = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
            assertEquals("Look at the picked PNG", prompt.string("text"))
            assertEquals("image/png", prompt.rows("attachments").single().string("mime"))
        } finally { kept?.delete(); png.delete() }
    }

    @Test fun aMissingPickedFileStaysNotSentAndDoesNotStopTheNextMessage() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val png = pickedPng()
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", png)
            val upload = compose.runOnIdle { checkNotNull(vm.uploadPickedAttachment(uri, vm.attachmentPickerRequest())) }
            runBlocking { withTimeout(15_000) { upload.join() } }
            val picked = vm.attachments.value.single()
            assertTrue(requireNotNull(dev.hermes.android.data.ChatAttachmentStore.file(picked, scope)).delete())
            val missing = QueuedMessage("Missing photo", listOf(picked), outcome = OFFLINE_OUTCOME, createdAt = 1)
            val next = QueuedMessage("Send without a photo", outcome = OFFLINE_OUTCOME, createdAt = 2)
            runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(missing, next)) } }
            compose.runOnIdle { flow<List<org.json.JSONObject>>(vm, "_attachments").value = emptyList() }
            startSavedDrain(vm, scope, closed = false)
            compose.waitUntil(20_000) {
                fixture.canonicalAdmissions.size == 1 && vm.chat.value.queued.any { it.id == next.id && it.state in setOf("accepted", "sent") }
            }
            assertEquals(listOf(next.text), submitted(fixture))
            val saved = savedDraft(scope).queued.single { it.id == missing.id }
            assertEquals(FILE_NOT_SENT_OUTCOME, saved.outcome)
            assertEquals(missing.submissionId, saved.submissionId)
            compose.onNodeWithTag("queue-not-sent:${missing.id}").assertIsDisplayed()
        } finally { png.delete() }
    }

    @Test fun sendOnAnIdleMissingFileReturnsItToNotSent() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val attachment = json("id" to java.util.UUID.randomUUID().toString(), "name" to "missing.png", "mime" to "image/png",
            "scope_key" to scope.key, "staged_file" to true, "size" to 128, "inline_receipt_bytes" to 172)
        assertNull(dev.hermes.android.data.ChatAttachmentStore.file(attachment, scope))
        val missing = QueuedMessage("Still missing", listOf(attachment), outcome = FILE_NOT_SENT_OUTCOME)
        runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(missing)) } }
        showChat(vm, vm.chat.value.messages, listOf(missing))
        compose.runOnIdle {
            field(vm, "foreground", true)
            fixture.holdNextResumeOf = scope.session
        }
        compose.onNodeWithTag("queue-not-sent:${missing.id}").assertIsDisplayed()
        compose.onNodeWithTag("queue-remove:${missing.id}").assertIsDisplayed()
        try {
            compose.onNodeWithTag("queue-send:${missing.id}").assertIsDisplayed().performClick()
            compose.waitUntil(10_000) {
                fixture.hasHeldAcknowledgement() && vm.chat.value.queued.any { it.id == missing.id && it.outcome.isEmpty() }
            }
        } finally { fixture.releasePromptAcknowledgement() }
        compose.waitUntil(20_000) { vm.chat.value.queued.any { it.id == missing.id && it.fileNotSent() } }
        val retried = savedDraft(scope).queued.single { it.id == missing.id }
        assertEquals(FILE_NOT_SENT_OUTCOME, retried.outcome)
        assertEquals(missing.submissionId, retried.submissionId)
        assertTrue(submitted(fixture).isEmpty())
        assertTrue(fixture.requests.none { it.string("method") == "image.attach_bytes" })
    }

    @Test fun aLegacyInlinePhotoReopensAndSendsOnce() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val name = "old-draft.png"
        val words = "Send the saved photo"
        val photo = pickedPng()
        val bytes = try { photo.readBytes() } finally { photo.delete() }
        val inline = json("id" to java.util.UUID.randomUUID().toString(), "state" to "ready", "scope_key" to scope.key,
            "name" to name, "mime" to "image/png", "staged_base64" to android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
        runBlocking { app.cache.write(scope, "draft", Draft(words, attachments = listOf(inline)).encode(), true) }

        compose.runOnIdle { vm.selectSession(scope.session) }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == scope.session && vm.chat.value.projectionReady && vm.attachments.value.isNotEmpty() }
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(20_000) { fixture.canonicalAdmissions.size == 1 && vm.attachments.value.isEmpty() }
        val stage = fixture.requests.single { it.string("method") == "image.attach_bytes" }.getJSONObject("params")
        assertEquals(name, stage.string("filename"))
        assertArrayEquals(bytes, android.util.Base64.decode(stage.string("content_base64"), android.util.Base64.DEFAULT))
        assertEquals(listOf(words), submitted(fixture))
    }

    private fun pickedPng(): java.io.File {
        val exports = java.io.File(app.cacheDir, "exports").apply { mkdirs() }
        return java.io.File.createTempFile("fix17c-", ".png", exports).apply {
            val bitmap = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
    }

    @Test fun aPermanentlyRefusedImageDoesNotBlockTheOpenChat() = refusedImage(closed = false)
    @Test fun aPermanentlyRefusedImageDoesNotBlockTheClosedChat() = refusedImage(closed = true)

    private fun refusedImage(closed: Boolean) = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        fixture.invalidImageFilename = "picked.png"
        val file = json("id" to "image", "name" to "picked.png", "mime" to "image/png",
            "scope_key" to scope.key, "staged_base64" to "iVBORw0KGgo=")
        val first = QueuedMessage("Image with a refused suffix", listOf(file), outcome = OFFLINE_OUTCOME, createdAt = 1)
        val next = QueuedMessage("After the refused image", outcome = OFFLINE_OUTCOME, createdAt = 2)
        runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(first, next)) } }
        startSavedDrain(vm, scope, closed)
        compose.waitUntil(20_000) { fixture.requests.any { it.string("method") == "image.attach_bytes" } }
        compose.waitUntil(20_000) { next.text in submitted(fixture) }
        assertTrue(savedDraft(scope).queued.single { it.id == first.id }.fileNotSent())
        assertEquals(listOf(next.text), submitted(fixture))
    }

    @Test fun imageMimeDisagreementAdvancesTheOpenQueue() = imageMimeDisagreement(closed = false)
    @Test fun imageMimeDisagreementAdvancesTheClosedQueue() = imageMimeDisagreement(closed = true)

    @Test fun aRefusedLegacyHeicAdvancesTheClosedQueue() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        fixture.legacyImageAttachFailure = 4016 to "unsupported image: synthetic.heic"
        val heic = java.io.File.createTempFile("fix17j-", ".heic", java.io.File(app.cacheDir, "exports").apply { mkdirs() })
        try {
            heic.writeBytes(byteArrayOf(0, 0, 0, 16) + "ftypheic".toByteArray() + ByteArray(4))
            val pickedBytes = heic.readBytes()
            fun assertLegacyUploads(count: Int) {
                val uploads = fixture.requests.filter { it.string("path") == "/api/files/upload" && it.string("method") == "POST" }
                assertEquals("Legacy HEIC upload count", count, uploads.size)
                uploads.forEachIndexed { index, upload ->
                    val body = upload.getJSONObject("body")
                    assertTrue("HEIC upload ${index + 1} keeps the original suffix", body.getString("path").endsWith("-synthetic.heic"))
                    val data = body.getString("data_url")
                    val prefix = "data:image/heic;base64,"
                    assertTrue("HEIC upload ${index + 1} has a HEIC data URL", data.startsWith(prefix))
                    assertArrayEquals("HEIC upload ${index + 1} contains the picked bytes", pickedBytes, java.util.Base64.getDecoder().decode(data.removePrefix(prefix)))
                }
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", heic, "synthetic.heic")
            assertEquals("image/heic", app.contentResolver.getType(uri))
            val upload = compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
                checkNotNull(vm.uploadPickedAttachment(uri, vm.attachmentPickerRequest()))
            }
            runBlocking { withTimeout(15_000) { upload.join() } }
            assertEquals("synthetic.heic", vm.attachments.value.single().string("name"))
            for (words in listOf("Look at the offline HEIC", "Send these later words")) {
                val send = compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
                runBlocking { withTimeout(15_000) { send.join() } }
            }
            val (first, next) = savedDraft(scope).queued
            assertEquals(listOf("Look at the offline HEIC", "Send these later words"), listOf(first.text, next.text))
            assertEquals("image/heic", first.attachments.single().string("mime"))
            assertTrue(submitted(fixture).isEmpty())
            val drain = compose.runOnIdle {
                field(vm, "sourceScope", fixture.scope.session("chat-b"))
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-b")
                field(vm, "client", fixture.client)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true)
                checkNotNull(vm.drainOfflineOutbox(openQueue = false))
            }
            runBlocking { withTimeout(20_000) { drain.join() } }
            val closedDrain = compose.runOnIdle {
                val jobs = BeaconViewModel::class.java.getDeclaredField("outboxSends").apply { isAccessible = true }.get(vm) as Map<*, *>
                jobs[scope.key] as? kotlinx.coroutines.Job
            }
            runBlocking { withTimeout(20_000) { closedDrain?.join() } }
            assertLegacyUploads(1)
            val stage = fixture.requests.single { it.string("method") == "image.attach" }.getJSONObject("params")
            assertTrue(stage.string("path").trim('"').endsWith("-synthetic.heic"))
            val refused = savedDraft(scope).queued.single { it.id == first.id }
            assertTrue("legacy unsupported HEIC should be Not sent, got ${refused.outcome}", refused.fileNotSent())
            assertEquals(first.submissionId, refused.submissionId)
            assertEquals(first.text, refused.text)
            assertEquals("synthetic.heic", refused.attachments.single().string("name"))
            assertEquals(listOf(next.text), submitted(fixture))
            assertEquals("chat-b", vm.chat.value.sessionId)
            fixture.nativeTurnStatus = "idle"
            compose.runOnIdle { vm.selectSession(scope.session, reopen = true) }
            runBlocking { withTimeout(20_000) { vm.awaitSelection() } }
            compose.onNodeWithTag("queue-not-sent:${first.id}").assertIsDisplayed()
            compose.onNodeWithTag("queue-send:${first.id}").assertIsDisplayed().performClick()
            compose.waitUntil(20_000) {
                fixture.requests.count { it.string("method") == "image.attach" } == 2 &&
                    savedDraft(scope).queued.singleOrNull { it.id == first.id }?.fileNotSent() == true
            }
            assertLegacyUploads(2)
            assertEquals(listOf(stage.string("path"), stage.string("path")), fixture.requests.filter { it.string("method") == "image.attach" }
                .map { it.getJSONObject("params").string("path") })
            assertEquals(first.submissionId, savedDraft(scope).queued.single { it.id == first.id }.submissionId)
            assertEquals(listOf(next.text), submitted(fixture))
        } finally { heic.delete() }
    }

    private fun imageMimeDisagreement(closed: Boolean) = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        fixture.stagedImageMime = { "image/jpeg" }
        val png = pickedPng()
        try {
            val bytes = android.util.Base64.encodeToString(png.readBytes(), android.util.Base64.NO_WRAP)
            val file = json("id" to "image", "name" to "refused.png", "mime" to "image/png",
                "scope_key" to scope.key, "staged_base64" to bytes)
            val first = QueuedMessage("Message with mismatched image", listOf(file), outcome = OFFLINE_OUTCOME, createdAt = 1)
            val next = QueuedMessage("Message after the mismatched image", outcome = OFFLINE_OUTCOME, createdAt = 2)
            runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(first, next)) } }
            startSavedDrain(vm, scope, closed)
            compose.waitUntil(20_000) { fixture.requests.any { it.string("method") == "image.attach_bytes" } }
            compose.waitUntil(20_000) { next.text in submitted(fixture) }
            val kept = savedDraft(scope).queued.single { it.id == first.id }
            assertTrue(kept.fileNotSent())
            assertEquals(bytes, kept.attachments.single().string("staged_base64"))
            assertEquals(first.submissionId, kept.submissionId)
            val prompt = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
            assertEquals(scope.session, prompt.string("session_id"))
            assertEquals(next.submissionId, prompt.string("submission_id"))
            assertEquals(listOf(next.text), submitted(fixture))
        } finally { png.delete() }
    }

    @Test fun refusalAfterLeavingTheChatSettlesItsReceiptAndUnblocksTheNextRow() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val first = QueuedMessage("Hermes refuses this prompt", outcome = OFFLINE_OUTCOME, createdAt = 1)
        val next = QueuedMessage("After the refused prompt", outcome = OFFLINE_OUTCOME, createdAt = 2)
        runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(first, next)) } }
        fixture.refusePromptText = first.text
        fixture.holdPromptAcknowledgement = true
        startSavedDrain(vm, scope, closed = false)
        compose.waitUntil(20_000) { fixture.hasHeldAcknowledgement() && fixture.nativeSocketMethods.any { it.second == "REFUSED prompt.submit" } }
        assertEquals("canonical", runBlocking { app.cache.read(scope, "pending")?.let { PendingSend.decode(scope, it) } }?.state)
        compose.runOnIdle { vm.selectSession("chat-b", reopen = true) }
        runBlocking { withTimeout(15_000) { vm.awaitSelection() } }
        assertEquals("chat-b", vm.chat.value.sessionId)
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(20_000) { savedDraft(scope).queued.singleOrNull { it.id == first.id }?.notSent() == true }
        assertNull(runBlocking { app.cache.read(scope, "pending") }?.takeIf { first.submissionId in it })
        compose.waitUntil(20_000) { next.text in submitted(fixture) }
        assertEquals(listOf(first.text, next.text), submitted(fixture))
        assertEquals("chat-b", vm.chat.value.sessionId)
    }

    @Test fun replayRefusalSettlesTheOpenChatsReceipt() = refusedReplay(closed = false)
    @Test fun replayRefusalSettlesTheClosedChatsReceipt() = refusedReplay(closed = true)

    @Test fun directRefusalAfterLeavingSendsTheNextRowWithoutReentering() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val first = "Direct prompt refused after leaving"
        val next = QueuedMessage("Send after the direct refusal", outcome = OFFLINE_OUTCOME)
        fixture.refusePromptText = first
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { field(vm, "foreground", true) }
        typeAndSend(first)
        compose.waitUntil(20_000) { fixture.hasHeldAcknowledgement() && fixture.nativeSocketMethods.any { it.second == "REFUSED prompt.submit" } }
        val receipt = PendingSend.decode(scope, checkNotNull(runBlocking { app.cache.read(scope, "pending") }))
        assertEquals("canonical", receipt.state)
        assertFalse(receipt.queued)
        assertEquals(first, receipt.draft.text)
        runBlocking { app.cache.changeBox(scope) { (it ?: Draft()).copy(queued = listOf(next)) } }
        compose.runOnIdle { vm.selectSession("chat-b", reopen = true) }
        runBlocking { withTimeout(15_000) { vm.awaitSelection() } }
        assertEquals("chat-b", vm.chat.value.sessionId)
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(20_000) { savedDraft(scope).queued.singleOrNull { it.id == receipt.id }?.notSent() == true }
        assertRefusedThenSent(fixture, receipt, next)
        assertEquals("chat-b", vm.chat.value.sessionId)
    }

    @Test fun directReplayRefusalAdvancesTheOpenQueue() = refusedReplay(closed = false, queued = false)
    @Test fun directReplayRefusalAdvancesTheClosedQueue() = refusedReplay(closed = true, queued = false)

    private fun refusedReplay(closed: Boolean, queued: Boolean = true) = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val first = QueuedMessage("Prompt refused on replay", state = "sending", outcome = OFFLINE_OUTCOME, createdAt = 1)
        val next = QueuedMessage("After the replay refusal", outcome = OFFLINE_OUTCOME, createdAt = 2)
        val receipt = PendingSend.create(scope, Draft(first.text), first.takeIf { queued }).copy(state = "canonical")
        fixture.refusePromptText = first.text
        runBlocking {
            app.cache.changeBox(scope) { Draft(queued = listOfNotNull(first.takeIf { queued }, next)) }
            app.cache.write(scope, "pending", receipt.encode(), true)
        }
        if (closed) startSavedDrain(vm, scope, closed = true) else compose.runOnIdle {
            field(vm, "foreground", true)
            vm.selectSession("chat-a", reopen = true)
        }
        assertRefusedThenSent(fixture, receipt, next)
        assertEquals(if (closed) "chat-b" else "chat-a", vm.chat.value.sessionId)
    }

    private fun assertRefusedThenSent(fixture: NativeExperienceFixture, receipt: PendingSend, next: QueuedMessage) {
        compose.waitUntil(20_000) { next.text in submitted(fixture) }
        val refused = savedDraft(receipt.scope).queued.single { it.id == receipt.id }
        assertTrue(refused.notSent())
        assertEquals(receipt.draft.text, refused.text)
        assertEquals(receipt.submissionId, refused.submissionId)
        assertNull(runBlocking { app.cache.read(receipt.scope, "pending") }?.let { PendingSend.decode(receipt.scope, it) }
            ?.takeIf { it.id == receipt.id })
        assertEquals(listOf(receipt.draft.text, next.text), submitted(fixture))
        assertEquals(listOf(receipt.submissionId, next.submissionId), fixture.requests.filter { it.string("method") == "prompt.submit" }
            .map { it.getJSONObject("params").string("submission_id") })
    }

    private fun savedDraft(scope: Scope) = runBlocking { requireNotNull(app.cache.read(scope, "draft")).let(Draft::decode) }

    private fun startSavedDrain(vm: BeaconViewModel, scope: Scope, closed: Boolean) = compose.runOnIdle {
        field(vm, "foreground", true)
        if (closed) {
            field(vm, "sourceScope", scope.session("chat-b"))
            flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-b")
        }
        vm.drainOfflineOutbox(openQueue = !closed)
    }

    @Test fun removingAStagedChipDuringTheWriteKeepsTheSavedFile() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val id = java.util.UUID.randomUUID().toString()
        val file = java.io.File(requireNotNull(dev.hermes.android.data.ChatAttachmentStore.dir), id)
        java.io.RandomAccessFile(file, "rw").use { it.setLength(2L * 1024 * 1024) }
        val attachment = json("id" to id, "name" to "kept.txt", "mime" to "text/plain", "staged_file" to true, "scope_key" to scope.key)
        val writing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        vm.beforeUnsentBoxCommitForTest = { writing.complete(Unit); resume.await() }
        try {
            val send = compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                vm.composer(TextFieldValue("Send the staged file"))
                flow<List<org.json.JSONObject>>(vm, "_attachments").value = listOf(attachment)
                vm.send()
            }
            runBlocking { withTimeout(15_000) { writing.await() } }
            assertTrue(vm.chat.value.queued.isEmpty())
            compose.onNodeWithContentDescription("Remove kept.txt").assertIsEnabled().performClick()
            assertTrue(vm.attachments.value.isEmpty())
            resume.complete(Unit)
            runBlocking { withTimeout(15_000) { send.join() } }
            assertEquals(id, savedDraft(scope).queued.single().attachments.single().string("id"))
            assertTrue("Removing the chip must not delete the committed row's file", file.isFile)
            assertEquals(2L * 1024 * 1024, file.length())
            assertTrue(submitted(fixture).isEmpty())
        } finally {
            resume.complete(Unit)
            vm.beforeUnsentBoxCommitForTest = null
            file.delete()
        }
    }

    @Test fun aFailedOfflineWriteLeavesTheComposerIntact() = failedOfflineWrite()
    @Test fun aFailedOfflineWriteLeavesNewerInputIntact() = failedOfflineWrite(edit = true)
    @Test fun aFailedOfflineWriteKeepsTheClosedChatsComposer() = failedOfflineWrite(leave = true)

    @Test fun aFailedOfflineWriteDuringAuthExpiryKeepsTheOriginalCheckpoint() = failedOfflineWriteDuringSignOut(explicit = false)
    @Test fun aFailedOfflineWriteDuringLogoutKeepsTheOriginalCheckpoint() = failedOfflineWriteDuringSignOut(explicit = true)

    private fun failedOfflineWriteDuringSignOut(explicit: Boolean) = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Unsent words in the original chat"
        val writing = CompletableDeferred<PendingSend>()
        val failWrite = CompletableDeferred<Unit>()
        vm.beforeUnsentBoxCommitForTest = {
            writing.complete(it)
            failWrite.await()
            throw java.io.IOException("Synthetic offline write failure during sign-out")
        }
        try {
            compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                vm.composer(TextFieldValue(words))
            }
            runBlocking { vm.checkpointNow() }
            assertEquals(words, savedDraft(scope).text)
            val send = compose.runOnIdle { vm.send() }
            assertEquals(words, runBlocking { withTimeout(15_000) { writing.await() }.draft.text })
            val signOut = if (explicit) {
                val generation = vm.javaClass.getDeclaredField("originGeneration").apply { isAccessible = true }
                val before = compose.runOnIdle { generation.getInt(vm) }
                val job = compose.runOnIdle {
                    field(vm, "client", fixture.client)
                    vm.logout()
                }
                // Logout reaches checkpointVisible before clearing the composer. Release the failed write after retirement has begun.
                compose.waitUntil(15_000) { compose.runOnUiThread { generation.getInt(vm) != before } }
                job
            } else {
                val retirement = runBlocking { app.auth.retireIfUnchanged(fixture.scope, app.auth.authorityEpoch.readVersion()) }
                assertTrue(retirement.removed)
                val fail = vm.javaClass.getDeclaredMethod("fail", Throwable::class.java).apply { isAccessible = true }
                compose.runOnIdle { fail.invoke(vm, dev.hermes.android.data.NativeAuthExpiredException(retirement.authority)) }
                assertTrue(vm.ui.value.setupWizard)
                assertTrue(vm.composer.value.text.isEmpty())
                null
            }
            failWrite.complete(Unit)
            runBlocking { withTimeout(15_000) { send.join(); signOut?.join() } }
            assertTrue(vm.ui.value.setupWizard)
            assertFalse(vm.ui.value.authenticated)
            assertTrue(vm.chat.value.sessionId.isEmpty() && vm.composer.value.text.isEmpty())
            assertTrue(vm.chat.value.queued.isEmpty())
            val original = savedDraft(scope)
            assertEquals(words, original.text)
            assertTrue(original.queued.isEmpty())
            assertNull(runBlocking { app.cache.read(scope.session("chat-b"), "draft") })
            assertTrue(submitted(fixture).isEmpty())
        } finally {
            failWrite.complete(Unit)
            vm.beforeUnsentBoxCommitForTest = null
        }
    }

    private fun failedOfflineWrite(edit: Boolean = false, leave: Boolean = false) = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Words still in their own composer"
        val file = json("id" to "test-file", "name" to "notes.txt", "mime" to "text/plain", "scope_key" to scope.key)
        val writing = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        var attempts = 0
        vm.beforeUnsentBoxCommitForTest = {
            attempts++
            writing.complete(Unit)
            fail.await()
            throw java.io.IOException("Synthetic draft write failure")
        }
        try {
            val send = compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                vm.composer(TextFieldValue(words))
                flow<List<org.json.JSONObject>>(vm, "_attachments").value = listOf(file)
                vm.send()
            }
            runBlocking { withTimeout(15_000) { writing.await() } }
            assertEquals(words, vm.composer.value.text)
            assertEquals(listOf("notes.txt"), vm.attachments.value.map { it.string("name") })
            assertTrue(vm.chat.value.queued.isEmpty())
            val duplicate = compose.runOnIdle {
                if (edit) vm.composer(TextFieldValue("The next draft"))
                if (leave) vm.selectSession("chat-b", reopen = true)
                vm.send()
            }
            runBlocking { withTimeout(15_000) { duplicate.join() } }
            assertEquals(1, attempts)
            fail.complete(Unit)
            runBlocking { withTimeout(15_000) { send.join(); vm.awaitSelection() } }
            assertEquals("Couldn't save the message. Keep the draft open and try again.", vm.ui.value.notice)
            if (leave) {
                assertEquals("chat-b", vm.chat.value.sessionId)
                assertTrue(vm.composer.value.text.isBlank())
                compose.runOnIdle { vm.selectSession(scope.session, reopen = true) }
                runBlocking { withTimeout(15_000) { vm.awaitSelection() } }
            }
            assertEquals(if (edit) "The next draft" else words, vm.composer.value.text)
            assertEquals(listOf("notes.txt"), vm.attachments.value.map { it.string("name") })
            assertTrue(vm.chat.value.queued.isEmpty())
            assertTrue(runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode)?.queued.orEmpty().isEmpty() })
            assertTrue(submitted(fixture).isEmpty())
        } finally {
            fail.complete(Unit)
            vm.beforeUnsentBoxCommitForTest = null
        }
    }

    @Test fun aShownOfflineRowSurvivesAColdReopenAndSendsOnce() {
        val phase = InstrumentationRegistry.getArguments().getString("checkpointProcess")
        if (phase == "reopen") return reopenCheckpointInNewProcess()
        val keep = phase == "save"
        withFixture(owner = if (keep) checkpointOwner else "synthetic-owner", keepCheckpoint = keep) { vm, fixture ->
            val scope = fixture.scope.session("chat-a")
            val durable = QueuedMessage("An older settled row", id = "saved-review", state = "settled", outcome = "cancelled")
            runBlocking {
                app.cache.write(scope, "draft", Draft(queued = listOf(durable)).encode(), true)
                app.cache.write(scope, "session", fixture.snapshot(scope.session).toString())
            }
            val words = "A visible and durable offline message"
            val writing = CompletableDeferred<Unit>()
            val commit = CompletableDeferred<Unit>()
            vm.beforeUnsentBoxCommitForTest = { writing.complete(Unit); commit.await() }
            val sent = compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                vm.composer(TextFieldValue(words))
                vm.send()
            }
            try {
                runBlocking { withTimeout(15_000) { writing.await() } }
                assertTrue("A pre-commit message is absent from the box", vm.chat.value.queued.none { it.text == words })
                assertEquals("The draft is still visible during the write", words, vm.composer.value.text)
            } finally { commit.complete(Unit) }
            runBlocking { withTimeout(15_000) { sent.join() } }
            val row = vm.chat.value.queued.single { it.text == words }
            val saved = runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode) }
            assertEquals("The composer and waiting row move together", "", saved?.text)
            assertEquals("The shown row exists on disk before a checkpoint", row.submissionId,
                saved?.queued?.single { it.text == words }?.submissionId)
            assertTrue("The older saved row stays in the box", saved?.queued.orEmpty().any { it.id == durable.id })
            assertEquals(emptyList<String>(), submitted(fixture))
            if (keep) {
                checkpointReceipt.writeText(json("pid" to android.os.Process.myPid(), "submission" to row.submissionId, "words" to words).toString())
                return@withFixture
            }
            compose.runOnUiThread { rendered.value = null; clear() }
            reopenCheckpoint(fixture, row.submissionId, words)
        }
    }

    private fun reopenCheckpointInNewProcess() {
        val receipt = org.json.JSONObject(checkpointReceipt.readText())
        assertNotEquals("The checkpointing Android process ended", receipt.getInt("pid"), android.os.Process.myPid())
        val scope = Scope("https://ui-fixture.invalid", checkpointOwner, "default", nativeProvider = "fixture").session("chat-a")
        val saved = runBlocking { app.cache.readMany(scope, listOf("draft", "session")) }
        val submission = receipt.getString("submission")
        val words = receipt.getString("words")
        assertEquals("Only disk survives process death", listOf(words),
            Draft.decode(saved.getValue("draft")).queued.filter { it.submissionId == submission }.map { it.text })
        try {
            // Fixture setup resets its own scope. Give it the checkpoints the new Android process just read.
            withFixture(owner = checkpointOwner) { vm, fixture ->
                assertEquals(scope, fixture.scope.session("chat-a"))
                compose.runOnUiThread { rendered.value = null; field(vm, "client", null); clear() }
                runBlocking { saved.forEach { (kind, value) -> app.cache.write(scope, kind, value, true) } }
                reopenCheckpoint(fixture, submission, words)
            }
        } finally {
            runBlocking { app.cache.delete(scope.copy(session = ""), OFFLINE_OUTBOX_KIND) }
            checkpointReceipt.delete()
        }
    }

    private fun reopenCheckpoint(fixture: NativeExperienceFixture, submission: String, words: String) {
        val scope = fixture.scope.session("chat-a")
        val reopened = ViewModelStore()
        try {
            val next = compose.runOnUiThread {
                ViewModelProvider(reopened, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.waitUntil(10_000) { !next.ui.value.restoringSession }
            compose.runOnIdle {
                field(next, "cachedOwnerScope", fixture.scope)
                field(next, "cachedOwnerAdmission", fixture.client.capturedSignInAdmission())
                flow<AppState>(next, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true)
                next.selectSession(scope.session, reopen = true)
            }
            runBlocking { withTimeout(15_000) { next.awaitSelection() } }
            assertEquals("The new model restores the waiting words once", listOf(words),
                next.chat.value.queued.filter { it.submissionId == submission }.map { it.text })
            compose.runOnIdle { field(next, "client", fixture.client); next.drainOfflineOutbox() }
            compose.waitUntil(15_000) { words in submitted(fixture) }
            val drained = compose.runOnIdle { next.drainOfflineOutbox() }
            runBlocking { withTimeout(15_000) { drained?.join() } }
            assertEquals("Only the offline attempt sends, once", listOf(words), submitted(fixture))
        } finally { compose.runOnUiThread { reopened.clear() } }
    }

    @Test fun aBackgroundCallSavePreservesDurableRowsAndTheComposer() = withFixture { _, fixture ->
        val scope = fixture.scope.session("chat-a")
        val waiting = QueuedMessage("Already saved", outcome = OFFLINE_OUTCOME)
        runBlocking { app.cache.changeBox(scope) { Draft("Saved draft", queued = listOf(waiting)) } }
        assertTrue(runBlocking { dev.hermes.android.voice.keepUnsentWork(app.cache, scope, listOf("Words held after a call")) { true } })
        val saved = runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode) }
        assertEquals("Saved draft", saved?.text)
        assertEquals(listOf(waiting.text, "Words held after a call"), saved?.queued?.map { it.text })
    }

    @Test fun aQueuedMessageIsInTheBoxNotTheChatWhileTheReplyRuns() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startTurn(vm, fixture)
        // The empty composer says what Send will do while a reply runs; once a message is typed, the pill says it too.
        compose.onNodeWithText("Queue a message…").assertExists()
        compose.onAllNodesWithText("Correct the response...").assertCountEquals(0)
        compose.onNodeWithTag("message-input").performTextInput("Wait for the reply")
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Queue")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "queued" && vm.composer.value.text.isBlank() }
        val id = vm.chat.value.queued.single().id
        // On screen: in the box, once, and not a chat bubble.
        compose.onNodeWithTag("queue-box").assertIsDisplayed()
        compose.onNodeWithTag("queue-text:$id").assertTextEquals("Wait for the reply")
        // While a reply runs the button is Steer; a waiting message never says Retry.
        compose.onNodeWithTag("queue-steer:$id").assertIsDisplayed()
        compose.onAllNodesWithTag("queue-retry:$id").assertCountEquals(0)
        compose.onAllNodesWithTag("queue-send:$id").assertCountEquals(0)
        compose.onAllNodesWithTag("queued-message:$id").assertCountEquals(0)
        compose.onAllNodesWithText("Wait for the reply").assertCountEquals(1)
        // TalkBack: Edit and Remove name the message they belong to, as the attachment's remove button does.
        compose.onNodeWithTag("queue-edit:$id").assertContentDescriptionEquals("Edit Wait for the reply")
        compose.onNodeWithTag("queue-remove:$id").assertContentDescriptionEquals("Remove Wait for the reply")
        // Hermes received only the first message.
        assertEquals(listOf("Begin a synthetic turn"), submitted(fixture))
        // Not covered here: the reply ending and the message being sent by itself. On this legacy gateway (no admission) the finished turn cannot be
        // proven (1.1.34), so the message waits for a reopen (BusyTurnSendUiTest.identicalQueuedSendsKeepIdsAndDrainWhileANewerDraftExists). On the canonical
        // fixture the whole path (box, reply ends, sent once, in the chat with its ticks) is BusyTurnSendUiTest.aMessageQueuedWhileAReplyRunsIsSentOnceByItselfWhenTheReplyEndsAndMovesFromTheBoxIntoTheChat.
        // What happens once a box message is sent is also covered by retryOnANotSentMessageSendsItExactlyOnce_andItMovesIntoTheChat.
    }

    @Test fun theSteerButtonSendsTheQueuedMessageNowAsASteer_andTheChatMarksIt() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startTurn(vm, fixture)
        fixture.emitNativeEvent("message.delta", json("text" to "Existing live output"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Existing live output" }
        typeAndSend("Please focus on cost")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "queued" }
        val id = vm.chat.value.queued.single().id
        compose.onNodeWithTag("queue-steer:$id").assertIsDisplayed()
        assertTrue("nothing was steered yet", fixture.requests.none { it.string("method") == "session.steer" })
        fixture.holdSteerAcknowledgement = true
        compose.onNodeWithTag("queue-steer:$id").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        val steer = fixture.requests.single { it.string("method") == "session.steer" }.getJSONObject("params")
        assertEquals("Please focus on cost", steer.string("text")); assertEquals("runtime-chat-a", steer.string("session_id"))
        // It left the box and is in the chat at once: Steer marker, one grey tick until Hermes acknowledges.
        compose.onAllNodesWithTag("queue-row:$id").assertCountEquals(0)
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:$id"))
        compose.onNode(hasTestTag("steer-marker:$id") and hasAnyAncestor(hasTestTag("queued-message:$id")), useUnmergedTree = true).assertExists()
        compose.onNode(tickIn(id, "pending"), useUnmergedTree = true).assertExists()
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { vm.chat.value.queued.single().state == "accepted" }
        // Hermes has it and the reply is streaming now: two blue ticks.
        compose.onNode(tickIn(id, "answered"), useUnmergedTree = true).assertExists()
        assertEquals("sent once, as a steer", 1, fixture.requests.count { it.string("method") == "session.steer" })
        assertEquals("not also queued as a second prompt", listOf("Begin a synthetic turn"), submitted(fixture))
    }

    @Test fun steerModeSendsAtOnceWithTheMarker_andThereIsNoBox() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        fixture.emitNativeEvent("message.delta", json("text" to "Existing live output"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Existing live output" }
        compose.onNodeWithText("Steer the reply…").assertExists()
        compose.onNodeWithTag("message-input").performTextInput("Be concise")
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Steer")
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Steer").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        assertEquals("Be concise", fixture.requests.single { it.string("method") == "session.steer" }.getJSONObject("params").string("text"))
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.kind == "steer" }
        val id = vm.chat.value.queued.single().id
        compose.onAllNodesWithTag("queue-box").assertCountEquals(0)
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:$id"))
        compose.onNode(hasTestTag("steer-marker:$id") and hasAnyAncestor(hasTestTag("queued-message:$id")), useUnmergedTree = true).assertExists()
    }

    @Test fun editPutsTheWordsBackInTheComposer_andRemoveDropsTheMessage_neitherSendsAnything() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startTurn(vm, fixture)
        for (text in listOf("Edit this one", "Remove this one")) {
            typeAndSend(text)
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == text } && vm.composer.value.text.isBlank() }
        }
        // Oldest first, two rows in one box.
        val first = vm.chat.value.queued.first { it.text == "Edit this one" }.id
        val second = vm.chat.value.queued.first { it.text == "Remove this one" }.id
        assertTrue(compose.onNodeWithTag("queue-row:$first").fetchSemanticsNode().boundsInRoot.top < compose.onNodeWithTag("queue-row:$second").fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithTag("queue-edit:$first").performClick()
        compose.waitUntil(15_000) { vm.composer.value.text == "Edit this one" && vm.chat.value.queued.size == 1 }
        compose.onAllNodesWithTag("queue-row:$first").assertCountEquals(0)
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue()) }
        compose.onNodeWithTag("queue-remove:$second").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.isEmpty() }
        compose.onAllNodesWithTag("queue-box").assertCountEquals(0)
        assertEquals("neither action sent anything", listOf("Begin a synthetic turn"), submitted(fixture))
    }

    @Test fun aDoubleTapOnSteerSteersOnlyOnce() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startTurn(vm, fixture)
        fixture.emitNativeEvent("message.delta", json("text" to "Existing live output"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Existing live output" }
        typeAndSend("Please focus on cost")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "queued" }
        val id = vm.chat.value.queued.single().id
        fixture.holdSteerAcknowledgement = true
        // Two taps in one gesture: the second reaches the button before the first has changed the screen.
        compose.onNodeWithTag("queue-steer:$id").performTouchInput { click(); click() }
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        Thread.sleep(2_000)
        fixture.releasePromptAcknowledgement()
        compose.waitForIdle()
        assertEquals("one tap pair, one steer", 1, fixture.requests.count { it.string("method") == "session.steer" })
    }

    @Test fun twoSteerQueuedCallsInARowSteerOnce() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startTurn(vm, fixture)
        fixture.emitNativeEvent("message.delta", json("text" to "Existing live output"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Existing live output" }
        typeAndSend("Please focus on cost")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "queued" }
        val id = vm.chat.value.queued.single().id
        fixture.holdSteerAcknowledgement = true
        // Both calls start before the screen state changes: the second still sees the row waiting.
        compose.runOnUiThread { vm.steerQueued(id); vm.steerQueued(id) }
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        Thread.sleep(2_000)
        fixture.releasePromptAcknowledgement()
        compose.waitForIdle()
        assertEquals("the same steer is never posted twice", 1, fixture.requests.count { it.string("method") == "session.steer" })
        assertEquals(1, vm.chat.value.queued.count { it.id == id })
    }

    // Chat join (Root, after the chat-121-10 fold): a file that could not get through says "Not sent" once, on its row with its Send.
    @Test fun aStalledFileSaysNotSentOnceWithItsSend() = withFixture { vm, _ ->
        val stalled = QueuedMessage("Synthetic report attached", listOf(json("name" to "Synthetic report.pdf", "mime" to "application/pdf")),
            state = "queued", outcome = FILE_NOT_SENT_OUTCOME, held = queuedHoldReason(dev.hermes.android.data.AttachmentStalled()))
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(status = "", queued = listOf(stalled)) }
        compose.waitForIdle()
        compose.onNodeWithTag("queue-not-sent:${stalled.id}").assertIsDisplayed()
        compose.onAllNodesWithText("Not sent", substring = true).assertCountEquals(1)
        compose.onNodeWithTag("queue-send:${stalled.id}").assertIsDisplayed()
    }

    /**
     * fixrev-send-129 (REVIEW-5LANES-129 SHOULD 8): a held bubble whose outcome is not known offers only its words. A tap opens nothing; a long-press
     * opens the menu with Copy and Select text, and nothing offers to check, send again or remove it (the chat settles it by itself).
     */
    @Test fun aHeldBubbleOfUnknownOutcomeOffersOnlyItsWords() = withFixture { vm, fixture ->
        val now = System.currentTimeMillis()
        val unknown = QueuedMessage("Synthetic message of unknown outcome", state = "unknown", admissionId = "admission-synthetic", createdAt = now - 20_000)
        val saved = QueuedMessage("Synthetic message Hermes saved", state = "sent", rowId = "", createdAt = now - 10_000)
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(unknown, saved)) }
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(unknown, saved)) } }
        compose.waitForIdle()
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-bubble:${unknown.id}"))
        // A tap opens nothing, on either bubble.
        for (item in listOf(saved, unknown)) {
            compose.onNodeWithTag("queued-bubble:${item.id}").performClick()
            compose.onAllNodesWithTag("message-actions:${item.id}").assertCountEquals(0)
        }
        // A long-press opens the menu: the words only.
        compose.onNodeWithTag("queued-bubble:${unknown.id}").performTouchInput { longClick() }
        compose.onNodeWithTag("message-actions:${unknown.id}").assertIsDisplayed()
        compose.onNodeWithTag("message-copy:${unknown.id}").assertIsDisplayed()
        compose.onNodeWithTag("message-select:${unknown.id}").assertIsDisplayed()
        listOf("message-retry", "message-delete").forEach { compose.onAllNodesWithTag("$it:${unknown.id}").assertCountEquals(0) }
        listOf("Check if it arrived", "Resend", "Remove this copy", "Retry", "Delete").forEach { compose.onAllNodesWithText(it).assertCountEquals(0) }
    }

    @Test fun sendInTheBoxSaysWhatBlocksItWhenAnEarlierMessageIsNotConfirmed() = withFixture { vm, fixture ->
        val now = System.currentTimeMillis()
        val earlier = QueuedMessage("Synthetic earlier message", state = "unknown", admissionId = "admission-synthetic", createdAt = now - 20_000)
        val waiting = QueuedMessage("Synthetic waiting message", createdAt = now - 10_000)
        showChat(vm, emptyList(), listOf(earlier, waiting))
        compose.onNodeWithTag("queue-send:${waiting.id}").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { vm.ui.value.notice.isNotBlank() }
        assertEquals("Wait for your last message first.", vm.ui.value.notice)
        assertTrue("nothing was sent", fixture.requests.none { it.string("method") == "prompt.submit" })
    }

    /**
     * The review's exact case on a screen: the chat is in use from another client, Hermes answered this phone's send "queued" behind that turn, and that
     * turn's reply streams. This message gets two grey ticks and never blue; a message whose own admission started is answered by the reply that streams.
     */
    @Test fun aMessageQueuedBehindAnotherTurnKeepsTwoGreyTicksWhileThatReplyStreams() = withFixture { vm, _ ->
        val now = System.currentTimeMillis()
        val rows = listOf(
            Message("1", "user", "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
            Message("2", "assistant", "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000),
        )
        val behind = QueuedMessage("Book the 11:45 instead", state = "accepted", admissionId = "admission-behind", admissionStatus = "queued", createdAt = now - 30_000, afterRowId = "2")
        val running = QueuedMessage("Also compare hotels near the airport", state = "accepted", admissionId = "admission-running", admissionStatus = "started", createdAt = now - 20_000, afterRowId = "2")
        showChat(vm, rows, listOf(behind, running))
        // Another turn's reply streams now.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-chat-a", liveText = "Another client's reply is streaming…") }
        compose.waitForIdle()
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${running.id}"))
        compose.onNode(tickIn(behind.id, "delivered"), useUnmergedTree = true).assertExists()
        compose.onAllNodes(tickIn(behind.id, "answered"), useUnmergedTree = true).assertCountEquals(0)
        compose.onNode(tickIn(running.id, "answered"), useUnmergedTree = true).assertExists()
    }

    /**
     * The commonest path, end to end with Hermes' real sequence: Hermes answers this send "queued" (it does to every fresh send), then starts the turn
     * and streams its reply. The ticks stay grey through Thinking, a wait line and tool progress, and turn blue at the reply's first words, while it still streams.
     */
    @Test fun aSendOnAnIdleChatTurnsBlueWhileItsReplyStreams() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        typeAndSend("Begin a synthetic turn")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.state == "accepted" && it.admissionId.isNotBlank() } == true }
        val id = vm.chat.value.queued.single().id
        assertEquals("Hermes answered the send as queued, as it does for every fresh send", listOf("queued"), fixture.submitAnswers.toList())
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        // Root's rule (TURN-121): Thinking, Hermes' wait line and tool progress are not an answer. Hermes started the turn, and the ticks stay grey.
        fixture.emitNativeEvent("reasoning.delta", json("text" to "Planning the reply"))
        fixture.emitNativeEvent("thinking.delta", json("text" to "⏳ waiting on example-model — 30s with no output yet"))
        fixture.emitNativeEvent("tool.start", json("tool_call_id" to "tool-grey", "name" to "terminal", "context" to ""))
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.admissionStatus == "started" && vm.chat.value.liveTools.isNotEmpty() }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:$id"))
        compose.onNode(tickIn(id, "delivered"), useUnmergedTree = true).assertExists()
        compose.onAllNodes(tickIn(id, "answered"), useUnmergedTree = true).assertCountEquals(0)
        fixture.emitNativeEvent("message.delta", json("text" to "The reply is still streaming"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "The reply is still streaming" }
        // The reply has not ended, and its first words turn the ticks blue.
        assertTrue(vm.chat.value.streamId.isNotBlank())
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:$id"))
        compose.waitUntil(15_000) { compose.onAllNodes(tickIn(id, "answered"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(tickIn(id, "delivered"), useUnmergedTree = true).assertCountEquals(0)
    }

    /** The other half: another client's turn runs, Hermes holds this send queued behind it. Grey while that reply streams, blue once Hermes starts THIS message. */
    @Test fun aSendBehindAnotherTurnStaysGreyUntilItsOwnTurnStarts() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.nativeTurnStatus = "working"
        fixture.executingAdmission = "admission-other-client"
        fixture.queueNextCanonicalSubmission.set(true)
        typeAndSend("Book the 11:45 instead")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.state == "accepted" && it.admissionId.isNotBlank() } == true }
        val sent = vm.chat.value.queued.single()
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        // The other client's reply streams: its frames name its own admission.
        fixture.emitNativeEvent("message.delta", json("text" to "Another client's reply is streaming"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Another client's reply is streaming" }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${sent.id}"))
        compose.onNode(tickIn(sent.id, "delivered"), useUnmergedTree = true).assertExists()
        compose.onAllNodes(tickIn(sent.id, "answered"), useUnmergedTree = true).assertCountEquals(0)
        assertEquals("queued", vm.chat.value.queued.single().admissionStatus)
        // Hermes now claims this message: the frames name its admission.
        fixture.startCanonicalTurn(sent.admissionId, live = true)
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.admissionStatus == "started" }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${sent.id}"))
        compose.onNode(tickIn(sent.id, "answered"), useUnmergedTree = true).assertExists()
    }

    /**
     * R9 Nice 8: Hermes answers a fresh send "queued", claims the row afterwards and pushes the stamped `message.start` to the stream the phone has attached
     * (gateway/session_events.py publish -> fanout.write). That live frame starts the turn; the ticks stay grey until its first words (Root's rule, TURN-121), and the stamp is gone after the terminal frame.
     */
    @Test fun theStampedStartThatArrivesLiveAfterTheQueuedAnswerStartsTheTurnAndItsWordsTurnTheTicksBlue() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        // Answered "queued"; Hermes shows the chat working as it takes the row, and the stamped start comes later, as a live frame on the stream the phone has attached.
        fixture.nativeTurnStatus = "working"
        fixture.queueNextCanonicalSubmission.set(true)
        typeAndSend("Begin a synthetic turn")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.state == "accepted" && it.admissionId.isNotBlank() } == true }
        val sent = vm.chat.value.queued.single()
        assertEquals(listOf("queued"), fixture.submitAnswers.toList())
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${sent.id}"))
        compose.onNode(tickIn(sent.id, "delivered"), useUnmergedTree = true).assertExists()
        compose.onAllNodes(tickIn(sent.id, "answered"), useUnmergedTree = true).assertCountEquals(0)
        assertNull("Hermes has not claimed the row yet", fixture.executingAdmission)
        // The claim: the stamped start goes to the attached stream as a live frame.
        fixture.startCanonicalTurn(sent.admissionId, live = true)
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.admissionStatus == "started" }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${sent.id}"))
        compose.onNode(tickIn(sent.id, "delivered"), useUnmergedTree = true).assertExists()
        // The reply ends: the terminal frame is the last one that carries the stamp.
        fixture.emitNativeEvent("message.delta", json("text" to "The reply is streaming"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "The reply is streaming" }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${sent.id}"))
        compose.waitUntil(15_000) { compose.onAllNodes(tickIn(sent.id, "answered"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "The reply is streaming"))
        assertNull("The stamp is cleared right after the terminal frame", fixture.executingAdmission)
    }

    @Test fun aMessageHermesDidNotTakeGoesBackToTheBoxAtOnce_withNoGapAndNoCopy() = withFixture(canonical = true) { vm, fixture ->
        val item = QueuedMessage("Synthetic failing message", state = "accepted", admissionId = "admission-synthetic")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(item)) }
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(item)) } }
        // As sent: a chat bubble with two grey ticks, and nothing in the box.
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${item.id}"))
        compose.onNode(tickIn(item.id, "delivered"), useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("queue-box").assertCountEquals(0)
        // Record every state the chat passes through while the receipt check settles it as failed.
        val seen = CopyOnWriteArrayList<ChatState>()
        val recorder = CoroutineScope(Dispatchers.Default).launch { vm.chat.collect { seen += it } }
        // Hermes cancelled the admission before it ever started: the only receipt that proves the message was never taken.
        fixture.admissionReceiptStatus = "terminal"; fixture.admissionReceiptOutcome = "cancelled"
        // fixrev-send-129: nothing to tap; the open chat's watch reads the receipt by itself.
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.state == "settled" && it.outcome == "cancelled" } == true }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queue-not-sent:${item.id}").fetchSemanticsNodes().isNotEmpty() }
        recorder.cancel()
        // On screen: gone from the chat, in the box as Not sent, with Retry, Edit and Remove.
        compose.onAllNodesWithTag("queued-message:${item.id}").assertCountEquals(0)
        compose.onAllNodesWithText("Synthetic failing message").assertCountEquals(1)
        compose.onNodeWithTag("queue-not-sent:${item.id}").assertIsDisplayed()
        listOf("queue-retry", "queue-edit", "queue-remove").forEach { compose.onNodeWithTag("$it:${item.id}").assertIsDisplayed() }
        // In every state the chat held, the message was in exactly one place: never in neither, never in both.
        for (state in seen.filter { it.queued.isNotEmpty() }) {
            val inBox = queueBoxItems(state.queued).any { it.id == item.id }
            val inChat = chatTimelineMessages(state.messages, state.queued).any { it.id == "queued:${item.id}" }
            assertNotEquals("in the box: $inBox, in the chat: $inChat", inBox, inChat)
        }
        assertTrue("nothing was sent again by itself", fixture.requests.none { it.string("method") == "prompt.submit" })
    }

    @Test fun aMessageWhoseTurnFailedStaysInTheChatWithTwoGreyTicks_andNothingOffersToSendItAgain() = withFixture(canonical = true) { vm, fixture ->
        val item = QueuedMessage("Synthetic message whose turn failed", state = "accepted", admissionId = "admission-synthetic")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(item)) }
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(item)) } }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${item.id}"))
        compose.onNode(tickIn(item.id, "delivered"), useUnmergedTree = true).assertExists()
        // Hermes started this admission and its turn failed: the message reached the agent.
        fixture.admissionReceiptStatus = "terminal"; fixture.admissionReceiptOutcome = "failed"
        // fixrev-send-129: nothing to tap; the open chat's watch reads the receipt by itself.
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.state == "settled" && it.outcome == "failed" } == true }
        compose.waitForIdle()
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${item.id}"))
        // Hermes settles a failed turn only for one it started: the message reached Hermes but was never answered (Root's rule, TURN-121), so two grey ticks.
        compose.onNode(tickIn(item.id, "delivered"), useUnmergedTree = true).assertExists()
        compose.onAllNodes(tickIn(item.id, "answered"), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("Synthetic message whose turn failed").assertCountEquals(1)
        compose.onAllNodesWithTag("queue-box").assertCountEquals(0)
        compose.onAllNodesWithTag("queue-not-sent:${item.id}").assertCountEquals(0)
        compose.onAllNodesWithTag("queue-retry:${item.id}").assertCountEquals(0)
        // Its menu offers its words only, never Retry or Delete.
        compose.onNodeWithTag("queued-bubble:${item.id}").performTouchInput { longClick() }
        compose.onNodeWithTag("message-copy:${item.id}").assertIsDisplayed()
        listOf("message-retry", "message-delete").forEach { compose.onAllNodesWithTag("$it:${item.id}").assertCountEquals(0) }
        assertTrue("nothing was sent again", fixture.requests.none { it.string("method") == "prompt.submit" })
    }

    private fun showChat(vm: BeaconViewModel, rows: List<Message>, queued: List<QueuedMessage>) {
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = rows, queued = queued) }
        compose.waitForIdle()
    }

    private fun captureShot(name: String) {
        compose.waitForIdle()
        val directory = java.io.File(compose.activity.filesDir, "native-experience/queue-box").apply { mkdirs() }
        val bitmap = requireNotNull(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        java.io.File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    /** Screenshots for the owner's review, synthetic text only: the three ticks and a Steer bubble, the box with two items, and Not sent in the box. */
    @Test fun screenshotsOfTheTicksTheSteerMarkerAndTheBox() = withFixture { vm, _ ->
        val now = System.currentTimeMillis()
        val rows = listOf(
            Message("1", "user", "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
            Message("2", "assistant", "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000),
            Message("3", "user", "Thanks, check the prices for the morning one.", sessionId = "chat-a", recordedAt = now - 60_000),
        )
        val unconfirmed = QueuedMessage("Book the 11:45 instead", state = "unknown", createdAt = now - 30_000, afterRowId = "3")
        val steer = QueuedMessage("Only direct flights, please", state = "accepted", kind = "steer", createdAt = now - 20_000, afterRowId = "3")
        val waiting = listOf(
            QueuedMessage("Also compare hotels near the airport", createdAt = now - 10_000),
            QueuedMessage("Remind me to pack a charger", createdAt = now - 5_000),
        )
        fun show(queued: List<QueuedMessage>) = showChat(vm, rows, queued)
        fun capture(name: String) = captureShot(name)
        show(listOf(unconfirmed, steer))
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${steer.id}"))
        compose.onNode(hasTestTag("send-tick:answered") and hasAnyAncestor(hasTestTag("message-row:1")), useUnmergedTree = true).assertExists()
        compose.onNode(hasTestTag("send-tick:delivered") and hasAnyAncestor(hasTestTag("message-row:3")), useUnmergedTree = true).assertExists()
        compose.onNode(tickIn(unconfirmed.id, "pending"), useUnmergedTree = true).assertExists()
        compose.onNode(hasTestTag("steer-marker:${steer.id}") and hasAnyAncestor(hasTestTag("queued-message:${steer.id}")), useUnmergedTree = true).assertExists()
        capture("1-ticks-and-steer")
        show(waiting)
        compose.onNodeWithTag("queue-box").assertIsDisplayed()
        compose.onNodeWithTag("queue-row:${waiting[0].id}").assertIsDisplayed()
        compose.onNodeWithTag("queue-row:${waiting[1].id}").assertIsDisplayed()
        // No reply is running and nothing failed: a waiting message says Send, never Retry.
        waiting.forEach { compose.onNodeWithTag("queue-send:${it.id}").assertIsDisplayed(); compose.onAllNodesWithTag("queue-retry:${it.id}").assertCountEquals(0) }
        capture("2-box-with-two-items")
        // The same box while a reply runs: Steer is offered on each plain-text message.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-chat-a", liveText = "Checking prices for the morning flight…") }
        compose.waitForIdle()
        compose.onNodeWithTag("queue-steer:${waiting[0].id}").assertIsDisplayed()
        compose.onNodeWithTag("queue-steer:${waiting[1].id}").assertIsDisplayed()
        capture("2b-box-while-a-reply-runs")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", liveText = "") }
        compose.waitForIdle()
        show(listOf(QueuedMessage("Send the itinerary to my team", state = "settled", outcome = "cancelled", createdAt = now - 15_000), waiting[0]))
        val notSent = vm.chat.value.queued.first()
        compose.onNodeWithTag("queue-not-sent:${notSent.id}").assertIsDisplayed()
        // Retry only on the message that was not sent; the waiting one still says Send.
        compose.onNodeWithTag("queue-retry:${notSent.id}").assertIsDisplayed()
        compose.onAllNodesWithTag("queue-send:${notSent.id}").assertCountEquals(0)
        compose.onNodeWithTag("queue-send:${waiting[0].id}").assertIsDisplayed()
        compose.onAllNodesWithTag("queue-retry:${waiting[0].id}").assertCountEquals(0)
        capture("3-not-sent-in-the-box")
    }

    /**
     * An own bubble the phone still tracks has no dots button: a long-press opens the menu, and TalkBack gets a long-click label and one action per item.
     * fixrev-send-129: the items are the words only (Copy, Select text), the same as the menu shows, and none checks, resends or removes the message.
     */
    @Test fun aHeldBubbleHasNoDotsButAndALongPressOpensItsMenu_withTalkBackActions() = withFixture { vm, fixture ->
        val now = System.currentTimeMillis()
        val unknown = QueuedMessage("Synthetic message of unknown outcome", state = "unknown", admissionId = "admission-synthetic", createdAt = now - 20_000)
        val settled = QueuedMessage("Synthetic message Hermes saved", state = "sent", rowId = "", createdAt = now - 10_000)
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(unknown, settled)) }
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(unknown, settled)) } }
        compose.waitForIdle()
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-bubble:${unknown.id}"))
        // No dots button, for either bubble.
        listOf(unknown, settled).forEach { compose.onAllNodesWithTag("queued-actions:${it.id}").assertCountEquals(0) }
        // TalkBack: a long-click label naming the menu, one custom action per item in the menu's order, then the one that opens the menu.
        val words = listOf("Copy", "Select text")
        for (item in listOf(unknown, settled)) {
            val config = compose.onNodeWithTag("queued-bubble:${item.id}").fetchSemanticsNode().config
            assertEquals("Message actions", config[androidx.compose.ui.semantics.SemanticsActions.OnLongClick].label)
            assertEquals(words + "More message actions", config[androidx.compose.ui.semantics.SemanticsActions.CustomActions].map { it.label })
        }
        // A long-press opens the same menu: exactly the items TalkBack lists, and no recovery action.
        compose.onNodeWithTag("queued-bubble:${unknown.id}").performTouchInput { longClick() }
        compose.onNodeWithTag("message-copy:${unknown.id}").assertIsDisplayed()
        compose.onNodeWithTag("message-select:${unknown.id}").assertIsDisplayed()
        listOf("message-retry", "message-delete").forEach { compose.onAllNodesWithTag("$it:${unknown.id}").assertCountEquals(0) }
        listOf("Check if it arrived", "Resend", "Remove this copy").forEach { compose.onAllNodesWithText(it).assertCountEquals(0) }
        // The item works: Copy closes the menu, and the message stays (nothing is removed or sent).
        compose.onNodeWithTag("message-copy:${unknown.id}").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:${unknown.id}").fetchSemanticsNodes().isEmpty() }
        assertTrue(vm.chat.value.queued.any { it.id == unknown.id })
        compose.onAllNodesWithTag("queued-bubble:${unknown.id}").assertCountEquals(1)
    }

    /** The same screen in the light theme: blue ticks on a light bubble, and the box with a Not sent row and a waiting one. */
    @Test fun screenshotInTheLightTheme() = withFixture(light = true) { vm, _ ->
        val now = System.currentTimeMillis()
        val rows = listOf(
            Message("1", "user", "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
            Message("2", "assistant", "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000),
            Message("3", "user", "Thanks, check the prices for the morning one.", sessionId = "chat-a", recordedAt = now - 60_000),
        )
        val unconfirmed = QueuedMessage("Book the 11:45 instead", state = "unknown", createdAt = now - 30_000, afterRowId = "3")
        val steer = QueuedMessage("Only direct flights, please", state = "accepted", kind = "steer", createdAt = now - 20_000, afterRowId = "3")
        val notSent = QueuedMessage("Send the itinerary to my team", state = "settled", outcome = "cancelled", createdAt = now - 15_000)
        val waiting = QueuedMessage("Also compare hotels near the airport", createdAt = now - 10_000)
        showChat(vm, rows, listOf(unconfirmed, steer))
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${steer.id}"))
        compose.onNode(hasTestTag("send-tick:answered") and hasAnyAncestor(hasTestTag("message-row:1")), useUnmergedTree = true).assertExists()
        compose.onNode(hasTestTag("send-tick:delivered") and hasAnyAncestor(hasTestTag("message-row:3")), useUnmergedTree = true).assertExists()
        compose.onNode(tickIn(unconfirmed.id, "pending"), useUnmergedTree = true).assertExists()
        compose.onNode(hasTestTag("steer-marker:${steer.id}") and hasAnyAncestor(hasTestTag("queued-message:${steer.id}")), useUnmergedTree = true).assertExists()
        // No dots button beside own bubbles: the menu opens by long-press.
        compose.onAllNodesWithTag("queued-actions:${unconfirmed.id}").assertCountEquals(0)
        compose.onAllNodesWithTag("unconfirmed-actions").assertCountEquals(0)
        captureShot("1-ticks-and-steer-light")
        showChat(vm, rows, listOf(unconfirmed, steer, notSent, waiting))
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${steer.id}"))
        compose.onNodeWithTag("queue-not-sent:${notSent.id}").assertIsDisplayed()
        compose.onNodeWithTag("queue-retry:${notSent.id}").assertIsDisplayed()
        compose.onNodeWithTag("queue-send:${waiting.id}").assertIsDisplayed()
        captureShot("4-light-ticks-and-box")
    }

    /** R7 screenshots (synthetic text, dark default skin): the unconfirmed bubble with its menu open. fixrev-send-129: its words only, no recovery action. */
    @Test fun screenshotOfTheUnconfirmedBubbleMenu() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val receipt = PendingSend.create(scope, Draft("Book the 11:45 instead", 0, 0, emptyList()))
        @Suppress("UNCHECKED_CAST")
        val pending = BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as MutableMap<String, PendingSend>
        runBlocking { app.cache.write(scope, "pending", receipt.encode(), protected = true) }
        try {
            val now = System.currentTimeMillis()
            val rows = listOf(
                Message("1", "user", "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
                Message("2", "assistant", "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000),
            )
            compose.runOnIdle {
                pending[scope.key] = receipt
                flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(messages = rows, uncertain = receipt.id)
            }
            compose.waitForIdle()
            // The unconfirmed send is drawn as its own held bubble (send-129: the pending copy is the chat's queued copy of its id).
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-bubble:${receipt.id}"))
            compose.onNode(tickIn(receipt.id, "pending"), useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("queued-bubble:${receipt.id}").assertIsDisplayed().performTouchInput { longClick() }
            compose.onNodeWithTag("message-copy:${receipt.id}").assertIsDisplayed()
            compose.onNodeWithTag("message-select:${receipt.id}").assertIsDisplayed()
            listOf("message-retry", "message-delete").forEach { compose.onAllNodesWithTag("$it:${receipt.id}").assertCountEquals(0) }
            listOf("Check if it arrived", "Resend", "Remove this copy").forEach { compose.onAllNodesWithText(it).assertCountEquals(0) }
            captureShot("r7-1-unconfirmed-menu")
        } finally { runBlocking { app.cache.delete(scope, "pending") }; compose.runOnIdle { pending.remove(scope.key) } }
    }

    /** R7 screenshot: the five tick states in the dark Graphite skin, where the old blue was 2.98:1. */
    @Test fun screenshotOfTheTicksInTheDarkGraphiteSkin() = withFixture(skin = "graphite") { vm, _ ->
        val now = System.currentTimeMillis()
        val rows = listOf(
            Message("1", "user", "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
            Message("2", "assistant", "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000),
            Message("3", "user", "Thanks, check the prices for the morning one.", sessionId = "chat-a", recordedAt = now - 60_000),
        )
        val unconfirmed = QueuedMessage("Book the 11:45 instead", state = "unknown", createdAt = now - 30_000, afterRowId = "3")
        val steer = QueuedMessage("Only direct flights, please", state = "accepted", kind = "steer", createdAt = now - 20_000, afterRowId = "3")
        showChat(vm, rows, listOf(unconfirmed, steer))
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${steer.id}"))
        compose.onNode(hasTestTag("send-tick:answered") and hasAnyAncestor(hasTestTag("message-row:1")), useUnmergedTree = true).assertExists()
        compose.onNode(hasTestTag("send-tick:delivered") and hasAnyAncestor(hasTestTag("message-row:3")), useUnmergedTree = true).assertExists()
        compose.onNode(tickIn(unconfirmed.id, "pending"), useUnmergedTree = true).assertExists()
        captureShot("r7-3-ticks-dark-graphite")
    }

    @Test fun retryOnANotSentMessageSendsItExactlyOnce_andItMovesIntoTheChat() = withFixture { vm, fixture ->
        fixture.nativeTurnStatus = "idle"
        val item = QueuedMessage("Synthetic retried message", state = "settled", outcome = "cancelled")
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", Draft(queued = listOf(item)).encode(), true) }
        openWatchedChat(vm)
        compose.onNodeWithTag("queue-not-sent:${item.id}").assertIsDisplayed()
        compose.onAllNodesWithTag("queued-message:${item.id}").assertCountEquals(0)
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        compose.onNodeWithTag("queue-retry:${item.id}").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val sent = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals("Synthetic retried message", sent.string("text"))
        assertNotEquals("a fresh submission, not the one that failed", item.submissionId, sent.string("submission_id"))
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state in setOf("sent", "accepted") }
        compose.onAllNodesWithTag("queue-not-sent:${item.id}").assertCountEquals(0)
        compose.onAllNodesWithTag("queue-box").assertCountEquals(0)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    /** H1b captures (synthetic text): the three Not sent reasons (P2-14) and the live line while Hermes waits for the owner's answer (P2-9). */
    private fun captureNotSentReasonsAndTheWaitingLine(vm: BeaconViewModel, prefix: String, english: Boolean) {
        val now = System.currentTimeMillis()
        val rows = listOf(
            Message("1", "user", "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
            Message("2", "assistant", "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000))
        val offline = QueuedMessage("Running late, start without me", state = "queued", outcome = OFFLINE_OUTCOME, createdAt = now - 30_000)
        val file = QueuedMessage("Synthetic report attached", listOf(json("name" to "Synthetic report.pdf", "mime" to "application/pdf")), state = "queued", outcome = FILE_NOT_SENT_OUTCOME, createdAt = now - 20_000)
        val notTaken = QueuedMessage("Only direct flights, please", state = "settled", outcome = "cancelled", createdAt = now - 10_000)
        val chatGone = QueuedMessage("Book the morning flight", state = "settled", outcome = CHAT_GONE_OUTCOME, createdAt = now - 5_000)
        // At 2x the box holds about two rows on a phone, so Arabic shows the reasons in three shots.
        val shots = if (english) listOf(listOf(offline, file, notTaken), listOf(chatGone)) else listOf(listOf(offline, notTaken), listOf(file), listOf(chatGone))
        shots.forEachIndexed { index, shown ->
            showChat(vm, rows, shown)
            shown.forEach { compose.onNodeWithTag("queue-not-sent:${it.id}", useUnmergedTree = true).assertExists() }
            // queue-design-129 (Root msg_79062e2ac91f): "Not sent" alone when Hermes cancelled it, "Not sent · why" for a file or a deleted chat, "Offline" for one that never left.
            if (english) shown.map { dev.hermes.android.ui.queueRowNote(it).joinToString(" · ") }.forEach { compose.onNodeWithText(it, useUnmergedTree = true).assertExists() }
            captureShot("$prefix-1${'a' + index}-not-sent-reasons")
        }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = emptyList(), streamId = "runtime-chat-a", status = "Working",
            liveTools = listOf(json("tool_call_id" to "q-1", "name" to "clarify", "status" to "running"))) }
        compose.waitForIdle()
        compose.onNodeWithTag("message-activity-status", useUnmergedTree = true).assertIsDisplayed()
        if (english) compose.onNodeWithTag("message-activity-status", useUnmergedTree = true).assertTextEquals("Waiting for your answer")
        captureShot("$prefix-2-waiting-for-the-answer")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", status = "", liveTools = emptyList()) }
    }

    @Test fun screenshotsOfTheNotSentReasonsAndTheWaitingLine() = withFixture(paintBackground = true) { vm, _ ->
        captureNotSentReasonsAndTheWaitingLine(vm, "h1b-dark", english = true)
    }

    @Test fun screenshotsOfTheNotSentReasonsAndTheWaitingLineInArabicAt2x() = withFixture(language = "ar", fontScale = 2f, paintBackground = true) { vm, _ ->
        captureNotSentReasonsAndTheWaitingLine(vm, "h1b-ar-2x", english = false)
    }

    /**
     * H1b P1-3 (UX pass): back in a chat mid-reply, the history that brings the owner's saved steer row must not draw the steer twice. Before, the
     * render drew the row while the phone's copy still waited for its pairing (a separate update), so both showed for a moment.
     */
    @Test fun checkingALegacySteerUsesHistoryWithoutAReceiptOrAnotherWrite() = withFixture { vm, fixture ->
        val item = QueuedMessage("Synthetic guidance", kind = "steer", state = "unknown")
        fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "user", "text" to item.text, "display_kind" to "steer", "row_id" to 901))
        val writes = fixture.requests.count { it.string("method") in setOf("prompt.submit", "session.steer") }
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(item))
            vm.checkQueuedReceipt(item.id)
        }
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull { it.id == item.id }?.rowId == "901" }
        assertEquals(writes, fixture.requests.count { it.string("method") in setOf("prompt.submit", "session.steer") })
        assertTrue(vm.ui.value.error.isBlank())
    }

    @Test fun aSteerWhoseSavedRowArrivesIsNeverDrawnTwice() = withFixture { vm, fixture ->
        val steer = QueuedMessage("Make it rhyme", state = "accepted", kind = "steer", createdAt = System.currentTimeMillis())
        fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "user", "text" to "Make it rhyme", "display_kind" to "steer", "row_id" to 900))
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(steer)) } }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(steer)) }
        val twice = CopyOnWriteArrayList<String>()
        val watch = CoroutineScope(Dispatchers.Main.immediate).launch {
            vm.chat.collect { c -> if (c.messages.any { it.id == "900" } && "queued:${steer.id}" in chatTimelineMessages(c.messages, c.queued).map { it.id }) twice += c.queued.toString() }
        }
        try {
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.messages.any { it.id == "900" } && vm.chat.value.queued.singleOrNull()?.rowId == "900" }
        } finally { watch.cancel() }
        assertTrue("The steer showed beside its saved row: $twice", twice.isEmpty())
    }

    /** H1b P2-9: while Hermes waits for the owner's answer (its clarify step runs, before the card arrives) the live line says so, not Working. */
    @Test fun theLiveLineSaysWaitingForYourAnswerWhileHermesAsks() = withFixture { vm, _ ->
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "runtime-chat-a", status = "Working",
            liveTools = listOf(json("tool_call_id" to "q-1", "name" to "clarify", "status" to "running"))) }
        compose.waitForIdle()
        compose.onNodeWithTag("message-activity-status", useUnmergedTree = true).assertTextEquals("Waiting for your answer")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", status = "", liveTools = emptyList()) }
    }

    /** H1b P1-2: "Open a chat first." is said for a moment (a short snackbar, 4 s), not held for the long one (10 s). */
    @Test fun openAChatFirstIsAShortSnackbar() {
        val snackbar = androidx.compose.material3.SnackbarHostState()
        val cleared = java.util.concurrent.atomic.AtomicBoolean(false)
        compose.mainClock.autoAdvance = false
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            androidx.compose.material3.SnackbarHost(snackbar)
            NativeFeedbackEffect("", "Open a chat first.", false, snackbar, short = "Open a chat first." in SHORT_NOTICES) { cleared.set(true) }
        } } }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Open a chat first.").assertExists()
        compose.mainClock.advanceTimeBy(6_000)
        compose.onAllNodesWithText("Open a chat first.").assertCountEquals(0)
    }

    /**
     * R15: a steer sent hours earlier came back later as a stray "Send now" bubble under a newer message, although Hermes saved it in its own
     * turn. The shape is built here with synthetic words and times: an old steer, its saved steer row before a much later prompt.
     */
    @Test fun anOldSteerWhoseRowIsSavedShowsOnceInItsOwnTurnAndNeverAtTheBottom() = withFixture(paintBackground = true) { vm, fixture ->
        val steerAt = 1_780_000_000_000L
        val newer = 1_780_007_450_000L
        val oldWords = "use the other browser window instead"
        // The chat as Hermes saved it: the steer row sits in the turn it changed, and a later prompt follows that turn.
        // Hermes' history projection already hands a steer row its own words (tui_gateway/session_history._history_to_messages), never the model-facing wrapper.
        fixture.sessions.getValue("chat-a").put("messages", org.json.JSONArray(listOf(
            json("row_id" to 901, "role" to "user", "text" to "Fix the stray section", "timestamp" to (steerAt - 60_000) / 1000.0),
            json("row_id" to 902, "role" to "assistant", "text" to "Looking at the file.", "timestamp" to (steerAt - 30_000) / 1000.0),
            json("row_id" to 903, "role" to "user", "display_kind" to "steer", "text" to oldWords, "timestamp" to steerAt / 1000.0),
            json("row_id" to 904, "role" to "assistant", "text" to "Got it, a different tool.", "timestamp" to (steerAt + 1_000) / 1000.0),
            json("row_id" to 905, "role" to "user", "text" to "continue", "timestamp" to newer / 1000.0),
            json("row_id" to 906, "role" to "assistant", "text" to "Continuing.", "timestamp" to (newer + 1_000) / 1000.0),
        )))
        // The phone still holds its own accepted copy of that older steer: no row, not sent.
        val stale = QueuedMessage(oldWords, id = "stale-steer", createdAt = steerAt, state = "accepted", kind = "steer")
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", dev.hermes.android.core.Draft(queued = listOf(stale)).encode(), true) }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.messages.any { it.id == "903" } && vm.chat.value.queued.none { it.id == "stale-steer" && it.rowId.isBlank() } }
        compose.waitForIdle()
        // The saved row is in the chat, in its own turn, and the phone's copy is retired by it.
        compose.onNodeWithTag("message-row:903", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("message-row:905", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("queued-message:stale-steer", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("queue-box", useUnmergedTree = true).assertCountEquals(0)
        val shown = chatTimelineMessages(vm.chat.value.messages, vm.chat.value.queued)
        assertEquals("each saved row is drawn once", 1, shown.count { it.id == "903" })
        assertEquals("and in its own turn, before the later prompt", listOf("901", "902", "903", "904", "905", "906"), shown.map { it.id })
        captureShot("r15-old-steer-paired")
    }
}
