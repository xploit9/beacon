package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 177, owner 14 Dec 2026: a form's range error was built in English around the field's name and printed the bounds as Kotlin wrote
 * them ("… must be between 200.0 and 60000.0"), so no translation could match it and an Arabic phone read English. The sentence is
 * a catalog template now, filled after it is translated, with the numbers in the phone's own formatting.
 */
class FormRangeErrorWordsTest {
    private val arabic = JSONObject().put(SettingRangeWords, "يجب أن يكون {0} بين {1} و {2}.")

    private fun range(text: (String) -> String = { it }, locale: Locale = Locale.ROOT): String {
        val form = ActionForm("Preferences", "/api/settings",
            listOf(Field("voice_silence_ms", "Voice silence", type = FieldType.DECIMAL)), values = mapOf("voice_silence_ms" to "100"))
        return runCatching { formBody(form, text, locale) }.exceptionOrNull()?.message.orEmpty()
    }

    @Test fun anArabicRangeErrorIsTheArabicSentenceWithLocaleNumbers() {
        val words = range({ arabic.optString(it).ifBlank { it } }, Locale.forLanguageTag("ar"))
        assertEquals("the template is translated, then filled", "يجب أن يكون Voice silence بين 200 و 60000.", words)
        assertTrue("the bounds keep their digits", "200" in words && "60000" in words)
        assertFalse("no Kotlin double notation reaches the owner", "200.0" in words || "60000.0" in words)
    }

    @Test fun theEnglishSentenceNoLongerCarriesTrailingZeros() {
        val words = range()
        assertEquals("Voice silence must be between 200 and 60000.", words)
        assertFalse("200.0 is gone in English too", ".0" in words)
    }

    @Test fun aBoundThatIsNotWholeKeepsItsDecimals() {
        assertEquals("the tts rate bound keeps its half", "0.5", settingNumber(.5, Locale.ROOT))
        assertEquals("a bound that is whole drops the fraction", "2", settingNumber(2.0, Locale.ROOT))
        assertEquals("a comma-decimal phone writes the same value its own way", "0,5", settingNumber(.5, Locale.GERMANY))
    }

    @Test fun anInRangeValueStillSaves() {
        val form = ActionForm("Preferences", "/api/settings",
            listOf(Field("voice_silence_ms", "Voice silence", type = FieldType.DECIMAL)), values = mapOf("voice_silence_ms" to "900"))
        assertEquals("a value inside the bounds is written to the body", 900, formBody(form).getInt("voice_silence_ms"))
    }
}
