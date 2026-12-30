package dev.hermes.android.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class UpdateLocaleTest {
    @Test fun aSmallFrenchUpdateUsesItsDecimalSeparator() {
        assertEquals("4,2 MB", formatSize(4_404_020, Locale.FRANCE))
    }

    @Test fun localizedProgressFormatsBothSizeAndPercent() {
        val line = progressLine(2_202_010, 4_404_020, locale = Locale.FRANCE)
        assertTrue(line.contains("2,1 of 4,2 MB"))
        assertTrue(line.contains("50"))
        assertTrue(line.contains("%"))
        assertFalse(line.contains("50%"))
    }

    @Test fun heroProgressPassesTheShownLocaleThrough() {
        val state = AppUpdateUi(downloaded = 2_202_010)
        assertEquals("50\u00a0% · 2,1 de 4,2 MB", heroProgressLine(state, 4_404_020, "{0} de {1}", Locale.FRANCE))
    }

    @Test fun percentUsesTheShownLanguage() {
        assertEquals("50%", formatPercent(50, Locale.US))
        val french = formatPercent(50, Locale.FRANCE)
        assertTrue(french.contains("50"))
        assertTrue(french.contains("%"))
        assertFalse(french.contains("50%"))
    }
}
