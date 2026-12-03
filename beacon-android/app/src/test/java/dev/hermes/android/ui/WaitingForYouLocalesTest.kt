package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * REVIEW-DELTA6-129 SHOULD 2: the 16-locale "Waiting for you" claim had no lane gate, so a later edit that dropped one locale's key passed every
 * other check. This fails when any locale in native-locales.json loses either Waiting-for-you key, or holds a blank, English-on-another-language,
 * or mojibake value. The editor writes the catalog through a non-UTF-8 pipe sometimes (1.2.9's menu strings), which is the mojibake this catches.
 */
class WaitingForYouLocalesTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    /** Every locale the queue's held line is drawn in: the 16 native-locales.json ships. */
    private val locales = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")
    private val keys = listOf("waiting for you", "waiting for your answer")
    private val english = mapOf("waiting for you" to "Waiting for you", "waiting for your answer" to "Waiting for your answer")
    /** A value that lost its letters to '?' or to a UTF-8/Windows-1252 round trip (the 1.2.9 menu bug). */
    private val mangled = Regex("""\?\?|ï¿½|Ã|Â|â€|\p{L}\?\p{L}""")
    private fun catalog(): JSONObject = JSONObject(File(app, "src/main/assets/native-locales.json").readText())

    @Test fun everyLocaleCarriesBothWaitingForYouKeys() {
        val strings = catalog()
        val missing = locales.filter { strings.optJSONObject(it) == null }.map { "locale $it is not in the catalog" } +
            locales.filter { strings.optJSONObject(it) != null }.flatMap { language ->
                val row = strings.getJSONObject(language)
                keys.filter { row.optString(it).isBlank() }.map { "$language is missing \"$it\"" }
            }
        assertTrue("These locales lost a Waiting-for-you key; the queue draws it in all 16:\n" + missing.joinToString("\n"), missing.isEmpty())
    }

    @Test fun noLocaleHoldsABlankEnglishOrMangledWaitingForYouValue() {
        val strings = catalog()
        val broken = locales.filter { strings.optJSONObject(it) != null }.flatMap { language ->
            val row = strings.getJSONObject(language)
            keys.mapNotNull { key ->
                val value = row.optString(key)
                when {
                    value.isBlank() -> "$language \"$key\" is blank"
                    language != "en" && value == english.getValue(key) -> "$language \"$key\" is still English: \"$value\""
                    mangled.containsMatchIn(value) -> "$language \"$key\" is mojibake: \"$value\""
                    else -> null
                }
            }
        }
        assertTrue("These Waiting-for-you values cannot be drawn:\n" + broken.joinToString("\n"), broken.isEmpty())
    }

    @Test fun theHeldLineAndTheBoxLabelBothReadThroughUiText() {
        // The two places the line is drawn, pinned: the held row's own line and the box's label, both uiText, both one of these keys.
        val source = File(app, "src/main/java/dev/hermes/android/ui/SteerQueue.kt").readText().replace("\r\n", "\n")
        assertTrue("the box's label for a held row", source.contains("val label = if (forYou) uiText(\"Waiting for you\") else uiText(\"Queued\")"))
        assertTrue("the held row's own line", source.contains("Text(if (heldForYou(item.held)) uiText(\"Waiting for you\") else turnLineText(item.held)"))
        assertTrue("a row not held for the owner says Queued", source.contains("uiText(\"Queued\")"))
        // And the test's own catalog has every locale it names, so a renamed locale fails here rather than silently passing.
        val catalog = catalog()
        assertEquals("every listed locale is in the shipped catalog", locales.toSet(), catalog.keys().asSequence().filter { it in locales }.toSet())
        assertFalse("the catalog is not empty", catalog.length() == 0)
    }
}
