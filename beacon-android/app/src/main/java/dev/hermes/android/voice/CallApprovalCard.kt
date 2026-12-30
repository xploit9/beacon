package dev.hermes.android.voice

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.hermes.android.PROMPT_PROMOTED_AT
import dev.hermes.android.PromptGuard
import dev.hermes.android.PromptSettle
import dev.hermes.android.assist.ContentDirection
import dev.hermes.android.core.json
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.ui.GoldThread
import dev.hermes.android.ui.PhoneRequestPreviewView
import dev.hermes.android.ui.codeDirection
import dev.hermes.android.ui.promptSettle
import dev.hermes.android.ui.rememberBeaconHaptics
import dev.hermes.android.ui.rememberPromptGuard
import dev.hermes.android.ui.settled
import dev.hermes.android.ui.uiText
import dev.hermes.android.ui.verticalScrollFade
import dev.hermes.android.ui.widestLabelWidth

/** When the owner last answered a call's card, the app's or the overlay's ([CallController.decideTool]), or Hermes that answer, on the phone's clock. */
@Volatile internal var callCardAnsweredAt = 0L

/**
 * Whether the card of [requestId] waits a moment before it is answered: it took another one's place, or came up right after the owner's last answer.
 * That answer's tap, repeated, must not answer it unread.
 */
@Composable internal fun rememberCallCardGuard(requestId: String): Boolean {
    val first = remember { requestId }
    return rememberPromptGuard(remember(requestId) {
        val now = SystemClock.elapsedRealtime()
        if (requestId == first && now - callCardAnsweredAt >= PromptGuard.windowMs) json() else json(PROMPT_PROMOTED_AT to now)
    })
}

/**
 * The one approval card the app's call dialog and the assistant overlay draw: what the request says (title, lines, details only
 * when the summary has more than it shows) and its answers. The host supplies the surface and the height cap. The action's own line
 * always stands over the answers: nobody allows what is not on screen. The rest of the request scrolls between them under a fade. Short of
 * room for the text size the heading goes first, then the gaps, and "Always allow" goes in behind the words that scroll, where the details
 * are open. Only where not even the answers fit do they scroll too, each at its own size. On a card too narrow for three buttons side by
 * side (its text size counts) Details is an arrow beside the action, on one too narrow for the shares of two Deny is as wide as its word.
 */
@Composable
internal fun CallApprovalCardContent(approval: CallToolApproval, unreachable: Boolean, onDecision: (String) -> Unit,
    prefix: String, buttonPrefix: String, modifier: Modifier = Modifier) {
    val haptics = rememberBeaconHaptics()
    // The chat cards' own two guards: a tap counts only once the answers have stood still, and a request that has just come up may have to wait.
    // The card comes up over the screen, under a finger that may be on its way to something else: that is a move too.
    val settle = remember { PromptSettle().apply { placed(0f, 0f, 0, 0, SystemClock.elapsedRealtime()) } }
    val settled = settle.settled()
    val ready = !rememberCallCardGuard(approval.requestId) && !approval.busy
    val summary = remember(approval.toolName, approval.arguments, approval.appLabel, approval.phone) { callToolApprovalSummary(approval) }
    val more = summary.hasDetails && !summary.allArgumentsShown
    // What the lines leave out is on screen from the start, unless the agent's own "For: …" line says it in words.
    var details by rememberSaveable(approval.requestId) { mutableStateOf(more && summary.purpose.isBlank()) }
    val scroll = key(approval.requestId) { rememberScrollState() }
    val fontScale = LocalDensity.current.fontScale
    val tight = PaddingValues(8.dp)
    val toggle = Modifier.semantics { traversalIndex = 2f }.testTag("$prefix-details-toggle")
    val toggleWord = uiText(if (details) "Hide details" else "Details")
    val always: @Composable () -> Unit = {
        if (approval.allowCall) TextButton(onClick = settled { haptics.allow(); onDecision("approve_call") }, enabled = ready,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("$buttonPrefix-allow-call")) { Text(uiText("Always allow during this call"), textAlign = TextAlign.Center) }
    }
    BoxWithConstraints(modifier) {
        val heading = maxHeight >= 230.dp * fontScale
        val low = maxHeight < 170.dp * fontScale
        // A long action can scroll in its own space without pushing the answers off the card.
        val action = if (low) Modifier.heightIn(max = minOf(maxHeight / 2, (maxHeight - 56.dp).coerceAtLeast(0.dp))).verticalScroll(key(approval.requestId) { rememberScrollState() }) else Modifier
        val gap = if (low) 0.dp else 4.dp
        val inner = maxWidth - 32.dp
        // Three side by side only where each longest word is whole in its share of the row.
        val words = widestLabelWidth(listOf("Details", "Hide details", "Deny", "Allow once").map { uiText(it) }, MaterialTheme.typography.labelLarge, wrap = true)
        val arrow = more && (inner - 12.dp) / 3.35f - 16.dp < words
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
        if (heading) Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Rounded.VerifiedUser, null, Modifier.size(20.dp))
            Text(uiText("Allow this action?"), Modifier.weight(1f).testTag("$prefix-heading"), style = MaterialTheme.typography.titleSmall)
        }
        Row(action.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = if (heading) 0.dp else 4.dp + gap), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(summary.title { uiText(it) }, Modifier.weight(1f, fill = false).testTag("$prefix-action"), style = MaterialTheme.typography.titleMedium.merge(ContentDirection))
            if (arrow && !low) IconButton({ details = !details }, toggle.size(48.dp)) { Icon(if (details) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, toggleWord) }
        }
        Column(Modifier.weight(1f, fill = false).testTag("$prefix-scroll").verticalScrollFade(scroll).verticalScroll(scroll).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            approval.phone?.let { PhoneRequestPreviewView(it.previewModel) }
            if (summary.purpose.isNotBlank()) Text(PhoneLine(uiText("For: {0}"), listOf(summary.purpose)).shown(),
                Modifier.testTag("$prefix-purpose"), style = MaterialTheme.typography.bodyMedium.merge(ContentDirection))
            if (summary.target.isNotBlank()) Text(approvalLine("", summary.target), Modifier.testTag("$prefix-target"), style = MaterialTheme.typography.bodyMedium.merge(ContentDirection))
            summary.fields.forEach { (key, value) ->
                Text(approvalLine(if (key.isBlank()) "" else uiText(key), value), Modifier.testTag("$prefix-fields"), style = MaterialTheme.typography.bodyMedium.merge(ContentDirection))
            }
            if (summary.preview.isNotBlank()) Text(approvalLine("", summary.preview), Modifier.fillMaxWidth().testTag("$prefix-preview"), style = MaterialTheme.typography.bodyMedium.merge(ContentDirection))
            if (more && (details || low)) SelectionContainer {
                Text(shownApprovalArguments(approval.arguments), Modifier.testTag("$prefix-details"),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace).codeDirection())
            }
            if (low) always()
        }
        Column(Modifier.promptSettle(settle).verticalScroll(key(approval.requestId) { rememberScrollState() }).padding(start = 16.dp, end = 16.dp, top = gap / 2, bottom = 4.dp + gap), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            approval.line(unreachable)?.let { Text(uiText(it), Modifier.testTag("$prefix-line"), color = MaterialTheme.colorScheme.error) }
            if (approval.showsProgress(unreachable)) GoldThread(true, Modifier.fillMaxWidth())
            // Screen readers go Allow once, Deny, Details, whatever their order on screen; the arrow, beside the action, follows the request's words.
            Row(Modifier.fillMaxWidth().semantics { isTraversalGroup = true }, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (more && !arrow && !low) TextButton({ details = !details }, toggle.weight(1f).heightIn(min = 48.dp), contentPadding = tight) { Text(toggleWord) }
                OutlinedButton(onClick = settled { haptics.deny(); onDecision("deny") }, enabled = ready, contentPadding = tight,
                    modifier = (if (inner < 240.dp * fontScale) Modifier else Modifier.weight(1f)).heightIn(min = 48.dp).semantics { traversalIndex = 1f }.testTag("$buttonPrefix-deny")) { Text(uiText("Deny"), textAlign = TextAlign.Center) }
                Button(onClick = settled { haptics.allow(); onDecision("approve") }, enabled = ready, contentPadding = tight,
                    modifier = Modifier.weight(1.35f).heightIn(min = 48.dp).semantics { traversalIndex = 0f }.testTag("$buttonPrefix-allow")) { Text(uiText("Allow once"), textAlign = TextAlign.Center) }
            }
            if (!low) always()
        }
        }
    }
}
