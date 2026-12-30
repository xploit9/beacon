package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 311, owner 14 Dec 2026: Check-in calls › Turn on said "This item is no longer available. Refresh and try again", and
 * Watch for me said "Send Cypher a message first, then turn this on" — and the check-in refusal showed twice, in the
 * dialog and in the bar below it. Both features now verify the registered chat with the login that saved it, so the
 * "send a message first" line is the honest one wherever a refusal does surface, and a form shows it once.
 */
class ChatRefusalOnceTest {
    private val module: File by lazy {
        listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "src/main/assets/native-locales.json").isFile }
    }

    private val refusal = ApiFailure(409, "Choose an owned assistant conversation before enabling Proactive", plugin = true)

    @Test fun theAssistantChatRefusalReadsTheSameInTheWatchesBarAndInACheckInDialog() {
        assertEquals("Send Beacon a message first, then turn this on.", assistantChatRefusalLine(refusal))
        assertEquals(proactiveErrorMessage(refusal, "fallback"), assistantChatRefusalLine(refusal))
        // The already-mapped sentence is the same refusal, as the app builds it from Hermes' answer.
        assertEquals("Send Beacon a message first, then turn this on.", assistantChatRefusalLine(ApiFailure(409, "Open your assistant's chat first.", plugin = true)))
    }

    @Test fun anyOtherRefusalKeepsItsOwnLine() {
        assertNull(assistantChatRefusalLine(ApiFailure(409, "This item changed. Refresh and try again.", plugin = true)))
        assertNull(assistantChatRefusalLine(RuntimeException()))
    }

    @Test fun aFormsRefusalIsShownOnceInItsDialogAndNotTwice() {
        val source = File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val submit = source.substringAfter("    fun submitForm() {", "").substringBefore("\n    /** A form's refusal")
        assertTrue("submitForm still found", submit.isNotBlank())
        assertTrue("a form's failure goes through formFailed", "formFailed(form, e)" in submit)
        assertTrue("a form's failure is no longer also posted to the bar below", "fail(e)" !in submit && "fail(error)" !in submit)
        val handler = source.substringAfter("    private fun formFailed(", "").substringBefore("\n    /** The phone's monotonic clock")
        assertTrue("the dialog carries the refusal", "copy(error = " in handler && "assistantChatRefusalLine(error)" in handler)
        assertTrue("an ended sign-in still tears the app down", "fail(error); return" in handler)
    }
}
