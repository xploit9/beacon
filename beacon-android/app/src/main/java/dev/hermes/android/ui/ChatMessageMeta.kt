package dev.hermes.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.VerticalAlignmentLine
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.hermes.android.FallbackReply
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

@Composable
internal fun ColumnScope.BubbleMeta(recordedAt: Long, messageId: String, tick: SendTick?, stopped: Boolean = false) {
    BubbleMetaRow(recordedAt, messageId, tick, stopped = stopped, speakTime = stopped, modifier = Modifier.align(Alignment.End).padding(top = 2.dp))
}

@Composable
internal fun BubbleMetaRow(
    recordedAt: Long,
    messageId: String,
    tick: SendTick?,
    reserve: Boolean = false,
    steer: Boolean = false,
    mote: Boolean = false,
    fallback: FallbackReply? = null,
    stopped: Boolean = false,
    modifier: Modifier = Modifier,
    speakTime: Boolean = false,
) {
    val locale = uiLocale()
    val time = messageTimeLabel(recordedAt, java.util.TimeZone.getDefault(), locale, is24Hour = phoneIs24Hour())
    if (time == null && tick == null && !reserve && !steer && fallback == null && !stopped) return
    var showFallback by rememberSaveable(messageId) { mutableStateOf(false) }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(3.dp)) {
        if (steer) SteerMark(messageId)
        if (stopped) androidx.compose.material3.Icon(Icons.Rounded.StopCircle, uiText("Stopped"), Modifier.size(14.dp).testTag("message-stopped:$messageId"))
        if (fallback != null) {
            // #341: a named button. Compose gives a clickable this small a 48 dp touch area without making its line higher.
            val name = uiText("Backup model") + ": " + fallback.model
            Text(uiText("via {0}").replace("{0}", fallback.model), Modifier.clickable(role = Role.Button) { showFallback = true }.semantics { contentDescription = name }.testTag("fallback-chip:$messageId"), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.primary)
        }
        // The bubble's heading already says the time; a standalone stopped receipt has no heading. Cleared, not hidden: words hidden
        // inside a list's row make TalkBack stop at the whole row, silently.
        if (time != null) Text(time, if (speakTime) Modifier.testTag("message-time:$messageId")
            else Modifier.clearAndSetSemantics { testTag = "message-time:$messageId" }, style = nativeMetadataStyle(), color = LocalContentColor.current.copy(alpha = .7f))
        // As wide as the time that comes with the saved reply, so its last line breaks the same way before and after.
        else if (reserve) Text(messageTimeLabel(remember { System.currentTimeMillis() }, java.util.TimeZone.getDefault(), locale, is24Hour = phoneIs24Hour()).orEmpty(), Modifier.alpha(0f).clearAndSetSemantics {}, style = nativeMetadataStyle())
        if (tick != null) {
            if (mote) Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                SendTickIcon(tick, Modifier.tickPulse(tick))
                ReactionMote(active = true)
            } else SendTickIcon(tick, Modifier.tickPulse(tick))
        }
    }
    if (showFallback && fallback != null) AlertDialog(onDismissRequest = { showFallback = false }, title = { Text(uiText("Backup model")) },
        text = { Text(fallback.reason) }, confirmButton = { TextButton(onClick = { showFallback = false }) { Text(uiText("Close")) } })
}

/** Plain single-line words that may share their line with the time and ticks; replies with line breaks keep Markdown's soft breaks. */
internal fun isPlainInlineMessage(text: String): Boolean =
    text.isNotBlank() && isPlainChatText(text)

/** Where the last line of the words that end a bubble stands, in whatever holds them. */
private val LastLineLeft = VerticalAlignmentLine { a, b -> minOf(a, b) }
private val LastLineRight = VerticalAlignmentLine { a, b -> maxOf(a, b) }
private val WordsLeft = VerticalAlignmentLine { a, b -> minOf(a, b) }
private val WordsRight = VerticalAlignmentLine { a, b -> maxOf(a, b) }
private val LastLineTop = HorizontalAlignmentLine { a, b -> maxOf(a, b) }
private val LastLineBottom = HorizontalAlignmentLine { a, b -> maxOf(a, b) }

/** Tells the bubble around a text where its last line stands: [modifier] goes outside the text's own, [words] comes from its onTextLayout. */
internal class LastLine {
    var words: TextLayoutResult? = null
    var at: LayoutCoordinates? = null
    /** The key of the row it stands in. */
    var row: Any? = null
    val modifier: Modifier = Modifier.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val lines: Map<AlignmentLine, Int> = words?.takeIf { it.lineCount > 0 }?.let {
            val last = it.lineCount - 1
            mapOf(LastLineLeft to floor(it.getLineLeft(last)).toInt(), LastLineRight to ceil(it.getLineRight(last)).toInt(),
                WordsLeft to 0, WordsRight to placeable.width,
                LastLineTop to it.getLineTop(last).roundToInt(), LastLineBottom to it.getLineBottom(last).roundToInt())
        }.orEmpty()
        layout(placeable.width, placeable.height, lines) { placeable.place(0, 0) }
    }
}

/** False around a part of a formatted reply that more parts follow, or whose box is not the bubble's own. */
internal val LocalEndsBubble = compositionLocalOf { true }

/** A bubble's plain words, whose last line the time may finish. */
@Composable
internal fun BubbleWords(text: AnnotatedString, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    val last = remember { LastLine() }
    Text(text, Modifier.keepsReadingLine(last).then(last.modifier).then(modifier), style = MaterialTheme.typography.bodyLarge.contentDirection(), maxLines = maxLines,
        overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis, onTextLayout = { last.words = it })
}

/** The last line from [left] to [right], inside words that may use [start] to [end]: a list's dot stands outside those. */
internal data class LineEnds(val left: Int, val right: Int, val start: Int, val end: Int, val top: Int, val bottom: Int)
internal data class MetaPlace(val width: Int, val height: Int, val contentX: Int, val metaX: Int, val metaY: Int)

/**
 * Where the time and ticks stand: at the bubble's end inside the last line when they fit beside its words, at the line's other end when only
 * that one is free (Arabic words in an English app), otherwise on a row of their own. [line] is null when no words end the bubble.
 */
internal fun metaPlace(width: Int, height: Int, line: LineEnds?, metaWidth: Int, metaHeight: Int, maxWidth: Int, gap: Int, rowGap: Int, rtl: Boolean): MetaPlace {
    // A picture, a button or a file under the words ends the bubble, not their last line.
    if (line != null && height - line.bottom <= rowGap) {
        val y = maxOf(line.bottom - metaHeight, line.top)
        val tall = maxOf(height, y + metaHeight)
        val need = gap + metaWidth
        val wide = width + maxOf(0, need - if (rtl) line.left else width - line.right)
        if (wide <= maxWidth) return MetaPlace(wide, tall, if (rtl) wide - width else 0, if (rtl) 0 else wide - metaWidth, y)
        if ((if (rtl) line.end - line.right else line.left - line.start) >= need) return MetaPlace(width, tall, 0, if (rtl) line.end - metaWidth else line.start, y)
    }
    val wide = maxOf(width, metaWidth)
    return MetaPlace(wide, height + rowGap + metaHeight, if (rtl) wide - width else 0, if (rtl) 0 else wide - metaWidth, height + rowGap)
}

/** What a bubble holds, with its time and ticks in the last line of its words when there is room ([metaPlace]). */
@Composable
internal fun LastLineMeta(meta: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Layout(content = { Column(content = content); meta() }) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val body = measurables[0].measure(loose)
        val row = measurables.getOrNull(1)?.measure(loose)
        if (row == null) return@Layout layout(body.width, body.height) { body.place(0, 0) }
        val line = LineEnds(body[LastLineLeft], body[LastLineRight], body[WordsLeft], body[WordsRight], body[LastLineTop], body[LastLineBottom])
            .takeIf { it.bottom != AlignmentLine.Unspecified }
        val at = metaPlace(body.width, body.height, line, row.width, row.height, constraints.maxWidth, 6.dp.roundToPx(), 2.dp.roundToPx(), layoutDirection == LayoutDirection.Rtl)
        layout(at.width, at.height) {
            body.place(at.contentX, 0)
            row.place(at.metaX, at.metaY)
        }
    }
}
