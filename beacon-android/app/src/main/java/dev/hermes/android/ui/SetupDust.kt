package dev.hermes.android.ui

/**
 * How tightly the setup dust holds its ball on the wizard's page [step] (round 3, idea 416): loose on the first page and drawn
 * together a little more on each one, so the mark itself says how far setup has come. It is a resting frame per page — the wizard
 * reads no frame clock while a step waits — and the closing page animates the same value to the full mark.
 */
internal fun setupGather(step: String): Float {
    val full = setupProgress("done").coerceAtLeast(1f)
    return (.35f + .65f * (setupProgress(step) / full)).coerceIn(.35f, 1f)
}

/** How long the one gather on the last setup page lasts. */
internal const val SETUP_GATHER_MILLIS = 400

/**
 * What the header animates towards on [step]: the closing page gathers to the full mark, and every other page rests where it is. The
 * animation is asked for on every page, so entering the closing one travels from the frame the page before rested at, instead of
 * starting at the end value it is going to.
 */
internal fun setupGatherTarget(step: String): Float = if (step == "done") 1f else setupGather(step)

/**
 * The dust's own diameter on the page [step] draws its still frame at: loose at the start, the full mark at the end. It is always a
 * glow wider than the 28 dp mark drawn over it, or no frame shows it at all.
 */
internal fun setupDustSize(gather: Float): Float = 30f + 16f * gather.coerceIn(0f, 1f)

/** The microphone preview's dust grows with the voice level and the frame-clock breath, bounded to the 64 dp preview. */
internal fun setupMicDustScale(level: Float, pulse: Float): Float =
    (.74f + .24f * level.coerceIn(0f, 1f) + .02f * pulse.coerceIn(0f, 1f)).coerceIn(0f, 1f)
