package dev.hermes.android.assist

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.voice.VisibleActivityInfo
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.speech.RecognitionService
import android.telecom.DisconnectCause
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.content.ContextCompat
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallException
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.AppState
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.core.Draft
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.data.checkpointBoxes
import dev.hermes.android.loginLiveTest
import dev.hermes.android.phone.HandledRequests
import dev.hermes.android.phone.HermesPhoneCard
import dev.hermes.android.phone.HermesPhoneEngine
import dev.hermes.android.phone.HermesPhoneRequest
import dev.hermes.android.phone.IntentActionsBackend
import dev.hermes.android.phone.PhoneAccess
import dev.hermes.android.phone.PhoneCapability
import dev.hermes.android.phone.PhoneLink
import dev.hermes.android.phone.PhoneOrigin
import dev.hermes.android.phone.RealPhoneTools
import dev.hermes.android.phone.deviceLockedNow
import dev.hermes.android.preferences
import dev.hermes.android.push.ShownChat
import dev.hermes.android.ui.HermesPhoneApproval
import dev.hermes.android.ui.LockLeave
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.bootCount
import dev.hermes.android.ui.presenceState
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.voice.BeaconCallService
import dev.hermes.android.voice.CALL_ANDROID_REFUSED
import dev.hermes.android.voice.CallHandoff
import dev.hermes.android.voice.CallSpec
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.CallTranscript
import dev.hermes.android.voice.CallTrust
import dev.hermes.android.voice.DirectVoice
import dev.hermes.android.voice.LockScreenAccess
import dev.hermes.android.voice.NativePcm
import dev.hermes.android.voice.PhoneApprovalText
import dev.hermes.android.voice.PhoneVoiceBridge
import dev.hermes.android.voice.TalkBesideCalls
import dev.hermes.android.voice.callText
import dev.hermes.android.voice.providerRejectionMessage
import dev.hermes.android.ui.sphere.SphereState
import dev.hermes.android.ui.normalized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Lanes assist-overlay, ux-overlay and ux2-overlay: Beacon's own assistant overlay on the emulator, end to end. It makes Beacon the phone's
 * assistant for the run (cmd role, test only), opens the overlay over the home screen, over another app and over the lock screen,
 * asks in writing, listens, starts the live conversation at once (the side button talks, with no tap and no other window: the text box stays and the captions sit above it),
 * ends it with the orb and by closing, checks that over the lock screen the side button talks at once (nothing of it drawn, then a private ask
 * shows the unlock line and the unlock carries the same conversation on) and that the chips fit whole, that a failed send
 * goes back to the pill and a failed call shows its short reason, and takes the
 * review screenshots in four looks (dark, light, Arabic right to left in dark, 1.3x text in light). Everything it changes on the phone (assistant, recognizer, lock screen, dark mode, text size, app language)
 * is put back in `finally`.
 *
 * Opt-in and demo-only: run through device-test.py with `--isolated --grant-mic --arg assistOverlay=1`, which signs the debug app in
 * to the isolated demo Hermes (8446) and puts the owner's debug state back afterwards. The cases on a made-up call or a synthetic Hermes need neither,
 * only a signed-out app and `--grant-mic`.
 */
class AssistOverlayDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation
    private val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val pkg = app.packageName
    private val assistant = "$pkg/dev.hermes.android.assist.BeaconVoiceInteractionService"
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "assist-overlay-shots").apply { deleteRecursively(); mkdirs() } }
    private val timings = JSONObject()
    private val warmShows = mutableListOf<Long>()
    /** The synthetic Hermes of [signedInToHermes]. */
    private lateinit var synthetic: NativeExperienceFixture
    /** The calls Beacon gave back to it. */
    private val released = AtomicInteger()

    /** One look the screenshots are taken in. */
    private data class Look(val name: String, val night: Boolean, val fontScale: String, val arabic: Boolean)
    private val looks = listOf(
        Look("dark", night = true, fontScale = "1.0", arabic = false),
        Look("light", night = false, fontScale = "1.0", arabic = false),
        Look("ar-dark", night = true, fontScale = "1.0", arabic = true),
        Look("large-light", night = false, fontScale = "1.3", arabic = false),
    )

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }.trim()

    private fun waitFor(what: String, timeoutMillis: Long, condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + timeoutMillis
        while (!condition()) {
            check(SystemClock.uptimeMillis() < until) { "Timed out waiting for $what" }
            Thread.sleep(100)
        }
    }

    private fun <T> main(block: () -> T): T { var value: Result<T>? = null; instrumentation.runOnMainSync { value = runCatching(block) }; return value!!.getOrThrow() }

    private fun session(): BeaconAssistSession? = BeaconAssistSession.current?.get()
    private fun controller() = requireNotNull(session()) { "No overlay session" }.controller

    private fun beaconInFront(): Boolean = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).any { it is BeaconActivity } }

    /**
     * The overlay window's own frames over [millis] (FrameMetrics): how many it drew each second, what they cost from the intended
     * vsync to done, how long the render thread took to draw and swap them, and how many missed their deadline. The QA emulator keeps
     * animator durations at 0, which the overlay reads as reduced motion (a still constellation that draws nothing between changes), so
     * motion is switched on for the measurement and the scale put back after it.
     */
    private fun frames(label: String, millis: Long = 3_000) {
        val window = session()?.window?.window ?: return
        val scale = shell("settings get global animator_duration_scale")
        val costs = java.util.concurrent.ConcurrentLinkedQueue<LongArray>()
        val thread = android.os.HandlerThread("assist-frames").apply { start() }
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            costs += longArrayOf(metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION), metrics.getMetric(android.view.FrameMetrics.DEADLINE),
                metrics.getMetric(android.view.FrameMetrics.SYNC_DURATION) + metrics.getMetric(android.view.FrameMetrics.COMMAND_ISSUE_DURATION) +
                    metrics.getMetric(android.view.FrameMetrics.SWAP_BUFFERS_DURATION))
        }
        val elapsed: Long
        try {
            shell("settings put global animator_duration_scale 1")
            Thread.sleep(800)
            main { window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(thread.looper)) }
            val start = SystemClock.uptimeMillis()
            Thread.sleep(millis)
            main { window.removeOnFrameMetricsAvailableListener(listener) }
            elapsed = SystemClock.uptimeMillis() - start
        } finally {
            shell("settings put global animator_duration_scale ${scale.ifBlank { "1" }.takeIf { it != "null" } ?: "1"}")
            thread.quitSafely()
        }
        val all = costs.toList()
        val ms = all.map { it[0] / 1e6 }.sorted()
        val render = all.map { it[2] / 1e6 }.sorted()
        fun pct(values: List<Double>, p: Double) = if (values.isEmpty()) 0.0 else Math.round(values[((values.size - 1) * p).toInt()] * 10) / 10.0
        frameTimes.put(label, JSONObject().put("fps", Math.round(ms.size * 10_000.0 / elapsed) / 10.0).put("frames", ms.size).put("seconds", elapsed / 1000.0)
            .put("p50_ms", pct(ms, .5)).put("p90_ms", pct(ms, .9)).put("p99_ms", pct(ms, .99)).put("render_p50_ms", pct(render, .5))
            .put("missed_deadline", all.count { it[1] > 0 && it[0] > it[1] })
            .put("mood", dustMood(controller().state).name))
        Thread.sleep(400)
    }
    private val frameTimes = JSONObject()

    /** Every semantics node the overlay window holds now, unmerged; call on the main thread (see [onNodes]). */
    private fun collectNodes(): List<SemanticsNode> = session()?.window?.window?.decorView?.let(::nodesUnder).orEmpty()

    private fun nodesUnder(root: android.view.View): List<SemanticsNode> {
        fun views(v: android.view.View): Sequence<android.view.View> =
            sequenceOf(v) + ((v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).asSequence().flatMap { views(g.getChildAt(it)) } } ?: emptySequence())
        fun all(n: SemanticsNode): Sequence<SemanticsNode> = sequenceOf(n) + n.children.asSequence().flatMap { all(it) }
        return views(root).filterIsInstance<androidx.compose.ui.platform.ViewRootForTest>().flatMap { all(it.semanticsOwner.unmergedRootSemanticsNode) }.toList()
    }

    /** Reads the overlay's semantics on the main thread, where Compose keeps them. */
    private fun <T> onNodes(read: (List<SemanticsNode>) -> T): T = main { read(collectNodes()) }

    private fun SemanticsNode.tag(): String? = config.getOrNull(SemanticsProperties.TestTag)

    private fun hasTag(tag: String): Boolean = onNodes { all -> all.any { it.tag() == tag && it.layoutInfo.isPlaced } }

    /** Which of the text box, its field and the orb is not on screen, each by name, with what the overlay's window is at that moment; null when all are. */
    private fun missingFromTextBox(): String? = onNodes { all ->
        val missing = listOf("assist-pill", "assist-field", "assist-live").mapNotNull { tag ->
            val found = all.filter { it.tag() == tag }
            if (found.isEmpty()) "$tag is not there" else if (found.none { it.layoutInfo.isPlaced }) "$tag is not placed" else null
        }
        val decor = session()?.window?.window?.decorView
        if (missing.isEmpty()) null else "$missing of ${all.size} nodes; window " +
            (decor?.let { "${it.width}x${it.height} attached=${it.isAttachedToWindow} shown=${it.isShown}" } ?: "gone") + "; ${session()?.controller?.let { "${it.state} locked=${it.locked}" }}"
    }

    private fun assertTextBox(missing: String? = missingFromTextBox()) = assertNull("The text box stays during the conversation", missing)

    /** What the text box says, its hint or the words in it; null while it is not on screen. */
    private fun boxWords(): String? = onNodes { all ->
        fun words(n: SemanticsNode): List<String> = n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            listOfNotNull(n.config.getOrNull(SemanticsProperties.EditableText)?.text) + n.children.flatMap { words(it) }
        all.firstOrNull { it.tag() == "assist-pill" && it.layoutInfo.isPlaced }?.let { pill -> words(pill).filter { it.isNotBlank() }.joinToString(" ") }
    }

    /** The words the overlay shows now: every text and field value on screen. */
    private fun shownTexts(): List<String> = onNodes { all -> all.flatMap { n ->
        n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + listOfNotNull(n.config.getOrNull(SemanticsProperties.EditableText)?.text)
    } }

    /** Clicks the overlay control tagged [tag] through Compose's own semantics in this process; false when it is not on screen. */
    private fun clickTag(tag: String): Boolean = onNodes { all ->
        all.firstOrNull { it.tag() == tag }?.config?.getOrNull(SemanticsActions.OnClick)?.action?.invoke() == true
    }

    /** A finger on the middle of the control tagged [tag]: it only gets there when nothing lies over it. Gives that point. */
    private fun tap(tag: String): String = boundsOf(tag).single().let { (left, right, top, bottom) -> "${((left + right) / 2).toInt()} ${((top + bottom) / 2).toInt()}" }.also { shell("input tap $it") }

    /** How much of the overlay's window the keyboard takes, in pixels. */
    private fun keyboard(): Int = main { session()?.window?.window?.decorView?.let(ViewCompat::getRootWindowInsets)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0 }

    /** Runs [test] with the phone's setting [name] ("system font_scale") at [value], and puts it back. */
    private fun withSetting(name: String, value: String, test: () -> Unit) {
        val prior = shell("settings get $name")
        try { shell("settings put $name $value"); test() }
        finally { shell(if (prior == "null" || prior.isBlank()) "settings delete $name" else "settings put $name $prior") }
    }

    /** Puts the overlay in [change]'s state, for the stills of what is rare to reach on demand (a send that failed, a call that didn't start). */
    private fun stage(change: (AssistOverlayState) -> AssistOverlayState) = main {
        val c = controller()
        AssistOverlayController::class.java.getDeclaredMethod("setState", AssistOverlayState::class.java).apply { isAccessible = true }.invoke(c, change(c.state))
    }

    /**
     * Waits for the main thread to go quiet, but never for good: with a live conversation up the dust animates and the instrumentation's
     * idle wait can go on forever (it stopped a whole run twice), so a screenshot takes the screen as it is after [millis].
     */
    private fun waitIdle(millis: Long = 3_000) {
        val waiter = Thread { runCatching { instrumentation.waitForIdleSync() } }.apply { isDaemon = true; start() }
        waiter.join(millis)
    }

    private fun capture(name: String, settle: Long = 700, dir: File = shots) {
        waitIdle()
        Thread.sleep(settle)
        val image = requireNotNull(automation.takeScreenshot()) { "No screenshot" }
        File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    /** Opens the overlay the way the system does and waits for its first dust frame. Returns that frame's time from onShow. */
    private fun summon(): Long {
        val before = session()?.controller?.firstFrames?.size ?: 0
        // The assist key is the phone's own gesture path. `cmd voiceinteraction show` needs a permission the shell lacks on
        // Android 16, so it is only the fallback for builds that do not route the key.
        // The side button wakes a dark phone, this key does not.
        shell("input keyevent KEYCODE_WAKEUP"); shell("input keyevent KEYCODE_ASSIST")
        val shown = runCatching { waitFor("the overlay", 8_000) { (session()?.controller?.firstFrames?.size ?: 0) > before } }.isSuccess
        if (!shown) {
            shell("cmd voiceinteraction show")
            waitFor("the overlay after cmd voiceinteraction show", 10_000) { (session()?.controller?.firstFrames?.size ?: 0) > before }
        }
        waitFor("the summon to finish", 5_000) { controller().state.phase == OverlayPhase.Open }
        return controller().firstFrames.last()
    }

    /** Beacon's app language before the run; empty when the owner chose none. */
    private var appLocales = ""

    private fun restoreAppLocale() {
        // executeShellCommand passes no shell quoting, so an "empty" --locales argument would become the locale "und".
        shell(if (appLocales.isEmpty()) "cmd locale set-app-locales $pkg" else "cmd locale set-app-locales $pkg --locales ${appLocales.replace(" ", "")}")
    }

    /** Switches the phone to [look]; the overlay reads its language on the next summon, its theme and text size at once. */
    private fun wear(look: Look) {
        shell("cmd uimode night ${if (look.night) "yes" else "no"}")
        shell("settings put system font_scale ${look.fontScale}")
        if (look.arabic) shell("cmd locale set-app-locales $pkg --locales ar") else restoreAppLocale()
        Thread.sleep(2_000)
    }

    private fun dismissWithBack(what: String = "the overlay to close") {
        shell("input keyevent KEYCODE_BACK")
        waitForDetail(what, 6_000, { "keyboard=${keyboard()} ${shownTexts()} ${overlayState()}" }) { controller().state.phase == OverlayPhase.Hidden }
    }

    /** [waitFor] whose failure message carries what [detail] says when the wait ends, not when it began. */
    private fun waitForDetail(what: String, timeoutMillis: Long, detail: () -> String, condition: () -> Boolean) {
        try { waitFor(what, timeoutMillis, condition) } catch (error: IllegalStateException) { throw IllegalStateException("${error.message}: ${detail()}", error) }
    }

    /** The app's own recent warnings and errors, for a failure message: what Android and the app logged while the overlay waited. */
    private fun logTail(): String = shell("logcat -d -t 3000 -v brief *:W").lines()
        .filter { line -> listOf("dev.hermes", "Beacon", "ForegroundService", "AndroidRuntime", "VoiceInteraction").any { line.contains(it) } }.takeLast(14).joinToString(" | ") { it.take(220) }

    /** What the overlay and the assistant chat hold, for a failure message. */
    private fun overlayState(): String {
        val c = session()?.controller ?: return "no session"
        val vm = c.vm
        val ui = vm?.ui?.value
        val chat = vm?.chat?.value
        return "overlay=${c.state.copy(ask = c.state.ask?.copy(answer = c.state.ask?.answer?.take(80).orEmpty()))} " +
            "ui=[auth=${ui?.authenticated} restoring=${ui?.restoringSession} loading=${ui?.loading} connected=${ui?.connected} tab=${ui?.tab} opening=${ui?.beaconOpening} beaconError=${ui?.beaconError} notice=${ui?.notice} error=${ui?.error}] " +
            "call=[active=${app.calls.state.value.active} state=${app.calls.state.value.state} error=${app.calls.state.value.error.take(80)} reason=${app.calls.state.value.failureReason.take(80)}] " +
            "chat=[session=${chat?.sessionId?.take(8)} stream=${chat?.streamId?.take(8)} uncertain=${chat?.uncertain?.take(8)} status=${chat?.status} messages=${chat?.messages?.size} " +
            "last=${chat?.messages?.takeLast(3)?.map { it.role + ":" + it.text.take(30) }} live=${chat?.liveText?.take(40)} tools=${chat?.liveTools?.size} approval=${chat?.approval != null} clarification=${chat?.clarification != null} queued=${chat?.queued?.size}]"
    }

    /** Denies a tool approval waiting in the demo agent's chat; the questions here never need its tools. True if one was waiting. */
    private fun denyPendingApproval(): Boolean {
        val vm = controller().vm ?: return false
        val pending = vm.chat.value.approval ?: return false
        val scope = vm.authenticatedScope() ?: return false
        val choices = pending.optJSONArray("choices")?.let { list -> (0 until list.length()).map { list.optString(it) } }.orEmpty()
        if ("deny" !in choices) return false
        main { vm.approval("deny", pending, scope) }
        return true
    }

    private fun askAndWait(question: String) {
        // An approval left waiting (an earlier run, or the agent choosing a tool) holds every send in that chat.
        if (denyPendingApproval()) waitFor("the earlier approval to clear", 90_000) { controller().vm?.chat?.value?.let { it.approval == null && it.streamId.isBlank() } == true }
        main { controller().draft = TextFieldValue(question); controller().ask() }
        val done = runCatching {
            waitFor("the written answer", 180_000) {
                // The overlay says honestly that something waits; the test captures that once, then denies the tool and lets the reply finish.
                if (controller().state.line == OverlayLine.Waiting && controller().vm?.chat?.value?.approval != null) {
                    if (!timings.has("approval_waiting_line")) { capture("waiting-approval"); timings.put("approval_waiting_line", true) }
                    denyPendingApproval(); Thread.sleep(1_000)
                }
                controller().state.ask?.let { !it.streaming && (it.answer.isNotBlank() || it.failed) } == true
            }
        }
        if (done.isFailure) { capture("fail-ask"); timings.put("fail_ask", overlayState()); throw AssertionError("No written answer: ${overlayState()}") }
        val ask = requireNotNull(controller().state.ask)
        assertFalse("The question was not sent: ${controller().state.line}", ask.failed)
        assertEquals(OverlaySurface.Answer, controller().state.surface)
    }

    /**
     * Over an app, once the assistant chat has opened: the chips that show sit whole on screen, none cut at either edge, in every
     * look (the fit is measured against the real screen, not the clipped bounds a cut chip would report).
     */
    private fun assertChipsFit(look: Look) {
        runCatching { waitFor("the chips", 20_000) { hasTag("assist-chip-0") } }
        Thread.sleep(800)
        val width = main { requireNotNull(session()?.window?.window?.decorView).width }
        val chips = onNodes { all ->
            all.filter { it.tag()?.startsWith("assist-chip-") == true && it.layoutInfo.isPlaced }.map { Triple(it.tag()!!, it.positionInRoot.x, it.positionInRoot.x + it.size.width) }
        }
        timings.put("chips_${look.name}", JSONArray(chips.map { (tag, left, right) -> "$tag ${left.toInt()}..${right.toInt()} of $width" }))
        assertTrue("No chips over Settings in ${look.name}: ${overlayState()}", chips.isNotEmpty())
        chips.forEach { (tag, left, right) -> assertTrue("$tag is cut at the edge in ${look.name}: $left..$right of $width", left >= 0f && right <= width) }
        assertFalse("Talking live is the orb's job, never a chip", shownTexts().any { it == "Talk to Beacon" })
    }

    /** [english] as the overlay shows it in [look]: the catalog's Arabic in the Arabic look, the text itself otherwise. */
    private fun shownIn(look: Look, english: String): String =
        if (look.arabic) app.readTranslations("ar").getString(normalized(english)) else english

    /** Waits until the overlay shows exactly [text]. */
    private fun waitForText(what: String, text: String) = waitFor(what, 8_000) { shownTexts().any { it == text } }

    /** The bounds of the nodes tagged [tags], each as left, right, top, bottom in screen pixels, read in one pass on the main thread. */
    private fun boundsOf(vararg tags: String): List<FloatArray> = onNodes { all ->
        tags.map { tag ->
            val n = all.first { it.tag() == tag && it.layoutInfo.isPlaced }
            floatArrayOf(n.positionInRoot.x, n.positionInRoot.x + n.size.width, n.positionInRoot.y, n.positionInRoot.y + n.size.height)
        }
    }

    /**
     * The side button talks at once: waits for the conversation to start by itself, checks it is the overlay's alone (the app's call
     * window held away, the app not in front, the text box still there, no band and no "Open call"), then ends it with the orb so the
     * written-answer flows that follow run on the bare pill.
     */
    private fun endAutoLive() {
        waitFor("the conversation to start by itself", 30_000) { controller().state.surface == OverlaySurface.Live || controller().state.line != null }
        if (controller().state.surface != OverlaySurface.Live) return
        assertTrue("The overlay holds the app's call window away while it shows", app.calls.uiVisible)
        assertFalse("The conversation must not bring the app to the front", beaconInFront())
        assertTextBox()
        assertFalse("No band of its own", hasTag("assist-live-band"))
        assertFalse("No Open call panel", hasTag("assist-live-open"))
        main { controller().endCall() }
        waitFor("the conversation to end", 45_000) { controller().state.surface != OverlaySurface.Live && !app.calls.state.value.active }
    }
    /**
     * Section 6 of the full run, and the whole of [theSideButtonTalksOnTheLockScreenAndTheUnlockCarriesOn]: the overlay over the lock screen
     * in every look, then a private ask and the unlock. Leaves the phone unlocked (the caller restores the lock setting).
     */
    private fun overTheLockScreen() {
    // 6. Over the lock screen in every look: the side button talks at once (owner decision, 4 Nov, "talk now, unlock for private").
    // The conversation starts by itself, untrusted: no unlock line until something private is asked for, and nothing of it is drawn
    // over the lock screen (no words, no chip, no mic, no send); the lock-screen look of the overlay is otherwise the same.
    shell("locksettings set-disabled false")
    shell("input keyevent KEYCODE_SLEEP"); Thread.sleep(1_500); shell("input keyevent KEYCODE_WAKEUP")
    val keyguard = requireNotNull(app.getSystemService(KeyguardManager::class.java))
    waitFor("the lock screen", 10_000) { keyguard.isKeyguardLocked }
    val power = requireNotNull(app.getSystemService(android.os.PowerManager::class.java))
    for (look in looks) {
        wear(look)
        // The lock screen sleeps ten seconds after it wakes, and the system hides the overlay with the screen, unless a conversation runs. The open overlay
        // holds the screen for half a minute after the last interaction, so each look wakes the phone afresh.
        shell("input keyevent KEYCODE_SLEEP"); Thread.sleep(1_000)
        shell("input keyevent KEYCODE_WAKEUP"); Thread.sleep(500)
        summon()
        assertTrue("The overlay knows it is over the lock screen", controller().locked)
        assertTrue(keyguard.isKeyguardLocked)
        val summoned = SystemClock.uptimeMillis()
        waitForDetail("the conversation to start at once over the lock screen in ${look.name}", 60_000, { "${overlayState()} log=${logTail()}" }) {
            check(controller().state.line != OverlayLine.VoiceKey) { "no voice key in this setup" }
            (app.calls.state.value.active && controller().state.surface == OverlaySurface.Live) || controller().state.line == OverlayLine.CallFailed
        }
        assertTrue("The locked start failed in ${look.name}: ${overlayState()} log=${logTail()}", app.calls.state.value.active && controller().state.surface == OverlaySurface.Live)
        timings.put("locked_start_ms_${look.name}", SystemClock.uptimeMillis() - summoned)
        assertNull("No unlock line before anything private is asked for in ${look.name}: ${overlayState()}", controller().state.line)
        assertTrue("The phone is still locked while it talks", keyguard.isKeyguardLocked)
        assertFalse("No chip over the lock screen", hasTag("assist-chip-0"))
        assertFalse("No mic over the lock screen", hasTag("assist-mic"))
        assertFalse("No send over the lock screen", hasTag("assist-send"))
        assertFalse("The conversation's words are not drawn over the lock screen", hasTag("assist-captions"))
        assertNull(controller().state.ask)
        assertTrue("The screen stays on over the lock screen while it talks", power.isInteractive && controller().state.phase == OverlayPhase.Open)
        capture("lock-talk-${look.name}")
        if (look.name == "dark") frames("locked")
        dismissWithBack()
        waitFor("the locked conversation to end with the overlay", 45_000) { !app.calls.state.value.active }
    }
    // Something private asked for over the lock screen: the model tries its tool, which is refused, and the overlay says to unlock.
    // Unlock asks Android (no PIN here, so it succeeds at once) and the same conversation carries on, trusted.
    wear(looks[0])
    shell("input keyevent KEYCODE_SLEEP"); Thread.sleep(1_000)
    shell("input keyevent KEYCODE_WAKEUP"); Thread.sleep(500)
    summon()
    // The call has its id once Hermes' admission lands, a moment after it turns active: the id is what says it is the same call later.
    waitForDetail("the locked conversation", 45_000, { overlayState() }) { app.calls.state.value.active && controller().state.surface == OverlaySurface.Live && app.calls.state.value.callId.isNotBlank() }
    val lockedCall = app.calls.state.value.callId
    var asked = 0
    val fromTheModel = runCatching {
        waitFor("the unlock line after a private ask", 45_000) {
            if (controller().state.line == OverlayLine.Unlock) true
            else {
                // A typed turn into the conversation: the model's own words decide whether it tries a tool, so ask again now and then.
                if (asked == 0 || SystemClock.uptimeMillis() % 15_000 < 600) {
                    asked++
                    main { controller().draft = TextFieldValue("Please check what you remember about me with your memory tool, and tell me one thing."); controller().ask() }
                    Thread.sleep(700)
                }
                false
            }
        }
    }.isSuccess
    if (!fromTheModel) {
        // The model answered without trying its tool this time. The refusal is what puts the line up (the count the overlay watches is
        // process-wide), so one stands in for it; the model's half is pinned by LockedStartCallTest.
        CallTrust { true }.refused()
        waitForDetail("the unlock line after a refusal", 10_000, { overlayState() }) { controller().state.line == OverlayLine.Unlock }
    }
    timings.put("private_asks_before_unlock_line", asked)
    timings.put("unlock_line_from_the_model", fromTheModel)
    waitFor("its Unlock action", 8_000) { hasTag("assist-line-action") }
    waitForText("the unlock line", shownIn(looks[0], "Unlock your phone first."))
    assertTrue("The conversation is still up under the line", app.calls.state.value.active && controller().state.surface == OverlaySurface.Live)
    capture("lock-private-asks-unlock")
    assertTrue("Unlock asks Android for the unlock", clickTag("assist-line-action"))
    waitFor("the phone to unlock", 20_000) { !keyguard.isKeyguardLocked }
    waitForDetail("the overlay back with its conversation after the unlock", 30_000, { "${overlayState()} locked=${controller().locked} keyguard=${keyguard.isKeyguardLocked} interactive=${power.isInteractive} log=${logTail()}" }) {
        controller().state.surface == OverlaySurface.Live && controller().state.line == null && !controller().locked
    }
    assertEquals("The same conversation carries on after the unlock", lockedCall, app.calls.state.value.callId)
    waitForDetail("the conversation to listen again, trusted", 60_000, { "${overlayState()} log=${logTail()}" }) { app.calls.state.value.active && app.calls.state.value.state == "listening" }
    assertEquals(lockedCall, app.calls.state.value.callId)
    capture("unlock-carries-on")
    dismissWithBack()
    waitFor("the conversation to end with the overlay", 45_000) { !app.calls.state.value.active }
    }

    /** Non-intrusive, always runs: Android can find the assistant service, its session and the pass-through recognizer. */
    @Test fun androidSeesBeaconAsAnAssistantWithARecognizer() {
        val pm = app.packageManager
        val services = pm.queryIntentServices(Intent(VoiceInteractionService.SERVICE_INTERFACE).setPackage(pkg), PackageManager.GET_META_DATA)
        val vis = services.single().serviceInfo
        assertEquals(BeaconVoiceInteractionService::class.java.name, vis.name)
        assertEquals(android.Manifest.permission.BIND_VOICE_INTERACTION, vis.permission)
        assertNotNull(vis.metaData?.getInt("android.voice_interaction"))
        val recognizer = pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE).setPackage(pkg), 0).single().serviceInfo
        assertEquals(BeaconRecognitionService::class.java.name, recognizer.name)
        assertTrue(recognizer.exported)
        // The fallback for phones without a voice interaction service is still the assist activity.
        assertEquals(AssistEntryActivity::class.java.name, pm.queryIntentActivities(Intent(Intent.ACTION_ASSIST).setPackage(pkg), PackageManager.MATCH_DEFAULT_ONLY).single().activityInfo.name)
    }

    /**
     * Lane LS on its own: over the lock screen the side button starts the conversation at once (untrusted: nothing of it drawn), a private
     * ask shows the unlock line, and the unlock carries the same conversation on. The same opt-in and the same demo Hermes as the full run;
     * everything it changes on the phone is put back.
     */
    @Test(timeout = 900_000) fun theSideButtonTalksOnTheLockScreenAndTheUnlockCarriesOn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Opt-in: --arg assistOverlay=1 with --isolated", args.getString("assistOverlay") == "1")
        val auth = File(app.filesDir, "live-auth.json")
        assumeTrue("Needs the isolated demo sign-in (device-test.py --isolated)", auth.isFile)
        val credentials = JSONObject(auth.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        val origin = credentials.getString("origin")
        require(android.net.Uri.parse(origin).let { it.scheme == "https" && it.port == 8446 }) { "The overlay test only runs against the demo Hermes" }
        runBlocking {
            loginLiveTest(app, origin, credentials)
            app.preferences.edit { it[stringPreferencesKey("origin")] = origin; it[booleanPreferencesKey("setup_complete")] = true; it[booleanPreferencesKey("setup_active")] = false }
        }
        val holders = shell("cmd role get-role-holders android.app.role.ASSISTANT").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val recognizer = shell("settings get secure voice_recognition_service")
        val lockDisabled = shell("locksettings get-disabled")
        val night = shell("cmd uimode night")
        val fontScale = shell("settings get system font_scale")
        appLocales = Regex("""\[(.*)]""").find(shell("cmd locale get-app-locales $pkg"))?.groupValues?.get(1).orEmpty().trim()
        try {
            shell("cmd role add-role-holder android.app.role.ASSISTANT $pkg")
            waitFor("Beacon to become the assistant", 20_000) { shell("settings get secure voice_interaction_service") == assistant }
            wear(looks[0])
            // The first show on a cold process restores the sign-in and opens the assistant chat, which takes a while on this emulator
            // (the full run waits as long): warm the overlay up unlocked first, as that run's section 1 does, then go to the lock screen.
            shell("input keyevent KEYCODE_HOME")
            Thread.sleep(1_500)
            summon()
            endAutoLive()
            waitForDetail("the assistant chat to open in the overlay", 150_000, { overlayState() }) {
                val vm = controller().vm
                vm != null && vm.ui.value.authenticated && vm.chat.value.sessionId.isNotBlank() && vm.isBeaconConversation()
            }
            dismissWithBack()
            overTheLockScreen()
            shell("wm dismiss-keyguard")
        } finally {
            runCatching { app.calls.hangup() }
            runCatching { session()?.let { s -> main { s.hide() } } }
            shell("settings put system font_scale $fontScale")
            restoreAppLocale()
            shell(if (night.contains("yes")) "cmd uimode night yes" else if (night.contains("no")) "cmd uimode night no" else "cmd uimode night auto")
            if (lockDisabled == "true") { shell("wm dismiss-keyguard"); shell("locksettings set-disabled true") }
            if (holders.isEmpty()) shell("cmd role clear-role-holders android.app.role.ASSISTANT")
            else shell("cmd role add-role-holder android.app.role.ASSISTANT ${holders.first()}")
            if (recognizer.isNotBlank() && recognizer != "null" && shell("settings get secure voice_recognition_service") != recognizer) shell("settings put secure voice_recognition_service $recognizer")
            File(shots, "timings.json").writeText(timings.toString(2))
        }
        assertEquals(holders, shell("cmd role get-role-holders android.app.role.ASSISTANT").lines().map { it.trim() }.filter { it.isNotEmpty() })
    }

    @Suppress("UNCHECKED_CAST")
    private fun callFlow() = app.calls.javaClass.getDeclaredField("_state").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>

    /** The chat of [signedInToHermes]' account: the overlay shows what a talk asks only signed in and in the talk's own chat. */
    private fun inItsChat() = requireNotNull(app.calls.ownerScope).session("chat-a")

    /**
     * Runs [test] with Beacon as the phone's assistant and its overlay open on [call], which is made up (idle: no call yet), over the home screen or,
     * [locked], over the lock screen. The phone has to be signed out, so no real call is placed. Puts the phone back.
     */
    private fun inTheOverlay(call: CallState, locked: Boolean = false, test: (MutableStateFlow<CallState>) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val origin = runBlocking { app.preferences.data.first() }[stringPreferencesKey("origin")] ?: dev.hermes.android.BuildConfig.DEFAULT_ORIGIN
        check(origin.isBlank() || app.auth.read(origin).owner.isBlank()) { "Signed in: the side button would place a real call" }
        val calls = callFlow()
        val holders = shell("cmd role get-role-holders android.app.role.ASSISTANT").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val recognizer = shell("settings get secure voice_recognition_service")
        val lockDisabled = shell("locksettings get-disabled")
        try {
            // The start of a run stops the app, and Android does not bind the service of an assistant that was chosen before that again.
            if ("mBound=true mService=null" in shell("dumpsys voiceinteraction")) {
                shell("cmd role remove-role-holder android.app.role.ASSISTANT $pkg 1")
                waitFor("Beacon to give the role away", 20_000) { shell("settings get secure voice_interaction_service") != assistant }
            }
            shell("cmd role add-role-holder android.app.role.ASSISTANT $pkg")
            waitFor("Beacon to become the assistant", 20_000) { shell("settings get secure voice_interaction_service") == assistant }
            shell("input keyevent KEYCODE_HOME")
            Thread.sleep(1_500)
            if (locked) {
                shell("locksettings set-disabled false")
                wakeToTheLockScreen()
            }
            calls.value = call
            // The session outlives a case and would give this one the unsent words of the last, and its question still on the way.
            session()?.let { s -> main { AssistOverlayController::class.java.getDeclaredField("aside").apply { isAccessible = true }.set(s.controller, ""); s.controller.closeCard() } }
            summon()
            if (locked) assertTrue("The overlay is over the lock screen", controller().locked)
            test(calls)
        } finally {
            calls.value = CallState()
            runCatching { session()?.let { s -> main { s.hide() } } }
            if (locked) { shell("wm dismiss-keyguard"); if (lockDisabled == "true") shell("locksettings set-disabled true") }
            main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<BeaconActivity>().forEach { it.finish() } }
            if (holders.isEmpty()) shell("cmd role clear-role-holders android.app.role.ASSISTANT")
            else shell("cmd role add-role-holder android.app.role.ASSISTANT ${holders.first()}")
            if (recognizer.isNotBlank() && recognizer != "null" && shell("settings get secure voice_recognition_service") != recognizer) shell("settings put secure voice_recognition_service $recognizer")
        }
    }

    private fun waitForTheFieldsFocus() = waitForDetail("the field's focus", 5_000, { overlayState() }) { onNodes { all -> all.any { it.tag() == "assist-field" && it.config.getOrNull(SemanticsProperties.Focused) == true } } }

    private fun wakeToTheLockScreen(off: String = "KEYCODE_SLEEP") {
        shell("input keyevent $off"); Thread.sleep(1_500); shell("input keyevent KEYCODE_WAKEUP")
        waitFor("the lock screen", 10_000) { phoneLocked() }
        Thread.sleep(500)
    }

    /** The signed-out overlay asks for a conversation by itself and ends that with the line about the sign-in; from here nothing else moves its state. */
    private fun waitForTheSignInLine() = waitForDetail("the line about the sign-in", 30_000, { overlayState() }) { controller().state.line != null }

    private val pictures get() = File(app.getExternalFilesDir(null), "calls-c3").apply { mkdirs() }

    /**
     * The open overlay of a phone without a voice key, its own model signed in to a synthetic Hermes that has one; nothing leaves the phone. Hermes answers a
     * call's start with the status [refusal], with nothing while [silent], or with the call and its [token]; [service] is Android's answer when Beacon then asks
     * for its call service. [test] gets the model and one id for each start Hermes was asked for.
     */
    @Suppress("UNCHECKED_CAST")
    private fun signedInToHermes(locked: Boolean = false, refusal: Int = 0, silent: AtomicBoolean = AtomicBoolean(), token: String = "fixture-token",
        service: ((Intent) -> ComponentName?)? = null, canonical: Boolean = false, test: (BeaconViewModel, Set<String>) -> Unit) {
        assumeTrue("Run with --grant-mic", app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val keys = VoiceKeyStore(app)
        val provider = keys.settings("default").provider
        assumeFalse("Needs a phone without a voice key", keys.hasKey(provider))
        val flags = app.getSharedPreferences(VoiceKeyStore.PREFS, Context.MODE_PRIVATE)
        val priorFlags = flags.getString("hermes-keys", null)
        val fixture = NativeExperienceFixture().also { it.canonicalAuthority = canonical; synthetic = it }
        val starts = ConcurrentHashMap.newKeySet<String>()
        val over = AtomicBoolean()
        val hermes = BeaconClient(fixture.client.auth, null, fixture, configureHttp = { http ->
            http.addInterceptor { chain ->
                val request = chain.request()
                fun answer(code: Int, value: JSONObject) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Synthetic")
                    .body(value.toString().toResponseBody("application/json".toMediaType())).build()
                val path = request.url.encodedPath.removePrefix("/api/plugins/beacon/mobile")
                when {
                    path == "/voice-settings" -> answer(200, json("providers" to JSONArray().put(json("id" to provider, "key_source" to "hermes"))))
                    path in setOf("/calls", "/hedged-calls") && request.method == "POST" -> {
                        starts += JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("client_request_id")
                        // Held here, inside the app's own HTTP client: the phones' proxy would answer for a silent address.
                        while (silent.get()) { if (over.get() || chain.call().isCanceled()) throw IOException("Canceled"); Thread.sleep(10) }
                        if (refusal > 0) answer(refusal, json("detail" to "Not now"))
                        else answer(200, json("call_id" to "turned-away", "conversation_id" to "chat-a", "profile" to fixture.scope.profile, "provider" to provider,
                            "transport" to "${provider}_live_direct", "voice_token" to token))
                    }
                    path.startsWith("/calls/") && request.method == "DELETE" -> { released.incrementAndGet(); answer(200, JSONObject()) }
                    else -> chain.proceed(request)
                }
            }
            fixture.configureHttp(http)
        })
        val base = ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
        val phone = base.get(app) as Context
        try {
            inTheOverlay(CallState(), locked) {
                waitForTheSignInLine()
                val vm = requireNotNull(controller().vm)
                fun part(name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
                val saved = part("saved").get(vm) as SavedStateHandle
                val registered = part("registeredAssistantChats").get(vm) as MutableSet<String>
                val before = listOf("client", "cachedOwnerScope", "sourceScope").associateWith { part(it).get(vm) }
                val ui = vm.appFlow.value
                val chat = vm.chatFlow.value
                val owner = app.calls.ownerScope
                val beaconChat = "beacon:${fixture.scope.key}"
                try {
                    if (service != null) base.set(app, object : ContextWrapper(phone) { override fun startForegroundService(intent: Intent): ComponentName? = service(intent) })
                    main {
                        saved[beaconChat] = "chat-a"
                        registered.add(fixture.scope.session("chat-a").key)
                        part("client").set(vm, hermes)
                        part("cachedOwnerScope").set(vm, fixture.scope)
                        part("sourceScope").set(vm, fixture.scope.session("chat-a"))
                        app.calls.ownerScope = fixture.scope
                        val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id") }
                        vm.chatFlow.value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot, projectionReady = true,
                            messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                        vm.appFlow.value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile, authenticated = true,
                            connected = true, loading = false, restoringSession = false, tab = "Beacon", bootstrap = json("optional_features" to json("plugin" to "available")))
                        controller().clearLine()
                    }
                    test(vm, starts)
                } finally {
                    over.set(true)
                    main { controller().endCall() }
                    runBlocking { withTimeoutOrNull(20_000) { app.calls.endedStart() } }
                    main {
                        saved.remove<String>(beaconChat)
                        registered.remove(fixture.scope.session("chat-a").key)
                        before.forEach { (name, value) -> part(name).set(vm, value) }
                        app.calls.ownerScope = owner
                        vm.chatFlow.value = chat
                        vm.appFlow.value = ui
                    }
                }
            }
        } finally {
            base.set(app, phone)
            hermes.closeNative()
            fixture.client.closeNative()
            flags.edit().putString("hermes-keys", priorFlags).commit()
        }
    }

    /**
     * Row 497: what the owner sees of a start that fails before the call is up. [why] stands in one line after [tries] starts and is said nowhere else, and the
     * text box says what a tap does.
     */
    private fun assertSaysWhy(name: String, why: String, locked: Boolean, tries: Int = 2, seconds: Long = 20, refusal: Int = 0, silent: Boolean = false,
        token: String = "fixture-token", service: ((Intent) -> ComponentName?)? = null, then: (Set<String>) -> Unit = {}) =
        signedInToHermes(locked, refusal, AtomicBoolean(silent), token, service) { _, starts ->
            assertTrue("The orb takes the tap", clickTag("assist-live"))
            waitForDetail("Hermes to be asked for the call", 20_000, { overlayState() }) { starts.isNotEmpty() }
            waitForDetail("the line about why", seconds * 1_000, { "starts=${starts.size} box=${boxWords()} ${overlayState()}" }) { controller().state.line == OverlayLine.CallFailed }
            capture("497-start-$name${if (locked) "-locked" else ""}", dir = pictures)
            assertEquals("The reason, once; on screen: ${shownTexts()}", 1, shownTexts().count { it == why })
            assertEquals("Starts Hermes was asked for", tries, starts.size)
            assertEquals("The text box", if (locked) "Talk to Beacon" else "Ask Beacon", boxWords())
            assertTrue("The call keeps its line: ${overlayState()}", app.calls.state.value.error.isNotBlank())
            assertFalse("No chat says it a second time", app.calls.lineIsNew(app.calls.state.value.error))
            Thread.sleep(3_000)
            assertEquals("Nothing more is tried by itself", tries, starts.size)
            then(starts)
        }

    private val failed = "Couldn't start the call"

    @Test(timeout = 180_000) fun aCallHermesRefusesSaysWhyAfterOneMoreTry() = assertSaysWhy("refused", failed, locked = false, refusal = 409)

    @Test(timeout = 180_000) fun lockedACallHermesRefusesSaysWhyAfterOneMoreTry() = assertSaysWhy("refused", failed, locked = true, refusal = 409) { starts ->
        assertTrue("The text box takes a tap", clickTag("assist-field"))
        waitForDetail("the tap to ask for the call again", 20_000, { overlayState() }) { starts.size > 2 }
    }

    /** Hermes says nothing: the start waits its whole 28.5 s for an answer, and another one would only double that. */
    @Test(timeout = 180_000) fun aHermesThatNeverAnswersIsNamedWithoutAnotherTry() = assertSaysWhy("silent", "Hermes didn't answer", locked = false, tries = 1, seconds = 35, silent = true)

    @Test(timeout = 180_000) fun lockedAHermesThatNeverAnswersIsNamedWithoutAnotherTry() = assertSaysWhy("silent", "Hermes didn't answer", locked = true, tries = 1, seconds = 35, silent = true)

    private val noService: (Intent) -> ComponentName = { throw IllegalStateException("Not allowed to start service") }

    @Test(timeout = 180_000) fun anAndroidThatStartsNoCallSaysSoAfterOneMoreTry() = assertSaysWhy("no-service", failed, locked = false, service = noService)

    @Test(timeout = 180_000) fun lockedAnAndroidThatStartsNoCallSaysSoAfterOneMoreTry() = assertSaysWhy("no-service", failed, locked = true, service = noService)

    /** Android can also answer nothing, without an error. */
    @Test(timeout = 180_000) fun anAndroidThatAnswersNothingSaysSoAfterOneMoreTry() = assertSaysWhy("no-answer", failed, locked = false, service = { null })

    /** Android takes the call and turns it away a moment later, when Beacon's start has already returned. */
    private val turnsAway: (Intent) -> ComponentName = { intent ->
        android.os.Handler(android.os.Looper.getMainLooper()).post { app.calls.rejectPendingStart(callText(app, CALL_ANDROID_REFUSED), failed = true) }
        requireNotNull(intent.component)
    }

    @Test(timeout = 180_000) fun aCallAndroidTurnsAwaySaysSoAfterOneMoreTry() = assertSaysWhy("turned-away", failed, locked = false, service = turnsAway)

    @Test(timeout = 180_000) fun lockedACallAndroidTurnsAwaySaysSoAfterOneMoreTry() = assertSaysWhy("turned-away", failed, locked = true, service = turnsAway)

    /** Hermes gives the call and no voice for it: no known refusal, so it says "Try again" after one more try, like every unknown failure. */
    @Test(timeout = 180_000) fun aVoiceThatHermesCannotGiveIsSaidAfterOneMoreTry() =
        assertSaysWhy("no-voice", providerRejectionMessage(VoiceKeyStore(app).settings("default").provider, ""), locked = false, token = "")

    /** A tap, End while Hermes still owes the start its answer, and the next tap. */
    private fun tapEndAndTapAgain(starts: Set<String>) {
        assertTrue("The orb takes the tap", clickTag("assist-live"))
        waitForDetail("Hermes to be asked for the call", 20_000, { overlayState() }) { starts.size == 1 && app.calls.state.value.active }
        assertTrue("The orb ends it", clickTag("assist-live"))
        waitForDetail("the end", 5_000, { overlayState() }) { !app.calls.state.value.active && controller().state.surface != OverlaySurface.Live }
        assertTrue("The orb takes the next tap", clickTag("assist-live"))
    }

    /** Row 497: Hermes stays silent after End. The next tap waits no longer than one answer may take and says why; a tap once Hermes answers again calls. */
    @Test(timeout = 180_000) fun aTapRightAfterEndSaysSoWhenHermesStaysSilent() {
        val silent = AtomicBoolean(true)
        signedInToHermes(silent = silent, service = { requireNotNull(it.component) }) { _, starts ->
            tapEndAndTapAgain(starts)
            waitForDetail("the line about why", 17_000, { "starts=${starts.size} ${overlayState()}" }) { controller().state.line == OverlayLine.CallFailed }
            assertEquals("The reason, once; on screen: ${shownTexts()}", 1, shownTexts().count { it == "Hermes didn't answer" })
            assertEquals("Only the ended start is with Hermes", 1, starts.size)
            silent.set(false)
            waitFor("Hermes to get the ended call back", 10_000) { released.get() == 1 }
            assertTrue("The orb takes the third tap", clickTag("assist-live"))
            waitForDetail("the call of the third tap", 15_000, { "starts=${starts.size} ${overlayState()}" }) { starts.size == 2 && app.calls.state.value.active }
        }
    }

    /** Row 497: End, then a tap while Hermes still owes the ended start its answer. The tap waits for that, as the app's Call button does, and then calls. */
    @Test(timeout = 180_000) fun aTapRightAfterEndWaitsForHermesAndThenCalls() {
        val silent = AtomicBoolean(true)
        // Android takes the call and starts nothing, so no voice provider is asked.
        signedInToHermes(silent = silent, service = { requireNotNull(it.component) }) { _, starts ->
            tapEndAndTapAgain(starts)
            Thread.sleep(8_000)
            assertEquals("Only the ended start is with Hermes", 1, starts.size)
            assertNull("No failure is shown while Hermes thinks; on screen: ${shownTexts()}", controller().state.line)
            silent.set(false)
            waitForDetail("the call of the second tap", 15_000, { "starts=${starts.size} ${overlayState()}" }) { starts.size == 2 && app.calls.state.value.active }
            waitFor("Hermes to get the ended call back", 5_000) { released.get() == 1 }
            Thread.sleep(1_000)
            assertNull("No failure is shown for it; on screen: ${shownTexts()}", controller().state.line)
            assertEquals(OverlaySurface.Live, controller().state.surface)
        }
    }

    /** Row 497: the overlay is closed while its automatic second try waits for Hermes. What Hermes still gives is given back: no service, no microphone. */
    @Test(timeout = 180_000) fun closingDuringTheSecondTryLeavesNothingRunning() {
        val silent = AtomicBoolean()
        val services = AtomicInteger()
        val audio = requireNotNull(app.getSystemService(AudioManager::class.java))
        val recording = audio.activeRecordingConfigurations.size
        // Android does not start the first try; from then on Hermes is silent.
        signedInToHermes(silent = silent, service = { services.incrementAndGet(); silent.set(true); throw IllegalStateException("Not allowed to start service") }) { _, starts ->
            assertTrue("The orb takes the tap", clickTag("assist-live"))
            waitForDetail("the second try", 20_000, { "starts=${starts.size} ${overlayState()}" }) { starts.size == 2 && app.calls.state.value.active }
            dismissWithBack()
            assertFalse("The call ends with the overlay", app.calls.state.value.active)
            silent.set(false)
            waitForDetail("Hermes to get both calls back", 15_000, { "released=${released.get()} ${overlayState()}" }) { released.get() == 2 }
            Thread.sleep(2_000)
            assertEquals("Android was asked for the call service", 1, services.get())
            assertFalse("No call is up", app.calls.state.value.active)
            assertNull("No call service runs", app.calls.service)
            assertEquals("Nothing records", recording, audio.activeRecordingConfigurations.size)
            assertEquals("Nothing more is tried", 2, starts.size)
        }
    }

    /** Row 497: over the lock screen the text box was blank from the show on, and again once a start had ended. */
    @Test(timeout = 180_000) fun onTheLockScreenTheTextBoxIsNeverBlank() = inTheOverlay(CallState(), locked = true) {
        waitForTheSignInLine()
        dismissWithBack()
        wakeToTheLockScreen()
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        val over = AtomicBoolean()
        val watch = kotlin.concurrent.thread { while (!over.get()) { runCatching { boxWords() }.getOrNull()?.let { said += it }; Thread.sleep(20) } }
        try { summon(); waitForTheSignInLine(); Thread.sleep(500) } finally { over.set(true); watch.join(5_000) }
        capture("497-locked-box", dir = pictures)
        assertTrue("The text box was read while it showed", said.isNotEmpty())
        assertEquals("Moments with a blank text box, of ${said.size}", 0, said.count { it.isBlank() })
        assertEquals("Talk to Beacon", said.last())
    }

    /** A run that died can leave it on, and then the lock screen shows other words. */
    @Before fun personalInfoStartsOff() = LockScreenAccess.set(app, false)

    /** Runs [test] with the owner's "Personal info when locked" on, and puts their choice back. */
    private fun withPersonalInfoWhenLocked(test: () -> Unit) {
        val choice = LockScreenAccess.allowed(app)
        LockScreenAccess.set(app, true)
        // Written before the case ends: the process of a run's last case goes right after it, and the setting stayed on.
        try { test() } finally { LockScreenAccess.set(app, choice); app.getSharedPreferences("beacon_lock_screen", Context.MODE_PRIVATE).edit().commit() }
    }

    private val typed = "What is on my list today?"
    private fun type() = main { controller().draft = TextFieldValue(typed) }

    /** Nothing private is in the locked text box, and what asks for more than it shows gets nothing. */
    private fun assertTheLockHoldsBack() {
        type()
        waitForDetail("the locked text box", 5_000, { "${shownTexts()} ${overlayState()}" }) { boxWords() == "Talk to Beacon" }
        assertFalse("His words are not on screen: ${shownTexts()}", shownTexts().any { typed in it })
        listOf("assist-send", "assist-mic").forEach { assertFalse("$it is not there", hasTag(it)) }
        main { controller().ask(); controller().dictate() }
        Thread.sleep(500)
        assertNull("Nothing is sent", controller().state.ask)
        assertFalse("Nothing listens", controller().state.dictating)
    }

    /** Row 497: "Personal info when locked" on, the text box over the lock screen is the whole one, but Send did nothing. Switched off, all of it goes. */
    @Test(timeout = 180_000) fun lockedWithPersonalInfoOnAQuestionGoesOutAndWithItOffItDoesNot() = withPersonalInfoWhenLocked {
        signedInToHermes(locked = true) { vm, _ ->
            // Another turn holds Beacon's chat, so the question waits here and is not handed on.
            main { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "another-turn") }
            type()
            waitForDetail("Send", 5_000, { "${shownTexts()} ${overlayState()}" }) { hasTag("assist-send") }
            assertTrue("Send takes the tap", clickTag("assist-send"))
            waitForDetail("the question to be on its way", 5_000, { overlayState() }) { controller().state.ask?.question == typed }
            waitForDetail("the question in its card", 5_000, { "${shownTexts()}" }) { shownTexts().any { it == typed } && !hasTag("assist-send") }
            main { controller().closeCard() }
            LockScreenAccess.set(app, false)
            assertTheLockHoldsBack()
        }
    }

    @Test(timeout = 180_000) fun lockedWithPersonalInfoOnTheMicrophoneListens() = withPersonalInfoWhenLocked {
        assumeTrue("Run with --grant-mic", app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        inTheOverlay(CallState(), locked = true) {
            waitForTheSignInLine()
            main { controller().clearLine() }
            waitForDetail("the microphone", 5_000, { overlayState() }) { hasTag("assist-mic") }
            assertTrue("The microphone takes the tap", clickTag("assist-mic"))
            // A phone without a speech recognizer says so.
            waitForDetail("it to listen", 5_000, { overlayState() }) { controller().state.dictating || controller().state.line == OverlayLine.NoRecognizer }
        }
    }

    /** The overlay's session outlives a show: a setting switched off in between counts for the next one. */
    @Test(timeout = 180_000) fun personalInfoSwitchedOffBetweenTwoShowsIsHeldBackInTheNext() = withPersonalInfoWhenLocked {
        inTheOverlay(CallState(), locked = true) {
            waitForTheSignInLine()
            assertEquals("Ask Beacon", boxWords())
            assertTrue("The whole text box", hasTag("assist-mic"))
            dismissWithBack()
            LockScreenAccess.set(app, false)
            wakeToTheLockScreen()
            summon()
            waitForTheSignInLine()
            assertTheLockHoldsBack()
        }
    }

    /** Row 497: on a locked phone what is said follows "Personal info when locked", and a call asked for there waits for the tap, also once it is unlocked. */
    private fun assertALockedPhonesCallWaits(personal: Boolean) = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, personal)
        signedInToHermes(locked = true) { _, _ ->
            val calls = callFlow()
            talks(calls)
            calls.value = calls.value.copy(conversationScope = inItsChat(),
                transcripts = listOf(CallTranscript("said-1", "user", "Call Mona please", true)),
                toolApprovals = listOf(CallToolApproval("call-1", "p".repeat(32), "phone_call", """{"number":"+12025550101"}""", allowCall = false,
                    phone = PhoneApprovalText("Call Mona Test", "+12025550101", "", "", countdown = 3, askedAt = SystemClock.elapsedRealtime()))))
            val answer = if (personal) "assist-approval-allow" else "assist-approval-locked"
            waitForDetail("the request on the lock screen", 5_000, { "${shownTexts()}" }) { hasTag(answer) }
            assertEquals("What is said is on the lock screen: ${shownTexts()}", personal, shownTexts().any { "Call Mona please" in it })
            assertFalse("It counts down on the lock screen", hasTag("phone-countdown-title"))
            capture(if (personal) "497-locked-call-card" else "497-locked-call-row", settle = 0, dir = pictures)
            shell("wm dismiss-keyguard")
            waitForDetail("the unlock", 10_000, { overlayState() }) { !controller().locked }
            repeat(80) { assertFalse("It counts down after the unlock", hasTag("phone-countdown-title")); Thread.sleep(50) }
            assertTrue("Allow waits for the tap: ${shownTexts()}", hasTag("assist-approval-allow"))
            assertEquals("The request keeps that", 0, calls.value.toolApprovals.single().phone?.countdown)
        }
    }

    @Test(timeout = 180_000) fun aCallAskedForOnALockedPhoneWithPersonalInfoOnWaitsForTheTap() = assertALockedPhonesCallWaits(personal = true)
    @Test(timeout = 180_000) fun aCallAskedForOnALockedPhoneWithPersonalInfoOffWaitsForTheTap() = assertALockedPhonesCallWaits(personal = false)

    private fun keyguard() = requireNotNull(app.getSystemService(KeyguardManager::class.java))
    private fun phoneLocked() = keyguard().isKeyguardLocked
    private fun screenInFront() = shell("dumpsys activity activities").lines().filter { "ResumedActivity" in it }.joinToString(" ") { it.trim() }

    /** Row 497, "Personal info when locked" on: Allow on the lock screen really dials, and the phone's own call screen is over the lock. The emulator's modem takes this call; no network does. */
    @Test(timeout = 180_000) fun aCallAllowedOnTheLockScreenIsDialledOverIt() = withPersonalInfoWhenLocked {
        assumeTrue("Never on a real phone", Build.HARDWARE == "ranchu")
        shell("pm grant $pkg ${Manifest.permission.CALL_PHONE}")
        inTheOverlay(CallState(), locked = true) {
            waitForTheSignInLine()
            try {
                assertTrue("Android takes the call", IntentActionsBackend(app).dial("2025550100", direct = true))
                waitForDetail("the phone's call screen", 20_000, { "locked=${phoneLocked()} ${screenInFront()}" }) { screenInFront().contains("incall", ignoreCase = true) }
                capture("497-locked-call", dir = pictures)
                assertTrue("The phone is still locked", phoneLocked())
            } finally { shell("input keyevent KEYCODE_ENDCALL"); Thread.sleep(1_000); shell("input keyevent KEYCODE_WAKEUP") }
        }
    }

    private fun pageStarts() = shell("logcat -b events -d -s wm_create_activity wm_new_intent").lineSequence().mapNotNull {
        when {
            "android.intent.action.DIAL," in it -> "dial"
            "android.intent.action.SENDTO," in it -> "draft"
            else -> null
        }
    }.toList()

    private fun waitForPagePin() = waitFor("Android's secure PIN prompt", 15_000) {
        keyguard().isDeviceLocked && (automation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("com.android.systemui:id/key0")?.any { it.isVisibleToUser } == true ||
            "isBouncerShowing(): true" in shell("dumpsys activity service com.android.systemui/.SystemUIService StatusBarKeyguardViewManager"))
    }

    private fun enterPagePin() { shell("input keyevent KEYCODE_1 KEYCODE_2 KEYCODE_3 KEYCODE_4 KEYCODE_ENTER") }

    @Test(timeout = 180_000) fun aNumberForTheDialerAsksForTheUnlock() = withPersonalInfoWhenLocked {
        inTheOverlay(CallState(), locked = true) {
            waitForTheSignInLine()
            withPin {
                wakeToTheLockScreen()
                val actions = IntentActionsBackend(app)
                val before = pageStarts()
                assertTrue("Android takes the dialer request", actions.dial("+12025550100", direct = false))
                waitForPagePin()
                assertEquals("The dialer was not started, even behind the PIN", before, pageStarts())
                val orientation = app.resources.configuration.orientation
                val target = if (orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
                    android.app.UiAutomation.ROTATION_FREEZE_90 else android.app.UiAutomation.ROTATION_FREEZE_0
                try {
                    assertTrue("Android accepts display rotation", automation.setRotation(target))
                    // Android holds its own PIN page upright on a phone; only what lies under it may turn. Two seconds are time enough for either.
                    Thread.sleep(2_000)
                    waitForPagePin()
                    assertEquals("Turning the phone did not hand off the dialer", before, pageStarts())
                    enterPagePin()
                    waitFor("the dialer after unlock", 15_000) { !phoneLocked() && screenInFront().contains("dialer", ignoreCase = true) }
                    waitFor("the event log to record the opened dialer", 5_000) { "dial" in pageStarts().drop(before.size) }
                    capture("497-dialer-after-unlock", dir = pictures)
                } finally {
                    // Upright first: let go while sideways, the phone keeps "sideways" for every later case.
                    automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0)
                    automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
                }
            }
        }
    }

    @Test(timeout = 180_000) fun aMessageDraftAsksForTheUnlockAndStaysInFront() = withPersonalInfoWhenLocked {
        inTheOverlay(CallState(), locked = true) {
            waitForTheSignInLine()
            dismissWithBack()
            withPin {
                wakeToTheLockScreen()
                val actions = IntentActionsBackend(app)
                val before = pageStarts()
                assertTrue("Android takes the draft request", actions.draftMessage("+12025550100", "On my way"))
                waitForPagePin()
                assertEquals("The draft was not started, even behind the PIN", before, pageStarts())
                assertTrue("Android takes a dialer request while the draft waits", actions.dial("+12025550100", direct = false))
                instrumentation.waitForIdleSync()
                waitForPagePin()
                assertEquals("Neither page opened while the PIN was showing", before, pageStarts())
                enterPagePin()
                waitFor("both pages after unlock", 15_000) { !phoneLocked() && pageStarts().size >= before.size + 2 }
                assertEquals("Android started the pages in request order", listOf("draft", "dial"), pageStarts().drop(before.size).take(2))
                waitFor("the second page in front", 15_000) { screenInFront().contains("dialer", ignoreCase = true) }
                // The dialer's own keypad may take the first Back.
                repeat(3) {
                    if (!screenInFront().contains("messaging", ignoreCase = true)) {
                        shell("input keyevent KEYCODE_BACK")
                        val until = SystemClock.uptimeMillis() + 4_000
                        while (SystemClock.uptimeMillis() < until && !screenInFront().contains("messaging", ignoreCase = true)) SystemClock.sleep(200)
                    }
                }
                waitFor("the draft under the dialer", 5_000) { screenInFront().contains("messaging", ignoreCase = true) }
                capture("497-draft-after-unlock", dir = pictures)
                assertEquals("The overlay stays closed", OverlayPhase.Hidden, controller().state.phase)
            }
        }
    }

    /**
     * Locks the phone under the open overlay ("Personal info when locked" off), runs [test] on the lock screen, and unlocks it again. A conversation keeps
     * the overlay there. Without one Android closes it as the lock comes up; it is then brought back with what it held, as "Unlock" does.
     */
    private fun lockedUnderTheOverlay(test: () -> Unit) = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, false)
        val lockDisabled = shell("locksettings get-disabled")
        try {
            shell("locksettings set-disabled false")
            val talking = controller().state.surface == OverlaySurface.Live
            wakeToTheLockScreen()
            // The lock closes an overlay without a talk, on a busy phone only after the screen is on again.
            if (!talking) {
                waitForDetail("the lock to close the overlay", 10_000, { overlayState() }) { controller().state.phase == OverlayPhase.Hidden }
                assertTrue("The overlay comes back", BeaconVoiceInteractionService.reshow())
            }
            waitForDetail("the overlay on the lock screen", 10_000, { overlayState() }) { controller().locked && controller().state.phase == OverlayPhase.Open }
            test()
            shell("wm dismiss-keyguard")
            waitForDetail("the unlock", 10_000, { overlayState() }) { !controller().locked }
        } finally { shell("wm dismiss-keyguard"); if (lockDisabled == "true") shell("locksettings set-disabled true") }
    }

    /** Through the field's own input, as a keyboard gives them, so it has the focus and its own copy of the words; no keyboard corrects them. */
    private fun enter(words: String) {
        // A case before may have left his words: the overlay brings them back, as it should.
        main { if (controller().draft.text.isNotEmpty()) controller().draft = TextFieldValue() }
        assertTrue("The field can be tapped", clickTag("assist-field"))
        waitForTheFieldsFocus()
        waitForDetail("the empty field", 5_000, { "${shownTexts()}" }) { onNodes { all -> all.first { it.tag() == "assist-field" }.config.getOrNull(SemanticsProperties.EditableText)?.text.isNullOrEmpty() } }
        assertTrue("The field takes words", onNodes { all -> all.first { it.tag() == "assist-field" }.config.getOrNull(SemanticsActions.InsertTextAtCursor)?.action?.invoke(AnnotatedString(words)) == true })
        waitForDetail("the words in the field", 5_000, { "${shownTexts()}" }) { words in shownTexts() }
    }

    private val unsent = "Ask about the blood test"
    private fun showsUnsent() = shownTexts().any { unsent in it }
    private fun talks(calls: MutableStateFlow<CallState>) {
        calls.value = CallState(active = true, state = "listening", callId = "locked-draft", startedAt = System.currentTimeMillis())
        stage { reduce(it, OverlayEvent.LiveStarted) }
        waitForDetail("the text box of the conversation", 5_000, { "${shownTexts()} ${overlayState()}" }) { controller().state.surface == OverlaySurface.Live && missingFromTextBox() == null }
        Thread.sleep(500)
    }

    /** Row 497: words typed and not sent stood in the text box again, with Send, as soon as anybody started a conversation on the locked phone. */
    @Test(timeout = 180_000) fun aConversationStartedOnTheLockScreenShowsNoneOfHisUnsentWords() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        main { controller().clearLine() }
        enter(unsent)
        lockedUnderTheOverlay {
            talks(calls)
            capture("497-locked-draft", dir = pictures)
            assertTrue("Unlock stands there in a talk begun on the lock screen too", hasTag("assist-live-unlock"))
            assertFalse("His words are on the lock screen: ${shownTexts()}", showsUnsent())
            assertFalse("Send is there", hasTag("assist-send"))
        }
        waitForDetail("his words after the unlock", 5_000, { "${shownTexts()}" }) { showsUnsent() && hasTag("assist-send") }
    }

    /** Row 497: words typed during a conversation stayed on screen when the phone locked. What is typed on the lock screen itself still shows. */
    @Test(timeout = 180_000) fun hisUnsentWordsLeaveARunningConversationAsThePhoneLocks() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        talks(calls)
        enter(unsent)
        lockedUnderTheOverlay {
            assertFalse("His words are on the lock screen: ${shownTexts()}", showsUnsent())
            main { controller().draft = TextFieldValue("Good morning") }
            waitForDetail("words typed on the lock screen", 5_000, { "${shownTexts()}" }) { shownTexts().any { it == "Good morning" } }
        }
        waitForDetail("all words after the unlock", 5_000, { "${shownTexts()}" }) { showsUnsent() && shownTexts().any { it.endsWith("\nGood morning") } }
    }

    /** Row 497: with a real PIN, whether Android closes the open overlay (written beside the picture) or leaves it up, none of his words are on the lock screen. */
    @Test(timeout = 180_000) fun aPinLockUnderTheOverlayShowsNoneOfHisUnsentWords() = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, false)
        inTheOverlay(CallState()) {
            waitForTheSignInLine()
            main { controller().clearLine() }
            enter(unsent)
            withPin { keyguard ->
                wakeToTheLockScreen()
                Thread.sleep(1_500)
                File(pictures, "497-overlay-after-pin-lock.txt").writeText("window shown=${session()?.window?.window?.decorView?.isShown} ${overlayState()}")
                capture("497-pin-locked", dir = pictures)
                assertTrue("The phone is locked", keyguard.isDeviceLocked)
                assertFalse("His words are on the lock screen: ${shownTexts()}", controller().state.phase != OverlayPhase.Hidden && showsUnsent())
            }
        }
    }

    @Test(timeout = 180_000) fun androidOwnsThePinWhileTheOverlayTalks() = pinHandoff(withKeyboard = false)

    @Test(timeout = 180_000) fun androidOwnsThePinWithTheKeyboardOpenAndBackLetsTheOverlayAskAgain() = pinHandoff(withKeyboard = true)

    @Test(timeout = 180_000) fun aCleanCallEndAndPinCancelHideTheLockedOverlay() =
        pinHandoff(withKeyboard = false, endWhilePinIsShowing = true)

    private fun pinHandoff(withKeyboard: Boolean, endWhilePinIsShowing: Boolean = false) {
        val lockDisabled = shell("locksettings get-disabled")
        try {
            withPin { keyguard ->
                val call = CallState(active = true, state = "listening", callId = "pin-handoff", startedAt = System.currentTimeMillis())
                inTheOverlay(call, locked = true) { calls ->
                    val overlay = requireNotNull(session())
                    val decor = requireNotNull(overlay.window.window).decorView
                    waitFor("the locked Unlock chip", 5_000) { hasTag("assist-live-unlock") }
                    fun boxOverTheKeyboard(): Float {
                        tap("assist-field")
                        waitForTheFieldsFocus()
                        waitFor("the keyboard", 5_000) { keyboard() > 0 }
                        Thread.sleep(1_000)
                        return onNodes { all -> all.first { it.tag() == "assist-pill" && it.layoutInfo.isPlaced }.positionOnScreen.y }
                    }
                    val place = if (withKeyboard) boxOverTheKeyboard() else null
                    if (!withKeyboard) assertEquals("The first case starts without the keyboard", 0, keyboard())

                    fun focus() = shell("dumpsys window").lineSequence().firstOrNull { "mCurrentFocus=" in it }.orEmpty()
                    fun waitForPin() {
                        waitForDetail("SystemUI focused and Beacon's window and keyboard gone", 15_000, { focus() }) {
                            val focused = focus()
                            keyguard.isDeviceLocked && ("NotificationShade" in focused || "com.android.systemui" in focused) &&
                                main { !decor.isShown && !decor.hasWindowFocus() } &&
                                "mInputShown=true" !in shell("dumpsys input_method") &&
                                (automation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("com.android.systemui:id/key0")?.any { it.isVisibleToUser } == true ||
                                    "isBouncerShowing(): true" in shell("dumpsys activity service com.android.systemui/.SystemUIService StatusBarKeyguardViewManager"))
                        }
                    }

                    fun showPin() {
                        tap("assist-live-unlock")
                        shell("input keyevent KEYCODE_A") // Typed before Android's page stands; that page takes no letters.
                        waitForPin()
                        shell("input keyevent KEYCODE_A")
                        waitForPin()
                        assertEquals("The same conversation is still listening under the PIN", call, calls.value)
                    }

                    showPin()
                    if (endWhilePinIsShowing) {
                        calls.value = call.copy(active = false, state = "idle")
                        waitFor("the call to end while Android still owns the PIN", 10_000) {
                            main { !decor.isShown && overlay.controller.state.surface != OverlaySurface.Live }
                        }
                        waitForPin()
                        shell("input keyevent KEYCODE_BACK")
                        waitFor("the overlay to close after canceling the PIN", 10_000) {
                            main { overlay.controller.state.phase == OverlayPhase.Hidden && !decor.isShown }
                        }
                        assertTrue("Canceling the PIN left the phone locked", keyguard.isKeyguardLocked)
                        return@inTheOverlay
                    }
                    if (withKeyboard) {
                        shell("input keyevent KEYCODE_BACK")
                        waitFor("the same locked overlay and Unlock after Back", 10_000) {
                            main { decor.isShown && decor.hasWindowFocus() && overlay.controller.locked } && hasTag("assist-live-unlock")
                        }
                        assertEquals(call, calls.value)
                        showPin()
                    }
                    shell("input keyevent KEYCODE_1 KEYCODE_2 KEYCODE_3 KEYCODE_4 KEYCODE_ENTER")
                    waitFor("the same overlay after the PIN", 15_000) {
                        !keyguard.isKeyguardLocked && main { decor.isShown && decor.hasWindowFocus() && !overlay.controller.locked }
                    }
                    assertTrue("It is the same live overlay", session() === overlay && overlay.controller.state.surface == OverlaySurface.Live)
                    assertEquals(call, calls.value)
                    assertEquals("No PIN digits reached Beacon's draft", "", main { overlay.controller.draft.text })
                    assertEquals("No PIN digits reached Beacon's field", "", onNodes { all ->
                        all.first { it.tag() == "assist-field" }.config.getOrNull(SemanticsProperties.EditableText)?.text
                    })
                    if (place != null) assertEquals("The box stands over the keyboard as before the unlock", place, boxOverTheKeyboard(), 2f)
                }
            }
        } finally {
            if (lockDisabled == "true" && !keyguard().isDeviceSecure) shell("locksettings set-disabled true")
        }
    }

    /** Runs [test] on a phone with a PIN of its own, and takes the PIN away again. */
    private fun withPin(test: (KeyguardManager) -> Unit) {
        assertFalse("This phone has a lock of its own", keyguard().isDeviceSecure)
        try {
            shell("locksettings set-pin 1234")
            waitFor("the PIN", 10_000) { keyguard().isDeviceSecure }
            test(keyguard())
        } finally { clearPin() }
    }

    private fun clearPin() {
        shell("locksettings clear --old 1234")
        shell("input keyevent KEYCODE_WAKEUP")
        waitFor("the PIN to be gone", 10_000) { !keyguard().isDeviceSecure }
        // The lock screen learns of it a moment later: asked before that, it stays for a PIN nobody has any more.
        val gone = { shell("wm dismiss-keyguard"); Thread.sleep(500); !phoneLocked() }
        // Seen on the emulator (23 December): the window manager shows a lock screen that SystemUI has put away, until SystemUI starts anew. One that Beacon keeps up is in both.
        if (runCatching { waitFor("the lock screen to be gone", 10_000, gone) }.isFailure && "isKeyguardShowing=true" in shell("dumpsys window") &&
            "mShowing: false" in shell("dumpsys activity service com.android.systemui/.SystemUIService KeyguardViewMediator")) {
            android.util.Log.e("BeaconTest", "THE EMULATOR'S LOCK SCREEN IS STUCK: the window manager shows it, SystemUI does not. SystemUI is started anew.")
            shell("am crash com.android.systemui")
        }
        waitForDetail("the lock screen to be gone", 20_000, { capture("497-lock-screen-stays", dir = pictures); "${screenInFront()} ${shell("dumpsys window").lines().filter { "mCurrentFocus" in it || "isKeyguardShowing" in it }}" }, gone)
    }

    /** A picture taken at once can still hold the frame before; the second one stays. */
    private fun picture(name: String) = repeat(2) { capture(name, dir = pictures) }

    /** [talks], as the conversation this overlay asked for: it ends when the overlay ends it. */
    private fun ownTalk(calls: MutableStateFlow<CallState>) {
        val book = AssistOverlayController::class.java.getDeclaredField("live").apply { isAccessible = true }.get(controller()) as AssistLiveBook
        main { controller().clearLine(); book.requested() }
        talks(calls)
        waitForDetail("the overlay's own call", 5_000, { overlayState() }) { book.here }
    }

    /** Which of [words] a person sees or TalkBack says. */
    private fun shownOf(words: List<String>): List<String> =
        (shownTexts() + onNodes { all -> all.flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + listOfNotNull(it.config.getOrNull(SemanticsProperties.StateDescription)) } })
            .let { said -> words.filter { line -> said.any { line in it } } }

    /** End on the lock screen, by finger. The red tells a button that moved away from under the tap from a tap the overlay dropped. */
    private fun endByFinger() {
        fun place() = runCatching { boundsOf("assist-live").single().joinToString(" ") { "${it.toInt()}" } }.getOrDefault("gone")
        val point = tap("assist-live")
        val then = place()
        waitForDetail("the end, and the overlay with it", 5_000, { "tapped $point, End (left right top bottom) at $then, now ${place()}, keyboard ${keyboard()}; ${overlayState()}".also { runCatching { picture("497-end-missed") } } }) {
            !app.calls.state.value.active && controller().state.phase == OverlayPhase.Hidden
        }
    }

    private fun assertTheTalkGoesOn(ends: Long) {
        Thread.sleep(1_500)
        assertTrue("The call runs: ${overlayState()}", app.calls.state.value.active)
        assertEquals("Nobody ended it", ends, app.calls.ends)
        assertEquals(OverlaySurface.Live, controller().state.surface)
        assertTrue("The overlay is on screen", main { session()?.window?.window?.decorView?.isShown == true })
        assertTrue("The dust moves", controller().lit)
        assertTextBox()
    }

    /**
     * Row 497: he talks on the unlocked phone and presses the power key. Android closed the overlay with the lock, and the talk ended with it. It goes on, and
     * what the lock screen shows of it follows "Personal info when locked" ([personal]): off, no reply, no tool, no typed turn and no unsent words.
     */
    private fun assertATalkGoesOnThroughThePowerKey(personal: Boolean) = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, personal)
        inTheOverlay(CallState()) { calls ->
            waitForTheSignInLine()
            ownTalk(calls)
            calls.value = calls.value.copy(transcripts = listOf(CallTranscript("said-1", "assistant", "Your blood test is at nine", true),
                CallTranscript("typed:1", "user", "Move it to Friday")),
                toolReceipts = listOf(CallToolReceipt("tool-1", "mcp__gmail__search_messages", "running")))
            enter(unsent)
            val talk = listOf("Your blood test is at nine", "Move it to Friday", "Gmail", unsent)
            fun shown() = shownOf(talk)
            waitForDetail("all of it on the unlocked phone", 5_000, { "${shownTexts()}" }) { shown() == talk }
            withPin { keyguard ->
                val ends = app.calls.ends
                wakeToTheLockScreen("KEYCODE_POWER")
                assertTheTalkGoesOn(ends)
                assertTrue("The phone is locked", keyguard.isDeviceLocked)
                picture("497-talk-locked${if (personal) "-personal" else ""}")
                assertEquals("On the lock screen: ${shownTexts()}", talk.takeIf { personal }.orEmpty(), shown())
                if (!personal) assertEquals("Working…", boxWords())
                assertEquals("Unlock stands there while the words are held back", !personal, hasTag("assist-live-unlock"))
                clearPin()
                waitForDetail("all of it after the unlock", 5_000, { "${shownTexts()} ${overlayState()}" }) { shown() == talk }
                assertTheTalkGoesOn(ends)
            }
        }
    }

    @Test(timeout = 180_000) fun aTalkGoesOnThroughThePowerKeyAndTheLockScreenShowsNoneOfIt() = assertATalkGoesOnThroughThePowerKey(personal = false)
    @Test(timeout = 180_000) fun aTalkGoesOnThroughThePowerKeyAndStaysShownWithPersonalInfoOn() = assertATalkGoesOnThroughThePowerKey(personal = true)

    /**
     * Row 497: he wakes the phone right after the power key, before its lock screen stands. The app under it shows for a moment, Android names that as a page that
     * came up, and the overlay went as for a call that rings: a running talk stood on hold, a connecting one was over. No key press hits that moment for sure, so
     * Android's two words come from here, to the watch Android itself calls. For a page that stays the overlay still goes.
     */
    private fun assertAWakeRightAfterThePowerKeyKeepsTheTalk(state: String) {
        assumeTrue("Android 13 names the pages", Build.VERSION.SDK_INT >= 33)
        inTheOverlay(CallState()) { calls ->
            waitForTheSignInLine()
            ownTalk(calls)
            calls.value = calls.value.copy(state = state)
            val watch = BeaconAssistSession::class.java.getDeclaredField("pages").apply { isAccessible = true }.get(session()) as VoiceInteractionSession.VisibleActivityCallback
            fun page(): VisibleActivityInfo = Parcel.obtain().run {
                writeInt(1); writeStrongBinder(Binder()); setDataPosition(0)
                VisibleActivityInfo.CREATOR.createFromParcel(this).also { recycle() }
            }
            fun now() = "shown=${overlayShown()} runs=${calls.value.active} held=${calls.value.held}"
            fun lockAndWake() = withPin {
                wakeToTheLockScreen("KEYCODE_POWER")
                assertEquals("On the lock screen", "shown=true runs=true held=false", now())
                val home = page()
                // Both talks lost on 24 December: home came up at 04:16:13.189 and at 09:24:43.039, there with its lock screen 24 ms old, and left again at .326.
                main { watch.onVisible(home) }
                Thread.sleep(300)
                main { watch.onInvisible(home.activityId) }
                Thread.sleep(2_000)
                assertEquals("The talk stays on screen and goes on", "shown=true runs=true held=false", now())
                main { watch.onVisible(page()) }
                waitForDetail("the overlay to go for a page that stays", 5_000, ::now) { !overlayShown() && (calls.value.held || !calls.value.active) }
            }
            if (state == "connecting") lockAndWake() else withCallService(calls) { _, _ -> lockAndWake() }
        }
    }

    @Test(timeout = 180_000) fun aWakeRightAfterThePowerKeyKeepsARunningTalk() = assertAWakeRightAfterThePowerKeyKeepsTheTalk("listening")
    @Test(timeout = 180_000) fun aWakeRightAfterThePowerKeyKeepsATalkThatStillConnects() = assertAWakeRightAfterThePowerKeyKeepsTheTalk("connecting")

    /** Row 497: the same when the screen goes off by itself, and End works on the lock screen. A talk holds the screen on, so that is let go here. */
    @Test(timeout = 240_000) fun aTalkGoesOnThroughTheScreensOwnTimeoutAndEndWorksOnTheLockScreen() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        withPin { keyguard ->
            val ends = app.calls.ends
            val power = requireNotNull(app.getSystemService(android.os.PowerManager::class.java))
            withSetting("global stay_on_while_plugged_in", "0") { withSetting("system screen_off_timeout", "10000") {
                main { controller().keepScreenOn(false) }
                waitFor("the screen to go off by itself", 60_000) { !power.isInteractive }
                waitFor("the lock", 30_000) { keyguard.isDeviceLocked }
            } }
            shell("input keyevent KEYCODE_WAKEUP")
            main { controller().keepScreenOn(true) }
            assertTheTalkGoesOn(ends)
            assertTrue("The phone is locked", keyguard.isDeviceLocked)
            endByFinger()
            assertEquals("Ended once", ends + 1, app.calls.ends)
            assertTrue("The phone is still locked", keyguard.isDeviceLocked)
        }
    }

    // --- Lock Beacon due over an open phone ---

    private val chatTitle = "Synthetic chat title"
    private val answer = "Your blood test is at nine"

    /** The overlay's own talk with Beacon out of sight and Lock Beacon on "At once", so due, and [trust] as the call service asks it where a call starts. */
    private fun besideALockedBeacon(personal: Boolean = false, test: (MutableStateFlow<CallState>, trust: () -> CallTrust) -> Unit) = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, personal)
        val choice = LockLeaveStore.choice(app)
        try {
            LockLeaveStore.writeChoice(app, "now")
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 1_000, bootCount(app)))
            inTheOverlay(CallState()) { calls ->
                waitForTheSignInLine()
                main { controller().clearLine(); requireNotNull(controller().vm).let { it.appFlow.value = it.appFlow.value.copy(sessions = listOf(json("id" to "chat-open", "title" to chatTitle))) } }
                Thread.sleep(1_500)
                assertEquals("The title of a chat among the chips: ${shownTexts()}", listOf(chatTitle).filter { personal }, shownOf(listOf(chatTitle)))
                ownTalk(calls)
                calls.value = calls.value.copy(transcripts = listOf(CallTranscript("said-1", "assistant", answer, true)))
                test(calls) { CallTrust.forPhone(app) }
            }
        } finally { LockLeaveStore.writeChoice(app, "off"); LockLeaveStore.writeChoice(app, choice) }
    }

    private fun assertHeldBack(trust: CallTrust) {
        Thread.sleep(1_500)
        assertFalse("The talk may say what is private", trust.trusted())
        assertEquals("On the screen: ${shownTexts()}", emptyList<String>(), shownOf(listOf(answer)))
    }

    private fun assertTheSameTalk(call: String, ends: Long) {
        val now = app.calls.state.value
        assertTrue("The talk goes on, not on hold: ${overlayState()}", now.active && !now.held)
        assertEquals(call, now.callId)
        assertEquals("Nobody ended it", ends, app.calls.ends)
    }

    private fun <T> inBeacon(read: (List<SemanticsNode>) -> T): T = main {
        read(ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<BeaconActivity>().flatMap { nodesUnder(it.window.decorView) })
    }

    private fun waitForBeaconsCover() = waitForDetail("Beacon's cover", 20_000, { "${screenInFront()} ${overlayState()}" }) { inBeacon { all -> all.any { it.tag() == "beacon-unlock" } } }

    /** Unlock opens Beacon under its cover with the same talk going on; Beacon's own unlock makes it trusted. Over the open Beacon the side button holds nothing back. */
    @Test(timeout = 180_000) fun aTalkBesideALockedBeaconGoesOnInBeaconAndIsTrustedAfterItsUnlock() = besideALockedBeacon { calls, begins ->
        withCallService(calls, real = true) { _, takenUp ->
            val trust = begins()
            assertHeldBack(trust)
            enter(unsent)
            trust.refused()
            waitForText("Beacon's own line", "Beacon is locked. Unlock to read your chats.")
            picture("a1-held-back")
            val call = calls.value.callId
            val ends = app.calls.ends
            val asked = takenUp.get()
            // Unlock on the card asks for the phone's PIN at once. On a phone without one it opens Beacon.
            withPin {
                assertTrue(clickTag("assist-line-action"))
                waitForBeaconsCover()
                waitFor("Android's own question", 15_000) { "BiometricPrompt" in shell("dumpsys window windows") }
                Thread.sleep(1_500)
                picture("a1-cover")
                assertTheSameTalk(call, ends)
                assertFalse("Only Beacon's own unlock counts", trust.trusted())
                enterPagePin()
                waitFor("the talk to be trusted", 10_000) { trust.trusted() }
            }
            picture("a1-unlocked")
            assertTheSameTalk(call, ends)
            assertEquals("Android was asked to let the talk go on", asked, takenUp.get())
            summon()
            waitForDetail("his words and the talk's over the open Beacon", 5_000, { "${shownTexts()} ${overlayState()}" }) { shownOf(listOf(answer, unsent)).size == 2 }
            assertFalse("Nothing to unlock", hasTag("assist-live-unlock") || hasTag("assist-line-action"))
            picture("a1-over-beacon")
        }
    }

    /** He leaves Beacon's cover without unlocking: the talk goes on and holds back as before. */
    @Test(timeout = 180_000) fun aTalkWhoseUnlockIsLeftGoesOnHeldBack() = besideALockedBeacon { calls, begins ->
        val trust = begins()
        assertHeldBack(trust)
        enter(unsent)
        val call = calls.value.callId
        val ends = app.calls.ends
        assertTrue(clickTag("assist-live-unlock"))
        waitForBeaconsCover()
        shell("input keyevent KEYCODE_HOME")
        Thread.sleep(1_500)
        summon()
        assertHeldBack(trust)
        assertTheSameTalk(call, ends)
        assertTrue("Unlock stands there again", hasTag("assist-live-unlock"))
        assertFalse("His unsent words wait too", showsUnsent())
        picture("a1-left")
    }

    /** The phone locks too: its own unlock brings him back to the overlay, whose line now names Beacon, and opens nothing by itself. */
    @Test(timeout = 180_000) fun thePhonesOwnUnlockDoesNotOpenALockedBeacon() = besideALockedBeacon { calls, begins ->
        val call = calls.value.callId
        val ends = app.calls.ends
        withPin {
            wakeToTheLockScreen("KEYCODE_POWER")
            val trust = begins()
            trust.watch(app)
            try {
                assertHeldBack(trust)
                trust.refused()
                waitForText("the phone's line", "Unlock your phone first.")
                picture("a1-phone-locked")
                clearPin()
                waitForText("Beacon's own line", "Beacon is locked. Unlock to read your chats.")
                assertHeldBack(trust)
                assertTheSameTalk(call, ends)
                assertFalse("Beacon opened by itself", beaconInFront())
                picture("a1-phone-unlocked")
            } finally { trust.close(app) }
        }
    }

    /** "Personal info when locked" on: a locked Beacon holds as little back as the lock screen does. */
    @Test(timeout = 180_000) fun withPersonalInfoOnALockedBeaconHoldsNothingBack() = besideALockedBeacon(personal = true) { _, begins ->
        assertTrue(begins().trusted())
        waitForDetail("the talk's words", 5_000, { "${shownTexts()}" }) { shownOf(listOf(answer)).size == 1 }
        assertFalse("Nothing to unlock", hasTag("assist-live-unlock"))
    }

    /** Row 497: after his End on the lock screen the empty box stood before its Emergency call. The overlay closes with the talk, and what he typed is back at the next press. */
    @Test(timeout = 180_000) fun hisEndOnTheLockScreenClosesTheOverlayAndKeepsHisWords() = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, true)
        inTheOverlay(CallState()) { calls ->
            waitForTheSignInLine()
            ownTalk(calls)
            enter(unsent)
            withPin { keyguard ->
                val ends = app.calls.ends
                wakeToTheLockScreen("KEYCODE_POWER")
                assertTheTalkGoesOn(ends)
                assertTrue("His words show there: ${shownTexts()}", showsUnsent())
                endByFinger()
                assertEquals("Ended once", ends + 1, app.calls.ends)
                assertTrue("The phone is still locked", keyguard.isDeviceLocked)
                picture("497-lock-screen-after-end")
                clearPin()
                summon()
                waitForDetail("his words at the next press", 5_000, { "${shownTexts()} ${overlayState()}" }) { showsUnsent() }
            }
        }
    }

    /**
     * Row 497: a talk that something else ends on the lit, locked phone (a headset's button, Hang up in its notice) left the empty box before the lock screen's
     * Emergency call. It closes as with his End; the words from before the lock and those typed on the lock screen are back at the next press.
     */
    @Test(timeout = 180_000) fun aTalkEndedFromOutsideClosesTheOverlayOnTheLockedPhoneAndKeepsHisWords() = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, false)
        inTheOverlay(CallState()) { calls ->
            waitForTheSignInLine()
            ownTalk(calls)
            enter(unsent)
            withPin { keyguard ->
                wakeToTheLockScreen("KEYCODE_POWER")
                assertTheTalkGoesOn(app.calls.ends)
                main { controller().draft = TextFieldValue("Good morning") }
                calls.value = CallState()
                waitForDetail("the overlay to close with the talk", 5_000, { overlayState() }) { controller().state.phase == OverlayPhase.Hidden }
                assertTrue("The phone is still locked", keyguard.isDeviceLocked)
                clearPin()
                summon()
                waitForDetail("all his words at the next press", 5_000, { "${shownTexts()} ${overlayState()}" }) { showsUnsent() && shownTexts().any { it.endsWith("\nGood morning") } }
            }
        }
    }

    /** Row 497: End, and the unlock while the dust still falls: his words went back into the box that was closing, and were gone. The unlock is made up here. */
    @Test(timeout = 180_000) fun anUnlockRightAfterEndLosesNoneOfHisWords() = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, false)
        inTheOverlay(CallState()) { calls ->
            waitForTheSignInLine()
            ownTalk(calls)
            enter(unsent)
            withPin {
                wakeToTheLockScreen("KEYCODE_POWER")
                assertTheTalkGoesOn(app.calls.ends)
                main { controller().end(); LockScreenAccess.set(app, true); controller().guardDraft() }
                waitForDetail("the overlay to close with the talk", 5_000, { overlayState() }) { controller().state.phase == OverlayPhase.Hidden }
                clearPin()
                summon()
                waitForDetail("his words at the next press", 5_000, { "${shownTexts()} ${overlayState()}" }) { showsUnsent() }
            }
        }
    }

    /** Row 497: the line of a talk that failed does not stand before the lock screen again at the next wake-up: with no talk running Android closes the overlay as the screen turns dark. */
    @Test(timeout = 180_000) fun theLineOfAFailedTalkIsGoneOnceTheScreenWentDark() = inTheOverlay(CallState(), locked = true) {
        waitForTheSignInLine()
        stage { reduce(it, OverlayEvent.CallFailed(CallReason.HermesNoAnswer)) }
        waitForText("the line of the failed talk", "Hermes didn't answer")
        shell("input keyevent KEYCODE_SLEEP")
        waitForDetail("the overlay to close", 5_000, { overlayState() }) { controller().state.phase == OverlayPhase.Hidden }
    }

    /**
     * Row 497: a phone that holds the lock's broadcasts back, and closes the overlay at the lock. Dark, it still counts as locked and shows no call,
     * the talk goes on without its window, and the next press is back in it.
     */
    @Test(timeout = 180_000) fun aTalkGoesOnWhenThePhoneHoldsItsBroadcastsBackAndClosesTheOverlay() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        withPin {
            val ends = app.calls.ends
            main { AssistOverlayController::class.java.getDeclaredMethod("stopListening").apply { isAccessible = true }.invoke(controller()) }
            shell("input keyevent KEYCODE_POWER")
            waitForDetail("the dark screen", 5_000, { "uiVisible=${app.calls.uiVisible} ${overlayState()}" }) { controller().locked && !app.calls.uiVisible }
            main { requireNotNull(session()).hide() }
            waitFor("the overlay to close", 5_000) { controller().state.phase == OverlayPhase.Hidden }
            assertEquals("Nobody ended it", ends, app.calls.ends)
            clearPin()
            summon()
            assertTheTalkGoesOn(ends)
        }
    }

    /**
     * Row 497: with "Personal info when locked" on, the card of an approval counted as on screen on a dark phone, so nothing told him. The call's own service is
     * attached without Telecom, microphone or provider.
     */
    @Test(timeout = 180_000) fun onADarkPhoneAnApprovalIsANotificationUntilItsCardIsBack() = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, true)
        if (Build.VERSION.SDK_INT >= 33) automation.grantRuntimePermission(pkg, Manifest.permission.POST_NOTIFICATIONS)
        signedInToHermes { _, _ ->
            val calls = callFlow()
            ownTalk(calls)
            val service = BeaconCallService()
            ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(service, app)
            Service::class.java.getDeclaredField("mApplication").apply { isAccessible = true }.set(service, app)
            val notices = requireNotNull(app.getSystemService(NotificationManager::class.java))
            fun told() = notices.activeNotifications.any { it.id == BeaconCallService.TOOL_NOTIFICATION }
            fun state() = "told=${told()} minimized=${calls.value.minimized} ${shownTexts()} ${overlayState()}"
            try {
                app.calls.service = service
                calls.value = calls.value.copy(conversationScope = inItsChat(), toolApprovals = listOf(CallToolApproval("note-1", "p".repeat(32), "write_file", "{\"path\":\"/data/Documents/Notes/plan.md\"}")))
                waitForDetail("the card on the unlocked phone", 5_000, ::state) { hasTag("assist-approval-allow") && !told() }
                withPin {
                    shell("input keyevent KEYCODE_POWER")
                    waitForDetail("the notification on the dark phone", 5_000, ::state) { told() }
                    Thread.sleep(1_500)
                    assertTrue("It stays while the phone is dark: ${state()}", told())
                    shell("input keyevent KEYCODE_WAKEUP")
                    waitForDetail("the card in its place", 5_000, ::state) { hasTag("assist-approval-allow") && !told() }
                    assertFalse("The bubble the dark screen asked for is gone", calls.value.minimized)
                }
            } finally { service.restoreWindow(); app.calls.service = null; notices.cancel(BeaconCallService.TOOL_NOTIFICATION) }
        }
    }

    /**
     * Row 497: what the assistant says for an emergency number rests on this. While Android has a call of Beacon's, "Return to call" stands on the lock screen's PIN
     * page in the place of "Emergency call" (Android 16: "Emergency"), so the conversation has to end first.
     */
    @Test(timeout = 120_000) fun onTheLockedPhoneEmergencyCallIsThereOnlyOnceTheCallHasEnded() = withPin {
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        fun button() = automation.windows.mapNotNull { it.root }.filter { it.packageName == "com.android.systemui" }.firstNotNullOfOrNull { page ->
            listOf("Emergency", "Return to call").firstOrNull { page.findAccessibilityNodeInfosByText(it).isNotEmpty() }
        }
        fun pinPage(name: String): String? {
            wakeToTheLockScreen("KEYCODE_POWER")
            shell("wm dismiss-keyguard")
            waitFor("the PIN page", 10_000) { button() != null }
            Thread.sleep(500)
            picture(name)
            return button()
        }
        val up = CompletableDeferred<Unit>()
        val over = CompletableDeferred<Unit>()
        val call = CoroutineScope(Dispatchers.Default).launch {
            CallsManager(app).apply { registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
                .addCall(CallAttributesCompat("Beacon", Uri.parse("hermes:beacon"), CallAttributesCompat.DIRECTION_OUTGOING), {}, {}, {}, {}) {
                    launch { setActive(); up.complete(Unit); over.await(); disconnect(DisconnectCause(DisconnectCause.LOCAL)) }
                }
        }
        try {
            waitFor("the call to be Android's", 10_000) { up.isCompleted }
            assertEquals("Return to call", pinPage("497-pin-page-in-a-call"))
            over.complete(Unit)
            runBlocking { withTimeoutOrNull(10_000) { call.join() } }
            assertEquals("Emergency", pinPage("497-pin-page-after-the-call"))
        } finally { over.complete(Unit) }
    }

    /** Row 497: since the talk goes on through the lock, one left in a pocket would listen for good. A tool still at work holds it, and a word starts the wait again. */
    @Test(timeout = 240_000) fun aTalkNobodyIsInEndsByItselfOnTheLockedPhone() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        withPocket(6_000) {
            val ends = app.calls.ends
            Thread.sleep(9_000)
            assertEquals("On the unlocked phone it goes on", ends, app.calls.ends)
            withPin {
                calls.value = calls.value.copy(toolReceipts = listOf(CallToolReceipt("tool-1", "mcp__gmail__search_messages", "running")))
                shell("input keyevent KEYCODE_POWER")
                Thread.sleep(9_000)
                assertFalse("The dust stands still with the screen off", controller().lit)
                assertEquals("A tool is at work", ends, app.calls.ends)
                calls.value = calls.value.copy(toolReceipts = emptyList(), transcripts = listOf(CallTranscript("said-1", "assistant", "Your blood test is at nine", true)))
                Thread.sleep(3_000)
                assertEquals("A word was said", ends, app.calls.ends)
                shell("input keyevent KEYCODE_WAKEUP")
                waitForDetail("the end by itself", 10_000, { overlayState() }) { !app.calls.state.value.active }
                assertEquals("Ended once", ends + 1, app.calls.ends)
                waitForDetail("the overlay to go with it on the lit lock screen", 5_000, { overlayState() }) { controller().state.phase == OverlayPhase.Hidden }
            }
        }
    }

    /** The wait in a pocket, shortened. Its cases need an app that has pocketMillis; 1.2.10 has not, so there they fail without saying anything about it. */
    private fun withPocket(millis: Long, test: () -> Unit) {
        val wait = AssistOverlayController.pocketMillis
        try { AssistOverlayController.pocketMillis = millis; test() } finally { AssistOverlayController.pocketMillis = wait }
    }

    private fun assertItEndsOnceByItself(ends: Long) {
        waitForDetail("the end by itself", 20_000, { overlayState() }) { !app.calls.state.value.active }
        assertEquals("Ended once", ends + 1, app.calls.ends)
    }

    /** Row 497: Android can close the overlay on the locked phone, and nothing watched the talk from there on: the microphone stayed open. */
    @Test(timeout = 180_000) fun aTalkWhoseOverlayIsGoneOnTheLockedPhoneStillEndsByItself() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        withPocket(12_000) {
            withPin {
                val ends = app.calls.ends
                wakeToTheLockScreen("KEYCODE_POWER")
                main { requireNotNull(session()).hide() }
                waitFor("the overlay to close", 5_000) { controller().state.phase == OverlayPhase.Hidden }
                assertEquals("The talk goes on without it", ends, app.calls.ends)
                assertItEndsOnceByItself(ends)
            }
        }
    }

    /** Row 497: a held talk ended with the quiet ones, five minutes into his phone call. Its five minutes begin once the hold is over. */
    @Test(timeout = 180_000) fun aHeldTalkIsNotAQuietOne() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        withPocket(8_000) {
            withPin {
                val ends = app.calls.ends
                wakeToTheLockScreen("KEYCODE_POWER")
                calls.value = calls.value.copy(held = true)
                assertItStepsAside(ends)
                Thread.sleep(12_000)
                assertTrue("The held talk is still there", app.calls.state.value.active)
                assertEquals("Nobody ended it", ends, app.calls.ends)
                calls.value = calls.value.copy(held = false)
                assertItEndsOnceByItself(ends)
            }
        }
    }

    /** Row 497: work handed to Hermes held the talk open for as long as it ran; its answer comes as a notice after the call. */
    @Test(timeout = 180_000) fun aHandOverDoesNotHoldAQuietTalk() = assertAHandOverDoesNotHoldAQuietTalk(callback = false)
    @Test(timeout = 180_000) fun aHandOverThatCallsBackDoesNotHoldAQuietTalk() = assertAHandOverDoesNotHoldAQuietTalk(callback = true)

    private fun assertAHandOverDoesNotHoldAQuietTalk(callback: Boolean) = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        withPocket(6_000) {
            withPin {
                val ends = app.calls.ends
                calls.value = calls.value.copy(handoffs = listOf(CallHandoff("work-1", "hermes_work", "working", callback)))
                shell("input keyevent KEYCODE_POWER")
                assertItEndsOnceByItself(ends)
            }
        }
    }

    /** Row 497: a talk held the screen on for good, so a phone put away without its power key never locked, and the talk never ended. */
    @Test(timeout = 180_000) fun aQuietTalkLetsTheScreenSleepUntilAWordOrATouch() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        withPocket(6_000) {
            ownTalk(calls)
            val ends = app.calls.ends
            fun held() = main { requireNotNull(session()?.window?.window).attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0 }
            fun quiet() = waitForDetail("the screen to be let go", 45_000, { overlayState() }) { !held() }
            assertTrue("Somebody is in it", held())
            quiet()
            calls.value = calls.value.copy(transcripts = listOf(CallTranscript("said-1", "assistant", "Your blood test is at nine", true)))
            waitFor("a word to hold it again", 4_000) { held() }
            quiet()
            val size = app.resources.displayMetrics
            // Lower than the strip that leaves a banner its taps.
            shell("input tap ${size.widthPixels / 2} ${size.heightPixels * 2 / 5}")
            waitFor("a touch to hold it again", 4_000) { held() }
            assertEquals("The talk goes on", ends, app.calls.ends)
            assertTrue(app.calls.state.value.active)
        }
    }

    /** Row 497: with no conversation Android closes the overlay at the lock, and the words typed in it were gone. They are back at the next press after the unlock, and gone once he closes it. */
    @Test(timeout = 180_000) fun unsentWordsAreBackAtTheNextPressAfterTheUnlockUntilHeClosesIt() = assertUnsentWordsAreBack(personal = false)
    @Test(timeout = 180_000) fun unsentWordsAreBackAtTheNextPressWithPersonalInfoOnToo() = assertUnsentWordsAreBack(personal = true)

    private fun assertUnsentWordsAreBack(personal: Boolean) = withPersonalInfoWhenLocked {
        LockScreenAccess.set(app, personal)
        inTheOverlay(CallState()) {
            waitForTheSignInLine()
            main { controller().clearLine() }
            enter(unsent)
            withPin {
                wakeToTheLockScreen()
                waitForDetail("Android to close the overlay", 5_000, { overlayState() }) { controller().state.phase == OverlayPhase.Hidden }
                clearPin()
                summon()
                waitForDetail("his words at the next press", 5_000, { "${shownTexts()} ${overlayState()}" }) { showsUnsent() && hasTag("assist-send") }
                main { controller().dismiss() }
                waitFor("the overlay to close", 6_000) { controller().state.phase == OverlayPhase.Hidden }
                summon()
                Thread.sleep(1_000)
                assertFalse("He closed it: ${shownTexts()}", showsUnsent())
            }
        }
    }

    private fun overlayShown() = main { session()?.window?.window?.decorView?.isShown == true }

    private fun assertItStepsAside(ends: Long) {
        waitForDetail("the overlay to step aside", 10_000, { "${screenInFront()} ${overlayState()}" }) { !overlayShown() }
        assertTrue("The talk goes on", app.calls.state.value.active)
        assertEquals("Nobody ended it", ends, app.calls.ends)
    }

    /**
     * Row 497: a call that rang on the lock screen, or an alarm, lay under Beacon's glass with its buttons. The overlay steps aside for a page that comes up
     * there (the emergency dialer's here, nothing is dialled), and the next press joins the talk. The app opened last, which Android names at each show, is none.
     * A call refused there left the talk's microphone open on the locked phone: the talk is on hold from the page on, until his press or the unlock.
     */
    @Test(timeout = 300_000) fun aPageOverTheLockScreenIsNotUnderBeacon() = inTheOverlay(CallState()) { calls ->
        assumeTrue("Android 13 says so", Build.VERSION.SDK_INT >= 33)
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        withCallService(calls) { _, takenUp ->
            fun aPageComesAndGoes() {
                waitForDetail("the overlay on the lock screen", 10_000, { overlayState() }) { overlayShown() }
                shell("am start -a com.android.phone.EmergencyDialer.DIAL")
                waitFor("the emergency dialer", 10_000) { "EmergencyDialer" in screenInFront() }
                assertItStepsAside(ends)
                capture("497-page-over-the-lock", dir = pictures)
                shell("input keyevent KEYCODE_BACK")
                Thread.sleep(3_000)
                assertTrue("The phone is still locked", phoneLocked())
                assertTrue("The microphone is off on the locked phone: ${calls.value}", calls.value.held)
            }
            withPin {
                wakeToTheLockScreen("KEYCODE_POWER")
                aPageComesAndGoes()
                val heldAt = SystemClock.elapsedRealtime()
                summon()
                Thread.sleep(2_500)
                assertTheTalkGoesOn(ends)
                assertTrue("A call may ring there still, and Android names none: his press only shows it", calls.value.held)
                assertTrue("With Resume: ${shownTexts()}", hasTag("assist-live-resume"))
                aPageComesAndGoes()
                Thread.sleep((heldAt + 62_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                summon()
                waitForDetail("his press to take it up", 5_000, { "${calls.value} ${overlayState()}" }) { !calls.value.held }
                assertTheTalkGoesOn(ends)
                aPageComesAndGoes()
            }
            Thread.sleep(5_000)
            assertTrue("Not at once on the unlocked phone either", calls.value.held)
            waitForDetail("the unlocked phone to take it up", 70_000, { "${calls.value} ${overlayState()}" }) { !calls.value.held }
            assertEquals("Android never held it, so it is not asked", 0, takenUp.get())
            assertTrue("The talk runs", calls.value.active)
            assertEquals("Nobody ended it", ends, app.calls.ends)
        }
    }

    /** The emulator's modem, which the PC works as the log says (tag BeaconRing). So its cases run alone, with -e beacon_ring 1. */
    private inner class PhoneRings(private val calls: MutableStateFlow<CallState>) {
        private val audio = requireNotNull(app.getSystemService(AudioManager::class.java))
        init {
            assumeTrue("Needs the PC's half", InstrumentationRegistry.getArguments().getString("beacon_ring") == "1")
            assumeTrue("Never on a real phone", Build.HARDWARE == "ranchu" && Build.VERSION.SDK_INT >= 33)
        }
        fun state() = "mode=${audio.mode} ${calls.value} ${screenInFront()}"
        private fun say(what: String) { android.util.Log.i("BeaconRing", what) }
        private fun ringing() = "TC@" in shell("dumpsys telecom").substringAfter("Ringing calls:", "").trimStart().lineSequence().first()
        fun rings(name: String) { say("RING $name"); waitForDetail("the call that rings", 15_000, ::state, ::ringing) }
        /** What one look of the talk for other calls costs, in microseconds. */
        private fun look() = runCatching {
            val look = BeaconCallService::class.java.getDeclaredMethod("callUp", Int::class.javaObjectType).apply { isAccessible = true }
            val from = System.nanoTime(); repeat(20) { look.invoke(app.calls.service, null) }; (System.nanoTime() - from) / 20_000
        }.getOrNull()
        /** Time for the PC to write down what the phone plays while it rings. */
        fun note(what: String) { say("NOTE $what look=${look()}us ringer=${audio.ringerMode} volume=${audio.getStreamVolume(AudioManager.STREAM_RING)} ${state()}"); Thread.sleep(6_000) }
        fun answered() { shell("input keyevent KEYCODE_CALL"); waitForDetail("the phone call", 15_000, ::state) { audio.mode == AudioManager.MODE_IN_CALL }; Thread.sleep(4_000); assertEquals("The phone call runs", AudioManager.MODE_IN_CALL, audio.mode) }
        fun missed(name: String) { say("CANCEL $name"); over() }
        /** Not by the End key: that is for the call in front, and while it rings that is Beacon's talk. */
        fun refused() { tapInThePhoneApp("Decline"); over() }
        /** Android holds the talk by then, so the End key is for the phone call. */
        fun hungUp() { shell("input keyevent KEYCODE_ENDCALL"); over() }
        private fun over() = waitForDetail("no phone call to be left, for Android's sound mode either", 15_000, ::state) { audio.mode != AudioManager.MODE_IN_CALL && !phoneCallLeft() }
    }

    /** Node by node: the phone app's page is Compose's, which answers no search by text. */
    private fun tapInThePhoneApp(name: String) {
        fun all(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = listOf(node) + (0 until node.childCount).mapNotNull(node::getChild).flatMap(::all)
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        waitForDetail("$name on the phone app's page", 10_000, ::screenInFront) {
            automation.windows.mapNotNull { it.root }.flatMap(::all).filter { "${it.text} ${it.contentDescription}".contains(name, ignoreCase = true) }
                .firstNotNullOfOrNull { found -> generateSequence(found) { it.parent }.firstOrNull { it.isClickable } }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun phoneCallLeft() = "Call id=TC@" in shell("dumpsys telecom").substringAfter("mCalls:", "").substringBefore("mCallAudioManager")

    /**
     * Rows 497 and 224 with a talk that is Android's own call and a phone call that rings: missed, answered and refused on the locked phone, answered on the unlocked
     * one. After a missed one Android's sound mode went on saying "phone call", and the talk never went on. Only for a call he answers does Android hold the talk.
     */
    @Test(timeout = 480_000) fun aCallThatRingsHoldsTheTalkOnTheLockedPhoneAndItGoesOnAfterwards() = inTheOverlay(CallState()) { calls ->
        val phone = PhoneRings(calls)
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        withCallService(calls, real = true) { _, takenUp ->
            fun staysOnHold(why: String) { Thread.sleep(4_000); assertTrue("$why: ${phone.state()}", calls.value.active && calls.value.held) }
            fun hisPressTakesItUp() { summon(); waitForDetail("his press to take it up", 5_000, phone::state) { !calls.value.held } }
            withPin {
                wakeToTheLockScreen("KEYCODE_POWER")
                waitForDetail("the overlay on the lock screen", 10_000, { overlayState() }) { overlayShown() }
                phone.rings("missed")
                assertItStepsAside(ends)
                assertTrue("The microphone is off while it rings: ${phone.state()}", calls.value.held)
                capture("497-ring-on-the-locked-phone", dir = pictures)
                phone.note("locked-talk-on-hold")
                phone.missed("missed")
                staysOnHold("On the locked phone it waits")
                Thread.sleep(56_000)
                hisPressTakesItUp()
                assertEquals("Android never held it, so it is not asked", 0, takenUp.get())
                phone.rings("answered-locked")
                assertItStepsAside(ends)
                phone.answered()
                phone.hungUp()
                staysOnHold("After the phone call too")
                assertEquals("Nothing asked of Android yet", 0, takenUp.get())
                heldFor(TalkBesideCalls.FIRST_MILLIS)
                hisPressTakesItUp()
                assertEquals("Android was asked once", 1, takenUp.get())
                phone.rings("refused")
                assertItStepsAside(ends)
                phone.refused()
                staysOnHold("A refused one leaves no open microphone")
            }
            waitForDetail("the unlocked phone to take it up", 70_000, phone::state) { !calls.value.held }
            assertEquals("Not asked for the refused one", 1, takenUp.get())
            phone.rings("answered-unlocked")
            phone.note("unlocked-talk-running")
            phone.answered()
            staysOnHold("For as long as the phone call runs")
            phone.hungUp()
            staysOnHold("In its first minute")
            waitForDetail("the talk to go on by itself", 70_000, phone::state) { !calls.value.held }
            assertEquals("Android was asked once more", 2, takenUp.get())
            assertTrue("The talk runs", calls.value.active)
            assertEquals("Nobody ended it", ends, app.calls.ends)
        }
    }

    /** Row 497: nobody comes back after a missed call. Android never held the talk; ten minutes after the hold began it ends all the same. */
    @Test(timeout = 240_000) fun aTalkHeldForAMissedCallEndsAfterTenMinutes() = inTheOverlay(CallState()) { calls ->
        val phone = PhoneRings(calls)
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        withCallService(calls, real = true) { _, takenUp ->
            withPin {
                wakeToTheLockScreen("KEYCODE_POWER")
                waitForDetail("the overlay on the lock screen", 10_000, { overlayState() }) { overlayShown() }
                phone.rings("nobody-comes")
                assertItStepsAside(ends)
                phone.missed("nobody-comes")
                Thread.sleep(3_000)
                heldFor(TalkBesideCalls.LIMIT_MILLIS - 16_000)
                assertTrue("Not before: ${phone.state()}", calls.value.active && calls.value.held)
                waitForDetail("the talk to end", 10_000, phone::state) { !calls.value.active }
                assertEquals("Nothing asked of Android", 0, takenUp.get())
            }
        }
    }

    /**
     * Row 497: "Call Mona" beside a talk that is Android's own call. [ask] shows the card, taps Allow and gives what Hermes hears of it. The phone call is
     * the emulator's modem's (digits only), and the talk waits for it on hold and goes on once he hangs up.
     */
    private fun aCallFromACard(talk: String, ask: (MutableStateFlow<CallState>, BeaconCallService, hold: (Boolean) -> Unit, placed: CompletableDeferred<JSONObject>, tapped: () -> Unit) -> Unit) = inTheOverlay(CallState()) { calls ->
        assumeTrue("Never on a real phone", Build.HARDWARE == "ranchu" && Build.VERSION.SDK_INT >= 33)
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        val audio = requireNotNull(app.getSystemService(AudioManager::class.java))
        fun state() = "mode=${audio.mode} ${calls.value} ${screenInFront()}"
        val callsOn = PhoneAccess.switchedOn(app, PhoneCapability.Calls)
        val hermesOn = PhoneAccess.hermesAllowed(app)
        shell("pm grant $pkg ${Manifest.permission.CALL_PHONE}")
        withCallService(calls, real = true) { hold, _ ->
            try {
                PhoneAccess.setSwitchedOn(app, PhoneCapability.Calls, true)
                PhoneAccess.setHermesAllowed(app, true)
                val placed = CompletableDeferred<JSONObject>()
                ask(calls, requireNotNull(app.calls.service), hold, placed) {
                    waitForDetail("the phone call from the card", 15_000, ::state) { audio.mode == AudioManager.MODE_IN_CALL }
                    android.util.Log.i("BeaconRing", "DIAL $talk held=${calls.value.held}")
                    Thread.sleep(8_000)
                    assertTrue("Hermes hears that it is placed", runBlocking { withTimeoutOrNull(5_000) { placed.await() } }?.optBoolean("placed") == true)
                    assertEquals("The phone call runs: ${state()}", AudioManager.MODE_IN_CALL, audio.mode)
                    assertTrue("The phone's own call screen is in front: ${state()}", screenInFront().contains("incall", ignoreCase = true))
                    assertTrue("The talk waits on hold: ${state()}", calls.value.active && calls.value.held)
                    capture("497-call-beside-a-$talk-talk", dir = pictures)
                    shell("input keyevent KEYCODE_ENDCALL"); shell("input keyevent KEYCODE_WAKEUP")
                    waitForDetail("the phone call to end", 20_000, ::state) { audio.mode != AudioManager.MODE_IN_CALL }
                    Thread.sleep(4_000)
                    assertTrue("In its first minute it stays on hold", calls.value.held)
                    heldFor(TalkBesideCalls.FIRST_MILLIS)
                    waitForDetail("the talk to go on", 8_000, ::state) { !calls.value.held }
                    assertTrue("The talk runs", calls.value.active)
                    assertEquals("Nobody ended it", ends, app.calls.ends)
                }
            } finally {
                // No phone call may outlive the case: the phone goes to someone else's next.
                repeat(5) { if (phoneCallLeft()) { shell("input keyevent KEYCODE_ENDCALL"); Thread.sleep(1_500) } }
                shell("input keyevent KEYCODE_WAKEUP")
                PhoneAccess.setSwitchedOn(app, PhoneCapability.Calls, callsOn)
                PhoneAccess.setHermesAllowed(app, hermesOn)
                app.getSharedPreferences("beacon_phone_access", Context.MODE_PRIVATE).edit().commit()
                check(!phoneCallLeft()) { "A phone call is left on the phone: ${state()}" }
            }
        }
    }

    /** Asked for in the talk itself: its own card in the overlay. */
    @Test(timeout = 180_000) fun aCallAllowedOnTheTalksCardIsPlacedBesideTheTalk() = aCallFromACard("running") { calls, service, _, placed, tapped ->
        fun field(name: String) = BeaconCallService::class.java.getDeclaredField(name).apply { isAccessible = true }
        val client = (field("spec").get(service) as CallSpec).client
        val event = BeaconCallService::class.java.getDeclaredMethod("directEvent", JSONObject::class.java).apply { isAccessible = true }
        val phone = PhoneVoiceBridge(app, PhoneOrigin.LiveCall)
        val work = CoroutineScope(Dispatchers.IO)
        val vm = requireNotNull(controller().vm)
        val ui = vm.appFlow.value
        try {
            field("directVoice").set(service, DirectVoice(client, calls.value.callId, "held-chat", work, {}, {}, {}, VoiceSessionCredentials("gemini", "synthetic-unused-provider-key"), phone = phone))
            // The overlay shows what a talk asks only signed in to the talk's own account.
            main { vm.appFlow.value = ui.copy(origin = client.scope.origin, owner = client.scope.owner, profile = client.scope.profile, authenticated = true) }
            work.launch { placed.complete(phone.call("call-1", "phone_call", json("number" to "2025550100")) { event.invoke(service, it) }) }
            waitForDetail("the talk's card", 10_000, { "${calls.value} ${shownTexts()}" }) { hasTag("assist-approval-allow") }
            Thread.sleep(1_000)
            assertFalse("The talk runs", calls.value.held)
            assertTrue("Allow takes the tap", clickTag("assist-approval-allow"))
            tapped()
        } finally {
            main { vm.appFlow.value = ui }
            work.cancel()
        }
    }

    /** Asked for in the chat while another app's call holds the talk: Hermes' card in the app. */
    @Test(timeout = 180_000) fun aCallAllowedInTheChatIsPlacedBesideAHeldTalk() = aCallFromACard("held") { calls, service, hold, placed, tapped ->
        hold(true)
        val control = BeaconCallService::class.java.getDeclaredField("control").apply { isAccessible = true }.get(service) as CallControlScope
        assertTrue("Android holds the talk", runBlocking { control.setInactive() } is CallControlResult.Success)
        waitForDetail("the overlay to step aside", 10_000, { overlayState() }) { !overlayShown() }
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) = Unit
            override suspend fun result(id: String, result: JSONObject) { placed.complete(result) }
            override suspend fun state(state: JSONObject) = Unit
        }
        val clock = SystemClock::elapsedRealtime
        val tools = RealPhoneTools(app)
        val request = HermesPhoneRequest("c".repeat(32), "phone_call", json("number" to "2025550100"), clock() + 120_000)
        val card = HermesPhoneCard(requireNotNull(app.calls.ownerScope), HermesPhoneEngine.Card(request, runBlocking { tools.prepare(request.tool, request.args) }),
            HermesPhoneEngine(tools, link, HandledRequests(mutableMapOf(), { true }, clock), clock, { !deviceLockedNow(app) }))
        fun allow() = main { WindowInspector.getGlobalWindowViews().flatMap(::nodesUnder).firstOrNull { it.tag() == "phone-request-allow" }?.config?.getOrNull(SemanticsActions.OnClick)?.action }
        ActivityScenario.launch(ComponentActivity::class.java).use { host ->
            try {
                host.onActivity { it.setContent { NativeLocalization("en") { MaterialTheme { HermesPhoneApproval(card) } } } }
                waitForDetail("the card in the app", 10_000, ::screenInFront) { allow() != null }
                Thread.sleep(3_000)
                assertTrue("The talk is still on hold", calls.value.active && calls.value.held)
                val tap = requireNotNull(allow())
                assertTrue("Allow takes the tap", main { tap() })
                tapped()
            } finally {
                // The page closes once the main thread rests; the small window of a talk that runs can keep it drawing.
                calls.value = CallState()
                main { service.restoreWindow() }
            }
        }
    }

    /** Row 497: he answers a phone call during a talk. The held talk's overlay covered the phone app's own Mute and End call. A press shows it again, with his words. */
    @Test(timeout = 180_000) fun aHeldTalkLeavesTheScreenAndGoesOn() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        main { controller().draft = TextFieldValue(unsent) }
        calls.value = calls.value.copy(held = true)
        assertItStepsAside(ends)
        summon()
        assertTheTalkGoesOn(ends)
        assertTrue("His unsent words are back", showsUnsent())
    }

    /**
     * The talk's own call service, signed in to a made-up Hermes, without microphone or provider. Android's part of the call is made up: it says yes each time
     * the talk asks to go on, counted for [test], which also gets Android's hold, and no while [refuses]. With [real] the talk is a call of Android's, which
     * holds it by itself.
     */
    private fun withCallService(calls: MutableStateFlow<CallState>, real: Boolean = false, refuses: () -> Boolean = { false }, test: (hold: (Boolean) -> Unit, takenUp: AtomicInteger) -> Unit) {
        val origin = "https://held-talk.example.com"
        val client = BeaconClient(AuthContext(origin, emptyList(), "synthetic-owner", "default", backend = "hermes-dashboard", nativeProvider = "fixture",
            bearer = NativeBearerRecord("synthetic-access", "synthetic-refresh", 4_000_000_000L, origin, "synthetic-owner", "default", "fixture")), null, persistContext = false,
            configureHttp = { http -> http.addInterceptor { chain -> throw IOException("Nothing leaves the phone: ${chain.request().url}") } })
        val takenUp = AtomicInteger()
        val android = Proxy.newProxyInstance(CallControlScope::class.java.classLoader, arrayOf(CallControlScope::class.java)) { _, method, _ ->
            check(method.name == "setActive") { "Not asked for here: ${method.name}" }
            if (refuses()) CallControlResult.Error(CallException.ERROR_UNKNOWN) else { takenUp.incrementAndGet(); CallControlResult.Success() }
        }
        val over = CompletableDeferred<Unit>()
        val service = BeaconCallService()
        fun field(name: String, type: Class<*> = BeaconCallService::class.java) = type.getDeclaredField(name).apply { isAccessible = true }
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply { isAccessible = true }.invoke(service, app)
        field("mApplication", Service::class.java).set(service, app)
        field("mClassName", Service::class.java).set(service, BeaconCallService::class.java.name)
        field("mActivityManager", Service::class.java).let { manager ->
            manager.set(service, Proxy.newProxyInstance(manager.type.classLoader, arrayOf(manager.type)) { _, method, _ ->
                check(method.name in setOf("setServiceForeground", "getForegroundServiceType", "stopServiceToken")) { "Unexpected platform service operation: ${method.name}" }
                // Not in the foreground: its notice is not posted.
                when (method.name) { "getForegroundServiceType" -> 0; "stopServiceToken" -> true; else -> null }
            })
        }
        field("spec").set(service, CallSpec(client, json("call_id" to calls.value.callId)))
        field("control").set(service, android)
        // The app before these cases, which has to fail them, knows only "hold" and watches nothing.
        fun method(name: String, vararg types: Class<*>?) = runCatching { BeaconCallService::class.java.getDeclaredMethod(name, *types).apply { isAccessible = true } }.getOrNull()
        val hold = method("androidHolds", Boolean::class.javaPrimitiveType) ?: requireNotNull(method("hold", Boolean::class.javaPrimitiveType))
        fun watch() { method("watchCalls")?.invoke(service) }
        val account = app.calls.ownerScope
        try {
            app.auth.write(client.auth)
            app.calls.ownerScope = client.scope
            app.calls.service = service
            calls.value = calls.value.copy(conversationScope = client.scope.session("held-chat"))
            if (real) {
                val up = CompletableDeferred<Unit>()
                CoroutineScope(Dispatchers.Default).launch {
                    service.noteHisMute()
                    CallsManager(app).apply { registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }.addCall(CallAttributesCompat("Beacon", Uri.parse("hermes:beacon"),
                        CallAttributesCompat.DIRECTION_OUTGOING), {}, {}, { hold.invoke(service, false) }, { hold.invoke(service, true) }) {
                        val call = this
                        field("control").set(service, object : CallControlScope by call {
                            override suspend fun setActive() = call.setActive().also { if (it is CallControlResult.Success) takenUp.incrementAndGet() }
                        })
                        watch()
                        launch { isMuted.collect { service.onAndroidMute(it) } }
                        launch { if (call.setActive() is CallControlResult.Success) up.complete(Unit); over.await(); disconnect(DisconnectCause(DisconnectCause.LOCAL)) }
                    }
                }
                waitFor("the talk to be a call of Android's", 10_000) { up.isCompleted }
            } else watch()
            test({ hold.invoke(service, it) }, takenUp)
        } finally {
            over.complete(Unit)
            main { service.restoreWindow() }
            app.calls.service = null
            app.calls.ownerScope = account
            app.auth.clear(origin)
            (field("scope").get(service) as CoroutineScope).cancel()
            (field("mediaThread").get(service) as android.os.HandlerThread).quit()
            client.closeNative()
        }
    }

    /**
     * A real phone call, taken by the emulator's modem; no network does. The modem takes digits only: it refused a number with a plus, and that call was over
     * after two seconds. So the call has to be there at the start and until [test] hangs up or ends.
     */
    private fun inAPhoneCall(test: (hangUp: () -> Unit) -> Unit) {
        assumeTrue("Never on a real phone", Build.HARDWARE == "ranchu")
        shell("pm grant $pkg ${Manifest.permission.CALL_PHONE}")
        val audio = requireNotNull(app.getSystemService(AudioManager::class.java))
        var hungUp = false
        fun runs(at: String) = assertEquals("The phone call runs $at: ${screenInFront()}", AudioManager.MODE_IN_CALL, audio.mode)
        fun end() {
            shell("input keyevent KEYCODE_ENDCALL")
            waitForDetail("the phone call to end", 15_000, { "mode=${audio.mode} ${screenInFront()}" }) { audio.mode != AudioManager.MODE_IN_CALL }
        }
        try {
            assertTrue("Android takes the call", IntentActionsBackend(app).dial("2025550100", direct = true))
            waitForDetail("the phone call", 20_000, { "mode=${audio.mode} ${screenInFront()}" }) { audio.mode == AudioManager.MODE_IN_CALL }
            Thread.sleep(4_000)
            runs("four seconds later")
            test { runs("until it is hung up"); hungUp = true; end() }
            if (!hungUp) runs("to the end")
        } finally {
            audio.isMicrophoneMute = false
            if (audio.mode == AudioManager.MODE_IN_CALL) end()
        }
    }

    /**
     * Row 497: his phone call was over and the talk stayed on hold for good. On the unlocked phone it goes on by itself, and it hears him: the Mute of his phone
     * call stayed on under a talk that said "Listening".
     */
    @Test(timeout = 240_000) fun afterHisPhoneCallAHeldTalkGoesOnOnTheUnlockedPhone() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        val audio = app.getSystemService(AudioManager::class.java)
        withCallService(calls) { hold, takenUp ->
            inAPhoneCall { hangUp ->
                hold(true)
                assertItStepsAside(ends)
                audio.isMicrophoneMute = true
                Thread.sleep(3_000)
                assertTrue("On hold for as long as the phone call runs", calls.value.held)
                assertEquals("Nothing asked of Android", 0, takenUp.get())
                hangUp()
                Thread.sleep(4_000)
                assertTrue("In its first minute it stays on hold", calls.value.held)
                // Telecom takes his Mute off by itself within 2 s of the hang-up, or leaves it on: this case is about the one left on.
                audio.isMicrophoneMute = true
                heldFor(TalkBesideCalls.FIRST_MILLIS)
                waitForDetail("the talk to go on", 8_000, { "${calls.value} ${screenInFront()}" }) { !calls.value.held }
                assertEquals("Android was asked once", 1, takenUp.get())
                assertTrue("The talk runs", calls.value.active)
                assertEquals("Nobody ended it", ends, app.calls.ends)
                assertFalse("It hears him", audio.isMicrophoneMute)
            }
        }
    }

    /** Row 497: on the locked phone the microphone does not open by itself. The talk stays on hold until his press, which left it on hold for good. */
    @Test(timeout = 240_000) fun afterHisPhoneCallAHeldTalkWaitsForHisPressOnTheLockedPhone() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        val lockDisabled = shell("locksettings get-disabled")
        try {
            shell("locksettings set-disabled false")
            withCallService(calls) { hold, takenUp ->
                inAPhoneCall { hangUp ->
                    hold(true)
                    assertItStepsAside(ends)
                    shell("input keyevent KEYCODE_SLEEP"); Thread.sleep(1_500)
                    hangUp()
                    wakeToTheLockScreen()
                    Thread.sleep(4_000)
                    assertTrue("It stays on hold", calls.value.held)
                    assertEquals("Nothing asked of Android", 0, takenUp.get())
                    heldFor(TalkBesideCalls.FIRST_MILLIS)
                    summon()
                    waitForDetail("his press to take it up", 5_000, { "${calls.value} ${overlayState()}" }) { !calls.value.held }
                    assertEquals("Android was asked once", 1, takenUp.get())
                    assertTrue("The phone is still locked", phoneLocked())
                    assertTheTalkGoesOn(ends)
                }
            }
        } finally {
            shell("wm dismiss-keyguard")
            if (lockDisabled == "true") shell("locksettings set-disabled true")
        }
    }

    /** Row 497: a held talk offered Mute, which changes nothing there. In its place stands Resume: his own word, over his running phone call too, muted or not. */
    @Test(timeout = 240_000) fun resumeTakesAHeldTalkUpOverHisPhoneCallToo() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        withCallService(calls) { hold, takenUp ->
            val service = requireNotNull(app.calls.service)
            fun buttons() = (BeaconCallService::class.java.getDeclaredMethod("notification", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                .invoke(service, false) as Notification).actions.associate { "${it.title}" to (Build.VERSION.SDK_INT >= 31 && it.isAuthenticationRequired) }
            assertEquals("Mute on the notice, for the locked phone too", false, buttons()["Mute"])
            inAPhoneCall {
                hold(true)
                assertItStepsAside(ends)
                assertFalse("Nothing to mute: ${buttons()}", "Mute" in buttons())
                assertEquals("On the locked phone Android asks for the unlock first", Build.VERSION.SDK_INT >= 31, buttons()["Resume"])
                val audio = app.getSystemService(AudioManager::class.java)
                audio.isMicrophoneMute = true
                app.calls.mute()
                waitForDetail("the talk to go on", 5_000, { "${calls.value} ${screenInFront()}" }) { !calls.value.held }
                assertEquals("Android was asked once", 1, takenUp.get())
                assertFalse("His microphone is on", calls.value.muted || audio.isMicrophoneMute)
                hold(true)
                assertEquals("Back in his phone call its Mute is on again", Build.VERSION.SDK_INT >= 36, audio.isMicrophoneMute)
                assertFalse("And the talk is not muted by it", calls.value.muted)
                audio.isMicrophoneMute = false
                // What the notice and the small window send.
                val resume = Intent(app, BeaconCallService::class.java).setAction(BeaconCallService.RESUME).putExtra(BeaconCallService.EXTRA_CALL_ID, calls.value.callId)
                main { service.onStartCommand(resume, 0, 1) }
                waitForDetail("the talk to go on again", 5_000, { "${calls.value} ${screenInFront()}" }) { !calls.value.held }
                main { service.onStartCommand(resume, 0, 2) }
                assertFalse("Pressed once more it mutes nothing", calls.value.muted)
                assertEquals("Nobody ended it", ends, app.calls.ends)
                hold(true)
                assertFalse("He had taken that Mute off himself", audio.isMicrophoneMute)
                audio.isMicrophoneMute = true
                app.calls.mute()
                waitForDetail("the talk to go on a third time", 5_000, { "${calls.value} ${screenInFront()}" }) { !calls.value.held }
                assertFalse("It hears him", audio.isMicrophoneMute)
                app.calls.hangup()
                assertTrue("The talk is over, and his phone call muted again", audio.isMicrophoneMute)
            }
        }
    }

    /**
     * Row 497: he left his muted phone call for the talk and went back to it, and it heard him: Android has one Mute for the whole phone, and the talk had taken it
     * off. Here Android holds the talk by itself, as he presses Resume in the phone app. Afterwards the talk hears him again.
     */
    @Test(timeout = 240_000) fun hisMutedPhoneCallIsMutedAgainWhenHeGoesBackToIt() = inTheOverlay(CallState()) { calls ->
        assumeTrue("The phone app's page as on Android 16", Build.VERSION.SDK_INT >= 36)
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        val audio = app.getSystemService(AudioManager::class.java)
        withCallService(calls, real = true) { _, _ ->
            inAPhoneCall { hangUp ->
                assertItStepsAside(ends)
                tapInThePhoneApp("Mute")
                waitFor("his Mute", 5_000) { audio.isMicrophoneMute }
                app.calls.mute()
                waitForDetail("the talk to go on", 8_000, { "${calls.value} ${screenInFront()}" }) { !calls.value.held }
                assertFalse("It hears him", audio.isMicrophoneMute)
                tapInThePhoneApp("Show more")
                tapInThePhoneApp("Resume call")
                waitForDetail("his phone call to run again", 10_000, { "${calls.value} ${screenInFront()}" }) { calls.value.held }
                Thread.sleep(3_000)
                capture("497-back-in-his-muted-call", dir = pictures)
                assertTrue("It is muted, as he left it", audio.isMicrophoneMute)
                assertFalse("The talk is not", calls.value.muted)
                hangUp()
                heldFor(TalkBesideCalls.FIRST_MILLIS)
                waitForDetail("the talk to go on by itself", 8_000, { "${calls.value} ${screenInFront()}" }) { !calls.value.held }
                assertFalse("It hears him again", audio.isMicrophoneMute)
            }
        }
    }

    /** Row 497: he mutes his phone call and then begins the talk. It begins muted by that Mute, and his Unmute there left the phone call open afterwards. */
    @Test(timeout = 240_000) fun hisPhoneCallMutedBeforeTheTalkIsMutedAgainAfterIt() = inTheOverlay(CallState()) { calls ->
        assumeTrue("The phone app's page as on Android 16", Build.VERSION.SDK_INT >= 36)
        waitForTheSignInLine()
        main { requireNotNull(session()).hide() }
        waitFor("the overlay to be gone", 5_000) { !overlayShown() }
        val audio = app.getSystemService(AudioManager::class.java)
        inAPhoneCall { hangUp ->
            tapInThePhoneApp("Mute")
            waitFor("his Mute", 5_000) { audio.isMicrophoneMute }
            calls.value = CallState(active = true, state = "listening", callId = "beside-his-call", startedAt = System.currentTimeMillis())
            withCallService(calls, real = true) { _, _ ->
                Thread.sleep(2_000)
                assertTrue("Android keeps his Mute for the talk, or there is nothing to give back", audio.isMicrophoneMute)
                assertTrue("The talk begins muted: ${calls.value}", calls.value.muted)
                app.calls.mute()
                waitForDetail("the talk to hear him", 5_000, { "${calls.value}" }) { !calls.value.muted && !audio.isMicrophoneMute }
                Thread.sleep(2_000)
                app.calls.hangup()
            }
            tapInThePhoneApp("Show more")
            tapInThePhoneApp("Resume call")
            waitForDetail("his phone call to run again", 10_000, { "mode=${audio.mode} ${screenInFront()}" }) { audio.mode == AudioManager.MODE_IN_CALL }
            Thread.sleep(3_000)
            capture("497-muted-before-the-talk", dir = pictures)
            assertTrue("It is muted, as he left it", audio.isMicrophoneMute)
            hangUp()
        }
    }

    /** Row 497: his muted phone call is over, and a meeting holds the talk. Android names no phone call on hold, so the Mute comes back for it; the meeting must hear him. */
    @Test(timeout = 180_000) fun aMeetingAfterHisMutedPhoneCallHearsHim() = inTheOverlay(CallState()) { calls ->
        assumeTrue("Run with --grant-mic", app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        waitForTheSignInLine()
        ownTalk(calls)
        val audio = app.getSystemService(AudioManager::class.java)
        withCallService(calls) { hold, _ ->
            inAPhoneCall { hangUp ->
                hold(true)
                audio.isMicrophoneMute = true
                app.calls.mute()
                waitForDetail("the talk to go on", 5_000, { "${calls.value} ${screenInFront()}" }) { !calls.value.held }
                hangUp()
                val meeting = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 32_000)
                try {
                    meeting.startRecording()
                    hold(true)
                    waitForDetail("the meeting to hear him", 5_000, { "mode=${audio.mode} ${calls.value}" }) { !audio.isMicrophoneMute }
                    Thread.sleep(3_000)
                    assertFalse("And it stays so", audio.isMicrophoneMute)
                    assertTrue("The talk is on hold", calls.value.held)
                } finally { meeting.release() }
            }
        }
    }

    /** Puts the start of the running hold back, so that no case waits out its minutes, and waits for the talk's ten looks, one a second. */
    private fun heldFor(millis: Long) {
        BeaconCallService::class.java.getDeclaredField("heldSince").apply { isAccessible = true }.set(app.calls.service, SystemClock.elapsedRealtime() - millis)
        Thread.sleep(11_000)
    }

    /** The app's floating call window. */
    private fun floats() = shell("dumpsys window windows").split("Window #").any { "ty=APPLICATION_OVERLAY" in it && pkg in it }

    /**
     * Row 497: another app's call has Beacon's own sound mode, and Android's holding need not know it. He unlocked his phone during one, and two seconds later Beacon
     * took it up beside him. A press only shows the held talk, for as long as the other app listens or, while he is muted there, plays its call. Beacon's own
     * microphone and sound, real ones here, are no call. Resume beside a call muted by Android's own switch opens no microphone there: the talk goes on muted.
     */
    @Test(timeout = 180_000) fun anotherAppsCallHoldsTheTalkForAsLongAsItListens() = inTheOverlay(CallState()) { calls ->
        assumeTrue("Run with --grant-mic", app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        val audio = app.getSystemService(AudioManager::class.java)
        withCallService(calls) { _, takenUp ->
            val own = NativePcm(CoroutineScope(Dispatchers.Default), { _, _ -> }, { _, _ -> }, {}, { _, _ -> })
            val other = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 32_000)
            val theirs = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()).build()
            try {
                BeaconCallService::class.java.getDeclaredField("pcm").apply { isAccessible = true }.set(app.calls.service, own)
                own.start(app)
                Thread.sleep(11_000)
                assertTrue("Beacon's microphone records", audio.activeRecordingConfigurations.any { it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION })
                assertFalse("And is no call", calls.value.held)
                other.startRecording()
                theirs.play()
                waitForDetail("the talk to go on hold", 5_000, { "${calls.value}" }) { calls.value.held }
                assertItStepsAside(ends)
                Thread.sleep(5_000)
                assertTrue("On hold for as long as the other app listens", calls.value.held)
                summon()
                waitForDetail("Resume in the overlay", 10_000, { "${shownTexts()} ${overlayState()}" }) { hasTag("assist-live-resume") }
                Thread.sleep(2_000)
                assertTrue("His press only shows it", calls.value.held)
                assertEquals("Nothing asked of Android", 0, takenUp.get())
                other.stop()
                heldFor(TalkBesideCalls.FIRST_MILLIS)
                assertTrue("Muted in the other app's call", calls.value.held)
                theirs.stop()
                waitForDetail("the talk to go on", 15_000, { "${calls.value}" }) { !calls.value.held }
                assertEquals("Android never held it, so it is not asked", 0, takenUp.get())
                assertTheTalkGoesOn(ends)
                assertFalse("Resume goes with the hold", hasTag("assist-live-resume"))
                other.startRecording()
                waitForDetail("the talk to go on hold again", 5_000, { "${calls.value}" }) { calls.value.held }
                audio.isMicrophoneMute = true
                app.calls.mute()
                waitForDetail("Resume beside the call", 5_000, { "${calls.value}" }) { !calls.value.held }
                app.calls.mute()
                assertTrue("Muted, for as long as that call runs", calls.value.muted && audio.isMicrophoneMute)
                other.stop()
                Thread.sleep(1_000)
                app.calls.mute()
                assertFalse("Unmute afterwards opens the microphone", calls.value.muted || audio.isMicrophoneMute)
            } finally { audio.isMicrophoneMute = false; other.release(); theirs.release(); runBlocking { own.close() } }
        }
    }

    /** Row 497: during his phone call the press showed "Call on hold" and nothing to tap there; and where Android refused, Resume said nothing. */
    @Test(timeout = 240_000) fun resumeInTheOverlayTakesAHeldTalkUpOrSaysThatItCannot() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        val refuses = AtomicBoolean(true)
        val before = AtomicReference<() -> Unit>({})
        withCallService(calls, refuses = { before.get()(); refuses.get() }) { hold, takenUp ->
            inAPhoneCall {
                hold(true)
                assertItStepsAside(ends)
                summon()
                waitForDetail("Resume in the overlay", 10_000, { "${shownTexts()} ${overlayState()}" }) { hasTag("assist-live-resume") }
                Thread.sleep(2_000)
                assertTrue("His press only shows it", calls.value.held)
                capture("497-resume-in-the-overlay", dir = pictures)
                assertTrue("Resume takes the tap", clickTag("assist-live-resume"))
                waitForDetail("why it does not go on", 5_000, { "${calls.value} ${shownTexts()}" }) { calls.value.error.isNotBlank() && calls.value.error in shownTexts() }
                assertTrue("Still on hold", calls.value.held)
                capture("497-resume-refused", dir = pictures)
                // Android lets it go on, and its answer to the tap is still no: a talk that runs carries no such line.
                before.set { hold(false) }
                assertTrue("Resume takes the tap", clickTag("assist-live-resume"))
                waitForDetail("the talk to go on by Android's word", 5_000, { "${calls.value}" }) { !calls.value.held }
                Thread.sleep(1_000)
                assertEquals("", calls.value.error)
                before.set {}
                // Each hold hides the overlay as it begins; his press brings it back.
                hold(true)
                assertItStepsAside(ends)
                summon()
                waitForDetail("Resume once more", 10_000, { "${shownTexts()} ${overlayState()}" }) { hasTag("assist-live-resume") }
                refuses.set(false)
                assertTrue("Resume takes the next tap", clickTag("assist-live-resume"))
                waitForDetail("the talk to go on", 5_000, { "${calls.value}" }) { !calls.value.held }
                assertEquals("Android said yes once", 1, takenUp.get())
                assertEquals("The line goes with it", "", calls.value.error)
                // A hold within the same moment would look to the overlay as if the talk had never gone on.
                waitForDetail("the overlay to show it", 5_000, { "${shownTexts()} ${overlayState()}" }) { !hasTag("assist-live-resume") }
                assertEquals("Nobody ended it", ends, app.calls.ends)

                // Refused once more, and he ends it: the line says nothing about a talk that is over.
                refuses.set(true)
                hold(true)
                assertItStepsAside(ends)
                summon()
                waitForDetail("Resume again", 10_000, { "${shownTexts()} ${overlayState()}" }) { hasTag("assist-live-resume") }
                assertTrue("Resume takes the tap", clickTag("assist-live-resume"))
                waitForDetail("why it does not go on", 5_000, { "${calls.value}" }) { calls.value.error.isNotBlank() }
                app.calls.hangup()
                waitForDetail("the talk to end", 5_000, { "${calls.value}" }) { !calls.value.active }
                assertEquals("The line goes with the talk", "", calls.value.error)
            }
        }
    }

    /** Row 497: a call rang while the talk was still connecting and no service had it yet. It came up with an open microphone under the ringing page. */
    @Test(timeout = 180_000) fun aPageOverATalkThatStillConnectsEndsIt() = inTheOverlay(CallState()) { calls ->
        assumeTrue("Android 13 says so", Build.VERSION.SDK_INT >= 33)
        waitForTheSignInLine()
        ownTalk(calls)
        calls.value = calls.value.copy(state = "connecting")
        val ends = app.calls.ends
        withPin {
            wakeToTheLockScreen("KEYCODE_POWER")
            waitForDetail("the overlay on the lock screen", 10_000, { overlayState() }) { overlayShown() }
            assertTrue("It connects", calls.value.active)
            shell("am start -a com.android.phone.EmergencyDialer.DIAL")
            waitFor("the emergency dialer", 10_000) { "EmergencyDialer" in screenInFront() }
            waitForDetail("the overlay to step aside", 10_000, { "${screenInFront()} ${overlayState()}" }) { !overlayShown() }
            waitForDetail("the talk to end", 5_000, { "${calls.value}" }) { !calls.value.active }
            assertEquals("Ended once", ends + 1, app.calls.ends)
            shell("input keyevent KEYCODE_BACK")
        }
    }

    /** Row 497: as the overlay made room for the phone app, the floating call window came up over it with a Mute and an End of its own. It is back with the talk. */
    @Test(timeout = 180_000) fun nothingOfAHeldTalkFloatsOverThePhoneApp() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        val allowed = "allow" in shell("appops get $pkg SYSTEM_ALERT_WINDOW")
        shell("appops set $pkg SYSTEM_ALERT_WINDOW allow")
        try {
            withCallService(calls) { hold, _ ->
                hold(true)
                assertItStepsAside(ends)
                Thread.sleep(3_000)
                assertFalse("Nothing floats over the phone app", floats())
                hold(false)
                waitForDetail("the floating window, back with the talk", 8_000, { "${calls.value} ${screenInFront()}" }) { floats() }
            }
        } finally { if (!allowed) shell("appops set $pkg SYSTEM_ALERT_WINDOW default") }
    }

    /** Row 497: on the unlocked phone a call that rings is a banner. It was in clear sight through the overlay and took no tap. Beside Beacon a tap still does nothing. */
    @Test(timeout = 180_000) fun aBannerOverATalkTakesItsTap() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        ownTalk(calls)
        val ends = app.calls.ends
        val taps = AtomicInteger()
        val tapped = object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) { taps.incrementAndGet() } }
        val action = "$pkg.BANNER_TAPPED"
        val channel = "calls-497-banner"
        val notices = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val screen = app.resources.displayMetrics
        ContextCompat.registerReceiver(app, tapped, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            shell("input tap ${screen.widthPixels / 2} ${screen.heightPixels * 2 / 5}")
            assertTheTalkGoesOn(ends)
            assertTrue("Nothing opened under it: ${screenInFront()}", "launcher" in screenInFront().lowercase())
            notices.createNotificationChannel(NotificationChannel(channel, "Banner", NotificationManager.IMPORTANCE_HIGH))
            // Android shows a banner for a few seconds only: a slow phone gets another one.
            repeat(3) { time ->
                if (taps.get() > 0) return@repeat
                notices.notify(4970 + time, Notification.Builder(app, channel).setSmallIcon(android.R.drawable.sym_call_incoming).setContentTitle("555-0100").setContentText("Incoming call").setAutoCancel(true)
                    .setContentIntent(PendingIntent.getBroadcast(app, 0, Intent(action).setPackage(pkg), PendingIntent.FLAG_IMMUTABLE)).build())
                Thread.sleep(1_000)
                shell("input tap ${screen.widthPixels / 2} ${(75 * screen.density).toInt()}")
                Thread.sleep(1_000)
            }
            assertEquals("The banner takes his tap", 1, taps.get())
            assertTheTalkGoesOn(ends)
        } finally {
            app.unregisterReceiver(tapped)
            repeat(3) { notices.cancel(4970 + it) }
            notices.deleteNotificationChannel(channel)
        }
    }

    /** Beacon's own screen under the overlay stops as the phone locks. The talk still has a window, so an answer on its card counts. */
    @Test(timeout = 180_000) fun aTalkKeepsItsWindowWithBeaconUnderTheOverlay() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        shell("am start -W -n $pkg/${BeaconActivity::class.java.name}")
        waitFor("Beacon under the overlay", 20_000) { beaconInFront() }
        ownTalk(calls)
        lockedUnderTheOverlay {
            assertFalse("Beacon's own screen has stopped", beaconInFront())
            assertTrue("The overlay shows the call", app.calls.uiVisible)
        }
    }

    private fun keyboardByFinger() {
        waitForTheSignInLine()
        tap("assist-field")
        waitFor("the keyboard", 15_000) { keyboard() > 0 }
        // Its height is known as it begins to rise, and for that moment Back is still the overlay's.
        Thread.sleep(1_000)
    }

    /** He left the overlay with the keyboard up and opened it again: his first Back went to the keyboard that was no longer there. Over an open one Back takes it first. */
    @Test(timeout = 180_000) fun oneBackClosesTheOverlayAfterOneHeLeftWithTheKeyboardUp() = withSetting("secure show_ime_with_hard_keyboard", "1") {
        inTheOverlay(CallState()) {
            val beside = main { requireNotNull(session()?.window?.window?.decorView).let { "${it.width / 2} ${it.height / 6}" } }
            val ways = listOf<Pair<String, () -> Unit>>("a tap beside it" to { shell("input tap $beside") }, "HOME" to { shell("input keyevent KEYCODE_HOME") },
                "a page that Beacon opens" to { main { requireNotNull(session()).hide() } })
            for ((way, leave) in ways) {
                keyboardByFinger()
                leave()
                waitForDetail("the overlay to close by $way", 6_000, { overlayState() }) { controller().state.phase == OverlayPhase.Hidden }
                summon()
                waitForTheSignInLine()
                assertEquals("The keyboard at the next press", 0, keyboard())
                dismissWithBack("one Back to close the overlay, left before by $way")
                summon()
            }
            keyboardByFinger()
            shell("input keyevent KEYCODE_BACK")
            waitFor("the keyboard to close", 6_000) { keyboard() == 0 }
            Thread.sleep(1_000)
            assertEquals("Back with an open keyboard leaves the overlay", OverlayPhase.Open, controller().state.phase)
            dismissWithBack()
        }
    }

    /** A keyboard he opened with a finger is not there at the next press, nor after a lock: one Back closes the overlay. */
    @Test(timeout = 180_000) fun aKeyboardFromTheLastShowIsNotThereInTheNext() = withSetting("secure show_ime_with_hard_keyboard", "1") {
        inTheOverlay(CallState()) {
            keyboardByFinger()
            main { controller().dismiss() }
            waitFor("the overlay to close", 6_000) { controller().state.phase == OverlayPhase.Hidden }
            summon()
            Thread.sleep(2_000)
            assertEquals("The keyboard at the next press", 0, keyboard())
            keyboardByFinger()
            lockedUnderTheOverlay { }
            Thread.sleep(2_000)
            assertEquals("The keyboard after the unlock", 0, keyboard())
            dismissWithBack()
        }
    }

    /** Row 497: a question that did not reach Hermes goes back in the text box, on a locked phone only after the unlock, and before what he typed since. */
    @Test(timeout = 180_000) fun aQuestionThatDidNotGoOutWaitsForTheUnlock() = inTheOverlay(CallState()) { calls ->
        waitForTheSignInLine()
        stage { reduce(it, OverlayEvent.Asked(unsent, false)) }
        main { controller().draft = TextFieldValue("And the second one") }
        lockedUnderTheOverlay {
            main { AssistOverlayController::class.java.getDeclaredMethod("notSent").apply { isAccessible = true }.invoke(controller()) }
            talks(calls)
            assertFalse("His words are on the lock screen: ${shownTexts()}", showsUnsent() || shownTexts().any { "second one" in it })
        }
        waitForDetail("both after the unlock", 5_000, { "${shownTexts()}" }) { hasTag("assist-send") && "$unsent\nAnd the second one" in shownTexts() }
    }

    /** "Couldn't send": Try again sends what stands in the field, his correction or his new words too. Beacon's chat is held by another turn, so nothing leaves. */
    @Test(timeout = 180_000) fun tryAgainSendsWhatStandsInTheField() = signedInToHermes { vm, _ ->
        main { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "another-turn") }
        fun failed(typed: String) {
            stage { reduce(it, OverlayEvent.Asked("What is next today?", false)) }
            main {
                controller().draft = TextFieldValue(typed)
                AssistOverlayController::class.java.getDeclaredMethod("notSent").apply { isAccessible = true }.invoke(controller())
            }
        }
        fun sent() = main { controller().retry(); controller().state.ask?.question to controller().draft.text }
        failed("")
        main { controller().draft = TextFieldValue("What is next tomorrow?") }
        assertEquals("his correction goes, and the field is empty", "What is next tomorrow?" to "", sent())
        failed("And tomorrow?")
        assertEquals("both go, the question first", "What is next today?\nAnd tomorrow?" to "", sent())
        failed("")
        assertEquals("untouched, the question goes", "What is next today?" to "", sent())
    }

    /**
     * The overlay's model read Beacon's message box at an earlier press: half a message and a file. Since then the app has saved a whole message and another
     * file there. [test] presses, asks and closes; the saved box, which the next start of Beacon shows, is the newer one at the end.
     */
    private fun besideHisDraft(test: (BeaconViewModel) -> Unit) = signedInToHermes(canonical = true) { vm, _ ->
        val chat = synthetic.scope.session("chat-a")
        val (older, newer) = listOf("older.txt", "newer.txt").map { name ->
            val note = File(app.cacheDir, name).apply { writeText("Synthetic note") }
            ChatAttachmentStore.picked(note, name, "text/plain", chat, null).also { ChatAttachmentStore.adopt(note, it.getString("id"), chat) }
        }
        try {
            main {
                vm.stateFlowNamed<List<JSONObject>>("_attachments").value = listOf(older)
                vm.stateFlowNamed<TextFieldValue>("_composer").value = TextFieldValue("Half a message")
            }
            runBlocking { app.cache.checkpointBoxes(listOf(chat to Draft("A whole message", attachments = listOf(newer)))) }
            test(vm)
            val box = savedBox()
            assertEquals("His saved message and file", "A whole message" to listOf("newer.txt"), box.text to box.attachments.map { it.getString("name") })
            assertNotNull("The file itself", ChatAttachmentStore.file(newer, chat))
        } finally {
            main { controller().closeCard() }
            ChatAttachmentStore.deleteAll(listOf(older, newer))
            runBlocking {
                listOf("pending", "draft", "session", "running-turn", "live-turn", "live:chat-a", "live:runtime-chat-a").forEach { app.cache.delete(chat, it) }
                listOf(OFFLINE_OUTBOX_KIND, QUEUED_OUTBOX_KIND).forEach { app.cache.delete(synthetic.scope, it) }
            }
        }
    }
    private fun savedBox() = Draft.decodeStored(requireNotNull(runBlocking { app.cache.read(synthetic.scope.session("chat-a"), "draft") }))
    /** The words Hermes was asked, and what was staged for them. */
    private fun asked() = synthetic.requests.filter { it.optString("method") == "prompt.submit" }.map { it.getJSONObject("params").getString("text") }
    private fun staged() = synthetic.requests.map { it.optString("method") }.filter { it == "file.attach" || it.startsWith("image.attach") }
    private fun send(words: String, screen: Boolean = false) = main {
        if (screen) { controller().screenshot(Bitmap.createBitmap(40, 80, Bitmap.Config.ARGB_8888)); controller().attach() }
        controller().draft = TextFieldValue(words)
        controller().ask()
    }
    private fun waitForHermesToBeAsked() = waitForDetail("Hermes to get the question", 30_000, { "${asked()} ${staged()} ${overlayState()}" }) { asked().isNotEmpty() }

    /** Every close of the overlay put the box it had read earlier over the saved one. */
    @Test(timeout = 180_000) fun closingTheOverlayLeavesHisSavedMessageAndFile() = besideHisDraft {
        dismissWithBack()
        Thread.sleep(2_000)
    }

    @Test(timeout = 180_000) fun aQuestionWithoutAConnectionOnlyAddsItsRowToHisSavedMessage() = besideHisDraft { vm ->
        fun field(name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
        runBlocking { app.auth.persist(synthetic.client.auth) }
        try {
            main {
                field("cachedOwnerAdmission").set(vm, app.auth.read(synthetic.scope.origin).signInAdmission)
                field("client").set(vm, null)
            }
            send("What is next today?")
            waitForDetail("the question to wait in the queue", 20_000, { overlayState() }) { controller().state.line == OverlayLine.Queued }
            assertEquals("The waiting question", listOf("What is next today?"), savedBox().queued.map { it.text })
        } finally {
            main { field("cachedOwnerAdmission").set(vm, null) }
            runBlocking { app.auth.remove(synthetic.scope.origin) }
        }
    }

    /** The file went to Hermes with a question that showed none, and was gone from his message. */
    @Test(timeout = 180_000) fun aQuestionTakesNoFileFromBeaconsBox() = besideHisDraft {
        send("What is next today?")
        waitForHermesToBeAsked()
        assertEquals("The question alone", listOf("What is next today?") to emptyList<String>(), asked() to staged())
    }

    @Test(timeout = 180_000) fun aQuestionWithTheScreenTakesThePictureAlone() = besideHisDraft {
        send("What is this?", screen = true)
        waitForHermesToBeAsked()
        assertEquals("The picture alone", 1 to listOf("image.attach_bytes"), asked().size to staged())
        assertFalse("The screen went with its question", main { controller().screenAttached })
    }

    /** Hermes refuses the question's screen: Try again sent the words without it. */
    @Test(timeout = 180_000) fun aRefusedQuestionKeepsItsScreenForTryAgain() = besideHisDraft { vm ->
        fun field() = main { controller().draft.text to controller().screenAttached }
        synthetic.stagedImageMime = { "image/jpeg" }
        fun refused(times: Int, ask: () -> Unit) {
            ask()
            waitForDetail("refusal $times", 30_000, { "${asked()} ${staged()} ${overlayState()}" }) { staged().size == times && controller().state.ask?.failed == true }
            assertEquals("Back in the field with its screen", "What is this?" to true, field())
        }
        refused(1) { send("What is this?", screen = true) }
        refused(2) { main { controller().retry() } }
        assertEquals("Never the words alone", emptyList<String>(), asked())
        // It answers after all: the question leaves the field, and its screen with it.
        main { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "late", liveText = "It is a map.") }
        waitFor("the late answer", 5_000) { controller().state.ask?.failed == false }
        assertEquals("" to false, field())
    }

    /** A second Send, or words he says, while the first question still waits for Beacon's chat: the first was nowhere any more. */
    @Test(timeout = 180_000) fun aSecondSendLeavesTheFirstQuestionOnItsWay() = besideHisDraft { vm ->
        main { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "another-turn") }
        send("What is next today?")
        send("And tomorrow?", screen = true)
        main {
            controller().retry()
            AssistOverlayController::class.java.getDeclaredMethod("dictationEvent", DictationEvent::class.java).apply { isAccessible = true }.invoke(controller(), DictationEvent.Done("At noon"))
            vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "")
        }
        waitForHermesToBeAsked()
        Thread.sleep(3_000)
        assertEquals("The first question, once, without the second one's screen", listOf("What is next today?") to emptyList<String>(), asked() to staged())
        assertEquals("The second stands in the field with its screen", "And tomorrow? At noon" to true, main { controller().draft.text to controller().screenAttached })
    }

    /** He sends and closes the overlay; Beacon's chat does not open after that. The next press began with an empty field, and the question was nowhere. */
    @Test(timeout = 180_000) fun aQuestionThatFailsBehindAClosedOverlayIsBackAtTheNextPress() = besideHisDraft { vm ->
        main { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "another-turn") }
        send("What is next today?")
        dismissWithBack()
        val ui = vm.stateFlowNamed<AppState>("_ui")
        main { ui.value = ui.value.copy(beaconOpening = false, beaconError = "Synthetic") }
        waitForDetail("the question to come back", 25_000, { overlayState() }) { controller().state.ask?.failed == true }
        main { ui.value = ui.value.copy(beaconError = "") }
        summon()
        assertEquals("The question in the field, once", "What is next today?", main { controller().draft.text })
        assertEquals("Hermes never had it", emptyList<String>(), asked())
    }

    /** A chat that counts as shown gets no notice for its answer. The closed overlay's chat did once its question went; Beacon's no longer did after a press over it. */
    @Test(timeout = 180_000) fun onlyTheChatOnTheScreenCountsAsShown() = besideHisDraft { vm ->
        main { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "another-turn") }
        send("What is next today?")
        dismissWithBack()
        main { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "") }
        waitForHermesToBeAsked()
        val closed = ShownChat.scope?.session
        shell("am start -W -n $pkg/${BeaconActivity::class.java.name}")
        waitFor("Beacon in front", 20_000) { beaconInFront() }
        val beacon = main { ViewModelProvider(ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).first { it is BeaconActivity } as BeaconActivity)[BeaconViewModel::class.java] }
        waitFor("Beacon's start", 20_000) { beacon.ui.value.let { !it.loading && !it.restoringSession } }
        val open = BeaconViewModel::class.java.getDeclaredField("sourceScope").apply { isAccessible = true }
        try {
            // On a phone where nobody is signed in, Beacon's own start opens setup, and behind it no chat counts as shown.
            main {
                open.set(beacon, synthetic.scope.session("chat-b"))
                beacon.appFlow.value = beacon.appFlow.value.copy(tab = "Beacon", morePage = "", showSessions = false, setupWizard = false)
                beacon.chatFlow.value = beacon.chatFlow.value.copy(sessionId = "chat-b")
            }
            waitForDetail("Beacon to show its chat", 10_000, { "shown=${ShownChat.scope} open=${open.get(beacon)} tab=${beacon.ui.value.tab} wizard=${beacon.ui.value.setupWizard} chat=${beacon.chatFlow.value.sessionId} ${screenInFront()}" }) {
                ShownChat.scope?.session == "chat-b"
            }
            summon()
            waitFor("the overlay to show its chat", 10_000) { ShownChat.scope?.session == "chat-a" }
            dismissWithBack()
            Thread.sleep(1_000)
            assertEquals("Shown after the question went, and after the press over Beacon", null to "chat-b", closed to ShownChat.scope?.session)
        } finally { main { open.set(beacon, null) } }
    }

    /** "Steer" chosen for a running reply: the question steers, never the words in the box. */
    @Suppress("UNCHECKED_CAST")
    @Test(timeout = 180_000) fun aQuestionThatSteersLeavesBeaconsBoxAlone() = besideHisDraft { vm ->
        synthetic.nativeTurnStatus = "working"
        synthetic.steerStatus = "queued"
        val chat = synthetic.scope.session("chat-a")
        // The running turn as its own frames named it: the app steers no other.
        val turns = BeaconViewModel::class.java.getDeclaredField("turnStamps").apply { isAccessible = true }.get(vm) as MutableMap<String, Pair<String, Long>>
        main {
            turns[chat.key] = "running-turn" to 7L
            vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "chat-a")
            vm.stateFlowNamed<String?>("_busySendOverride").value = "steer"
        }
        try {
            assertTrue("The question is held", runBlocking(Dispatchers.Main) { vm.sendBeside("Make it shorter", null) })
            fun steers() = synthetic.requests.filter { it.optString("method") == "session.steer" }.map { it.getJSONObject("params").getString("text") }
            waitForDetail("the steer", 20_000, { "${vm.chat.value.queued}" }) { steers().isNotEmpty() }
            assertEquals("What steers", listOf("Make it shorter"), steers())
        } finally { main { turns.remove(chat.key); vm.stateFlowNamed<String?>("_busySendOverride").value = null } }
    }

    /** Row 497: Beacon's chat does not open (another turn holds it). The app gives up after 10 s, and the overlay said nothing until its own 25 s were over. */
    @Test(timeout = 180_000) fun aBeaconChatThatDoesNotOpenIsSaidAtOnce() = signedInToHermes { vm, starts ->
        main { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "another-turn") }
        assertTrue("The orb takes the tap", clickTag("assist-live"))
        waitForDetail("the app to give the chat up", 20_000, { overlayState() }) { "didn't open in time" in vm.ui.value.notice }
        waitForDetail("the overlay's line", 3_000, { overlayState() }) { controller().state.line == OverlayLine.CallFailed }
        assertEquals("No call was asked for", 0, starts.size)
        assertEquals("Ask Beacon", boxWords())
    }

    /** A long written answer over the open keyboard: it gives way, and the message box and Send keep their whole height above the keyboard. */
    private fun assertALongAnswerLeavesTheTextBox(name: String, textSize: String) {
        withSetting("system font_scale", textSize) { withSetting("secure show_ime_with_hard_keyboard", "1") {
            Thread.sleep(2_000)
            inTheOverlay(CallState()) {
                waitForTheSignInLine()
                main {
                    controller().clearLine()
                    controller().draft = TextFieldValue("And which of the two plans leaves more time for the museum, and what do the trains cost on a Sunday?")
                }
                assertTrue("The field can be tapped", clickTag("assist-field"))
                waitFor("the keyboard", 15_000) { keyboard() > 0 }
                Thread.sleep(1_000)
                val alone = boundsOf("assist-pill", "assist-send")
                stage { reduce(reduce(it, OverlayEvent.Asked("Compare the two plans.", false)), OverlayEvent.Progress("The first plan stays in the city. ".repeat(60), streaming = false)) }
                waitFor("the answer", 5_000) { hasTag("assist-answer-text") }
                Thread.sleep(1_000)
                capture("497-long-answer-$name", dir = pictures)
                val under = boundsOf("assist-pill", "assist-send")
                val floor = main { requireNotNull(session()?.window?.window?.decorView).height } - keyboard()
                listOf("message box", "Send").forEachIndexed { i, what ->
                    assertEquals("The $what keeps its height", alone[i][3] - alone[i][2], under[i][3] - under[i][2], 1f)
                    assertTrue("The $what ends at ${under[i][3]}, above the keyboard at $floor", under[i][3] <= floor + 1f)
                }
                main { controller().draft = TextFieldValue() }
            }
        } }
    }

    @Test(timeout = 180_000) fun aLongAnswerLeavesTheTextBoxWholeOverTheKeyboard() = assertALongAnswerLeavesTheTextBox("text10", "1.0")

    @Test(timeout = 180_000) fun aLongAnswerInLargerTextLeavesTheTextBoxWholeOverTheKeyboard() = assertALongAnswerLeavesTheTextBox("text13", "1.3")

    /**
     * Row 497: the text box, its field and the orb stay on screen in both halves of a conversation: asked for with no call yet ("Connecting"),
     * and with the call running. Each half is read at once and again when it has settled.
     */
    @Test(timeout = 180_000) fun theTextBoxStaysWhileACallIsAskedForAndWhileItRuns() = inTheOverlay(CallState()) { calls ->
        fun stays(half: String, begin: () -> Unit) {
            begin()
            waitFor("the conversation in the overlay, $half", 5_000) { controller().state.surface == OverlaySurface.Live }
            val atOnce = missingFromTextBox()
            capture("497-text-box-$half", dir = pictures)
            assertNull("The text box is there at once, $half", atOnce)
            assertTextBox()
            // It takes words, too, by key as a keyboard gives them; nothing is sent.
            assertTrue("The field can be tapped, $half", clickTag("assist-field"))
            waitForTheFieldsFocus()
            Thread.sleep(500)
            shell("input text $half%sin%sthe%sbox")
            fun typed() = onNodes { all -> all.firstOrNull { it.tag() == "assist-field" }?.config?.getOrNull(SemanticsProperties.EditableText)?.text }
            waitForDetail("the typed words in the field, $half", 10_000, { "it holds ${typed()}" }) {
                // The phone's keyboard may correct the first word it is given; the words after it stand as typed.
                typed().orEmpty().let { it.endsWith(" in the box", ignoreCase = true) && it.trim().split(' ').size == 4 }
            }
            capture("497-text-box-$half-typed", dir = pictures)
            assertTextBox()
            // Keys leave touch mode, where the next show's text box takes the focus and opens its keyboard by itself.
            instrumentation.setInTouchMode(true)
            main { controller().draft = TextFieldValue() }
        }
        waitForTheSignInLine()
        stays("asked") { stage { reduce(it, OverlayEvent.LiveStarted) } }
        assertFalse("No call runs in the first half", app.calls.state.value.active)
        stays("running") { calls.value = CallState(active = true, state = "listening", callId = "text-box", startedAt = System.currentTimeMillis()) }
        assertTrue("The call runs in the second half", app.calls.state.value.active)
    }

    /**
     * Row 222: the provider refused the side button's call for good. The overlay says why and its button opens Voice settings; it never places
     * the same call again by itself. The call's state is synthetic and the app is signed out, so nothing leaves the phone and no demo is needed.
     */
    @Test(timeout = 180_000) fun aCallTheProviderRefusedSaysWhyAndOpensVoiceSettings() {
        val refusal = "Your Gemini credits ran out."
        // The overlay opens on a call that is already up, so it starts none; then that call counts as the one it asked for.
        inTheOverlay(CallState(active = true, state = "connecting", callId = "refused", startedAt = System.currentTimeMillis())) { calls ->
            waitFor("the overlay's model", 20_000) { controller().vm?.ui?.value?.restoringSession == false }
            check(!controller().vm!!.ui.value.authenticated) { "Signed in: a second try would place a real call" }
            val book = AssistOverlayController::class.java.getDeclaredField("live").apply { isAccessible = true }.get(controller()) as AssistLiveBook
            main { book.requested() }
            calls.value = calls.value.copy(startedAt = System.currentTimeMillis())
            waitFor("the overlay's own call", 5_000) { book.here }
            calls.value = calls.value.copy(active = false, state = "idle", failureReason = refusal, error = refusal)
            // Longer than the pause before an automatic second try.
            Thread.sleep(2_500)
            capture("refused-call", settle = 0)
            val shown = shownTexts()
            assertTrue("The overlay says why the call ended; it shows $shown", refusal in shown)
            assertTrue("The one button is the fix; it shows $shown", "Voice settings" in shown && "Call again" !in shown)
            assertFalse("The same call is not placed again", book.wanted)
            assertTrue(clickTag("assist-line-action"))
            waitFor("Beacon to open", 20_000) { beaconInFront() }
            assertEquals(AssistPurpose.VoiceSettings.name, main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .first { it is BeaconActivity }.intent.getStringExtra(EXTRA_ASSIST_PURPOSE) })
        }
    }

    @Test(timeout = 1_500_000) fun theOverlayOpensOverAppsAndTheLockScreenWithoutTheApp() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Opt-in: --arg assistOverlay=1 with --isolated", args.getString("assistOverlay") == "1")
        val auth = File(app.filesDir, "live-auth.json")
        assumeTrue("Needs the isolated demo sign-in (device-test.py --isolated)", auth.isFile)
        val credentials = JSONObject(auth.readText(Charsets.UTF_8).removePrefix("﻿"))
        val origin = credentials.getString("origin")
        // Only the isolated demo Hermes (served on 8446) is ever signed in to.
        require(android.net.Uri.parse(origin).let { it.scheme == "https" && it.port == 8446 }) { "The overlay test only runs against the demo Hermes" }
        runBlocking {
            loginLiveTest(app, origin, credentials)
            app.preferences.edit { it[stringPreferencesKey("origin")] = origin; it[booleanPreferencesKey("setup_complete")] = true; it[booleanPreferencesKey("setup_active")] = false }
        }

        val holders = shell("cmd role get-role-holders android.app.role.ASSISTANT").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val recognizer = shell("settings get secure voice_recognition_service")
        val lockDisabled = shell("locksettings get-disabled")
        val night = shell("cmd uimode night")
        val fontScale = shell("settings get system font_scale")
        appLocales = Regex("""\[(.*)]""").find(shell("cmd locale get-app-locales $pkg"))?.groupValues?.get(1).orEmpty().trim()
        try {
            shell("cmd role add-role-holder android.app.role.ASSISTANT $pkg")
            waitFor("Beacon to become the assistant", 20_000) { shell("settings get secure voice_interaction_service") == assistant }
            assertEquals(PhoneAssistantState.Active, phoneAssistantState(app))

            // 1. Over the home screen: the cold first show opens the pill and starts the conversation after its first frame.
            wear(looks[0])
            shell("input keyevent KEYCODE_HOME")
            Thread.sleep(1_500)
            timings.put("cold_first_frame_ms", summon())
            assertFalse("The overlay must not bring the app to the front", beaconInFront())
            assertFalse("The first summon shows no hint any more", hasTag("assist-talk-hint"))
            endAutoLive()
            waitFor("the assistant chat to open in the overlay", 90_000) {
                val vm = controller().vm
                vm != null && vm.ui.value.authenticated && vm.chat.value.sessionId.isNotBlank() && vm.isBeaconConversation()
            }
            capture("01-home-dark")
            dismissWithBack()

            // 2. Over another app, warm: the window and the first dust frame within 100 ms of onShow.
            shell("am start -W -a android.settings.SETTINGS")
            Thread.sleep(1_500)
            // Back to back, the next gesture lands while the last close is still settling; that is recorded, not judged.
            val backToBack = (1..2).map { summon().also { dismissWithBack() } }
            timings.put("back_to_back_first_frame_ms", JSONArray(backToBack))
            // A person's next gesture comes a moment later: that is the warm show the 100 ms bar is about.
            // Seven, so the median reflects the overlay rather than the software renderer's jitter (one run spans 87-182 ms).
            val warm = (1..7).map { Thread.sleep(1_500); summon().also { dismissWithBack() } }
            timings.put("warm_first_frame_ms", JSONArray(warm))
            Thread.sleep(1_500)
            summon()
            val top = shell("dumpsys activity activities").lineSequence().firstOrNull { it.contains("topResumedActivity") || it.contains("mResumedActivity") }.orEmpty()
            assertTrue("Settings stays in front under the overlay: $top", top.contains("com.android.settings"))
            assertFalse(beaconInFront())
            // Measured after the warm shows: switching motion on and off for a measurement touches every process on the phone.
            frames("idle-settings-dark")
            warmShows += warm
            dismissWithBack()

            wear(looks[0])
            Thread.sleep(1_500)
            // 3. Over an app in every look: the bare pill and its chips, a written answer, a send that failed, a call that didn't start.
            for (look in looks) {
                wear(look)
                summon()
                if (look.arabic) assertEquals("ar", controller().locale.language)
                endAutoLive()
                assertChipsFit(look)
                capture("app-idle-${look.name}")
                askAndWait("Without using any tools, reply in one short sentence: say hello.")
                assertFalse(beaconInFront())
                capture("app-answer-${look.name}")
                if (look.name == "dark") frames("answer-dark")
                // "Couldn't send": back to the pill with the question in the field, and Try again on the line.
                val question = "What's on my calendar today?"
                // Closing the card first lets go of the answered question, so its chat can't update the staged state.
                main { controller().closeCard() }
                stage { reduce(reduce(it, OverlayEvent.Asked(question, false)), OverlayEvent.NotSent) }
                main { controller().draft = TextFieldValue(question) }
                waitFor("Couldn't send with Try again", 5_000) { hasTag("assist-line-action") }
                waitForText("the NotSent line", shownIn(look, "Couldn't send"))
                waitForText("Try again", shownIn(look, "Try again"))
                assertEquals("A failed send goes back to the pill", OverlaySurface.Pill, controller().state.surface)
                assertFalse("No empty card repeats the question in ${look.name}", hasTag("assist-answer"))
                assertTrue("The question is back in the field in ${look.name}", shownTexts().any { it == question })
                capture("app-notsent-${look.name}")
                // A call that didn't start: the short reason beside Call again, without a second instruction.
                main { controller().closeCard() }
                stage { reduce(it, OverlayEvent.CallFailed(CallReason.HermesNoAnswer)) }
                main { controller().draft = TextFieldValue() }
                waitFor("the failed call's line with Call again", 5_000) { hasTag("assist-line-action") && shownTexts().none { it == question } }
                waitForText("Hermes' short reason", shownIn(look, "Hermes didn't answer"))
                waitForText("Call again", shownIn(look, "Call again"))
                assertTrue("The reason has no Try again of its own in ${look.name}", shownTexts().none { it.contains(shownIn(look, "Try again")) })
                capture("app-call-failure-${look.name}")
                // An expired sign-in: its action is Sign in, which opens Beacon unlocked, not Call again.
                stage { reduce(it, OverlayEvent.CallFailed(CallReason.SignInExpired)) }
                waitForText("the sign-in reason", shownIn(look, "Your sign-in expired"))
                waitForText("Sign in", shownIn(look, "Sign in"))
                assertTrue("An expired sign-in does not offer Call again in ${look.name}", shownTexts().none { it == shownIn(look, "Call again") })
                capture("app-call-failure-signin-${look.name}")
                dismissWithBack()
            }
            wear(looks[0])

            // 4. The mic: dictation listens here and answers in writing.
            summon()
            endAutoLive()
            main { controller().dictate() }
            waitFor("dictation to start", 5_000) { controller().state.dictating || controller().state.line != null }
            if (controller().state.dictating) { capture("07-listening"); frames("listening", 2_000) }
            timings.put("dictation", if (controller().state.dictating) "listening" else controller().state.line.toString())
            main { if (controller().state.dictating) controller().dictate() }
            Thread.sleep(1_000)

            // 5. The side button talks at once, in the overlay alone: the conversation starts by itself (no tap), the app stays in the
            // background, the text box stays with the captions above it, and there is no band, no Open call and no call screen.
            summon()
            waitFor("the live conversation to start", 45_000) { app.calls.state.value.active && app.calls.state.value.state != "idle" }
            assertEquals(OverlaySurface.Live, controller().state.surface)
            assertFalse("A conversation from the overlay must not open the app", beaconInFront())
            assertTrue("The overlay holds the app's call window away", app.calls.uiVisible)
            assertTextBox()
            assertFalse("No band of its own", hasTag("assist-live-band"))
            assertFalse("No Open call panel", hasTag("assist-live-open"))
            timings.put("call_state", app.calls.state.value.state)
            capture("app-live-dark")
            val spoke = runCatching { waitFor("the assistant to speak", 25_000) { presenceState(app.calls.state.value) == SphereState.Speaking } }.isSuccess
            timings.put("speaking_seen", spoke)
            if (spoke) { capture("09-speaking"); frames("speaking", 2_000) }
            // After the greeting, so measuring never hides it: the live frames, then a typed turn from the text box, whose words show
            // in the captions directly above it.
            frames("live")
            if (app.calls.state.value.active) {
                main { controller().draft = TextFieldValue("Say OK."); controller().ask() }
                runCatching { waitFor("the typed turn in the captions", 10_000) { hasTag("assist-captions") } }
                val captioned = hasTag("assist-captions")
                timings.put("typing_still", captioned)
                if (captioned) {
                    val (captions, pill) = boundsOf("assist-captions", "assist-pill")
                    assertTrue("The captions sit above the text box: ${captions.toList()} over ${pill.toList()}", captions[3] <= pill[2] + 1f)
                    capture("08b-live-typing")
                }
            } else timings.put("typing_still", false)
            // Each look needs the overlay opened again (the language is read on a summon), and closing ends the conversation.
            for (look in looks.drop(1)) {
                if (!app.calls.state.value.active) break
                dismissWithBack()
                waitFor("the conversation to end with the overlay", 45_000) { !app.calls.state.value.active }
                wear(look)
                summon()
                if (look.arabic) assertEquals("ar", controller().locale.language)
                waitFor("the live conversation in ${look.name}", 45_000) { app.calls.state.value.active && controller().state.surface == OverlaySurface.Live }
                Thread.sleep(1_500)
                capture("app-live-${look.name}")
            }
            assertFalse(beaconInFront())
            // The orb is the one control: a tap on it ends the conversation and the pill is the talk button again.
            assertTrue("The orb ends the conversation", clickTag("assist-live"))
            waitFor("the conversation to end with the orb", 45_000) { !app.calls.state.value.active && controller().state.surface != OverlaySurface.Live }
            // A tap to talk starts it again; closing the overlay then ends it, so nothing keeps listening hidden.
            assertTrue("The orb talks again", clickTag("assist-live"))
            waitFor("the conversation to start again", 45_000) { app.calls.state.value.active }
            dismissWithBack()
            waitFor("the conversation to end with the overlay", 45_000) { !app.calls.state.value.active }
            assertFalse("Nothing holds the app's call window once the overlay is closed", app.calls.uiVisible)
            wear(looks[0])
            overTheLockScreen()
            shell("wm dismiss-keyguard")
        } finally {
            runCatching { app.calls.hangup() }
            runCatching { session()?.let { s -> main { s.hide() } } }
            shell("settings put system font_scale $fontScale")
            restoreAppLocale()
            shell(if (night.contains("yes")) "cmd uimode night yes" else if (night.contains("no")) "cmd uimode night no" else "cmd uimode night auto")
            if (lockDisabled == "true") { shell("wm dismiss-keyguard"); shell("locksettings set-disabled true") }
            if (holders.isEmpty()) shell("cmd role clear-role-holders android.app.role.ASSISTANT")
            else shell("cmd role add-role-holder android.app.role.ASSISTANT ${holders.first()}")
            if (recognizer.isNotBlank() && recognizer != "null" && shell("settings get secure voice_recognition_service") != recognizer) shell("settings put secure voice_recognition_service $recognizer")
            timings.put("frames", frameTimes)
            File(shots, "timings.json").writeText(timings.toString(2))
        }
        assertEquals(holders, shell("cmd role get-role-holders android.app.role.ASSISTANT").lines().map { it.trim() }.filter { it.isNotEmpty() })
        assertEquals("Beacon's app language is put back", appLocales, Regex("""\[(.*)]""").find(shell("cmd locale get-app-locales $pkg"))?.groupValues?.get(1).orEmpty().trim())
        // The design target is a first dust frame within 100 ms of the gesture on a phone. This emulator renders in software
        // (lavapipe): on a quiet host the build before the 1.1.23 overlay polish measured a 107 ms median ([122, 101, 107]), so the
        // emulator bar is a 120 ms median of at least three, with a hard ceiling that still catches a real regression. Every value
        // is in timings.json; a phone measurement is still owed.
        assertTrue("At least seven warm shows measured: $warmShows", warmShows.size >= 7)
        val sorted = warmShows.sorted()
        val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2].toDouble() else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
        assertTrue("Warm shows' median over 120 ms to the first dust frame: $warmShows", median <= 120.0)
        assertTrue("A warm show over 250 ms to the first dust frame: $warmShows", warmShows.all { it <= 250 })
    }
}
