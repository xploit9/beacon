package dev.hermes.android

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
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
import dev.hermes.android.core.*
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * attach-chips (owner, 11 Dec, Beacon 1.2.9): one Word file sent with "do the same with this" showed SIX file chips under the bubble while its long turn ran,
 * four with a red "Can't show this preview." drawn over them. Here a synthetic .docx goes through the app's own pick and send to the synthetic Hermes, which
 * keeps it (file.attach) and saves the user row in Hermes' exact shape (the path three times, its "Attached Context" block). The chat is drawn again as a
 * reattach draws it while the turn runs (BeaconViewModel attachStream renders the open chat's own projection) and as a cold start paints the saved chat;
 * it is reopened after the reply. One file sent is one chip with its name and size, every time, and tapping it never shows a red error.
 * Screenshots go to the app's external files folder (attach-chips/). Synthetic names, bytes and paths only.
 */
class AttachChipsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)
    private val name = "Quarterly report (1).docx"
    private val docx = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, field: String) =
        BeaconViewModel::class.java.getDeclaredField(field).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun capture(step: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(350, 3000)
        val directory = requireNotNull(app.getExternalFilesDir("attach-chips"))
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(directory, "$step.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun withFixture(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = true }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val cacheScopes = listOf(scope, fixture.scope.session("chat-b"))
        val cacheKinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a", "live:runtime-chat-b", "live:chat-b",
            "attachments-pending:chat-a", "attachments-pending:runtime-chat-a", "attachments:9501", "attachments:9502", "message-time:user:9501")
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
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            requireNotNull(app.getExternalFilesDir("attach-chips")).listFiles()?.forEach { it.delete() }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "profileSwitchClientFactoryForTest", { auth: dev.hermes.android.data.AuthContext -> fixture.freshClientFor(auth, app.auth) })
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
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

    /** The file's chips the chat shows (in the bubble or under it), counted by the name each one carries. */
    private fun chips() = compose.onAllNodes(hasText(name, substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true)
        .fetchSemanticsNodes().size
    private fun previewErrors() = onScreen("Can't show this preview")
    private fun onScreen(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun shown(text: String) = compose.onAllNodes(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).fetchSemanticsNodes().size
    /** Every count is checked at each step and the case fails once at its end, so a run on the old build still records each step's screen. */
    private val wrong = mutableListOf<String>()
    private fun expect(what: String, expected: Int, actual: Int) { if (actual != expected) wrong += "$what: $actual, expected $expected" }

    /** Hermes takes ten pictures in one message: of twelve picked at once the first ten stay in his order, one line says it, and the message goes out with a file beside them. */
    @Test fun ofTwelvePicturesTheFirstTenStayAndGoOut() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        val png = android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==", android.util.Base64.DEFAULT)
        fun source(name: String) = File(app.cacheDir, "exports/$name").apply { parentFile?.mkdirs(); writeBytes(png) }
        val sources = List(12) { source("synthetic-${it + 1}.png") } + source("synthetic.pdf")
        val said = mutableListOf<String>()
        val listening = CoroutineScope(Dispatchers.Main.immediate).launch { vm.ui.map { it.notice }.distinctUntilChanged().collect { said += it } }
        try {
            // As the photo picker hands them over: all in one go.
            val picks = compose.runOnIdle {
                val request = vm.attachmentPickerRequest()
                sources.map { requireNotNull(vm.uploadPickedAttachment(androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", it), request)) }
            }
            runBlocking { withTimeout(60_000) { picks.forEach { it.join() } } }
            compose.waitForIdle()
            assertEquals("the first ten and the file, in his order", List(10) { "synthetic-${it + 1}.png" } + "synthetic.pdf", vm.attachments.value.map { it.string("name") })
            assertEquals("said once: $said", 1, said.count { it == "Only 10 pictures fit in one message." })
            assertTrue("no row of the others stays: ${vm.attachmentPreparation.value}", vm.attachmentPreparation.value.isEmpty())
            capture("ten-pictures")
            // A photo the camera brings after the box filled up exists nowhere else: it stays too, until he takes one away.
            val photo = source("synthetic-camera.png")
            val taken = compose.runOnIdle { requireNotNull(vm.uploadPickedAttachment(androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", photo), vm.attachmentPickerRequest(), fromCamera = true)) }
            runBlocking { withTimeout(60_000) { taken.join() } }
            compose.waitForIdle()
            photo.delete()
            val kept = vm.attachments.value.lastOrNull { it.string("name") == "synthetic-camera.png" }
            assertNotNull("the camera's photo stays: ${vm.attachments.value.map { it.string("name") }}", kept)
            compose.runOnIdle { vm.removeAttachment(vm.attachments.value.indexOfFirst { it.string("id") == kept!!.string("id") }) }
            compose.waitUntil(15_000) { vm.attachments.value.none { it.string("id") == kept!!.string("id") } }
            compose.onNodeWithTag("message-input").performTextInput("Look at these")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(60_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
            assertEquals("ten went as pictures", 10, fixture.requests.count { it.string("method") == "image.attach_bytes" })
        } finally {
            listening.cancel()
            ChatAttachmentStore.deleteAll(vm.attachments.value)
            sources.forEach { it.delete() }
        }
    }

    /** With ten pictures in the box the camera stays closed and the line says why: the photo would be taken and then lost. */
    @Test fun theCameraStaysClosedWhileTenPicturesStand() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        val opened = java.util.concurrent.CopyOnWriteArrayList<String>()
        // Neither the camera nor Android's question for it really opens.
        val monitor = object : android.app.Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: android.content.Intent): android.app.Instrumentation.ActivityResult {
                opened += intent.action.orEmpty()
                return android.app.Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null)
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun tapCamera(pictures: Int) {
            compose.runOnIdle {
                flow<List<JSONObject>>(vm, "_attachments").value = List(pictures) { json("id" to "photo-$it", "name" to "photo-$it.png", "mime" to "image/png",
                    "staged_base64" to "c2FtcGxl", "scope_key" to fixture.scope.session("chat-a").key) }
            }
            compose.onNodeWithTag("composer-attach").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("attach-camera").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("attach-camera").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("attach-camera").fetchSemanticsNodes().isEmpty() }
            compose.waitForIdle()
        }
        instrumentation.addMonitor(monitor)
        try {
            tapCamera(10)
            assertEquals("nothing opens over a full box", emptyList<String>(), opened.toList())
            assertEquals("Only 10 pictures fit in one message.", vm.ui.value.notice)
            tapCamera(9)
            compose.waitUntil(15_000) { opened.isNotEmpty() }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun oneSentDocxIsOneChipWhileItsTurnRunsAfterTheReplyAndAfterReopening() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        compose.runOnIdle { field(vm, "streamWatchMs", 150L); vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        // The chat's own opening finishes first: a file picked while it still runs is refused as "The chat changed" (as NativeExperienceUiTest waits).
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        // The owner's file: a Word document picked from the phone (synthetic bytes behind a ZIP header).
        val source = File(app.cacheDir, "exports/$name").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(0x50, 0x4b, 3, 4) + ByteArray(70_447) { 1 }) }
        var picked: List<JSONObject> = emptyList()
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", source)
            val pick = compose.runOnIdle { vm.upload(uri) }
            runBlocking { withTimeout(30_000) { pick.join() } }
            runCatching { compose.waitUntil(15_000) { vm.attachments.value.singleOrNull()?.let { it.string("name") == name && it.string("state") == "ready" } == true } }
                .onFailure { throw AssertionError("not picked: attachments=${vm.attachments.value} preparing=${vm.attachmentPreparation.value} notice='${vm.ui.value.notice}'", it) }
            picked = vm.attachments.value
            // Hermes takes the send ("queued", as behind a turn that is just ending), then starts its turn: the test decides when (AdmittedRowUiTest.sendHeld).
            fixture.nativeTurnStatus = "working"
            fixture.queueNextCanonicalSubmission.set(true)
            compose.onNodeWithTag("message-input").performTextInput("do the same with this")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(30_000) { vm.chat.value.queued.singleOrNull()?.let { it.state == "accepted" && it.admissionId.isNotBlank() } == true }
            compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
            assertEquals("Hermes kept the file once", listOf(name), fixture.attachedFiles.toList())
            val sent = vm.chat.value.queued.single()
            fixture.startCanonicalTurn(sent.admissionId, live = true)
            Thread.sleep(600)
            // Hermes saves the row as agent/context_references.py writes it, with this phone's submission id (gateway/response_filters).
            val path = "${fixture.fileAttachFolder}\\$name"
            val stored = "do the same with this\n@file:`$path`\n\n--- Attached Context ---\n\n" +
                "📎 @file:`$path` ($docx, 68.8 KB) — binary file, not inlined as text. It is available on disk at `$path`. Use your tools to work with it " +
                "(read or convert it, extract its text, or view/render it as needed); do not tell the user the file type is unsupported."
            fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("id" to 9501, "role" to "user", "content" to stored,
                "timestamp" to System.currentTimeMillis() / 1000.0, "display_metadata" to json("submission_id" to sent.submissionId)))
            // The turn runs on (a long background job): its frames read the chat again until the copy is tied to Hermes' row.
            val deadline = System.currentTimeMillis() + 30_000
            while (vm.chat.value.queued.singleOrNull()?.rowId != "9501" && System.currentTimeMillis() < deadline) {
                fixture.emitNativeEvent("thinking.delta", json("text" to "Working through the document"))
                Thread.sleep(500)
            }
            assertEquals("9501", vm.chat.value.queued.single().rowId)
            compose.waitUntil(15_000) { vm.chat.value.messages.any { it.id == "9501" } && compose.onAllNodesWithTag("queued-message:${sent.id}").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-row:9501"))
            compose.waitUntil(15_000) { chips() >= 1 }
            capture("1-turn-running")
            expect("chips while the turn runs", 1, chips())
            // The phone goes to the background and comes back while the turn still runs: each reattach draws the open chat's own projection again,
            // and a cold start paints the saved one.
            // The row's files are counted as each draw publishes them, before any later read of Hermes can replace the rows.
            fun files() = vm.chat.value.messages.single { it.id == "9501" }.attachments.map { it.string("id").take(8).ifBlank { it.string("name") } }
            repeat(3) { pass ->
                runBlocking(Dispatchers.Main) { vm.renderSessionForTest(vm.chat.value.raw, scope) }
                files().let { expect("files on the row after reattach ${pass + 1} $it", 1, it.size) }
            }
            val saved = runBlocking { app.cache.read(scope, "session") } ?: vm.chat.value.raw.toString()
            runBlocking(Dispatchers.Main) { vm.renderSessionForTest(JSONObject(saved).apply { remove("runtime_session_id") }, scope) }
            files().let { expect("files on the row after a cold paint of the saved chat $it", 1, it.size) }
            compose.waitForIdle()
            capture("2-after-reattach")
            expect("chips after the chat is drawn again", 1, chips())
            expect("Hermes' Attached Context block", 0, onScreen("Attached Context"))
            expect("Hermes' note about the file", 0, onScreen("available on disk"))
            // The card names the file, its type and its size; a Word file has no preview here, so a tap shows no red error.
            expect("the file's type and size", 1, shown("DOCX · 70 KB"))
            compose.onAllNodes(hasText(name, substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true)[0].performClick()
            compose.waitForIdle()
            Thread.sleep(1_000)
            capture("3-after-tap")
            expect("red preview errors after a tap", 0, previewErrors())
            // The reply ends as Hermes ends a turn.
            fixture.emitNativeEvent("message.delta", json("text" to "Synthetic summary of the document"))
            fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("id" to 9502, "role" to "assistant", "content" to "Synthetic summary of the document"))
            fixture.setCanonicalAdmission(sent.admissionId, "terminal", "completed")
            runCatching {
                fixture.emitNativeEvent("message.complete", json("text" to "Synthetic summary of the document", "admission_id" to sent.admissionId, "status" to "completed",
                    "persisted_turn" to json("complete" to true, "submission_id" to sent.submissionId, "user_row_id" to 9501, "user_row_ids" to JSONArray(listOf(9501)),
                        "final_assistant_row_id" to 9502, "row_ids" to JSONArray(listOf(9501, 9502)))))
            }
            compose.waitUntil(30_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.id == "9502" } }
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-row:9501"))
            capture("4-after-reply")
            expect("chips after the reply", 1, chips())
            expect("red preview errors after the reply", 0, previewErrors())
            // Reopened: another chat, then this one again.
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.messages.any { it.id == "9501" } }
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-row:9501"))
            compose.waitUntil(15_000) { chips() >= 1 }
            capture("5-after-reopen")
            expect("chips after reopening", 1, chips())
            expect("red preview errors after reopening", 0, previewErrors())
            assertTrue("One sent file is one chip, with no red error:\n" + wrong.joinToString("\n"), wrong.isEmpty())
        } finally {
            ChatAttachmentStore.deleteAll(picked)
            source.delete()
            vm.chat.value.queued.forEach { runBlocking { app.cache.delete(scope, pendingAttachmentsKind(it.submissionId)) } }
        }
    }
}
