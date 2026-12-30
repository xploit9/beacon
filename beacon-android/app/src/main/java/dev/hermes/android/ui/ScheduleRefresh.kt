package dev.hermes.android.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

internal const val SCHEDULE_REFRESH_TRIES = 8
internal const val SCHEDULE_REFRESH_INTERVAL_MS = 15_000L

/** Reads schedule state at most [tries] times, only while resumed; paused time does not spend a try. */
internal suspend fun refreshSchedulesWhileResumed(
    lifecycle: Lifecycle,
    tries: Int = SCHEDULE_REFRESH_TRIES,
    intervalMs: Long = SCHEDULE_REFRESH_INTERVAL_MS,
    read: suspend () -> Unit,
) {
    if (tries <= 0) return
    var remaining = tries
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
        while (remaining > 0) {
            read()
            remaining -= 1
            if (remaining > 0) delay(intervalMs)
        }
    }
}
