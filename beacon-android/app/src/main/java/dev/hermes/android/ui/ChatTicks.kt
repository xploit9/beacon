package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.NOT_SENT_OUTCOMES
import dev.hermes.android.UNCONFIRMED_OUTCOME
import dev.hermes.android.isNoteCompletion
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.queuedBehindAnotherTurn

/** Where an own message stands: still on the phone (a clock), with Hermes (two grey), answered or being answered (two blue). */
internal enum class SendTick { Pending, Delivered, Answered }

internal fun sendTickLabel(tick: SendTick): String = when (tick) {
    // A clock also covers a send whose outcome is not known, when Hermes may already have the message: never say "not sent".
    SendTick.Pending -> "Not confirmed yet"
    SendTick.Delivered -> "Delivered"
    SendTick.Answered -> "Answered"
}
internal fun sendTickCount(tick: SendTick): Int = if (tick == SendTick.Pending) 0 else 2
internal fun sendTickBlue(tick: SendTick): Boolean = tick == SendTick.Answered

private const val BLUE_FOR_DARK_BUBBLES = 0xFF2196F3L
private const val BLUE_FOR_LIGHT_BUBBLES = 0xFF1565C0L

/** WCAG relative luminance of an ARGB colour (alpha ignored). */
internal fun relativeLuminance(argb: Long): Double {
    fun channel(shift: Int): Double {
        val v = ((argb shr shift) and 0xFF) / 255.0
        return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
}

/** WCAG contrast ratio of two ARGB colours. */
internal fun contrastRatio(a: Long, b: Long): Double {
    val la = relativeLuminance(a); val lb = relativeLuminance(b)
    return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
}

private val tickBlueByBubble = ByteBudgetLru<Long, Long>(4096)

/** The blue of the two ticks of an answered message: the one of two blues that reads better on this bubble colour (a light bubble needs the darker blue). */
internal fun answeredTickBlueArgb(bubbleArgb: Long): Long {
    tickBlueByBubble.get(bubbleArgb)?.let { return it }
    val blue = if (contrastRatio(BLUE_FOR_LIGHT_BUBBLES, bubbleArgb) > contrastRatio(BLUE_FOR_DARK_BUBBLES, bubbleArgb)) BLUE_FOR_LIGHT_BUBBLES else BLUE_FOR_DARK_BUBBLES
    tickBlueByBubble.put(bubbleArgb, blue, 32)
    return blue
}

/** The tick of a message Hermes has saved. */
internal fun historySendTick(answered: Boolean): SendTick = if (answered) SendTick.Answered else SendTick.Delivered

/**
 * The tick of a message the phone still tracks. Until Hermes is known to hold it, it is one tick: a message of unknown outcome is not
 * called delivered, and one Hermes cancelled before it started (it lives in the queue box as "Not sent") is never shown as delivered or answered.
 * A turn that completed was answered: two blue ticks, with or without a reply row after it. A turn that failed, was rejected or was interrupted was
 * started by Hermes but not answered (Root's rule, TURN-121: blue only once answer words arrive), so it is blue only when a reply row follows it.
 */
internal fun localSendTick(message: QueuedMessage, answered: Boolean): SendTick = when (message.state) {
    // Blue needs real data for this message. One Hermes still holds as queued behind another turn has none: two grey ticks, whatever streams or follows it.
    // It turns blue when a frame of its own turn arrives (QueuedMessage.afterTurnFrame) or a receipt says started.
    "accepted" -> if (message.queuedBehindAnotherTurn()) SendTick.Delivered else historySendTick(answered)
    "sent" -> historySendTick(answered)
    "settled" -> when {
        message.outcome == "completed" -> SendTick.Answered
        // A row id from Hermes means Hermes holds the message, whatever its turn did afterwards.
        (message.outcome in NOT_SENT_OUTCOMES || message.outcome == UNCONFIRMED_OUTCOME) && message.rowId.isBlank() -> SendTick.Pending
        else -> historySendTick(answered)
    }
    else -> SendTick.Pending
}

/** Rows that are Beacon's own words to the owner but not a reply to a message: alerts, call lines, and results of background work. */
private val NOT_A_REPLY = setOf("async_delegation_complete", "process_complete", "failed_turn")
/** Hermes' own boundary row of a turn that failed or was stopped ("Your request was not processed…", agent/turn_failure_copy.py FAILED_TURN_DISPLAY_KIND). */
private fun closesAFailedTurn(message: Message): Boolean = message.role == "assistant" && message.displayKind == "failed_turn"

private fun isBeaconReply(message: Message): Boolean =
    message.role == "assistant" && message.completion == null && !message.automatic && !message.id.startsWith("alert:") && !message.id.startsWith("call:") && message.displayKind !in NOT_A_REPLY &&
        // Only answer words, or a file or media sent back, answer a message: a row that only calls a tool (or only reasons) does not (chat join, live 17 Nov).
        (message.text.isNotBlank() || message.attachments.isNotEmpty() || message.media.isNotEmpty())

/**
 * The own messages Beacon has answered: an assistant reply comes after them in the chat, or [replying] (a reply is streaming now, below
 * everything shown). Read from the rows the chat shows, never guessed from a timer.
 *
 * This is only about the rows and the live reply. A phone copy Hermes still holds as queued behind another turn is held back by [localSendTick] itself,
 * from the admission status Hermes gave, so neither this streaming reply nor a reply row after it makes that copy blue.
 */
internal fun answeredOwnMessageIds(messages: List<Message>, replying: Boolean): Set<String> {
    val answered = HashSet<String>()
    var replyFollows = replying
    for (message in messages.asReversed()) {
        val said = answersBefore(message)
        if (said != null) replyFollows = said
        else if (replyFollows && isOwnMessage(message)) answered += message.id
    }
    return answered
}

/** Whether [message] answers the own message before it; null where it says nothing about that. */
private fun answersBefore(message: Message): Boolean? = when {
    // A note begins its own turn: the reply after it answers that turn, never an owner message before it.
    message.isNoteCompletion -> false
    isBeaconReply(message) -> true
    // Hermes closed that turn as failed: a later reply answers what came after it, never what Hermes did not answer (Root's rule, TURN-121).
    closesAFailedTurn(message) -> false
    else -> null
}

/** Whether [rows], the ones after a page of older messages, answer that page's last own message. */
internal fun replyComesNext(rows: Sequence<Message>): Boolean = rows.firstNotNullOfOrNull(::answersBefore) ?: false

/** A steer is marked in its bubble; Hermes' saved row names it, and so does the phone's own copy. */
internal fun isSteerMessage(message: Message): Boolean = message.displayKind == "steer"
internal fun isSteerMessage(message: QueuedMessage): Boolean = message.kind == "steer"

/** The empty composer's hint while a reply runs: what Send will do, in the same words as the pill. */
internal fun busyComposerPlaceholder(hasFiles: Boolean, busyAction: String): String =
    if (hasFiles || busyAction == "queue") "Queue a message…" else "Steer the reply…"
