package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The leading Markdown quote of a drafted or sent reply, split from the owner's own words. */
internal data class ReplyQuote(val excerpt: String, val prefixLength: Int, val body: String)

/**
 * Quote in reply writes `"> excerpt\n\nbody"` so Hermes, pending sends and the outbox carry the quote unchanged.
 * Returns null when [text] does not begin with such a quote; a manual ">50%" therefore stays ordinary text.
 */
internal fun replyQuoteParts(text: String): ReplyQuote? {
    if (!text.startsWith("> ")) return null
    val end = text.indexOf("\n\n")
    if (end < 0) return null
    val lines = text.substring(0, end).split('\n')
    if (lines.any { !it.startsWith("> ") && it != ">" }) return null
    val excerpt = lines.joinToString("\n") { it.removePrefix(">").trimStart() }.trim()
    if (excerpt.isEmpty()) return null
    val prefixLength = end + 2
    return ReplyQuote(excerpt, prefixLength, text.substring(prefixLength))
}

/** [text] without a leading reply quote; the owner's words are kept when another message is quoted. */
internal fun replyQuoteBody(text: String): String = replyQuoteParts(text)?.body ?: text

/** A draft may be sent when its own words (without a leading quote) or an attachment hold the message. */
internal fun replyDraftHasContent(text: String, hasAttachments: Boolean): Boolean = replyQuoteBody(text).isNotBlank() || hasAttachments

/** The field shows the owner's own words while the quoted draft keeps its leading "> excerpt" block. */
internal fun quotedFieldValue(draft: TextFieldValue): TextFieldValue {
    val quote = replyQuoteParts(draft.text) ?: return draft
    fun shift(range: TextRange) = TextRange(
        (range.start - quote.prefixLength).coerceIn(0, quote.body.length),
        (range.end - quote.prefixLength).coerceIn(0, quote.body.length),
    )
    return TextFieldValue(quote.body, shift(draft.selection), draft.composition?.let { shift(it) })
}

/** Re-attaches the draft's leading quote after an edit to the visible body. */
internal fun quotedDraftAfterEdit(draft: TextFieldValue, shown: TextFieldValue): TextFieldValue {
    val quote = replyQuoteParts(draft.text) ?: return shown
    val prefix = draft.text.substring(0, quote.prefixLength)
    val length = prefix.length + shown.text.length
    fun shift(range: TextRange) = TextRange(
        (quote.prefixLength + range.start).coerceIn(quote.prefixLength, length),
        (quote.prefixLength + range.end).coerceIn(quote.prefixLength, length),
    )
    return TextFieldValue(prefix + shown.text, shift(shown.selection), shown.composition?.let { shift(it) })
}

/**
 * What he typed into [sent], the words Send took that the text field still holds, and what is left of those in it.
 * Other words in their place are his whole next message.
 */
internal fun typedAfterSend(sent: String, value: TextFieldValue): Pair<TextFieldValue, String> {
    if (sent.isEmpty()) return value to ""
    val start = value.text.commonPrefixWith(sent).length
    val end = value.text.length - value.text.drop(start).commonSuffixWith(sent.drop(start)).length
    if (start + value.text.length - end < minOf(sent.length, value.text.length)) return quotedFieldValue(value).let { it to value.text.removeSuffix(it.text) }
    return TextFieldValue(value.text.substring(start, end), TextRange(end - start)) to value.text.removeRange(start, end)
}

/** The reply bar above the composer's text box, shown only while the draft leads with a quote. */
@Composable
internal fun ReplyQuoteBarForDraft(draft: TextFieldValue, onDraft: (TextFieldValue) -> Unit) {
    val quote = replyQuoteParts(draft.text) ?: return
    val line = MaterialTheme.colorScheme.primary
    Row(
        Modifier.fillMaxWidth().padding(start = 6.dp, end = 2.dp, bottom = 4.dp).clip(RoundedCornerShape(BeaconCorners.Field))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .drawBehind { drawRect(line, size = Size(3.dp.toPx(), size.height)) }
            .testTag("reply-bar"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(start = 11.dp, top = 5.dp, bottom = 5.dp)) {
            Text(uiText("Quote in reply"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
            Text(quote.excerpt, Modifier.testTag("reply-quote-text"), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = { onDraft(quotedFieldValue(draft)) }, modifier = Modifier.size(40.dp).testTag("reply-cancel")) {
            Icon(Icons.Rounded.Close, uiText("Cancel"), Modifier.size(18.dp))
        }
    }
}

/** The sent message's quote: a real quote block above the owner's own words. */
@Composable
internal fun SentQuoteBlock(excerpt: String) {
    // The bubble's own colour: the accent is dark on dark on the owner's bubble, and a shared chat's other person has a light one.
    val line = LocalContentColor.current
    Box(
        Modifier.clip(RoundedCornerShape(BeaconCorners.Chip)).background(line.copy(alpha = .08f))
            .drawBehind { drawRect(line, size = Size(3.dp.toPx(), size.height)) }
            .testTag("message-quote"),
    ) {
        Text(excerpt, Modifier.padding(start = 11.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
            style = MaterialTheme.typography.bodyMedium.contentDirection(), color = line.copy(alpha = .8f),
            maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
}

/** Swipe right on a message to quote it; vertical scrolling is left to the transcript list. */
internal fun Modifier.quoteSwipe(enabled: Boolean, onQuote: () -> Unit): Modifier = this.pointerInput(enabled, onQuote) {
    if (!enabled) return@pointerInput
    val threshold = 56.dp.toPx()
    var travelled = 0f
    var armed = false
    detectHorizontalDragGestures(
        onDragStart = { travelled = 0f; armed = true },
        onDragEnd = { armed = false },
        onDragCancel = { armed = false },
    ) { change, dragAmount ->
        if (!armed) return@detectHorizontalDragGestures
        if (dragAmount <= 0f) { armed = false; return@detectHorizontalDragGestures }
        travelled += dragAmount
        change.consume()
        if (travelled >= threshold) {
            armed = false
            onQuote()
        }
    }
}
