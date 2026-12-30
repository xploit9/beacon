package dev.hermes.android.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.preferences
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Row 322, as real frames rather than a test clock: the resting Bot Mode header, the empty Projects page and the missing-plugin
 * picture read no frame clock, and the header's core turns only while a bot is replying. The positive control is the same header
 * with work on: if the meter could not see the core, that window would read zero too.
 */
class AliveKitWorkFramesTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    private fun windowFrames(activity: ComponentActivity, seen: AtomicInteger) {
        activity.window.addOnFrameMetricsAvailableListener({ _, _, _ -> seen.incrementAndGet() }, Handler(Looper.getMainLooper()))
    }

    /** Lets the first composition and its reads land, then counts frames the window draws over one quiet [windowMs]. */
    private fun quietFrames(seen: AtomicInteger, windowMs: Long = 1_500L): Int {
        Thread.sleep(700)
        val quietBy = SystemClock.elapsedRealtime() + 5_000L
        do { seen.set(0); Thread.sleep(250) } while (seen.get() > 0 && SystemClock.elapsedRealtime() < quietBy)
        seen.set(0)
        Thread.sleep(windowMs)
        return seen.get()
    }

    private fun measure(content: @Composable () -> Unit): Int {
        val seen = AtomicInteger()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { content() } } } }
                windowFrames(activity, seen)
            }
            val frames = quietFrames(seen)
            scenario.onActivity { it.setContent { } }
            Thread.sleep(200)
            return frames
        }
    }

    /** A one-shot moment must still draw after its first frame and read no clock once its 1.4 s has ended. */
    private fun oneShotFrames(before: (ComponentActivity) -> Unit = {}, content: @Composable () -> Unit): Pair<Int, Int> {
        val seen = AtomicInteger()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                before(activity)
                activity.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { content() } } } }
                windowFrames(activity, seen)
            }
            // Anchor the active window to the first drawn frame, so a slow first composition can never look finished.
            val firstBy = SystemClock.elapsedRealtime() + 5_000L
            while (seen.get() == 0 && SystemClock.elapsedRealtime() < firstBy) Thread.sleep(20)
            assertTrue("the screen drew its first frame", seen.get() > 0)
            seen.set(0)
            Thread.sleep(800)
            val active = seen.get()
            Thread.sleep(1_000)
            val settled = quietFrames(seen, 1_500L)
            scenario.onActivity { it.setContent { } }
            Thread.sleep(200)
            return active to settled
        }
    }

    /** 322: the idle Bot Mode header draws the still mark and reads no frame clock. */
    @Test
    fun theIdleBotModeHeaderDrawsNoFrames() {
        val frames = measure { BotModeHeader(working = false) }
        assertEquals("the idle Bot Mode header reads no frame clock", 0, frames)
    }

    /** 322: the core turns while a bot replies and stops when the reply ends - the same header, both ways. */
    @Test
    fun theHeaderCoreTurnsOnlyWhileWorking() {
        val working = MutableStateFlow(false)
        val seen = AtomicInteger()
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
                    val replying by working.collectAsState()
                    BotModeHeader(working = replying)
                } } } }
                windowFrames(activity, seen)
            }
            assertEquals("the header starts still", 0, quietFrames(seen))
            working.value = true
            val startedBy = SystemClock.elapsedRealtime() + 5_000L
            while (seen.get() == 0 && SystemClock.elapsedRealtime() < startedBy) Thread.sleep(20)
            assertTrue("the core answers the reply", seen.get() > 0)
            Thread.sleep(200)
            seen.set(0)
            Thread.sleep(1_000)
            assertTrue("the core keeps turning while the bot replies", seen.get() > 0)
            working.value = false
            // The state change itself may draw one settle frame; wait it out, then the core must hold still.
            val quietBy = SystemClock.elapsedRealtime() + 5_000L
            do { seen.set(0); Thread.sleep(250) } while (seen.get() > 0 && SystemClock.elapsedRealtime() < quietBy)
            seen.set(0)
            Thread.sleep(1_500)
            assertEquals("the core stops when the reply ends", 0, seen.get())
            scenario.onActivity { it.setContent { } }
            Thread.sleep(200)
        }
    }

    /** 322: the empty Projects page draws its still mark and reads no frame clock. */
    @Test
    fun theEmptyProjectsPageReadsNoFrameClock() {
        val saved = runBlocking { app.preferences.data.first() }
        val seen = AtomicInteger()
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                lateinit var vm: BeaconViewModel
                scenario.onActivity { activity ->
                    vm = ViewModelProvider(activity, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                }
                // Let the clientless start settle first, as withClientlessVm does, so no saved account connects.
                val readyBy = SystemClock.elapsedRealtime() + 10_000L
                while ((vm.ui.value.origin.isNotBlank() || vm.ui.value.restoringSession) && SystemClock.elapsedRealtime() < readyBy) Thread.sleep(20)
                scenario.onActivity { activity ->
                    vm.openSyntheticChat("chat-1", scoped = true)
                    vm.storeData("native-projects", json("projects" to JSONArray()))
                    vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, tab = "Projects", showSessions = false)
                    activity.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { NativeProjectsScreen(vm) } } } }
                    windowFrames(activity, seen)
                }
                val record = vm.data.value["native-projects"]
                assertTrue("the empty page keeps its empty record", record?.has("_error") == false && record?.rows("projects")?.isEmpty() == true)
                val frames = quietFrames(seen, 2_000L)
                scenario.onActivity { it.setContent { } }
                Thread.sleep(200)
                assertEquals("the empty Projects page reads no frame clock", 0, frames)
            }
        } finally {
            runBlocking { app.preferences.updateData { saved } }
        }
    }

    /** 322: the missing-plugin picture draws its still mark and reads no frame clock. */
    @Test
    fun theMissingPluginPictureDrawsNoFrames() {
        val frames = measure { MissingBeaconPluginState() }
        assertEquals("the missing-plugin picture reads no frame clock", 0, frames)
    }

    /** 329: a waiting event card's amber outline breathes during its 1.4 s window and reads no frame clock after it settles. */
    @Test
    fun theWaitingOutlineStopsAfterItsTwoBreaths() {
        val (active, settled) = oneShotFrames {
            BeaconEventCard(BeaconEvent(id = "wait-1", kind = BeaconEventKind.Waiting, detail = "Memory tidy-up", state = BeaconEventState.NeedsYou))
        }
        assertTrue("the needs-you outline is still breathing in its 1.4 s window", active > 0)
        assertEquals("the held hairline reads no frame clock", 0, settled)
    }

    /** 329: the Settings Attention glyph pulses in its 1.4 s window and then stops, settling to its state glyph. */
    @Test
    fun theSettingsAttentionHeroStopsAfterItsPulse() {
        val (active, settled) = oneShotFrames { SettingsStatusHero(SettingsStatus.Attention, "Update available", testTag = "hero-attention") }
        assertTrue("the Settings Attention glyph is still pulsing in its 1.4 s window", active > 0)
        assertEquals("the settled state glyph reads no frame clock", 0, settled)
    }

    /** 329 follow-up: the approval card's amber outline breathes during its 1.4 s window and reads no frame clock after it settles. */
    @Test
    fun theApprovalCardOutlineStopsAfterItsTwoBreaths() {
        val approval = json(
            "approval_id" to "wire-approval-1",
            "description" to "Run a command",
            "choices" to JSONArray(listOf("once", "deny")),
        )
        lateinit var vm: BeaconViewModel
        val (active, settled) = oneShotFrames(before = { activity ->
            vm = ViewModelProvider(activity, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
        }) {
            ApprovalPromptCard(vm, approval, promptScope = null, motionEnabled = true)
        }
        assertTrue("the approval card outline is still breathing in its 1.4 s window", active > 0)
        assertEquals("the approval card reads no frame clock once its outline settles", 0, settled)
    }
}
