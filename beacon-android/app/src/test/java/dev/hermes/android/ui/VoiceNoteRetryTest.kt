package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.ChatAttachmentStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VoiceNoteRetryTest {
    private val firstScope = Scope("https://example.com", "owner", "default", "chat-one")
    private val secondScope = Scope("https://example.com", "owner", "default", "chat-two")

    private fun temp(name: String) = File.createTempFile(name, ".m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    private fun retry(scope: Scope, file: File, message: String = "Couldn't transcribe the voice note. Try again.") =
        VoiceNoteRetry(scope, VoiceNoteClip(file, durationMs = 1_200L), listOf(.2f, .8f), message)

    @Test fun aFailedRecordingStaysForRetryUntilTheAttachmentOwnsIt() {
        val file = temp("voice-retry")
        try {
            val store = VoiceNoteRetryStore()
            val pending = retry(firstScope, file)
            assertTrue(store.keep(pending, store.begin(firstScope)))
            assertEquals(pending.clip, store.values[firstScope.key]?.clip)
            assertTrue("a failed recording is not deleted", file.isFile)
            store.complete(firstScope.key)
            assertTrue("after adoption the attachment owns the file", file.isFile)
            assertTrue(store.values.isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test fun explicitDiscardClearsTheStateBeforeDeletingTheTempFile() {
        val file = temp("voice-discard")
        try {
            val store = VoiceNoteRetryStore()
            assertTrue(store.keep(retry(firstScope, file), store.begin(firstScope)))
            store.discard(firstScope.key)
            assertFalse(file.exists())
            assertTrue(store.values.isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test fun aChatSwitchKeepsThePendingRecordingForItsOriginalScope() {
        val file = temp("voice-switch")
        try {
            val store = VoiceNoteRetryStore()
            assertTrue(store.keep(retry(firstScope, file), store.begin(firstScope)))
            assertTrue(store.values.containsKey(firstScope.key))
            assertNull(store.get(secondScope.key))
            assertTrue(store.values.containsKey(firstScope.key))
            assertEquals(file, store.get(firstScope.key)?.clip?.file)
        } finally {
            file.delete()
        }
    }

    @Test fun aSecondRecordingNeverReplacesTheKeptRetryUntilDiscardOrSuccess() {
        val oldFile = temp("voice-old")
        val newFile = temp("voice-new")
        try {
            val store = VoiceNoteRetryStore()
            assertTrue(store.keep(retry(firstScope, oldFile), store.begin(firstScope)))
            assertFalse("one retry per chat: a second clip is refused", store.keep(retry(firstScope, newFile, "Hermes is busy. Wait a moment and try again."), store.begin(firstScope)))
            assertTrue("the kept recording stays and its file is untouched", oldFile.exists())
            assertFalse("the refused second clip is cleaned up", newFile.exists())
            assertEquals(oldFile, store.values[firstScope.key]?.clip?.file)
            store.discard(firstScope.key)
            assertFalse(oldFile.exists())
        } finally {
            oldFile.delete()
            newFile.delete()
        }
    }

    @Test fun aRetryWhoseClipWasAdoptedKeepsTheNewFileUnderItsAttachmentId() {
        val oldFile = temp("voice-adopted-old")
        val adopted = temp("voice-adopted-new")
        try {
            val store = VoiceNoteRetryStore()
            assertTrue(store.keep(retry(firstScope, oldFile), store.begin(firstScope)))
            // voiceNoteAttachment moves the clip to a new attachment id; a refused send keeps the retry on the new path.
            assertTrue(oldFile.delete())
            assertTrue(store.keep(retry(firstScope, adopted, "Wait for the current reply first.")
                .copy(attachmentId = "11111111-2222-3333-4444-555555555555"), store.begin(firstScope)))
            assertEquals(adopted, store.values[firstScope.key]?.clip?.file)
            assertTrue("the adopted file stays for Retry", adopted.exists())
            assertEquals("11111111-2222-3333-4444-555555555555", store.values[firstScope.key]?.attachmentId)
        } finally {
            oldFile.delete()
            adopted.delete()
        }
    }

    @Test fun anOlderAttemptCannotReplaceOrDeleteANewerPendingRecording() {
        val olderFile = temp("voice-older")
        val newerFile = temp("voice-newer")
        try {
            val store = VoiceNoteRetryStore()
            val older = store.begin(firstScope)
            val newer = store.begin(firstScope)
            assertTrue(store.keep(retry(firstScope, newerFile), newer))
            assertFalse("an older completion cannot replace the newer retry", store.keep(retry(firstScope, olderFile), older))
            assertEquals(newerFile, store.values[firstScope.key]?.clip?.file)
            assertFalse("the stale attempt drops only its own clip", olderFile.exists())
            assertTrue("the newer pending recording stays", newerFile.exists())
        } finally {
            olderFile.delete()
            newerFile.delete()
        }
    }

    @Test fun aNewAttemptOrDiscardInvalidatesAnOlderCompletion() {
        val stale = temp("voice-stale")
        val discarded = temp("voice-discarded")
        try {
            val store = VoiceNoteRetryStore()
            val older = store.begin(firstScope)
            store.begin(firstScope)
            assertFalse(store.current(firstScope.key, older))
            assertFalse("a newer attempt invalidates the older completion", store.keep(retry(firstScope, stale), older))
            assertFalse(stale.exists())
            assertTrue(store.values.isEmpty())

            val attempt = store.begin(secondScope)
            store.discard(secondScope.key)
            assertFalse(store.current(secondScope.key, attempt))
            assertFalse("discard invalidates an in-flight completion", store.keep(retry(secondScope, discarded), attempt))
            assertFalse(discarded.exists())
            assertTrue(store.values.isEmpty())
        } finally {
            stale.delete()
            discarded.delete()
        }
    }

    @Test fun aRetryReusesThePendingClipAndSuccessClearsTheState() {
        val file = temp("voice-retry-reuse")
        try {
            val store = VoiceNoteRetryStore()
            assertTrue(store.keep(retry(firstScope, file), store.begin(firstScope)))
            val retry = store.begin(firstScope)
            assertEquals(file, store.get(firstScope.key)?.clip?.file)
            assertTrue(store.current(firstScope.key, retry))
            store.complete(firstScope.key)
            assertTrue(store.values.isEmpty())
            assertTrue("the send owns the clip", file.isFile)
        } finally {
            file.delete()
        }
    }

    @Test fun aRefusedRetryKeepsTheClipAndUpdatesItsMessage() {
        val file = temp("voice-refused-retry")
        try {
            val store = VoiceNoteRetryStore()
            assertTrue(store.keep(retry(firstScope, file), store.begin(firstScope)))
            val attempt = store.begin(firstScope)
            val pending = requireNotNull(store.get(firstScope.key))
            assertTrue(store.keep(pending.copy(message = "Connect to continue."), attempt))
            assertEquals("Connect to continue.", store.values[firstScope.key]?.message)
            assertTrue(file.isFile)
            assertTrue(store.current(firstScope.key, attempt))
        } finally {
            file.delete()
        }
    }

    @Test fun completingASendForgetsTheRetryWithoutDeletingTheAdoptedFile() {
        val file = temp("voice-complete")
        try {
            val store = VoiceNoteRetryStore()
            assertTrue(store.keep(retry(firstScope, file), store.begin(firstScope)))
            store.complete(firstScope.key)
            assertTrue(store.values.isEmpty())
            assertTrue("the sent attachment owns the file now", file.isFile)
        } finally {
            file.delete()
        }
    }

    @Test fun clearingAnAccountLeavesAnotherAccountsRecordingAndAttempt() {
        val store = VoiceNoteRetryStore()
        val other = firstScope.copy(owner = "other")
        val mine = temp("voice-mine")
        val theirs = temp("voice-theirs")
        try {
            val myAttempt = store.begin(firstScope)
            assertTrue(store.keep(retry(firstScope, mine), myAttempt))
            val theirAttempt = store.begin(other)
            assertTrue(store.keep(retry(other, theirs), theirAttempt))
            assertEquals(listOf(other), store.clear(other.copy(profile = "", session = "")) { true }.map { it.scope })
            assertEquals(mine, store.get(firstScope.key)?.clip?.file)
            assertTrue(store.current(firstScope.key, myAttempt))
            assertFalse(store.current(other.key, theirAttempt))
        } finally {
            mine.delete()
            theirs.delete()
        }
    }

    /** An ordinary sign-out takes the private chats' recordings; the others wait, and one still being transcribed keeps its file when it ends. */
    @Test fun aSignOutTakesOnlyThePrivateChatsRecordings() {
        val store = VoiceNoteRetryStore()
        val waiting = temp("voice-waiting")
        val secret = temp("voice-private")
        try {
            val attempt = store.begin(firstScope)
            assertTrue(store.keep(retry(firstScope, waiting), attempt))
            assertTrue(store.keep(retry(secondScope, secret), store.begin(secondScope)))
            assertEquals(listOf(secondScope), store.clear(firstScope.copy(profile = "", session = "")) { it == secondScope }.map { it.scope })
            assertFalse(store.attempting(secondScope.key))
            assertTrue("the attempt that ends after the sign-out keeps its recording", store.keep(retry(firstScope, waiting, "Connect to continue."), attempt))
            assertTrue(waiting.isFile)
        } finally {
            waiting.delete()
            secret.delete()
        }
    }

    @Test fun aRestoredRetryNeverReplacesTheOneThisProcessHolds() {
        val first = temp("voice-restored-first")
        val second = temp("voice-restored-second")
        try {
            val store = VoiceNoteRetryStore()
            assertTrue(store.restore(retry(firstScope, second)))
            assertFalse(store.restore(retry(firstScope, first)))
            assertEquals(second, store.values[firstScope.key]?.clip?.file)
            assertTrue("the rejected restore leaves its file for the caller's cleanup", first.exists())
        } finally {
            first.delete()
            second.delete()
        }
    }

    @Test fun aSavedRetryRoundTripsOnlyForItsOwnAccountWithItsClipPresent() {
        val file = temp("voice-manifest")
        try {
            val pending = retry(firstScope, file, "Wait for the current reply first.")
                .copy(transcript = "Remember the milk", attachmentId = "11111111-2222-3333-4444-555555555555")
            val second = retry(secondScope, file).copy(attachmentId = "22222222-3333-4444-5555-666666666666")
            val account = firstScope.copy(profile = "", session = "")
            val other = Scope("https://other.example", "owner", "default", "chat-one")
            val manifest = voiceNoteRetryManifest(null, listOf(firstScope.key, secondScope.key)) { if (it == firstScope.key) pending else second }
            assertEquals(2, manifest.length())
            val restored = restoreVoiceNoteRetriesFromManifest(manifest.toString(), account, { false }, { _, _ -> false }) { _, _ -> file }
            assertEquals(setOf(pending, second), restored.retries.toSet())
            assertTrue(restored.droppedChats.isEmpty())
            val wrongAccount = restoreVoiceNoteRetriesFromManifest(manifest.toString(), other, { false }, { _, _ -> false }) { _, _ -> file }
            assertEquals(0, wrongAccount.retries.size)
            assertEquals(2, wrongAccount.droppedChats.size)
            val missing = restoreVoiceNoteRetriesFromManifest(manifest.toString(), account, { false }, { _, _ -> false }) { _, _ -> null }
            assertEquals(0, missing.retries.size)
            assertEquals(2, missing.droppedFiles.size)
            val written = voiceNoteRetryManifest(manifest.toString(), listOf(firstScope.key)) { null }
            assertEquals("the other chat's row stays, read into memory or not", listOf(secondScope.key), written.keys().asSequence().toList())
            val privateRestore = restoreVoiceNoteRetriesFromManifest(manifest.toString(), account, { it == firstScope }, { _, _ -> false }) { _, _ -> file }
            assertEquals(1, privateRestore.retries.size)
            assertEquals(listOf(firstScope to pending.attachmentId), privateRestore.droppedFiles)
            assertEquals(listOf(firstScope.key), privateRestore.droppedChats)
        } finally {
            file.delete()
        }
    }

    /** Beacon ends after the note became an attachment: before the message is saved its retry is all that names the file, after it both do. */
    @Test fun aNoteCutOffWhileItIsSentIsNeitherLostNorOfferedTwice() {
        val folder = java.nio.file.Files.createTempDirectory("voice-note-store").toFile()
        val previous = ChatAttachmentStore.dir
        ChatAttachmentStore.dir = folder
        try {
            val id = "11111111-2222-3333-4444-555555555555"
            val kept = ChatAttachmentStore.adopt(temp("voice-cut"), id, firstScope)
            val saved = retry(firstScope, kept).copy(attachmentId = id)
            val account = firstScope.copy(profile = "", session = "")
            val manifest = voiceNoteRetryManifest(null, listOf(firstScope.key)) { saved }.toString()
            val attachment = voiceNoteAttachment(firstScope, saved.clip, saved.waveform, id)!!
            fun restored(held: Set<String>) = restoreVoiceNoteRetriesFromManifest(manifest, account, { false }, { scope, file -> scope == firstScope && file in held }) { file, chat ->
                ChatAttachmentStore.file(json("id" to file, "staged_file" to true, "scope_key" to chat.key), chat)
            }
            assertEquals("no message has it yet: Retry, with its file", listOf(saved), restored(emptySet()).retries)
            val held = restored(setOf(attachment.getString("id")))
            assertEquals("the message has it: no Retry", emptyList<VoiceNoteRetry>(), held.retries)
            assertEquals("and its file stays", emptyList<Pair<Scope, String>>(), held.droppedFiles)
            assertEquals("and its row goes from the manifest", listOf(firstScope.key), held.droppedChats)
            assertEquals("the message finds the file", kept, ChatAttachmentStore.file(attachment, firstScope))
        } finally {
            ChatAttachmentStore.dir = previous
            folder.deleteRecursively()
        }
    }

    @Test fun aTranscribedNoteRefusesToSendWhileBusyAndKeepsItsTranscript() {
        assertEquals("Wait for the current reply first.", voiceDraftRefusal(connected = true, readOnly = false, callActive = false,
            pending = false, approvalOrClarification = false, replyRunning = true, waitingRow = "", chatLoaded = true, chatChanged = false))
        assertEquals("Connect to continue.", voiceDraftRefusal(connected = false, readOnly = false, callActive = false,
            pending = false, approvalOrClarification = false, replyRunning = false, waitingRow = "", chatLoaded = true, chatChanged = false))
        assertEquals("This chat is read-only. Branch it to continue.", voiceDraftRefusal(connected = true, readOnly = true, callActive = false,
            pending = false, approvalOrClarification = false, replyRunning = false, waitingRow = "", chatLoaded = true, chatChanged = false))
        assertEquals("Finish the call or answer the request first.", voiceDraftRefusal(connected = true, readOnly = false, callActive = true,
            pending = false, approvalOrClarification = false, replyRunning = false, waitingRow = "", chatLoaded = true, chatChanged = false))
        assertEquals("Wait for your last message first.", voiceDraftRefusal(connected = true, readOnly = false, callActive = false,
            pending = true, approvalOrClarification = false, replyRunning = false, waitingRow = "", chatLoaded = true, chatChanged = false))
        assertEquals("Wait for the current reply first.", voiceDraftRefusal(connected = true, readOnly = false, callActive = false,
            pending = false, approvalOrClarification = false, replyRunning = false, waitingRow = "sending", chatLoaded = true, chatChanged = false))
        assertEquals("Wait for your last message first.", voiceDraftRefusal(connected = true, readOnly = false, callActive = false,
            pending = false, approvalOrClarification = false, replyRunning = false, waitingRow = "queued", chatLoaded = true, chatChanged = false))
        assertEquals("Wait for this chat to load.", voiceDraftRefusal(connected = true, readOnly = false, callActive = false,
            pending = false, approvalOrClarification = false, replyRunning = false, waitingRow = "", chatLoaded = false, chatChanged = false))
        assertEquals("The chat changed. Try again.", voiceDraftRefusal(connected = true, readOnly = false, callActive = false,
            pending = false, approvalOrClarification = false, replyRunning = false, waitingRow = "", chatLoaded = true, chatChanged = true))
        assertNull(voiceDraftRefusal(connected = true, readOnly = false, callActive = false,
            pending = false, approvalOrClarification = false, replyRunning = false, waitingRow = "", chatLoaded = true, chatChanged = false))
    }

    @Test fun missingSpeechToTextSaysSoWithoutShowingHermesDetail() {
        val raw = "No STT provider available. Install faster-whisper for free local transcription, configure HERMES_LOCAL_STT_COMMAND"
        val message = voiceNoteErrorText(ApiFailure(400, raw))
        assertEquals("This Hermes can't transcribe voice notes.", message)
        assertFalse("Hermes' provider setup text must never reach the strip", "faster-whisper" in message)
        assertEquals("This Hermes can't transcribe voice notes.", voiceNoteErrorText(ApiFailure(400, "STT is disabled in config.yaml (stt.enabled: false).")))
        assertEquals("This Hermes can't transcribe voice notes.", voiceNoteErrorText(ApiFailure(404, "Not Found")))
        assertEquals("Couldn't transcribe the voice note. Try again.", voiceNoteErrorText(ApiFailure(400, "Other detail")))
    }
}
