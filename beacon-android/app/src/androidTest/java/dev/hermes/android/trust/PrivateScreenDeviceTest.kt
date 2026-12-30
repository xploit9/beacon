package dev.hermes.android.trust

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.AppState
import dev.hermes.android.ChatState
import dev.hermes.android.FoldDrive
import dev.hermes.android.ResumedBeacon
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.waitFor
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PrivateScreenDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private val fixtureColor = Color.rgb(242, 36, 181)

    private fun shell(command: String): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun capture(name: String): Double {
        val png = shell("screencap -p")
        File(requireNotNull(target.getExternalFilesDir(null)), "private-screen-$name.png").writeBytes(png)
        val image = requireNotNull(BitmapFactory.decodeByteArray(png, 0, png.size)) { "Invalid screencap for $name" }
        try {
            var marker = 0
            var samples = 0
            for (y in 0 until image.height step 4) for (x in 0 until image.width step 4) {
                val pixel = image.getPixel(x, y)
                if (Color.red(pixel) > 200 && Color.green(pixel) < 65 && Color.blue(pixel) in 145..220) marker++
                samples++
            }
            val share = marker.toDouble() / samples
            instrumentation.sendStatus(2, Bundle().apply { putString("privacy_$name", share.toString()) })
            return share
        } finally {
            image.recycle()
        }
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
        Thread.sleep(1_200)
    }

    private fun recents(name: String): Double {
        shell("input keyevent KEYCODE_HOME")
        settle()
        shell("input keyevent KEYCODE_APP_SWITCH")
        settle()
        return capture(name)
    }

    @Test fun theSetupVoiceKeyStaysProtectedAfterRotationAndFoldWidthChange() = withVoiceKey { beacon, model ->
        val portrait = requireNotNull(beacon.activity)
        val orientation = portrait.resources.configuration.orientation
        val initialSize = Regex("Override size: (\\d+x\\d+)").find(shell("wm size").decodeToString())?.groupValues?.get(1)
        try {
            assertVoiceKeyProtected(portrait, model, "voice-key-initial")
            instrumentation.runOnMainSync {
                portrait.requestedOrientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE)
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            waitFor("rotation to recreate the key page", 15_000) {
                beacon.activity?.let { it !== portrait && it.resources.configuration.orientation != orientation } == true
            }
            val rotated = requireNotNull(beacon.activity)
            assertVoiceKeyProtected(rotated, model, "voice-key-rotated")
            shell("wm size 1800x2400")
            waitFor("fold-width configuration to recreate the key page", 15_000) {
                beacon.activity?.let { it !== rotated && it.resources.configuration.smallestScreenWidthDp >= 600 } == true
            }
            assertVoiceKeyProtected(requireNotNull(beacon.activity), model, "voice-key-fold-width")
        } finally {
            shell("wm size ${initialSize ?: "reset"}")
        }
    }

    @Test fun theSetupVoiceKeyStaysProtectedAfterHingeFold() {
        assumeTrue(FoldDrive.enabled)
        FoldDrive.hinge(180)
        FoldDrive.wake()
        waitFor("open hinge") { FoldDrive.state() == 2 }
        try {
            withVoiceKey { beacon, model ->
                val unfolded = beacon.on(inner = true, "before the fold")
                assertVoiceKeyProtected(unfolded, model, "voice-key-inner")
                FoldDrive.hinge(0)
                waitFor("closed hinge") { FoldDrive.state() == 0 }
                FoldDrive.wake()
                val folded = beacon.on(inner = false, "after the fold")
                assertTrue("folding recreated the activity", folded !== unfolded)
                assertVoiceKeyProtected(folded, model, "voice-key-cover")
            }
        } finally {
            FoldDrive.hinge(180)
            FoldDrive.wake()
        }
    }

    private fun withVoiceKey(test: (ResumedBeacon, BeaconViewModel) -> Unit) {
        val oldBlock = LockLeaveStore.blockScreenshots(target)
        val oldLock = LockLeaveStore.choice(target)
        LockLeaveStore.writeChoice(target, "off")
        LockLeaveStore.writeBlockScreenshots(target, false)
        dev.hermes.android.agentphone.setBlockScreenshots(false)
        try {
            ResumedBeacon().use { beacon ->
                beacon.launch()
                waitFor("Beacon to resume") { beacon.activity != null }
                lateinit var model: BeaconViewModel
                instrumentation.runOnMainSync {
                    model = ViewModelProvider(requireNotNull(beacon.activity))[BeaconViewModel::class.java]
                    val field = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }
                    @Suppress("UNCHECKED_CAST")
                    val state = field.get(model) as MutableStateFlow<AppState>
                    state.value = state.value.copy(setupWizard = true, setupStep = "voice-key", restoringSession = false)
                }
                test(beacon, model)
            }
        } finally {
            LockLeaveStore.writeBlockScreenshots(target, oldBlock)
            LockLeaveStore.writeChoice(target, oldLock)
            dev.hermes.android.agentphone.setBlockScreenshots(oldBlock)
        }
    }

    private fun assertVoiceKeyProtected(activity: BeaconActivity, model: BeaconViewModel, captureName: String) {
        settle()
        instrumentation.runOnMainSync {
            assertTrue("the setup key page survived recreation",
                ViewModelProvider(activity)[BeaconViewModel::class.java] === model && model.ui.value.setupStep == "voice-key")
            activity.addContentView(View(activity).apply { setBackgroundColor(fixtureColor) },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        settle()
        assertEquals("the key page disappears from screenshots ($captureName)", 0.0, capture(captureName), 0.0)
    }

    @Test fun theSwitchesHideTheWindowAndItsTaskThumbnail() {
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        val oldBlock = LockLeaveStore.blockScreenshots(target)
        val oldPrivate = LockLeaveStore.privateScreen(target)
        val oldLock = LockLeaveStore.choice(target)
        LockLeaveStore.writeChoice(target, "off")
        val activity = instrumentation.startActivitySync(Intent(target, BeaconActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as BeaconActivity
        lateinit var model: BeaconViewModel
        try {
            instrumentation.runOnMainSync {
                model = ViewModelProvider(activity)[BeaconViewModel::class.java]
                model.setBlockScreenshots(false)
                model.setPrivateScreen(false)
                activity.addContentView(View(activity).apply { setBackgroundColor(fixtureColor) },
                    FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            }
            settle()
            assertTrue("the marker is visible in an unprotected capture", capture("open") > 0.5)
            instrumentation.runOnMainSync { model.setBlockScreenshots(true) }
            settle()
            assertEquals("the protected window contributes no marker pixels", 0.0, capture("blocked"), 0.0)

            instrumentation.runOnMainSync { model.setBlockScreenshots(false) }
            settle()
            assertTrue("the unprotected Recents thumbnail shows the marker", recents("recents_open") > 0.03)

            shell("am start -n ${target.packageName}/dev.hermes.android.BeaconActivity")
            settle()
            instrumentation.runOnMainSync { model.setPrivateScreen(true) }
            settle()
            assertEquals("the private Recents thumbnail shows no marker pixels", 0.0, recents("recents_private"), 0.0)

            // 300: a private chat hides its thumbnail whatever the switch says; screenshots stay the owner's own, and the ordinary chat after it shows again.
            shell("am start -n ${target.packageName}/dev.hermes.android.BeaconActivity")
            settle()
            fun privateChat(on: Boolean) = instrumentation.runOnMainSync {
                @Suppress("UNCHECKED_CAST")
                val chat = BeaconViewModel::class.java.getDeclaredField("_chat").apply { isAccessible = true }.get(model) as MutableStateFlow<ChatState>
                chat.value = chat.value.copy(privateChat = on)
            }
            privateChat(true)
            instrumentation.runOnMainSync { model.setPrivateScreen(false) }
            settle()
            assertTrue("a private chat blocks the owner's screenshot", capture("chat_private") > 0.5)
            assertEquals("the private chat's Recents thumbnail shows marker pixels", 0.0, recents("recents_chat_private"), 0.0)
            shell("am start -n ${target.packageName}/dev.hermes.android.BeaconActivity")
            settle()
            privateChat(false)
            settle()
            assertTrue("the ordinary chat's Recents thumbnail shows the marker again", recents("recents_chat_ordinary") > 0.03)
        } finally {
            instrumentation.runOnMainSync {
                LockLeaveStore.writeBlockScreenshots(target, oldBlock)
                LockLeaveStore.writePrivateScreen(target, oldPrivate)
                LockLeaveStore.writeChoice(target, oldLock)
                dev.hermes.android.agentphone.setBlockScreenshots(oldBlock)
                activity.finish()
            }
        }
    }
}
