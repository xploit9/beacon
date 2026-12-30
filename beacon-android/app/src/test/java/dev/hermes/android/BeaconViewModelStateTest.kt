package dev.hermes.android

import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.DeviceRemovedFailure
import dev.hermes.android.core.LiveAssistantBoundary
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BeaconViewModelStateTest {
    @Test fun deviceRemovalOpensTheSignInScreenForRemoteAndLoopbackAccounts() {
        assertTrue(endsSignIn(DeviceRemovedFailure()))
        val remote = AppState(origin = "https://remote.example", owner = "alice", authenticated = true, setupComplete = true, setupOrigin = "https://old.example", signInLapsed = true)
        val ended = remote.afterSignInEnded(loopback = false, origin = "https://remote.example", message = "This phone was removed on Hermes.")
        assertFalse(ended.authenticated)
        assertTrue(ended.setupWizard)
        assertFalse(ended.signInLapsed)
        assertEquals("signin", ended.setupStep)
        assertEquals("", ended.owner)
        assertEquals("https://old.example", ended.setupOrigin)
        assertEquals("This phone was removed on Hermes.", ended.error)
        assertTrue("setup, once done, is not asked for again", ended.setupComplete)
        assertFalse("a first setup stays unfinished", remote.copy(setupComplete = false).afterSignInEnded(loopback = false, origin = null, message = "").setupComplete)

        val local = AppState(origin = "http://127.0.0.1:9119", owner = "local", authenticated = true, setupComplete = true)
        val reconnected = local.afterSignInEnded(loopback = true, origin = "http://127.0.0.1:9119", message = "This phone was removed on Hermes.")
        assertEquals("connect", reconnected.setupStep)
        assertFalse("it needs its link again", reconnected.setupComplete)
        assertEquals("http://127.0.0.1:9119", reconnected.setupOrigin)
        assertTrue(reconnected.setupWizard)
    }

    @Test fun theAddressOfAnyHermesPageIsItsServer() {
        for (page in listOf("/sessions", "/sessions?tab=all#top", "?x=1", "#x", "/", "")) for (typed in listOf("https://computer.example.ts.net:9119$page", " computer.example.ts.net:9119$page "))
            assertEquals(typed, "https://computer.example.ts.net:9119", dev.hermes.android.ui.parseBeaconConnectInput(typed))
        // Every other reader of an address still takes a server alone.
        assertTrue(runCatching { dev.hermes.android.core.trustedOrigin("https://computer.example.ts.net:9119/sessions") }.isFailure)
    }

    @Test fun aRefusedSetupAddressStaysInItsFieldWithALineThatSaysWhatToDo() {
        val paste = "Paste the link from your Hermes dashboard."
        for ((typed, line) in listOf("" to paste, "two words" to paste, "ftp://hermes.example/x" to paste, "javascript://hermes.example/x" to paste,
            "https://hermes.example${'@'}other.example/sessions" to paste, "hermes.example${'@'}other.example" to paste, "https://name:word${'@'}hermes.example" to paste,
            "http://hermes.example/sessions" to "Enter an HTTPS site address.")) {
            val refused = requireNotNull(runCatching { dev.hermes.android.ui.parseBeaconConnectInput(typed) }.exceptionOrNull()) { "$typed was taken" }
            // The field starts anew when the address changes, so this one staying is what keeps his words.
            val shown = AppState(setupOrigin = "https://before.example", setupStep = "connect", setupWizard = true).afterSetupAddressRefused(refused)
            assertEquals(typed, "https://before.example", shown.setupOrigin)
            assertEquals(typed, line, shown.error)
            assertEquals("connect", shown.setupStep)
        }
    }

    @Test fun aModelTapShowsAtOnceAndARefusalRestoresOnlyItsOwnOptimism() {
        val old = ChatState(sessionId = "chat", raw = json("model" to "old", "model_provider" to "p"))
        val optimistic = chatWithModelSelection(old, "new", "q")
        assertEquals("new", optimistic.raw.getString("model"))
        assertEquals("q", optimistic.raw.getString("model_provider"))
        assertEquals("old", restoreModelSelection(optimistic, "new", "q", old.raw).raw.getString("model"))
        assertEquals("p", restoreModelSelection(optimistic, "new", "q", old.raw).raw.getString("model_provider"))
        // Hermes' own answer landed first: a late refusal must not overwrite it.
        val echoed = optimistic.copy(raw = optimistic.raw.copy().put("model", "server").put("model_provider", "r"))
        assertSame(echoed, restoreModelSelection(echoed, "new", "q", old.raw))
        // A key the old chat did not have stays absent after a refusal.
        val bare = ChatState(sessionId = "chat", raw = JSONObject())
        assertFalse(restoreModelSelection(chatWithModelSelection(bare, "new", "q"), "new", "q", bare.raw).raw.has("model"))
    }

    @Test fun aSendReadsNoSavedRowAgainAndLeavesTheOldChatAsItWas() {
        val old = ChatState(sessionId = "chat", raw = json("title" to "Chat", "messages" to JSONArray((1..200).map { json("row_id" to it, "role" to "user", "content" to "Row $it") })))
        val before = old.raw.toString()
        val sent = old.sentAs(PendingSend("send-a", Scope("https://h.example", "owner", "default", "chat"), Draft("Synthetic words")), json("admission_id" to "admission-a"))
        assertEquals("send-a", sent.raw.string("_display_submission_id"))
        assertEquals("admission-a", sent.raw.string("_display_admission_id"))
        assertEquals("the chat before it is not changed", before, old.raw.toString())
        assertEquals("rows parsed again", 0, sent.raw.rows("messages").zip(old.raw.rows("messages")).count { (now, then) -> now !== then })
        assertEquals(200, sent.raw.rows("messages").size)
    }

    @Test fun aReasoningTapShowsAtOnceAndARefusalRestoresOnlyItsOwnOptimism() {
        val old = ChatState(sessionId = "chat", raw = json("reasoning_effort" to "low"))
        val optimistic = chatWithReasoningSelection(old, "high")
        assertEquals("high", optimistic.raw.getString("reasoning_effort"))
        assertEquals("low", restoreReasoningSelection(optimistic, "high", old.raw.opt("reasoning_effort")).raw.getString("reasoning_effort"))
        val echoed = optimistic.copy(raw = optimistic.raw.copy().put("reasoning_effort", "medium"))
        assertSame(echoed, restoreReasoningSelection(echoed, "high", old.raw.opt("reasoning_effort")))
        val bare = ChatState(sessionId = "chat", raw = JSONObject())
        assertFalse(restoreReasoningSelection(chatWithReasoningSelection(bare, "high"), "high", null).raw.has("reasoning_effort"))
    }

    /** Hermes' answer to a pick may name no runtime; the name it chose is still a change of the chat on screen, not a write into it. */
    @Test fun aPicksAnswerIsNeverWrittenIntoTheChatOnScreen() {
        val shown = json("model" to "tapped", "runtime_session_id" to "old")
        for (answer in listOf(null, json(), json("runtime_session_id" to "new", "stored_session_id" to "stored"))) {
            val next = carryPickIdentity(shown, answer).put("model", "resolved")
            assertEquals("tapped", shown.getString("model"))
            assertEquals(answer?.string("runtime_session_id").orEmpty().ifBlank { "old" }, next.getString("runtime_session_id"))
        }
    }

    @Test fun aChangeOfOneFieldDoesNotCopyTheWholeHistory() {
        val rows = JSONArray().put(json("role" to "user", "content" to "Synthetic words", "row_id" to 1))
        val old = ChatState(sessionId = "chat", raw = json("messages" to rows, "reasoning_effort" to "low", "model" to "one", "model_provider" to "p"))
        val level = chatWithReasoningSelection(old, "high")
        val model = chatWithModelSelection(level, "two", "q")
        val changes = listOf(level, restoreReasoningSelection(level, "high", "low"), model, restoreModelSelection(model, "two", "q", old.raw),
            turnEventState(old, "goal", json("status" to "active"), LiveAssistantBoundary(), LiveAssistantBoundary()))
        assertEquals("copies of the history", 0, changes.count { it.raw.opt("messages") !== rows })
        assertEquals("the chat before is left as it was", listOf("low", "one", "p", false),
            listOf(old.raw.opt("reasoning_effort"), old.raw.opt("model"), old.raw.opt("model_provider"), old.raw.has("goal")))
    }

    /** fix21c: a model switch keeps the chat on a level the new model offers, with Hermes' own nearest-weaker rule. */
    @Test fun aModelSwitchUsesTheLevelsTheModelOffers() {
        assertEquals("max", supportedReasoningEffort("max", listOf("high", "xhigh", "max")))
        assertEquals("high", supportedReasoningEffort("max", listOf("low", "medium", "high")))
        assertEquals("medium", supportedReasoningEffort("xhigh", listOf("low", "medium")))
        assertEquals("low", supportedReasoningEffort("medium", listOf("low", "high")))
        // A provider's floor is the closest honest match, and "none" is never a degradation target (Hermes' clamp_effort).
        assertEquals("medium", supportedReasoningEffort("low", listOf("medium", "high")))
        assertEquals("low", supportedReasoningEffort("none", listOf("low", "high")))
        // Unknown support and bespoke provider words stay as they are.
        assertEquals("bespoke", supportedReasoningEffort("bespoke", listOf("low")))
        assertEquals("max", supportedReasoningEffort("max", emptyList()))
    }

    @Test fun registeredAssistantConversationIsAdoptedOnlyWhenItChanges() {
        assertEquals("shared-chat", assistantConversationToAdopt("phone-chat", "shared-chat"))
        assertNull(assistantConversationToAdopt("shared-chat", "shared-chat"))
        assertNull(assistantConversationToAdopt("phone-chat", ""))
        assertNull(assistantConversationToAdopt("phone-chat", null))
    }

    @Test fun registeredConversationOpensOnlyForTheOriginalChatInTheSameScope() {
        val profile=Scope("https://hermes.example", "owner", "default")
        assertEquals("shared-chat",assistantConversationToSelect(profile.session("phone-chat"),"phone-chat",profile,"phone-chat","shared-chat",true,""))
        assertNull(assistantConversationToSelect(profile.copy(profile="other").session("phone-chat"),"phone-chat",profile,"phone-chat","shared-chat",true,""))
        assertNull(assistantConversationToSelect(profile.session("other-chat"),"other-chat",profile,"phone-chat","shared-chat",true,""))
        assertNull(assistantConversationToSelect(profile.session("phone-chat"),"phone-chat",profile,"phone-chat","phone-chat",true,""))
        assertNull(assistantConversationToSelect(profile.session("phone-chat"),"phone-chat",profile,"phone-chat","shared-chat",false,""))
        assertNull(assistantConversationToSelect(profile.session("phone-chat"),"phone-chat",profile,"phone-chat","shared-chat",true,"streaming"))
    }

    @Test fun serverRequestPromptIsShownAndAnExplicitNullPendingClearsIt() {
        val request = JSONObject("{\"approval_id\":\"queue-1\",\"command\":\"ls\"}")
        assertEquals("queue-1", pendingPrompt(request)?.optString("approval_id"))
        assertEquals("queue-2", pendingPrompt(JSONObject("{\"pending\":{\"approval_id\":\"queue-2\"}}"))?.optString("approval_id"))
        assertNull(pendingPrompt(JSONObject("{\"pending\":null}")))
    }

    @Test fun releasedAssistantTabValueMigrates() {
        assertEquals("Beacon", migratedTab("Xara"))
        assertEquals("Chat", migratedTab("Chat"))
    }

    @Test fun terminalCompletionReleasesStreamAndKeepsUnconfirmedOutputVisible() {
        val status = "Reply ended · final reply not confirmed; live output retained"
        val running = ChatState(
            sessionId = "chat",
            streamId = "runtime",
            liveText = "partial answer",
            liveReasoning = "working notes",
            liveTools = listOf(JSONObject("{\"name\":\"terminal\"}")),
            status = status,
        )

        val ended = releaseTerminalChat(running, "runtime", replyConfirmed = false, terminalStatus = status)

        assertEquals("", ended.streamId)
        assertEquals("", ended.liveText)
        assertEquals("", ended.liveReasoning)
        val retained = ended.raw.getJSONArray("_unconfirmed_replies").getJSONObject(0)
        assertEquals("partial answer", retained.optString("text"))
        assertEquals("working notes", retained.optString("reasoning"))
        assertEquals(false, retained.opt("actionable"))
        assertTrue(ended.liveTools.isEmpty())
        assertEquals(status, ended.status)
        val newer = running.copy(streamId = "new-runtime")
        assertSame(newer, releaseTerminalChat(newer, "runtime", replyConfirmed = false, terminalStatus = status))
    }

    @Test fun confirmedTerminalReplyClearsTransientOutput() {
        val running = ChatState(streamId = "runtime", liveText = "complete", liveReasoning = "notes", liveTools = listOf(JSONObject()))

        val ended = releaseTerminalChat(running, "runtime", replyConfirmed = true, terminalStatus = "")

        assertEquals("", ended.streamId)
        assertEquals("", ended.liveText)
        assertEquals("", ended.liveReasoning)
        assertTrue(ended.liveTools.isEmpty())
    }

    @Test fun aChatSwitchDuringTheAttachmentSaveNeverWritesIntoTheNewConversation() {
        val display = JSONArray().put(json("name" to "image.png", "mime" to "image/png"))
        val shown = (0 until display.length()).mapNotNull { display.optJSONObject(it) }
        val source = ChatState(sessionId = "chat-a", messages = listOf(Message("101", "user", "Synthetic source message")),
            raw = json("messages" to JSONArray().put(json("row_id" to 101, "role" to "user", "attachments" to JSONArray()))))
        val switched = ChatState(sessionId = "chat-b", messages = listOf(Message("101", "user", "Another chat's coincident row")),
            raw = json("messages" to JSONArray().put(json("row_id" to 101, "role" to "user", "attachments" to JSONArray()))))
        var current = true
        // The first gate passed; the owner switched chats while the attachment cache wrote on IO.
        current = false
        val afterSwitch = boundAttachmentChat(switched, { current }, "101", display, shown)
        assertSame("a switch during the save leaves the newly opened chat untouched", switched, afterSwitch)
        assertTrue(afterSwitch.messages.single().attachments.isEmpty())
        assertTrue(afterSwitch.raw.rows("messages").single().rows("attachments").isEmpty())
        // The same chat still receives its display attachments.
        current = true
        val same = boundAttachmentChat(source, { current }, "101", display, shown)
        assertEquals("image.png", same.messages.single().attachments.single().string("name"))
        assertEquals("image.png", same.raw.rows("messages").single().rows("attachments").single().string("name"))
    }

    @Test fun aNoticeOnlyCarriesItsOwnListedTitleIntoSelection() {
        val account = Scope("https://example.test", "owner", "default")
        val row = json("session_id" to "chat", "title" to "From this profile")
        val screen = AppState(origin = account.origin, owner = account.owner, profile = account.profile, authenticated = true,
            sessions = listOf(json("session_id" to "chat", "profile" to "other", "title" to "Wrong profile"), row))
        val title = screen.noticeTitle(account, "chat")
        assertEquals("From this profile", chatOnSelection(ChatState(), "chat", title, "").title)
        assertEquals("a notice of another profile takes that profile's row", "Wrong profile", screen.noticeTitle(account.copy(profile = "other"), "chat"))
        assertEquals("", screen.noticeTitle(account.copy(profile = "third"), "chat"))
        assertEquals("", screen.noticeTitle(account.copy(owner = "another"), "chat"))
        assertEquals("", screen.noticeTitle(account.copy(origin = "https://elsewhere.test"), "chat"))
        assertEquals("", screen.noticeTitle(account, "missing"))
        assertEquals("", screen.copy(authenticated = false).noticeTitle(account, "chat"))
    }

    @Test fun reselectingTheOpenChatKeepsItsVisibleTranscriptOnScreen() {
        val transcript = listOf(Message("row-1", "assistant", "Kept on screen"))
        val open = ChatState(sessionId = "chat", messages = transcript, raw = JSONObject().put("messages", JSONArray()),
            liveText = "still working", projectionReady = true)

        val selected = chatOnSelection(open, "chat", "New title", "high")

        assertEquals("chat", selected.sessionId)
        assertTrue(selected.projectionReady)
        assertEquals(transcript, selected.messages)
        assertEquals("still working", selected.liveText)
        // A chat still loading keeps its skeleton until its own read completes.
        assertFalse(chatOnSelection(open.copy(projectionReady = false), "chat", "", "").projectionReady)
        // A different chat is not shown with the previous one's transcript.
        val other = chatOnSelection(open, "other", "", "high")
        assertEquals("other", other.sessionId)
        assertEquals("a title nobody knows yet is not called a new chat", "", other.title)
        assertEquals("high", other.sessionReasoningEffort)
        assertFalse(other.projectionReady)
        assertTrue(other.messages.isEmpty())
    }

    @Test fun oldCompletionCannotReleaseANewerSubmissionSharingTheCanonicalRuntime() {
        val newer = ChatState(sessionId = "chat", streamId = "chat", liveText = "New turn still working", status = "Responding",
            raw = JSONObject().put("_display_submission_id", "new-submission"))
        assertSame(newer, releaseTerminalChat(newer, "chat", replyConfirmed = true, terminalStatus = "", submission = "old-submission"))
        assertSame(newer, releaseTerminalChat(newer, "chat", replyConfirmed = false, terminalStatus = "Old turn ended", submission = "old-submission"))
        val same = releaseTerminalChat(newer, "chat", replyConfirmed = false, terminalStatus = "", submission = "new-submission")
        assertEquals("", same.streamId)
        assertEquals("New turn still working", same.raw.getJSONArray("_unconfirmed_replies").getJSONObject(0).getString("text"))
    }
}
