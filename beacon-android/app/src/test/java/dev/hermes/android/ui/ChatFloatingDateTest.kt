package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The floating day label against a day's own label: two of the same word never stand at once (row 515). */
class ChatFloatingDateTest {
    // A 2x phone: the floating label's band is 8 dp to 8 + 4 + 16 + 4 = 32 dp, a day's own label reaches 34 dp below its row's top.
    private val zone = 16..64
    private val ownLabel = 68

    private fun day(offset: Int, startsDay: Boolean) = FloatingDayRow("Today", offset, if (startsDay) ownLabel else 0)

    @Test fun eachVisibleRowIsReadAtMostOnceIncludingAnUndatedPrefix() {
        var reads = 0
        val visible = object : AbstractList<FloatingDayRow>() {
            override val size = 8
            override fun get(index: Int): FloatingDayRow {
                reads++
                return FloatingDayRow(if (index < 3) "" else "Today", (index - 3) * 120)
            }
        }
        assertEquals("Today", floatingDayLabel(visible, zone))
        assertEquals(visible.size, reads)
        assertNull(floatingDayLabel(listOf(FloatingDayRow("", 4, ownLabel), day(80, false)), zone))
    }

    @Test fun theDayRowAtTheTopRestsTheFloatingLabel() {
        assertNull(floatingDayLabel(listOf(day(0, startsDay = true)), zone))
        // The list's own 12 dp of content padding: the row starts below the top edge and its label stands inside the band.
        assertNull(floatingDayLabel(listOf(day(24, startsDay = true)), zone))
    }

    @Test fun theDayRowHalfGoneStillRestsTheFloatingLabel() {
        assertNull(floatingDayLabel(listOf(day(-ownLabel / 2, startsDay = true)), zone))
        // Its label ends 17 px below the top edge, still inside the band.
        assertNull(floatingDayLabel(listOf(day(-ownLabel + 17, startsDay = true)), zone))
    }

    @Test fun theDayRowJustGoneShowsItsDay() {
        assertEquals("Today", floatingDayLabel(listOf(day(-ownLabel, startsDay = true)), zone))
        assertEquals("Today", floatingDayLabel(listOf(day(-400, startsDay = true)), zone))
    }

    @Test fun theNextDaysLabelInTheBandRestsTheFloatingLabel() {
        val rows = listOf(FloatingDayRow("Yesterday", -400), day(-20, startsDay = true))
        assertNull(floatingDayLabel(rows, zone))
    }

    @Test fun aListWithRoomAboveItsFirstRowRestsTheFloatingLabel() {
        // Nothing is above it: its own label is on the screen, lower than the band, and it says the day already.
        assertNull(floatingDayLabel(listOf(day(300, startsDay = true)), zone))
    }

    @Test fun aLaterDaysLabelBelowTheBandLeavesTheFloatingDaysOwnWord() {
        val rows = listOf(FloatingDayRow("Today", -400), FloatingDayRow("Tomorrow", 300, ownLabel))
        assertEquals("Today", floatingDayLabel(rows, zone))
    }

    @Test fun noLabelIsFloatedWithoutADay() {
        assertNull(floatingDayLabel(listOf(day(40, startsDay = true).copy(day = "")), zone))
        assertNull(floatingDayLabel(emptyList(), zone))
    }
}
