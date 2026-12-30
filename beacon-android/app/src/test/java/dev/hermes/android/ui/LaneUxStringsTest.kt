package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.RULE_WORDS_REFUSED_ERROR
import dev.hermes.android.data.formErrorText
import dev.hermes.android.data.wordsRefused
import dev.hermes.android.voice.ScheduledCallback
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Lane UX: the words the review asked to change, in every language, and the one rule the rules list shares with the rule sheet. */
class LaneUxStringsTest {
    private val catalog: JSONObject = run {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run this check from the Beacon app, Android project or repository root."
        }
        JSONObject(File(app, "src/main/assets/native-locales.json").readText())
    }
    private val languages = catalog.keys().asSequence().toList()

    /** The sixteen catalogs: English and the fifteen other languages. */
    @Test fun theCatalogStillHasEveryLanguage() {
        assertEquals(setOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar"), languages.toSet())
    }

    @Test fun everyChangedOrNewTextIsInEveryLanguage() {
        val texts = listOf(
            "Hermes wants to use your phone", "Call saved contacts. 3 seconds to cancel.", "Write message drafts", "Only what you turned on above",
            "Beacon asks before it changes anything", "Voice call", "Mark as important", "Mark as not important", "Clear earlier ratings",
            "Couldn't clear earlier ratings. Try again.", "Starting screen share…",
        )
        for (language in languages) {
            val strings = catalog.getJSONObject(language)
            for (text in texts) assertTrue("$language is missing \"$text\"", strings.optString(normalized(text)).isNotBlank())
        }
        // English keeps the wording the app shows; the other languages do not leave it in English.
        for (text in texts) assertEquals(text, catalog.getJSONObject("en").getString(normalized(text)))
        for (language in languages - "en") for (text in texts) {
            assertFalse("$language shows \"$text\" in English", catalog.getJSONObject(language).getString(normalized(text)) == text)
        }
    }

    @Test fun arabicSaysMinutesAndKanbanTheWayTheReviewAsked() {
        val arabic = catalog.getJSONObject("ar")
        assertEquals("بعد {0} د", arabic.getString("in {0} min"))
        assertEquals("كانبان", arabic.getString("kanban"))
        // The line now says you can cancel (slop list, UX P2-8), in Arabic too.
        assertEquals("الاتصال بجهات الاتصال المحفوظة. لديك 3 ثوانٍ للإلغاء.", arabic.getString(normalized("Call saved contacts. 3 seconds to cancel.")))
        // The sentence that names the board reads the same word as the tile.
        assertFalse(arabic.getString("create a kanban board in your hermes dashboard, then refresh it here.").contains("Kanban"))
        // The short minute is the same word everywhere Arabic shows minutes.
        assertEquals("{0} د", arabic.getString("{0} min"))
    }

    @Test fun everyLanguageKeepsTheMinutePlaceholder() {
        // English shows the app's own words, so it has no entry for this one.
        for (language in languages - "en") assertTrue("$language lost {0} in \"in {0} min\"", catalog.getJSONObject(language).optString("in {0} min").contains("{0}"))
    }

    @Test fun aSaveRefusedBecauseTheRulesAreFullIsRecognisedByTheLimitInItsMessage() {
        assertTrue(ruleLimitReached(IllegalStateException("Proactive request limit reached")))
        assertTrue(ruleLimitReached(IllegalStateException("LIMIT")))
        assertFalse(ruleLimitReached(IllegalStateException("Unavailable")))
        assertFalse(ruleLimitReached(IllegalStateException()))
    }

    /** The sentences are the plugin's own, and 1.2.10 has the same: only a refusal of his words asks for other words. */
    @Test fun onlyARuleRefusedForItsWordsAsksForOtherWords() {
        val plugin = File(listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }, "../../hermes-plugin/beacon")
        fun refused(file: String, sentence: String): Boolean {
            assertTrue("$file still says: $sentence", sentence in File(plugin, file).readText())
            return wordsRefused(ApiFailure(400, sentence, plugin = true))
        }
        for (sentence in listOf("Invalid callback reason", "A callback reason must be a single line of plain text",
            "Instruction-like text cannot be relayed as trusted call guidance", "Instruction-like text cannot be saved as a rule")) assertTrue(sentence, refused("observers.py", sentence))
        // Nothing but emoji leaves no words.
        assertTrue(refused("proactive.py", "Request text is required") && refused("callbacks.py", "Brief callback reason required"))
        for (sentence in listOf("Proactive request limit reached", "This rule is already saved", "Request night must be a boolean", "source must be a name up to 80 characters"))
            assertFalse(sentence, refused("proactive.py", sentence))
        for (sentence in listOf("Callback request_id already used for another request", "Call ended before callback request was accepted", "Scheduled callbacks are disabled on the host"))
            assertFalse(sentence, refused("callbacks.py", sentence))
        for (line in listOf(RULE_WORDS_REFUSED_ERROR, dev.hermes.android.data.RULE_LENGTH_ERROR, "Couldn't save the rule. Try again.")) assertEquals("The form shows it as it is", line, formErrorText(IllegalStateException(line), ""))
    }

    /** Beacon 1.2.10 on Hermes takes letters, digits, spaces and a few ASCII signs in a reason; a vowel sign or an Arabic comma is refused, and with it the call back. */
    @Test fun thePlainReasonOfACallBackPassesHermesInEveryLanguage() {
        for (language in languages - "en") {
            val words = catalog.getJSONObject(language).optString(normalized(ScheduledCallback.PLAIN_REASON))
            assertTrue("$language: $words", Regex("[\\p{L}\\p{N} ,.']{5,240}").matches(java.text.Normalizer.normalize(words, java.text.Normalizer.Form.NFKC)))
        }
    }

    @Test fun aRuleInTheListMayTakeSixLines() {
        assertEquals(6, RULE_TEXT_LINES)
    }
}
