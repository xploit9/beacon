package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
import dev.hermes.android.core.string
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** perf-h: the open's network read leaves at the tap, beside the saved reads, and the transcript is decrypted once. */
class PerfHChatOpenDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val a = "chat-a"
    private val b = "chat-b"
    private val aText = "Compare the two plans."

    private fun withPhone(case: String, check: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        val fixture = NativeExperienceFixture("synthetic-perfh-$case")
        val scope = fixture.scope
        val previous = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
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
                @Suppress("UNCHECKED_CAST")
                val ui = type.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<AppState>
                ui.value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile,
                    authenticated = true, connected = true, restoringSession = false, setupWizard = false, setupComplete = true)
            }
            compose.setContent { BeaconTheme { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } }
            open(vm, a, aText)
            check(vm, fixture)
        } finally {
            fixture.releaseMessages.countDown()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.auth.remove(scope.origin); app.preferences.updateData { previous } }
        }
    }

    private fun open(vm: BeaconViewModel, id: String, text: String) {
        compose.runOnIdle { vm.selectSession(id) }
        compose.waitUntil(15_000) {
            vm.chat.value.let { it.sessionId == id && it.projectionReady && it.messages.any { row -> text in row.text } }
        }
    }

    @Test(timeout = 120_000) fun theChatsReadLeavesAtTheTap() = withPhone("start") { vm, fixture ->
        val localReadStarted = CompletableDeferred<Unit>()
        val releaseLocalRead = CompletableDeferred<Unit>()
        vm.restoreReadGateForTest = { chat: Scope ->
            if (chat.session == b) {
                localReadStarted.complete(Unit)
                releaseLocalRead.await()
            }
        }
        try {
            compose.runOnIdle { vm.selectSession(b) }
            compose.waitUntil(10_000) { localReadStarted.isCompleted }
            // While the saved read is held, the chat's own Hermes read is already on its way.
            compose.waitUntil(5_000) {
                fixture.requests.any { it.string("path") == "/api/sessions/$b" && it.string("method") == "GET" }
            }
        } finally {
            releaseLocalRead.complete(Unit)
            vm.restoreReadGateForTest = null
        }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == b && vm.chat.value.projectionReady }
    }

    @Test(timeout = 120_000) fun theSavedTranscriptIsDecryptedOnce() = withPhone("decrypt") { vm, fixture ->
        val scope = fixture.scope.session(b)
        runBlocking {
            app.cache.write(scope, "session", json("session_id" to b, "profile" to scope.profile, "title" to "Reading list",
                "messages" to JSONArray().put(json("role" to "user", "text" to "Cached question", "row_id" to 31))).toString())
        }
        val reads = AtomicInteger()
        val warmPainted = AtomicBoolean()
        val localReadStarted = CompletableDeferred<Unit>()
        val releaseLocalRead = CompletableDeferred<Unit>()
        app.cache.readKindsForTest = { chat, kinds -> if (chat == scope && "session" in kinds) reads.incrementAndGet() }
        vm.restoreReadGateForTest = { chat: Scope ->
            if (chat == scope) {
                warmPainted.set(vm.chat.value.messages.any { "Cached question" in it.text })
                localReadStarted.complete(Unit)
                releaseLocalRead.await()
            }
        }
        try {
            compose.runOnIdle { vm.selectSession(b) }
            compose.waitUntil(10_000) { localReadStarted.isCompleted }
            releaseLocalRead.complete(Unit)
            compose.waitUntil(15_000) { vm.chat.value.sessionId == b && vm.chat.value.projectionReady }
        } finally {
            releaseLocalRead.complete(Unit)
            vm.restoreReadGateForTest = null
            app.cache.readKindsForTest = null
        }
        assertTrue("The warm switch painted the saved transcript before the stored read", warmPainted.get())
        assertEquals("The saved transcript is decrypted once per open", 1, reads.get())
    }
}
