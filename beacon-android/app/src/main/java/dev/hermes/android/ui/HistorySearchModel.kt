package dev.hermes.android.ui

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeBoardCard
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.data.nativeBoardCards
import dev.hermes.android.tasks.scheduleDisplay
import org.json.JSONObject

/** Row 148: one search for everything. The groups stand in this order; the ones from saved data open at three rows. */
internal enum class SearchGroup(val label: String) { Chats("Chats"), Messages("Messages"), Projects("Projects"), Schedules("Schedules"), Kanban("Kanban"), Skills("Skills"), Settings("Settings") }

internal const val SEARCH_GROUP_PEEK = 3

/** One saved result: what it shows and what it opens ([target] is a project, job, card, skill or settings route). */
internal data class SearchRow(val title: String, val detail: String, val target: String, val board: String = "", val lookedFor: String? = null)

internal data class SearchSection(val group: SearchGroup, val rows: List<SearchRow>) {
    fun shown(all: Boolean): List<SearchRow> = if (all) rows else rows.take(SEARCH_GROUP_PEEK)
}

/** The groups for [query] in what the phone already holds for this profile ([saved] screens, [skills], settings rows as the phone shows them); empty ones are left out. */
internal fun savedSearchSections(
    query: String, saved: Map<String, JSONObject> = emptyMap(), skills: List<NativeSkill> = emptyList(),
    settingsPages: List<Triple<String, String, String>> = emptyList(), settingsEntries: List<SettingsSearchEntry> = emptyList(),
    boards: MutableMap<JSONObject, List<NativeBoardCard>> = mutableMapOf(),
): List<SearchSection> {
    if (query.isBlank()) return emptyList()
    val terms = settingsSearchTerms(query).toList()

    val projects = saved["native-projects"]?.rows("projects").orEmpty()
        .filter { !it.optBoolean("archived") && terms.matchesFields(it.string("name"), it.string("description")) }
        .map { SearchRow(it.string("name"), it.string("description"), it.string("id")) }
    val schedules = saved["crons"]?.rows("jobs").orEmpty().mapNotNull { job ->
        val title = job.string("name").ifBlank { job.string("prompt").lineSequence().first() }
        if (terms.matchesFields(title, job.string("prompt"))) SearchRow(title, scheduleDisplay(job), job.string("id")) else null
    }
    val boardPrefix = kanbanBoardKey("")
    val cards = saved.entries.filter { it.key.startsWith(boardPrefix) }.sortedBy { it.key }.flatMap { (key, document) ->
        // A board saved as an error or in an unknown shape has no cards to show.
        boards.computeIfAbsent(document) { runCatching { nativeBoardCards(it) }.getOrDefault(emptyList()) }
            .filter { terms.matchesFields(it.title, it.summary, it.body) }
            .map { SearchRow(it.title, it.status, it.id, board = key.removePrefix(boardPrefix)) }
    }
    val found = matchingSettingsPages(settingsSearchRoutes, settingsPages, query)
    val settings = settingsHits(found, settingsMatchingEntries(settingsEntries, query), query)
        .map { SearchRow(it.label, it.description, it.route, lookedFor = it.lookedFor) }

    return listOf(
        SearchSection(SearchGroup.Projects, projects),
        SearchSection(SearchGroup.Schedules, schedules),
        SearchSection(SearchGroup.Kanban, cards),
        SearchSection(SearchGroup.Skills, skills.filter { terms.matchesFields(it.name, it.description, it.category) }.map { SearchRow(it.name, it.description, it.name) }),
        SearchSection(SearchGroup.Settings, settings),
        // Two rows with one name that open the same thing are one row; the list needs each row's key once.
    ).map { section -> section.copy(rows = section.rows.distinctBy { Triple(it.board, it.target, it.title) }) }.filter { it.rows.isNotEmpty() }
}
