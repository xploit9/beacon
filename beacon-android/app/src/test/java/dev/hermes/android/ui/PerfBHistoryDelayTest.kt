package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PerfBHistoryDelayTest {
    @Test fun onlyTypedWordsWaitForAnotherKeystroke() {
        assertEquals(0L, historyRefreshDelay(""))
        assertEquals(0L, historyRefreshDelay("   "))
        assertEquals(250L, historyRefreshDelay("trip"))
        println("PERF_B_HISTORY_DELAY_OK")
    }
}
