package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.ui.approvalAlwaysLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * PLUGIN-S3: on a new-job card Hermes' "always" is its grant for new jobs that only message the person
 * (approval/schedule_card.py, tools/cronjob_consent.py CREATE_KEY), so the words say that.
 */
class H110ScheduleCardWordsTest {
    private fun receipt(detail: JSONObject) = LearningNote("approval-receipt:1", "Schedule this job?", 5, "approval-receipt", detail)

    @Test fun theSettledLineOfANewJobCardSaysWhatWasGranted() {
        assertEquals("New jobs allowed · Nightly",
            approvalReceiptText(receipt(json("choice" to "always", "target" to "Nightly", "kind" to "schedule"))) { it })
        // An edit card's always covers that edit only (tools/cronjob_consent.py:744), so its receipt keeps the ordinary words.
        assertEquals("Always allowed · Nightly",
            approvalReceiptText(receipt(json("choice" to "always", "target" to "Nightly", "kind" to "schedule_edit"))) { it })
    }

    @Test fun aScheduleCardsAlwaysNamesWhatItGrants() {
        // gateway/session_pending_controls.py::register: a schedule card carries approval_kind, and its choices hold "always".
        val card = json("kind" to "approval", "approval_kind" to "schedule", "description" to "Schedule \"Nightly\"",
            "choices" to org.json.JSONArray().put("once").put("deny").put("session").put("always"))
        assertEquals("Always allow new jobs", approvalAlwaysLabel(card))
        // On an edit card the always grant is once_only (tools/cronjob_consent.py:744): it covers no new job, so it keeps the ordinary words.
        assertEquals("Always allow", approvalAlwaysLabel(json("approval_kind" to "schedule_edit")))
        assertEquals("Always allow", approvalAlwaysLabel(json("kind" to "schedule_edit")))
    }

    @Test fun everyOtherCardsAlwaysKeepsItsOwnWords() {
        assertEquals("Always allow", approvalAlwaysLabel(json("kind" to "command", "command" to "npm test")))
        assertEquals("Always allow", approvalAlwaysLabel(json("approval_kind" to "access", "path" to "/tmp/x")))
        assertEquals("Always allow", approvalAlwaysLabel(json("approval_kind" to "network", "host" to "example.com")))
    }

    @Test fun otherAnswersAndCardsKeepTheirOwnWords() {
        assertEquals("Allowed once · Nightly", approvalReceiptText(receipt(json("choice" to "once", "target" to "Nightly", "kind" to "schedule"))) { it })
        assertEquals("Always allowed · npm test", approvalReceiptText(receipt(json("choice" to "always", "target" to "npm test"))) { it })
    }

    @Test fun theNoticeWordsForAScheduleAreInEveryLanguage() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "app module not found"
        }
        val languages = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        for (word in listOf("always allow new jobs", "new jobs allowed")) for (language in languages.keys()) {
            assertTrue("$word in $language", languages.getJSONObject(language).has(word))
        }
    }
}
