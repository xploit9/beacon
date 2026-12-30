package dev.hermes.android.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.preferences
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Row 475 phase 2 recordings over synthetic fixtures: History, model picker, search, and the chat sheets. */
@RunWith(AndroidJUnit4::class)
class ChatSceneRecordingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val args get() = InstrumentationRegistry.getArguments()
    private val label get() = args.getString("chatSceneLabel") ?: "phone-full"

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    /** Real time: the compose clock advances by the wall-clock time that passed, so the recording plays at phone speed. */
    private fun play(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000
        var last = System.nanoTime()
        while (System.nanoTime() < end) {
            Thread.sleep(16)
            val now = System.nanoTime()
            compose.mainClock.advanceTimeBy(((now - last) / 1_000_000).coerceAtLeast(1))
            last = now
        }
    }

    private fun report(kind: String, value: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("motion475", "$kind $value") })
    }

    private fun recording(name: String, block: () -> Unit) {
        val path = "/data/local/tmp/motion-475-chat-$label-$name.mp4"
        shell("rm -f $path")
        val recorder = Thread { runCatching { shell("screenrecord --bit-rate 4000000 --time-limit 30 $path") } }.apply {
            isDaemon = true
            start()
        }
        Thread.sleep(800)
        try {
            block()
        } finally {
            Thread.sleep(300)
            shell("pkill -2 screenrecord")
            recorder.join(5_000)
            val bytes = shell("stat -c %s $path").toLongOrNull() ?: 0L
            assertTrue("screenrecord saved $path ($bytes bytes)", bytes > 0)
            report("video=$path", name)
        }
    }

    private fun resetGfx() {
        shell("dumpsys gfxinfo ${app.packageName} reset")
    }

    private fun readGfx(name: String) {
        // executeShellCommand does not interpret shell redirection, so save the dump from the test's own files dir.
        val raw = shell("dumpsys gfxinfo ${app.packageName}")
        val file = File(app.getExternalFilesDir(null) ?: app.filesDir, "motion-475-chat-gfx-$label-$name.txt")
        file.writeText(raw)
        val total = Regex("""Total frames rendered:\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
            ?: error("$name: gfxinfo has no total frames: ${raw.take(400)}")
        val jank = Regex("""Janky frames:\s*(\d+)\s*\(([\d.]+)%\)""").find(raw)
            ?: error("$name: gfxinfo has no janky summary: ${raw.take(400)}")
        val janky = jank.groupValues[1].toInt()
        val percent = if (total > 0) janky * 100.0 / total else jank.groupValues[2].toDouble()
        report("gfx=$name", "total=$total janky=$janky percent=${String.format(java.util.Locale.US, "%.2f", percent)}")
        report("gfxfile=${file.absolutePath}", name)
        assertTrue("$name: no frames measured", total > 0)
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)

    /** Pumps the frame clock while a scene settles: with autoAdvance off Compose redraws only when play() advances it. */
    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            assertTrue("scene did not settle within 20s", System.nanoTime() < deadline)
            play(16)
        }
    }

    /**
     * Compose's performClick injects touch at node coordinates; while the paused clock and the real-time IME resize disagree
     * those coordinates go stale and the tap lands on another control. The semantics click invokes the same onClick action.
     */
    private fun clickTag(tag: String) {
        until { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun clickDescription(label: String) {
        until { compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(label).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun clickText(text: String) {
        until { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun threadJob(id: String, name: String) = json(
        "id" to id, "name" to name, "prompt" to "Summarize synthetic sample notes. No external action.",
        "schedule" to json("kind" to "cron", "expression" to "0 10 * * *", "display" to "Every day at 10:00"),
        "schedule_display" to "0 10 * * *", "deliver" to "phone:chat-a", "paused" to false, "enabled" to true,
        "last_status" to "success", "next_run_at" to "2026-12-22T10:00:00+04:00", "scheduler_heartbeat_age_s" to 8,
    )

    private fun withHost(showSessions: Boolean, thread: Boolean = false, background: Boolean = false, block: (BeaconViewModel) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture()
        fixture.backgroundReadFixture = true
        if (thread) {
            fixture.jobs["scene-thread-a"] = threadJob("scene-thread-a", "Morning digest")
            fixture.jobs["scene-thread-b"] = threadJob("scene-thread-b", "Evening recap")
        }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        var constructed: BeaconViewModel? = null
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" }; app.auth.persist(fixture.client.auth) }
            compose.runOnUiThread {
                constructed = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            val vm = constructed!!
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true,
                    loading = false, restoringSession = false, setupComplete = true, initialChatReady = true, tab = "Chat",
                    showSessions = showSessions, bootstrap = json("voice" to json("available" to false)),
                    sessions = fixture.sessions.keys.sorted().map(fixture::snapshot),
                )
                val snapshot = fixture.snapshot("chat-a").apply {
                    remove("runtime_session_id")
                    put("model_provider", string("provider"))
                    if (thread) put("source", "android_thread")
                }
                val activity = if (background) BackgroundActivitySnapshot(scope.key, System.currentTimeMillis(), BackgroundActivitySummary(
                    agents = 1, available = true, items = listOf(
                        BackgroundActivityItem("agent:scene-record-1", "agent", "Synthetic helper", "Running", steps = 1, lastTool = "web_search"),
                        BackgroundActivityItem("process:scene-record-2", "process", "Synthetic process", "Running"),
                    ),
                )) else null
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") },
                    projectionReady = true, backgroundActivity = activity)
            }
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } }
                    }
                }
            }
            compose.waitForIdle()
            block(vm)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.preferences.updateData { prior }; app.auth.remove(fixture.scope.origin) }
        }
    }

    private fun optedIn() {
        assumeTrue("opt-in: -e motion475 1", args.getString("motion475") == "1")
    }

    @Test fun historyToChatAndBackRecords() = animations(args.getString("chatSceneAnim") ?: "1") {
        optedIn()
        withHost(showSessions = false) { vm ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            recording("history-chat-back") {
                resetGfx()
                compose.runOnUiThread { flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(showSessions = true) }
                play(1_000)
                clickTag("history-row:chat-b")
                until { vm.chat.value.sessionId == "chat-b" }
                play(1_500)
                // On an unfolded window History stays beside the chat, so the selected header is the end of the handoff.
                if (!label.startsWith("unfolded")) {
                    compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
                    until { vm.ui.value.showSessions }
                    play(1_400)
                }
                readGfx("history-chat-back")
            }
        }
    }

    @Test fun modelPickerRecords() = animations(args.getString("chatSceneAnim") ?: "1") {
        optedIn()
        withHost(showSessions = false) { vm ->
            await { compose.onAllNodesWithTag("composer-model-effort").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            recording("model-picker") {
                resetGfx()
                play(500)
                clickTag("composer-model-effort")
                play(700)
                clickTag("composer-choose-model")
                until { vm.catalog.value == "Model & provider" }
                play(1_800)
                clickDescription("Close picker")
                until { vm.catalog.value.isBlank() }
                play(1_600)
                readGfx("model-picker")
            }
        }
    }

    @Test fun searchRecords() = animations(args.getString("chatSceneAnim") ?: "1") {
        optedIn()
        withHost(showSessions = false) { vm ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            recording("search") {
                resetGfx()
                compose.runOnUiThread { flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(showSessions = true) }
                play(900)
                clickTag("history-search-toggle")
                until { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
                play(700)
                compose.onNodeWithTag("history-search").performTextInput("Reading")
                play(1_200)
                clickTag("history-search-close")
                play(700)
                clickTag("history-row:chat-b")
                until { vm.chat.value.sessionId == "chat-b" }
                play(1_500)
                clickDescription("Search in chat")
                play(1_000)
                clickDescription("Close search")
                play(1_200)
                readGfx("search")
            }
        }
    }

    @Test fun sheetsRecord() = animations(args.getString("chatSceneAnim") ?: "1") {
        optedIn()
        withHost(showSessions = false, thread = true, background = true) { vm ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            recording("sheets") {
                resetGfx()
                play(500)
                compose.runOnUiThread { vm.askRunningNow() }
                play(1_600)
                clickTag("chat-activity-close")
                play(900)
                clickTag("chat-header-title")
                play(600)
                clickText("Scheduled posts")
                play(1_600)
                clickDescription("Close")
                play(1_000)
                readGfx("sheets")
            }
        }
    }
}
