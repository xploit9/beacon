package dev.hermes.android.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import dev.hermes.android.voice.carReplyAudioRoute

/**
 * Owner decision 19 Dec 2026 and Lane LS (4 Nov, "talk now, unlock for private"): the assist activity entry (phones that use an
 * activity instead of the voice-interaction overlay) starts the call at once, locked or not. Locked, the call service reads the lock
 * as it starts (CallTrust.forPhone) and the conversation is untrusted: it talks, and what is private asks for the unlock first.
 * The activities need a running phone, so their order of steps is pinned in the source, like the other assist tests.
 */
class AssistEntryLockTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private fun source(path: String) = File(app, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    @Test fun aHeadsetVoiceActionNeedsAConnectedRouteBeforeItStartsACall() {
        val entry = source("assist/AssistEntryActivity.kt")
        // Any app can send VOICE_COMMAND; a real headset route is what makes that press trusted enough to call at once.
        assertFalse("a headset action with no route opens the assistant panel first", carReplyAudioRoute(Configuration.UI_MODE_TYPE_NORMAL, emptySet()))
        assertTrue("a connected Bluetooth route makes the headset action a call",
            carReplyAudioRoute(Configuration.UI_MODE_TYPE_NORMAL, setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)))
        assertTrue(entry.contains("val headset = isHeadsetVoiceAction(intent?.action) && carReplyAudioRoute(this)"))
        val caller = entry.indexOf("fromSystemAssist()")
        val opened = entry.indexOf("Intent(this, BeaconActivity::class.java)")
        assertTrue("the action and caller decide the target", caller >= 0 && caller < opened)
        assertTrue(entry.contains("assistEntryTarget(intent?.action, fromSystemAssist(), headset)"))
        assertTrue(entry.contains("assistCallerTrusted(caller, home, packageName)"))
        assertTrue(entry.contains("ACTION_ASSIST_CALL"))
        assertTrue(entry.contains("EXTRA_ASSIST_TOKEN"))
        // Only the route-qualified headset path gets the explicit Call purpose.
        assertTrue(entry.contains("if (headset || target.purpose != AssistPurpose.Call) putExtra(EXTRA_ASSIST_PURPOSE, target.purpose.name)"))
        val assistant = source("assist/PhoneAssistant.kt")
        assertTrue("only an explicit Call purpose can skip the assistant role",
            assistant.contains("getStringExtra(EXTRA_ASSIST_PURPOSE) == AssistPurpose.Call.name"))
        assertTrue(assistant.contains("if (directCall && target.purpose == AssistPurpose.Call)"))
        assertEquals(AssistTarget(AssistPurpose.ReadyToCall), assistEntryTarget("android.intent.action.VOICE_COMMAND", fromSystemAssist = false))
        assertEquals(AssistTarget(AssistPurpose.ReadyToCall), assistEntryTarget("android.speech.action.VOICE_SEARCH_HANDS_FREE", fromSystemAssist = false))
        assertEquals(AssistTarget(), assistEntryTarget("android.intent.action.VOICE_COMMAND", fromSystemAssist = false, headset = true))
        assertEquals(AssistTarget(AssistPurpose.ReadyToCall), assistEntryTarget("android.intent.action.VOICE_COMMAND", fromSystemAssist = true, headset = false))
        assertEquals(AssistTarget(AssistPurpose.OpenAssistant), assistEntryTarget("android.intent.action.ASSIST", fromSystemAssist = false))
        assertEquals(AssistTarget(), assistEntryTarget("android.intent.action.ASSIST", fromSystemAssist = true))
        // Locked, a call-at-once target shows through the assistant overlay; an unprovable caller and the no-route drawer unlock first.
        assertTrue(entry.contains("val locked = deviceLockedNow(this)"))
        assertTrue(entry.contains("if (locked && target.purpose == AssistPurpose.Call && BeaconVoiceInteractionService.show())"))
        assertTrue(entry.contains("AssistUnlockActivity.open(this, target)"))
        assertTrue(source("assist/BeaconVoiceInteractionService.kt").contains("fun show(): Boolean = showWith(Bundle())"))
    }

    @Test fun theCallStartsUntrustedAndTheCallServiceReadsTheLock() {
        val effect = source("assist/PhoneAssistant.kt")
        val branch = effect.substringAfter("AssistAction.StartCall ->").substringBefore("\n            AssistAction.ShowCall")
        assertEquals("the call starts at once, locked or not", "vm.callBeacon()", branch.trim())
        val service = source("voice/BeaconCallService.kt")
        // The lock is read where the call starts; a locked one talks and withholds everything private (LockedStartCallTest).
        assertTrue(service.contains("val trust = CallTrust.forPhone(app)"))
        assertTrue(service.contains("val prefetched = if (activeRejoin == null && trust.trusted()) target?.let"))
    }

    // Strix final1126 open question: a screenshot is kept only while the phone is unlocked now, the same two reads as every other
    // private surface, so a lock that came up between two broadcasts never keeps one.
    @Test fun theScreenshotIsKeptOnlyWhileThePhoneIsUnlockedNow() {
        val controller = source("assist/AssistOverlayController.kt")
        val line = controller.lines().single { "fun screenshot(" in it }
        assertTrue(line, "overlayLocked(locked, keyguardLocked())" in line)
    }
}
