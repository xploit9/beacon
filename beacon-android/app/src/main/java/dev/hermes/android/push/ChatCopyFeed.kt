package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.data.ChatCopyTarget
import dev.hermes.android.data.turnEndKinds
import dev.hermes.android.data.validChatSession
import kotlinx.coroutines.withTimeoutOrNull

/**
 * chat-live 435: the rules the foreground notice hold and the push layer share, as pure functions the JVM tests drive directly. The view model itself
 * cannot be built in this project (no Robolectric: `theFirstFrameReadsTheScopeThatSignedIn` in `data/AccountCacheBoundaryTest` records that), so the
 * decisions live here and the view model and the notification job only do the requests and the painting.
 */

/**
 * The account whose chats this process is holding Hermes' notice route for, or null. While it names one, that hold writes every signed-in profile's chat
 * copies, so a push does not read and write the same chat a second time; `KeepConnectedService` is the same stand-down in the background.
 */
object ChatCopyHold { @Volatile var account: Scope? = null }

/** The hold's first wait after a page it could not read, and the floor under its backoff. */
internal const val CHAT_COPY_RETRY_MILLIS = 5_000L

/**
 * Two notices for one chat as one write: the later notice names the chat, and a turn either notice says has ended stays ended, so a completion that arrives
 * while a `chat_changed` write runs is not lost and leaves no dead stream for the next open to attach.
 */
internal fun combinedChatCopy(running: ChatCopyTarget, waiting: ChatCopyTarget): ChatCopyTarget =
    waiting.copy(ended = running.ended || waiting.ended, first = running.first || waiting.first)

/**
 * Whether a notice leaves its chat to the stream that follows it here. Only the chat this process is showing counts, and only while a stream follows it
 * there or the view has already claimed the turn; every other notice writes its rows itself, because no stream of this process ever does.
 */
internal fun noticeLeftToStream(shown: Scope?, target: ChatCopyTarget, follows: Boolean, turnClaimed: Boolean): Boolean =
    shown != null && shown.profile == target.profile && shown.session == target.session && (follows || turnClaimed)

/**
 * Whether a push writes the chat's copy itself: a turn that finished or failed, or a schedule's post, a chat Hermes named, and no other writer already holding that account (the
 * app in front holds Hermes' notice route itself, and Keep connected writes from its own poll). The owner taps the notice and the chat opens on its answer.
 */
internal fun pushWritesChatCopy(kind: String, session: String, holdLive: Boolean, keepConnectedLive: Boolean): Boolean =
    (kind in turnEndKinds || kind == "task_result") && validChatSession(session) && !holdLive && !keepConnectedLive

/** How long a notice's chat copy may take once the notice's own text has posted. */
internal const val CHAT_COPY_WRITE_MILLIS = 20_000L

/**
 * The notice's words, then its chat's copy (Root's re-review of 55ca1a91, finding 8). The text posts first, inside the notice's own budget; the chat's newest
 * rows are read and written only after it, under [budgetMillis] of their own, so a whole-chat answer for a big chat on a slow link can never take the reply's
 * text or its Reply action with it. A path that returns before posting still writes, because the copy's own decision was taken while the route was in hand.
 */
internal suspend fun noticeTextThenChatCopy(budgetMillis: Long = CHAT_COPY_WRITE_MILLIS, postText: suspend () -> Unit, writeCopy: suspend () -> Unit) {
    postText()
    withTimeoutOrNull(budgetMillis) { writeCopy() }
}

/**
 * One chat's notices waiting on its copy: the notice being written now, and the newest that arrived while it ran (Root's reviews, findings 5 and 9). A notice
 * that arrives during a write is kept and run once more after it, never dropped. It is merged only with the notice already waiting, because the write that
 * runs now applies its own ended to the copy; a new turn's notice queued after that write must not inherit an ended turn from the notice the run began with.
 */
internal class ChatCopyQueue(first: ChatCopyTarget) {
    var writing: ChatCopyTarget = first
        private set
    private var waiting: ChatCopyTarget? = null

    /** Keeps [target] for after the write that runs now; a turn either kept notice says has ended stays ended. */
    fun hold(target: ChatCopyTarget) {
        waiting = waiting?.let { combinedChatCopy(it, target) } ?: target
    }

    /** The notice to write next, or null when nothing waits: the run moves on to it, and it is the notice being written. */
    fun take(): ChatCopyTarget? {
        val next = waiting ?: return null
        waiting = null
        writing = next
        return next
    }
}

/**
 * The preference key the hold's per-profile cursors live under. One hold answers for every profile of the account, so its cursors belong to the account:
 * a profile switch then starts ahead of the notices this phone already answered instead of replaying them.
 */
internal fun chatCopyCursorKey(owner: Scope): String = "cursors:${owner.copy(profile = "").key}"

/**
 * The hold's wait after [failures] pages it could not read: 5, 10, 20 and 40 s, then a minute. The hold runs only while Beacon is on screen, so it
 * keeps its own ceiling; Keep connected's backoff now sleeps for minutes after five failures (191), which an open app must never wait out.
 */
internal fun chatCopyRetryMillis(failures: Int): Long = (CHAT_COPY_RETRY_MILLIS shl (failures - 1).coerceIn(0, 4)).coerceAtMost(60_000L)
