package dev.hermes.android.chatqa

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * CHATQA-121 follow-up 4, read from source (fails on fix 3): "Remove this copy" on a send whose outcome is not known removed nothing. It called
 * reviewPendingSend(), which put the words back in the box as an "unknown" copy, saved, so the bubble stayed and came back after a restart.
 */
class RemoveUnconfirmedCopyTest {
    private val module: File by lazy { requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) }
    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")
    private fun body(text: String, start: String, end: String) = text.substringAfter(start, "").substringBefore(end).also { assertTrue("found: $start", it.isNotBlank()) }

    @Test fun theRemovalForgetsEverySavedTraceAndNeverSends() {
        val remove = body(source("BeaconViewModel.kt"), "    fun removePendingSend() = viewModelScope.launch {", "\n    }\n")
        for (step in listOf(
            "if (!pending.remove(scope.key, unknown)) return@launch",            // nothing follows, checks or sends it from here on
            "_chat.update { it.copy(uncertain = \"\", status = \"\") }",          // the bubble goes at once
            "finishClaim(unknown) { null } else deletePending(unknown)",             // the saved record and its queue attempt
            "app.cache.delete(scope, RUN_MARKER, unknown.submissionId)",            // the run marker it wrote
        )) assertTrue(step, remove.contains(step))
        for (call in listOf("reviewPendingSend", "drainQueued", "send(", "/api/chat/start", "returnUnsentWords", "rememberOutbox", "openForm"))
            assertFalse("Remove never calls $call", remove.contains(call))
    }
}
