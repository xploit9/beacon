package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.pickFailureLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RawErrorTextTest {
    private val module = listOf(".", "app", "beacon-android/app").map(::File)
        .first { File(it, "src/main/assets/native-locales.json").isFile }
    private val raw = "java.lang.IllegalStateException: boom"

    private fun source(path: String) =
        File(module, "src/main/java/dev/hermes/android/$path").readLines()

    @Test fun proactiveUnknownFailureShowsTheExistingFallback() {
        val fallback = "Couldn't save. Try again."
        val errors = listOf(IllegalStateException(raw), ApiFailure(500, raw, plugin = true))
        errors.forEach { assertEquals(fallback, proactiveErrorMessage(it, fallback)) }
    }

    // REVIEW-SPEED-CONFIG-S1 M1: the chip under the model's name is a text sink too, and the lane's reroute had it print the transport's own
    // message (a host and port from an OkHttp failure, a bare revision_conflict). The sink maps codes and translates what it shows.
    @Test fun theChipUnderTheModelNameShowsTheAppsWordsNotTheExceptionMessage() {
        val pickFailure = source("BeaconViewModel.kt").dropWhile { "internal fun pickFailureLine(" !in it }
            .takeWhile { "internal fun deferredPickRefusal(" !in it }
        assertTrue("The chip's line is checked", pickFailure.isNotEmpty())
        pickFailure.forEach { assertFalse("The chip interpolates the exception message", ".message" in it) }
        assertTrue("The chip's line is the app's own mapping", pickFailure.any { "appErrorText" in it })
        assertEquals("This chat changed. Refresh and try again.", pickFailureLine(ApiFailure(409, "revision_conflict")))
        assertEquals(dev.hermes.android.data.APP_CONNECTION_ERROR, pickFailureLine(java.io.IOException("192.0.2.10:9119 refused")))
        val chip = source("ui/ChatScreen.kt").first { "composer-model-error" in it }
        assertTrue("The chip translates the line it shows", "uiText(pickError)" in chip)
    }

    // Row 295: "failed, and the key is missing" calls a list that was saved empty an answer. failedAndEmpty() is the one way to ask.
    @Test fun noPageTakesAnEmptySavedListForAnAnswerAfterAFailedRead() {
        assertTrue(failedAndEmpty("x", null)); assertTrue(failedAndEmpty("x", emptyList<Any>()))
        assertFalse(failedAndEmpty("x", listOf(1))); assertFalse(failedAndEmpty("", emptyList<Any>())); assertFalse(failedAndEmpty(null, null))
        val missingKey = Regex("""!\w+(\.\w+)*\.has\("(?!_)|\?\.has\("(?!_)\w+"\) (!= true|== false)""")
        val old = listOf("""crons.has("_error") && !crons.has("jobs") -> Unit""", """record?.let { it.has("_error") && !it.has("projects") } == true""",
            """record?.string("_error").isNotBlank() && record?.has("projects") != true""")
        old.forEach { assertTrue("The check sees $it", missingKey.containsMatchIn(it)) }
        val found = File(module, "src/main/java/dev/hermes/android/ui").walk().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().filter { "\"_error\"" in it && missingKey.containsMatchIn(it) }.map { "${file.name}: ${it.trim().take(160)}" }
        }.toList()
        assertEquals(emptyList<String>(), found)
    }

    @Test fun noChatShareCallbackShowsTheExceptionMessage() {
        val handlers = source("ui/ChatScreen.kt").windowed(2)
            .filter { (share, _) -> "startActivity(Intent.createChooser(formattedShareIntent(" in share }
        assertEquals("Every share path must be checked", 3, handlers.size)
        handlers.forEach { (_, failure) ->
            assertTrue("Expected the adjacent share failure handler", ".onFailure" in failure)
            assertFalse("A share callback uses the raw error as the notice", ".message" in failure)
        }
        assertEquals("No share app", shareFailureText(IllegalArgumentException(raw), "No share app"))
        val tooLong = runCatching { ensureClipboardFits("a".repeat(200_001)) }.exceptionOrNull()
        assertEquals("That is too long to share here.", shareFailureText(requireNotNull(tooLong), "No share app"))
    }

    @Test fun neitherRichContentCopyCallbackShowsTheExceptionMessage() {
        val handlers = source("ui/RichContent.kt").filter { "writeClipboardText(" in it && ".onFailure" in it }
        assertEquals("Both copy paths must be checked", 2, handlers.size)
        handlers.forEach { failure ->
            assertFalse("A copy callback uses the raw error as the inline error", ".message" in failure)
        }
    }
}
