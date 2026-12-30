package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.data.ChatAttachmentStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

/**
 * Finding 8 (REVIEW-LIVE-CHAT-S2): "Send without file" releases the failed file's kept copy at once, not at the sweep. Every other path that drops a row's
 * files does; this one only forgot the attachments. The rule is [ChatAttachmentStore.toRelease], and `sendQueuedWithoutFile` now runs it through
 * `releaseKeptFiles` after the row moves, so the sweep and its cap are for files something else may still name.
 */
class KeptFileReleaseTest {
    @get:Rule val folder = TemporaryFolder()

    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run from the Beacon app, Android project or repository root."
    }

    private fun kept(id: String) = json("id" to id, "name" to "notes.txt", "staged_file" to true)

    @Test fun theFileTheWordsOnlySendDropsGoesAtOnceAndTheRestStay() {
        val store = folder.newFolder("chat-attachments")
        val previous = ChatAttachmentStore.dir
        ChatAttachmentStore.dir = store
        try {
            val dropped = UUID.randomUUID().toString()
            val stillListed = UUID.randomUUID().toString()
            File(store, dropped).writeText("the file that could not get through")
            File(store, stillListed).writeText("a file another row still holds")
            ChatAttachmentStore.deleteAll(ChatAttachmentStore.toRelease(listOf(kept(dropped), kept(stillListed)), setOf(stillListed)))
            assertFalse("the dropped row's kept copy is gone", File(store, dropped).isFile)
            assertTrue("a file another row still lists stays", File(store, stillListed).isFile)
        } finally {
            ChatAttachmentStore.dir = previous
        }
    }

    @Test fun aKeptCopySomethingStillListsIsNotReleased() {
        val id = UUID.randomUUID().toString()
        assertTrue("nothing is released while its row, draft or composer still names it",
            ChatAttachmentStore.toRelease(listOf(kept(id)), setOf(id)).isEmpty())
    }

    @Test fun theWordsOnlySendReleasesTheCopyAfterItsRowMoves() {
        val vm = File(module(), "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val start = vm.indexOf("fun sendQueuedWithoutFile(id: String)")
        assertTrue("sendQueuedWithoutFile is gone", start >= 0)
        val end = vm.indexOf("fun pendingSendTime()", start)
        assertTrue("the function's end is gone", end > start)
        val body = vm.substring(start, end)
        val move = body.indexOf("forgetPendingAttachments(scope, item.submissionId)")
        val release = body.indexOf("releaseKeptFiles(scope, item.attachments)")
        assertTrue("the row's files are forgotten", move >= 0)
        assertTrue("and the kept copy is released when the row moves", release > move)
        assertFalse("the sweep is not the path a tap waits for", body.substring(move, release).contains("sweep"))
        val rule = vm.indexOf("private suspend fun releaseKeptFiles(")
        assertTrue("releaseKeptFiles is gone", rule >= 0)
        assertTrue("releaseKeptFiles releases through the rule this test holds",
            vm.substring(rule).contains("ChatAttachmentStore.toRelease(kept, inUse + commandFiles)"))
    }
}
