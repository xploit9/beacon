package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class PluralCategoryDeviceTest {
    @Test fun arabicCountsUseThePhonePluralCategory() {
        assertEquals("two", pluralCategory(Locale("ar"), 2))
        assertEquals("few", pluralCategory(Locale("ar"), 3))
        assertEquals("many", pluralCategory(Locale("ar"), 11))
        assertEquals("other", pluralCategory(Locale("ar"), 100))
        assertEquals("ar", uiLocaleFor("ar", Locale.US).language)
        assertEquals("one", pluralCategory(Locale("ru"), 21))
        assertEquals("few", pluralCategory(Locale("ru"), 22))
        assertEquals("many", pluralCategory(Locale("pl"), 12))
        assertEquals("few", pluralCategory(Locale("pl"), 22))
        assertEquals("other", pluralCategory(Locale("cs"), 5))
    }
}
