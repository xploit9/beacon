package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** History reads at once when saved rows are already there; only an empty list or a search waits out the keystrokes. */
class PerfBHistoryDelayTest {
    @Test fun savedRowsSkipTheDebounceUnlessTheOwnerIsTyping() {
        assertEquals(0L, historyRefreshDelay(hasSavedRows = true, search = ""))
        assertEquals(0L, historyRefreshDelay(hasSavedRows = true, search = "   "))
        assertEquals(250L, historyRefreshDelay(hasSavedRows = true, search = "trip"))
        assertEquals(250L, historyRefreshDelay(hasSavedRows = false, search = ""))
        println("PERF_B_HISTORY_DELAY_OK")
    }
}
