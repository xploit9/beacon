package dev.hermes.android.push

import dev.hermes.android.data.PairedDevice
import dev.hermes.android.data.phoneAskedToRemove
import dev.hermes.android.ui.normalized
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 264, Root's review 14 Dec 2026: the new-phone notice sent the owner to "Devices" (the app's page is "Phones") and put the phone's
 * name inside Hermes' English sentence, which no dictionary can match, so an Arabic phone read English. Hermes now sends the plain
 * line and the phone builds the named one from its own translated template, the way 177 fills its range template.
 */
class DeviceLinkedWordsTest {
    private val arabic = JSONObject()
        .put(DeviceLinkedNamed, "{0} سجّل الدخول إلى Hermes الخاص بك. افتح الهواتف للمراجعة.")
        .put(DeviceLinkedLine, "سجّل هاتف الدخول إلى Hermes الخاص بك. افتح الهواتف للمراجعة.")

    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }

    private val translate: (String) -> String = { arabic.optString(it).ifBlank { it } }

    @Test fun anArabicPhoneNamesThePhoneInItsOwnSentence() {
        assertEquals("the template is translated, then filled",
            "Pixel سجّل الدخول إلى Hermes الخاص بك. افتح الهواتف للمراجعة.", deviceLinkedBody("Pixel", translate))
    }

    @Test fun aNoticeWithoutANameKeepsThePlainLine() {
        assertEquals("no name, no gap", "سجّل هاتف الدخول إلى Hermes الخاص بك. افتح الهواتف للمراجعة.",
            deviceLinkedBody("   ", translate))
        // A name is bounded like every notification text, so one long phone name cannot fill the alert.
        val named = Regex("P+").find(deviceLinkedBody("P".repeat(200)))?.value.orEmpty()
        assertEquals("a 200-character name is cut to 60", 60, named.length)
    }

    @Test fun theAlertAndThePluginsOwnLineSayPhones() {
        val (title, body) = notificationFallback("device_linked")
        assertEquals("the alert carries the same line the plugin sends", DeviceLinkedLine, body)
        assertTrue("the page is Phones", "Open Phones to review it." in DeviceLinkedLine && "Open Phones to review it." in DeviceLinkedNamed)
        assertFalse("no line sends the owner to a page that does not exist", "Devices" in DeviceLinkedLine || "Devices" in DeviceLinkedNamed)
        assertTrue("the title is unchanged", title.endsWith("New phone added"))
    }

    /**
     * Must 2 (review 16 Dec): a pairing request is a stranger asking to talk on Telegram or Discord, not a phone. The alert read
     * "telegram signed in to your Hermes. Open Phones to review it." — a false new-phone alarm pointing at the wrong page.
     */
    @Test fun aPairingRequestIsNotAPhoneThatSignedIn() {
        val (title, body) = requireNotNull(noticeWords("pairing_request", "telegram", translate = false)) { "a pairing request shows words" }
        assertEquals("the title is Hermes' own", "Beacon · Someone new wants to talk", title)
        assertEquals("the line names the phone's own decision", "Approve or deny it in Beacon.", body)
        assertFalse("no phone signed in", "signed in" in body || "Phones" in body)
        assertTrue("the owner can deny the request on the phone", "deny" in body.lowercase())
        // A phone that joined keeps its named sentence: the two kinds do not share one line.
        assertEquals("Pixel signed in to your Hermes. Open Phones to review it.",
            requireNotNull(noticeWords("device_linked", "Pixel", translate = false)).second)
        // Any other kind with nothing to translate keeps the route's words.
        assertEquals(null, noticeWords("completion", "", translate = false))
    }

    /** VERIFY 23 Dec: the alert told him a phone he may not know had joined, and offered no way to remove it. */
    @Test fun theNoticeKeepsTheIdOfThePhoneThatJoinedSoRemoveTakesThatOne() {
        val event = JSONObject().put("source_ref", "a".repeat(32)).put("event_id", "e".repeat(32)).put("conversation_ref", "c".repeat(32))
            .put("kind", "device_linked").put("reason", "Pixel").put("linked_device", "joined-phone")
        assertEquals("joined-phone", keepConnectedPushData(event)["linked_device"])
        assertFalse("no other alert names a phone", "linked_device" in keepConnectedPushData(event.put("kind", "completion")))
    }

    @Test fun removeAsksAboutThatPhoneOnly() {
        val phones = listOf(PairedDevice("mine", "Pixel", ""), PairedDevice("older", "Pixel", ""), PairedDevice("joined", "Pixel", ""))
        assertEquals("three phones share the name; the id decides", "joined", phoneAskedToRemove(phones, "joined", "mine")?.id)
        assertEquals("a phone already removed asks nothing", null, phoneAskedToRemove(phones, "gone", "mine"))
        assertEquals("this phone never offers to remove itself", null, phoneAskedToRemove(phones, "mine", "mine"))
    }

    @Test fun everyCatalogCarriesBothLines() {
        val catalogs = JSONObject(File(module(), "src/main/assets/native-locales.json").readText())
        val locales = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")
        // Every catalog is keyed by the normalized sentence, the form serviceText and uiText look up.
        val named = normalized(DeviceLinkedNamed)
        val plain = normalized(DeviceLinkedLine)
        val missing = locales.filter { locale ->
            val catalog = catalogs.optJSONObject(locale)
            catalog == null || catalog.optString(named).isBlank() || catalog.optString(plain).isBlank()
        }
        assertTrue("both lines in every language: $missing", missing.isEmpty())
        // A translation that dropped the placeholder would never name the phone that joined.
        val dropped = locales.filter { catalogs.getJSONObject(it).getString(named).count { c -> c == '{' } != 1 }
        assertTrue("the placeholder survives translation: $dropped", dropped.isEmpty())
    }
}
