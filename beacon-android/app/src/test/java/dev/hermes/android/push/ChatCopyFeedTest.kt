package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.data.ChatCopyTarget
import dev.hermes.android.data.chatCopyScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * chat-live 435, the reviewed rules of the foreground hold and the push layer: the scope a notice's copy is written under, the account the hold's cursors
 * belong to, the notice that arrives while a write for its chat runs, the retry after a failed page, and the push that writes a copy while the app is away.
 *
 * The view model cannot be built in this project (no Robolectric: `theFirstFrameReadsTheScopeThatSignedIn` in `data/AccountCacheBoundaryTest` records
 * that), so these decisions are pure functions here and the view model and the notification job only make the requests and paint.
 */
class ChatCopyFeedTest {
    private fun scope(profile: String, session: String = "") = Scope("https://hermes.example.com", "owner", profile).session(session)

    @Test fun aNoticeForAnotherProfilesChatIsWrittenUnderThatProfilesScope() {
        // The owner reads profile B while profile A's chat X finishes: X's copy lives under A, which is the copy X's open reads.
        val signedInB = scope("home")
        val chatX = chatCopyScope(signedInB, ChatCopyTarget("work", "chat-x"))
        assertEquals("work", chatX.profile)
        assertEquals("chat-x", chatX.session)
        // The same sign-in, the same server: only the profile and the chat move.
        assertEquals(signedInB.origin, chatX.origin)
        assertEquals(signedInB.owner, chatX.owner)
        assertEquals(signedInB.nativeProvider, chatX.nativeProvider)
        assertNotEquals(signedInB.key, chatX.key)
    }

    @Test fun theHoldsCursorsBelongToTheAccountSoAProfileSwitchReplaysNothing() {
        // One hold answers for every profile of the account, so a switch starts ahead of the notices this phone already answered.
        assertEquals(chatCopyCursorKey(scope("home")), chatCopyCursorKey(scope("work")))
        assertTrue(chatCopyCursorKey(scope("home")).startsWith("cursors:"))
        // Another server or another owner is another account, with its own cursors.
        assertNotEquals(chatCopyCursorKey(scope("home")), chatCopyCursorKey(Scope("https://other.example.com", "owner", "home")))
        assertNotEquals(chatCopyCursorKey(scope("home")), chatCopyCursorKey(Scope("https://hermes.example.com", "someone", "home")))
    }

    @Test fun aNoticeThatArrivesWhileTheChatsWriteRunsIsKept() {
        val running = ChatCopyTarget("work", "chat-x")
        val ending = ChatCopyTarget("work", "chat-x", ended = true)
        // The completion that arrives during a chat_changed write is the one that runs next, and it says the turn is over.
        assertEquals(ending, combinedChatCopy(running, ending))
        // Either order: a turn that has ended cannot be un-ended by the notice that follows it.
        assertTrue(combinedChatCopy(ending, running).ended)
        assertTrue("a schedule's post asks for the first copy, whatever follows it", combinedChatCopy(running.copy(first = true), ending).first)
        assertEquals("work", combinedChatCopy(ending, running).profile)
        assertEquals("chat-x", combinedChatCopy(ending, running).session)
    }

    @Test fun aNoticeQueuedBehindACompletionIsNotMarkedEndedByIt() {
        // Root's re-review, finding 9: the run starts on a completion, and a chat_changed that starts a new turn arrives while that write still runs.
        val changed = ChatCopyTarget("work", "chat-x")
        val ended = ChatCopyTarget("work", "chat-x", ended = true)
        val queue = ChatCopyQueue(ended)
        queue.hold(changed)
        // The write that runs now applies its own ended turn to the copy, so the notice kept for afterwards is the new turn's: not ended, and its copy does
        // not paint idle.
        assertEquals(changed, queue.take())
        assertEquals("the record follows the loop", changed, queue.writing)
        queue.hold(changed)
        val afterTheRunMovedOn = queue.take()
        assertFalse("the completion the run began with is not this notice's turn", requireNotNull(afterTheRunMovedOn).ended)
        assertNull("nothing waits once the run has taken it", queue.take())
    }

    @Test fun aCompletionThatArrivesWhileTheChatsWriteRunsIsStillRun() {
        // The reviewed rule of finding 5, kept: the completion that lands during a chat_changed write is the notice that runs next, and it says the turn ended.
        val changed = ChatCopyTarget("work", "chat-x")
        val ended = ChatCopyTarget("work", "chat-x", ended = true)
        val queue = ChatCopyQueue(changed)
        queue.hold(ended)
        assertEquals(ended, queue.take())
        // Two notices waiting on the same write keep the turn that ended between them.
        queue.hold(changed)
        queue.hold(ended)
        assertEquals(ended, queue.take())
    }

    @Test fun theHoldsRetryBacksOffAndNeverRunsFasterThanItsFirstWait() {
        assertEquals(CHAT_COPY_RETRY_MILLIS, chatCopyRetryMillis(1))
        assertTrue("a page that keeps failing waits longer than the first", chatCopyRetryMillis(6) > CHAT_COPY_RETRY_MILLIS)
        assertTrue("never slower than the backoff's own ceiling", chatCopyRetryMillis(20) <= 60_000L)
        assertTrue(chatCopyRetryMillis(5) >= chatCopyRetryMillis(4))
    }

    @Test fun aFinishedTurnsPushWritesTheChatsCopyWhenNothingElseHoldsIt() {
        assertTrue(pushWritesChatCopy("completion", "chat-x", holdLive = false, keepConnectedLive = false))
        assertTrue(pushWritesChatCopy("failure", "chat-x", holdLive = false, keepConnectedLive = false))
        // A schedule's post stands in its thread: the thread, or its bubble, opens on it.
        assertTrue(pushWritesChatCopy("task_result", "chat-x", holdLive = false, keepConnectedLive = false))
        // A chat changed on another surface says nothing about a turn, and a running turn is not the end of one.
        assertFalse(pushWritesChatCopy("chat_changed", "chat-x", holdLive = false, keepConnectedLive = false))
        assertFalse(pushWritesChatCopy("working", "chat-x", holdLive = false, keepConnectedLive = false))
        // Another writer already has this account: the app in front holds the notices itself, or Keep connected polls them.
        assertFalse(pushWritesChatCopy("completion", "chat-x", holdLive = true, keepConnectedLive = false))
        assertFalse(pushWritesChatCopy("completion", "chat-x", holdLive = false, keepConnectedLive = true))
        // A blank or malformed chat id names nothing to write.
        assertFalse(pushWritesChatCopy("completion", "", holdLive = false, keepConnectedLive = false))
        assertFalse(pushWritesChatCopy("completion", "../etc", holdLive = false, keepConnectedLive = false))
    }
}
