package dev.hermes.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.data.historyRowId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

/** A chat named in a text the way Hermes names one, `@session:<profile>/<id>` or `@session:<id>` (tools/session_search_tool.py); [profile] is blank without one, [words] are the ones the reply itself linked to it. */
internal data class SessionReference(val range: IntRange, val profile: String, val session: String, val words: String = "")

/** What is known of a named chat: a blank [title] is not known, and one that does not open here (deleted, private, another profile, not known yet) is only words. [chat] is the id the phone lists it under. */
internal data class SessionLook(val title: String = "", val opens: Boolean = true, val chat: String = "")

/** Where a drawn link leads; [reply] is the reply it stands in, whose own search may name the message to open at. */
internal data class SessionLink(val profile: String, val session: String, val reply: String)

private const val SESSION_TOKEN = "@session:"
/** Written out: Android's \w takes the letters of every language, and Chinese is written without a space before a name. */
private const val WORD = "A-Za-z0-9_"
private val sessionToken = Regex("(?:\\[([^\\[\\]\\n]+)]\\((?=$SESSION_TOKEN[^\\s()]+\\)))?(?<![$WORD/])$SESSION_TOKEN([\"'`]?)(?:([$WORD.-]+)/)?([A-Za-z0-9](?:[$WORD:.-]*[A-Za-z0-9])?)\\2")
private val beforeName = Regex("[^$WORD/]")
private val codeSigns = Regex("[`\\t]|~~~| {4}")
private val markdownSigns = Regex("[\\\\`*_\\[\\]<>!#~$|&]")
private val linkAddress = Regex("session://([^/?#]+)\\?profile=([^&]*)&reply=(.*)")

internal fun namesSessions(text: String): Boolean = SESSION_TOKEN in text

/** The chats [text] names, in order. What stands in code is written as it is and names none, unless [inCode]. */
internal fun sessionReferences(text: String, inCode: Boolean = false): List<SessionReference> {
    if (!namesSessions(text)) return emptyList()
    val code = if (inCode || !codeSigns.containsMatchIn(text)) emptyList() else nativeMarkdownParser.parse(text).descendants().filter { it is Code || it is FencedCodeBlock || it is IndentedCodeBlock }
        .flatMap { it.sourceSpans }.map { it.inputIndex until it.inputIndex + it.length }.toList()
    return sessionToken.findAll(text).filter { found -> code.none { found.range.first in it } }
        .map { SessionReference(if (it.groupValues[1].isEmpty()) it.range else it.range.first..it.range.last + 1, it.groupValues[3], it.groupValues[4], it.groupValues[1]) }.toList()
}

private fun replaced(text: String, references: List<SessionReference>, words: (SessionReference) -> String): String = buildString {
    var at = 0
    for (reference in references) { append(text, at, reference.range.first).append(words(reference)); at = reference.range.last + 1 }
    append(text, at, text.length)
}

/** [text] with each named chat as its title: for copy, share, speech and notices, which never carry an id. */
internal fun withSessionNames(text: String, unknown: String = SessionBook.unknown, inCode: Boolean = false, look: (SessionReference) -> SessionLook = { SessionBook.look(it) }): String =
    replaced(text, sessionReferences(text, inCode)) { it.words.ifEmpty { look(it).title.ifBlank { unknown } } }

/** [text] with each named chat as a Markdown link [sessionLink] reads back. */
internal fun withSessionLinks(text: String, unknown: String, profile: String, reply: String = "", look: (SessionReference) -> SessionLook): String =
    replaced(text, sessionReferences(text)) { reference ->
        val known = look(reference)
        val title = reference.words.ifEmpty { known.title.ifBlank { unknown }.replace(whitespaceRun, " ").replace(markdownSigns) { "\\" + it.value } }
        val link = "session://${encoded(reference.session)}?profile=${encoded(reference.profile.ifBlank { profile })}&reply=${encoded(reply)}"
        if (known.opens) "[$title]($link)" else title
    }

private val whitespaceRun = Regex("\\s+")
private fun encoded(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

/** Null for any other address, one that only looks like it included. */
internal fun sessionLink(address: String): SessionLink? = runCatching { linkAddress.matchEntire(address)?.groupValues?.map { URLDecoder.decode(it, "UTF-8") } }.getOrNull()
    ?.let { (_, session, profile, reply) -> SessionLink(profile, session, reply) }

/** A reply still being written, without the chat's name it is in the middle of. */
internal fun withoutHalfSession(text: String): String {
    val at = text.indexOfLast { it == SESSION_TOKEN.first() || it.isWhitespace() }
    if (at < 0 || text[at] != SESSION_TOKEN.first() || at > 0 && !beforeName.matches(text.substring(at - 1, at))) return text
    val length = minOf(text.length - at, SESSION_TOKEN.length)
    return if (text.regionMatches(at, SESSION_TOKEN, 0, length)) text.substring(0, at) else text
}

private val searchField = Regex("\"(session_id|match_message_id)\"\\s*:\\s*(?:\"([^\"\\\\]+)\"|(\\d+))")

/** The message Hermes' `session_search` answer [result] gives for [session], 0 when it gives none; a cut answer is read as far as it goes. */
internal fun searchedMessage(result: String, session: String): Long {
    var current = ""
    for (field in searchField.findAll(result)) {
        val (name, id, number) = field.destructured
        if (name == "session_id") current = id else if (current == session) number.toLongOrNull()?.let { return it }
    }
    return 0
}

/** What `session_search` answered in the turn that ends in the reply [reply], newest first. */
internal fun searchesBefore(rows: List<JSONObject>, reply: String): List<JSONObject> {
    val at = rows.indexOfLast { historyRowId(it)?.toString() == reply }
    return rows.take(at.coerceAtLeast(0)).takeLastWhile { it.string("role") != "user" || it.string("display_kind") == "steer" }
        .filter { it.string("role") == "tool" && it.string("tool_name") == "session_search" }.asReversed()
}

/** What this phone has learned of the chats that texts name, for the account on screen. */
internal object SessionBook {
    val looks = MutableStateFlow<Map<String, SessionLook>>(emptyMap())
    /** The word for a chat whose title is not known, in the language on screen. */
    @Volatile var unknown = "Earlier chat"
    @Volatile private var account = ""
    @Volatile private var profile = ""

    fun open(account: String, profile: String) {
        if (this.account != account) looks.value = emptyMap()
        this.account = account
        this.profile = profile
    }
    fun known(profile: String, session: String): SessionLook? = looks.value["$profile/$session"]
    fun look(reference: SessionReference, profile: String = this.profile): SessionLook = known(reference.profile.ifBlank { profile }, reference.session) ?: SessionLook(opens = false)
    fun learn(profile: String, session: String, look: SessionLook) = looks.update { it + ("$profile/$session" to look) }
}

/**
 * [text] with its chats as links, to be written off the main thread; null when it names none. Their titles come from the phone or from Hermes, asked for
 * once a chat and not once a word, and take their place when they are known.
 */
@Composable internal fun sessionsLinked(text: String, vm: BeaconViewModel, origin: Scope?, reply: String): (() -> String)? {
    if (!namesSessions(text)) return null
    val profile = origin?.profile ?: vm.client?.scope?.profile.orEmpty()
    val ui = vm.ui.collectAsStateWithLifecycle()
    val connected by remember(ui) { derivedStateOf { ui.value.connected } }
    val looks by SessionBook.looks.collectAsStateWithLifecycle()
    val unknown = uiText("Earlier chat")
    SideEffect { SessionBook.unknown = unknown }
    val named by newestResult(text, emptyList<Pair<String, String>>(), profile) { newest ->
        withContext(Dispatchers.Default) { sessionReferences(newest).map { it.profile.ifBlank { profile } to it.session }.distinct() }
    }
    LaunchedEffect(named, connected) { vm.learnSessions(named) }
    return remember(text, profile, reply, looks, unknown) {
        { withSessionLinks(text, unknown, profile, reply.takeIf { it.toLongOrNull() != null }.orEmpty()) { SessionBook.look(it, profile) } }
    }
}
