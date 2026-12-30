package dev.hermes.android.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 137: the shade approves only a whole one-line request of at most 40 characters that does not open another app. */
class PhoneRequestActionTest {
    @Test fun theShadeAllowsOnlyOneShortLineThatDoesNotOpenAnotherApp() {
        assertTrue(phoneRequestMayAllowFromShade("Set the 07:00 alarm", launchesApp = false))
        assertTrue(phoneRequestMayAllowFromShade("x".repeat(40), launchesApp = false))
        assertFalse("forty-one characters no longer fit the heads-up", phoneRequestMayAllowFromShade("x".repeat(41), launchesApp = false))
        assertFalse("two lines do not fit the heads-up", phoneRequestMayAllowFromShade("Set the 07:00 alarm\nSynthetic alarm", launchesApp = false))
        assertFalse("an empty request has nothing to allow", phoneRequestMayAllowFromShade("", launchesApp = false))
        assertFalse("a blank request has nothing to allow", phoneRequestMayAllowFromShade("   ", launchesApp = false))
        assertFalse("an overlong request is cut by the notice", phoneRequestMayAllowFromShade("x".repeat(640), launchesApp = false))
        assertFalse(phoneRequestMayAllowFromShade("x".repeat(641), launchesApp = false))
        assertFalse(phoneRequestMayAllowFromShade("Set the 07:00 alarm", launchesApp = true))
        assertFalse(phoneRequestMayAllowFromShade("Set the\u0007 alarm", launchesApp = false))
        assertTrue("Beacon's own bidi isolates do not block a short line",
            phoneRequestMayAllowFromShade("\u2068Set the 07:00 alarm\u2069", launchesApp = false))
        assertFalse("a joiner beside visible characters is refused in the shade",
            phoneRequestMayAllowFromShade("\u2068\uD83D\uDC69\u200D\uD83D\uDCBB\u2069", launchesApp = false))
        assertFalse("a direction mark is refused even inside isolates",
            phoneRequestMayAllowFromShade("\u2068echo \u202Egnp.exe\u2069", launchesApp = false))
    }

    @Test fun endedOutcomesLeaveNothingToApprove() {
        assertFalse("a missing card is not an ended request", phoneRequestHasEnded(null))
        for (outcome in listOf(PhoneOutcome.Expired, PhoneOutcome.Gone, PhoneOutcome.Handled, PhoneOutcome.Off)) {
            assertTrue(outcome.name, phoneRequestHasEnded(outcome))
        }
        for (outcome in listOf(PhoneOutcome.Ran, PhoneOutcome.Denied, PhoneOutcome.Locked, PhoneOutcome.Retry)) {
            assertFalse(outcome.name, phoneRequestHasEnded(outcome))
        }
    }

    @Test fun aMissingCardAsksToOpenBeaconAndOnlyEndedOutcomesSayEnded() {
        assertEquals("Open Beacon to answer.", phoneRequestActionLine(null))
        for (outcome in listOf(PhoneOutcome.Expired, PhoneOutcome.Gone, PhoneOutcome.Handled, PhoneOutcome.Off)) {
            assertEquals(outcome.name, "This request has ended.", phoneRequestActionLine(outcome))
        }
        for (outcome in listOf(PhoneOutcome.Ran, PhoneOutcome.Denied, PhoneOutcome.Locked, PhoneOutcome.Retry)) {
            assertNull(outcome.name, phoneRequestActionLine(outcome))
        }
    }

    @Test fun aShadeTapKeepsTheNotificationAndNeverOpensBeaconWithoutAsking() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run this check from the Beacon app, Android project or repository root."
        }
        val source = File(app, "src/main/java/dev/hermes/android/phone/PhoneRequestActionReceiver.kt").readText().replace("\r\n", "\n")
        assertFalse("the stale action must not start an activity from the receiver", "startActivity" in source || "BeaconActivity" in source)
        assertFalse("a missing card keeps the notification for the content tap", "cancelNotification" in source)
        assertFalse("row 137: the line is in the notice, never a pop-up", "Toast" in source)
        val requests = File(app, "src/main/java/dev/hermes/android/phone/HermesPhoneRequests.kt").readText().replace("\r\n", "\n")
        assertTrue("the tap says what happened through the one shared line rule", "phoneRequestActionLine(outcome)" in requests)
        assertTrue("a missing card says Open Beacon to answer.", "Open Beacon to answer." in requests)
        assertTrue("only an ended outcome says the request has ended", "This request has ended." in requests)
        assertTrue("the app-opening guard includes the contact picker", "PhoneTools.launchesApp(tool) || PhoneTools.picksContact(context, tool)" in requests)
        assertTrue("the shade tap returns null instead of dismissing a picker request", "opensAnotherApp(context, card.request.tool)) return null" in requests)
        assertTrue("the notification uses the same guard for Open instead of Allow once", "val launchesApp = opensAnotherApp(context, request.tool)" in requests)
    }
}
