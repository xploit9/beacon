package dev.hermes.android

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * H8 round 2: a message that leaves the composer must arrive where it is going first, so no sample finds it in neither place. One rule for every
 * move between the composer, the queued box and the chat: the destination is written before the source is emptied: the box row before the words
 * leave the composer, the composer before its row leaves the box. The device case
 * BusyTurnSendUiTest#aNotSentSendDrawsItsRowBeforeTheComposerEmpties samples the same window on a real screen; this reads the same order 50 times.
 */
@RunWith(Parameterized::class)
class UnsentWordsDrawFirstTest(private val run: Int) {
    companion object {
        /** 50 runs of the same check: a source-order guard that changes nothing between reads must not vary between them. */
        @JvmStatic @Parameterized.Parameters(name = "run {0}")
        fun runs() = (1..50).toList()
    }

    private val module: File by lazy { requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) }
    private val vm by lazy { File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n") }
    private fun body(start: String, end: String) = vm.substringAfter(start, "").substringBefore(end).also { assertTrue("run $run: found: $start", it.isNotBlank()) }

    /** [before] is written before [after] in [what], so the message is never in neither place even for one write. */
    private fun assertWrittenFirst(what: String, body: String, before: String, after: String) {
        val first = body.indexOf(before)
        val second = body.indexOf(after)
        assertTrue("run $run, $what: '$before' is in the body (${body.length} chars)", first >= 0)
        assertTrue("run $run, $what: '$after' is in the body", second >= 0)
        assertTrue("run $run, $what: '$before' is written at $first, before '$after' at $second", first < second)
    }

    /** An Offline or Not-sent send (returnUnsentWords): the "Not sent" row is drawn before its words leave the composer. */
    @Test fun anOfflineSendDrawsItsRowBeforeTheComposerEmpties() = assertWrittenFirst("returnUnsentWords",
        body("private suspend fun returnUnsentWords(", "private suspend fun queueOffline("),
        "queued = state.queued + item", "releaseSentComposer(current, remainder(current, open = true))")

    @Test fun aDirectSendDrawsItsBubbleBeforeItsClaim() = assertWrittenFirst("Delivery",
        body("private inner class Delivery(", "private fun refusedFileLine("),
        "uncertain = send.id, status = \"Sending\"", "if (claim(::queuedMayWrite, unlistedPrivate))")

    /** Editing a queued row moves the words the other way: the composer has them before the row leaves the box. */
    @Test fun editingAQueuedRowFillsTheComposerBeforeTheRowLeaves() = assertWrittenFirst("editQueued",
        body("fun editQueued(id: String)", "private fun drainQueued("),
        "restoreComposer(draft().restoreUnsent(Draft(item.text", "_chat.update { it.copy(queued = it.queued.filterNot")

    /** Both stand inside the box's write, before what it saves: a chat that opens during the write takes the words along, and the row is not there twice. */
    @Test fun editingAQueuedRowGivesTheWordsBeforeTheBoxIsWritten() = assertWrittenFirst("editQueued",
        body("fun editQueued(id: String)", "private fun drainQueued("),
        "_chat.update { it.copy(queued = it.queued.filterNot", "current.copy(text = item.text")
}
