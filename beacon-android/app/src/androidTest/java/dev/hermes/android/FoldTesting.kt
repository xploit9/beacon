package dev.hermes.android

import android.app.Activity
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.ui.NATIVE_WINDOW_CONTENT
import kotlin.math.abs

/**
 * Lane fold-book: the fold emulator's hinge, moved from the host. A test logs `FoldDrive: <id> emu <command>`; fold-drive.py (lane
 * tools, run beside device-test.py under the lane's lease) runs it on the emulator console and writes <id> to [ACK].
 */
internal object FoldDrive {
    const val ACK = "/data/local/tmp/fold-drive-ack"
    private val run = java.lang.Long.toString(System.currentTimeMillis() % 2_000_000_000L, 36)
    private var seq = 0

    /** Passed only by fold-drive.py: without it the hinge tests skip, as on every phone without the host driver. */
    val enabled get() = InstrumentationRegistry.getArguments().getString("fold_drive") == "1"

    fun sh(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
        ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().readText()
    }

    fun emu(command: String) {
        val id = "$run:${++seq}"
        val until = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < until) {
            Log.i("FoldDrive", "$id emu $command")
            val resend = SystemClock.elapsedRealtime() + 2_000
            while (SystemClock.elapsedRealtime() < resend) {
                if (sh("cat $ACK").trim() == id) return
                Thread.sleep(30)
            }
        }
        throw AssertionError("fold-drive.py did not run: $command")
    }

    fun hinge(degrees: Int) = emu("sensor set hinge-angle0 $degrees")

    /** Folding to the cover puts this emulator to sleep. */
    fun wake() { sh("input keyevent KEYCODE_WAKEUP"); sh("wm dismiss-keyguard") }

    /** 0 closed (cover), 1 half open, 2 open: the committed device state. */
    fun state(): Int = Regex("Committed state: DeviceState\\{identifier=(\\d+)").find(sh("cmd device_state state"))?.groupValues?.get(1)?.toInt() ?: -1

    /** Whether Android lists a live hinge-sensor connection for the app (the battery rule), not only the app's own count. */
    fun appHoldsHingeSensor(): Boolean = sh("dumpsys sensorservice").lineSequence()
        .dropWhile { !it.contains("open event connections") }
        .takeWhile { !it.contains("Previous Registrations") }
        // Android names a connection after the listener's class (dev.hermes.android.ui...), not the package.
        .joinToString("\n").split(Regex("Connection Number:")).any { it.contains("dev.hermes.android") && it.contains("hinge", ignoreCase = true) }
}

/**
 * The Beacon activity in front now (a fold relaunches it). Started from the shell like a launcher, so leaving and coming back
 * (`am start` again) returns to the same task; [close] finishes every Beacon activity it saw.
 */
internal class ResumedBeacon : AutoCloseable {
    @Volatile var activity: BeaconActivity? = null
    private val live = java.util.Collections.synchronizedSet(mutableSetOf<BeaconActivity>())
    private val callback = ActivityLifecycleCallback { activity, stage ->
        if (activity !is BeaconActivity) return@ActivityLifecycleCallback
        if (stage == Stage.CREATED) live.add(activity)
        if (stage == Stage.RESUMED) this.activity = activity
        if (stage == Stage.DESTROYED) { live.remove(activity); if (this.activity === activity) this.activity = null }
    }
    init { ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(callback) }

    fun launch() { FoldDrive.sh("am start -W -n dev.hermes.android.debug/dev.hermes.android.BeaconActivity") }

    override fun close() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { live.toList().forEach { it.finish() } }
        val until = SystemClock.elapsedRealtime() + 10_000
        while (live.isNotEmpty() && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
        ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(callback)
    }

    /** The resumed activity on the inner screen (smallest width 600 dp or more) or on the cover. */
    fun on(inner: Boolean, what: String): BeaconActivity {
        waitFor("Beacon in front on the ${if (inner) "inner screen" else "cover"} $what", 15_000) {
            activity?.let { (it.resources.configuration.smallestScreenWidthDp >= 600) == inner && it.window.decorView.width > 0 } == true
        }
        return activity!!
    }
}

internal fun waitFor(what: String, millis: Long = 5_000, detail: () -> String = { "" }, check: () -> Boolean) {
    val until = SystemClock.elapsedRealtime() + millis
    while (!check() && SystemClock.elapsedRealtime() < until) Thread.sleep(25)
    if (!check()) throw AssertionError("timed out: $what ${detail()}".trim())
}

/** "" when the app's content box fills its window, else what it covers; read from the activity's own Compose semantics. */
internal fun fillGap(activity: Activity): String {
    var gap = "no content box"
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        val decor = activity.window.decorView
        val root = composeRoot(decor) ?: return@runOnMainSync
        val nodes = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
        val box = nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == NATIVE_WINDOW_CONTENT }
        gap = if (box != null) {
            val b = box.boundsInWindow
            if (abs(b.left) <= 1f && abs(b.top) <= 1f && abs(b.right - decor.width) <= 1f && abs(b.bottom - decor.height) <= 1f) ""
            else "content box $b in a ${decor.width}x${decor.height} window"
        } else {
            // A build without the tag (the red run on the base app): what the app draws must reach past the middle of the window.
            val drawn = nodes.filter { it.id != root.semanticsOwner.rootSemanticsNode.id && it.boundsInWindow.width > 0f }
            val right = drawn.maxOfOrNull { it.boundsInWindow.right } ?: 0f
            if (right >= decor.width * .75f) "" else "everything Beacon draws ends at x=$right in a ${decor.width}x${decor.height} window"
        }
    }
    return gap
}

/** The Compose tree in a window. The Compose test rule lists only windows in front, and Android pauses a picture-in-picture one. */
internal fun composeRoot(view: View): ViewRootForTest? = view as? ViewRootForTest
    ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { composeRoot(group.getChildAt(it)) } }

/** The app fills its window within [millis], without leaving it. */
internal fun assertFills(beacon: ResumedBeacon, inner: Boolean, what: String, millis: Long = 3_000) {
    val until = SystemClock.elapsedRealtime() + millis
    var gap: String
    do {
        gap = beacon.activity?.let(::fillGap) ?: "no activity"
        if (gap.isEmpty()) return
        Thread.sleep(50)
    } while (SystemClock.elapsedRealtime() < until)
    throw AssertionError("Beacon does not fill the ${if (inner) "inner screen" else "cover"} $what: $gap")
}
