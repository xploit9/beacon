package dev.hermes.android.push

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 166 and 308: one preview read per alert on Keep connected's link, and none at all for a notice the phone posts nothing for. */
class NotificationPreviewOnceTest {
    private val completion = PreviewRequest("source-ref", "event-id", "conversation-ref", "completion")

    /** 166: the real text is read once on the link, and the preview job is left only the read that failed. */
    @Test fun anAlertOnTheLinkReadsItsPreviewOnceAndLeavesNoJob() = runBlocking {
        val reads = mutableListOf<PreviewRequest>()

        assertNull(previewOnLink(completion) { reads += it; true })

        assertEquals(1, reads.size)
        assertEquals(completion, reads.single())
    }

    @Test fun aFailedInlineReadIsTheOneTheJobTakes() = runBlocking {
        var reads = 0

        assertEquals(completion, previewOnLink(completion) { reads += 1; false })

        assertEquals("one inline read, then the job", 1, reads)
    }

    @Test fun aMissingPreviewCannotRingAQuietRequest() {
        val source = listOf(".", "app", "beacon-android/app").map {
            java.io.File(it, "src/main/java/dev/hermes/android/push/NotificationPreviewJob.kt")
        }.first { it.isFile }.readText()
        assertTrue(source.substringAfter("class NotificationPreviewJob").contains("if (retryablePreviewRead(error)) notificationStorage { ringUnreadRequest("))
        assertFalse(retryablePreviewRead(dev.hermes.android.data.ApiFailure(404, "Missing fixture")))
        assertFalse(retryablePreviewRead(dev.hermes.android.data.ApiFailure(410, "Gone fixture")))
        assertTrue(retryablePreviewRead(dev.hermes.android.data.ApiFailure(401, "Refused fixture")))
        assertTrue(retryablePreviewRead(dev.hermes.android.data.ApiFailure(403, "Refused fixture")))
        assertTrue(retryablePreviewRead(dev.hermes.android.data.NativeAuthExpiredException()))
        assertTrue(retryablePreviewRead(IllegalStateException("Invalid fixture response")))
        assertTrue(retryablePreviewRead(dev.hermes.android.data.ApiFailure(503, "Unavailable fixture")))
        assertTrue(retryablePreviewRead(java.net.SocketTimeoutException()))
    }

    @Test fun carriedActivityFramesAreProcessedWithoutAnotherDetailRead() {
        assertTrue(previewReadNeeded("working", showMessageText = false, carried = true, phoneSend = true))
        assertTrue(previewReadNeeded("activity_end", showMessageText = false, carried = true))
    }

    /** 308: with no send running on this phone, a turn start builds no client and sends no request. */
    @Test fun aTurnStartWithoutAPhoneSendReadsNothing() = runBlocking {
        var reads = 0

        assertNull(previewOnLink(PreviewRequest("source-ref", "event-id", "conversation-ref", "working")) { reads += 1; true })

        assertEquals("no client, no request", 0, reads)
    }

    /** A send running on this phone checks the authenticated turn identity once. */
    @Test fun aTurnStartWithAPhoneSendReadsItsIdentityOnce() = runBlocking {
        var reads = 0

        assertNull(previewOnLink(PreviewRequest("source-ref", "event-id", "conversation-ref", "working"), phoneSend = true) { reads += 1; true })
        assertNull(previewOnLink(null) { reads += 1; true })

        assertEquals("one identity request", 1, reads)
    }
}
