package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * One card for every Hermes event (round 3, idea 317). Each event used to pick its own look, and Hermes' learning lines were the
 * faintest text on screen: three grey sentences under a reply with no glyph, no card and nothing to tap.
 *
 * The family is one shell with two variants:
 * - [BeaconEventRow] the chat's default: a quiet gold-glyph tile, a two-word title and one detail line;
 * - [BeaconEventCard] a row that opens: a preview well and up to two actions;
 *
 * State is a small badge on the tile's corner, never a recoloured tile, and Hermes' own sentence stays as the TalkBack text and the
 * first line of an opened card, so nothing it says is lost.
 */
internal enum class BeaconEventKind(val title: String, val glyph: ImageVector) {
    Skill("New skill", HermesGlyphs.noun(HermesGlyphs.Noun.Skill)),
    SkillEdited("Skill updated", HermesGlyphs.noun(HermesGlyphs.Noun.SkillUpdated)),
    SkillRemoved("Skill removed", HermesGlyphs.noun(HermesGlyphs.Noun.SkillRemoved)),
    Memory("Remembered", HermesGlyphs.noun(HermesGlyphs.Noun.Memory)),
    Profile("About you", HermesGlyphs.noun(HermesGlyphs.Noun.Profile)),
    Waiting("Needs your OK", HermesGlyphs.noun(HermesGlyphs.Noun.Approval)),
    Task("Task done", HermesGlyphs.noun(HermesGlyphs.Noun.Kanban)),
    Helper("Helper done", HermesGlyphs.noun(HermesGlyphs.Noun.Helper)),
    Schedule("Scheduled post", HermesGlyphs.noun(HermesGlyphs.Noun.Schedule)),
    Process("Process", Icons.Rounded.Terminal),
    Cron("Scheduled job", HermesGlyphs.noun(HermesGlyphs.Noun.Schedule)),
    Backup("Backup model", Icons.Rounded.SwapHoriz),
    Plugin("Plugin card", Icons.Rounded.Extension),
    Notice("Hermes notice", Icons.Rounded.Info),
}

/** Where an event stands. Only the corner badge and the glyph's ink say it; the tile keeps its quiet tint in every state. */
internal enum class BeaconEventState { None, Done, NeedsYou, Failed, Working }

/** One event: what it is, its two words, its one line, and what Hermes itself said about it. */
internal data class BeaconEvent(
    val id: String,
    val kind: BeaconEventKind,
    val detail: String = "",
    val state: BeaconEventState = BeaconEventState.None,
    /** Hermes' own sentence. It is the TalkBack text and the opened card's first line; the face keeps the two words. */
    val spoken: String = "",
    val preview: String = "",
    val time: String = "",
    val actions: List<BeaconEventAction> = emptyList(),
    /** A translated-key override for callers whose event title is not one of [BeaconEventKind]'s fixed titles. */
    val title: String = "",
)

/** One action on a card: the first becomes the filled gold button, the second a text button. */
internal data class BeaconEventAction(val label: String, val onClick: () -> Unit, val enabled: Boolean = true, val testTag: String = "")

/** The 12 dp corner badge for [state]; a working event wears the dust core there instead of a glyph. */
@Composable
private fun StateBadge(state: BeaconEventState, modifier: Modifier = Modifier) {
    if (state == BeaconEventState.None) return
    val tone = when (state) {
        BeaconEventState.Done -> BeaconState.Ok
        BeaconEventState.NeedsYou -> BeaconState.Attention
        BeaconEventState.Failed -> BeaconState.Error
        BeaconEventState.Working -> BeaconState.Working
        BeaconEventState.None -> BeaconState.Off
    }
    val glyph: ImageVector? = when (state) {
        BeaconEventState.Done -> Icons.Rounded.CheckCircle
        BeaconEventState.NeedsYou -> Icons.Rounded.PendingActions
        BeaconEventState.Failed -> Icons.Rounded.Error
        else -> null
    }
    val ink = rememberBeaconHues().ink(tone)
    Box(
        modifier.size(12.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).testTag("event-badge:$state"),
        contentAlignment = Alignment.Center,
    ) {
        if (glyph == null) BeaconWorkingCore(size = 10.dp) else Icon(glyph, null, Modifier.size(10.dp), tint = ink)
    }
}

/** The quiet tile the glyph sits in: the owner's approved treatment, at the card's own 32 dp. */
@Composable
internal fun EventTile(kind: BeaconEventKind, state: BeaconEventState, modifier: Modifier = Modifier) =
    BeaconEventTile(kind.glyph, state, modifier)

@Composable
internal fun BeaconEventTile(glyph: ImageVector, state: BeaconEventState, modifier: Modifier = Modifier) {
    val hues = rememberBeaconHues()
    val accent = MaterialTheme.colorScheme.primary
    val ink = when (state) {
        BeaconEventState.Failed -> hues.error
        BeaconEventState.Done -> hues.ok
        BeaconEventState.NeedsYou -> hues.attention
        else -> accent
    }
    Box(modifier.size(32.dp)) {
        Box(
            Modifier.matchParentSize().clip(RoundedCornerShape(BeaconCorners.Field))
                // A tile is a tint of the accent, never a colour of its own: the state shows on the badge, not here.
                .background(accent.copy(alpha = if (MaterialTheme.colorScheme.background.luminance() > .5f) .12f else .09f)),
            contentAlignment = Alignment.Center,
        ) {
            if (state == BeaconEventState.Working) BeaconWorkingCore(size = 18.dp)
            else Icon(glyph, null, Modifier.size(17.dp), tint = ink)
        }
        StateBadge(state, Modifier.align(Alignment.BottomEnd))
    }
}

/** The family's quietest member (317, 342): a pill on a thin line, for a mark between turns that has nothing to open. */
@Composable
internal fun BeaconServicePill(label: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider(Modifier.weight(1f).testTag("service-line"))
        Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceVariant) {
            Text(label, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
        }
        HorizontalDivider(Modifier.weight(1f).testTag("service-line"))
    }
}

/** The two gold buttons a card may carry: the first filled, the second a text button. */
@Composable
internal fun EventActions(actions: List<BeaconEventAction>, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.weight(1f))
        actions.take(2).forEachIndexed { index, action ->
            val tag = if (action.testTag.isBlank()) Modifier else Modifier.testTag(action.testTag)
            if (index == 0) Button(onClick = action.onClick, enabled = action.enabled, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).then(tag)) { Text(action.label, maxLines = 1) }
            else TextButton(onClick = action.onClick, enabled = action.enabled, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).then(tag)) { Text(action.label, maxLines = 1) }
        }
    }
}

/**
 * The chat's default event row: 52 dp tall, a solid low pane at 92%, a 16 dp corner, a hairline edge, the tile, the two-word
 * title with one detail line, and the time or one action at the end. A long press copies the event's own words.
 */
@Composable
internal fun BeaconEventRow(
    event: BeaconEvent,
    modifier: Modifier = Modifier,
    onOpen: (() -> Unit)? = null,
    maxWidth: Dp = 340.dp,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val title = uiText(event.title.ifBlank { event.kind.title })
    val spoken = event.spoken.ifBlank { "$title ${event.detail}".trim() }
    val copiedLabel = uiText("Copy")
    Surface(
        modifier.widthIn(max = maxWidth).heightIn(min = 52.dp)
            .combinedClickable(
                role = Role.Button,
                onClick = { onOpen?.invoke() },
                onLongClickLabel = copiedLabel,
                onLongClick = { writeClipboardText(context, "Beacon event", spoken) },
            )
            // Hermes' sentence is what TalkBack reads for the whole row, so its words are never dropped from the face alone.
            .semantics(mergeDescendants = true) { contentDescription = spoken }
            .needsYouOutline(waiting = event.state == BeaconEventState.NeedsYou)
            .testTag("event-row:${event.id}"),
        shape = RoundedCornerShape(BeaconCorners.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = .92f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)),
        tonalElevation = 0.dp,
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            EventTile(event.kind, event.state)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (event.detail.isNotBlank()) Text(event.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (event.time.isNotBlank()) Text(event.time, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (event.actions.isNotEmpty()) EventActions(event.actions.take(1))
        }
    }
}

/**
 * A row that opens into a card: a solid preview well (six lines at most) and up to two actions, one filled gold and one a text
 * button. It expands on the Standard speed, and being open is remembered for the life of the composition, never persisted.
 */
@Composable
internal fun BeaconEventCard(event: BeaconEvent, modifier: Modifier = Modifier, initiallyOpen: Boolean = false, maxWidth: Dp = 340.dp, animate: Boolean = true, outline: Boolean = true, review: (@Composable () -> Unit)? = null) {
    var open by remember(event.id) { mutableStateOf(initiallyOpen) }
    val shape = RoundedCornerShape(BeaconCorners.Card)
    val title = uiText(event.title.ifBlank { event.kind.title })
    val face = listOf(title, event.detail).filter(String::isNotBlank).joinDots()
    val description = if (open) listOf(event.spoken, face, event.preview).filter(String::isNotBlank).joinToString("\n") else face
    Column(
        modifier.widthIn(max = maxWidth).fillMaxWidth().needsYouOutline(waiting = outline && event.state == BeaconEventState.NeedsYou).clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f), shape)
            .then(if (review == null) Modifier.clickable(role = Role.Button) { open = !open }
                .semantics { contentDescription = description } else Modifier)
            .animateContentSize(BeaconMotion.standard(if (animate) BeaconMotion.Standard else 0))
            .testTag("event-card:${event.id}"),
    ) {
        val header = if (review == null) Modifier else Modifier.fillMaxWidth().heightIn(min = SettingsKit.TouchMin)
            .clickable(role = Role.Button, onClickLabel = uiText(if (open) "Hide details" else "Show details")) { open = !open }
        Row(header.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            EventTile(event.kind, event.state)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(face, Modifier.testTag("event-face:${event.id}"), style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (event.time.isNotBlank()) Text(event.time, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            if (review != null) Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null)
        }
        if (open) {
            if (review != null || event.spoken.isNotBlank() || event.preview.isNotBlank()) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp).clip(RoundedCornerShape(BeaconCorners.Field))
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = .55f))
                        .padding(horizontal = 10.dp, vertical = 8.dp).testTag("event-preview:${event.id}"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (review != null) review() else {
                        if (event.spoken.isNotBlank()) Text(event.spoken, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (event.preview.isNotBlank()) Text(event.preview, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurface, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (event.actions.isNotEmpty()) EventActions(event.actions, Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp))
        }
    }
}
