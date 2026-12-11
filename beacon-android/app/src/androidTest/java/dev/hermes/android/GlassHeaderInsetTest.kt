package dev.hermes.android

import android.os.Bundle
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import kotlin.math.roundToInt

/**
 * The chat header in the real app window: the pill's top edge is at or below the status-bar inset, with the phone's
 * reduce-transparency switch off (the blur look) and on (Default's solid scheme). The fallback frame's host drew the chat
 * outside BeaconActivity's own inset handling, so its pill sat under the clock and battery; this measures the activity
 * itself, so the frame and the phone are held to one rule.
 */
class GlassHeaderInsetTest {
    /** Nothing on this phone signs in by itself, and Default is the glass look: set before BeaconActivity starts. */
    @get:Rule(order = 0) val clientless = ClientlessDefaultSkin()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    private fun status(key: String, value: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString(key, value) })

    /** A synthetic chat on the app's own ViewModel: the same fixture the fallback frame is drawn from. */
    private fun seed(vm: BeaconViewModel) {
        val profile = vm.preferences.value.assistantProfile
        vm.appFlow.value = AppState(origin = "https://glass.example.com", owner = "synthetic", profile = profile, authenticated = true, connected = true,
            loading = false, restoringSession = false, tab = "Chat")
        vm.chatFlow.value = ChatState(
            sessionId = "glass-header", title = "Header",
            raw = json("model" to "gpt-5.2", "model_provider" to "openai"),
            messages = (0 until 6).map { index ->
                Message.from(json("role" to if (index % 2 == 0) "user" else "assistant", "content" to "A synthetic message for the header check, number $index.", "row_id" to index + 1), index, "glass-header")
            },
        )
    }

    /** The inset the app's own Scaffold reserves, in window pixels; the header's bound is in the same space. */
    private fun statusBarTop(): Int = compose.runOnIdle {
        ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
    }

    private fun headerTop(): Float {
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("chat-header").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        return compose.onNodeWithTag("chat-header").fetchSemanticsNode().boundsInRoot.top
    }

    @Test fun theHeaderPillStartsBelowTheStatusBarWithBlurAndWithout() {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        lateinit var vm: BeaconViewModel
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        compose.waitUntil(20_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
        compose.runOnIdle { seed(vm) }
        val prior = shell("settings get secure reduce_transparency")
        try {
            for (blur in listOf(true, false)) {
                shell("settings put secure reduce_transparency " + if (blur) "0" else "1")
                // The theme reads the switch through a content observer, so the panes change on a later frame than the command.
                compose.waitForIdle()
                Thread.sleep(600)
                compose.waitForIdle()
                val statusBar = statusBarTop()
                val header = headerTop()
                val look = if (blur) "blur" else "no-blur"
                status("glass5_inset", "$look status_bar=$statusBar header_top=${header.roundToInt()} transparency=${shell("settings get secure reduce_transparency")}")
                assertTrue("$look: the chat header starts at ${header.roundToInt()} px and the status bar ends at $statusBar px",
                    header >= statusBar - 1f)
            }
        } finally {
            shell(when (prior) {
                "1" -> "settings put secure reduce_transparency 1"
                "0" -> "settings put secure reduce_transparency 0"
                else -> "settings delete secure reduce_transparency"
            })
        }
        assertTrue("the device's transparency setting is back as it was", shell("settings get secure reduce_transparency") == prior)
    }
}

/** A blank origin and the Default skin before BeaconActivity starts: nothing connects, and Default draws the glass look. */
class ClientlessDefaultSkin : ExternalResource() {
    private var prior: Preferences? = null
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    override fun before() {
        prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it[stringPreferencesKey("skin")] = "default" } }
    }
    override fun after() {
        val previous = prior ?: return
        runBlocking { app.preferences.updateData { previous } }
    }
}
