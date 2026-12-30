package dev.hermes.android

import java.io.File
import java.io.ByteArrayOutputStream
import java.io.InputStream
import dev.hermes.android.data.AttachmentUnreadable
import dev.hermes.android.share.copyPickedFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Repairs122FollowupTest {
    private fun source(file: String) = File("src/main/java/dev/hermes/android", file).readText()
    private fun viewModel(from: String, to: String) = source("BeaconViewModel.kt").substringAfter(from).substringBefore(to)

    @Test fun secondSignInReadsBeforeCommittingItsScreen() {
        val setup = viewModel("private suspend fun connectSetup", "private var setupSignInJob")
        val bootstrap = setup.indexOf("next.bootstrap(")
        val commit = setup.indexOf("withContext(NonCancellable)")
        assertTrue("The new server must answer before the old screen can change", bootstrap >= 0 && commit > bootstrap)
        assertTrue("the handoff uses the client and answer already read", setup.indexOf("accepted = next to bootstrap") > commit)
    }

    @Test fun aPoorerPromptRepeatKeepsItsVerifiedCard() {
        val render = source("push/NativeActivity.kt").substringAfter("val fallback = notificationFallback(kind)")
        assertTrue("partial delivery must retain verified request details",
            "requestId == null && same" in render)
    }

    @Test fun movingAnOutboxRegistrationReplacesItsOldSlot() {
        val move = viewModel("private suspend fun moveProfileData", "ownRowsRead -= new.key")
        assertTrue("rename must replace an owner instead of appending it", "OutboxJob.rename(app, old, new," in move)
    }

    @Test fun aFullRegistrationKeepsItsOldestWaitingProfile() {
        val old = (1..8).map { dev.hermes.android.core.Scope("https://test.example", "owner", "profile-$it") }
        val renamed = old[4].copy(profile = "renamed")
        assertEquals(old.map { if (it == old[4]) renamed else it }, dev.hermes.android.push.movedOutboxOwners(old, old[4], renamed))
        assertEquals(old - old[4], dev.hermes.android.push.movedOutboxOwners(old, old[4], old[6]))
    }

    @Test fun aProviderThatKeepsReturningZeroFailsTheAttachmentRead() = runBlocking {
        val input = object : InputStream() {
            var reads = 0
            override fun read(): Int = -1
            override fun read(bytes: ByteArray, start: Int, count: Int): Int = if (++reads < 8) 0 else -1
        }
        val error = runCatching { copyPickedFile(input, ByteArrayOutputStream(), 32) }.exceptionOrNull()
        assertTrue("a stalled provider must fail rather than end as a successful empty file", error is AttachmentUnreadable)
    }

    @Test fun theWriteBudgetAppliesWithoutMetadata() = runBlocking {
        val output = ByteArrayOutputStream()
        val failure = runCatching { copyPickedFile("four".byteInputStream(), output, limit = 16, budget = 3) }.exceptionOrNull()
        assertTrue(dev.hermes.android.data.phoneStorageFull(failure ?: error("the file exceeded real room")))
        assertEquals(0, output.size())
    }

    @Test fun anOwnedNoticeCancelsThePendingSignIn() {
        val here = viewModel("private suspend fun handlePushHere", "fun handlePush(")
        assertTrue("cancel only after accepting the same-account notice route",
            here.indexOf("cancelSetupSignIn()") in (here.indexOf("if (!authorized())") + 1) until here.indexOf("val hint"))
    }

    @Test fun setupDoesNotAdvertiseTheCoveredChatForPromptSilence() {
        val picker = viewModel("private fun publishChatNotice()", "fun foreground(")
        assertTrue("the notification scope must account for the setup overlay", "setupWizard" in picker)
    }

    @Test fun pickerAndShareUseTheSameBoundedReader() {
        val picker = viewModel("internal fun uploadPickedAttachment", "fun dismissAttachmentPreparation")
        assertTrue("all picker caps must use the same streaming reader", "copyPickedUri(" in picker)
    }
}
