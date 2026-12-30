package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 173, owner 14 Dec 2026: after answering on the lock screen, a failed call showed "Call ended." and closed after a second.
 * It now says why, holds four seconds, and offers Open Beacon. Synthetic text only.
 */
class LockCallFailureTest {
    private val module = listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "src/main/assets/native-locales.json").isFile }
    private val dialer = File(module, "src/main/java/dev/hermes/android/voice/IncomingDialerActivity.kt").readText().replace("\r\n", "\n")
    private val lockUi = File(module, "src/main/java/dev/hermes/android/ui/LockScreenCall.kt").readText().replace("\r\n", "\n")

    @Test fun aPlainEndStillClosesAtOnceAndAFailureWaitsToBeRead() {
        assertEquals(1_000L, lockCallHoldMillis(""))
        assertEquals(4_000L, lockCallHoldMillis("The call couldn't start. The voice provider refused it."))
        assertEquals(4_000L, CALL_FAILURE_READ_MILLIS)
    }

    @Test fun theReasonIsWhatTheLockScreenShows() {
        assertEquals("The call couldn't start.", lockCallLine("The call couldn't start.", "", "Call ended."))
        // No reason at all: the line it has always shown, never blank.
        assertEquals("Call ended.", lockCallLine("", "", "Call ended."))
        // A live call the dialer owns keeps its own status, not an end line.
        assertEquals("Listening", lockCallLine("", "Listening", "Call ended."))
    }

    @Test fun theLockScreenOffersBeaconOnlyWithAReason() {
        val view = lockUi.substringAfter("if (failure.isNotBlank()) TextButton(").substringBefore("    },")
        assertTrue("Open Beacon sits beside the reason", "uiText(\"Open Beacon\")" in view)
        assertTrue("Open Beacon is wired to the tag the device test reads", "beacon-lock-call-back" in view)
        assertTrue("the reason carries its own tag", "beacon-lock-call-failure" in lockUi)
        assertTrue("the hold uses the rule", "delay(lockCallHoldMillis(failure))" in dialer)
        // The line itself is the helper's, not a second copy of the same decision.
        assertTrue("the screen shows what lockCallLine says", "val line = lockCallLine(if (failure.isNotBlank()) uiText(failure) else \"\"," in dialer)
    }
}
