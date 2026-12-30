package dev.hermes.android.ui

import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.ContextWrapper
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import dev.hermes.android.Message
import dev.hermes.android.push.BubbleChat
import dev.hermes.android.push.BubbleState
import dev.hermes.android.push.ChatBubbleScreen
import dev.hermes.android.updates.ReleaseNotes
import dev.hermes.android.updates.UpdatedNotice
import dev.hermes.android.updates.UpdatedSheet
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** 83: a web link from any screen asks for Beacon's own tab; a phone or mail link leaves Beacon as before. */
class BeaconLinksUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val started = CopyOnWriteArrayList<Intent>()

    /** Holds every start, so no browser or dialer opens on the test phone. */
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            if (intent.action != Intent.ACTION_VIEW) return null
            started += Intent(intent)
            return Instrumentation.ActivityResult(0, null)
        }
    }

    @Before fun watch() { instrumentation.addMonitor(monitor) }
    @After fun stopWatching() { instrumentation.removeMonitor(monitor) }

    private fun show(content: @Composable () -> Unit) = compose.setContent { BeaconTheme { content() } }

    private val notes = "[Read the help page](https://example.com/help)"

    private fun assertOpened(address: String, inBeaconsTab: Boolean) {
        compose.waitForIdle()
        val intent = started.single()
        assertEquals(address, intent.dataString)
        assertEquals("$address in Beacon's tab", inBeaconsTab, intent.hasExtra("android.support.customtabs.extra.SESSION"))
    }

    @Test fun aWebLinkInABotRoomOpensInBeaconsOwnTab() = dev.hermes.android.uiux.gaps.withClientlessVm(compose) { vm ->
        show { Markdown(notes, vm, origin = null) }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("Read the help page", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Read the help page", substring = true).performFirstLinkClick()
        assertOpened("https://example.com/help", inBeaconsTab = true)
    }

    @Test fun aWebLinkOnASettingsPageOpensInBeaconsOwnTab() {
        show { ReleaseNotes(notes) }
        compose.onNodeWithText("Read the help page").performClick()
        assertOpened("https://example.com/help", inBeaconsTab = true)
    }

    @Test fun aWebLinkInASheetOpensInBeaconsOwnTab() {
        show { UpdatedSheet(UpdatedNotice("1.2.11", notes)) {} }
        compose.onNodeWithText("Read the help page").performClick()
        assertOpened("https://example.com/help", inBeaconsTab = true)
    }

    /** 83: a phone with nothing that opens a web page. Both ways out are tried, a line says so and Beacon stays open. */
    @Test fun withoutABrowserTheTapLeavesBeaconOpen() {
        var tries = 0
        show {
            val real = LocalContext.current
            val none = remember(real) { object : ContextWrapper(real) {
                override fun startActivity(intent: Intent) { tries++; throw ActivityNotFoundException("synthetic") }
                override fun startActivity(intent: Intent, options: Bundle?) = startActivity(intent)
            } }
            CompositionLocalProvider(LocalContext provides none) {
                BeaconLinks { val uri = LocalUriHandler.current; TextButton({ uri.openUri("https://example.com/help") }) { Text("Help") } }
            }
        }
        compose.onNodeWithText("Help").performClick()
        compose.runOnIdle { assertEquals("Beacon's tab, then the plain handler", 2, tries) }
        compose.onNodeWithText("Help").assertIsDisplayed()
    }

    /** 83: the floating chat has its own theme root, so its links open in Beacon's tab too. */
    @Test fun aLinkInTheFloatingChatOpensInBeaconsOwnTab() {
        val chat = BubbleChat("synthetic", "Synthetic chat", listOf(Message("answer", "assistant", notes)), "synthetic", "synthetic")
        show { ChatBubbleScreen(BubbleState(loading = false, chat = chat, session = "synthetic"), sending = false, status = "", onSend = { _, _ -> }, onOpen = {}) }
        compose.onNodeWithText("Read the help page", substring = true).performClick()
        assertOpened("https://example.com/help", inBeaconsTab = true)
    }

    @Test fun aPhoneLinkStillLeavesBeacon() {
        show { val uri = LocalUriHandler.current; TextButton({ uri.openUri("tel:+15550100") }) { Text("Call") } }
        compose.onNodeWithText("Call").performClick()
        assertOpened("tel:+15550100", inBeaconsTab = false)
    }
}
