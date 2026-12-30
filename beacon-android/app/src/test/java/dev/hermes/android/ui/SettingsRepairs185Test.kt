package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsRepairs185Test {
    private fun catalog(): JSONObject {
        val root = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
            File(it, "src/main/assets/native-locales.json").isFile
        }) { "native-locales.json is not under the test working directory" }
        return JSONObject(File(root, "src/main/assets/native-locales.json").readText(Charsets.UTF_8).removePrefix("\uFEFF"))
    }

    @Test fun everyGeneralEntryLabelIsTranslatedInEveryLanguage() {
        val locales = catalog()
        val languages = locales.keys().asSequence().filter { it != "en" }.toList()
        assertEquals(15, languages.size)
        for (entry in generalSettingsSearchEntries()) {
            val key = entry.label.trim().replace(Regex("[\\s\\p{Z}]+"), " ").lowercase()
            for (language in languages) {
                assertTrue("$language has no translation for ${entry.label}", locales.getJSONObject(language).has(key))
            }
        }
    }

    @Test fun signOutAndItsConfirmWordsFindTheConnectionRow() {
        val shown = shownSettingsEntries(generalSettingsSearchEntries(), { it }, "Beacon")
        for (query in listOf("sign out", "sign in", "erase")) {
            val hits = settingsMatchingEntries(shown, query)
            assertTrue("$query must find the Sign out row", hits.any { it.label == "Sign out" && it.route == "Connection" })
        }
    }

    @Test fun prefixNamesRankBeforeNamesThatOnlyContainTheQuery() {
        assertTrue(settingsHitRank("Files", "files") < settingsHitRank("Profiles", "files"))
        assertTrue(settingsHitRank("Sign out", "sign out") < settingsHitRank("Agent phone", "sign out"))
        val shown = settingsSearchRoutes.map { route ->
            Triple(settingsLabel(route), settingsDescriptions[route].orEmpty(), settingsKeywordsOf(route))
        }
        assertEquals(listOf("Files", "Profiles", "Projects"), settingsSearchResults(settingsSearchRoutes, shown, "files").take(3))
        val entries = shownSettingsEntries(generalSettingsSearchEntries(), { it }, "Beacon")
        val sections = savedSearchSections("sign out", settingsPages = shown, settingsEntries = entries)
        assertEquals("Sign out", sections.first { it.group == SearchGroup.Settings }.rows.first().title)
    }

    @Test fun tabJumpsFromPagesKeepTheirReturnAndChatsKeepTheOldRule() {
        assertTrue(settingsKeepsPageReturn("More", "Spaces"))
        assertTrue(settingsKeepsPageReturn("More", "Tasks"))
        assertTrue(settingsKeepsPageReturn("More", "Projects"))
        assertFalse(settingsKeepsPageReturn("More", "Chat"))
        assertFalse(settingsKeepsPageReturn("More", "Beacon"))
        assertFalse(settingsKeepsPageReturn("More", "More"))
        assertFalse(settingsKeepsPageReturn("Chat", "Tasks"))
        assertFalse(settingsKeepsPageReturn("Spaces", "Chat"))
    }

    @Test fun rowLabelsMatchLookedForAcrossSpacingCaseAndAssistantName() {
        assertTrue(settingsLookupMatches("Sign out", " Sign  Out "))
        assertTrue(settingsLookupMatches("Let {name} use its phone", "Let Nova use its phone", assistant = "Nova"))
        assertFalse(settingsLookupMatches("Sign out", "Sign in"))
    }
}
