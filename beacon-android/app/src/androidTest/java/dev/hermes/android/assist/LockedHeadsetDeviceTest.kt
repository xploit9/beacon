package dev.hermes.android.assist

import android.app.KeyguardManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review item 4: a PIN-locked headset voice press reaches the untrusted overlay over the lock screen through the exported
 * VOICE_COMMAND entry. The emulator's car UI mode is the connected headset/car route the entry now requires.
 */
class LockedHeadsetDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation
    private val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val pkg = app.packageName
    private val assistant = "$pkg/dev.hermes.android.assist.BeaconVoiceInteractionService"
    private val pin = "2468"

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }.trim()

    private fun waitFor(what: String, timeoutMillis: Long, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + timeoutMillis
        while (!condition()) {
            check(SystemClock.uptimeMillis() < until) { "Timed out waiting for $what" }
            Thread.sleep(100)
        }
    }

    private fun <T> main(block: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private fun session(): BeaconAssistSession? = BeaconAssistSession.current?.get()
    private fun displayOn(): Boolean = app.getSystemService(PowerManager::class.java).isInteractive
    private fun controller() = requireNotNull(session()) { "No overlay session" }.controller
    private fun beaconInFront(): Boolean = main {
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).any { it is BeaconActivity }
    }

    private fun collectNodes(): List<SemanticsNode> {
        val decor = session()?.window?.window?.decorView ?: return emptyList()
        fun views(v: android.view.View): Sequence<android.view.View> =
            sequenceOf(v) + ((v as? android.view.ViewGroup)?.let { g ->
                (0 until g.childCount).asSequence().flatMap { views(g.getChildAt(it)) }
            } ?: emptySequence())
        fun all(n: SemanticsNode): Sequence<SemanticsNode> = sequenceOf(n) + n.children.asSequence().flatMap { all(it) }
        return views(decor).filterIsInstance<androidx.compose.ui.platform.ViewRootForTest>()
            .flatMap { all(it.semanticsOwner.unmergedRootSemanticsNode) }.toList()
    }

    private fun hasTag(tag: String): Boolean = main {
        collectNodes().any {
            it.config.getOrNull(SemanticsProperties.TestTag) == tag && it.layoutInfo.isPlaced
        }
    }

    private fun nodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> =
        sequenceOf(root) + (0 until root.childCount).asSequence().flatMap { i ->
            root.getChild(i)?.let { nodes(it) } ?: emptySequence()
        }

    private fun tap(node: AccessibilityNodeInfo) {
        val bounds = Rect().also(node::getBoundsInScreen)
        check(!bounds.isEmpty) { "The picker node has no screen bounds" }
        shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
    }

    private fun clickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable || current.isCheckable) return current
            current = current.parent
        }
        return node
    }

    private fun settle(what: String, select: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        var last = Rect()
        var stable = false
        waitFor("a stable $what in the picker", 10_000) {
            val node = resolverNode(select)
            if (node == null) {
                stable = false
            } else {
                val bounds = Rect().also { clickable(node).getBoundsInScreen(it) }
                stable = !bounds.isEmpty && bounds == last
                if (!stable) last = bounds
                found = node
            }
            stable
        }
        return found
    }

    private fun click(node: AccessibilityNodeInfo) {
        if (!clickable(node).performAction(AccessibilityNodeInfo.ACTION_CLICK)) tap(clickable(node))
    }

    private fun resolverNode(select: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = automation.rootInActiveWindow ?: return null
        if (root.packageName != "android") return null
        return nodes(root).firstOrNull(select)
    }

    private fun chooseBeaconForVoiceCommand() {
        shell("am start -W -a android.intent.action.VOICE_COMMAND")
        waitFor("Android's VOICE_COMMAND picker", 10_000) {
            resolverNode { it.viewIdResourceName == "android:id/button_always" } != null
        }
        val beacon = settle("Beacon row") {
            val label = it.text?.toString().orEmpty() + " " + it.contentDescription?.toString().orEmpty()
            "Beacon" in label && it.isVisibleToUser
        }
        if (beacon == null) {
            val root = automation.rootInActiveWindow
            val labels = if (root == null) "no root" else nodes(root).mapNotNull {
                listOfNotNull(it.text?.toString(), it.contentDescription?.toString(), it.viewIdResourceName).joinToString("/")
            }.filter { it.isNotBlank() }.distinct().joinToString(" | ").take(1800)
            throw IllegalArgumentException("Beacon is not offered for VOICE_COMMAND: $labels")
        }
        click(beacon)
        waitFor("the picker's Always button", 10_000) {
            resolverNode { it.viewIdResourceName == "android:id/button_always" && it.isEnabled } != null
        }
        val always = requireNotNull(settle("Always button") {
            it.viewIdResourceName == "android:id/button_always" && it.isEnabled
        }) { "The picker's Always button disappeared" }
        click(always)
        waitFor("Beacon as the VOICE_COMMAND handler", 15_000) {
            shell("cmd package resolve-activity --brief -a android.intent.action.VOICE_COMMAND")
                .contains("$pkg/dev.hermes.android.assist.AssistEntryActivity")
        }
        shell("input keyevent KEYCODE_HOME")
    }

    @Test(timeout = 300_000) fun voiceCommandOnPinLockedPhoneOpensTheUntrustedOverlay() {
        require(app.packageName.endsWith(".debug")) { "The emulator test runs the debug app" }
        val holders = shell("cmd role get-role-holders android.app.role.ASSISTANT").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val lockDisabled = shell("locksettings get-disabled")
        val keyguard = requireNotNull(app.getSystemService(KeyguardManager::class.java))
        val carBefore = (app.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_CAR
        val voiceHandler = shell("cmd package resolve-activity --brief -a android.intent.action.VOICE_COMMAND")
        val preferredBeacon = voiceHandler.contains("$pkg/dev.hermes.android.assist.AssistEntryActivity")
        var chosePreferred = false
        try {
            runCatching { session()?.let { s -> main { s.hide() } } }
            shell("locksettings clear")
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            waitFor("the unlocked screen", 15_000) { displayOn() && !keyguard.isKeyguardLocked }
            if (!preferredBeacon) {
                chosePreferred = true
                chooseBeaconForVoiceCommand()
            }
            shell("locksettings set-pin $pin")
            shell("locksettings set-disabled false")
            waitFor("the PIN lock to arm", 10_000) { keyguard.isDeviceSecure }
            // The start of a run stops the app, and Android does not bind the service of an assistant that was chosen before that again.
            if ("mBound=true mService=null" in shell("dumpsys voiceinteraction")) {
                shell("cmd role remove-role-holder android.app.role.ASSISTANT $pkg 1")
                waitFor("Beacon to give the role away", 20_000) { shell("settings get secure voice_interaction_service") != assistant }
            }
            shell("cmd role add-role-holder android.app.role.ASSISTANT $pkg")
            waitFor("Beacon to become the assistant", 20_000) { shell("settings get secure voice_interaction_service") == assistant }
            Thread.sleep(2_000)
            if (!carBefore) {
                shell("cmd uimode car yes")
                waitFor("car UI mode", 10_000) {
                    (app.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_CAR
                }
            }
            Thread.sleep(2_000)
            shell("input keyevent KEYCODE_HOME")
            shell("input keyevent KEYCODE_WAKEUP")
            Thread.sleep(1_500)
            shell("input keyevent KEYCODE_SLEEP")
            waitFor("the display off while the PIN keyguard arms", 15_000) { !displayOn() }
            shell("input keyevent KEYCODE_WAKEUP")
            waitFor("the display on with a PIN keyguard", 15_000) {
                displayOn() && keyguard.isKeyguardLocked && keyguard.isDeviceSecure
            }

            val launch = shell("am start -W -a android.intent.action.VOICE_COMMAND")
            assertTrue("the locked headset press lands on Beacon's exported entry: $launch",
                launch.contains("Status: ok") && launch.contains("dev.hermes.android.assist.AssistEntryActivity"))

            try {
                waitFor("the untrusted overlay over the lock screen (launch=$launch)", 15_000) {
                    session()?.controller?.let { it.state.phase == OverlayPhase.Open && it.locked } == true
                }
            } catch (failure: IllegalStateException) {
                val services = shell("dumpsys activity services $pkg | grep -E 'BeaconVoiceInteractionService|ServiceRecord|app='").take(900)
                val activities = shell("dumpsys activity activities | grep -E 'AssistEntryActivity|AssistUnlockActivity|BeaconActivity|mResumedActivity|topResumedActivity|isSleeping'").take(1200)
                val power = shell("dumpsys power | grep -E 'mWakefulness|mInteractive|mScreenBrightnessOverrideFromWindowManager'").take(500)
                val resolved = shell("cmd package resolve-activity --brief -a android.intent.action.VOICE_COMMAND").take(600)
                val crashes = shell("logcat -d -t 160 | grep -i -E 'Beacon|VoiceInteraction|AssistEntry|SecurityException|ActivityTaskManager|AndroidRuntime'").take(1800)
                throw IllegalStateException("${failure.message}; session=${session() != null}; lock=${keyguard.isKeyguardLocked}/${keyguard.isDeviceSecure}/display=${displayOn()}; services=$services; resolved=$resolved; activities=$activities; power=$power; log=$crashes", failure)
            }
            val c = controller()
            assertTrue("the overlay reads the live lock", c.locked)
            assertTrue("the call surface is open", c.state.surface in setOf(OverlaySurface.Pill, OverlaySurface.Live))
            assertFalse("the full Beacon activity stays behind the lock", beaconInFront())
            assertFalse("no chip is drawn over the lock screen", hasTag("assist-chip-0"))
            assertFalse("no mic is drawn over the lock screen", hasTag("assist-mic"))
            assertFalse("no send is drawn over the lock screen", hasTag("assist-send"))
            assertFalse("no conversation text is drawn over the lock screen", hasTag("assist-captions"))
            println("LOCKED_HEADSET_EVIDENCE pinLocked=${keyguard.isKeyguardLocked} secure=${keyguard.isDeviceSecure} " +
                "overlayPhase=${c.state.phase} surface=${c.state.surface} locked=${c.locked} beaconInFront=${beaconInFront()}")
        } finally {
            if (chosePreferred) runCatching { shell("cmd package clear-package-preferred-activities $pkg") }
            runCatching { session()?.let { s -> main { s.hide() } } }
            runCatching { app.calls.hangup() }
            // The PIN goes first: asked before that, the lock screen stays for it, and every later case meets a locked phone.
            runCatching { shell("locksettings clear --old $pin") }
            shell("input keyevent KEYCODE_WAKEUP")
            runCatching { waitFor("the lock screen to be gone", 20_000) { shell("wm dismiss-keyguard"); Thread.sleep(500); !keyguard.isKeyguardLocked } }
            if (!carBefore) shell("cmd uimode car no")
            if (lockDisabled == "true") shell("locksettings set-disabled true")
            if (holders.isEmpty()) shell("cmd role clear-role-holders android.app.role.ASSISTANT")
            else shell("cmd role add-role-holder android.app.role.ASSISTANT ${holders.first()}")
        }
        assertFalse("the phone is unlocked again", keyguard.isKeyguardLocked)
        assertEquals(holders, shell("cmd role get-role-holders android.app.role.ASSISTANT").lines().map { it.trim() }.filter { it.isNotEmpty() })
    }
}
