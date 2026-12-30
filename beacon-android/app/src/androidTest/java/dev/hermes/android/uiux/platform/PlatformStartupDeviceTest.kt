package dev.hermes.android.uiux.platform

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/**
 * 203 on a device: Android's own fully-drawn moment, reported once while opening a fixture transcript. The screen is the real
 * activity drawing its own view model, signed in to the synthetic fixture (a saved chat, no Hermes,
 * no account), and the chat is opened through the app's own [BeaconViewModel.selectSession], so the rows Android waits for are the
 * rows the app read. What the system recorded is what is checked: `ActivityTaskManager` writes one "Fully drawn" line per process
 * that reported.
 *
 * Run it through device-test.py with `--arg native_ui_probe=1`.
 */
class PlatformStartupDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<BeaconActivity>()
    private val app get() = compose.activity.application as BeaconApplication
    private val args get() = InstrumentationRegistry.getArguments()
    private lateinit var vm: BeaconViewModel
    private lateinit var fixture: NativeExperienceFixture
    private var priorPreferences: androidx.datastore.preferences.core.Preferences? = null

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().readText()
    }

    /** Android's own record of this app reporting fully drawn, one line per report. */
    private fun fullyDrawnLines() = shell("logcat -d -v brief").lineSequence()
        .filter { it.contains("Fully drawn") && it.contains(app.packageName) }.toList()

    @Before fun prepare() {
        check(args.getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
        priorPreferences = runBlocking { app.preferences.data.first() }
    }

    @Test(timeout = 180_000) fun theSavedTranscriptIsWhatAndroidWaitsFor() {
        // The app starts with nothing saved, so no start of its own reported before this case began.
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        compose.waitForIdle()
        shell("logcat -c")
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        compose.waitUntil(30_000) { !vm.ui.value.restoringSession }
        fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}")
        runBlocking { app.auth.persist(fixture.client.auth) }
        try {
            // Connect through the view model's client seam so its own bootstrap and session selection drive the screen.
            compose.runOnIdle {
                vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                vm.connect(fixture.scope.origin)
            }
            compose.waitUntil(60_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.restoringSession }
            compose.runOnIdle { if (vm.ui.value.setupWizard) vm.finishSetupWizard() }
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(60_000) { vm.chat.value.messages.size > 0 }
            compose.waitUntil(30_000) { fullyDrawnLines().isNotEmpty() }
            val reported = fullyDrawnLines()
            assertEquals("Android recorded more than one fully-drawn report for one start:\n${reported.joinToString("\n")}", 1, reported.size)
            assertTrue("the report does not name this app's activity: ${reported.last()}", reported.last().contains(app.packageName))
            // A chat switch later in the same process is not another cold start, so Android must not hear from the app again.
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(60_000) { vm.chat.value.sessionId == "chat-b" }
            compose.waitForIdle()
            Thread.sleep(3_000)
            assertEquals("a chat switch reported fully drawn a second time:\n${fullyDrawnLines().joinToString("\n")}",
                1, fullyDrawnLines().size)
            File(app.filesDir, "platform-startup").apply { mkdirs() }.resolve("fully-drawn.txt")
                .writeText(fullyDrawnLines().joinToString("\n"), Charsets.UTF_8)
            // The run's own log carries the line Android wrote, so the driver reads the report and not a report about a report.
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("fully_drawn", fullyDrawnLines().joinToString(" | "))
            })
        } finally {
            if (::vm.isInitialized) compose.runOnIdle { vm.profileSwitchClientFactoryForTest = null }
            if (::fixture.isInitialized) {
                compose.runOnUiThread { runCatching { fixture.client.closeNative() } }
                runBlocking { app.auth.remove(fixture.scope.origin) }
            }
            priorPreferences?.let { prior -> runBlocking { app.preferences.updateData { prior } } }
        }
    }

}
