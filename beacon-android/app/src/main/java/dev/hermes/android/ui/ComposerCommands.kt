package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.hermes.android.Message
import dev.hermes.android.isNoteCompletion
import dev.hermes.android.core.Scope
import dev.hermes.android.core.isSteeringText
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import org.json.JSONObject

/** The commands the composer offers, worked out once per catalog: the box redraws on every letter. */
@Composable internal fun rememberOfferedCommands(catalog: JSONObject?, privateChat: Boolean): List<JSONObject> =
    remember(catalog, privateChat) { offeredCommands(mobileSlashCommands(catalog?.rows("commands").orEmpty()), privateChat) }

private fun JSONObject.matchesCommand(query: String) = slashMatches(string("name"), string("description"), query)

internal fun composerCommandMatches(commands: List<JSONObject>, query: String): List<JSONObject> {
    if (query.isEmpty()) return commands.sortedBy { !it.string("name").removePrefix("/").equals("goal", ignoreCase = true) }
    val invocation = query.removePrefix("/")
    return commands.filter { it.matchesCommand(query) }
        .sortedBy { !it.string("name").removePrefix("/").startsWith(invocation, ignoreCase = true) }
        .take(20)
}

/** Row 446: the words typed under the open + panel, which filter it; null once they no longer name a command, and the panel closes. */
internal fun plusPanelQuery(commands: List<JSONObject>, openedOver: String, text: String): String? {
    // Opened over a command, anything typed is that command's own words.
    if (!text.startsWith(openedOver) || openedOver.startsWith('/') && text != openedOver) return null
    val typed = text.substring(openedOver.length).trimStart()
    if (typed.isEmpty()) return typed
    if (typed.startsWith('/')) return null
    val query = "/$typed"
    return typed.takeIf { commands.any { it.matchesCommand(query) } }
}

/**
 * Row 446: the box's words a pick on the Commands page keeps as [picked]'s own. All of them stay, a path too; only a command at the start
 * is replaced, and a lone slash word that was the search for [picked] goes.
 */
internal fun wordsKeptForPick(commands: List<JSONObject>, text: String, picked: String): String {
    val first = text.takeWhile { !it.isWhitespace() }
    return when {
        nativeSlashName(first, commands.map { it.string("name") }) != null -> text.drop(first.length + 1)
        first == text && text.startsWith('/') && picked.startsWith(text.drop(1), ignoreCase = true) -> ""
        else -> text
    }
}

/** Row 446: a picked command is a chip. The box shows only its words; the draft stays "/name words", so sending and saving are unchanged. */
internal fun withoutCommand(value: TextFieldValue, command: String?): TextFieldValue =
    if (command == null) value else value.shifted(value.text.removePrefix("$command "), -(command.length + 1))

internal fun withCommand(shown: TextFieldValue, command: String?): TextFieldValue =
    if (command == null) shown else shown.shifted("$command ${shown.text}", command.length + 1)

/**
 * Row 446: the chip stands for a command the person picked ([held]), or one the box already held when they came back to it. A command being
 * typed stays its plain words: a chip is formed by rewriting the box, and the field rebuilds its own text from the value it is handed, so that
 * rewrite can take the letter typed behind the chip.
 */
internal fun composerChipCommand(commandName: String?, visibleText: String, held: String?, typing: Boolean): String? =
    commandName?.let { visibleText.substringBefore(' ') }?.takeIf { visibleText.startsWith("$it ") && (!typing || it == held) }

/**
 * Row 446: the box is opened fresh when another chat's draft takes its words, and by a page New chat leaves behind it. The id a page's own create
 * brings is not that: the page had no chat when he began typing there, and that answer reaches the box 0.1 to 3 s later, mid-line, so the marks he
 * is typing under must not be reset.
 */
internal fun boxReopened(from: Scope?, to: Scope?): Boolean = from != to && (from != null || to == null)

private fun TextFieldValue.shifted(text: String, by: Int): TextFieldValue {
    fun move(range: TextRange) = TextRange((range.start + by).coerceIn(0, text.length), (range.end + by).coerceIn(0, text.length))
    return TextFieldValue(text, move(selection), composition?.let(::move))
}

/** Row 312: what a one-turn mode says while its turn runs. [prompt] is the owner's message as its bubble reads it. */
internal fun oneTurnMode(prompt: String): String? = when (firstWord(prompt)) {
    "/plan" -> "Planning · changes nothing"
    "/moa" -> "Asking several models"
    else -> null
}

private fun firstWord(prompt: String): String = prompt.takeWhile { !it.isWhitespace() }.lowercase()

/**
 * The mode's name over each one-turn mode's reply, by message id: the first reply that ends its turn, as [runningTurnMode] reads it; a later
 * one is a background turn's. /moa's is known only from the command the phone itself sent: Hermes saves the bare question.
 */
internal fun oneTurnReplies(messages: List<Message>): Map<String, String> {
    val found = mutableMapOf<String, String>()
    var name: String? = null
    messages.forEach { message ->
        if (message.role == "user" && message.displayKind != "steer" && !isSteeringText(message.text)) {
            name = when (message.takeIf(::isOwnMessage)?.let { firstWord(replyQuoteBody(it.text)) }) {
                "/plan" -> "Plan"
                "/moa" -> "Several models"
                else -> null
            }
        } else if (message.isNoteCompletion) {
            // A note starts its own turn: the mode of an earlier /plan or /moa never reaches its reply.
            name = null
        } else if (message.role == "assistant" && !message.id.startsWith("alert:") && !message.id.startsWith("call:") &&
            (message.displayKind == "failed_turn" || message.displayKind.isEmpty() && (message.interrupted || message.tools.isEmpty() && message.text.isNotBlank()))) {
            if (message.displayKind.isEmpty() && message.text.isNotBlank()) name?.let { found[message.id] = it }
            name = null
        }
    }
    return found
}

/**
 * The mode of the turn running now. "Changes nothing" is a promise, so it holds only while the owner's /plan or /moa is the newest question and no
 * finished reply follows it: a goal continuation, a scheduled or background turn and Continue say nothing. [sending] is the message on its way, or null.
 */
internal fun runningTurnMode(messages: List<Message>, sending: String?): String? {
    val asked = sending ?: messages.lastOrNull {
        // A reply Hermes saved mid-turn names its tool calls; one without them ended its turn.
        if (it.role == "assistant") it.tools.isEmpty() || it.interrupted
        else it.role == "user" && it.displayKind != "steer" && !isSteeringText(it.text)
    }?.takeIf(::isOwnMessage)?.text.orEmpty()
    return oneTurnMode(replyQuoteBody(asked))
}

@Composable
internal fun ComposerCommands(
    plus: Boolean, query: String, commands: List<JSONObject>, selectedIndex: Int, height: Dp, enabled: Boolean,
    emptyLabel: String, retry: (() -> Unit)?, select: (String) -> Unit,
    plusActions: @Composable () -> Unit,
) {
    GlassPanel(Modifier.fillMaxWidth().heightIn(max = height).testTag(if (plus) "attach-menu" else "slash-suggestions"),
        shape = RoundedCornerShape(BeaconCorners.Card)) {
        val list = rememberLazyListState()
        LaunchedEffect(query, selectedIndex, commands.size) {
            if (!plus && selectedIndex in commands.indices && list.layoutInfo.visibleItemsInfo.none { it.index == selectedIndex }) {
                list.scrollToItem(selectedIndex)
            }
        }
        LazyColumn(Modifier.testTag("composer-command-list"), state = list) {
            if (plus) item { plusActions() }
            itemsIndexed(commands) { index, command ->
                val verb = command.string("name").removePrefix("/")
                val name = "/$verb"
                val active = !plus && index == selectedIndex
                val colors = MaterialTheme.colorScheme
                val match = query.removePrefix("/")
                val start = if (match.isBlank()) -1 else name.indexOf(match, startIndex = 1, ignoreCase = true)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .background(if (active) colors.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                    .semantics { selected = active }.clickable(enabled = enabled, role = Role.Button) { select(verb) }
                    .testTag("composer-command:$verb")
                    .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val highlighted = buildAnnotatedString {
                        append(name)
                        if (start >= 0) addStyle(SpanStyle(color = colors.primary, fontWeight = FontWeight.ExtraBold), start, start + match.length)
                    }
                    Text(highlighted, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold).contentDirection(), maxLines = 1)
                    Text(commandDescriptionText(verb, command.string("description")), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall.contentDirection(), color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (commands.isEmpty() && emptyLabel.isNotBlank()) item {
                Text(uiText(emptyLabel), Modifier.padding(14.dp), style = MaterialTheme.typography.bodySmall)
            }
            if (retry != null) item { TextButton(onClick = retry) { Text(uiText("Retry commands")) } }
        }
    }
}
