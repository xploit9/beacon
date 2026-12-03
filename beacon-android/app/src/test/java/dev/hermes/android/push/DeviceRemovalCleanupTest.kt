package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.DeviceRemovalAuthority
import kotlinx.coroutines.runBlocking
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
}
