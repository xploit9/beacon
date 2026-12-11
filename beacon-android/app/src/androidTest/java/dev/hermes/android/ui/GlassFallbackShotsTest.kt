package dev.hermes.android.ui

import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.roundToInt

/**
 * The no-blur fallback, on the Default skin and with the device's own switch on. A phone that cannot blur (API 31 and below,
 * power save, low RAM, vendor reduce-transparency) draws the glass look's solid scheme instead; this run proves the Default
 * skin takes that path and writes the frame the round-4 pixel check reads.
 */
class GlassFallbackShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "glass-spec-shots").apply { mkdirs() } }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText()
    }

    private fun seed(vm: dev.hermes.android.BeaconViewModel) {
        val profile = vm.preferences.value.assistantProfile
        vm.appFlow.value = AppState(origin = "https://glass.example.com", owner = "synthetic", profile = profile, authenticated = true, connected = true, loading = false, restoringSession = false, tab = "Chat")
        vm.chatFlow.value = ChatState(
            sessionId = "glass-fallback", title = "Fallback",
            raw = json("model" to "gpt-5.2", "model_provider" to "openai"),
            messages = (0 until 8).map { index ->
                Message.from(json("role" to if (index % 2 == 0) "user" else "assistant", "content" to "A synthetic message for the fallback frame, number $index.", "row_id" to index + 1), index, "glass-fallback")
            },
        )
    }

    @Test fun defaultWithoutBlurDrawsTheSolidScheme() {
        // Vendor reduce-transparency is the one switch a shell can set on any emulator; the app reads it live.
        val before = shell("settings get secure reduce_transparency").trim()
        shell("settings put secure reduce_transparency 1")
        try {
            withClientlessVm(compose) { vm ->
                seed(vm)
                // BeaconActivity's own window, so the frame shows what a phone shows: edge-to-edge, the chat inset by the status bar.
                compose.runOnUiThread { compose.activity.enableEdgeToEdge() }
                var blurAllowed = true
                compose.setContent {
                    BeaconTheme(dark = true) {
                        blurAllowed = LocalGlassBlurAllowed.current
                        Box(Modifier.fillMaxSize().statusBarsPadding()) { ChatScreen(vm) }
                    }
                }
                compose.waitUntil(20_000) { compose.onAllNodesWithTag("chat-header-title").fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                assertFalse("reduced transparency is on, so the solid scheme is drawing", blurAllowed)
                // The frame has to show what a phone shows: the header below the status bar, where BeaconActivity's own window puts it.
                val statusBar = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
                val header = compose.onNodeWithTag("chat-header").fetchSemanticsNode().boundsInRoot.top
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("glass5_inset", "harness status_bar=$statusBar header_top=${header.roundToInt()}") })
                assertTrue("the chat header starts at ${header.roundToInt()} px and the status bar ends at $statusBar px", header >= statusBar - 1f)
                InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
                val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
                try {
                    File(shots, "fallback-dark.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            shell("settings put secure reduce_transparency " + if (before == "1") "1" else "0")
        }
        assertEquals("the device's transparency setting is back as it was", if (before == "1") "1" else "0", shell("settings get secure reduce_transparency").trim())
    }
}
