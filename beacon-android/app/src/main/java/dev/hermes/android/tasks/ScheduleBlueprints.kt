package dev.hermes.android.tasks
// Idea 236: Hermes ships ready-made automations, and its own `GET /api/cron/blueprints` serves them as form schemas
// (hermes_cli/web_routers/cron.py:984, `blueprint_catalog_entry` plus `blueprint_prefill`). The phone shows them as cards under Create
// schedule. Nothing here writes a schedule of its own: the key, the title, the timing words and the prefill are all Hermes'.
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import org.json.JSONArray
import org.json.JSONObject

/** One automation card: Hermes' key and title, the timing in its own words ("daily at 08:00"), and the prefill Create schedule starts from. */
internal data class BlueprintCard(val key: String, val title: String, val runs: String, val fill: JSONObject?)

/** The cards of one `/api/cron/blueprints` answer. A row with no key or title is not a card; one with no prefill still opens the form. */
internal fun blueprintCards(catalogue: JSONObject?): List<BlueprintCard> {
    val rows: JSONArray = catalogue?.optJSONArray("blueprints") ?: return emptyList()
    return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.mapNotNull { row ->
        val key = row.string("key").trim()
        val title = row.string("title").trim()
        if (key.isBlank() || title.isBlank()) null else BlueprintCard(key, title, row.string("scheduleHuman").trim(), row.optJSONObject("prefill"))
    }
}

/** The schedule an untouched save keeps: Hermes' own cron for this blueprint, so opening a card and saving it changes nothing. */
internal fun blueprintSchedule(card: BlueprintCard): String = card.fill?.string("schedule").orEmpty()

/**
 * What a card puts in Create schedule: Hermes' name, instruction, delivery and skills, plus the card's own title when its slots have
 * no defaults. Every value is the one `blueprint_prefill` wrote, except Hermes' "origin" delivery: that is the chat a schedule was made
 * in, this form has none, and Hermes would then pick a messenger. It is the Beacon chat where Hermes lists it ([phone]), else Beacon.
 */
internal fun blueprintFormWords(card: BlueprintCard, phone: Boolean): Map<String, String> = buildMap {
    put("name", card.fill?.string("name")?.takeIf { it.isNotBlank() } ?: card.title)
    card.fill?.string("prompt")?.takeIf { it.isNotBlank() }?.let { put("prompt", it) }
    card.fill?.string("deliver")?.takeIf { it.isNotBlank() }?.let { put("deliver", if (it != "origin") it else if (phone) "phone" else "local") }
    card.fill?.optJSONArray("skills")?.strings()?.joinToString("\n")?.takeIf { it.isNotBlank() }?.let { put("skills", it) }
}

/** Hermes' suggested automations (cron/suggestions.py), which only the plugin can reach: Hermes has no web route for them. */
internal const val CRON_SUGGESTIONS_PATH = "/api/plugins/beacon/mobile/cron/suggestions"

/** One suggestion in Hermes' own words. Add creates it; Dismiss keeps Hermes from offering it again. */
internal data class CronSuggestion(val id: String, val title: String, val description: String)

internal fun cronSuggestions(answer: JSONObject?): List<CronSuggestion> {
    val rows: JSONArray = answer?.optJSONArray("suggestions") ?: return emptyList()
    return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.mapNotNull { row ->
        val id = row.string("id")
        val title = row.string("title").trim()
        if (id.isBlank() || title.isBlank()) null else CronSuggestion(id, title, row.string("description").trim())
    }
}
