package dev.hermes.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Row 145: the real ViewModel keeps, retries and discards a recorded note through the composer strip. */
class VoiceNoteRetryUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    private fun openChat(vm: BeaconViewModel, chatId: String) {
        compose.runOnIdle {
            vm.openSyntheticChat(chatId, "Synthetic voice chat", raw = json("session_id" to chatId), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(projectionReady = true)
            vm.appFlow.update { it.copy(showSessions = false, tab = "Chat") }
        }
    }

    private fun show(vm: BeaconViewModel) {
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } } }
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tempClip() = File(app.cacheDir, "voice-note-${System.nanoTime()}.m4a").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

    private fun awaitRetry(vm: BeaconViewModel, scope: Scope, message: String) = compose.waitUntil(15_000) {
        vm.voiceNoteRetries.value[scope.key]?.message == message
    }

    @Test fun offlineRecordingIsKeptInTheStoreAndDiscardDeletesIt() = withClientlessVm(compose) { vm ->
        val chatId = "voice-chat-${System.nanoTime()}"
        val scope = GapsOwner.session(chatId)
        val temp = tempClip()
        openChat(vm, chatId)
        show(vm)
        compose.waitForIdle()
        compose.onNodeWithTag("composer-dictate").assertIsEnabled()
        compose.runOnIdle {
            assertNotNull("the offline send starts a real attempt", vm.sendVoiceNote(VoiceNoteClip(temp, durationMs = 1_200L), listOf(.2f, .8f), scope))
        }
        awaitRetry(vm, scope, "Connect to continue.")
        val kept = requireNotNull(vm.voiceNoteRetries.value[scope.key])
        assertFalse("the temporary cache clip moved into the persistent store", temp.exists())
        assertEquals("the clip lives in ChatAttachmentStore", ChatAttachmentStore.dir, kept.clip.file.parentFile)
        assertTrue(kept.clip.file.isFile)
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("voice-retry").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("voice-retry-message").assertTextEquals("Connect to continue.")
        // A tap still dictates; only a second recording is refused while this one is kept.
        compose.onNodeWithTag("composer-dictate").assertIsEnabled()
        // Retry while still offline updates the same kept strip and never drops the recording.
        compose.onNodeWithTag("voice-retry-action").performClick()
        compose.waitForIdle()
        assertEquals("Connect to continue.", vm.voiceNoteRetries.value[scope.key]?.message)
        assertTrue("retry keeps the clip", kept.clip.file.isFile)
        compose.onNodeWithTag("voice-retry").assertIsDisplayed()
        // Discard through the real ViewModel action clears both the state and its file.
        compose.onNodeWithTag("voice-retry-discard").performClick()
        compose.waitUntil(15_000) { vm.voiceNoteRetries.value[scope.key] == null && compose.onAllNodesWithTag("voice-retry").fetchSemanticsNodes().isEmpty() }
        assertFalse("Discard deletes the kept recording", kept.clip.file.exists())
        compose.onNodeWithTag("composer-dictate").assertIsEnabled()
    }

    @Test fun anInterruptedNoteWaitsForHisRetry() = withClientlessVm(compose) { vm ->
        val chatId = "voice-cut-${System.nanoTime()}"
        val scope = GapsOwner.session(chatId)
        openChat(vm, chatId)
        show(vm)
        compose.runOnIdle { vm.sendVoiceNote(VoiceNoteClip(tempClip(), durationMs = 1_200L), listOf(.2f, .8f), scope, interrupted = true) }
        awaitRetry(vm, scope, "Not sent")
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("voice-retry-action").fetchSemanticsNodes().isNotEmpty() && scope.key !in vm.voiceNoteBusy.value }
        compose.onNodeWithTag("voice-retry-message").assertTextEquals("Not sent")
        // Retry goes the usual way, which here finds no connection.
        compose.onNodeWithTag("voice-retry-action").performClick()
        awaitRetry(vm, scope, "Connect to continue.")
        compose.runOnIdle { vm.discardVoiceNoteRetry(scope) }
    }

    private fun allowMicrophone() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        runCatching { automation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO) }
        assumeTrue("microphone permission is not granted on this device", app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }

    /** He holds the microphone in [chatId] for a second, which is long enough to keep; [then] what cuts him off happens under his finger. */
    private fun holdsInA(vm: BeaconViewModel, chatId: String, then: () -> Unit) {
        allowMicrophone()
        val scope = GapsOwner.session(chatId)
        fun unsaved() = app.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("voice-note-") }.toSet()
        val before = unsaved()
        openChat(vm, chatId)
        show(vm)
        compose.onNodeWithTag("composer-dictate").performTouchInput { down(center) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("0:01").fetchSemanticsNodes().isNotEmpty() }
        then()
        awaitRetry(vm, scope, "Not sent")
        compose.waitUntil(5_000) { scope.key !in vm.voiceNoteBusy.value }
        assertTrue("the take is kept", vm.voiceNoteRetries.value.getValue(scope.key).clip.file.length() > 0L)
        assertEquals("no recording runs on or is left behind", before, unsaved())
        assertEquals("the row in its chat says it", "", vm.ui.value.notice)
    }

    private fun assertNothingRecordedHere() {
        compose.waitForIdle()
        for (tag in listOf("voice-recording", "voice-retry")) assertTrue(tag, compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
    }

    /** A notification opens chat B while his finger is still on A's microphone. */
    @Test fun aNoteCutOffByAnotherChatWaitsInItsOwnChat() = withClientlessVm(compose) { vm ->
        val chatId = "voice-a-${System.nanoTime()}"
        val other = "voice-b-${System.nanoTime()}"
        val scope = GapsOwner.session(chatId)
        try {
            holdsInA(vm, chatId) { openChat(vm, other) }
            assertNothingRecordedHere()
            compose.onNodeWithTag("composer-dictate").performTouchInput { up() }
            assertNothingRecordedHere()
            assertEquals("letting go in B sends and keeps nothing there", setOf(scope.key), vm.voiceNoteRetries.value.keys)
            openChat(vm, chatId)
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("voice-retry-action").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("voice-retry-message").assertTextEquals("Not sent")
        } finally { compose.runOnIdle { vm.discardVoiceNoteRetry(scope) } }
    }

    @Test fun aNoteCutOffInAPrivateChatLeavesNothingOutsideThePrivateFolder() = withClientlessVm(compose) { vm ->
        val scope = GapsOwner.session("voice-private-${System.nanoTime()}")
        val other = GapsOwner.session("voice-open-${System.nanoTime()}")
        try {
            assertTrue(runBlocking { app.privateChats.mark(scope) })
            holdsInA(vm, scope.session) { openChat(vm, other.session) }
            assertNothingRecordedHere()
            assertEquals(File(ChatAttachmentStore.dir, "private"), vm.voiceNoteRetries.value.getValue(scope.key).clip.file.parentFile)
            // B's note is saved after A's, so a list that names B is the one A would stand in.
            compose.runOnIdle { vm.sendVoiceNote(VoiceNoteClip(tempClip(), durationMs = 1_200L), listOf(.2f, .8f), other, interrupted = true) }
            fun saved() = runBlocking { app.cache.read(GapsOwner.copy(profile = ""), VOICE_NOTE_RETRIES_KIND) }.orEmpty()
            compose.waitUntil(15_000) { other.session in saved() }
            assertFalse("the saved list names the private chat", scope.session in saved())
        } finally { compose.runOnIdle { vm.discardVoiceNoteRetry(scope); vm.discardVoiceNoteRetry(other) } }
    }

    /** Turning or unfolding the phone rebuilds the window under his finger. */
    @Test fun aNoteCutOffByARebuiltWindowWaitsForHisRetry() = withClientlessVm(compose) { vm ->
        val chatId = "voice-turned-${System.nanoTime()}"
        try { holdsInA(vm, chatId) { compose.activityRule.scenario.recreate() } }
        finally { compose.runOnUiThread { vm.discardVoiceNoteRetry(GapsOwner.session(chatId)) } }
    }

    /** Android takes the touch from the real microphone button: a take worth keeping waits in its row, one too short to keep says that it stopped, a slide says nothing. */
    @Test fun aRecordingAndroidInterruptsIsNeverLostWithoutAWord() = withClientlessVm(compose) { vm ->
        allowMicrophone()
        val chatId = "voice-hold-${System.nanoTime()}"
        val scope = GapsOwner.session(chatId)
        openChat(vm, chatId)
        show(vm)
        val mic = compose.onNodeWithTag("composer-dictate")
        fun recording() = compose.onAllNodesWithTag("voice-recording").fetchSemanticsNodes().isNotEmpty()
        fun hold() {
            compose.runOnIdle { vm.clearMessage() }
            mic.performTouchInput { down(center) }
            compose.waitUntil(5_000) { recording() }
        }
        fun after(rows: Boolean) = compose.runOnIdle { assertEquals(rows, vm.voiceNoteRetries.value[scope.key] != null); vm.ui.value.notice }
        hold(); mic.performTouchInput { cancel() }; compose.waitUntil(5_000) { !recording() }
        assertEquals("Recording stopped", after(rows = false))
        fun aSecond() = compose.waitUntil(5_000) { compose.onAllNodesWithText("0:01").fetchSemanticsNodes().isNotEmpty() }
        hold(); aSecond(); mic.performTouchInput { moveBy(Offset(-width * 4f, 0f)); cancel() }; compose.waitUntil(5_000) { !recording() }
        assertEquals("a slide to cancel", "", after(rows = false))
        hold(); aSecond(); mic.performTouchInput { cancel() }
        awaitRetry(vm, scope, "Not sent")
        assertEquals("the row says it", "", after(rows = true))
        compose.runOnIdle { vm.discardVoiceNoteRetry(scope) }
    }

    @Test fun aSecondRecordingDoesNotReplaceTheKeptNote() = withClientlessVm(compose) { vm ->
        val chatId = "voice-one-${System.nanoTime()}"
        val scope = GapsOwner.session(chatId)
        val first = tempClip()
        val second = tempClip()
        try {
            openChat(vm, chatId)
            compose.runOnIdle {
                assertNotNull(vm.sendVoiceNote(VoiceNoteClip(first, durationMs = 1_200L), listOf(.2f, .8f), scope))
            }
            awaitRetry(vm, scope, "Connect to continue.")
            val kept = requireNotNull(vm.voiceNoteRetries.value[scope.key])
            compose.runOnIdle {
                assertNull("one retry per chat until Discard", vm.sendVoiceNote(VoiceNoteClip(second, durationMs = 900L), listOf(.3f, .7f), scope))
            }
            compose.waitForIdle()
            assertFalse("the rejected second recording is not left in the cache", second.exists())
            assertEquals("the kept retry is untouched", kept.clip.file, vm.voiceNoteRetries.value[scope.key]?.clip?.file)
            assertTrue("the kept recording still exists", kept.clip.file.isFile)
            compose.runOnIdle { vm.discardVoiceNoteRetry(scope) }
            compose.waitUntil(15_000) { vm.voiceNoteRetries.value[scope.key] == null }
        } finally {
            first.delete()
            second.delete()
        }
    }
}
