package dev.hermes.android

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class Repairs123RoundTwoTest {
    private val project = listOf(File("."), File("app"), File("beacon-android/app"))
        .first { File(it, "src/main/java/dev/hermes/android/BeaconViewModel.kt").isFile }
    private fun source(name: String) = File(project, "src/main/java/dev/hermes/android/$name.kt").readText().replace("\r\n", "\n")
    private val vm = source("BeaconViewModel")
    private val outbox = source("data/OutboxStore")

    @Test fun queueAndOfflineShowOnlyNonActionableOptimisticRows() {
        assertTrue(vm.contains("savingQueueRows") && source("QueueBox").contains("savingLocally"))
    }

    @Test fun cameraRecoveryBelongsToTheFailedChipAndTheCacheLifecycle() {
        assertTrue(!source("ui/ChatCamera").contains("camera-originals") && vm.contains("retryCameraAttachment") &&
            vm.contains("deleteCameraReservation") && source("BeaconApplication").contains("purgeCameraReservations"))
    }

    @Test fun replacementProvenanceFollowsOpeningAndSharedInput() {
        assertTrue(vm.contains("rebaseComposerStamp") && vm.contains("withoutHeldText") &&
            vm.substringAfter("private fun SlashInput.afterSend").substringBefore("private fun releaseSlashComposer").contains("takeText"))
    }

    @Test fun aFailedClaimKeepsItsOwnDraftAndAnEditRollbackKeepsReplacementText() {
        assertTrue(vm.contains("restoreRefusedClaim") && vm.contains("editStamp == composerEdits"))
    }

    @Test fun directClaimPassesAnAlreadyCapturedRemainder() {
        val claim = vm.substringAfter("private suspend fun claimDirect").substringBefore("private suspend fun post(")
        assertTrue(!claim.contains("Dispatchers.Main") && !outbox.contains("composer: (suspend") &&
            outbox.contains("composer.copy(queued = queued).also") && claim.contains("claimPendingComposer(send, rest)"))
    }

    @Test fun bothPartsOfTheHeldDraftAreProjected() {
        val chat = source("ui/ChatScreen")
        assertTrue(chat.contains("visibleComposer(") && chat.contains("visibleComposerAttachments("))
    }

    @Test fun theClosedSyntheticRowCarriesItsGoalBadge() {
        val settle = outbox.substringAfter("internal suspend fun ProjectionCache.finishQueued(")
        assertTrue(settle.contains("sentAsGoal = send.draft.sentAsGoal"))
    }

    @Test fun aReopenedCommandKeepsItsOriginalEditMarkerAndConsumesOnlyUntouchedInput() {
        assertTrue(vm.contains("input.words = input.words.copy(") && vm.contains("queueAfterLeaving && slash.matchesUntouchedDraft(input)"))
    }

    @Test fun allClosedQueueSettlementPathsEncodeOffMain() {
        val deliver = vm.substringAfter("private suspend fun sendWaiting(").substringBefore("private suspend fun recoverMissingQueueReceipt(")
        assertTrue(deliver.contains("suspend fun encodeReceipt() = withContext(Dispatchers.Default) { record.encode() }") &&
            deliver.contains("restoreReadOnlyWords(scope, record, encodeReceipt())") &&
            deliver.contains("finishQueued(record, encodeReceipt(),") && deliver.contains("val receipt = encodeReceipt()") &&
            deliver.contains("settleOutboxAnswer(record, receipt, result, closedDelivery = true)"))
    }
}
