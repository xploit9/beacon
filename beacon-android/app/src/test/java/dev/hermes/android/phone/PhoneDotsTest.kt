package dev.hermes.android.phone

import java.text.Bidi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneDotsTest {
    @Test fun englishPartsKeepTheirExactString() {
        assertEquals("MD · 98 bytes", listOf("MD", "98 bytes").joinDots())
        assertEquals("Call · 3 min · 9:14", joinDots("Call", "3 min", "9:14"))
        assertEquals("", emptyList<String>().joinDots())
        assertEquals(" · ", listOf("", "").joinDots())
    }

    @Test fun arabicPartsStayWholeAndInOrder() {
        val parts = listOf("MD", "98 بايت", "السبت")
        val joined = parts.joinDots()
        assertEquals("\u2068MD\u2069 · \u206898 بايت\u2069 · \u2068السبت\u2069", joined)
        // The bidi algorithm sees each part as its own isolate in the right-to-left line, never mixing the number into MD.
        val bidi = Bidi(joined, Bidi.DIRECTION_DEFAULT_RIGHT_TO_LEFT)
        assertTrue(bidi.isMixed)
        val runs = (0 until bidi.runCount).map { bidi.getRunStart(it) to bidi.getRunLimit(it) }
        assertTrue(runs.isNotEmpty())
        assertEquals(joined.length, runs.sumOf { it.second - it.first })
        for (part in listOf("MD", "98 بايت", "السبت")) assertTrue(joined.contains(isolateBidi(part)))
    }

    @Test fun oneArabicPartIsolatesEveryPartAndExistingIsolatesStaySingle() {
        assertEquals("\u2068MD\u2069 · \u2068السبت\u2069", listOf("MD", "السبت").joinDots())
        assertEquals("\u2066+966\u2069 · \u2068السبت\u2069", listOf("\u2066+966\u2069", "السبت").joinDots())
    }
}
