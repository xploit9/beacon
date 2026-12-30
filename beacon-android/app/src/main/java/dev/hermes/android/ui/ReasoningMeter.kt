@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.HermesReasoningLevels
import dev.hermes.android.core.PersistentReasoningEffort
import dev.hermes.android.core.strings
import org.json.JSONObject

internal data class ReasoningFacts(
    val options: List<String> = emptyList(),
    val value: String = "",
    val known: Boolean = false,
    val declared: Boolean? = null,
    val canDisable: Boolean? = null,
)

internal const val MaxReasoningMeterLevel = 8

internal fun reasoningFacts(row: JSONObject?, inventory: JSONObject? = null): ReasoningFacts {
    val declaredOptions = inventory?.optJSONArray("reasoning_efforts")
    val options = (declaredOptions ?: row?.optJSONArray("options"))?.strings().orEmpty().filter(String::isNotBlank)
    val persistentOffered = inventory?.opt("persistent_reasoning") == true && inventory.opt("reasoning") != false
    val offered = when {
        persistentOffered && declaredOptions == null && options.isEmpty() -> HermesReasoningLevels - setOf("minimal", "ultra")
        persistentOffered && declaredOptions == null && PersistentReasoningEffort !in options -> options + PersistentReasoningEffort
        !persistentOffered && (inventory?.has("persistent_reasoning") == true || inventory?.opt("reasoning") == false) -> options - PersistentReasoningEffort
        else -> options
    }
    fun flag(key: String): Boolean? = if (row?.has(key) == true && !row.isNull(key)) row.optBoolean(key) else null
    return ReasoningFacts(
        options = offered,
        value = row?.optString("value", "").orEmpty(),
        known = declaredOptions != null || persistentOffered || row?.optBoolean("known", false) == true,
        declared = if (declaredOptions != null || persistentOffered) true else flag("reasoning_efforts_declared"),
        canDisable = (inventory?.opt("can_disable_reasoning") as? Boolean) ?: flag("can_disable_reasoning"),
    )
}

internal fun reasoningMeterLevel(effort: String): Int =
    HermesReasoningLevels.indexOf(effort.trim().lowercase()).coerceAtLeast(0)

internal fun reasoningShowsOff(options: List<String>, canDisable: Boolean?): Boolean = when (canDisable) {
    false -> false
    true -> true
    null -> options.any { it.trim().equals("none", ignoreCase = true) }
}

/** 545: the levels a model offers, one stop per level in Hermes' order — Off first when reasoning can be switched off. */
internal fun reasoningLevelStops(options: List<String>, declared: Boolean?, canDisable: Boolean?): List<String> {
    val offered = options.map { it.trim().lowercase() }.filter(String::isNotBlank).toSet()
    val levels = if (declared == false) emptyList() else HermesReasoningLevels.filter { it != "none" && it in offered }
    return (if (reasoningShowsOff(options, canDisable)) listOf("none") else emptyList()) + levels
}

/** Which of [stops] a level sits on; -1 when this model offers no such level. */
internal fun reasoningStopIndex(stops: List<String>, present: String): Int {
    val level = present.trim()
    return stops.indexOfFirst { it.equals(level, ignoreCase = true) }
}

/** 522: the chat's own answer once it names the model's levels; until it arrives, the levels the kept model list names stand in, and a row that names none says nothing. */
internal fun composerReasoningFacts(answer: JSONObject?, kept: JSONObject?): ReasoningFacts =
    if (answer?.optBoolean("known") == true || (answer?.optJSONArray("options")?.length() ?: 0) > 0) {
        val legacyPersistent = kept?.takeIf { it.opt("persistent_reasoning") == true && !it.has("reasoning_efforts") &&
            answer?.has("reasoning_efforts_declared") == false }
        reasoningFacts(answer, legacyPersistent)
    } else reasoningFacts(answer, kept?.takeIf { it.has("reasoning_efforts") || it.has("persistent_reasoning") })

@Composable
internal fun ReasoningMeter(level: Int, modifier: Modifier = Modifier, mini: Boolean = false, persistent: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val motion = rememberNativeMotionEnabled()
    val count = if (persistent) MaxReasoningMeterLevel else MaxReasoningMeterLevel - 1
    val step = if (mini) 2 else 3
    val accent = scheme.primary
    val separator = scheme.outlineVariant.copy(alpha = .65f)
    Row(modifier.height(((count + 1) * step).dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(if (mini) 2.dp else 3.dp)) {
        repeat(count) { index ->
            val fill by animateColorAsState(
                targetValue = if (index < level) accent else separator,
                animationSpec = if (motion) tween(durationMillis = BeaconMotion.Quick, delayMillis = index * 30) else snap(),
                label = "reasoning-bar-$index",
            )
            Box(Modifier.width(if (mini) 2.dp else 3.dp).height(((index + 2) * step).dp).clip(RoundedCornerShape(1.dp)).background(fill))
        }
    }
}

@Composable
internal fun ReasoningDepthCards(stops: List<String>, selected: String, onPick: (String) -> Unit) {
    val at = reasoningStopIndex(stops, selected)
    val persistent = PersistentReasoningEffort in stops
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        stops.forEachIndexed { index, effort ->
            ReasoningDepthCard(effort, uiText(reasoningLevelLabel(effort)), index == at, persistent) { if (index != at) onPick(effort) }
        }
    }
}

@Composable
private fun ReasoningDepthCard(
    effort: String,
    label: String,
    selected: Boolean,
    persistent: Boolean,
    onPick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(BeaconCorners.Card)
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onPick)
            .testTag("reasoning-level:$effort"),
        shape = shape,
        color = if (selected) scheme.primaryContainer.copy(alpha = .35f) else scheme.surfaceContainerHigh.copy(alpha = .6f),
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) scheme.primary else scheme.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ReasoningMeter(reasoningMeterLevel(effort), Modifier.testTag("reasoning-depth:$effort"), persistent = persistent)
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (selected) Icon(Icons.Rounded.CheckCircle, null, Modifier.size(18.dp), tint = scheme.primary)
        }
    }
}
