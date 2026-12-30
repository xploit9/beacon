package dev.hermes.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.time.Instant

/**
 * The wall clock a counting mark reads (round 3, rows 359, 363 and 366; Root review, 15 Dec). A countdown ring and a run clock are
 * numbers, not motion: they step on a delay and never on a frame clock, so a still or calm tier counts too, and a counting number
 * costs one recomposition a step instead of sixty a second.
 */

/** How often a countdown steps: a minute, the unit its words are written in. */
internal const val BeaconMinuteMs = 60_000L

/** How often a run clock steps: a second, the unit it counts in. */
internal const val BeaconSecondMs = 1_000L

/**
 * [now] at once, then again every [stepMs] while it is collected. The first value is immediate, so the first frame shows the real
 * time rather than waiting out a step, and a mark that leaves the screen stops costing anything.
 */
internal fun nowEvery(stepMs: Long, now: () -> Instant = Instant::now): Flow<Instant> = flow {
    if (stepMs <= 0L) return@flow
    while (true) {
        emit(now())
        delay(stepMs)
    }
}

/**
 * [nowEvery] as the value a screen or the drawer draws with, stepped every [stepMs] while it is on screen. The producer is keyed on
 * the step and one remembered first reading, never on a fresh `Instant.now()`: an initial value that changed on every recomposition
 * would restart the producer, emit, and recompose forever (the device run caught exactly that on 15 Dec).
 */
@Composable
internal fun rememberNowEvery(stepMs: Long = BeaconMinuteMs): Instant {
    val first = remember(stepMs) { Instant.now() }
    val now by produceState(first, stepMs) {
        if (stepMs <= 0L) { value = first; return@produceState }
        nowEvery(stepMs) { Instant.now() }.collect { value = it }
    }
    return now
}
