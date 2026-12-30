package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Row 117: directional entries and predictive offsets are pure and RTL-aware. */
@OptIn(ExperimentalCoroutinesApi::class)
class PredictiveBackTest {
    /** Launches wait their turn here, as on a phone. */
    private fun TestScope.frames(): CoroutineScope = CoroutineScope(coroutineContext + object : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R { delay(16); return onFrame(currentTime * 1_000_000) }
    })

    /** Android hands over the last move and the lift, or the touch it takes for its own Back, in one message. */
    @Test fun theLastMoveOfAFingerNeverStandsAfterItsEnd() = runTest {
        for (motion in listOf(true, false)) {
            val state = PredictiveBackState(Animatable(0f), frames())
            state.follow(.05f)
            advanceUntilIdle()
            assertEquals("the page follows the finger", .05f, state.progress.value, 0f)
            state.follow(.12f); state.comeBack(motion)
            advanceUntilIdle()
            assertEquals("motion $motion", 0f, state.progress.value, 0f)
            // The next finger lands while the page is on its way back.
            state.follow(.3f); state.comeBack(true); advanceTimeBy(50)
            state.follow(.2f); state.follow(.25f); state.comeBack(motion)
            advanceUntilIdle()
            assertEquals("a second swipe, motion $motion", 0f, state.progress.value, 0f)
        }
    }

    @Test fun deeperEntriesArriveFromTheEndAndBackFromTheStart() {
        assertEquals(24.dp, pageEntryDirection(deeper = true, rtl = false).x)
        assertEquals((-24).dp, pageEntryDirection(deeper = true, rtl = true).x)
        assertEquals((-24).dp, pageEntryDirection(deeper = false, rtl = false).x)
        assertEquals(24.dp, pageEntryDirection(deeper = false, rtl = true).x)
        assertEquals(0.dp, pageEntryDirection(deeper = true, rtl = false).y)
    }

    @Test fun predictiveSwipeMovesTheCurrentPageTowardItsEndEdge() {
        assertEquals(50f, predictiveBackTranslation(0.5f, 100f, rtl = false), 0f)
        assertEquals(-50f, predictiveBackTranslation(0.5f, 100f, rtl = true), 0f)
        assertEquals(0f, predictiveBackTranslation(0f, 100f, rtl = false), 0f)
        assertEquals(100f, predictiveBackTranslation(1f, 100f, rtl = false), 0f)
    }

    @Test fun pageDepthSeparatesTheHubTopLevelPagesAndDrillIns() {
        assertEquals(0, settingsPageDepth("", null))
        assertEquals(1, settingsPageDepth("Connection", null))
        assertEquals(2, settingsPageDepth("Beacon", "voice-provider"))
        assertEquals(1, settingsPageDepth("Profiles", null))
        assertEquals(2, settingsPageDepth("Profiles", "synthetic" to false))
        assertEquals(3, settingsPageDepth("Profiles", "synthetic" to true))
    }
}
