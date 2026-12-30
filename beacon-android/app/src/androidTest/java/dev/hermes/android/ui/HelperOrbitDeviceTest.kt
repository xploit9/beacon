package dev.hermes.android.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
import dev.hermes.android.HelpersAtWork
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.preferences
import dev.hermes.android.voice.CallState
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Row 22 on the real screens over the synthetic Hermes: the drawer card, an empty chat and a call, with the helpers its roster names.
 *
 * The activity is started directly: a Compose test rule stops every endless animation, and ActivityScenario waits for a main thread that does not
 * go idle while the dust turns. What TalkBack reads is taken from Android's own accessibility tree.
 */
@RunWith(AndroidJUnit4::class)
class HelperOrbitDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    /** How the recorded screens look: `helperOrbitLook=light` or `=arabic`, otherwise dark and English. */
    private val look get() = InstrumentationRegistry.getArguments().getString("helperOrbitLook", "dark")

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command)
        .use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun report(value: String) = instrumentation.sendStatus(2, Bundle().apply { putString("helperOrbit", value) })

    private fun field(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = field(vm, name).get(vm) as MutableStateFlow<T>

    @Suppress("UNCHECKED_CAST")
    private fun calls() = app.calls.javaClass.getDeclaredField("_state").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>

    /** Runs [block] with the phone's animations at [scale]; "0" is Still. */
    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    private fun activity(block: (ComponentActivity) -> Unit) {
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        try { block(activity) } finally {
            instrumentation.runOnMainSync { activity.finishAndRemoveTask() }
            Thread.sleep(500)
        }
    }

    /** Every description on the screen, as an accessibility service reads them. */
    private fun descriptions(): List<String> {
        // The app reports a changed description only to real services; without this the tree is read from an old copy.
        if (android.os.Build.VERSION.SDK_INT >= 34) instrumentation.uiAutomation.clearCache()
        val found = mutableListOf<String>()
        fun read(node: AccessibilityNodeInfo) {
            node.contentDescription?.toString()?.let(found::add)
            for (index in 0 until node.childCount) node.getChild(index)?.let(::read)
        }
        instrumentation.uiAutomation.rootInActiveWindow?.let(::read)
        return found
    }

    private fun await(what: String, condition: (List<String>) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (!condition(descriptions())) {
            assertTrue("$what: ${descriptions()}", SystemClock.uptimeMillis() < deadline)
            Thread.sleep(100)
        }
    }

    private fun roster(count: Int): JSONArray = JSONArray().put(json("session_id" to "chat-b", "subagents" to count, "background" to 0,
        "tasks" to JSONArray((1..count).map { json("subagent_id" to "helper-$it", "goal" to "Synthetic task $it", "status" to "running", "started_at" to it.toDouble()) })))

    private class Screen(val hermes: NativeExperienceFixture, val ui: MutableStateFlow<AppState>, val call: MutableStateFlow<CallState>) {
        fun drawer(open: Boolean) { ui.value = ui.value.copy(showSessions = open) }
        fun call(on: Boolean) {
            call.value = if (on) CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "helper-orbit", conversationScope = hermes.scope) else CallState()
        }
    }

    private fun screens(block: (Screen) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        val hermes = NativeExperienceFixture()
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(hermes.client.auth)
            }
            activity { activity ->
                lateinit var ui: MutableStateFlow<AppState>
                instrumentation.runOnMainSync {
                    val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                    field(vm, "originGeneration").set(vm, 100)
                    field(vm, "client").set(vm, hermes.client)
                    field(vm, "sourceScope").set(vm, hermes.scope)
                    app.calls.ownerScope = hermes.scope
                    ui = flow(vm, "_ui")
                    ui.value = AppState(origin = hermes.scope.origin, owner = hermes.scope.owner, profile = hermes.scope.profile, chatProfile = hermes.scope.profile, authenticated = true,
                        connected = true, loading = false, restoringSession = false, setupComplete = true, initialChatReady = true, tab = "Chat")
                    flow<ChatState>(vm, "_chat").value = ChatState(projectionReady = true)
                    activity.setContent {
                        CompositionLocalProvider(LocalLayoutDirection provides if (look == "arabic") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                            NativeLocalization(if (look == "arabic") "ar" else "en") {
                                BeaconTheme(dark = look != "light") { NativeWindowLayout(activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } }
                            }
                        }
                    }
                }
                Thread.sleep(1_000)
                block(Screen(hermes, ui, calls()))
            }
        } finally {
            calls().value = CallState()
            instrumentation.runOnMainSync { store.clear(); hermes.client.closeNative(); app.calls.ownerScope = null }
            runBlocking {
                app.preferences.updateData { prior }
                app.auth.remove(hermes.scope.origin)
            }
        }
    }

    @Test fun talkBackSaysTheHelpersOnceWhereverTheBallStands() = screens { screen ->
        fun said(words: List<String>) = words.filter { "at work" in it }
        await("the empty chat shows its ball") { words -> words.any { "voice activity" in it } && said(words).isEmpty() }
        screen.hermes.helperRoster = roster(2)
        await("the empty chat says its helpers and still names the ball") { words -> words.any { "voice activity" in it } && said(words) == listOf("2 helpers at work") }
        screen.call(true)
        await("the call says them and still names the ball") { words -> "End call" in words && words.count { "voice activity" in it } == 1 && said(words) == listOf("2 helpers at work") }
        screen.call(false)
        screen.drawer(true)
        await("the drawer card says them in its own line") { words -> said(words).count { it.endsWith(", 2 helpers at work") } == 1 }
        screen.hermes.helperRoster = roster(1)
        await("one helper is said in the singular") { words -> said(words).any { it.endsWith(", 1 helper at work") } }
        screen.hermes.helperRoster = JSONArray()
        await("nothing is said once they are done") { words -> said(words).isEmpty() }
    }

    /** Frames the window draws in 1.5 s, once what the change itself drew is over. */
    private fun frames(tier: MotionTier, running: Int): Int {
        val seen = AtomicInteger()
        val helpers = HelpersAtWork((1..running).map { "helper-$it" })
        activity { activity ->
            instrumentation.runOnMainSync {
                val content: @Composable () -> Unit = { Box(Modifier.fillMaxSize()) { HelperOrbit(helpers, Modifier.size(280.dp), tier = tier) } }
                activity.setContent { NativeLocalization("en") { BeaconTheme(dark = true, content = content) } }
                activity.window.addOnFrameMetricsAvailableListener({ _, _, _ -> seen.incrementAndGet() }, Handler(Looper.getMainLooper()))
            }
            Thread.sleep(3_000)
            seen.set(0)
            Thread.sleep(1_500)
        }
        return seen.get()
    }

    @Test fun onlyRunningHelpersAskForFrames() = animations("1") {
        val turning = frames(MotionTier.Full, running = 2)
        report("frames in 1.5 s with two helpers: $turning")
        assertTrue("the orbit turns ($turning frames)", turning > 10)
        assertEquals("no helper, no frame", 0, frames(MotionTier.Full, running = 0))
        assertEquals("Still draws the count and no frame after it", 0, frames(MotionTier.Still, running = 8))
    }

    /**
     * The picture evidence, opt-in with `helperOrbit=record`: the drawer, an empty chat and a call with two helpers, then eight, then all done; and the frame
     * times of each place, with and without helpers, as `dumpsys gfxinfo` counts them. device-test.py --unfolded gives the unfolded size.
     */
    private fun record(motion: String, scale: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("helperOrbit") == "record")
        val name = "$motion-${if ("Override size" in shell("wm size")) "unfolded" else "upright"}-$look"
        val words = if (look == "arabic") app.readTranslations("ar") else EmptyUiStrings
        fun line(count: Int) = pluralText(words, "{n} helpers at work", count, Locale.forLanguageTag(if (look == "arabic") "ar" else "en"))
        animations(scale) {
            screens { screen ->
                val path = "/data/local/tmp/helper-orbit-$name.mp4"
                shell("rm -f $path")
                val recorder = Thread { runCatching { shell("screenrecord --bit-rate 6000000 --time-limit 180 $path") } }.apply { isDaemon = true; start() }
                Thread.sleep(800)
                fun measured(place: String) {
                    shell("dumpsys gfxinfo ${app.packageName} reset")
                    Thread.sleep(3_000)
                    val raw = shell("dumpsys gfxinfo ${app.packageName}")
                    fun value(pattern: String) = Regex(pattern).find(raw)?.groupValues?.get(1) ?: "none"
                    report("$name $place frames=${value("""Total frames rendered: (\d+)""")} janky=${value("""Janky frames: (\d+)""")} " +
                        "p50=${value("""50th percentile: (\d+)ms""")} p90=${value("""90th percentile: (\d+)ms""")} p99=${value("""99th percentile: (\d+)ms""")}")
                }
                fun place(place: String) {
                    screen.hermes.helperRoster = JSONArray()
                    await("$place without helpers") { seen -> seen.none { line(2) in it || line(8) in it } }
                    Thread.sleep(1_500)
                    measured("$place, none")
                    for (count in listOf(2, 8)) {
                        screen.hermes.helperRoster = roster(count)
                        await("$place with $count") { seen -> seen.any { line(count) in it } }
                        Thread.sleep(1_000)
                        measured("$place, $count")
                    }
                }
                try {
                    place("empty chat")
                    screen.call(true)
                    await("the call screen") { seen -> translateUi(words, "End call") in seen }
                    place("call")
                    screen.call(false)
                    screen.drawer(true)
                    place("drawer")
                } finally {
                    // Ended by hand, a failed case too: killed, the video could not be read.
                    shell("pkill -2 screenrecord")
                    recorder.join(20_000)
                }
                assertTrue("saved $path", (shell("stat -c %s $path").toLongOrNull() ?: 0L) > 0)
                report("video=$path")
            }
        }
    }

    @Test fun recordsFull() = record("full", "1")
    @Test fun recordsStill() = record("still", "0")
}
