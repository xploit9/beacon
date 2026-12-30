package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class BackgroundActivityHeaderTest {
    private val twoRunning = BackgroundActivitySummary(available = true, agents = 1, processes = 1)

    @Test fun keyboardFindAndCallPutTwoRunningInTheHeader() {
        data class Case(val keyboard: Boolean, val find: Boolean, val call: Boolean)
        val cases = listOf(Case(keyboard = true, find = false, call = false),
            Case(keyboard = false, find = true, call = false), Case(keyboard = false, find = false, call = true))

        for (case in cases) {
            val compact = compactBackgroundActivity(twoRunning, activityPanelReady = true,
                shortWindow = case.keyboard, compactStatusStack = false, finding = case.find, activeHere = case.call)
            assertSame("keyboard=${case.keyboard}, find=${case.find}, call=${case.call}", twoRunning, compact)
            assertEquals("· 2 running", compactBackgroundActivityHeading(requireNotNull(compact)) { it })
        }
    }

    @Test fun theStripStaysWhenTheHeaderHasRoomAndPanelIsReady() {
        assertNull(compactBackgroundActivity(twoRunning, activityPanelReady = true,
            shortWindow = false, compactStatusStack = false, finding = false, activeHere = false))
        assertNull(compactBackgroundActivity(twoRunning, activityPanelReady = false,
            shortWindow = true, compactStatusStack = false, finding = false, activeHere = false))
    }
}
