package dev.hermes.android.ui

import dev.hermes.android.agentphone.phoneSecure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 315, owner 14 Dec 2026: screenshots of the phone now work. Four windows used to set FLAG_SECURE; only the one reason
 * still holds — a call that shares your screen must not be streamed to the call's model — plus the two dialogs that were
 * already secure. The device test (PhoneCapturePolicyTest) proves the window behaviour with real screenshots; this one
 * proves every surface reads the same decision, which no device can see.
 */
class PhonePrivacySourceTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
    private val root = File(module, "src/main/java/dev/hermes/android")

    @Test fun theDecisionIsTheCallsScreenShareAlone() {
        assertFalse(phoneSecure(false))
        assertTrue(phoneSecure(true))
    }

    @Test fun everyPhoneSurfaceSharesOneDecision() {
        val view = File(root, "agentphone/CallPhoneView.kt").readText().replace("\r\n", "\n")
        assertTrue("the call's phone view follows the call", "securePolicy = phoneSecurePolicy(call.screenSharing)" in view)
        val phone = File(root, "agentphone/AgentPhoneActivity.kt").readText().replace("\r\n", "\n")
        assertTrue("the full-screen phone blocks only while sharing", "if (phoneSecure(call.screenSharing)) window.setFlags(" in phone)
        assertTrue("and clears it otherwise", "window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)" in phone)
        assertFalse("the recents thumbnail is no longer blocked", "setRecentsScreenshotEnabled(false)" in phone)
        val bubble = File(root, "voice/CallOverlayWindow.kt").readText().replace("\r\n", "\n")
        assertTrue("the bubble follows the call too", "phoneSecure(read().screenSharing)" in bubble)
    }

    @Test fun theTwoDialogsThatStaySecureKeepTheirOwn() {
        val approval = File(root, "agentphone/AgentApprovalActivity.kt").readText().replace("\r\n", "\n")
        assertTrue("the approval dialog keeps its secure window", "window.setFlags(WindowManager.LayoutParams.FLAG_SECURE" in approval)
        val password = File(root, "ui/NativeSecureForm.kt").readText().replace("\r\n", "\n")
        assertTrue("the password dialog keeps its secure window", "SecureFlagPolicy.SecureOn" in password)
    }

    @Test fun theShareFlagIsWhatTurnsItOnAndOffNotTheWindowFlags() {
        val phone = File(root, "agentphone/AgentPhoneActivity.kt").readText().replace("\r\n", "\n")
        assertEquals("the phone keeps only KEEP_SCREEN_ON at launch",
            "const val WINDOW_FLAGS = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON", phone.lines().first {
                "const val WINDOW_FLAGS" in it
            }.trim())
        assertTrue("the share flag is watched, so a share started mid-call blocks the phone", "LaunchedEffect(call.screenSharing)" in phone)
        // Root review, 14 Dec: opened while the call already shares, the first frame was not secure — a LaunchedEffect runs after it.
        val launch = phone.substringAfter("override fun onCreate(savedInstanceState: Bundle?) {").substringBefore("super.onCreate")
        assertTrue("a phone opened during a share is secure from its first frame",
            "if (phoneSecure((application as BeaconApplication).calls.state.value.screenSharing))" in launch)
        assertTrue("and that flag is set before the window is created", "window.setFlags(WindowManager.LayoutParams.FLAG_SECURE" in launch)
    }
}
