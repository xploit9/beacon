package dev.hermes.android.agentphone

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The approval dialog's watcher belongs to the current activity, never the destroyed one after a fold or rotation. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentApprovalWatcherTest {
    private class Owner : LifecycleOwner {
        lateinit var registry: LifecycleRegistry
        override val lifecycle: Lifecycle get() = registry
    }

    private fun owner() = Owner().apply { registry = LifecycleRegistry.createUnsafe(this) }

    private fun activitySource(): String = File(
        listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile },
        "src/main/java/dev/hermes/android/agentphone/AgentApprovalActivity.kt",
    ).readText().replace("\r\n", "\n")

    @Test fun detachingTheDestroyedActivityLetsTheRecreatedOneTick() = runTest {
        val looking = MutableStateFlow(false)
        var ticks = 0
        val watcher = ApprovalWatcher(this, looking) { ticks++ }
        val first = owner()
        first.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        watcher.watch(first.lifecycle)
        runCurrent()
        val firstTicks = ticks
        assertTrue("the first activity's lifecycle ticks", firstTicks > 0)

        // The old activity detaches and is destroyed; its watcher is cancelled and must not block the next one.
        watcher.detach()
        first.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        first.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("a detached watcher stops ticking", firstTicks, ticks)

        val second = owner()
        watcher.watch(second.lifecycle)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("nothing ticks before the recreated activity starts", firstTicks, ticks)
        second.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        runCurrent()
        assertTrue("the recreated activity's lifecycle ticks", ticks > firstTicks)
        advanceTimeBy(500L)
        runCurrent()
        assertTrue("and keeps ticking", ticks > firstTicks + 1)
        watcher.detach()
    }

    @Test fun detachAndWatchAreWiredToTheActivityAndModel() {
        val activity = activitySource()
        val detach = activity.substringAfter("fun detach(activity: ComponentActivity)").substringBefore("fun lookScope()")
        assertTrue("detach cancels the old watcher", detach.contains("watcher.detach()"))
        val watch = activity.substringAfter("fun watch(lifecycle: Lifecycle)").substringBefore("private suspend fun refresh")
        assertTrue("watch refuses a second watcher over a live one", watch.contains("if (watcher.watching) return"))
        assertTrue("the activity watches its own lifecycle", activity.contains("model.watch(lifecycle)"))
        val poll = activity.substringAfter("private val watcher by lazy").substringBefore("private var closing")
        assertTrue("ticks still refresh Hermes every four seconds", activity.contains("READ_EVERY_MS = 4_000L"))
        assertTrue(poll.contains("if (link != null && now() - lastRead >= READ_EVERY_MS)"))
        assertTrue("a failed first link is tried again while the dialog is visible",
            poll.contains("else if (link == null && opened && now() - lastRead >= READ_EVERY_MS)"))
        assertTrue(poll.contains("recoverStorage { refresh() }"))
        assertTrue("the next tick is scheduled even after a failed read",
            poll.indexOf("lastRead = now()") > poll.indexOf("recoverStorage { refresh() }"))
    }

    @Test fun foregroundHostSharesTheClockAndKeepsBothPollIntervals() {
        val activity = activitySource()
        val host = activity.substringAfter("fun AgentApprovalHost(").substringBefore("private const val POLL_MS")
        assertTrue(host.contains("awaitForegroundTurn(if (read?.supported == false) UNSUPPORTED_POLL_MS else POLL_MS)"))
        assertTrue(activity.contains("private const val POLL_MS = 5_000L"))
        assertTrue(activity.contains("private const val UNSUPPORTED_POLL_MS = 60_000L"))
    }
}
