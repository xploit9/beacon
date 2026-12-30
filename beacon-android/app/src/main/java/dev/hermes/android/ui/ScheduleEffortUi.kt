package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.hermes.android.core.*
import dev.hermes.android.tasks.ScheduleEffortOption
import dev.hermes.android.tasks.scheduleEffortOptions
import dev.hermes.android.tasks.scheduleModelPick
import org.json.JSONObject

/** The effort menu's own readable words, translated once for the editor and the card. */
internal class ScheduleEffortWords(
    val sameAsChat: String = "Same as chat",
    val unavailable: String = "Unavailable",
    val unavailableTemplate: String = "{0} ({1})",
    val level: (String) -> String = ::reasoningLevelLabel,
)

@Composable internal fun rememberScheduleEffortWords(): ScheduleEffortWords {
    val words = uiTextLookup()
    return remember(words) { ScheduleEffortWords(words("Same as chat"), words("Unavailable"), words("{0} ({1})")) { words(reasoningLevelLabel(it)) } }
}

internal class ScheduleEffortFieldOptions(
    val offered: List<ScheduleEffortOption>,
    val options: List<String>,
    val labels: Map<String, String>,
    val selected: String,
)

internal fun effortReadableLabel(effort: String, words: ScheduleEffortWords): String =
    if (effort.isBlank()) words.sameAsChat else words.level(effort.trim())

/** Builds the Effort drop-down for the current Model value; a chosen level not offered there stays visible and marked. */
internal fun scheduleEffortFieldOptions(
    models: JSONObject?,
    modelChoice: String,
    currentEffort: String,
    words: ScheduleEffortWords,
): ScheduleEffortFieldOptions {
    val (provider, model) = scheduleModelPick(modelChoice)
    val offered = scheduleEffortOptions(models, provider, model, currentEffort)
    val labels = offered.associate { option ->
        val readable = effortReadableLabel(option.id, words)
        option.id to if (option.offered) readable else words.unavailableTemplate.replace("{0}", readable).replace("{1}", words.unavailable)
    }
    return ScheduleEffortFieldOptions(offered, offered.map { it.id }, labels, currentEffort.trim().lowercase())
}

internal fun schedulePinnedModelLabel(models: JSONObject?, provider: String, model: String, unavailable: String): String {
    if (model.isBlank()) return ""
    // Before the profile's model list arrives there is no label yet, so the pinned id shows alone rather than reading "Unavailable".
    val inventory = models ?: return model
    val wantedProvider = provider.trim()
    val label = inventory.rows("groups").firstNotNullOfOrNull { group ->
        val providerId = group.string("provider_id").ifBlank { group.string("provider") }
        val aliases = (group.opt("aliases") as? org.json.JSONArray)?.strings().orEmpty()
        if (wantedProvider.isBlank() || providerId == wantedProvider || wantedProvider in aliases) {
            group.rows("models").firstOrNull { it.string("id") == model }?.let { row ->
                row.string("label").ifBlank { row.string("name") }.ifBlank { model }
            }
        } else null
    }
    return label ?: "$model ($unavailable)"
}

/** The pinned model and effort words on a schedule card: only what is pinned, readable, and separated when both are set. */
internal fun schedulePinnedSummary(
    models: JSONObject?,
    provider: String,
    model: String,
    effort: String,
    words: ScheduleEffortWords,
): String = listOf(
    schedulePinnedModelLabel(models, provider, model, words.unavailable),
    effort.trim().takeIf(String::isNotBlank)?.let { effortReadableLabel(it, words) }.orEmpty(),
).filter(String::isNotBlank).joinDots()
