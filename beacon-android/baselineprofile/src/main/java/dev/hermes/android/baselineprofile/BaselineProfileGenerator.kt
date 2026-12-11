package dev.hermes.android.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The measured journey whose methods become src/main/generated/baselineProfiles/baseline-prof.txt:
 * cold start, opening a chat, scrolling a long transcript and opening the drawer.
 *
 * It drives the real installed app through its own UI, so the profile describes the same code the
 * release build ships. Run it after the app on the device has been signed in once.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val rule = BaselineProfileRule()

    @Test fun profile() = rule.collect(PACKAGE_NAME, includeInStartupProfile = true) {
        pressHome()
        startActivityAndWait()
        device.waitForIdle()
        Thread.sleep(3_000)
        openDrawerAndFirstChat(device)
        // Both directions over the open transcript, long enough to fill the frame pipeline.
        repeat(8) {
            val height = device.displayHeight
            val width = device.displayWidth
            device.swipe(width / 2, height / 3, width / 2, height * 2 / 3, 25)
            device.swipe(width / 2, height * 2 / 3, width / 2, height / 3, 25)
            device.waitForIdle()
        }
        // Opening the drawer and scrolling its rows.
        openDrawer(device)
        device.waitForIdle()
        repeat(3) {
            val height = device.displayHeight
            device.swipe(device.displayWidth / 2, height * 2 / 3, device.displayWidth / 2, height / 3, 25)
            device.waitForIdle()
        }
    }

    private fun openDrawer(device: UiDevice) {
        val height = device.displayHeight
        val width = device.displayWidth
        device.swipe(1, height / 2, width * 3 / 4, height / 2, 30)
        device.waitForIdle()
    }

    /** The drawer's own chats are the first text rows under its header and search field. */
    private fun openDrawerAndFirstChat(device: UiDevice) {
        openDrawer(device)
        Thread.sleep(1_000)
        val rows = device.findObjects(By.clazz("android.widget.TextView"))
            .filter { it.visibleBounds.top > device.displayHeight / 5 && it.text.orEmpty().isNotBlank() }
        rows.minByOrNull { it.visibleBounds.top }?.click()
        device.waitForIdle()
    }
}

private const val PACKAGE_NAME = "dev.hermes.android"
