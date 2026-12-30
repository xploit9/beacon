package dev.hermes.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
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
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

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

    private fun tell(what: String, millis: List<Double>) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
        val sorted = millis.sorted()
        putString("measured", "$what: median %.1f ms, worst %.1f ms, all %s".format(Locale.ROOT, (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2, sorted.last(), millis.map { it.roundToInt() }))
    })
    private inline fun millis(block: () -> Unit): Double { val from = System.nanoTime(); block(); return (System.nanoTime() - from) / 1_000_000.0 }

    /** Figures only, no limit. A message leaves once its own small save is done, and that save waits for the lock the saved screens are written under. */
    @Test(timeout = 180_000) fun howLongASendsSaveWaitsBehindTheSavedScreens() = withPhone("save") { _, fixture ->
        val chat = fixture.scope.session(b)
        suspend fun saveSend() = millis { app.cache.edit { write(chat, "pending", "x".repeat(400), true) } }
        try {
            runBlocking {
                repeat(5) { saveSend() }
                tell("a send's save alone", List(20) { saveSend() })
                for (kilobytes in listOf(256, 1024, 4096)) {
                    // The row's limit is 4 MB.
                    val screens = json("rows" to "The quick brown fox. ".repeat(kilobytes * 1024 / 21)).toString()
                    val whole = ArrayList<Double>()
                    val behind = List(20) {
                        val save = launch(Dispatchers.IO) { whole += millis { app.cache.write(fixture.scope, "screens", screens) } }
                        delay(2)
                        saveSend().also { save.join() }
                    }
                    tell("saved screens of $kilobytes KB", whole)
                    tell("a send's save behind them", behind)
                }
            }
        } finally { runBlocking { app.cache.delete(chat, "pending"); app.cache.delete(fixture.scope, "screens") } }
    }

    @Test(timeout = 300_000) fun howLongAChatOf500RowsTakesToOpen() = withPhone("rows") { vm, fixture ->
        val last = "Row 500 of the long chat."
        // The start of a phone without a link raises setup over the chat.
        compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
        fixture.sessions.getValue(b).put("messages", JSONArray().apply {
            for (n in 1..500) put(json("role" to if (n % 2 == 1) "user" else "assistant", "text" to "Row $n of the long chat. " + "Synthetic words of a usual length. ".repeat(if (n % 2 == 1) 2 else 12), "row_id" to 10_000 + n))
        })
        val drawn = ArrayList<Double>(); val ready = ArrayList<Double>()
        repeat(21) {
            var from = 0L
            compose.runOnIdle { from = System.nanoTime(); vm.selectSession(b) }
            compose.waitUntil(30_000) { vm.chat.value.sessionId == b && compose.onAllNodes(hasText(last, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            drawn += (System.nanoTime() - from) / 1_000_000.0
            compose.waitUntil(30_000) { vm.chat.value.run { sessionId == b && projectionReady } }
            ready += (System.nanoTime() - from) / 1_000_000.0
            open(vm, a, aText)
        }
        tell("first open, nothing saved: on screen", drawn.take(1)); tell("first open: settled with Hermes", ready.take(1))
        tell("opened again: on screen", drawn.drop(1)); tell("opened again: settled with Hermes", ready.drop(1))
    }
}
