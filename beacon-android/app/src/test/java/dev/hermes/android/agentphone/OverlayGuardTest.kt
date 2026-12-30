package dev.hermes.android.agentphone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 269, owner 14 Dec 2026: an app allowed to draw over others could cover the amount or the command on an approval, a payment or a
 * vault form and leave Allow showing. Android 12+ lets a window hide every non-system overlay; older phones refuse a touch an
 * overlay obscured. The window that asks is the one the owner answers in, and it asks before its first frame.
 */
class OverlayGuardTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }

    private fun source(path: String) = File(module(), path).readText().replace("\r\n", "\n")

    private fun chat() = source("src/main/java/dev/hermes/android/ui/ChatScreen.kt")

    @Test fun thePermissionAndroidAsksForIsInTheManifest() {
        assertTrue("setHideOverlayWindows needs it", "android.permission.HIDE_OVERLAY_WINDOWS" in source("src/main/AndroidManifest.xml"))
    }

    @Test fun thePaymentWindowIsGuardedBeforeItsFirstFrame() {
        val activity = source("src/main/java/dev/hermes/android/agentphone/AgentApprovalActivity.kt")
        val guard = activity.indexOf("window.guardAgainstOverlays()")
        assertTrue("before super.onCreate", guard >= 0 && guard < activity.indexOf("super.onCreate(savedInstanceState)"))
    }

    @Test fun aVaultFormGuardsItsOwnDialogWindow() {
        assertTrue("DialogOverlayGuard()" in source("src/main/java/dev/hermes/android/ui/NativeSecureForm.kt"))
    }

    /** Keys, passwords and sign-in codes: a page that masks what is typed hides other apps' windows meanwhile, wherever the page moves to. */
    @Test fun everyMaskedFieldHidesOverlays() {
        val guards = Regex("(?<!fun )\\b(Window|Dialog|Popup)OverlayGuard\\(\\)")
        val masked = File(module(), "src/main/java").walk().filter { it.extension == "kt" }.map { it.name to it.readText() }
            .filter { "PasswordVisualTransformation()" in it.second }.toList()
        assertTrue("the fields were found", masked.size >= 6)
        for ((name, code) in masked) assertTrue(name, guards.findAll(code).count() >= code.split("PasswordVisualTransformation()").size - 1)
    }

    /** Android 10 and 11 cannot hide overlays: without this line a covered tap on Allow is taken. */
    @Test fun everyTouchIsNotedBeforeAnyViewSeesIt() {
        val activity = source("src/main/java/dev/hermes/android/BeaconActivity.kt")
        assertTrue("override fun dispatchTouchEvent" in activity && "ObscuredTouch.note(event)" in activity)
    }

    /** The phone card lets the other apps' windows back when Beacon shrinks to the call window; a flag on its own window would not. */
    @Test fun thePhoneCardLeavesHidingToTheScreenBehindIt() {
        val card = source("src/main/java/dev/hermes/android/ui/HermesPhoneApproval.kt")
        assertTrue("WindowOverlayGuard()" in card && "PopupOverlayGuard()" in card)
        assertFalse("DialogOverlayGuard()" in card)
    }

    @Test fun theCallCardAndCountdownHideOverlaysButTheCountdownDoesNotFilterItsOwnWindow() {
        val activity = source("src/main/java/dev/hermes/android/BeaconActivity.kt")
        assertTrue("the call card is a popup window of its own", "PopupOverlayGuard()" in activity)
        assertTrue("and the screen behind it hides overlays too", "WindowOverlayGuard()" in activity)
        val countdown = source("src/main/java/dev/hermes/android/ui/PhoneCallCountdown.kt")
        assertFalse("the countdown must not filter its own window on Android 10 and 11", "DialogOverlayGuard()" in countdown)
        assertTrue("and the screen behind it hides overlays too", "WindowOverlayGuard()" in countdown)
    }

    @Test fun aRefusedTapIsExplainedInEveryLanguage() {
        val locales = JSONObject(File(module(), "src/main/assets/native-locales.json").readText())
        val key = "another app covers this screen."
        val languages = locales.keys().asSequence().toList()
        assertEquals("the app speaks sixteen languages", 16, languages.size)
        for (language in languages) assertTrue(language, locales.getJSONObject(language).optString(key).isNotBlank())
        assertTrue("the chat cards show it", "uiText(\"Another app covers this screen.\")" in chat())
    }
}
