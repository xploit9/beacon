package dev.hermes.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.supportedReasoningEffort
import dev.hermes.android.core.Scope
import dev.hermes.android.core.PersistentReasoningEffort
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import java.time.Instant
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONObject

/** The level's needle beside its word, and larger once the word has yielded and it shows the level alone. */
internal val ComposerNeedle = 12.dp
internal val ComposerNeedleAlone = 16.dp
/** The name's floor, and the 64dp a phone's chip may add to it (ChatScreen's chipMax): between them, the most the name may take. */
internal val ComposerNameFloor = 48.dp
internal val ComposerNameExtra = 64.dp
/** The chip's own edge. On a phone 2dp: with 3dp a 66dp name lost the level's word beside it for a third of a dp. */
private fun chipPad(compact: Boolean): Dp = if (compact) 2.dp else 8.dp
/** Added on both sides of the needle where the narrow chip's own gap would leave it touching the name: it then keeps the wide chip's gap. */
private fun needleSide(compact: Boolean): Dp = if (compact) 2.dp else 0.dp

private data class ReasoningDrag(val stops: List<String>, val index: Int, val provider: String)

@Composable
internal fun ComposerModelMenu(
    vm: BeaconViewModel, scope: Scope?, model: String, provider: String, effort: String, facts: ReasoningFacts,
    enabled: Boolean, compact: Boolean, unknown: Boolean, loadFailed: Boolean,
    error: String, note: String, deferred: Boolean, ownModel: Boolean = model.isNotBlank(), modifier: Modifier = Modifier,
    planSpent: Int? = null, sessionId: String = vm.chat.value.sessionId, modelId: String = model, effectiveProvider: String = provider,
) {
    val client = vm.client
    // 545: one stop per offered level, so the slider and the chip never give two levels one stop.
    val offered = remember(facts) { reasoningLevelStops(facts.options, facts.declared, facts.canDisable) }
    var open by rememberSaveable(client, scope, sessionId, modelId) { mutableStateOf(false) }
    // The list under the finger stays fixed until release.
    var drag by remember(client, scope, sessionId, modelId) { mutableStateOf<ReasoningDrag?>(null) }
    var sliderEpoch by remember(client, scope, sessionId, modelId) { mutableIntStateOf(0) }
    fun ReasoningDrag.matchesProvider() = this.provider.isBlank() || effectiveProvider.isBlank() || this.provider == effectiveProvider
    val held = drag?.takeIf { it.matchesProvider() }
    LaunchedEffect(effectiveProvider) {
        drag?.let { pick ->
            if (!pick.matchesProvider()) {
                drag = null
                sliderEpoch++
            } else if (pick.provider.isBlank()) drag = pick.copy(provider = effectiveProvider)
        }
    }
    val stops = held?.stops ?: offered
    val effortStop = reasoningStopIndex(stops, effort)
    // A saved level this model does not offer stands at the stop Hermes really sends; nothing is written until the finger moves it.
    val current = when {
        effort.isBlank() -> 0
        effortStop >= 0 -> effortStop
        stops.isNotEmpty() -> reasoningStopIndex(stops, supportedReasoningEffort(effort, stops))
        else -> -1
    }
    val automatic = facts.known && stops.isEmpty()
    val maxLevel = if (PersistentReasoningEffort in stops || effort == PersistentReasoningEffort) MaxReasoningMeterLevel else MaxReasoningMeterLevel - 1
    val shownEffort = held?.let { it.stops[it.index] } ?: effort
    val effortText = if (shownEffort.isBlank()) "" else uiText(reasoningLevelLabel(shownEffort))
    val reasoningLabel = uiText("Reasoning effort")
    val settingsLabel = uiText("Choose model and reasoning options")
    val deferredHint = if (deferred) uiText("Next reply") else ""
    val description = listOf(model, effortText).filter(String::isNotBlank).joinToString(", ").ifBlank { settingsLabel }
    // 233: a plan running out puts its number where the level word stands, red as in the picker; TalkBack hears the sentence.
    val chipLevel = planSpent?.let { "$it%" } ?: effortText
    val spentText = planSpent?.let { uiText("{0}% used").replace("{0}", "$it") }.orEmpty()
    val colors = MaterialTheme.colorScheme
    val motion = rememberNativeMotionEnabled()
    val accent by animateColorAsState(if (stops.size > 1 && shownEffort == stops.last()) colors.primary else colors.onSurfaceVariant,
        if (motion) tween(BeaconMotion.Standard) else snap(), label = "effort-level")

    // As in the full sheet: a chat just opened can name its provider while the menu is open, and its choices are asked for again for that pair.
    if (open) LaunchedEffect(sessionId, modelId, provider) { vm.loadComposerReasoning(force = false) }
    val scene = LocalChatSceneHandoff.current
    BoxWithConstraints(modifier.onPlaced { scene?.modelChip = it }) {
        // A narrow chip gives up its arrow first and then the level's word; the needle stays and shows the level. The ring yields last (ChatScreen).
        // 1225: the name comes first — the arrow stands only while the whole name fits beside word and arrow, and the word only while the
        // whole name fits beside it; the name is shortened after both. A plan's number in the word's place is worth more than the name's
        // last letters, so with planSpent the arrow and the word keep today's rule.
        val needle = if (effortText.isBlank()) 0.dp else ComposerNeedle
        val fullFloor = rememberComposerModelChipFloor(model, chipLevel, compact, needle, wholeName = planSpent == null)
        val wordFloor = rememberComposerModelChipFloor(model, chipLevel, compact, needle, arrow = false, wholeName = planSpent == null)
        val arrowFits = model.isBlank() && chipLevel.isBlank() || maxWidth >= fullFloor
        val wordFits = arrowFits || maxWidth >= wordFloor
        Row(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(BeaconCorners.Card))
            .combinedClickable(enabled = enabled, role = Role.Button, onLongClickLabel = reasoningLabel,
                onLongClick = { vm.openCatalog("Reasoning") }) {
                if (vm.client === client && vm.authenticatedScope() == scope) open = true
            }.semantics(mergeDescendants = true) {
                contentDescription = description
                stateDescription = listOf(spentText, deferredHint, error).filter(String::isNotBlank).joinToString(", ")
            }.padding(horizontal = chipPad(compact)).testTag("composer-model-effort"),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (model.isNotBlank()) Text(chipModelName(model), Modifier.weight(2f, fill = false).widthIn(min = ComposerNameFloor), maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium, color = if (planSpent != null) colors.error else colors.primary)
            if (effortText.isNotBlank()) EffortNeedle(reasoningMeterLevel(shownEffort), maxLevel, accent, motion, if (wordFits) ComposerNeedle else ComposerNeedleAlone, needleSide(compact))
            if (chipLevel.isNotBlank() && wordFits) Text(chipLevel, Modifier.widthIn(min = 24.dp)
                .testTag("composer-model-effort-label"), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall, color = if (planSpent != null) colors.error else accent)
            if (arrowFits) Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp).testTag("composer-model-arrow"), tint = colors.primary)
        }
        GlassDropdownMenu(open && enabled, { open = false; drag = null },
            Modifier.widthIn(min = 224.dp, max = 304.dp).heightIn(max = 290.dp).testTag("composer-model-menu")) {
            DropdownMenuItem(text = { Column {
                Text(uiText("Model & provider"))
                if (model.isNotBlank()) Text(model, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                if (spentText.isNotBlank()) Text(spentText, Modifier.testTag("composer-plan-spent"), style = MaterialTheme.typography.bodySmall, color = colors.error)
            } }, onClick = {
                open = false
                drag = null
                if (vm.client === client && vm.authenticatedScope() == scope) vm.openCatalog("Model & provider")
            }, trailingIcon = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) },
                modifier = Modifier.testTag("composer-choose-model"))
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
                Text(reasoningLabel, style = MaterialTheme.typography.labelLarge)
                // Once it waits for its choices, the largest answer holds the place until it closes: the menu stands on the message box, so a card that grows moves its first row.
                var waited by remember { mutableStateOf(false) }
                if (!loadFailed && !automatic && !unknown && stops.isEmpty() && (ownModel || effort.isBlank())) waited = true
                Box {
                    if (waited) Column(Modifier.alpha(0f).clearAndSetSemantics {}) { Text("", style = MaterialTheme.typography.bodyMedium); Slider(0f, {}, enabled = false) }
                    Column {
                        when {
                            loadFailed && stops.isEmpty() -> DropdownMenuItem({ Text(uiText("Couldn't load reasoning")) }, { vm.loadComposerReasoning() },
                                modifier = Modifier.testTag("composer-effort-retry"))
                            automatic || (unknown && stops.isEmpty()) -> Text(uiText(if (automatic) "This model manages reasoning automatically." else "No reasoning choices are available."),
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            held == null && effortStop < 0 && effort.isNotBlank() && stops.isNotEmpty() && (current < 0 || stops.size == 1) ->
                                Text(effortText, color = accent, style = MaterialTheme.typography.bodyMedium)
                            stops.size == 1 -> Text(uiText(reasoningLevelLabel(stops.single())), style = MaterialTheme.typography.bodyMedium)
                            stops.size > 1 -> {
                                Text(effortText, color = accent, style = MaterialTheme.typography.bodyMedium)
                                key(sliderEpoch) {
                                    Slider(value = (held?.index ?: current).toFloat(), colors = beaconSliderColors(),
                                        onValueChange = {
                                            val picking = drag
                                            if (picking?.matchesProvider() != false) {
                                                val route = picking?.provider.orEmpty().ifBlank { effectiveProvider }
                                                drag = ReasoningDrag(stops, it.roundToInt().coerceIn(stops.indices), route)
                                            }
                                        },
                                        onValueChangeFinished = {
                                            val pick = drag?.takeIf { it.matchesProvider() }
                                            val choice = pick?.let { it.stops[it.index] }
                                            // Back at the stop it stood on is no choice: a saved level this model does not offer stays saved.
                                            if (choice != null && (effort.isBlank() || pick.index != current) && vm.client === client && vm.authenticatedScope() == scope) {
                                                val chat = vm.chat.value
                                                val currentModel = chat.raw.string("model")
                                                val currentProvider = chat.raw.string("model_provider")
                                                if (chat.sessionId == sessionId && (currentModel.isBlank() || currentModel == modelId) &&
                                                    (currentProvider.isBlank() || currentProvider == provider || currentProvider == effectiveProvider))
                                                    vm.setReasoning(choice)
                                            }
                                            drag = null
                                        }, valueRange = 0f..stops.lastIndex.toFloat(), steps = stops.size - 2,
                                        modifier = Modifier.testTag("composer-effort-slider").semantics { contentDescription = reasoningLabel; stateDescription = effortText })
                                }
                            }
                            // A chat without its own model is answered with its level only; a chat with one keeps Working... while its choices load.
                            ownModel && effort.isNotBlank() -> {
                                Text(effortText, color = accent, style = MaterialTheme.typography.bodyMedium)
                                Text(uiText("Working..."), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                            effort.isNotBlank() -> Text(effortText, color = accent, style = MaterialTheme.typography.bodyMedium)
                            else -> Text(uiText("Working..."), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                }
                if (note.isNotBlank()) Text(uiText(note), Modifier.testTag("composer-model-note"), style = MaterialTheme.typography.bodySmall)
                if (deferredHint.isNotBlank()) Text(deferredHint, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** 60: the reasoning level as a gauge needle, from the left (none) over the top to the right (the most). */
@Composable private fun EffortNeedle(level: Int, maxLevel: Int, color: Color, motion: Boolean, size: Dp, side: Dp) {
    val turn by animateFloatAsState(level.toFloat() / maxLevel, if (motion) tween(BeaconMotion.Standard) else snap(), label = "effort-needle")
    Canvas(Modifier.padding(horizontal = side).size(size).testTag("composer-effort-needle:$level")) {
        val line = this.size.width / 8f
        val centre = Offset(this.size.width / 2f, this.size.height * .72f)
        val radius = this.size.width / 2f - line / 2f
        drawArc(color.copy(alpha = .5f), 180f, 180f, false, Offset(centre.x - radius, centre.y - radius),
            androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f), style = Stroke(line, cap = StrokeCap.Round))
        val angle = PI * (1 + turn)
        drawLine(color, centre, Offset(centre.x + radius * .85f * cos(angle).toFloat(), centre.y + radius * .85f * sin(angle).toFloat()), line, StrokeCap.Round)
    }
}

/** The kept model list's row for [model] under [provider]; a blank provider is Hermes' own default. */
internal fun pickerProviderGroup(catalog: JSONObject?, provider: String, model: String): JSONObject? {
    val groups = catalog?.rows("groups").orEmpty()
    val slug = currentPickerProvider(groups, provider.ifBlank { catalog?.string("provider").orEmpty() }, model)
    return groups.firstOrNull { slug.isNotBlank() && it.string("provider_id") == slug }
}

/** What the kept model list says [model] offers, the same row the model page reads its levels from (522). */
internal fun pickerModelCapabilities(catalog: JSONObject?, provider: String, model: String): JSONObject? =
    modelReasoningInventory(pickerProviderGroup(catalog, provider, model), model)

internal fun modelReasoningInventory(group: JSONObject?, model: String): JSONObject? =
    group?.optJSONObject("capabilities")?.optJSONObject(model)

/** 233: what the plan behind [provider] has spent, only once it is running out; a blank provider is Hermes' own default. */
internal fun composerPlanSpent(catalog: JSONObject?, provider: String, model: String = "", now: Instant = Instant.now()): Int? {
    val group = pickerProviderGroup(catalog, provider, model) ?: return null
    // APP-12: the chip is a live figure or nothing; a kept reading (its asOf) never becomes a ring around the model name.
    return pickerUsage(group, now)?.takeIf { it.asOf.isBlank() }?.usedPercent?.takeIf { it >= 80 }
}

/**
 * The room the model chip needs to keep the name's floor, the [needle], the whole reasoning label and, with [arrow], its menu arrow at
 * this text size. With [wholeName] the name asks for its own measured width, up to the [ComposerNameFloor] + [ComposerNameExtra] a phone's
 * chip may give it (a longer name asks no more); without it for 48dp, which is the ring's question and a plan's number.
 * The name yields the remaining space; the label and arrow keep their measured width.
 */
@Composable
internal fun rememberComposerModelChipFloor(model: String, level: String, compact: Boolean, needle: Dp, arrow: Boolean = true,
    wholeName: Boolean = false): Dp {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val effortStyle = MaterialTheme.typography.labelSmall
    val levelWidth = remember(level, density, effortStyle) {
        if (level.isBlank()) 0.dp
        else with(density) { measurer.measure(level, effortStyle, maxLines = 1, softWrap = false).size.width.toDp() }
    }
    // 1225: the name is drawn in the chip's own style, one line and cut where it must be, so that is what the arrow and the word ask for.
    val nameStyle = MaterialTheme.typography.labelMedium
    val nameRoom = if (!wholeName) ComposerNameFloor else remember(model, density, nameStyle) {
        with(density) { measurer.measure(chipModelName(model), nameStyle, maxLines = 1, softWrap = false).size.width.toDp() }
            .coerceAtMost(ComposerNameFloor + ComposerNameExtra)
    }
    val gap = if (compact) 2.dp else 4.dp
    val parts = listOf(model.isNotBlank(), needle > 0.dp, level.isNotBlank(), arrow).count { it }
    val needleRoom = if (needle > 0.dp) needle + needleSide(compact) * 2f else 0.dp
    return chipPad(compact) * 2f + (if (model.isNotBlank()) nameRoom else 0.dp) + needleRoom + levelWidth + (if (arrow) 16.dp else 0.dp) + gap * (parts - 1).coerceAtLeast(0).toFloat()
}
