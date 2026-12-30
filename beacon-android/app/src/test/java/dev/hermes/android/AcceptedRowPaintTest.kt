package dev.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Root review of the cumulative S1 (REVIEW-LIVE-CHAT-S1 SHOULD 1): an accepted send paints its confirmed user row at once, and the chat claims its live
 * stream only next to the attach. `accepted()` returns before `attachStream` whenever the delivery does not confirm (a replaced receipt, an unknown copy, a
 * superseded request), so a stream id and "Working" written in the early paint would leave the chat working with nothing streaming and new sends queued
 * behind it.
 *
 * The JVM view model cannot build one (no Robolectric in this project: `theFirstFrameReadsTheScopeThatSignedIn` in `data/AccountCacheBoundaryTest` says so
 * and pins its sites instead), so this reads the order `accepted()` writes its state in: the row before the receipt, the stream only at its attach.
 */
class AcceptedRowPaintTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run from the Beacon app, Android project or repository root."
    }
    private val vm by lazy { File(module(), "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n") }

    private fun body(from: String, to: String): String {
        val start = vm.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = vm.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return vm.substring(start, end)
    }

    @Test fun anAcceptedSendPaintsItsRowFirstAndClaimsTheStreamOnlyWhereItIsAttached() {
        val accepted = body("private suspend fun accepted(scope: Scope", "private suspend fun releaseKeptFiles(")
        val row = accepted.indexOf("acknowledgedPrompt = row.takeIf(String::isNotBlank)")
        val pending = accepted.indexOf("savePending(identified)")
        val claim = accepted.indexOf("streamId = result.getString(\"stream_id\")")
        val attach = accepted.indexOf("attachStream(c, scope")
        assertTrue("the confirmed row is painted in accepted()", row >= 0)
        assertTrue("the receipt is saved in accepted()", pending >= 0)
        assertTrue("the stream is attached in accepted()", attach >= 0)
        assertTrue("the row is on screen before the local receipt is saved", row < pending)
        assertTrue("a stream claimed before the receipt would outlive a delivery that never confirms", claim > pending)
        assertTrue("the claim is written before the attach it belongs to", claim < attach)
        for (claimInPaint in listOf("streamId =", "status = \"Working\"", "liveText = \"\""))
            assertFalse("the early paint stays out of the stream: $claimInPaint", accepted.substring(0, pending).contains(claimInPaint))
        val claimed = accepted.substring(claim, attach)
        assertTrue("the claim names the attached stream", claimed.contains("streamId = result.getString(\"stream_id\")"))
        assertTrue("the claim says Working", claimed.contains("status = \"Working\""))
        assertTrue("the claim resets the live fields it replaces", claimed.contains("liveText = \"\""))
    }

    /** Row 344: only the answer to the send itself comes at once. A receipt found later, or a send asked for again, joins a reply that may long be thinking: its thought is not timed from there. */
    @Test fun onlyTheAnswerToTheSendItselfTimesItsThoughtFromThere() {
        val calls = Regex("""(accepted|acceptedWithoutRow)\(scope, .*""").findAll(vm).map { it.value }.toList()
        assertEquals(listOf("""acceptedWithoutRow(scope, o, send, request, ownAdmission = o.string("admission_id"))""", """accepted(scope, c, o, send, request, ownAdmission = o.string("admission_id"))"""),
            calls.filter { "ownAdmission" in it })
    }
}
