package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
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

    // The device tests exercise these Android callbacks. On the JVM, check the actual
    // text sinks in source so direct use of an exception message also breaks the test.
    @Test fun modelConfirmationDoesNotUseTheRemoteExceptionMessage() {
        val confirmation = source("BeaconViewModel.kt").single { "Use model" in it && "openForm(" in it }
        assertFalse("Model confirmation interpolates the remote exception", ".message" in confirmation)
        assertTrue("The confirmation uses the mapped warning lines", "modelWarnings = e.warningLines" in confirmation)
    }

    @Test fun neitherChatShareCallbackShowsTheExceptionMessage() {
        val handlers = source("ui/ChatScreen.kt").windowed(2)
            .filter { (share, _) -> "startActivity(Intent.createChooser(formattedShareIntent(" in share }
        assertEquals("Both share paths must be checked", 2, handlers.size)
        handlers.forEach { (_, failure) ->
            assertTrue("Expected the adjacent share failure handler", ".onFailure" in failure)
            assertFalse("A share callback uses the raw error as the notice", ".message" in failure)
        }
        assertEquals("No share app", shareFailureText(IllegalArgumentException(raw), "No share app"))
        val tooLong = runCatching { ensureClipboardFits("a".repeat(200_001)) }.exceptionOrNull()
        assertEquals("That is too long to share here.", shareFailureText(requireNotNull(tooLong), "No share app"))
    }

    @Test fun neitherRichContentCopyCallbackShowsTheExceptionMessage() {
        val handlers = source("ui/RichContent.kt").filter { "copyError=" in it && ".onFailure" in it }
        assertEquals("Both copy paths must be checked", 2, handlers.size)
        handlers.forEach { failure ->
            assertFalse("A copy callback uses the raw error as the inline error", ".message" in failure)
        }
    }
}
