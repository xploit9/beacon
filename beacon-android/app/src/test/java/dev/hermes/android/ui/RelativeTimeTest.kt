package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * Notification and activity rows word a span themselves so the words follow Beacon's language. The plural forms also use the
 * phone's CLDR category, so Arabic minutes, hours and days agree with their number.
 */
class RelativeTimeTest {
    private val now = 1_000_000_000_000L
    private val agoTemplates = listOf("{n} min ago", "{n} h ago", "{n} d ago")
    private val pluralCategories = mapOf(
        "en" to listOf("one", "other"),
        "it" to listOf("one", "other"),
        "ja" to listOf("other"),
        "ru" to listOf("one", "few", "many", "other"),
        "es" to listOf("one", "other"),
        "de" to listOf("one", "other"),
        "zh" to listOf("other"),
        "zh-Hant" to listOf("other"),
        "pt" to listOf("one", "other"),
        "ko" to listOf("other"),
        "fr" to listOf("one", "other"),
        "cs" to listOf("one", "few", "many", "other"),
        "tr" to listOf("one", "other"),
        "pl" to listOf("one", "few", "many", "other"),
        "vi" to listOf("other"),
        "ar" to listOf("zero", "one", "two", "few", "many", "other"),
    )
    private val categoryCounts = mapOf("zero" to 0, "one" to 1, "two" to 2, "few" to 3, "many" to 11, "other" to 100)

    /** The shipped catalog, found by walking up from the module folder the tests run in. */
    private fun catalog(language: String): JSONObject {
        var dir = File("").absoluteFile
        while (!File(dir, "src/main/assets/native-locales.json").isFile) dir = checkNotNull(dir.parentFile) { "no catalog above $dir" }
        val json = JSONObject(File(dir, "src/main/assets/native-locales.json").readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        return json.getJSONObject(language)
    }

    private fun words(dictionary: JSONObject, language: String, at: Long, category: String): String {
        val locale = Locale.forLanguageTag(language)
        return agoLabel(relativeAgo(now, at)) { template, count ->
            pluralText(dictionary, template, count, locale, category, language = language)
        }
    }

    @Test fun aSpanBreaksAtTheMinuteTheHourAndTheDay() {
        assertEquals(AgoKind.Never, relativeAgo(now, 0L).kind)
        assertEquals(AgoKind.JustNow, relativeAgo(now, now - 59_000L).kind)
        assertEquals(AgoKind.Minutes, relativeAgo(now, now - 60_000L).kind)
        assertEquals(39L, relativeAgo(now, now - 39 * 60_000L).count)
        assertEquals(AgoKind.Hours, relativeAgo(now, now - 3_600_000L).kind)
        assertEquals(2L, relativeAgo(now, now - 2 * 3_600_000L).count)
        assertEquals(AgoKind.Days, relativeAgo(now, now - 26 * 3_600_000L).kind)
        assertEquals(1L, relativeAgo(now, now - 26 * 3_600_000L).count)
        assertEquals("a clock that went backwards is not a negative age", AgoKind.JustNow, relativeAgo(now, now + 60_000L).kind)
    }

    @Test fun englishKeepsItsShortAgoWords() {
        assertEquals("just now", words(EmptyUiStrings, "en", now - 5_000L, "other"))
        assertEquals("5 min ago", words(EmptyUiStrings, "en", now - 5 * 60_000L, "other"))
        assertEquals("1 min ago", words(EmptyUiStrings, "en", now - 60_000L, "one"))
        assertEquals("39 min ago", words(EmptyUiStrings, "en", now - 39 * 60_000L, "other"))
        assertEquals("2 h ago", words(EmptyUiStrings, "en", now - 2 * 3_600_000L, "other"))
        assertEquals("1 d ago", words(EmptyUiStrings, "en", now - 26 * 3_600_000L, "one"))
        assertEquals("Never", words(EmptyUiStrings, "en", 0L, "other"))
    }

    /** The phone is English and Beacon is Arabic: the row reads Arabic, in Arabic word order, with no English left in it. */
    @Test fun arabicWordsTheSpanInArabicWhateverThePhoneSays() {
        val arabic = catalog("ar")
        assertEquals("الآن", words(arabic, "ar", now - 5_000L, "other"))
        assertEquals("قبل دقيقة", words(arabic, "ar", now - 60_000L, "one"))
        assertEquals("قبل دقيقتين", words(arabic, "ar", now - 2 * 60_000L, "two"))
        assertEquals("قبل 3 دقائق", words(arabic, "ar", now - 3 * 60_000L, "few"))
        assertEquals("قبل 11 دقيقة", words(arabic, "ar", now - 11 * 60_000L, "many"))
        assertEquals("قبل 39 دقيقة", words(arabic, "ar", now - 39 * 60_000L, "many"))
        assertEquals("قبل ساعة", words(arabic, "ar", now - 3_600_000L, "one"))
        assertEquals("قبل ساعتين", words(arabic, "ar", now - 2 * 3_600_000L, "two"))
        assertEquals("قبل 3 ساعات", words(arabic, "ar", now - 3 * 3_600_000L, "few"))
        assertEquals("قبل 11 ساعة", words(arabic, "ar", now - 11 * 3_600_000L, "many"))
        assertEquals("قبل يوم", words(arabic, "ar", now - 26 * 3_600_000L, "one"))
        assertEquals("قبل يومين", words(arabic, "ar", now - 50 * 3_600_000L, "two"))
        assertEquals("قبل 3 أيام", words(arabic, "ar", now - 74 * 3_600_000L, "few"))
        assertEquals("قبل 11 يومًا", words(arabic, "ar", now - 11 * 86_400_000L, "many"))
        assertEquals("أبدًا", words(arabic, "ar", 0L, "other"))
    }

    @Test fun arabicAgoUsesAllSixPluralForms() {
        val arabic = catalog("ar")
        val locale = Locale.forLanguageTag("ar")
        fun shown(template: String, category: String, count: Int) =
            pluralText(arabic, template, count, locale, category, language = "ar")

        val expected = mapOf(
            "{n} min ago" to listOf("قبل 0 دقيقة", "قبل دقيقة", "قبل دقيقتين", "قبل 3 دقائق", "قبل 11 دقيقة", "قبل 100 دقيقة"),
            "{n} h ago" to listOf("قبل 0 ساعة", "قبل ساعة", "قبل ساعتين", "قبل 3 ساعات", "قبل 11 ساعة", "قبل 100 ساعة"),
            "{n} d ago" to listOf("قبل 0 يوم", "قبل يوم", "قبل يومين", "قبل 3 أيام", "قبل 11 يومًا", "قبل 100 يوم"),
        )
        val categories = listOf("zero", "one", "two", "few", "many", "other")
        val counts = listOf(0, 1, 2, 3, 11, 100)
        for ((template, forms) in expected) {
            for (index in categories.indices) {
                assertEquals("$template|${categories[index]}", forms[index], shown(template, categories[index], counts[index]))
            }
        }
    }

    /** Every locale carries its CLDR categories, and a count never falls back to the English template. */
    @Test fun everyLocaleResolvesEveryAgoTemplateWithoutEnglishFallback() {
        for ((language, categories) in pluralCategories) {
            val dictionary = catalog(language)
            val locale = Locale.forLanguageTag(language)
            for (template in agoTemplates) {
                for (category in categories) {
                    val key = "$template|$category"
                    assertTrue("$language lacks $key", dictionary.has(key))
                    val count = categoryCounts.getValue(category)
                    val shown = pluralText(dictionary, template, count, locale, category, language = language)
                    assertTrue("$language $key is blank", shown.isNotBlank())
                    assertFalse("$language $key left {n}", shown.contains("{n}"))
                    if (language != "en") {
                        val raw = template.replace("{n}", "$count")
                        assertFalse("$language $key fell back to English '$raw'", shown == raw)
                    }
                }
            }
        }
    }

    @Test fun everyCatalogCarriesTheNonCountAgoWords() {
        for (language in pluralCategories.keys) {
            val dictionary = catalog(language)
            for (word in listOf("never", "just now")) {
                assertTrue("$language leaves '$word' in English", translateUi(dictionary, word) != word || language == "en")
            }
        }
    }
}
