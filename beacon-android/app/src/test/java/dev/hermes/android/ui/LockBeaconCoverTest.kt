package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Row 270: the few lock wiring facts no green device case covers. Pure lock arithmetic lives in [LockBeaconTest]; the
 * cover, locks, notices, PiP, video, approval and agent phone transitions are proven on a device by LockBeaconDeviceTest,
 * NativeActivityDeviceTest, HermesPhoneRequestNotificationDeviceTest, ReplyFromNotificationDeviceTest and the other
 * lock device classes. Only the Recents thumbnail switch and the fail-open shortcut marker stay here.
 */
class LockBeaconCoverTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
    private val source = File(module, "src/main/java/dev/hermes/android")
    private val activity = File(source, "BeaconActivity.kt").readText().replace("\r\n", "\n")
    private val video = File(source, "ui/ChatVideoActivity.kt").readText().replace("\r\n", "\n")
    private val lock = File(source, "ui/LockBeacon.kt").readText().replace("\r\n", "\n")
    private val gate = lock.substringAfter("internal class LockGate(").substringBefore("\n}\n\n", missingDelimiterValue = lock)

    @Test fun aBeaconWithTheLockOnHandsAndroidNoThumbnail() {
        val privacy = lock.substringAfter("internal fun applyBeaconWindowPrivacy(").substringBefore("\n}", missingDelimiterValue = lock)
        assertTrue("the switch follows the setting, not the cover", "activity.setRecentsScreenshotEnabled(!secure && allowRecents)" in privacy &&
            "recentsScreenshotAllowed(LockLeaveStore.choice(activity), LockLeaveStore.privateScreen(activity))" in privacy)
        assertTrue("a secret page also suppresses the task thumbnail", "screenshotBlocked(activity.window, blockWindow)" in privacy)
        assertTrue("protected video also blocks the live Recents surface", "recentsNeedsSecureWindow(allowRecents, activity is ChatVideoActivity, Build.VERSION.SDK_INT)" in privacy &&
            "applyBlockScreenshots(activity.window, blockWindow)" in privacy)
        assertTrue("the switch is one decision for both switches", "internal fun recentsScreenshotAllowed(lockChoice: String, privateScreen: Boolean): Boolean" in lock)
        val stop = activity.substringAfter("internal fun leaveForeground()").substringBefore("\n    }", missingDelimiterValue = activity)
        assertTrue("the stop reapplies the saved choices before the frame is taken", "applyBeaconWindowPrivacy(this, terminal || LockLeaveStore.blockScreenshots(this))" in stop)
        assertTrue("the terminal stays secure when the app leaves", "val terminal = vm?.ui?.value?.let(::isTerminalRoute) == true" in stop)
        assertTrue("only a real leave records through the shared gate", "if (lock.leave())" in stop && "activity.isChangingConfigurations" in gate)
        assertFalse("the terminal page does not reset window privacy itself", "applyBeaconWindowPrivacy" in File(source, "ui/terminal/HostTerminalPage.kt").readText())
        val videoCreate = video.substringAfter("override fun onCreate(").substringBefore("setContent {")
        assertTrue("the video window uses the same rule before composing", "applyBeaconWindowPrivacy(this)" in videoCreate)
        assertFalse("a cover that is not up yet no longer lets the picture through", "if (locked) recentsScreenshot(!locked)" in activity)
    }

    @Test fun theFailOpenIsNamedWithItsLimit() {
        val unlock = lock.substringAfter("internal fun askForUnlock(")
        assertTrue("the shortcut is named", "// shortcut:" in unlock)
        assertTrue("with what it costs", "never asks" in unlock)
    }
}

