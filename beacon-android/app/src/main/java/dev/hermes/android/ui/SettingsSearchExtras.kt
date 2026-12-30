package dev.hermes.android.ui

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeSkill
import org.json.JSONObject

internal data class SettingsSearchEntry(
    val label: String,
    val detail: String,
    val route: String,
    val row: Int? = null,
    val keywords: String = "",
    val localized: Boolean = false,
)
internal data class SettingsSearchToggle(val label: String, val key: String, val checked: Boolean, val inverted: Boolean = false)
internal const val SETTINGS_SKILL_SEARCH_PREFIX = "skill:"

internal object SettingsSearchToggleLabels {
    const val FormatMessages = "Format your messages"
    const val ShowThinking = "Show thinking"
    const val FollowReplies = "Follow new replies"
    const val CalmMotion = "Calm motion"
    const val ShowMessageText = "Show message text"
    const val SendAppLogs = "Send app logs to Hermes"
    const val KeepConnected = "Keep connected"
    val all = listOf(FormatMessages, ShowThinking, FollowReplies, CalmMotion, ShowMessageText, SendAppLogs, KeepConnected)
}

internal fun settingsSearchEntries(skills: List<NativeSkill>, groups: List<JSONObject>, commands: List<JSONObject>): List<SettingsSearchEntry> =
    (skills.map { SettingsSearchEntry(it.name, it.description, SETTINGS_SKILL_SEARCH_PREFIX + it.name) } + groups.flatMap { group ->
        (group.rows("models") + group.rows("extra_models")).distinctBy { it.string("id") }.map { SettingsSearchEntry(it.string("label").ifBlank { it.string("id") }, it.string("id"), "Providers & models") }
    } + mobileSlashCommands(commands).mapNotNull { command ->
        val name = command.string("name").trim().removePrefix("/")
        if (name.isBlank() || command.optBoolean("skill") && skills.any { it.name.equals(name, ignoreCase = true) }) return@mapNotNull null
        val own = command.optBoolean("own")
        SettingsSearchEntry("/$name", command.string("description"), "Commands", localized = !own && isBuiltInCommand(name))
    }).filter { it.label.isNotBlank() }

internal fun settingsValueMatches(label: String, value: String, status: String, query: String): Boolean =
    query.isNotBlank() && modelSearchMatches(label, value, status, query)

/** Filters the already-shown entries, then keeps one row per destination and visible label. */
internal fun settingsMatchingEntries(shownEntries: List<SettingsSearchEntry>, query: String): List<SettingsSearchEntry> {
    if (query.isBlank()) return emptyList()
    val terms = settingsSearchTerms(query).toList()
    return shownEntries.filter { terms.matchesFields(it.label, it.detail, it.keywords) }.distinctBy { it.route to it.label }
}

/** Drops catalog link rows when a matched live toggle already shows the same label. */
internal fun settingsEntriesWithoutToggleDuplicates(entries: List<SettingsSearchEntry>, toggleLabels: List<String>): List<SettingsSearchEntry> =
    entries.filter { entry -> entry.label !in toggleLabels }

/** A page or one of its settings. A hidden duplicate still names the row the page should open on. */
internal data class SettingsSearchPage(val route: String, val label: String, val description: String, val lookedFor: String? = null, val entry: Boolean = false) {
    val destination = normalizeSettingsPage(settingsRoute(route))
    fun repeats(item: SettingsSearchEntry): Boolean =
        item.label.trim().equals(label.trim(), true) || item.label.trim().equals(description.trim(), true)
}

internal fun settingsHits(pages: List<SettingsSearchPage>, entries: List<SettingsSearchEntry>, query: String): List<SettingsSearchPage> {
    if (entries.isEmpty()) return pages.rankSettings(query)
    val links = settingsEntriesWithoutPageDuplicates(entries, pages)
    val byPage = entries.groupBy { normalizeSettingsPage(settingsRoute(it.route)) }
    val found = pages.map { page ->
        val match = byPage[page.destination]?.firstOrNull(page::repeats)
        if (match == null) page else page.copy(lookedFor = match.label)
    } + links.map { SettingsSearchPage(it.route, it.label, it.detail, lookedFor = it.label, entry = true) }
    return found.rankSettings(query)
}

/** Drops a catalog setting link when a matched page row already says the same label or description for the same destination. */
internal fun settingsEntriesWithoutPageDuplicates(entries: List<SettingsSearchEntry>, pages: List<SettingsSearchPage>): List<SettingsSearchEntry> {
    val byRoute = pages.groupBy { it.destination }
    return entries.filter { entry ->
        // User-named skills, models and commands stay results even when they share a page's name.
        !entry.localized || byRoute[normalizeSettingsPage(settingsRoute(entry.route))]?.any { it.repeats(entry) } != true
    }
}

private fun generalSettingsEntries(
    route: String,
    labels: List<String>,
    detail: String = settingsLabel(route),
    keywords: String = settingsKeywordsOf(route).ifBlank { settingsDescriptions[route].orEmpty() },
): List<SettingsSearchEntry> = labels.map {
    SettingsSearchEntry(it, detail, route, keywords = keywords, localized = true)
}

/** General Settings switches and choices, each pointing at the page that owns its live control. Only a build with [firebase] can send a test. */
internal fun generalSettingsSearchEntries(firebase: Boolean = true): List<SettingsSearchEntry> = listOf(
    generalSettingsEntries("Settings", listOf(
        "If you send while Beacon replies", "Enter key", "Format your messages", "Show thinking", "Catch me up", "Follow new replies", "Calm motion",
    )),
    generalSettingsEntries("Connection", listOf("Server address", "Diagnose")) +
        // The sign-out row also answers the confirm's own words, sign in and erase.
        generalSettingsEntries("Connection", listOf("Sign out"),
            keywords = listOf(settingsKeywordsOf("Connection"), "sign in", "sign out and erase this phone").joinToString("|")),
    generalSettingsEntries("Appearance", listOf("Theme", "Message text size", "Language")),
    generalSettingsEntries("Privacy", listOf("Lock Beacon", "Private screen", "Block screenshots", "Incognito keyboard")),
    generalSettingsEntries("Notifications", listOfNotNull(
        "Keep connected", "Show message text", "Keep call and task history", "Live Updates", "Notification types", "Background use", "Send a test".takeIf { firebase }, "Schedules",
    )),
    generalSettingsEntries("Phone access", listOf(
        "Calendar & reminders", "Alarms & timers", "Contacts", "Phone calls", "Messages", "Let Hermes use phone access", "Phone actions",
    )),
    generalSettingsEntries("Assistant", listOf(
        "Name", "What Beacon calls you", "Profile", "Model", "Personal info when locked", "Watch for me", "Delivery", "Check every", "Quiet from", "Quiet until", "Sources",
        "Add a rule", "Beacon calls you", "How often", "Phone assistant",
    )),
    generalSettingsEntries("Beacon", listOf("All voices", "Read replies aloud", "Provider", "Add key")),
    generalSettingsEntries("Logs", listOf("Send app logs to Hermes")),
    // Its rows sit in the closed "Phone log" fold, so the result says where.
    generalSettingsEntries("Logs", listOf("Record the next slow send"), detail = "Phone log",
        keywords = listOf(settingsKeywordsOf("Logs").ifBlank { settingsDescriptions["Logs"].orEmpty() }, "send now").joinToString("|")),
    generalSettingsEntries(profileSettingRoute("profile-settings"), listOf("Hermes commands"),
        detail = "Profile settings", keywords = settingsKeywordsOf("Profiles")),
    generalSettingsEntries(AGENT_PHONE_ROUTE, listOf(
        "Let {name} use its phone", "Ask before", "Apps it may use", "Confirm payments with fingerprint", "Saved logins", "Autofill", "Phone memory",
        "Give a task", "Remove phone",
    ), detail = "Agent phone", keywords = settingsKeywordsOf(AGENT_PHONE_ROUTE)),
).flatten().distinctBy { it.route to it.label }

internal fun settingsToggles(preferences: JSONObject): List<SettingsSearchToggle> = listOf(
    SettingsSearchToggle(SettingsSearchToggleLabels.FormatMessages, "render_user_markdown", preferences.optBoolean("render_user_markdown", false)),
    SettingsSearchToggle(SettingsSearchToggleLabels.ShowThinking, "show_thinking", preferences.optBoolean("show_thinking", true)),
    SettingsSearchToggle(SettingsSearchToggleLabels.FollowReplies, "auto_scroll_follow", preferences.optBoolean("auto_scroll_follow", true)),
    SettingsSearchToggle(SettingsSearchToggleLabels.CalmMotion, "animate_background", !preferences.optBoolean("animate_background", true), inverted = true),
)

/** The settings pages as the phone names them, in [settingsSearchRoutes]' order: label, description and the words that also find them. */
internal fun shownSettingsPages(text: (String) -> String, assistant: String): List<Triple<String, String, String>> = settingsSearchRoutes.map { route ->
    Triple(text(settingsLabel(route)).replace("{name}", assistant), text(settingsDescriptions[route].orEmpty()), settingsKeywordsOf(route).takeIf(String::isNotBlank)?.let(text).orEmpty())
}

internal fun shownSettingsEntries(entries: List<SettingsSearchEntry>, text: (String) -> String, assistant: String): List<SettingsSearchEntry> = entries.map { entry ->
    if (!entry.localized) entry else {
        val label = if (entry.route == "Commands") entry.label else text(entry.label).replace("{name}", assistant)
        val detail = text(entry.detail).replace("{name}", assistant)
        val keywords = entry.keywords.split('|').joinToString(" ") { text(it.trim()).replace("{name}", assistant) }
        entry.copy(
            label = label, detail = detail,
            keywords = listOf(entry.label, entry.detail, entry.keywords.replace('|', ' '), label, detail, keywords).filter(String::isNotBlank).joinToString(" "),
        )
    }
}
