package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * queue-design-129 recording: the steer and queue motion at real speed, under `screenrecord` started from the test (opt-in
 * `-e queueDesignMotion 1`; the clip lands in /sdcard/queue-design-motion.mp4). The states are set as the view model sets them
 * (synthetic words): a steer leaving the box, Hermes taking it, a steer typed straight in, the reply ending and the queue draining.
 * The compose clock is stepped one frame per real 16 ms, so what the recording shows is what a phone shows.
 */
class QueueDesignMotionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    /** Real time: the compose clock advances by the wall-clock time that really passed, so a slow emulator frame skips ahead instead of slowing the motion. */
    private fun play(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000
        var last = System.nanoTime()
        while (System.nanoTime() < end) {
            Thread.sleep(8)
            val now = System.nanoTime()
            compose.mainClock.advanceTimeBy(((now - last) / 1_000_000).coerceAtLeast(16))
            last = now
        }
    }

    private fun chat(vm: BeaconViewModel, change: (ChatState) -> ChatState) = compose.runOnUiThread { flow<ChatState>(vm, "_chat").value = change(vm.chat.value) }

    @Test fun steerAndQueueMotion() {
        assumeTrue("opt-in: -e queueDesignMotion 1", InstrumentationRegistry.getArguments().getString("queueDesignMotion") == "1")
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture()
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val kinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a")
        val priorCache = runBlocking { kinds.associateWith { app.cache.read(scope, it) } }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        var recorder: android.os.ParcelFileDescriptor? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it[stringPreferencesKey("busy_send_action")] = "queue" }
                app.auth.persist(fixture.client.auth)
                kinds.forEach { app.cache.delete(scope, it) }
            }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            val now = System.currentTimeMillis()
            val rows = listOf(
                Message("1", "user", "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
                Message("2", "assistant", "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000),
                Message("3", "user", "Thanks, check the prices for the morning one.", sessionId = "chat-a", recordedAt = now - 60_000),
            )
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Lisbon trip", raw = snapshot, messages = rows, projectionReady = true,
                    streamId = "runtime-chat-a", liveText = "Checking the morning flight on three sites…")
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent { NativeLocalization("en") { dev.hermes.android.BeaconTheme(dark = true) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background)) {
                    rendered.value?.let { ChatScreen(it) }
                }
            } } }
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            recorder = automation.executeShellCommand("screenrecord --time-limit 30 --bit-rate 8000000 /sdcard/queue-design-motion.mp4")
            play(900)
            // Three messages typed while the reply runs drop into the tray one by one, numbered in send order.
            val words = listOf("Also compare hotels near the airport", "Only direct flights, please", "Remind me to pack a charger")
            val queued = words.mapIndexed { index, text -> QueuedMessage(text, createdAt = now + index) }
            for (n in 1..3) {
                compose.runOnUiThread { flow<TextFieldValue>(vm, "_composer").value = TextFieldValue(words[n - 1], androidx.compose.ui.text.TextRange(words[n - 1].length)) }
                play(700)
                compose.runOnUiThread { flow<TextFieldValue>(vm, "_composer").value = TextFieldValue() }
                chat(vm) { it.copy(queued = queued.take(n)) }
                play(700)
            }
            // Drag: the third moves to the front of the line, the others make room (moveQueued's order, as the drop sets it).
            chat(vm) { c -> c.copy(queued = dev.hermes.android.movedQueue(c.queued, queued[2].id, 0) ?: c.queued) }
            play(1_200)
            // Steer on the second row: its line runs while Hermes takes it, then it lifts off the tray and lands in the chat as a steer.
            chat(vm) { c -> c.copy(queued = c.queued.map { if (it.id == queued[1].id) it.copy(state = "sending", kind = "steer", afterRowId = "3") else it }) }
            play(800)
            // Hermes takes it: it flies, the reply quotes it and glows once.
            chat(vm) { c -> c.copy(queued = c.queued.map { if (it.id == queued[1].id) it.copy(state = "accepted", sentAt = System.currentTimeMillis()) else it },
                liveText = "Checking the morning flight on three sites… Looking at direct flights only.") }
            play(2_200)
            // The owner flips the composer to Steer and types one straight in: it flies from the field into the chat.
            compose.runOnUiThread { vm.setBusySendAction("steer"); flow<TextFieldValue>(vm, "_composer").value = TextFieldValue("Under 300 euros", androidx.compose.ui.text.TextRange(15)) }
            play(1_400)
            val typed = QueuedMessage("Under 300 euros", state = "sending", kind = "steer", createdAt = System.currentTimeMillis(), afterRowId = "3")
            compose.runOnUiThread { flow<TextFieldValue>(vm, "_composer").value = TextFieldValue() }
            chat(vm) { c -> c.copy(queued = c.queued + typed) }
            play(1_300)
            chat(vm) { c -> c.copy(queued = c.queued.map { if (it.id == typed.id) it.copy(state = "accepted", sentAt = System.currentTimeMillis()) else it },
                liveText = "Checking the morning flight on three sites… Looking at direct flights only, under 300 euros.") }
            play(2_000)
            // The reply ends; the first waiting message goes by itself, and the next one moves up to 1.
            val reply = Message("4", "assistant", "Two direct morning flights under 300 euros: 07:10 and 09:35.", sessionId = "chat-a", recordedAt = System.currentTimeMillis())
            chat(vm) { c -> c.copy(streamId = "", liveText = "", messages = c.messages + reply) }
            play(1_200)
            chat(vm) { c -> c.copy(queued = c.queued.map { if (it.id == queued[2].id) it.copy(state = "sending", afterRowId = "4") else it }) }
            play(700)
            chat(vm) { c -> c.copy(queued = c.queued.map { if (it.id == queued[2].id) it.copy(state = "accepted", sentAt = System.currentTimeMillis()) else it }) }
            play(1_600)
            // The last one is removed with its x: the tray folds back into the composer and Undo waits a moment where it was.
            compose.onNodeWithTag("queue-remove:${queued[0].id}").performClick()
            play(2_400)
            Thread.sleep(8_000)
        } finally {
            recorder?.close()
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                kinds.forEach { kind -> priorCache[kind]?.let { app.cache.write(scope, kind, it, true) } ?: app.cache.delete(scope, kind) }
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }
}
