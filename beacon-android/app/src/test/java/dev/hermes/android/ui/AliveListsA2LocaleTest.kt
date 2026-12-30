package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Nice 16: every project icon reads out in words, and each word is in all sixteen catalogs (Root review, 15 Dec). The keys come from
 * the app's own list, so an icon added without its translation fails here.
 */
class AliveListsA2LocaleTest {
    private val catalog by lazy {
        val file = requireNotNull(listOf("src/main/assets/native-locales.json", "app/src/main/assets/native-locales.json", "beacon-android/app/src/main/assets/native-locales.json")
            .map(::File).firstOrNull { it.isFile }) { "Run this check from the Beacon app, Android project or repository root." }
        JSONObject(file.readText(Charsets.UTF_8))
    }
    private val languages = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")

    /**
     * A word like "Terminal" is the same in several of these languages, so a copied English word cannot be told from a shared one.
     * What can be decided is that each label is carried in the languages' own words: eight distinct spellings that one copied English
     * string never reaches.
     */
    @Test fun everyProjectIconHasItsWordsInAllSixteenLanguages() {
        assertEquals(languages.sorted(), catalog.keys().asSequence().toList().sorted())
        assertEquals("the icons this app offers", 28, projectIconChoices.size)
        for (choice in projectIconChoices) {
            val key = projectIconName(choice).lowercase()
            val words = languages.map { language -> catalog.getJSONObject(language).optString(key).also { assertTrue("$language is missing '$key' for $choice", it.isNotBlank()) } }
            assertTrue("'$key' is written ${words.toSet().size} ways across 16 catalogs, so it is not translated", words.toSet().size >= 8)
        }
    }
}
