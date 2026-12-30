package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.DeviceRemovalAuthority
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

/**
 * CHAT-121 follow-up 7: a sign-out from Hermes' side (Hermes removed this phone; BeaconMessagingService's deviceRemoved, through forgetAfterDeviceRemoval)
 * clears the large files kept on this phone for sends, as the owner's own sign-out does, even when the other cleanup fails. Synthetic files only.
 */
class DeviceRemovalCleanupTest {
    @get:Rule val folder = TemporaryFolder()

    private fun account(owner: String) = Scope("https://native.example", owner, "default", nativeProvider = "basic")
    private fun current(scope: Scope) = DeviceRemovalAuthority(scope) { action -> action(); true }
    private fun adopt(scope: Scope): java.io.File {
        val id = UUID.randomUUID().toString()
        return ChatAttachmentStore.adopt(folder.newFile("picked-$id").apply { writeBytes(ByteArray(1024) { 7 }) }, id, owner = scope)
    }

    @Test fun aSignOutFromHermesSideClearsTheKeptCopies() {
        val previous = ChatAttachmentStore.dir
        ChatAttachmentStore.dir = folder.newFolder("chat-attachments")
        val scope = account("synthetic-removed-owner")
        val removal = current(scope)
        try {
            val kept = List(2) { adopt(scope) }
            assertTrue(kept.all { it.isFile })
            val ran = mutableListOf<String>()
            // Each cleanup runs as deviceRemoved launches it; the saved screens' cleanup fails here and the kept files go all the same.
            forgetAfterDeviceRemoval(removal, { step -> runBlocking { step() } }) { ran += "screens"; error("Synthetic: the screen cache could not be read") }
            assertEquals(listOf("screens"), ran)
            assertTrue("every kept copy is gone: $kept", kept.none { it.exists() })
            assertTrue(ChatAttachmentStore.dir!!.listFiles().isNullOrEmpty())
        } finally { ChatAttachmentStore.dir = previous }
    }

    /** REVIEW-DELTA15 must 5: the staged-file purge belongs to the removed account, not every account on the phone. */
    @Test fun aRemovalPurgesOnlyItsAccountsKeptCopy() {
        val previous = ChatAttachmentStore.dir
        ChatAttachmentStore.dir = folder.newFolder("chat-attachments")
        try {
            val removed = account("synthetic-removed-owner")
            val keptAccount = account("synthetic-kept-owner")
            val removal = current(removed)
            val gone = adopt(removed)
            val kept = adopt(keptAccount)
            ChatAttachmentStore.clear(removal)
            assertFalse("the removed account's kept copy is purged", gone.exists())
            assertTrue("the other account's kept copy stays", kept.isFile)
        } finally { ChatAttachmentStore.dir = previous }
    }

    /** Sign-out keeps the files of drafts and waiting messages with their rows; a private chat's go, and a removed phone's all go. */
    @Test fun aSignOutKeepsTheFilesHeHasNotSent() {
        val previous = ChatAttachmentStore.dir
        val wasPrivate = ChatAttachmentStore.isPrivate
        ChatAttachmentStore.dir = folder.newFolder("chat-attachments")
        ChatAttachmentStore.isPrivate = { it.session == "private-chat" }
        try {
            val owner = account("synthetic-signed-out-owner")
            val picture = adopt(owner.session("chat-a"))
            val secret = adopt(owner.session("private-chat"))
            val half = ChatAttachmentStore.preparingFile(UUID.randomUUID().toString(), owner.session("chat-a"), "half.jpg").apply { writeText("half") }
            ChatAttachmentStore.clear(current(owner).apply { signedOut = true })
            assertTrue("the draft's picture stays", picture.isFile && half.isFile)
            assertTrue("and the row of the pick that was cut off", "half.jpg" in java.io.File(ChatAttachmentStore.dir!!, "preparing.json").readText())
            assertFalse("the private chat's file goes", secret.exists())
            ChatAttachmentStore.clear(current(owner))
            assertFalse("a removed phone keeps none", picture.exists() || half.exists())
        } finally { ChatAttachmentStore.dir = previous; ChatAttachmentStore.isPrivate = wasPrivate; ChatAttachmentStore.copying.clear() }
    }

    /** Beacon may be closed when the phone is removed: what he said in a waiting voice note goes there too. His own sign-out keeps it. */
    @Test fun aRemovedPhoneKeepsNoWordsOfAWaitingVoiceNote() = runBlocking {
        val memory = dev.hermes.android.data.InMemoryProjectionCache()
        val kind = dev.hermes.android.ui.VOICE_NOTE_RETRIES_KIND
        val owner = account("synthetic-removed-owner").copy(profile = "")
        val other = account("synthetic-kept-owner").copy(profile = "")
        listOf(owner, other).forEach { memory.cache.write(it, kind, "{\"synthetic\":{}}", protected = true) }
        suspend fun forget(removal: DeviceRemovalAuthority) = dev.hermes.android.forgetAccountChats(memory.cache, owner, emptyList(), removal)

        forget(current(owner).apply { signedOut = true })
        assertTrue("a sign-out keeps it with its recording", memory.cache.read(owner, kind) != null)
        forget(DeviceRemovalAuthority(owner) { false })
        assertTrue("a removal that no longer counts takes nothing", memory.cache.read(owner, kind) != null)
        forget(current(owner))
        assertEquals("a removed phone keeps none", null, memory.cache.read(owner, kind))
        assertTrue("another account's stays", memory.cache.read(other, kind) != null)
    }

    /** Row 498: the rows that lead to his unsent words wait with them for his return. A removed phone, or Erase, keeps none. */
    @Test fun aSignOutKeepsTheRowsThatLeadToUnsentWords() = runBlocking {
        val memory = dev.hermes.android.data.InMemoryProjectionCache()
        val owner = account("synthetic-signed-out-owner")
        val kind = dev.hermes.android.data.UNSENT_CHATS_KIND
        memory.cache.write(owner, "conversation-index", "{}")
        memory.cache.write(owner, kind, "{\"sessions\":[{\"session_id\":\"project-1\"}]}", protected = true)
        suspend fun forget(removal: DeviceRemovalAuthority) = dev.hermes.android.forgetAccountChats(memory.cache, owner.copy(profile = ""), listOf(owner), removal)

        forget(current(owner).apply { signedOut = true })
        assertEquals("Hermes' list goes", null, memory.cache.read(owner, "conversation-index"))
        assertTrue("his own stays", memory.cache.read(owner, kind) != null)
        forget(current(owner))
        assertEquals("a removed phone keeps none", null, memory.cache.read(owner, kind))
    }

    /** Signing out with a few hundred saved chats took ten seconds: every chat was a write of its own. */
    @Test fun hundredsOfSavedChatsLeaveInAFewWrites() = runBlocking {
        val memory = dev.hermes.android.data.InMemoryProjectionCache()
        val owner = account("synthetic-signed-out-owner")
        val chats = (1..300).map { "chat-$it" }
        memory.cache.write(owner, "conversation-index", json("sessions" to JSONArray(chats.map { json("session_id" to it) })).toString())
        val some = listOf(chats.first(), chats.last()).map(owner::session)
        some.forEach { chat ->
            memory.cache.write(chat, "session", "{\"messages\":[]}")
            memory.cache.write(chat, "side-question", "Synthetic", protected = true)
            memory.cache.write(chat, "draft", "His words", protected = true)
        }
        val before = memory.transactions

        dev.hermes.android.forgetAccountChats(memory.cache, owner.copy(profile = ""), listOf(owner), current(owner).apply { signedOut = true })

        assertTrue("${memory.transactions - before} writes", memory.transactions - before < 100)
        some.forEach { chat ->
            assertEquals(null, memory.read(chat, "session"))
            assertEquals(null, memory.read(chat, "side-question"))
            assertEquals("His words", memory.read(chat, "draft"))
        }
    }

    /** Review fix: a removal also clears half-copied picks and their manifest rows, and leaves another account's alone. */
    @Test fun aRemovalAlsoClearsPreparingPicksAndTheirManifestEntries() {
        val previous = ChatAttachmentStore.dir
        ChatAttachmentStore.dir = folder.newFolder("chat-attachments-preparing")
        try {
            val removed = account("synthetic-removed-owner")
            val keptAccount = account("synthetic-kept-owner")
            val removal = current(removed)
            val gonePartial = ChatAttachmentStore.preparingFile(UUID.randomUUID().toString(), removed.session("chat-a"), "half.jpg").apply { writeText("half") }
            val keptPartial = ChatAttachmentStore.preparingFile(UUID.randomUUID().toString(), keptAccount.session("chat-b"), "keep.jpg").apply { writeText("keep") }
            ChatAttachmentStore.clear(removal)
            assertFalse("the removed account's partial pick is purged", gonePartial.exists())
            assertTrue("the other account's partial pick stays", keptPartial.isFile)
            val manifest = java.io.File(ChatAttachmentStore.dir!!, "preparing.json").readText()
            assertFalse("the removed account's manifest row is gone", "half.jpg" in manifest)
            assertTrue("the other account's manifest row stays", "keep.jpg" in manifest)
            ChatAttachmentStore.copying.clear() // Beacon was killed: only then does a pick come back.
            assertTrue("no row comes back for the removed chat", ChatAttachmentStore.recovering(removed.session("chat-a")).isEmpty())
            assertEquals("the other account's row still recovers", listOf("keep.jpg"),
                ChatAttachmentStore.recovering(keptAccount.session("chat-b")).map { it.getString("name") })
        } finally { ChatAttachmentStore.dir = previous }
    }

    /** REVIEW-DELTA15 must 5: a replacement pairing before the deferred purge is released fences the old proof out. */
    @Test fun aPurgeAfterAReplacementPairingKeepsTheNewLinksKeptCopy() {
        val previous = ChatAttachmentStore.dir
        ChatAttachmentStore.dir = folder.newFolder("chat-attachments")
        try {
            val scope = account("synthetic-replaced-owner")
            var linkCurrent = true
            val removal = DeviceRemovalAuthority(scope) { action -> if (linkCurrent) { action(); true } else false }
            val replacement = adopt(scope)
            linkCurrent = false
            ChatAttachmentStore.clear(removal)
            assertTrue("a stale proof cannot delete the replacement link's kept copy", replacement.isFile)
        } finally { ChatAttachmentStore.dir = previous }
    }

    /** REVIEW-DELTA15 must 5: the deferred attachment step is one of the removal's launched cleanups and is fenced at that point. */
    @Test fun aHeldDeviceRemovalPurgeRunsOnlyWhileItsLinkRemains() {
        val previous = ChatAttachmentStore.dir
        ChatAttachmentStore.dir = folder.newFolder("chat-attachments")
        try {
            val scope = account("synthetic-deferred-owner")
            var linkCurrent = true
            val removal = DeviceRemovalAuthority(scope) { action -> if (linkCurrent) { action(); true } else false }
            val kept = adopt(scope)
            val held = mutableListOf<suspend () -> Unit>()
            forgetAfterDeviceRemoval(removal, { step -> held += step }, {}, {})
            assertEquals("one cleanup for screens, chats and the kept files", 3, held.size)
            linkCurrent = false
            runBlocking { held.forEach { it() } }
            assertTrue("the held purge does nothing after the link changed", kept.isFile)
        } finally { ChatAttachmentStore.dir = previous }
    }

    @Test fun aFailedOrHangingLogoutIsBoundedAndTheOtherCleanupStillRuns() = runBlocking {
        bestEffortDeviceRemovalLogout(50) { throw java.io.IOException("Synthetic: Hermes refused logout") }
        val started = System.nanoTime()
        bestEffortDeviceRemovalLogout(50) { delay(5_000) }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("a hanging logout must be bounded, took $elapsedMs ms", elapsedMs < 2_000L)

        val scope = account("synthetic-logout-failure")
        val removal = current(scope)
        val ran = mutableListOf<String>()
        forgetAfterDeviceRemoval(removal, { step -> runBlocking { step() } }, {}, { ran += "screens" })
        assertEquals(listOf("screens"), ran)
    }
}
