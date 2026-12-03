package dev.hermes.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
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
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * fixrev-send-129 (REVIEW-5LANES-129 MUST 1): a photo send whose app process dies while the photo is being staged. Two processes, run in order by the
 * lane's runner with a force-stop between them (opt-in: beaconStagingKill=1): the first sends with the staging answer held and ends there; the second
 * starts from what the phone saved. The send never reached Hermes, so it must come back to the box as Not sent with its words and photo (never as an
 * unconfirmed send that holds the chat), and then go once, under its own submission id. Synthetic fixture only.
 */
class SendStagingKillDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)
    private val marker get() = File(app.filesDir, "fixrev-send-staging.json")
    private val words = "Synthetic photo cut while staging"

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun record(line: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("fixrev_send", line) })

    private fun entries(fixture: NativeExperienceFixture) = listOf("chat-a", "chat-b").map(fixture.scope::session)
        .flatMap { scope -> listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a").map { scope to it } } +
        (fixture.scope to OFFLINE_OUTBOX_KIND)

    private fun model(store: ViewModelStore, fixture: NativeExperienceFixture): BeaconViewModel {
        lateinit var vm: BeaconViewModel
        compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
        compose.runOnIdle {
            field(vm, "originGeneration", 100)
            field(vm, "client", fixture.client)
            flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                authenticated = true, connected = true, restoringSession = false)
        }
        rendered.value = vm
        compose.setContent { NativeLocalization("en") { BeaconTheme { rendered.value?.let { ChatScreen(it) } } } }
        return vm
    }

    @Test fun phase1_aPhotoSendIsCutWhileItsPhotoIsStaged() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("beaconStagingKill") == "1")
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = true; holdStagingAcknowledgement = true }
        val scope = fixture.scope.session("chat-a")
        val origin = runBlocking { app.preferences.data.first()[stringPreferencesKey("origin")].orEmpty() }
        runBlocking {
            app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
            app.auth.persist(fixture.client.auth)
            entries(fixture).forEach { (saved, kind) -> app.cache.delete(saved, kind) }
        }
        val vm = model(ViewModelStore(), fixture)
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.preferences.value.busySendLoaded }
        val photo = json("id" to java.util.UUID.randomUUID().toString(), "name" to "synthetic.png", "mime" to "image/png", "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.runOnIdle { flow<List<JSONObject>>(vm, "_attachments").value = listOf(photo) }
        compose.onNodeWithTag("message-send").performClick()
        // Staging reached and held, the composer let go of the words, and the send's record is saved: the moment the app dies.
        compose.waitUntil(15_000) {
            val saved = runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it) }
            val draft = runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)
            fixture.requests.any { it.string("method") == "image.attach_bytes" } && saved?.draft?.text == words && draft != null && draft.text.isEmpty() && draft.attachments.isEmpty()
        }
        val saved = PendingSend.decode(scope, requireNotNull(runBlocking { app.cache.read(scope, "pending") }))
        assertEquals(listOf(photo.string("id")), saved.draft.attachments.map { it.string("id") })
        assertTrue("nothing was written", fixture.requests.none { it.string("method") == "prompt.submit" })
        marker.writeText(json("pid" to android.os.Process.myPid(), "id" to saved.id, "submission" to saved.submissionId, "photo" to photo.string("id"), "origin" to origin).toString())
        record("staging_kill_ready state=${saved.state} staged=${saved.staged.isNotBlank()} composer_empty=true")
        // The process ends here with the staging answer still held (the runner force-stops it before the second process).
    }

    @Test fun phase2_theCutSendComesBackToTheBoxAndGoesOnce() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("beaconStagingKill") == "1")
        val cut = JSONObject(marker.readText())
        check(cut.getInt("pid") != android.os.Process.myPid()) { "The first process is still running" }
        // A new fixture clears these chats' saved records (a clean case); this case starts from what the first process saved, so keep them across it.
        val chat = Scope("https://ui-fixture.invalid", "synthetic-owner", "default", nativeProvider = "fixture").session("chat-a")
        val left = runBlocking { app.cache.readMany(chat, listOf("pending", "draft", "session")) }
        check(left.containsKey("pending") && left.containsKey("draft")) { "The first process saved no send record: ${left.keys}" }
        // Hermes holds no admission for a prompt it never got: its receipt lookup answers not_found.
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = true; receiptsOnlyForAdmissions = true }
        val scope = fixture.scope.session("chat-a")
        check(scope == chat)
        runBlocking { left.forEach { (kind, value) -> app.cache.write(scope, kind, value, protected = true) } }
        record("staging_kill_saved state=${PendingSend.decode(scope, left.getValue("pending")).state}")
        val store = ViewModelStore()
        val seen = CopyOnWriteArrayList<ChatState>()
        try {
            runBlocking { app.auth.persist(fixture.client.auth) }
            val vm = model(store, fixture)
            val recorder = CoroutineScope(Dispatchers.Default).launch { vm.chat.collect { seen += it } }
            compose.runOnIdle { vm.selectSession("chat-a") }
            val submitted = runCatching { compose.waitUntil(30_000) { fixture.requests.any { it.string("method") == "prompt.submit" } } }.isSuccess
            compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == cut.getString("id") && it.state in setOf("queued", "sending") } || !submitted }
            recorder.cancel()
            // Unconfirmed is the copy held with no send on its way ("Sending" is the same field while the box sends it again).
            val uncertain = seen.any { it.uncertain == cut.getString("id") && it.status != "Sending" }
            record("staging_kill_restart submitted=$submitted unconfirmed_seen=$uncertain sending_seen=${seen.any { it.uncertain == cut.getString("id") }} submits=${fixture.requests.count { it.string("method") == "prompt.submit" }}")
            assertTrue("the cut send never holds the chat as unconfirmed", !uncertain)
            val inBox = seen.flatMap { it.queued }.firstOrNull { it.id == cut.getString("id") && it.state == "queued" }
            assertTrue("it came back to the box as Not sent", inBox != null && queueBoxSaysNotSent(inBox))
            assertEquals(words, inBox!!.text)
            assertEquals("with its photo", listOf(cut.getString("photo")), inBox.attachments.map { it.string("id") })
            assertTrue("then it went by itself", submitted)
            val submits = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
            assertEquals("once", 1, submits.size)
            assertEquals(words, submits.single().string("text"))
            assertEquals("under its own submission id", cut.getString("submission"), submits.single().string("submission_id"))
            assertEquals("with its photo staged again", 1, submits.single().optJSONArray("attachments")?.length())
            assertEquals(null, runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it).state }?.takeIf { it == "preparing" })
        } finally {
            compose.runOnUiThread { rendered.value?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                entries(fixture).forEach { (saved, kind) -> app.cache.delete(saved, kind) }
                app.auth.remove(fixture.scope.origin)
                app.preferences.edit { it[stringPreferencesKey("origin")] = cut.optString("origin") }
            }
            marker.delete()
        }
    }
}
