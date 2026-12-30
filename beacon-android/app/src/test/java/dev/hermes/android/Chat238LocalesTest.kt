package dev.hermes.android

import org.json.JSONObject
import dev.hermes.android.data.ROLLBACK_POINTS_CHANGED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** CHAT row 238: its words and plural forms in every bundled language (they reach the screen through a lookup), and the retired ones gone. */
class Chat238LocalesTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    })
    private val catalog by lazy {
        JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
    }
    private val languages = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")
    private val static = listOf(
        "before that message",
        "restore files",
        "older restore points",
        "files changed. review them again.",
        "restore files and shorten chat",
        "shortened",
        "couldn't load content",
        "working",
        "no changes found",
        "files restored. newer files are still there.",
        "couldn't restore. try again.",
        "this can't be undone from the phone.",
        "also takes back later changes in this folder, yours and other chats'.",
        "nothing restored. hermes only takes back files it wrote itself.",
        "couldn't confirm the restore. check the files on your computer.",
        "file changes ({0})",
        "can't show this preview.",
        "and {0} more",
        "new file",
        "deleted",
        "renamed",
        ROLLBACK_POINTS_CHANGED.lowercase(),
    )
    private val counts = listOf(
        "{n} files changed since that message · review",
        "{n} files restored",
        "{n} files kept",
    )
    private val retired = listOf(
        "files restored",
        "nothing restored. these files were changed outside hermes.",
        "also takes back later changes from other chats in this folder.",
        "checkpoint restored",
        "restore files and rewind chat",
        "api keys", "couldn't load keys", "diagnose network server reachability connection test", "no api key slots", "read all", "vault card payments",
        "when hermes sends approvals to beacon, they come to this phone instead of telegram or the terminal.",
    )

    @Test fun everyNewWordAndPluralFormIsPresentInAllSixteenLanguages() {
        assertTrue("all 16 languages are bundled", catalog.keys().asSequence().toSet() == languages.toSet())
        val english = catalog.getJSONObject("en")
        for (language in languages) {
            val strings = catalog.getJSONObject(language)
            for (key in static) {
                val value = strings.optString(key)
                assertTrue("$language $key is missing", value.isNotBlank())
                if (language != "en") assertTrue("$language $key still reads English: $value", value != english.optString(key))
            }
            val categories = when (language) {
                "ru", "cs", "pl" -> listOf("one", "few", "many", "other")
                "ar" -> listOf("zero", "one", "two", "few", "many", "other")
                else -> listOf("one", "other")
            }
            for (key in counts) for (suffix in listOf("") + categories.map { "|" + it }) {
                val full = key + suffix
                val value = strings.optString(full)
                assertTrue("$language $full is missing", value.isNotBlank())
                if (language != "en") assertTrue("$language $full still reads English: $value", value != english.optString(full))
                val noNumber = language == "ar" && suffix in setOf("|zero", "|one", "|two")
                if (!noNumber) assertTrue("$language $full lost its count: $value", value.contains("{n}"))
            }
        }
    }

    @Test fun theRetiredTextsAreGoneInEveryLanguage() {
        for (language in languages) assertEquals("$language still carries retired texts", emptyList<String>(), retired.filter(catalog.getJSONObject(language)::has))
    }

    @Test fun theKeptAndPreviewLinesNeverUsePcOrAnEmDash() {
        val forbidden = Regex("\\bPC\\b|—")
        for (language in languages) {
            for (key in listOf("{n} files kept", "and {0} more", "file changes ({0})", "can't show this preview.")) {
                val value = catalog.getJSONObject(language).optString(key)
                assertTrue("$language $key uses a forbidden abbreviation or dash: $value", !forbidden.containsMatchIn(value))
            }
        }
    }
}
