package dev.hermes.android.share

import dev.hermes.android.AppState
import dev.hermes.android.ChatState
import dev.hermes.android.core.Draft
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.ChatAttachmentStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Share into Beacon (4 Nov): what the chooser accepts from other apps, which is untrusted, and when the chosen chat may take it. */
class SharedContentTest {
    private val chatScope = Scope("https://native.example", "owner", "default", "s-a")
    @Test fun aShortcutMustBelongToTheCurrentChatIndex() {
        val index = JSONObject().put("sessions", JSONArray()
            .put(JSONObject().put("session_id", "own-chat"))
            .put(JSONObject().put("session_id", "archived-chat").put("archived", true)))
        assertEquals("own-chat", shortcutChatInIndex("own-chat", index, "assistant"))
        assertEquals("assistant", shortcutChatInIndex("assistant", index, "assistant"))
        assertNull(shortcutChatInIndex("foreign-chat", index, "assistant"))
        assertNull(shortcutChatInIndex("archived-chat", index, "assistant"))
        assertNull(shortcutChatInIndex("own-chat", null, "assistant"))
    }
    private val pkg = "dev.hermes.android"
    private val image = "content://media/external/images/media/42"
    private fun content(text: CharSequence? = null, subject: CharSequence? = null, streams: List<String> = emptyList(), type: (String) -> String? = { "image/jpeg" }) =
        sharedContentOf(text, subject, streams, type, pkg)

    @Test fun plainTextIsKeptAsWrittenAndTrimmed() {
        val shared = content("  Pick up bread\nand milk \n")
        assertEquals("Pick up bread\nand milk", shared.text)
        assertTrue(shared.files.isEmpty())
        assertFalse(shared.isEmpty)
    }

    @Test fun aBareLinkKeepsItsPageTitleAboveIt() {
        assertEquals("Trip ideas\nhttps://example.com/trips", content("https://example.com/trips", "Trip ideas").text)
        // Not when the sender already put the title in the text, and not for ordinary text.
        assertEquals("Trip ideas\nhttps://example.com/trips", content("Trip ideas\nhttps://example.com/trips", "Trip ideas").text)
        assertEquals("see you at 6", content("see you at 6", "Re: dinner").text)
        assertEquals("https://example.com/a", content("https://example.com/a", "").text)
    }

    @Test fun controlCharactersAreDroppedAndNothingIsEmpty() {
        assertEquals("ab", content("a\u0007b").text)
        assertTrue(content(null).isEmpty)
        assertTrue(content("   ").isEmpty)
        assertTrue(content("\u0000\u0001").isEmpty)
    }

    @Test fun textAtTheComposerLimitIsKeptAndOnlyLongerTextIsRefused() {
        val overTheOldLimit = content("x".repeat(40_001))
        assertEquals(40_001, overTheOldLimit.text.length)
        assertFalse(overTheOldLimit.tooLong)
        val atLimit = content("x".repeat(50_000))
        assertEquals(50_000, atLimit.text.length)
        assertFalse(atLimit.tooLong)
        val over = content("x".repeat(50_001))
        assertTrue(over.tooLong)
        assertEquals("", over.text)
    }

    /** CHAT-121 follow-up 3: a document shared from another app reaches the chat as the attach button's files do; before, only images did. */
    @Test fun imagesAndDocumentsFromAnotherAppsContentProviderAreKept() {
        val docx = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        val types = mapOf(image to "image/png", "content://docs/file/7" to "application/pdf", "content://docs/file/8" to docx, "content://docs/file/9" to "text/plain",
            "content://media/external/images/media/43" to "IMAGE/JPEG", "content://media/external/audio/media/5" to "audio/mpeg", "content://media/external/video/media/6" to "video/mp4")
        val shared = content(streams = types.keys.toList(), type = types::get)
        assertEquals(listOf(image, "content://docs/file/7", "content://docs/file/8", "content://docs/file/9", "content://media/external/images/media/43"), shared.files)
        assertFalse("a share with a document is not images only", shared.onlyImages)
        assertTrue(content(streams = listOf(image, "content://media/external/images/media/43")).onlyImages)
        val pdf = content(streams = listOf("content://docs/file/7"), type = { "application/pdf" })
        assertEquals(listOf("content://docs/file/7"), pdf.files)
        assertFalse(pdf.isEmpty)
        assertTrue("audio and video are left out", content(streams = listOf("content://media/external/audio/media/5"), type = { "audio/mpeg" }).isEmpty)
        assertTrue("an item with no known type is left out", content(streams = listOf(image), type = { null }).isEmpty)
    }

    @Test fun aFilePathOrOneOfBeaconsOwnProvidersIsNeverRead() {
        for (uri in listOf(
            "file:///data/data/dev.hermes.android/files/secret.png", "/sdcard/DCIM/a.jpg", "https://example.com/a.png", "intent://x",
            "content://dev.hermes.android.files/shared/a.png", "content://dev.hermes.android.debug.files/shared/a.png", "content://DEV.HERMES.ANDROID.files/a",
            "content://0${'@'}dev.hermes.android.files/a.png", "content://x%40dev.hermes.android.files/a.png", "content:///nothing", "", "content://",
        )) assertFalse(uri, acceptableShareUri(uri, pkg))
        for (uri in listOf(image, "content://com.android.providers.media.documents/document/image%3A5", "content://com.example.gallery.fileprovider/images/1.jpg")) assertTrue(uri, acceptableShareUri(uri, pkg))
        assertFalse("an address longer than any provider uses", acceptableShareUri("content://media/" + "a".repeat(3000), pkg))
    }

    @Test fun manyFilesAreCappedAndTheRestCounted() {
        val streams = (1..SHARE_FILE_LIMIT + 3).map { "content://media/external/images/media/$it" }
        val shared = content(streams = streams)
        assertEquals(streams.take(SHARE_FILE_LIMIT), shared.files)
        assertEquals(3, shared.skippedFiles)
        assertEquals("the same image twice is one", 1, content(streams = listOf(image, image)).files.size)
    }

    @Test fun sharedTextGoesUnderWhatIsAlreadyTypedNeverOverIt() {
        assertEquals("shared", mergeSharedDraft("", "shared"))
        assertEquals("shared", mergeSharedDraft("  \n", "shared"))
        assertEquals("typed so far\n\nshared", mergeSharedDraft("typed so far\n", "shared"))
        assertEquals("typed", mergeSharedDraft("typed", ""))
    }

    @Test fun theChooserNamesWhatWasSharedInOneShortLine() {
        assertEquals("first line", shareSnippet("\n  first line  \nsecond"))
        assertEquals("", shareSnippet("  \n "))
        assertEquals("a".repeat(79) + "…", shareSnippet("a".repeat(200)))
        assertEquals("a".repeat(80), shareSnippet("a".repeat(80)))
    }

    private fun row(id: String, title: String = "Chat $id", vararg extra: Pair<String, Any>) = json("session_id" to id, "title" to title).apply { extra.forEach { put(it.first, it.second) } }
    private fun index(vararg rows: JSONObject) = JSONObject().put("sessions", JSONArray(rows.toList()))

    @Test fun aShareIntoTheAssistantChatIsTheBeaconShare() {
        // Item 434, Root review pass 4, Must 1: the assistant's own chat opens on the Beacon tab, where Picking it from the recents
        // used to run the chat target instead: the open check never came true and the shared text and files were dropped. It is the
        // Beacon destination's share now, and its own row stays out of the recents while this phone knows the handle — the sheet
        // already offers that chat at the top, under its own name.
        assertEquals(ShareTarget.Beacon, shareTargetFor(ShareTarget.Chat("s-a"), assistantChat = true))
        assertEquals("a chat of its own stays that chat", ShareTarget.Chat("s-b"), shareTargetFor(ShareTarget.Chat("s-b"), assistantChat = false))
        assertEquals("the two fixed destinations are untouched", ShareTarget.Beacon, shareTargetFor(ShareTarget.Beacon, assistantChat = true))
        assertEquals(ShareTarget.NewChat, shareTargetFor(ShareTarget.NewChat, assistantChat = true))
        val saved = index(row("a"), row("s-a", "hi"), row("s-lineage", "hi", "_lineage_ids" to JSONArray(listOf("s-a"))), row("s-b", "Dinner"))
        assertEquals(listOf("a" to "Chat a", "s-b" to "Dinner"), recentChats(saved, assistantChat = "s-a"))
        assertEquals("without a handle nothing is known to leave out", 4, recentChats(saved).size)
    }

    @Test fun recentChatsAreTheSavedOnesBeaconCanOpenAsTheyAre() {
        val saved = index(
            row("a"), row("b", "  Dinner  "), row("a", "duplicate"), row("c", "", "source" to "telegram"), row("d", "Pulled in", "is_cli_session" to true),
            row("e", "Old", "archived" to true), row("f", "Read only", "read_only" to true), row("../g"), row("h", "Web", "source" to "webui", "is_cli_session" to true),
        )
        // Messaging-source chats open and send like any other chat, so they stay in the share list.
        assertEquals(listOf("a" to "Chat a", "b" to "Dinner", "c" to "", "d" to "Pulled in", "h" to "Web"), recentChats(saved))
        assertEquals(listOf(SharedRecent("a", "Chat a", ""), SharedRecent("b", "Dinner", ""), SharedRecent("c", "", "telegram"),
            SharedRecent("d", "Pulled in", ""), SharedRecent("h", "Web", "webui")), recentShareChats(saved))
        assertEquals(2, recentChats(index(row("1"), row("2"), row("3")), limit = 2).size)
        assertTrue(recentChats(null).isEmpty())
        assertTrue(recentChats(JSONObject()).isEmpty())
        assertEquals(SHARE_RECENT_LIMIT, recentChats(index(*(1..20).map { row("s$it") }.toTypedArray())).size)
    }

    @Test fun aWaitingShareKeepsItsTargetItsWordsAndItsFilesThroughARoundTrip() {
        val file = JSONObject().put("id", "0b5e0c6a-1e6a-4c56-9a2e-1a2b3c4d5e6f").put("name", "Synthetic summary 2026.pdf").put("staged_file", true)
        val share = SharedDraft("share-1", ShareTarget.Chat("s-a"), "work", Draft("remember the milk", 4, 9, listOf(file)), at = 1_700_000_000_000)
        val back = requireNotNull(SharedDraft.decode(share.encode()))
        assertEquals("the row reads back as it was written", share.encode(), back.encode())
        assertEquals("the time it was shared", 1_700_000_000_000, back.at)
        assertEquals("a chat's own id", ShareTarget.Chat("s-a"), back.target)
        assertEquals(ShareTarget.Beacon, requireNotNull(SharedDraft.decode(SharedDraft("s", ShareTarget.Beacon, "", Draft()).encode())).target)
        assertEquals(ShareTarget.NewChat, requireNotNull(SharedDraft.decode(SharedDraft("s", ShareTarget.NewChat, "", Draft()).encode())).target)
        assertNull("a row with no id is not a share", SharedDraft.decode(JSONObject().put("target", "new").toString()))
        assertNull("nor is one naming no destination", SharedDraft.decode(JSONObject().put("id", "s").toString()))
        assertNull("nor one naming a path", SharedDraft.decode(JSONObject().put("id", "s").put("target", "chat:../x").toString()))
        assertNull("nor a row that is not JSON at all", SharedDraft.decode("not json"))
    }

    @Test fun theChosenChatTakesTheShareOnlyOnceItIsOpenWithItsDraftRestored() {
        val open = ChatState(sessionId = "c1", projectionReady = true)
        val loading = ChatState(sessionId = "c1", projectionReady = false)
        val chatTab = AppState(tab = "Chat")
        assertTrue(shareChatOpen(ShareTarget.Chat("c1"), open, chatTab, beaconOpen = false))
        assertFalse("still loading", shareChatOpen(ShareTarget.Chat("c1"), loading, chatTab, beaconOpen = false))
        assertFalse("another chat is open", shareChatOpen(ShareTarget.Chat("c2"), open, chatTab, beaconOpen = false))
        assertFalse("no chat yet", shareChatOpen(ShareTarget.NewChat, ChatState(), chatTab, beaconOpen = false))
        assertTrue(shareChatOpen(ShareTarget.NewChat, open, chatTab, beaconOpen = false))
        assertFalse("a new chat is still being made", shareChatOpen(ShareTarget.NewChat, open, chatTab.copy(newChatOpening = true), beaconOpen = false))
        val beaconTab = AppState(tab = "Beacon")
        assertTrue(shareChatOpen(ShareTarget.Beacon, open, beaconTab, beaconOpen = true))
        assertFalse("the previous chat is still showing", shareChatOpen(ShareTarget.Beacon, open, beaconTab, beaconOpen = false))
        assertFalse(shareChatOpen(ShareTarget.Beacon, open, beaconTab.copy(beaconOpening = true), beaconOpen = true))
        assertFalse(shareChatOpen(ShareTarget.Beacon, open, beaconTab.copy(beaconError = "x"), beaconOpen = true))
    }

    @Test fun twoSharesAFullPhoneHoldsBothArriveInOrderEachOnce() {
        fun share(id: String, words: String) = PendingShared(chatScope, SharedDraft(id, ShareTarget.NewChat, "default", Draft(words), 1L))
        try {
            holdShare(share("one", "first")); holdShare(share("two", "second")); holdShare(share("two", "second"))
            val box = pendingShares.fold(Draft()) { box, held -> requireNotNull(placeShared(box, held.share.draft, chatScope) { true }.draft) }
            assertEquals("first\n\nsecond", box.text)
        } finally { pendingShares.clear() }
    }
    // S3: a waiting share, saved or held in memory, stays for its own account through a sign-out; Erase and a removed phone delete it.
    @Test fun aSignOutKeepsTheWaitingSharesAndEraseDeletesOnlyThatAccounts() = runBlocking<Unit> {
        val account = chatScope.copy(profile = "", session = "")
        val other = chatScope.copy(owner = "someone-else")
        for (signedOut in listOf(true, false)) try {
            val phone = dev.hermes.android.data.InMemoryProjectionCache()
            phone.write(account, sharedDraftKind("saved"), "{}", protected = true)
            phone.write(account, SHARED_DRAFTS_KIND, JSONArray().put("saved").toString(), protected = true)
            holdShare(PendingShared(chatScope, SharedDraft("held", ShareTarget.NewChat, "default", Draft("mine"), 1L)))
            holdShare(PendingShared(other, SharedDraft("theirs", ShareTarget.NewChat, "default", Draft("theirs"), 1L)))
            val removal = dev.hermes.android.data.DeviceRemovalAuthority(account) { remove -> remove(); true }.also { it.signedOut = signedOut }
            dev.hermes.android.forgetAccountChats(phone.cache, account, listOf(account), removal)
            assertEquals("the saved share", signedOut, phone.read(account, sharedDraftKind("saved")) != null)
            assertEquals("its list", signedOut, phone.read(account, SHARED_DRAFTS_KIND) != null)
            assertEquals("the held shares", if (signedOut) listOf("held", "theirs") else listOf("theirs"), pendingShares.map { it.share.id })
        } finally { pendingShares.clear() }
    }
    @Test fun aShareNeverComparesItsTextWithTheBox() {
        // Must 4: the same characters already in the box are no reason to drop a share; only its own id stops a double.
        val base = Draft("https://example.com/abc")
        val placed = requireNotNull(placeShared(base, Draft("https://example.com/a"), chatScope) { true }.draft)
        assertEquals("https://example.com/abc" + "\n\n" + "https://example.com/a", placed.text)
    }
    @Test fun aKeptFileIsFoundUnderTheChatItLandsIn() {
        // The copy is kept under the account and claimed for the chat at delivery; a send then looks it up by the chat's key.
        val folder = kotlin.io.path.createTempDirectory("shared-claim").toFile()
        val account = chatScope.copy(session = "")
        val id = "0b5e0c6a-1e6a-4c56-9a2e-1a2b3c4d5e6f"
        try {
            ChatAttachmentStore.dir = folder
            ChatAttachmentStore.adopt(java.io.File(folder, "picked").apply { writeText("%PDF-1.4 synthetic") }, id, account)
            val item = JSONObject().put("id", id).put("name", "Synthetic summary 2026.pdf").put("staged_file", true).put("scope_key", account.key)
            val placed = requireNotNull(placeShared(Draft("hi"), Draft("", 0, 0, listOf(item)), chatScope) { ChatAttachmentStore.file(it, chatScope) != null }.draft)
            assertEquals("the kept copy is found", 1, placed.attachments.size)
            assertEquals(chatScope.key, placed.attachments.single().string("scope_key"))
        } finally { ChatAttachmentStore.dir = null; folder.deleteRecursively() }
    }

}
