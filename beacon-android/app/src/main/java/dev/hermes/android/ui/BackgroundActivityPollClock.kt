package dev.hermes.android.ui

import dev.hermes.android.core.ForegroundTickStream
import dev.hermes.android.core.awaitForegroundRequest
import dev.hermes.android.core.foregroundTicks

internal const val BACKGROUND_ACTIVITY_PANEL_MS = 10_000L

/** The real panel wait: a request wins, otherwise the ten-second read leaves on the shared foreground producer. */
internal suspend fun awaitBackgroundPanel(
    refresher: BackgroundActivityRefresher,
    stream: ForegroundTickStream = foregroundTicks,
): Boolean = awaitForegroundRequest(BACKGROUND_ACTIVITY_PANEL_MS, refresher.requests, stream)

private fun BackgroundReads.hasReads() = agents || processes

/** The live poll's pause and next-read state, kept out of the shared Compose file. */
internal class BackgroundActivityPollClock(private val stream: ForegroundTickStream = foregroundTicks) {
    private var nextReads = BackgroundReads(true, true)

    // A request consumed by beginRead belongs to this read's policy, so a retry keeps that width too.
    fun reads(requested: BackgroundReads? = null): BackgroundReads {
        if (requested != null) nextReads = nextReads.or(requested)
        return nextReads
    }

    suspend fun pause(retrySoon: Boolean, timed: () -> BackgroundReads, refresher: BackgroundActivityRefresher) {
        if (retrySoon) {
            val failed = nextReads
            val requested = refresher.await(BACKGROUND_ACTIVITY_RETRY_MS)
            val asked = if (requested) refresher.takeReads() else BackgroundReads(false, false)
            nextReads = when {
                asked.hasReads() -> asked
                failed.hasReads() -> failed
                else -> BackgroundReads(true, true)
            }
            return
        }
        while (true) {
            val current = timed()
            val requested = if (current.hasReads()) awaitBackgroundPanel(refresher, stream)
                else { refresher.await(); true }
            nextReads = if (requested) refresher.takeReads() else current
            if (nextReads.hasReads()) return
        }
    }
}
