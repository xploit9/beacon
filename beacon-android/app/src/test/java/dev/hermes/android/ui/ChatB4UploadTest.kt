package dev.hermes.android.ui

import dev.hermes.android.data.UploadProgress
import dev.hermes.android.data.UploadProgressState
import dev.hermes.android.data.UploadProgressStore
import dev.hermes.android.data.trackUpload
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatB4UploadTest {
    @Test fun acknowledgedPiecesDrivePercentageAndTerminalStates() {
        val key = UploadProgressStore.key("synthetic-scope", "synthetic-attachment")
        try {
            UploadProgressStore.start(key)
            assertNull(UploadProgressStore.states.value[key]?.percent)
            UploadProgressStore.progress(key, 25, 100)
            assertEquals(UploadProgressState.UPLOADING, UploadProgressStore.states.value[key]?.state)
            assertEquals(25, UploadProgressStore.states.value[key]?.percent)
            UploadProgressStore.complete(key)
            assertEquals(UploadProgressState.COMPLETE, UploadProgressStore.states.value[key]?.state)
            assertEquals(100, UploadProgressStore.states.value[key]?.percent)
            UploadProgressStore.fail(key)
            assertEquals(UploadProgressState.FAILED, UploadProgressStore.states.value[key]?.state)
        } finally {
            UploadProgressStore.clear(key)
        }
        assertNull(UploadProgressStore.states.value[key])
    }

    @Test fun stagingMarksCompletionAndFailureWithoutHidingTheError() = runBlocking {
        val complete = UploadProgressStore.key("synthetic-scope", "complete")
        val failed = UploadProgressStore.key("synthetic-scope", "failed")
        try {
            assertEquals("receipt", trackUpload(complete) { "receipt" })
            assertEquals(UploadProgressState.COMPLETE, UploadProgressStore.states.value[complete]?.state)
            val error = runCatching {
                trackUpload(failed) { throw IllegalStateException("synthetic staging failure") }
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertEquals(UploadProgressState.FAILED, UploadProgressStore.states.value[failed]?.state)
        } finally {
            UploadProgressStore.clear(complete)
            UploadProgressStore.clear(failed)
        }
    }

    @Test fun outgoingCardsHookThePendingBubbleAndKeepTheSavedCardPath() {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main").isDirectory }
        val screen = File(root, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText()
        assertTrue("pending sends need outgoing cards", "OutgoingUploadCards" in screen)
        assertTrue("Hermes' saved attachment card must remain", "SecureAttachment(vm, attachment, origin" in screen)
        val operations = File(root, "src/main/java/dev/hermes/android/data/NativeOperations.kt").readText()
        assertTrue("the real staging path emits progress", "trackUpload" in operations)
        val pieces = File(root, "src/main/java/dev/hermes/android/data/AttachmentPieces.kt").readText()
        assertTrue("acknowledged pieces emit progress", "UploadProgressStore.progress" in pieces)
    }
}
