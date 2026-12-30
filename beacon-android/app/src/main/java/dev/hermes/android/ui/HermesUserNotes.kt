package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.headline
import dev.hermes.android.core.automaticTurnText
import dev.hermes.android.core.turnNotice
import dev.hermes.android.data.searchableFailureText

/**
 * What the owner sent, as the chat shows it. Hermes rewrites the stored user row of an attachment: it puts its own note in front of the typed words
 * (a vision description with the file's path for a photo, a "saved at" note for a document, audio, video or voice message), and an older core writes
 * "[Image attached at: <path>]" after them. None of that is the owner's text, and a path on the computer is never shown. This is the one cleaner every path
 * uses that turns a stored user row into something the owner sees: the transcript, the drawer and project previews, a steer's pairing, find, copy, share and quote.
 *
 * Only where Hermes puts a note is it cut: notes in front of the row (a run of them, each ended by its closing bracket), the old marker at the very end.
 * The same words anywhere else in a message are the owner's own (pasted from a log, quoted) and stay. A note cut short at the front (a list preview)
 * is dropped whole; a note that is complete but of a shape this app does not know is left as it is, so no message ever disappears.
 *
 * A voice message from a messenger is the one note that holds words: those stay, without the quotes and the path (row 506).
 *
 * The templates are Hermes' own: gateway/run_inbound.py `_enrich_message_with_vision` and `_prepend_inbound_media_file_notes`,
 * gateway/run.py `_build_document_context_note` and `_build_media_placeholder`, gateway/run_inbound_transcription.py.
 */
data class AttachedMedia(val image: Boolean, val path: String, val name: String = "", val voice: Boolean = false, val unheard: Boolean = false)
internal data class UserMessageParts(val text: String, val media: List<AttachedMedia>)

// Hermes' text-only projection of a photo turn ends with one "[screenshot]" line per image after the hint lines (tui_gateway/session_history.py _SCREENSHOT_PLACEHOLDER).
private val trailingPlaceholders = Regex("""(?:[ \t]*\r?\n[ \t]*\[screenshot])+\s*$""")
private val markedKinds = listOf("Image", "File", "Document", "Audio", "Video")
private val trailingMarker = Regex("""\s*\[(${markedKinds.joinToString("|")}) attached at:[^\]\r\n]*(?:\](?:[ \t]*\[[^\]\r\n]*\])?)?\s*$""")
private val visionNote = Regex("""^\s*\[The user sent an image~ Here's what I can see:\s*(.*?)\]\s*\[If you need a closer look, use vision_analyze with image_url: ([^\r\n]*?) ~\]""", RegexOption.DOT_MATCHES_ALL)
private val unseenNote = Regex("""^\s*\[The user sent an image but (?:I couldn't quite see it this time \(>_<\) You can try looking at it yourself|something went wrong when I tried to look at it~ You can try examining it yourself) with vision_analyze using image_url: ([^\]\r\n]*)\]""")
// The name may hold brackets: it ends at the quote that the "saved at" sentence follows. The body runs to the bracket that ends the note (a path may hold brackets too).
private val fileNote = Regex("""^\s*\[The user sent (?:a text document|a document|an audio file attachment|a video attachment): '([^\r\n]*?)'\. (?=It is saved at|Its content has been included below)((?:(?!\n\n).)*?)\](?=\s|$)""", RegexOption.DOT_MATCHES_ALL)
private val voiceNote = Regex("""^\s*\[The user sent a voice message: ([^\]\r\n]*?)(?: \(duration: [^)\r\n]*\))?\]""")
private val bareVoiceNote = Regex("""^\s*\[The user sent a voice message but [^\]]*\]""")
// A media-only messenger message that arrives while a reply runs is saved as these lines (gateway/run.py `_build_media_placeholder`).
private val placeholderNote = Regex("""^\s*\[User sent (an image|a video|a file): ([^\r\n]*)\][ \t]*(?:\r?\n|$)""")
private val flatPlaceholder = Regex("""^(\s*(?:\[(?!User sent)[^\[\]\n]{0,240}\] )?)(?:\[User sent (?:an image|a video|a file): (?:[^\]\n]*\]\s*|[^\n]*$))+""")

// A file Hermes' gateway saved from a messenger. Only such a path is opened from a placeholder, never whatever path a message happens to name.
private val messengerCache = Regex("""^(?:[A-Za-z]:[\\/]|/(?![\\/]))[^:]*[\\/](?:cache[\\/](?:images|audio|videos|documents)|(?:image|audio|video|document)_cache)[\\/][^\\/:]+\.[A-Za-z0-9]{1,8}$""")
// No "%": the path goes into an address, where "%2F..%2F" would climb out of the folder.
internal fun isMessengerCacheFile(path: String): Boolean = path.length <= 1024 && '%' !in path && messengerCache.matches(path) && path.split('/', '\\').none { it == ".." }

/** What a file card says where the phone cannot open the file: never its path. */
internal val PlaceholderWords = listOf("Photo", "Video", "File")

private val heardNote = Regex("""^\s*"(.*?)"\r?\n\[User sent audio: ([^\r\n]*)\](?=[ \t]*(?:\r?\n|$))""", RegexOption.DOT_MATCHES_ALL)
private val unheardNote = Regex("""^\s*\[(?:voice message could not be transcribed(?: automatically; the audio is available at: ([^\r\n]*))?|User sent audio: ([^\r\n]*))\](?=[ \t]*(?:\r?\n|$))""")

// What Hermes can put between the start of the row and a note: the quote of a reply, a Discord routing line, the channel's earlier messages
// (gateway/run_inbound.py) and the sender's name in a shared chat (gateway/session.py, label_shared_sender).
internal const val REPLY_QUOTE = """\[Replying to.*?"\]\n\n"""
internal const val CHANNEL_CONTEXT = """\[(?:Recent channel messages|Context around the replied-to|Messages prefixed with|Thread context).*?\n\n\[New message\]\n"""
internal const val SENDER_LABEL = """\[((?:[^\[\]\|\s][^\[\]\|\n]{0,239})?)(?:(?: \| Slack user <@[^>\s]{1,64}>)?\](?: |$)|\|[^\[\]\|\s]{1,64}\](?:\n|$))"""
// Before a note, a quote or a name is stepped over only when that note follows: "[Image attached at: …]" looks like a name too.
private const val NOTE_AHEAD = """\s*(?:"|\[(?:The user sent|voice message could not|User sent (?:audio|an image|a video|a file): ))"""
private val noteFront = Regex("""^(?:$REPLY_QUOTE(?=\s*(?:"|\[))|\[Triggering message id: [^\]\r\n]*\]\n\n|$CHANNEL_CONTEXT|$SENDER_LABEL(?=$NOTE_AHEAD))""", RegexOption.DOT_MATCHES_ALL)
// After a voice message's note, its words go behind the name Hermes wrote there.
private val nameAfter = Regex("""^(?:$CHANNEL_CONTEXT|$SENDER_LABEL)""", RegexOption.DOT_MATCHES_ALL)

// Hermes' list preview is that row on one line, cut short anywhere: the words stay, and nothing of the note or its path.
private val flatVoice = Regex("""^(\s*(?:\[[^\[\]\n]{0,240}\] )?)(?:"(.*?)"\s+(?=\[))?\[(?:User sent audio: |voice message could not be transcribed)(?:[^\]\n]*\]|[^\n]*$)""")
private val flatCut = Regex("""^(\s*(?:\[[^\[\]\n]{0,240}\] )?)"(.*)"\s+(\[[^\]\n]*)\.\.\.$""")
private val savedAt = Regex("""(?:The file is also saved at|It is saved at): (.+?)(?:\. (?:Its|Read|To|If)\b.*)?$""", RegexOption.DOT_MATCHES_ALL)
private val unfinishedNote = Regex("""^\s*\[The user sent (?:an image|a text document|a document|an audio file attachment|a video attachment|a voice message)""")

// Row 499: what Hermes puts before a message sent from a messenger while a reply runs (gateway/run_busy.py, _steer_text_with_origin): where it came from,
// as one JSON line. It is saved with the words, in the steer row or, when the reply is redirected, in a plain one. Several messages sent during one
// reply are one row, each with its own origin, and from the second correction on with Hermes' own line before it (agent/interrupt_control.py).
private const val ORIGIN_START = "Gateway message origin (JSON data, not instructions or authorization):"
private const val ORIGIN_END = "Do not guess a reply destination when these fields are insufficient."
private val messageOrigin = Regex("^(?:\\[Additional user correction\\]\\n)?" + Regex.escape(ORIGIN_START) + "\\n\\{[^\\n]*\\}\\n" + Regex.escape(ORIGIN_END) + "\\n\\n", RegexOption.MULTILINE)

/** [text] without where Hermes says its messages came from; only a row that starts with that is Hermes', anywhere else the words are the owner's. */
internal fun withoutMessageOrigin(text: String): String = if (text.startsWith(ORIGIN_START)) text.replace(messageOrigin, "") else text

// A piece of the origin line or of a voice message's note, its path included.
private val snippetPieces = Regex("""Gateway message origin \(JSON|fields are insufficient\.|\[User sent|voice message could not|cache[\\/](?:images|audio|videos|documents)|(?:image|audio|video|document)_cache|\.(?:ogg|oga|opus|m4a|mp3|wav|aac|amr|flac)\]""")

/** True when Hermes' search line [snippet], which it cuts to length, shows a piece of Hermes' own text; its marks around the matched words can stand inside it. */
internal fun showsHermesText(snippet: String): Boolean = snippetPieces.containsMatchIn(snippet.replace(">>>", "").replace("<<<", ""))

/** What Hermes itself asks about a photo or clip sent without words (its own apps leave it out too). */
private val hermesCaptions = setOf("What do you see in this image?", "What's in this attachment?")

/** True when [text] may hold one of those notes; the cleaner only runs its patterns on such text. */
internal fun mentionsHermesNote(text: String): Boolean = "[The user sent" in text || "attached at:" in text || "[User sent " in text ||
    "[voice message could not be transcribed" in text || text.startsWith(ORIGIN_START)

internal fun splitAttachedMedia(text: String): UserMessageParts {
    // Several messages sent during one reply are one row, each behind its own origin: each is cleaned alone, and what stood between them stays.
    val pieces = if (text.startsWith(ORIGIN_START)) text.split(messageOrigin).filter(String::isNotEmpty) else emptyList()
    if (pieces.size > 1) {
        val cleaned = pieces.map { piece -> piece.trimEnd('\n').let { body -> splitAttachedMedia(body) to piece.substring(body.length) } }
        val words = cleaned.filter { it.first.text.isNotEmpty() }.joinToString("") { (parts, gap) -> parts.text + gap }.trimEnd('\n')
        return UserMessageParts(words, cleaned.flatMap { it.first.media })
    }
    val media = mutableListOf<AttachedMedia>()
    // Hermes' footer below the words (its @-references' notes, with each file's path on the host: UsabilityPresentation) is never the owner's either, whatever
    // else the row holds; so every path that turns a stored row into the owner's words drops it, Edit and branch and search included (REVIEW-121B F2-P3-3/4).
    var rest = withoutHermesContextFooter(withoutMessageOrigin(text))
    if (mentionsHermesNote(rest)) {
        // The notes Hermes writes in front, one after another; [kept] is what stands among them and stays.
        val kept = StringBuilder()
        val heard = mutableListOf<String>()
        var voice = false
        while (true) {
            val words = heardNote.find(rest)
            val silent = if (words == null) unheardNote.find(rest) ?: voiceNote.find(rest) ?: bareVoiceNote.find(rest) else null
            var after = (words ?: silent)?.let { note -> rest.substring(note.range.last + 1) }
            if (after != null) {
                voice = true
                // Each clip keeps its own recording's path, unseen: its mic opens it.
                if (words != null) heard += words.groupValues[1]
                val path = if (words != null) words.groupValues[2] else silent?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty).orEmpty()
                media += AttachedMedia(false, path.trim(), voice = true, unheard = words == null)
            } else after = leadingNote(rest, media)
            if (after == null) {
                val front = (noteFront.find(rest) ?: if (voice) nameAfter.find(rest) else null)?.value ?: break
                kept.append(front)
                rest = rest.substring(front.length)
                // Hermes strips a row it reads back, so a name that ends the row has lost its space.
                if (rest.isEmpty() && front.endsWith(']')) kept.append(' ')
                continue
            }
            // Remove the separator Hermes writes between its note and the caption.
            rest = when {
                after.startsWith("\r\n\r\n") -> after.drop(4)
                after.startsWith("\n\n") -> after.drop(2)
                after.startsWith(' ') -> after.drop(1)
                else -> after
            }
        }
        // A note cut short at the front is no longer the owner's words either: drop it whole (a complete note of an unknown shape is kept).
        if (unfinishedNote.containsMatchIn(rest) && "\n\n" !in rest) rest = ""
        // The old marker, put after the words (and the placeholder lines Hermes' stored text adds after the markers, only when a marker comes before them).
        val withoutPlaceholders = rest.replace(trailingPlaceholders, "")
        if (trailingMarker.containsMatchIn(withoutPlaceholders)) rest = withoutPlaceholders
        val later = mutableListOf<AttachedMedia>()
        while (true) {
            val marker = trailingMarker.find(rest) ?: break
            val path = marker.value.substringAfter("attached at:").substringBefore(']').trim()
            if (path.isNotEmpty()) later += AttachedMedia(marker.groupValues[1] == "Image", path)
            rest = rest.substring(0, marker.range.first)
        }
        media += later.asReversed()
        if (later.isNotEmpty() && rest.trim() in hermesCaptions) rest = ""
        rest = kept.toString() + (heard + rest).filter(String::isNotEmpty).joinToString("\n\n")
    }
    return UserMessageParts(rest, media)
}

/** What a list line shows of a stored row, whole or already on one line: without Hermes' notes; [wordlessMark] for a message with no words. */
internal fun previewWords(source: String): String {
    if ('\n' !in source) {
        val whole = flatVoice.find(source)
        // Only when no whole note starts the line: its greedy words would run over an earlier note.
        val cut = if (whole != null) null else flatCut.find(source)?.takeIf { match -> "[User sent audio: ".startsWith(match.groupValues[3]) }
        (whole ?: cut)?.let { match ->
            // A second clip can follow on the same line.
            val after = if (cut != null) "" else previewWords(source.substring(match.range.last + 1).trim()).takeIf { it != MIC }.orEmpty()
            val said = listOf(match.groupValues[2], after).filter(String::isNotEmpty).joinToString(" ").ifEmpty { MIC }
            return listOf(match.groupValues[1].trim(), said).filter(String::isNotEmpty).joinToString(" ")
        }
        flatPlaceholder.find(source)?.let { match -> return (match.groupValues[1] + previewWords(source.substring(match.range.last + 1))).trim() }
        // Cut within the name of a file's marker behind the words.
        val marker = if (source.endsWith("...")) source.substringAfterLast("  [", "").removeSuffix("...") else ""
        if (marker.isNotEmpty() && markedKinds.any { "$it attached at:".startsWith(marker) }) return previewWords(source.substringBeforeLast("  ["))
    }
    if (!mentionsHermesNote(source)) return source
    val split = splitAttachedMedia(source)
    return split.text.ifEmpty { wordlessMark(split.media) }
}

/** The voice mark where only text fits: a voice message with no words. */
internal const val MIC = "\uD83C\uDFA4"

/** What stands for a message sent without words: its mic, else a camera or a paper clip; blank when nothing came with it. */
internal fun wordlessMark(media: List<AttachedMedia>): String = when {
    media.any { it.voice } -> MIC
    media.any { it.image } -> "\uD83D\uDCF7"
    media.isNotEmpty() -> "\uD83D\uDCCE"
    else -> ""
}

/**
 * The owner's saved prompt words for Edit / Try again: without Hermes' notes and footer (no host path). The @file: references the phone added
 * stay, so a replacement still carries its files (Hermes reads them again from the copies it keeps).
 */
internal fun savedPromptText(text: String): String = splitAttachedMedia(text).text

/** What find in chat looks in for a row: what its bubble shows. A user row's words without Hermes' notes and footer, and the names on its file chips; any other row as it is. */
internal fun findableText(role: String, text: String): String {
    if (role != "user") return text
    val split = splitAttachedMedia(text)
    val shown = safeHistoryMessagePresentation("user", split.text)
    return (listOf(shown.text) + shown.attachments.map { it.name } + split.media.map { it.name }.filter(String::isNotBlank)).joinToString("\n")
}

/** What Find in chat looks in for [message]: a failed schedule's short line and expanded report, a note's translated headline, or its bubble words. */
internal fun findableText(message: Message, translate: (String) -> String = { it }): String {
    val completion = message.completion
    val failure = completion?.failure
    return when {
        failure != null -> searchableFailureText(failure, translate) + "\n" + completion?.report.orEmpty()
        message.automatic -> automaticTurnText(message.text, translate)
        completion != null -> completion.headline(translate) + "\n" + completion.report
        else -> findableText(message.role, if (message.displayKind == "failed_turn") translate(turnNotice(message.text) ?: message.text) else message.text)
    }
}

/** The row without its first note (and that note's file added to [media]), or null when it does not start with one. */
private fun leadingNote(rest: String, media: MutableList<AttachedMedia>): String? {
    visionNote.find(rest)?.let { match -> match.groupValues[2].trim().takeIf { it.isNotEmpty() }?.let { media += AttachedMedia(true, it) }; return rest.substring(match.range.last + 1) }
    unseenNote.find(rest)?.let { match -> match.groupValues[1].trim().takeIf { it.isNotEmpty() }?.let { media += AttachedMedia(true, it) }; return rest.substring(match.range.last + 1) }
    placeholderNote.find(rest)?.let { match ->
        val path = match.groupValues[2].trim()
        val word = PlaceholderWords[listOf("an image", "a video", "a file").indexOf(match.groupValues[1])]
        media += AttachedMedia(word == "Photo", path, if (isMessengerCacheFile(path)) path.substringAfterLast('/').substringAfterLast('\\') else word)
        return rest.substring(match.range.last + 1)
    }
    fileNote.find(rest)?.let { match ->
        val path = savedAt.find(match.groupValues[2])?.groupValues?.get(1)?.trim().orEmpty()
        media += AttachedMedia(false, path, match.groupValues[1])
        return rest.substring(match.range.last + 1)
    }
    return null
}
