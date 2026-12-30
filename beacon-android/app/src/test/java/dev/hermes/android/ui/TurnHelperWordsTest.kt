package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class TurnHelperWordsTest {
    @Test fun aFinishedHelperCountsOneInTheSingularAndNothingAtZero() {
        assertEquals("Done \u00b7 1 step \u00b7 1 file", helperDoneLine(1, 1))
        assertEquals("Done \u00b7 2 steps \u00b7 3 files", helperDoneLine(2, 3))
        assertEquals("Done", helperDoneLine(0, 0))
    }
}
