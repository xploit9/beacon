package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class TranslateUiCacheTest {
    @Test fun aRepeatLookupSkipsNormalized() {
        var calls = 0
        val cache = TranslateUiCache { value -> calls++; normalized(value) }
        val dictionary = JSONObject().put("hello", "Hello translated")

        assertEquals("Hello translated", translateUi(dictionary, " Hello ", "en", cache))
        assertEquals("Hello translated", translateUi(dictionary, " Hello ", "en", cache))
        assertEquals("only the first lookup normalizes the words", 1, calls)
    }

    @Test fun languageAndDictionaryChangesClearTheWholeMap() {
        var calls = 0
        val cache = TranslateUiCache { value -> calls++; normalized(value) }
        val first = JSONObject()
        val second = JSONObject()

        cache.normalized(first, "en", "Same words")
        cache.normalized(first, "en", "Same words")
        assertEquals(1, calls)
        cache.normalized(first, "ar", "Same words")
        assertEquals("a language change normalizes again", 2, calls)
        cache.normalized(first, "en", "Same words")
        assertEquals("switching back proves the old entry was cleared, not keyed by language", 3, calls)
        cache.normalized(second, "en", "Same words")
        assertEquals("a dictionary change normalizes again", 4, calls)
        cache.normalized(first, "en", "Same words")
        assertEquals("switching dictionaries also clears the old entry", 5, calls)
    }

    @Test fun pluralTextSharesTheTranslationMap() {
        var calls = 0
        val cache = TranslateUiCache { value -> calls++; normalized(value) }
        val template = "every {n} minutes"
        val dictionary = JSONObject()
            .put(normalized(template), "Every {n} minutes")
            .put(normalized("$template|other"), "{n} minutes translated")

        assertEquals("Every {n} minutes", translateUi(dictionary, template, "en", cache))
        val beforePlural = calls
        assertEquals("2 minutes translated", pluralText(dictionary, template, 2, Locale.ENGLISH, "other", cache))
        assertEquals("the plural form is new; the template reuse costs no normalization", beforePlural + 1, calls)
        val beforeRepeat = calls
        assertEquals("2 minutes translated", pluralText(dictionary, template, 2, Locale.ENGLISH, "other", cache))
        assertEquals("a repeated plural lookup reuses both entries", beforeRepeat, calls)
    }

    @Test fun dynamicValuesEvictTheOldestEntry() {
        var calls = 0
        val cache = TranslateUiCache { value -> calls++; normalized(value) }
        val dictionary = JSONObject()
        repeat(1_100) { cache.normalized(dictionary, "en", "dynamic $it") }

        val beforeOldest = calls
        cache.normalized(dictionary, "en", "dynamic 0")
        assertEquals("the oldest dynamic key was evicted", beforeOldest + 1, calls)
        val beforeNewest = calls
        cache.normalized(dictionary, "en", "dynamic 1099")
        assertEquals("the newest dynamic key is still cached", beforeNewest, calls)
    }

    @Test fun callersWithoutALanguageReuseTheCurrentEntries() {
        var calls = 0
        val cache = TranslateUiCache { value -> calls++; normalized(value) }
        val dictionary = JSONObject()

        cache.normalized(dictionary, "de", "Same words")
        cache.normalized(dictionary, null, "Same words")
        cache.normalized(dictionary, "de", "Same words")
        assertEquals("an unknown non-Compose language does not evict the known context", 1, calls)
        cache.normalized(dictionary, "fr", "Same words")
        cache.normalized(dictionary, null, "Same words")
        assertEquals("a known language change still clears the map", 2, calls)
    }
}
