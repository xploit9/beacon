package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.ChatPlan
import dev.hermes.android.Message
import dev.hermes.android.core.GOAL_CHECKED_LABEL
import dev.hermes.android.core.GOAL_CONTINUED_LABEL
import dev.hermes.android.core.automaticTurnText
import dev.hermes.android.core.string
import dev.hermes.android.goalElapsedSeconds
import dev.hermes.android.phone.isolateBidi
import dev.hermes.android.planTodos
import org.json.JSONObject

private const val JUDGED = "judged unachievable: "
/** Hermes 1.1.0 paused the goal for something only the owner can do or say, and its reason names that. */
private val WAITS_FOR_OWNER = Regex("^(?:waiting on you|still blocked after \\d+ checks): ")
private val PAUSE_REASONS = listOf(
    "turn budget exhausted" to "All turns used",
    "judge API unreachable" to "The goal checker couldn't be reached",
    "judge model returned unparseable output" to "The goal checker gave no clear answer",
    "quality gates not run" to "Its checks couldn't run",
    "quality gate exhausted" to "A check still fails",
    "context compression exhausted" to "The chat got too long",
    "Interrupted by user" to "Paused when you stepped in",
)

/**
 * Why Hermes paused the goal, in the owner's words, matched by the fixed start of what Hermes writes (hermes_cli/goals.py,
 * tui_gateway/prompt_turn.py). The owner's own pause and any other string say nothing.
 */
internal fun goalPauseReason(raw: String, words: (String) -> String): String? {
    val waits = WAITS_FOR_OWNER.find(raw)
    if (waits == null && !raw.startsWith(JUDGED)) return PAUSE_REASONS.firstOrNull { raw.startsWith(it.first) }?.let { words(it.second) }
    // The judge model's own sentence: plain text, one paragraph, ordered by its own script.
    val said = raw.removePrefix(waits?.value ?: JUDGED).replace(Regex("\\s+"), " ").trim()
    // The goal's label says that it waits for the owner, so what it waits for stands alone, and whole.
    if (waits != null) return said.takeIf(String::isNotEmpty)?.let(::isolateBidi)
    val cut = if (said.length > 200) said.take(200).dropLastWhile(Char::isHighSurrogate) + "\u2026" else said
    return words("Judged impossible") + if (cut.isEmpty()) "" else ": " + isolateBidi(cut)
}

@Composable
internal fun GoalCompletionLine(goal: JSONObject) {
    val elapsed = goalElapsedSeconds(goal)
    val turns = goal.optInt("turns_used", 0)
    val title = uiText("Goal achieved")
    val metric = elapsed?.let(::agoSeconds)?.let { uiText(agoFigure(it)).replace("{0}", it.count.toString()) }
        ?: if (turns > 0) uiText("{0} turns").replace("{0}", turns.toString()) else ""
    Row(Modifier.testTag("goal-completion"), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.CheckCircle, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
        Text(if (metric.isBlank()) title else joinDots(title, metric), style = MaterialTheme.typography.labelMedium)
    }
}

/** Hermes' own goal, loop or heartbeat turn: one quiet event line, never an owner bubble. */
@Composable
internal fun AutomaticTurnLine(message: Message) {
    val label = automaticTurnText(message.text, uiTextLookup())
    val icon = when {
        message.text == GOAL_CONTINUED_LABEL || message.text == GOAL_CHECKED_LABEL -> Icons.Rounded.Flag
        message.text.startsWith("Loop") -> Icons.Rounded.Repeat
        else -> Icons.Rounded.MonitorHeart
    }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp).testTag("automatic-turn:${message.id}"),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
        Text(label, Modifier.testTag("automatic-turn-label:${message.id}"), style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionPlanBlock(
    plan: ChatPlan,
    controlsEnabled: Boolean = true,
    busy: Boolean = false,
    notice: String = "",
    onControl: (String) -> Unit = {},
    onEdit: (String) -> Unit = {},
    showCompletion: Boolean = true,
) {
    val goal = plan.goal
    val status = goal?.string("status")
    val active = goal?.takeIf { status == "active" || status == "paused" }
    val completed = goal?.takeIf { status == "done" && showCompletion }
    val steps = remember(plan.todos) { planTodos(plan) }
    if (active == null && completed == null && steps.isEmpty() && notice.isBlank()) return
    var details by remember { mutableStateOf(false) }
    val paused = status == "paused"
    val statusLabel = when {
        paused -> if (WAITS_FOR_OWNER.containsMatchIn(goal.string("paused_reason"))) "Waiting for you" else "Goal paused"
        active?.has("wait_barrier") == true -> "Goal waiting"
        else -> "Pursuing goal"
    }
    val title = active?.string("title").orEmpty()
    val budget = active?.optInt("max_turns") ?: 0
    val turns = active?.optInt("turns_used") ?: 0
    val progress = uiText("{0} of {1}").replace("{0}", steps.count { it.status == "completed" }.toString())
        .replace("{1}", steps.size.toString())
    val canAct = controlsEnabled && !busy
    // Since the goal's start; a pause holds the figure on screen. Hermes keeps no pause time, so a chat opened paused shows none.
    val running = status == "active"
    val started = active?.optDouble("created_at")?.takeIf { it > 0 }?.toLong()
    val elapsed = rememberRunningSeconds(started, running)
    val toggle = if (paused) "resume" else "pause"
    val toggleLabel = if (paused) "Resume goal" else "Pause goal"
    val toggleIcon = if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause

    val body: @Composable () -> Unit = {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val inlineActions = maxWidth >= 500.dp
            // At large text only the goal's own words fit beside the buttons; a tap shows the rest.
            val wordsOnly = !inlineActions && isLargeText(LocalDensity.current.fontScale)
            Column {
                if (active != null || completed != null || steps.isNotEmpty()) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (active != null) {
                        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable { details = true },
                            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Flag, if (wordsOnly) uiText(statusLabel) else null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                            if (!wordsOnly) Text(uiText(statusLabel), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            Text(title, Modifier.weight(1f).testTag("chat-plan-goal"), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (budget > 0 && !wordsOnly) Text("$turns/$budget", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                            if (!wordsOnly) GoalElapsed(elapsed, "goal-elapsed")
                        }
                    } else if (completed != null) {
                        Column(Modifier.weight(1f)) { GoalCompletionLine(completed) }
                    }
                    if (steps.isNotEmpty()) {
                        Text(progress, Modifier.heightIn(min = 48.dp).clickable { details = true }
                            .padding(horizontal = 10.dp, vertical = 15.dp).testTag("goal-plan-count"),
                            style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                    if (active != null) {
                        IconButton({ onControl(toggle) }, enabled = canAct, modifier = Modifier.testTag("goal-$toggle")) {
                            Icon(toggleIcon, uiText(toggleLabel))
                        }
                        if (inlineActions) IconButton({ onEdit(title) }, enabled = canAct, modifier = Modifier.testTag("goal-edit")) {
                            Icon(Icons.Rounded.Edit, uiText("Edit goal"))
                        }
                    }
                    if (active != null) {
                        IconButton({ onControl("clear"); details = false }, enabled = canAct, modifier = Modifier.testTag("goal-clear")) {
                            Icon(Icons.Rounded.Close, uiText("Clear goal"))
                        }
                    }
                }
                if (notice.isNotBlank()) Text(uiText(notice), Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("goal-notice"), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (details && (active != null || steps.isNotEmpty())) {
                ModalBottomSheet(onDismissRequest = { details = false }) {
                    DialogEscapeHandler(onDismiss = { details = false })
                    Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(uiText(if (active != null) statusLabel else "Plan"), Modifier.weight(1f),
                                style = MaterialTheme.typography.titleLarge)
                            IconButton({ details = false }, modifier = Modifier.testTag("goal-close-details")) {
                                Icon(Icons.Rounded.Close, uiText("Close"))
                            }
                        }
                        if (active != null) {
                            Text(title, Modifier.testTag("goal-full-text"), style = MaterialTheme.typography.bodyMedium)
                            if (budget > 0) Text("$turns/$budget", style = MaterialTheme.typography.labelMedium)
                            if (paused) goalPauseReason(active.string("paused_reason"), uiTextLookup())?.let {
                                Text(it, Modifier.testTag("goal-pause-reason"), style = MaterialTheme.typography.bodySmall.contentDirection(),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            GoalElapsed(elapsed, "goal-detail-elapsed")
                            Row {
                                IconButton({ onControl(toggle) }, enabled = canAct, modifier = Modifier.testTag("goal-detail-$toggle")) {
                                    Icon(toggleIcon, uiText(toggleLabel))
                                }
                                IconButton({ onEdit(title); details = false }, enabled = canAct, modifier = Modifier.testTag("goal-detail-edit")) {
                                    Icon(Icons.Rounded.Edit, uiText("Edit goal"))
                                }
                            }
                        }
                        steps.forEach { step ->
                            val (icon, label) = when (step.status) {
                                "completed" -> Icons.Rounded.CheckCircle to "Completed"
                                "in_progress" -> Icons.Rounded.Schedule to "In progress"
                                "cancelled" -> Icons.Rounded.RemoveCircleOutline to "Cancelled"
                                else -> Icons.Rounded.RadioButtonUnchecked to "Pending"
                            }
                            Row(Modifier.fillMaxWidth().padding(start = if (step.parent.isBlank()) 0.dp else 16.dp)
                                .testTag("chat-plan-todo"), horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(icon, uiText(label), Modifier.size(17.dp), tint = MaterialTheme.colorScheme.primary)
                                Text(step.content, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }
    }
    StatusStackCard(Modifier.fillMaxWidth().testTag("chat-plan")) { body() }
}

/** The goal's time so far; it alone is redrawn as the seconds pass. */
@Composable private fun GoalElapsed(seconds: State<Long?>, tag: String) {
    val shown = seconds.value ?: return
    Text(formatCallDuration(shown), Modifier.testTag(tag), style = MaterialTheme.typography.labelSmall, maxLines = 1)
}

/** The one glass/surface frame for cards in the composer status stack. */
@Composable internal fun StatusStackCard(modifier: Modifier = Modifier.fillMaxWidth(), content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(topStart = BeaconCorners.Card, topEnd = BeaconCorners.Card, bottomStart = 5.dp, bottomEnd = 5.dp)
    if (LocalGlassEnabled.current) GlassPanel(modifier, GlassMaterial.Regular, shape) { content() }
    else Surface(modifier, color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = shape) { content() }
}
