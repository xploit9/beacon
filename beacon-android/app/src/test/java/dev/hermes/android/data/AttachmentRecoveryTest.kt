package dev.hermes.android.data

import dev.hermes.android.pendingPreparingRows
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Item 169: a pick killed at "Preparing…" leaves its chat a row saying "Attach again", never silence. */
class AttachmentRecoveryTest {
    private val previous = ChatAttachmentStore.dir
    private val folder: File = Files.createTempDirectory("attachments").toFile()
    private val scope = Scope("https://hermes.example", "owner", "default", "chat-a")

    @After fun restore() {
        ChatAttachmentStore.dir = previous
        ChatAttachmentStore.isPrivate = { false }
        beaconWasKilled()
        folder.deleteRecursively()
    }
    /** What a pick has written stays on the phone; that it was being copied is known to the process only. */
    private fun beaconWasKilled() = ChatAttachmentStore.copying.clear()

    /** A private chat ends with the app, so what it had not sent goes at the next start; an ordinary chat's file waits its week. */
    @Test fun aPrivateChatsFilesAreUsableUntilTheNextStartAndTheirNamesAreNeverSaved() {
        val privateChat = scope.copy(session = "private-chat")
        val open = "5f9a5f6e-6a0a-4f7b-9c4d-123456789abc"; val hidden = "6f9a5f6e-6a0a-4f7b-9c4d-123456789abc"; val killed = "7f9a5f6e-6a0a-4f7b-9c4d-123456789abc"
        fun item(id: String, chat: Scope) = json("id" to id, "staged_file" to true, "scope_key" to chat.key)
        fun picked(id: String, chat: Scope) = ChatAttachmentStore.adopt(ChatAttachmentStore.preparingFile(id, chat, "$id.pdf").apply { writeText("synthetic") }, id, chat.copy(session = ""))
        ChatAttachmentStore.dir = folder
        ChatAttachmentStore.isPrivate = { it == privateChat }
        val kept = picked(open, scope)
        val own = picked(hidden, privateChat)
        val partial = ChatAttachmentStore.preparingFile(killed, privateChat, "$killed.pdf").apply { writeText("half") }
        assertEquals("the private file is found and sent as any other", own, ChatAttachmentStore.file(item(hidden, privateChat), privateChat))
        assertEquals(own, ChatAttachmentStore.file(item(hidden, privateChat)))
        val names = File(folder, "preparing.json").readText()
        assertTrue(names, open in names && hidden !in names && killed !in names)

        val started = System.currentTimeMillis() + 60_000
        ChatAttachmentStore.forgetPrivate(own.lastModified())
        assertTrue("this run's own files stay", own.isFile && partial.isFile)
        ChatAttachmentStore.forgetPrivate(started)
        assertFalse("a file of the last run stayed", own.isFile || partial.isFile)
        assertTrue("an ordinary chat's file went", kept.isFile)
    }

    @Test fun aKilledPickComesBackAsAttachAgainAndItsPartialCopyGoes() {
        ChatAttachmentStore.dir = folder
        val upload = "0f9a5f6e-6a0a-4f7b-9c4d-123456789abc"
        val partial = ChatAttachmentStore.preparingFile(upload, scope, "photo.jpg")
        partial.writeText("half a photo")
        beaconWasKilled()
        val rows = ChatAttachmentStore.recovering(scope)
        assertEquals(1, rows.size)
        assertEquals("photo.jpg", rows.single().getString("name"))
        assertEquals(ATTACH_AGAIN, rows.single().getString("error"))
        assertFalse("the partial copy does not survive as a useable file", partial.isFile)
        assertTrue("and it is shown once", ChatAttachmentStore.recovering(scope).isEmpty())
    }

    /** The chat opened again in the same app, back from the file picker: its large file is still being copied. */
    @Test fun aPickStillBeingCopiedIsLeftAloneWhenItsChatOpensAgain() {
        ChatAttachmentStore.dir = folder
        val copying = "8f9a5f6e-6a0a-4f7b-9c4d-123456789abc"; val killed = "9f9a5f6e-6a0a-4f7b-9c4d-123456789abc"
        val partial = ChatAttachmentStore.preparingFile(copying, scope, "large.pdf").apply { writeText("half") }
        assertEquals("a pick that still copies is not offered again", emptyList<String>(), ChatAttachmentStore.recovering(scope).map { it.string("id") })
        assertTrue("and keeps its file", partial.isFile)
        ChatAttachmentStore.preparingFile(killed, scope, "photo.jpg").writeText("half a photo")
        ChatAttachmentStore.copying -= killed
        assertEquals("only the killed pick is offered again", listOf(killed), ChatAttachmentStore.recovering(scope).map { it.string("id") })
        beaconWasKilled()
        assertEquals("and its marker, should the app be killed after all", listOf(copying), ChatAttachmentStore.recovering(scope).map { it.string("id") })
    }

    @Test fun aRecoveredPickAlreadyShownIsNotOfferedTwice() {
        assertEquals(listOf("b", "c"), pendingPreparingRows(
            listOf(json("id" to "a"), json("id" to "b"), json("id" to "c")),
            listOf(json("id" to "a")),
        ).map { it.string("id") })
    }

    @Test fun anAdoptedPickForgetsItsPreparingMarker() {
        ChatAttachmentStore.dir = folder
        val upload = "3f9a5f6e-6a0a-4f7b-9c4d-123456789abc"
        val item = "4f9a5f6e-6a0a-4f7b-9c4d-123456789abc"
        val preparing = ChatAttachmentStore.preparingFile(upload, scope, "notes.txt").apply { writeText("hello") }
        ChatAttachmentStore.adopt(preparing, item, scope)
        ChatAttachmentStore.abandon(upload)
        assertTrue("adoption then abandon leaves no recovered row", ChatAttachmentStore.recovering(scope).isEmpty())
    }

    @Test fun recoveredRowsPutBackForAnotherOpenComeBack() {
        ChatAttachmentStore.dir = folder
        val upload = "5f9a5f6e-6a0a-4f7b-9c4d-123456789abc"
        val partial = ChatAttachmentStore.preparingFile(upload, scope, "photo.jpg").apply { writeText("half") }
        beaconWasKilled()
        val rows = ChatAttachmentStore.recovering(scope)
        assertEquals(1, rows.size)
        assertFalse("the partial copy is gone", partial.isFile)
        ChatAttachmentStore.restorePreparing(scope, rows)
        assertEquals("the row comes back on the next open", listOf("photo.jpg"),
            ChatAttachmentStore.recovering(scope).map { it.getString("name") })
    }

    @Test fun anotherChatsKilledPickIsNotShownAndADismissedOneIsForgotten() {
        ChatAttachmentStore.dir = folder
        ChatAttachmentStore.preparingFile("1f9a5f6e-6a0a-4f7b-9c4d-123456789abc", scope.copy(session = "chat-b"), "other.jpg")
        beaconWasKilled()
        assertTrue(ChatAttachmentStore.recovering(scope).isEmpty())
        val upload = "2f9a5f6e-6a0a-4f7b-9c4d-123456789abc"
        ChatAttachmentStore.preparingFile(upload, scope, "mine.jpg")
        ChatAttachmentStore.abandon(upload)
        assertTrue(ChatAttachmentStore.recovering(scope).isEmpty())
    }

    @Test fun theUploadFilesThePickUnderTheChatsOwnScope() {
        val vm = listOf(File("src/main/java/dev/hermes/android/BeaconViewModel.kt"), File("app/src/main/java/dev/hermes/android/BeaconViewModel.kt"),
            File("beacon-android/app/src/main/java/dev/hermes/android/BeaconViewModel.kt")).first { it.isFile }.readText()
        assertTrue("a killed pick is recovered by the chat it was picked in", "ChatAttachmentStore.preparingFile(id, scope," in vm)
        val adopted = vm.indexOf("publishOnLink { ChatAttachmentStore.adopt(file, item.string(\"id\"), owner, original = fromCamera) }")
        val saved = vm.indexOf("runCatching { checkpointNow() }.onFailure { boxUnsaved = true", adopted)
        assertTrue("the preparing marker goes only once the saved box names the file", adopted >= 0 && saved > adopted &&
            vm.indexOf("ChatAttachmentStore.abandon(id)", adopted) > saved && "if (!boxUnsaved) ChatAttachmentStore.abandon(id)" in vm)
    }
}
