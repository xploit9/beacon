package dev.hermes.android

import dev.hermes.android.agentphone.AgentApprovalCardWords
import dev.hermes.android.agentphone.AgentApprovalNoticeWords
import dev.hermes.android.ui.AgentPhonePageStrings
import dev.hermes.android.ui.AgentPhoneTeachStrings
import dev.hermes.android.voice.CallStrings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Batch 4's new words in all sixteen shipped languages, with their holes and no damaged encoding. */
class Batch4LocalesTest {
    private val languages = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")
    private val catalog: JSONObject = run {
        val root = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run this check from the Beacon app, Android project or repository root."
        }
        JSONObject(File(root, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
    }
    private val newWords = mapOf(
        "look" to "Look",
        "rejoin" to "Rejoin",
        "couldn't finish · open" to "Couldn't finish · Open",
        "{name}'s phone is ready · set it up" to "{name}'s phone is ready · Set it up",
        "teach" to "Teach",
        "recording" to "Recording",
        "recording stopped" to "Recording stopped",
        "retry" to "Retry",
        "no steps recorded" to "No steps recorded",
        "couldn't read the screen" to "Couldn't read the screen",
        "name this errand" to "Name this errand",
        "check skills" to "Check Skills",
        "go" to "Go",
        "call again" to "Call again",
        "{0} steps" to "{0} steps",
        "{0} approved by you" to "{0} approved by you",
        "phone memory" to "Phone memory",
        "applies the next time the phone starts." to "Applies the next time the phone starts.",
        "add {0} to this profile's secrets on the hermes computer" to "Add {0} to this profile's secrets on the Hermes computer",
        "signing in to hermes" to dev.hermes.android.data.SIGN_IN_NOTICE,
        "done on {name}'s phone" to "Done on {name}'s phone",
        "always allow new jobs" to "Always allow new jobs",
        "new jobs allowed" to "New jobs allowed",
        "this reply was not saved." to "This reply was not saved.",
        "last read {0}, not live" to "Last read {0}, not live",
    )

    @Test fun everyNewWordExistsInAllSixteenLanguagesAndEnglishIsExact() {
        assertEquals(16, catalog.keys().asSequence().toSet().size)
        assertEquals(languages.sorted(), catalog.keys().asSequence().toList().sorted())
        for (language in languages) {
            val strings = catalog.getJSONObject(language)
            for ((key, english) in newWords) {
                val value = strings.optString(key)
                assertTrue("$language is missing '$key'", value.isNotBlank())
                if (language == "en") assertEquals(english, value) else assertFalse("$language kept the English for '$key': $value", value.equals(english, ignoreCase = true))
            }
        }
    }

    @Test fun everyNewWordKeepsItsHolesAndHasNoEncodingDamage() {
        val holes = Regex("""\{(?:name|\d+)\}""")
        for (language in languages) {
            val strings = catalog.getJSONObject(language)
            for ((key, english) in newWords) {
                val value = strings.getString(key)
                assertFalse("$language damaged '$key': $value", value.any { it == '?' || it == '\uFFFD' || it.isISOControl() })
                assertEquals("$language changed the holes of '$key': $value",
                    holes.findAll(english).map { it.value }.sorted().toList(), holes.findAll(value).map { it.value }.sorted().toList())
            }
        }
    }

    @Test fun theWordListsCoverTheNewControlsAndNoticeTemplates() {
        assertTrue("Look" in AgentApprovalCardWords)
        assertTrue("Couldn't finish · Open" in AgentApprovalNoticeWords)
        assertTrue("{0} steps" in AgentApprovalNoticeWords)
        assertTrue("Rejoin" in CallStrings)
        assertTrue("Call again" in CallStrings)
        assertTrue("Teach" in AgentPhoneTeachStrings)
        assertTrue("Recording" in AgentPhoneTeachStrings)
        assertTrue("Recording stopped" in AgentPhoneTeachStrings)
        assertTrue("Retry" in AgentPhoneTeachStrings)
        assertTrue("Saving…" in AgentPhoneTeachStrings)
        assertTrue("Saved" in AgentPhoneTeachStrings)
        assertTrue("Couldn't save" in AgentPhoneTeachStrings)
        assertTrue("Name this errand" in AgentPhoneTeachStrings)
        assertTrue("Turn the phone on first." in AgentPhoneTeachStrings)
        assertTrue("1 step" in AgentPhonePageStrings && "{0} steps" in AgentPhonePageStrings)
    }
}
