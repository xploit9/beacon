package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * The counting clock on a real device (round 3, rows 359, 363 and 366; Root review, 15 Dec). A mark that steps on a delay has to leave
 * the screen idle between steps and then move: a fresh first value on every recomposition restarts the producer, emits, and recomposes
 * forever, which the idle rule catches before any pixel is measured.
 */
class AliveClockUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun shown(): String =
        compose.onNodeWithTag("tick").fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }

    /** The clock settles (it is a delay, not a per-frame loop) and then steps on its own. */
    @Test fun theCountingClockSettlesAndThenAdvances() {
        compose.setContent { Text(rememberNowEvery(80L).toString(), Modifier.testTag("tick")) }
        // Before the fix this never became idle: the producer restarted on every recomposition.
        compose.waitForIdle()
        val first = shown()
        assertTrue("the clock reads a real time at once", first.isNotEmpty())
        compose.waitUntil(10_000) { shown() != first }
    }
}
