package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconTheme
import org.junit.Rule
import org.junit.Test

/** Rows 336 and 424: the ring closes when a reply lands, and the dust gathers when Hermes learns. */
class BeaconPresenceMomentsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aWorkingRingClosesWhenTheReplyLandsAndNotForAnotherChat() {
        val presence = mutableStateOf(BeaconPresence.Idle)
        val chat = mutableStateOf("chat-a")
        compose.mainClock.autoAdvance = false
        compose.setContent { BeaconTheme(dark = false) { BeaconPresenceRing(presence.value, tier = MotionTier.Full, chat = chat.value) } }
        fun step(millis: Long = 100) = compose.mainClock.advanceTimeBy(millis)
        step()
        compose.onNodeWithTag("presence-ring-closing").assertDoesNotExist()

        compose.runOnUiThread { presence.value = BeaconPresence.Writing }
        step()
        compose.runOnUiThread { presence.value = BeaconPresence.Idle }
        step()
        compose.onNodeWithTag("presence-ring-closing").assertExists()
        step(3_000)
        compose.onNodeWithTag("presence-ring-closing").assertDoesNotExist()

        compose.runOnUiThread { presence.value = BeaconPresence.Thinking }
        step()
        compose.runOnUiThread { chat.value = "chat-b"; presence.value = BeaconPresence.Idle }
        step()
        compose.onNodeWithTag("presence-ring-closing").assertDoesNotExist()
    }

    @Test fun theDustGathersIntoTheMarkWhenALearnedCardFliesIn() {
        val host = LearnedDustFlightHost()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalLearnedDustFlight provides host) {
                BeaconTheme(dark = false) { BeaconPresenceMark("Beacon", BeaconPresence.Idle, size = 48.dp) }
            }
        }
        fun step(millis: Long = 100) = compose.mainClock.advanceTimeBy(millis)
        step()
        compose.onNodeWithTag("beacon-dust-gather", useUnmergedTree = true).assertDoesNotExist()

        compose.runOnUiThread { host.flight.value = LearnedFlight("note-1", Rect.Zero, Rect.Zero) }
        step()
        compose.onNodeWithTag("beacon-dust-gather", useUnmergedTree = true).assertExists()
        // The flight layer clears its flight; the mark finishes gathering and then draws nothing.
        compose.runOnUiThread { host.flight.value = null }
        step(3_000)
        compose.onNodeWithTag("beacon-dust-gather", useUnmergedTree = true).assertDoesNotExist()
    }
}
