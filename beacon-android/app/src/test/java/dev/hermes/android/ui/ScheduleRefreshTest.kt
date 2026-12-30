package dev.hermes.android.ui

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleRefreshTest {
    @Test fun aStalledRunStopsAtTheCapAndReadsNothingWhilePaused() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owner = object : LifecycleOwner {
            lateinit var registry: LifecycleRegistry
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry = LifecycleRegistry.createUnsafe(owner)
        try {
            var reads = 0
            val job = launch { refreshSchedulesWhileResumed(owner.lifecycle) { reads++ } }
            runCurrent()
            assertEquals(0, reads)

            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            runCurrent()
            assertEquals(1, reads)

            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, reads)

            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            runCurrent()
            assertEquals(2, reads)
            advanceTimeBy(SCHEDULE_REFRESH_INTERVAL_MS * 6)
            runCurrent()
            assertEquals(SCHEDULE_REFRESH_TRIES, reads)

            advanceTimeBy(SCHEDULE_REFRESH_INTERVAL_MS * 4)
            runCurrent()
            assertEquals(SCHEDULE_REFRESH_TRIES, reads)
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            runCurrent()
            assertEquals(SCHEDULE_REFRESH_TRIES, reads)

            job.cancel()
            runCurrent()
            job.join()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
