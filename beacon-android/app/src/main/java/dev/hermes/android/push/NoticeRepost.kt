package dev.hermes.android.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** On the main thread, where the lock's repost and a refused answer are posted, so those two never cut into each other. */
private val looks by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }

/**
 * 501: Android drops an update of a shown notice when Beacon's posts came too close together, says nothing, and takes updates
 * again within a second. [step] reads the shade, posts from the current copy what the shade does not show yet and says whether
 * it had to. It runs now, then every 250 ms until two looks in a row had nothing to post, 8 s at most. Null: nothing to post.
 *
 * shortcut: the later looks end with the process; only what already runs keeps it (a service, a job, a held broadcast).
 */
internal fun untilShown(scope: CoroutineScope? = null, step: () -> Boolean): Job? {
    if (!step()) return null
    return (scope ?: looks).launch {
        var clean = 0
        repeat(32) {
            delay(250)
            clean = if (runCatching(step).getOrDefault(false)) 0 else clean + 1
            if (clean == 2) return@launch
        }
    }
}
