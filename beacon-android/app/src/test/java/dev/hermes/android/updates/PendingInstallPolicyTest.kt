package dev.hermes.android.updates

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingInstallPolicyTest {
    @Test fun onlyTheLiveMatchingRecentSessionCanKeepWaiting() {
        val now = 2 * 24 * 60 * 60_000L
        fun keep(live: Boolean = true, pending: Long = 157, latest: Long = 157, created: Long = now - 1000,
                 deferred: Boolean = false, progress: Float = .5f, previous: Float = .5f, observed: Long = now - 1000) =
            keepPendingInstall(live, pending, latest, created, now, deferred, progress, previous, observed)
        assertTrue(keep())
        assertTrue(keep(created = now - 24 * 60 * 60_000L, deferred = true))
        assertFalse(keep(live = false))
        assertFalse(keep(latest = 158))
        assertFalse(keep(created = now - 24 * 60 * 60_000L - 1, deferred = true))
        assertFalse(keep(created = now + 1))
        assertFalse(keep(pending = 0, latest = 0))
        assertFalse(keep(observed = now - 10 * 60_000L))
        assertTrue(keep(observed = now - 10 * 60_000L, progress = .9f))
        assertTrue(keep(observed = now - 10 * 60_000L, deferred = true))
    }
    @Test fun approvedSessionWaitsForStopAndCommitsOnlyOnce() {
        var commits = 0
        val gate = ApprovedInstallGate { commits++ }
        gate.ready(foreground = true)
        assertTrue(commits == 0)
        gate.onStop()
        gate.onStop()
        assertTrue(commits == 1)
    }

    @Test fun approvedSessionCommitsWhenAlreadyBackgrounded() {
        var commits = 0
        val gate = ApprovedInstallGate { commits++ }
        gate.ready(foreground = false)
        gate.onStop()
        assertTrue(commits == 1)
    }

    @Test fun restoredSessionWaitsForNextStop() {
        var commits = 0
        val gate = ApprovedInstallGate { commits++ }
        gate.restore(true)
        assertTrue(commits == 0)
        gate.onStop()
        gate.onStop()
        assertTrue(commits == 1)
    }
}
