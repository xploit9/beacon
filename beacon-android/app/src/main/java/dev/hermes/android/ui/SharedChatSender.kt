package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.core.string
import org.json.JSONObject

// Row 486: Hermes puts "[Name] " before what each person writes in a messenger chat several people share
// (gateway/session.py, label_shared_sender); on Slack the person's id follows the name, and a Telegram group that is only listened to
// has "[Name|id]" and a line break. Names never hold a bracket, a bar or a line break; one made only of those is empty.
// The messages before this one can stand in front (HermesUserNotes); a voice message's note is already off (row 506).
private val senderLabel = Regex("^(?:$CHANNEL_CONTEXT)?$SENDER_LABEL", RegexOption.DOT_MATCHES_ALL)
private val quoteEnd = Regex("\"\\]\\n\\n")

/**
 * Whether Hermes keeps one session for everybody in this messenger chat. Its key (build_session_key) then ends at the chat or its
 * thread; a session of one person in a group ends with that person, and a direct chat is never shared.
 */
internal fun sharedMessengerChat(session: JSONObject): Boolean {
    val chat = session.string("chat_id")
    if (!isMessengerSource(session.string("source")) || session.string("chat_type") in setOf("", "dm") || chat.isBlank()) return false
    return session.string("session_key").endsWith(listOf(chat, session.string("thread_id")).filter(String::isNotBlank).joinToString(":", prefix = ":"))
}

/** This row of a chat several people share ([shared]) with the name Hermes put at the very start of its words taken off them, as its sender. */
internal fun Message.namedIn(shared: Boolean): Message {
    if (!shared || role != "user" || displayKind == "cron_delivery") return this
    // Hermes puts the quote of a reply before everything else, file notes too; the quoted words may hold its closing marks, so each one is tried.
    val starts = if (text.startsWith("[Replying to")) quoteEnd.findAll(text).map { it.range.last + 1 } else sequenceOf(0)
    for (at in starts) {
        val said = if (at == 0) UserMessageParts(text, emptyList()) else splitAttachedMedia(text.substring(at))
        val label = senderLabel.find(said.text) ?: continue
        val (name) = label.destructured
        // A message the reply had no time for goes into the next turn with its origin, and gets the name in front of that.
        // That second turn's words may be a voice note's, behind the name Hermes had written there first.
        val words = splitAttachedMedia(said.text.substring(label.range.last + 1))
        val rest = words.text.removePrefix(label.value.trimEnd())
        return copy(text = if (rest.length < words.text.length) rest.trimStart() else rest, sender = name.ifEmpty { "?" }, media = media + said.media + words.media)
    }
    return this
}
