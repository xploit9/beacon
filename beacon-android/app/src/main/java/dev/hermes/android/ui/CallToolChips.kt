package dev.hermes.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.chipSubject
import dev.hermes.android.voice.chipTemplate
import dev.hermes.android.voice.chipText
import dev.hermes.android.voice.endedLabel
import kotlinx.coroutines.delay

private val ToolError = Color(0xffffb4ab)
internal val ToolAttention = Color(0xffffd180)
private val ToolFinished = setOf("completed", "failed", "denied", "expired", "cancelled", "uncertain")
internal const val CallToolFadeMillis = 6_000L

/** The state mark a finished tool chip wears: the choice belongs to the receipt, not to the status word alone. */
internal enum class CallToolEndBadge { Approval, Done, Attention, Error }

/**
 * The mark a finished receipt wears: Done only when its line can stand behind a result. A receipt whose line says "Not
 * confirmed" wears the attention mark instead (review Should 3).
 */
internal fun callToolEndBadge(receipt: CallToolReceipt): CallToolEndBadge = when (receipt.status) {
    "needs_approval" -> CallToolEndBadge.Approval
    "completed" -> if (receipt.hasResult) CallToolEndBadge.Done else CallToolEndBadge.Attention
    "submission_unconfirmed", "transferred" -> CallToolEndBadge.Attention
    else -> CallToolEndBadge.Error
}

/** The face of a call's tool: the kit's own glyph for its family, a running core while it works, and one state badge at the end. */
@Composable private fun CallToolMark(receipt: CallToolReceipt, motionEnabled: Boolean) {
    val family = HermesGlyphs.toolFamily(receipt.toolName)
    when {
        receipt.running -> BeaconDustCore(20.dp, Modifier.testTag("beacon-tool-running"), color = CallGoldBright)
        else -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(HermesGlyphs.tool(family), null, Modifier.size(20.dp).testTag("beacon-tool-face-${family.name.lowercase()}"), tint = CallGoldBright)
            val (badge, tint, tag) = when (callToolEndBadge(receipt)) {
                CallToolEndBadge.Approval -> Triple(Icons.Rounded.VerifiedUser, ToolAttention, "beacon-tool-badge-approval")
                CallToolEndBadge.Done -> Triple(Icons.Rounded.CheckCircle, CallGoldBright, "beacon-tool-badge-done")
                CallToolEndBadge.Attention -> Triple(Icons.Rounded.PendingActions, ToolAttention, "beacon-tool-badge-attention")
                CallToolEndBadge.Error -> Triple(Icons.Rounded.Error, ToolError, "beacon-tool-badge-error")
            }
            val pop = remember { Animatable(1f) }
            LaunchedEffect(receipt.status, motionEnabled) {
                if (motionEnabled) { pop.snapTo(.8f); pop.animateTo(1f, tween(BeaconMotion.Quick, easing = BeaconMotion.Enter)) } else pop.snapTo(1f)
            }
            Icon(badge, null, Modifier.size(16.dp).graphicsLayer { scaleX = pop.value; scaleY = pop.value }.testTag(tag), tint = tint)
        }
    }
}

/** One tool chip: the tool's glyph, a running core, its ending badge and its line. A finished chip opens the call's record. */
@Composable internal fun CallToolChip(
    receipt: CallToolReceipt,
    modifier: Modifier = Modifier,
    unreachable: Boolean = false,
    older: Boolean = false,
    motionEnabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    ended: Boolean = false,
) {
    val strings = uiTextLookup()
    val result = receipt.chipTemplate()?.takeIf { "{0}" in it && (ended || !receipt.phoneInUse) }
    val activity = when {
        result != null -> receipt.chipSubject(strings)
        ended -> receipt.endedLabel(strings)
        else -> receipt.chipText(unreachable, strings)
    } ?: return
    val open = onClick?.takeIf { ended || receipt.status in ToolFinished }
    Surface(
        modifier.widthIn(max = 620.dp).fillMaxWidth().alpha(if (older) .7f else 1f)
            .then(if (open != null) Modifier.clickable(role = Role.Button, onClick = open) else Modifier)
            .testTag("beacon-call-tool-chip"),
        shape = RoundedCornerShape(BeaconCorners.Card),
        color = CallSurfaceRaised,
        contentColor = CallText,
    ) {
        // The one place the call screen names the tool in use; the header says only the state.
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CallToolMark(receipt, motionEnabled)
            val label = Modifier.testTag("beacon-call-tool-status")
            val style = MaterialTheme.typography.labelLarge
            if (result == null) Text(activity, label, style = style, overflow = TextOverflow.Ellipsis, maxLines = if (older) 1 else 2)
            else BoxWithConstraints {
                // Shorten only the name. The translated outcome can wrap on either side of it.
                val measured = rememberTextMeasurer().measure(activity, style, overflow = TextOverflow.Ellipsis,
                    maxLines = 1, constraints = Constraints(maxWidth = constraints.maxWidth))
                val name = if (measured.isLineEllipsized(0)) activity.take(measured.getLineEnd(0, visibleEnd = true)) + "…" else activity
                val template = strings(result)
                val spoken = if (name == activity) label else label.semantics { text = AnnotatedString(template.replace("{0}", activity)) }
                Text(template.replace("{0}", name), spoken, style = style)
            }
        }
    }
}

/** Up to three tool chips, newest on top; older ones stay quieter on one line, and the stack fades 6 s after the last ended. */
@Composable internal fun CallToolStack(
    receipts: List<CallToolReceipt>,
    unreachable: Boolean,
    motionEnabled: Boolean,
    onOpen: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    fadeMillis: Long = CallToolFadeMillis,
) {
    val chips = receipts.filter { it.hasChip }.takeLast(3).reversed()
    val newest by rememberUpdatedState(chips.firstOrNull())
    val key = newest?.chipIdentity
    val working = chips.any { it.running || it.status == "needs_approval" }
    var visible by remember(key, working) { mutableStateOf(newest?.let { working || !it.faded } == true) }
    LaunchedEffect(key, working) {
        if (visible && !working && newest != null) {
            delay(fadeMillis)
            newest?.faded = true
            visible = false
        }
    }
    val stack: @Composable () -> Unit = {
        Column(modifier.fillMaxWidth().testTag("beacon-call-tool-stack"), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            chips.forEachIndexed { index, receipt ->
                CallToolChip(receipt, unreachable = unreachable, older = index > 0, motionEnabled = motionEnabled, onClick = onOpen)
            }
        }
    }
    AnimatedVisibility(
        visible = visible,
        enter = if (motionEnabled) fadeIn(tween(BeaconMotion.Standard, easing = BeaconMotion.StandardCurve)) else EnterTransition.None,
        exit = if (motionEnabled) fadeOut(tween(BeaconMotion.Standard, easing = BeaconMotion.StandardCurve)) else ExitTransition.None,
        label = "call-tool-stack",
    ) { stack() }
}

/**
 * Saved receipts stay on the call's row and ending card, after the live stack has faded: newest first like the live stack, and one
 * that did not plainly work before the ones that did, so the first three never hide it behind a success.
 */
internal fun endedReceiptChips(receipts: List<CallToolReceipt>): List<CallToolReceipt> = receipts.filter { it.hasEndedChip }.reversed()
    .sortedBy { callToolEndBadge(it) == CallToolEndBadge.Done }

/** The first three results, and "+5" for the rest, which a tap shows in place. */
@Composable internal fun CallReceiptChips(
    receipts: List<CallToolReceipt>,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null,
    labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val chips = endedReceiptChips(receipts)
    if (chips.isEmpty()) return
    var all by rememberSaveable { mutableStateOf(false) }
    val shown = if (all) chips else chips.take(3)
    Column(modifier.fillMaxWidth().testTag("call-receipt-chips"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(uiText("What I did"), color = labelColor, style = MaterialTheme.typography.labelMedium)
        shown.forEach { receipt -> CallToolChip(receipt, motionEnabled = false, onClick = onOpen, ended = true) }
        if (shown.size < chips.size) {
            val showAll = uiText("Show all")
            Surface({ all = true }, Modifier.testTag("call-receipts-more").semantics { role = Role.Button; contentDescription = showAll },
                shape = RoundedCornerShape(BeaconCorners.Card), color = CallSurfaceRaised, contentColor = CallText) {
                Text("+${chips.size - shown.size}", Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
