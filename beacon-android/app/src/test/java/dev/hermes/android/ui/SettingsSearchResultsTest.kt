package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

internal fun settingsSearchResults(routes: List<String>, shown: List<Triple<String, String, String>>, query: String) =
    settingsHits(matchingSettingsPages(routes, shown, query), emptyList(), query).map { it.route }

internal fun settingsHitRank(label: String, query: String) = settingsHitRank(label, settingsSearchTerms(query).map { it.lowercase() }.toList())

class SettingsSearchResultsTest {
    private val routes = listOf("Connection", "Skills", "Memory", "Appearance")
    private fun shown(vararg overrides: Pair<String, Triple<String, String, String>>) = routes.map { route -> overrides.toMap()[route] ?: Triple(route, "", "") }

    @Test fun aBlankQueryListsNothingBecauseTheOverviewShowsTheHubInstead() {
        assertEquals(emptyList<String>(), settingsSearchResults(routes, shown(), ""))
        assertEquals(emptyList<String>(), settingsSearchResults(routes, shown(), "   "))
    }

    @Test fun aQueryKeepsTheRoutesInOrderAndMatchesWhatThePhoneShows() {
        assertEquals(listOf("Skills"), settingsSearchResults(routes, shown(), "skill"))
        // A phone in another language shows other words; they match, and so do the English ones.
        val arabic = shown("Skills" to Triple("المهارات", "المثبتة", ""))
        assertEquals(listOf("Skills"), settingsSearchResults(routes, arabic, "المهارات"))
        assertEquals(listOf("Skills"), settingsSearchResults(routes, arabic, "skill"))
        assertEquals(listOf("Connection", "Memory"), settingsSearchResults(routes, shown(), "sign out").plus(settingsSearchResults(routes, shown(), "knows")))
    }

    @Test fun matchingAndRankingReadEachShownPageOnceAndKeepTiesInOrder() {
        var reads = 0
        val labels = listOf("Profiles", "Files here", "My files", "Email")
        val pages = object : AbstractList<Triple<String, String, String>>() {
            override val size = labels.size
            override fun get(index: Int) = Triple(labels[index], "files", "").also { reads++ }
        }
        assertEquals(listOf("Skills", "Memory", "Connection", "Appearance"), settingsSearchResults(routes, pages, "FiLes"))
        assertEquals(4, reads)
    }

    @Test fun aHiddenAliasStillOpensItsRowAndANamedModelStaysSeparate() {
        val shown = settingsSearchRoutes.map { route -> Triple(route, if (route == "Chat") "My option" else "", "") }
        val hits = savedSearchSections("option", settingsPages = shown, settingsEntries = listOf(
            SettingsSearchEntry("my option", "General", "Settings", localized = true),
            SettingsSearchEntry("Option one", "model", "Providers & models"),
        )).single().rows
        assertEquals(listOf("Option one" to "Option one", "Chat" to "my option"), hits.map { it.title to it.lookedFor })
    }

    @Test fun textsNotYetWorkedOutMatchNothing() {
        assertEquals(emptyList<String>(), settingsSearchResults(routes, emptyList(), "skill"))
    }

    @Test fun matchingEntriesFilterThenCollapseOneDestinationAndLabel() {
        val entries = listOf(
            SettingsSearchEntry("Remember notes", "Memory", "Memory"),
            SettingsSearchEntry("Remember notes", "Memory", "Memory"),
            SettingsSearchEntry("Ask before saving notes", "Memory", "Memory"),
        )
        assertEquals(emptyList<SettingsSearchEntry>(), settingsMatchingEntries(entries, ""))
        assertEquals(listOf("Remember notes"), settingsMatchingEntries(entries, "remember").map { it.label })
        assertEquals(listOf("Remember notes", "Ask before saving notes"), settingsMatchingEntries(entries, "memory").map { it.label })
    }

    @Test fun matchedLiveToggleRowsHideTheirDuplicateCatalogLinks() {
        val entries = listOf(
            SettingsSearchEntry("Show message text", "Notifications", "Notifications", localized = true),
            SettingsSearchEntry("Keep connected", "Notifications", "Notifications", localized = true),
        )
        assertEquals(listOf("Keep connected"), settingsEntriesWithoutToggleDuplicates(entries, listOf("Show message text")).map { it.label })
        assertEquals(entries, settingsEntriesWithoutToggleDuplicates(entries, emptyList()))
    }

    @Test fun aMatchedPageHidesOnlyACatalogLinkRepeatingItsLabelOrDescription() {
        val entries = listOf(
            SettingsSearchEntry("Lock Beacon", "Privacy", "Privacy", localized = true),
            SettingsSearchEntry("Private screen", "Privacy", "Privacy", localized = true),
            SettingsSearchEntry("Theme", "Appearance", "Appearance", localized = true),
            SettingsSearchEntry("Sending and display", "Chat", "Settings", localized = true),
            SettingsSearchEntry("Models", "acme/named-models", "Providers & models"),
        )
        val pages = listOf(
            SettingsSearchPage("Privacy", "Privacy", "Lock Beacon"),
            SettingsSearchPage("Appearance", "Appearance", "Theme and colors"),
            SettingsSearchPage("Chat", "Chat", "Sending and display"),
            SettingsSearchPage("Providers & models", "Models", "Models for chats and bots"),
        )
        assertEquals(listOf("Private screen", "Theme", "Models"), settingsEntriesWithoutPageDuplicates(entries, pages).map { it.label })
        assertEquals(entries, settingsEntriesWithoutPageDuplicates(entries, emptyList()))
    }
}
