package dev.hermes.android.ui

/** A measured transcript row in viewport pixels. */
internal data class TranscriptRowBox(val offset: Int, val size: Int, val isTail: Boolean = false)

/** The next move that keeps the transcript at its tail. */
internal sealed interface TranscriptFollowMove {
    data class ToItem(val index: Int) : TranscriptFollowMove
    data class By(val px: Float) : TranscriptFollowMove
    data object Stop : TranscriptFollowMove
}

/**
 * While a long reply streams, following stops before its first line leaves the top of the viewport, so the owner
 * reads the reply from the start. [bypass] is set by Jump-to-latest and follows the rest of that reply to the tail.
 */
internal fun transcriptFollowMove(
    streaming: Boolean,
    bypass: Boolean,
    viewportTop: Int,
    visibleBottom: Int,
    targetIndex: Int,
    tail: TranscriptRowBox?,
    live: TranscriptRowBox?,
    alignCall: Boolean = false,
): TranscriptFollowMove? {
    val liveLimit = if (streaming && !bypass) live else null
    if (tail == null) {
        if (liveLimit != null && !liveLimit.isTail && liveLimit.offset - viewportTop <= 1) return TranscriptFollowMove.Stop
        return TranscriptFollowMove.ToItem(targetIndex)
    }
    val delta = (tail.offset + tail.size - visibleBottom).toFloat()
    // A later post can push the active record above the viewport's end.
    if (alignCall && delta < -.5f) return TranscriptFollowMove.By(delta)
    if (delta <= 0.5f) return null
    if (liveLimit != null) {
        val room = (liveLimit.offset - viewportTop).toFloat()
        if (room <= 1f || delta > room) return TranscriptFollowMove.Stop
    }
    return TranscriptFollowMove.By(delta)
}

/** How many nonblank lines the live reply holds, its sealed segments and live words together; the count on the jump-to-latest control uses it while the tail is below. */
internal fun liveReplyLineCount(text: String, sealed: List<String> = emptyList()): Int =
    (sealed + text).sumOf { part -> part.lineSequence().count { it.isNotBlank() } }

/**
 * Row 42: the jump-to-latest control says "Needs you" only while this chat waits on a card no one can see: the keys its prompt
 * items are drawn with are known, and [inView] holds none of them.
 */
internal fun waitingCardBelow(promptKeys: List<String>, inView: (Any?) -> Boolean): Boolean =
    promptKeys.isNotEmpty() && promptKeys.none(inView)

/**
 * Row 42: the waiting cards are the transcript's last items, with at most one line under them, so the first card's index is
 * known without laying the end out: [cards] of them are drawn and [lineAfter] says that one line stands. The list stops at its
 * own end for a card that fits, and at the card's first line for a taller one.
 */
internal fun waitingCardIndex(itemCount: Int, cards: Int, lineAfter: Boolean): Int =
    (itemCount - cards - (if (lineAfter) 1 else 0)).coerceAtLeast(0)
