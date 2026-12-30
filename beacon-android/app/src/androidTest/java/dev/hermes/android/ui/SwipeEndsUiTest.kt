package dev.hermes.android.ui

import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.catalogFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** An offset the finger made ends at 0, however the gesture ends. Launches wait their turn here (the v2 rule), as in the app: the usual rule runs them at once and hides the fault. */
class SwipeEndsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(content: @Composable () -> Unit) = compose.setContent {
        CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(360f, 740f)) {
            NativeLocalization("en") { BeaconTheme(dark = true) { Box(Modifier.requiredSize(360.dp, 740.dp)) { content() } } }
        }
    }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun withChat(test: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("swipe-chat", "Synthetic trip", scoped = true)
            vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = false, restoringSession = false, launchRestore = false) }
        }
        show { BeaconRoot(vm) }
        compose.waitUntil(10_000) { shown("message-input") }
        compose.waitForIdle()
        test(vm)
    }

    /** One finger on the empty part of the chat, slow enough never to count as flung. */
    private inner class Finger {
        private val from: Offset
        private val down = SystemClock.uptimeMillis()
        private var time = down
        private var x = 0f
        init {
            val body = compose.onNodeWithTag("beacon-tab-body").fetchSemanticsNode().boundsInWindow
            from = Offset(body.left + body.width * .1f, body.top + body.height * .3f)
            compose.runOnUiThread { send(MotionEvent.ACTION_DOWN) }
            compose.waitForIdle()
        }
        fun send(action: Int, dp: Int = 0) {
            x += dp * compose.density.density
            if (dp != 0) time += 10L * dp
            val event = MotionEvent.obtain(down, time, action, from.x + x, from.y, 0)
            compose.activity.dispatchTouchEvent(event)
            event.recycle()
        }
        fun move(dp: Int) = repeat(dp / 10) {
            compose.runOnUiThread { send(MotionEvent.ACTION_MOVE, 10) }
            compose.waitForIdle()
        }
        /** The last move and the end in one message of the main thread, as Android hands them over. */
        fun end(action: Int) = compose.runOnUiThread { send(MotionEvent.ACTION_MOVE, 10); send(action) }
    }

    private fun left() = compose.onNodeWithTag("beacon-tab-body").getUnclippedBoundsInRoot().left.value

    @Test fun aSwipeAndroidTakesOverTheModelPanelLeavesTheChatInItsPlace() = withChat { vm ->
        val rest = left()
        val dispatcher = compose.activity.onBackPressedDispatcher
        fun back(progress: Float) = BackEventCompat(0f, 400f, progress, BackEventCompat.EDGE_LEFT)
        repeat(2) { time ->
            compose.runOnIdle { vm.catalogFlow.value = "Model & provider" }
            compose.waitUntil(5_000) { shown("glass-model-sheet") }
            compose.waitForIdle()
            val finger = Finger()
            finger.move(50)
            assertTrue("the chat follows the finger", left() > rest + 10f)
            finger.end(MotionEvent.ACTION_CANCEL)
            compose.runOnUiThread { dispatcher.dispatchOnBackStarted(back(0f)); dispatcher.dispatchOnBackProgressed(back(.4f)) }
            compose.runOnUiThread { dispatcher.onBackPressed() }
            compose.waitUntil(5_000) { vm.catalogFlow.value.isBlank() }
            compose.waitForIdle()
            assertFalse("Back closed the panel only", vm.ui.value.showSessions)
            assertEquals("swipe $time", rest, left(), 1f)
        }
    }

    @Test fun aLiftInTheSameMessageAndAFingerThatLandsOnTheWayBackLeaveNothing() = withChat { _ ->
        val rest = left()
        Finger().run { move(50); end(MotionEvent.ACTION_UP) }
        compose.waitForIdle()
        assertEquals("lifted with its last move", rest, left(), 1f)

        compose.mainClock.autoAdvance = false
        val first = Finger()
        repeat(6) { compose.runOnUiThread { first.send(MotionEvent.ACTION_MOVE, 10) }; compose.mainClock.advanceTimeByFrame() }
        compose.runOnUiThread { first.send(MotionEvent.ACTION_UP) }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        assertTrue("it is still on its way back", left() > rest + 2f)
        val second = Finger()
        repeat(4) { compose.runOnUiThread { second.send(MotionEvent.ACTION_MOVE, 10) }; compose.mainClock.advanceTimeByFrame() }
        second.end(MotionEvent.ACTION_CANCEL)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("the second finger was taken by Android", rest, left(), 1f)
    }

    /** The chat under the finger makes room for another page: that page stands in its place and stays. */
    @Test fun aPageThatOpensUnderTheFingerStandsInItsPlaceAndStays() = withChat { vm ->
        val rest = left()
        val finger = Finger()
        finger.move(230)
        assertTrue("the chat follows the finger", left() > rest + 10f)
        compose.runOnUiThread { finger.send(MotionEvent.ACTION_MOVE, 10); vm.appFlow.update { it.copy(tab = "More", morePage = "Connection") } }
        compose.waitUntil(5_000) { shown("settings-connection-page") }
        compose.waitForIdle()
        compose.runOnUiThread { finger.send(MotionEvent.ACTION_UP) }
        compose.waitForIdle()
        assertEquals("More" to "Connection", vm.ui.value.let { it.tab to it.morePage })
        assertEquals(rest, left(), 1f)
        compose.runOnIdle { vm.appFlow.update { it.copy(tab = "Chat", morePage = "", showSessions = false) } }
        compose.waitUntil(5_000) { shown("message-input") }
        compose.waitForIdle()
        assertEquals(rest, left(), 1f)
    }

    @Test fun aChatThatIsGoneUnderTheFingerComesBackInItsPlace() = withChat { vm ->
        val rest = left()
        val finger = Finger()
        finger.move(100)
        assertTrue("the chat follows the finger", left() > rest + 10f)
        compose.runOnIdle { vm.appFlow.update { it.copy(setupWizard = true) } }
        compose.waitUntil(5_000) { !shown("beacon-tab-body") }
        compose.runOnUiThread { finger.send(MotionEvent.ACTION_UP) }
        compose.runOnIdle { vm.appFlow.update { it.copy(setupWizard = false, showSessions = false) } }
        compose.waitUntil(5_000) { shown("message-input") }
        compose.waitForIdle()
        assertEquals(rest, left(), 1f)
    }

    /** All Settings pages share one offset. */
    @Test fun aSettingsPageThatLeavesDuringBackLeavesTheNextOneInItsPlace() = withClientlessVm(compose) { vm ->
        fun open(page: String) = vm.appFlow.update {
            it.copy(origin = "https://gaps.example.com", owner = "synthetic-owner", profile = "default", authenticated = true, connected = false, loading = false,
                restoringSession = false, setupWizard = false, setupComplete = true, tab = "More", morePage = page, showSessions = false)
        }
        fun connection() = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot().left.value
        open("Connection")
        show { MoreScreen(vm) }
        compose.waitUntil(5_000) { shown("settings-connection-page") }
        compose.waitForIdle()
        val rest = connection()
        compose.runOnIdle { vm.setVoicePage("key"); open("Beacon") }
        compose.waitUntil(5_000) { shown("settings-voice-page") }
        compose.waitForIdle()
        val page = compose.onNodeWithTag("settings-voice-page").getUnclippedBoundsInRoot().left.value
        val dispatcher = compose.activity.onBackPressedDispatcher
        fun back(progress: Float) = BackEventCompat(0f, 400f, progress, BackEventCompat.EDGE_LEFT)
        compose.runOnIdle { dispatcher.dispatchOnBackStarted(back(0f)) }
        compose.waitForIdle()
        compose.runOnIdle { dispatcher.dispatchOnBackProgressed(back(.5f)) }
        compose.waitForIdle()
        assertTrue("the page follows the swipe", compose.onNodeWithTag("settings-voice-page").getUnclippedBoundsInRoot().left.value > page + 100f)
        compose.runOnIdle { open("Connection") }
        compose.waitUntil(5_000) { shown("settings-connection-page") }
        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        compose.waitForIdle()
        assertEquals(rest, connection(), 1f)
    }
}
