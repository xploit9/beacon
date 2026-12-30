package dev.hermes.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContentValues
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.data.textFrameFileBytes
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * UX-REVIEW2-129 P0-1, P1-3 and P1-4, live on the demo Hermes through Android's own file picker (DocumentsUI), never a fake result registry:
 * Chat › + › Files › the file must leave its chip in the composer, online and with no network, and the message sent with it must reach Hermes
 * exactly once (offline: it waits as Offline and goes by itself when the network returns). Offline (Root msg_8d085edfe72a) it picks a small file
 * and one past one text frame, kept on the phone as a file; each arrives exactly once. While the offline banner is up, the notice bar shows no
 * "Can't reach Hermes" line, in the chat and on one other screen (Tasks). No Compose test rule (it would freeze the real activity's compositions): the app and the picker are
 * both driven through the platform's UiAutomation (window accessibility nodes and `input tap`), and time is real.
 * Synthetic files in Download; the chats are deleted through the app's own Delete. Screenshots go to /data/local/tmp/fixux3a/<tag>-<name>.png.
 * Photos and Camera (P0-1 too): the newest photo in Android's photo picker, and a photo from Android's camera app, each leave their chip.
 * Opt-in: `--arg beaconLiveService=1` with the demo sign-in staged ([DemoCallSignIn]); the staged sign-in serves one method per run.
 * `--arg pickerMotionOff=1` runs it with Android's animations off (the cause check: motion turning off while the picker covers the app).
 * Started offline (Root msg_fad9d60e6432, option C): the saved chat open with no Hermes client, + › Files, Photos and Camera each leave their
 * chip, and the files sent then arrive exactly once when the network returns.
 */
class FilePickerLiveDeviceTest {
    @get:Rule val signIn = DemoCallSignIn()

    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    private fun status(key: String, value: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString(key, value) })
    private fun shell(command: String): String = automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun document(name: String, text: String): Uri {
        val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "text/plain") }
        val uri = requireNotNull(app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        requireNotNull(app.contentResolver.openOutputStream(uri)).use { it.write(text.toByteArray()) }
        return uri
    }

    /** Every window's nodes, the picker's and the app's popups included. */
    private fun roots(): List<AccessibilityNodeInfo> = runCatching {
        // A long run's cached nodes went stale (a chip still listed after it left the composer): read the windows fresh every time.
        if (android.os.Build.VERSION.SDK_INT >= 34) automation.clearCache()
        automation.windows.mapNotNull { it.root }
    }.getOrDefault(emptyList()).ifEmpty { listOfNotNull(automation.rootInActiveWindow) }
    private fun find(node: AccessibilityNodeInfo?, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (match(node)) return node
        for (i in 0 until node.childCount) find(node.getChild(i), match)?.let { return it }
        return null
    }
    private fun findIn(packagePart: String, match: (AccessibilityNodeInfo) -> Boolean) =
        roots().filter { it.packageName?.toString()?.contains(packagePart) == true }.firstNotNullOfOrNull { find(it) { n -> n.isVisibleToUser && match(n) } }
    private fun appNode(match: (AccessibilityNodeInfo) -> Boolean) = findIn(app.packageName, match)
    private fun pickerOpen() = roots().any { it.packageName?.toString()?.contains("documentsui") == true }
    /** Closes a picker or camera left open; with Beacon in front, BACK would leave the app. */
    private fun closeForeignWindow() { if (roots().any { it.packageName?.toString().let { p -> p != app.packageName && p != "com.android.systemui" } }) shell("input keyevent KEYCODE_BACK") }
    private fun tap(node: AccessibilityNodeInfo) { val r = Rect(); node.getBoundsInScreen(r); shell("input tap ${r.centerX()} ${r.centerY()}") }
    private suspend fun waitFor(label: String, ms: Long, condition: () -> Boolean) {
        try { withTimeout(ms) { while (!condition()) { sampleScreen(); delay(250) } } } catch (e: TimeoutCancellationException) {
            capture("timeout-${label.filter(Char::isLetter).take(30)}")
            val windows = roots().map { root -> "${root.packageName}:" + (find(root) { !it.text.isNullOrBlank() }?.text?.toString()?.take(40) ?: "") }
            val shell = shownVm?.ui?.value?.let { "tab=${it.tab} restoring=${it.restoringSession} auth=${it.authenticated} connected=${it.connected} loading=${it.loading} wizard=${it.setupWizard} sessions=${it.showSessions}" }
            throw AssertionError("$label: not within $ms ms; windows=$windows app=${appTexts()} vm=[$shell]", e)
        }
    }

    private var shownVm: BeaconViewModel? = null
    private val offlineBanner = setOf("Offline · showing saved chats", "Can't reach Hermes · check your connection", "Reconnecting…", "Your computer may be asleep, or Tailscale is stuck.")
    /** P1-3: how often the notice bar was seen showing the connection line. Sampled on the test's own thread inside its waits (UiAutomation's
     *  window tree read from two threads at once went stale and hid the app's nodes). */
    private val shownConnectionLine = java.util.concurrent.atomic.AtomicInteger()
    private fun sampleScreen() { if (appNode { it.text?.toString() == APP_CONNECTION_ERROR } != null) shownConnectionLine.incrementAndGet() }
    private suspend fun hold(ms: Long) { val end = android.os.SystemClock.elapsedRealtime() + ms; while (android.os.SystemClock.elapsedRealtime() < end) { sampleScreen(); delay(250) } }
    /** The app window's labels (text, else description, with whether each is enabled), for a failure text. */
    private fun appTexts(): List<String> {
        val out = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size >= 60) return
            val label = (n.text ?: n.contentDescription)?.toString()?.take(30)
            if (!label.isNullOrBlank()) out += label + (if (n.isEnabled) "" else "(off)") + (if (n.isVisibleToUser) "" else "(hidden)")
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        roots().filter { it.packageName?.toString() == app.packageName }.forEach(::walk)
        return out
    }

    /** The screen as pixels, kept where the isolated run's app-data restore can't remove it (pulled after the run). */
    private fun capture(name: String) {
        shell("mkdir -p /data/local/tmp/fixux3a")
        shell("screencap -p /data/local/tmp/fixux3a/${captureTag}-$name.png")
    }
    private var captureTag = "run"

    /** + › Files, then the file by its name in the system picker (from its Downloads root when the first page does not list it). */
    private suspend fun pickThroughSystemPicker(name: String): Long {
        waitFor("the attach button", 30_000) { appNode { it.contentDescription?.toString() == "Attach a file" && it.isEnabled } != null }
        tap(requireNotNull(appNode { it.contentDescription?.toString() == "Attach a file" }))
        waitFor("the attach menu", 15_000) { appNode { it.text?.toString() == "Files" } != null }
        tap(requireNotNull(appNode { it.text?.toString() == "Files" }))
        waitFor("the system picker opens", 30_000) { pickerOpen() }
        val started = android.os.SystemClock.elapsedRealtime()
        var roots = 0
        while (true) {
            val file = findIn("documentsui") { it.text?.toString() == name }
            if (file != null) {
                capture("picker-${name.substringAfterLast(' ').substringBefore('.')}")
                val pickedAt = android.os.SystemClock.elapsedRealtime()
                tap(file)
                waitFor("the system picker closes", 30_000) { !pickerOpen() }
                status("picker_closed", "file=$name after_ms=${android.os.SystemClock.elapsedRealtime() - pickedAt}")
                return pickedAt
            }
            val waited = android.os.SystemClock.elapsedRealtime() - started
            check(waited < 60_000) { "the picker never listed $name" }
            if (waited > 4_000L * (roots + 1) && roots < 3) {
                roots++
                (findIn("documentsui") { it.text?.toString() == "Downloads" } ?: findIn("documentsui") { it.contentDescription?.toString() == "Show roots" })?.let(::tap)
            }
            delay(500)
        }
    }

    private fun photoInPicker() = roots().filter { root -> root.packageName?.toString()?.let { "providers.media" in it || "photopicker" in it } == true }
        .firstNotNullOfOrNull { find(it) { n -> n.isVisibleToUser && n.contentDescription?.toString()?.startsWith("Photo ") == true } }

    /** + › Photos, then the newest photo in Android's photo picker (this run's own synthetic image). */
    private suspend fun pickThroughPhotoPicker() {
        waitFor("the attach button", 30_000) { appNode { it.contentDescription?.toString() == "Attach a file" && it.isEnabled } != null }
        tap(requireNotNull(appNode { it.contentDescription?.toString() == "Attach a file" }))
        waitFor("the attach menu", 15_000) { appNode { it.text?.toString() == "Photos" } != null }
        tap(requireNotNull(appNode { it.text?.toString() == "Photos" }))
        waitFor("the photo picker lists a photo", 30_000) { photoInPicker() != null }
        capture("picker-photo")
        // The picker slides up as a sheet: a photo's place read mid-slide misses it. Tap once the place holds still, again if the sheet stays.
        repeat(3) {
            var last = Rect()
            var photo: AccessibilityNodeInfo? = null
            waitFor("the photo holds still", 15_000) { photoInPicker()?.let { n -> val r = Rect().also(n::getBoundsInScreen); (r == last).also { last = r; photo = n } } == true }
            tap(requireNotNull(photo))
            if (withTimeoutOrNull(10_000) { while (photoInPicker() != null) delay(250); true } == true) return
        }
        error("the photo picker stayed open after three taps")
    }

    private fun inCamera(match: (AccessibilityNodeInfo) -> Boolean) = findIn("com.android.camera2", match)
    private fun cameraLabel(n: AccessibilityNodeInfo) = "${n.text ?: ""} ${n.contentDescription ?: ""}".trim().lowercase()

    /** + › Camera, then the shutter and Done in Android's camera app (the emulator's virtual scene); its first-run questions are declined. */
    private suspend fun takeThroughCamera(cancel: Boolean = false): File {
        val directory = File(app.cacheDir, "camera")
        val previous = directory.listFiles().orEmpty().toSet()
        waitFor("the attach button", 30_000) { appNode { it.contentDescription?.toString() == "Attach a file" && it.isEnabled } != null }
        tap(requireNotNull(appNode { it.contentDescription?.toString() == "Attach a file" }))
        waitFor("the attach menu", 15_000) { appNode { it.text?.toString() == "Camera" } != null }
        tap(requireNotNull(appNode { it.text?.toString() == "Camera" }))
        val started = android.os.SystemClock.elapsedRealtime()
        var shot = false
        while (true) {
            check(android.os.SystemClock.elapsedRealtime() - started < 90_000) { "the camera never took the photo; camera=${roots().filter { "camera2" in it.packageName.toString() }.map { root -> find(root) { !it.text.isNullOrBlank() }?.text }}" }
            val decline = inCamera { cameraLabel(it) in setOf("no thanks", "no", "skip", "next", "got it") && it.isClickable }
            val done = inCamera { cameraLabel(it) == "done" }
            val shutter = inCamera { cameraLabel(it) == "shutter" && it.isEnabled }
            when {
                decline != null -> tap(decline)
                done != null -> {
                    val reservation = (directory.listFiles().orEmpty().toSet() - previous)
                        .single { !it.name.endsWith(CAMERA_PENDING_SUFFIX) }
                    capture("camera-review")
                    tap(done)
                    return reservation
                }
                shutter != null && cancel -> {
                    val reservation = (directory.listFiles().orEmpty().toSet() - previous)
                        .single { !it.name.endsWith(CAMERA_PENDING_SUFFIX) }
                    shell("input keyevent KEYCODE_BACK")
                    return reservation
                }
                shutter != null && !shot -> { capture("camera"); tap(shutter); shot = true }
            }
            delay(700)
        }
    }

    private suspend fun storedCount(vm: BeaconViewModel, session: String, name: String): Int {
        val c = requireNotNull(vm.client).detached()
        return try {
            c.nativeGet("/api/sessions/$session/messages", mapOf("profile" to c.auth.profile)).rows("messages")
                .count { it.string("role") == "user" && it.string("content", it.string("text")).contains(name) }
        } finally { c.closeNative() }
    }

    /** The chat's user rows as Hermes keeps them (synthetic text only), for a count that does not match. */
    private suspend fun storedRows(vm: BeaconViewModel, session: String): String {
        val c = requireNotNull(vm.client).detached()
        return try {
            c.nativeGet("/api/sessions/$session/messages", mapOf("profile" to c.auth.profile)).rows("messages").filter { it.string("role") == "user" }
                .joinToString(" || ") { row -> "keys=${row.keys().asSequence().toList()} content=${row.string("content", row.string("text")).replace('\n', ' ').take(600)}" }
        } finally { c.closeNative() }
    }

    private suspend fun removeChat(vm: BeaconViewModel, id: String): String {
        if (vm.chat.value.sessionId != id) {
            withContext(Dispatchers.Main.immediate) { vm.selectSession(id) }
            withTimeoutOrNull(30_000) { while (vm.chat.value.sessionId != id) delay(100) }
        }
        withTimeoutOrNull(20_000) { withContext(Dispatchers.Main.immediate) { vm.cancel() }.join() }
        withTimeoutOrNull(60_000) { while (vm.chat.value.streamId.isNotBlank() || vm.chat.value.status.isNotBlank()) delay(200) }
        var refused = ""
        repeat(12) {
            withContext(Dispatchers.Main.immediate) { vm.conversationAction(id, "/api/session/delete", done = "Deleted") }.join()
            if (vm.ui.value.notice == "Deleted") return "deleted"
            refused = "notice='${vm.ui.value.notice.take(60)}' error='${vm.ui.value.error.take(120)}'"
            delay(5_000)
        }
        return "NOT deleted: $refused"
    }

    /**
     * Root msg_fad9d60e6432 (option C): Beacon opened with no network. This run's chat gets one line online, so the phone keeps it as the
     * chat it shows; then the network goes off, the screen closes, and a new screen opens on the saved chat. Its view model connects from
     * nothing and Hermes can't answer, so it has no Hermes client. The instrumentation keeps the app's process: the screen and its connection
     * start cold, not the process. Returns the new screen and its view model.
     */
    private suspend fun reopenWithNoNetwork(scenario: ActivityScenario<BeaconActivity>, vm: BeaconViewModel, chat: String, tag: String): Pair<BeaconActivity, BeaconViewModel> {
        // Carries the lane's marker, so the lane's cleanup tool may delete the chat if this run cannot.
        val hello = "Synthetic picker message, first line $tag"
        withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(hello)) }
        withContext(Dispatchers.Main.immediate) { vm.send() }.join()
        check(withTimeoutOrNull(120_000) { while (runCatching { storedCount(vm, chat, hello) }.getOrDefault(0) == 0) delay(2_000); true } == true) { "the first line never reached Hermes" }
        withTimeoutOrNull(120_000) { while (vm.chat.value.streamId.isNotBlank()) delay(250) }
        val owner = requireNotNull(vm.client).scope
        check(withTimeoutOrNull(60_000) { while (!(app.cache.read(owner, "selected-session") == chat && app.cache.read(owner.session(chat), "session") != null)) delay(250); true } == true) {
            "the chat was never saved on the phone"
        }
        status("picker_network_cut", listOf("svc wifi disable", "svc data disable").joinToString(" | ") { shell(it).ifBlank { "ok" } })
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED)
        // Started without ActivityScenario: its launch waits for an idle main thread, which a reconnecting app's animation may never give.
        app.startActivity(android.content.Intent(app, BeaconActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        var next: BeaconActivity? = null
        withTimeoutOrNull(60_000) { while (next == null) { next = withContext(Dispatchers.Main) {
            androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).filterIsInstance<BeaconActivity>().firstOrNull()
        }; delay(250) } }
        val screen = checkNotNull(next) { "the new screen never opened" }
        val nextVm = withContext(Dispatchers.Main) { ViewModelProvider(screen)[BeaconViewModel::class.java] }
        shownVm = nextVm
        waitFor("the saved chat opens with no connection", 120_000) {
            nextVm.ui.value.authenticated && !nextVm.ui.value.restoringSession && nextVm.client == null && nextVm.chat.value.sessionId == chat && nextVm.chat.value.raw.length() > 0
        }
        waitFor("the offline banner shows", 120_000) { appNode { it.text?.toString() in offlineBanner } != null }
        status("picker_cold_start", "client=${nextVm.client != null} status='${nextVm.chat.value.status}' banner='${appNode { it.text?.toString() in offlineBanner }?.text}'")
        capture("cold-start")
        return screen to nextVm
    }

    private fun journey(look: String) = runBlocking<Unit> {
        assumeTrue("Opt-in: device-test.py --isolated --arg beaconLiveService=1", InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        require(app.packageName.endsWith(".debug"))
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        // A pooled emulator may sit with its display asleep or locked: the real picker and taps need it on.
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
        val motionOff = InstrumentationRegistry.getArguments().getString("pickerMotionOff") == "1"
        val priorScale = shell("settings get global animator_duration_scale")
        if (motionOff) shell("settings put global animator_duration_scale 0")
        status("picker_motion", "off=$motionOff prior=$priorScale")
        // online; offline: the network goes while the chat is open; cold: the app opens with no network (Root msg_fad9d60e6432).
        val offline = look != "online"
        val cold = look == "cold"
        val tag = java.util.UUID.randomUUID().toString().take(6)
        captureTag = tag
        val name = "Synthetic pick $look $tag.txt"
        val large = "Synthetic pick large $tag.txt"
        val names = if (offline) listOf(name, large) else listOf(name)
        val made = mutableListOf<Uri>()
        ActivityScenario.launch(BeaconActivity::class.java).use { scenario ->
            lateinit var vm: BeaconViewModel
            scenario.onActivity { vm = ViewModelProvider(it)[BeaconViewModel::class.java] }
            shownVm = vm
            var chat = ""
            var sent = false
            var coldScreen: BeaconActivity? = null
            // Checks that do not stop the journey: each is reported and asserted at its end, so one run shows every item.
            val problems = mutableListOf<String>()
            var failure: Throwable? = null
            // Every line the app set for the notice bar (its error first, else its notice), for the failure text; and, for P1-3, whether the
            // connection line was ever on screen (the app may set it and drop it before it shows).
            val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
            fun watchNotices(of: BeaconViewModel) = CoroutineScope(Dispatchers.Main.immediate).launch {
                of.ui.map { it.error.ifBlank { it.notice } }.distinctUntilChanged().collect { if (it.isNotBlank()) notices += it }
            }
            var watch = watchNotices(vm)

            suspend fun step(label: String, ms: Long = 60_000, condition: suspend () -> Boolean) {
                try { withTimeout(ms) { while (!condition()) { sampleScreen(); delay(250) } } }
                catch (timeout: TimeoutCancellationException) {
                    capture("$look-timeout")
                    throw AssertionError("$label: not within $ms ms; chat=${vm.chat.value.sessionId} connected=${vm.ui.value.connected} notices=$notices " +
                        "attachments=${vm.attachments.value.map { "${it.string("name")}/staged_file=${it.optBoolean("staged_file")}" }} " +
                        "preparing=${vm.attachmentPreparation.value.map { "${it.string("name")}/${it.string("status")}/${it.string("error")}" }} " +
                        "queued=${vm.chat.value.queued.map { "${it.kind}/${it.state}/${it.outcome}/${it.attachments.size}" }}", timeout)
                }
            }
            try {
                withTimeout(90_000) { while (!(vm.ui.value.connected && vm.ui.value.authenticated && vm.client != null && !vm.ui.value.restoringSession)) delay(100) }
                // The app may reopen an earlier chat first; this run's chat is the one New chat opens after it.
                val before = vm.chat.value.sessionId
                withContext(Dispatchers.Main.immediate) { vm.newChat(json("title" to "Picker $tag", "request_id" to "picker-$tag-" + java.util.UUID.randomUUID())) }.join()
                step("the new chat opens", 30_000) { vm.chat.value.sessionId.let { it.isNotBlank() && it != before } && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
                chat = vm.chat.value.sessionId
                made += document(name, "Synthetic picker check $tag\n")
                // Past what one text frame carries (CHAT-121 follow-up 4), under the 11 MB cap a chat has without Hermes' limits.
                if (offline) made += document(large, "Synthetic large picker line $tag\n".let { line -> line.repeat((textFrameFileBytes(large, "text/plain") + 65_536).toInt() / line.length + 1) })
                if (cold) {
                    // The chat gets its first line now, so it is deleted at the end.
                    sent = true
                    val (screen, coldVm) = reopenWithNoNetwork(scenario, vm, chat, tag)
                    coldScreen = screen; vm = coldVm
                    watch.cancel(); watch = watchNotices(vm)
                    notices.clear(); shownConnectionLine.set(0)
                } else if (offline) {
                    status("picker_network_cut", listOf("svc wifi disable", "svc data disable").joinToString(" | ") { shell(it).ifBlank { "ok" } })
                    val banner = offlineBanner
                    val bannerUp = { appNode { it.text?.toString() in banner } != null }
                    withTimeoutOrNull(20_000) { while (!bannerUp()) delay(250) }
                    if (!bannerUp()) {
                        // An idle app learns Hermes is out of reach at its next read (an idle socket can take minutes): leave the app and come
                        // back, as a person switching apps would; the return reads the open chat again.
                        scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                        scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                    }
                    waitFor("the offline banner shows", 180_000) { bannerUp() }
                    status("picker_banner", requireNotNull(appNode { it.text?.toString() in banner }).text.toString())
                    notices.clear(); shownConnectionLine.set(0)
                }
                for (picking in names) {
                    val pickedAt = pickThroughSystemPicker(picking)
                    // P0-1: the chip is there.
                    step("the picked file shows its chip", 60_000) { vm.attachments.value.any { it.string("name") == picking } && vm.attachmentPreparation.value.isEmpty() }
                    waitFor("the chip is on screen", 15_000) { appNode { "${it.text} ${it.contentDescription}".contains(picking) } != null }
                    val readyMs = android.os.SystemClock.elapsedRealtime() - pickedAt
                    val picked = vm.attachments.value.single { it.string("name") == picking }
                    status("picker_chip", "file=$picking offline=$offline staged_file=${picked.optBoolean("staged_file")} base64=${picked.has("staged_base64")} ready_ms=$readyMs notices=$notices")
                    if (offline && !cold && readyMs > 10_000L) problems += "$picking took $readyMs ms to show its chip"
                    // P1-4: offline, the file past one text frame is kept on the phone as a file, the small one as before.
                    if (!picked.optBoolean("staged_file") || picked.has("staged_base64")) problems += "$picking was not kept as a file"
                }
                capture("$look-chip")
                withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue("Synthetic picker message $tag")) }
                withContext(Dispatchers.Main.immediate) { vm.send() }.join()
                sent = true
                if (offline) {
                    // P1-4: the send waits in the box as Offline with its file.
                    step("the send waits offline with its file", 120_000) { vm.chat.value.queued.any { it.waitingForConnection() && it.attachments.isNotEmpty() } }
                    val waiting = vm.chat.value.queued.first { it.waitingForConnection() }
                    status("picker_waiting", "text=${waiting.text.take(60)} files=${waiting.attachments.map { it.string("name") }} composerFiles=${vm.attachments.value.map { it.string("name") }} composerText='${vm.composer.value.text.take(40)}'")
                    val rowShown = withTimeoutOrNull(15_000) { while (appNode { "${it.text} ${it.contentDescription}".contains("Synthetic picker message $tag") } == null) { sampleScreen(); delay(250) }; true } ?: false
                    if (!rowShown) problems += "P1-4: the waiting message did not show in the chat"
                    status("picker_waiting_row", "shown=$rowShown app=${appTexts()}")
                    hold(5_000)
                    capture("offline-waiting")
                    // P1-3, one other screen: Tasks offline shows the banner and no connection line either.
                    withContext(Dispatchers.Main.immediate) { vm.tab("Tasks") }
                    hold(5_000)
                    capture("offline-tasks")
                    withContext(Dispatchers.Main.immediate) { vm.tab("Chat") }
                    waitFor("back in the chat", 30_000) { appNode { "${it.text} ${it.contentDescription}".contains("Synthetic picker message $tag") } != null }
                    // P1-3: the banner says offline and the row says what waits; the notice bar never showed "Can't reach Hermes".
                    status("picker_offline_notices", "set=$notices shown=${shownConnectionLine.get()}")
                    if (shownConnectionLine.get() != 0) problems += "P1-3: the connection line showed ${shownConnectionLine.get()} samples while the offline banner was up"
                    status("picker_network_back", listOf("svc wifi enable", "svc data enable").joinToString(" | ") { shell(it).ifBlank { "ok" } })
                }
                var stored = names.map { 0 }
                withTimeoutOrNull(300_000) { while (true) { chat = vm.chat.value.sessionId.ifBlank { chat }; stored = names.map { n -> runCatching { storedCount(vm, chat, n) }.getOrDefault(0) }; if (stored.all { it > 0 }) break; delay(2_000) } }
                withTimeoutOrNull(60_000) { while (vm.chat.value.queued.any { it.waitingForConnection() || it.fileNotSent() || it.state == "sending" }) delay(200) }
                delay(10_000)
                chat = vm.chat.value.sessionId.ifBlank { chat }
                stored = names.map { storedCount(vm, chat, it) }
                capture("$look-delivered")
                status("picker_delivery", "offline=$offline stored=${names.zip(stored)} queue=${vm.chat.value.queued.map { "${it.state}/${it.outcome}" }} notices=$notices")
                if (stored != names.map { 1 }) {
                    problems += "each file reached Hermes exactly once: ${names.zip(stored)}"
                    status("picker_stored_rows", runCatching { storedRows(vm, chat) }.getOrElse { it.toString() })
                }
                status("picker_problems", problems.toString())
                assertTrue("journey problems: $problems", problems.isEmpty())
                assertTrue("nothing is left waiting or Not sent", vm.chat.value.queued.none { it.waitingForConnection() || it.fileNotSent() })
            } catch (t: Throwable) { failure = t; status("picker_failure", t.toString().take(1500)); throw t } finally { withContext(NonCancellable) {
                watch.cancel()
                for (command in listOf("svc wifi enable", "svc data enable")) runCatching { shell(command) }
                if (motionOff) shell("settings put global animator_duration_scale ${priorScale.toFloatOrNull() ?: 1f}")
                // A chat nothing was sent to is not deleted here: the empty "Picker <tag>" chat stays on the demo Hermes for the lane's cleanup (picker-chats.py).
                val removed = if (chat.isBlank() || !sent) "none (never sent: $chat)" else runCatching {
                    withTimeoutOrNull(120_000) { while (!vm.ui.value.connected) delay(500) }
                    removeChat(vm, chat)
                }.getOrElse { "NOT deleted: ${it.javaClass.simpleName} ${it.message?.take(100)}" }
                // Finished only after the delete: finishing it clears its view model, whose scope runs the delete.
                coldScreen?.let { screen -> withContext(Dispatchers.Main.immediate) { screen.finish() } }
                made.forEach { runCatching { app.contentResolver.delete(it, null, null) } }
                status("picker_cleanup", "tag=$tag removed=$removed")
                // The first failure stays the test's failure; a cleanup refusal after it is only reported.
                if (failure == null) assertTrue("this run's chat was deleted: $removed", !sent || removed == "deleted")
            } }
        }
    }

    @Test(timeout = 480_000) fun aFilePickedOnlineShowsItsChipAndArrivesOnce() = journey("online")

    @Test(timeout = 600_000) fun aFilePickedOfflineWaitsAndArrivesOnceWhenTheNetworkReturns() = journey("offline")

    /** Root msg_fad9d60e6432 (option C): in an app opened with no network, + › Files works; the small file and the one past a text frame each arrive once. */
    @Test(timeout = 900_000) fun aFilePickedInAnAppStartedOfflineArrivesOnceWhenTheNetworkReturns() = journey("cold")

    /**
     * Root msg_fad9d60e6432 (option C) for Photos and Camera: in an app opened with no network, + › Photos and + › Camera each leave their
     * chip, and both chips are still there once Hermes is back. Nothing more is sent; the chat (with its first line) is deleted at the end.
     */
    @Test(timeout = 900_000) fun aPhotoAndACameraShotInAnAppStartedOfflineShowTheirChips() = runBlocking<Unit> {
        assumeTrue("Opt-in: device-test.py --isolated --arg beaconLiveService=1", InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        require(app.packageName.endsWith(".debug"))
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
        val tag = java.util.UUID.randomUUID().toString().take(6)
        captureTag = tag
        // Granted up front, so the run goes straight to the camera (Beacon's own permission prompt is not what this checks); the lane revokes it after the run.
        automation.grantRuntimePermission(app.packageName, android.Manifest.permission.CAMERA)
        val values = ContentValues().apply { put(MediaStore.Images.Media.DISPLAY_NAME, "Synthetic pick photo $tag.png"); put(MediaStore.Images.Media.MIME_TYPE, "image/png") }
        val image = requireNotNull(app.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        requireNotNull(app.contentResolver.openOutputStream(image)).use { out ->
            android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(40, 120, 110)) }
                .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        }
        val scenario = ActivityScenario.launch(BeaconActivity::class.java)
        lateinit var vm: BeaconViewModel
        scenario.onActivity { vm = ViewModelProvider(it)[BeaconViewModel::class.java] }
        shownVm = vm
        var screen: BeaconActivity? = null
        var chat = ""
        val problems = mutableListOf<String>()
        try {
            withTimeout(90_000) { while (!(vm.ui.value.connected && vm.ui.value.authenticated && vm.client != null && !vm.ui.value.restoringSession)) delay(100) }
            val before = vm.chat.value.sessionId
            withContext(Dispatchers.Main.immediate) { vm.newChat(json("title" to "Picker $tag", "request_id" to "picker-$tag-" + java.util.UUID.randomUUID())) }.join()
            waitFor("the new chat opens", 30_000) { vm.chat.value.sessionId.let { it.isNotBlank() && it != before } && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            chat = vm.chat.value.sessionId
            val (cold, coldVm) = reopenWithNoNetwork(scenario, vm, chat, tag)
            screen = cold; vm = coldVm
            // Each entry is tried even when the one before it did nothing, so one run shows both.
            // Every chip name seen since the first pick: a reopen after the camera clears the composer for a moment, then paints the saved draft back.
            val picked = linkedSetOf<String>()
            fun chipNames() = vm.attachments.value.map { it.string("name") }
            for ((label, pick) in listOf<Pair<String, suspend () -> Unit>>("Photos" to { pickThroughPhotoPicker() }, "Camera" to { takeThroughCamera() })) {
                val beforePick = picked.toSet()
                val opened = runCatching { pick() }
                if (opened.isFailure) {
                    problems += "$label: ${opened.exceptionOrNull()?.message?.take(300)}"
                    closeForeignWindow()
                    continue
                }
                val chipped = withTimeoutOrNull(60_000) { while (!(picked.apply { addAll(chipNames()) }.size > beforePick.size && vm.attachmentPreparation.value.isEmpty())) delay(250); true } ?: false
                status("picker_cold_${label.lowercase()}_chip", "shown=$chipped names=${vm.attachments.value.map { it.string("name") }} staged_file=${vm.attachments.value.map { it.optBoolean("staged_file") }} " +
                    "preparing=${vm.attachmentPreparation.value.map { it.string("error") }} notice='${vm.ui.value.notice}' error='${vm.ui.value.error}'")
                if (!chipped) { problems += "$label: no chip"; closeForeignWindow() }
                else if (label == "Camera") {
                    val name = (picked - beforePick).singleOrNull().orEmpty()
                    if (!isCameraPhotoName(name)) problems += "Camera: unexpected filename $name"
                    else waitFor("offline adoption removes the camera reservation", 10_000) { !File(app.cacheDir, "camera/$name").exists() }
                }
            }
            // Back from a full-screen app with no connection, Beacon connects again from its saved chat (its logo shows for a moment): read the chips after that.
            val settled = withTimeoutOrNull(60_000) { while (vm.ui.value.restoringSession || chipNames().toSet() != picked) delay(250); true } ?: false
            status("picker_cold_settled", "settled=$settled restoring=${vm.ui.value.restoringSession} picked=$picked now=${chipNames()}")
            if (!settled) problems += "the chips were not back after the saved chat reopened: $picked -> ${chipNames()}"
            capture("cold-photo-camera-chips")
            status("picker_cold_problems", problems.toString())
            val names = vm.attachments.value.map { it.string("name") }
            status("picker_network_back", listOf("svc wifi enable", "svc data enable").joinToString(" | ") { shell(it).ifBlank { "ok" } })
            waitFor("Hermes is back", 180_000) { vm.ui.value.connected && vm.client != null }
            // Picked with no connection, kept through it: the chips are still in the composer once Hermes answers.
            withTimeoutOrNull(15_000) { while (vm.attachments.value.map { it.string("name") } != names) delay(250) }
            capture("cold-photo-camera-back")
            status("picker_cold_back", "before=$names after=${vm.attachments.value.map { it.string("name") }}")
            if (vm.attachments.value.map { it.string("name") } != names) problems += "the chips changed when Hermes came back: $names -> ${vm.attachments.value.map { it.string("name") }}"
            status("picker_problems", problems.toString())
            assertTrue("started offline, Photos and Camera: $problems", problems.isEmpty())
        } catch (t: Throwable) { status("picker_failure", t.toString().take(1500)); throw t } finally { withContext(NonCancellable) {
            for (command in listOf("svc wifi enable", "svc data enable")) runCatching { shell(command) }
            val removed = if (chat.isBlank() || screen == null) "none (nothing sent: $chat)" else runCatching {
                withTimeoutOrNull(180_000) { while (!vm.ui.value.connected) delay(500) }
                removeChat(vm, chat)
            }.getOrElse { "NOT deleted: ${it.javaClass.simpleName} ${it.message?.take(100)}" }
            status("picker_cleanup", "tag=$tag removed=$removed")
            screen?.let { withContext(Dispatchers.Main.immediate) { it.finish() } }
            runCatching { app.contentResolver.delete(image, null, null) }
        } }
    }

    /** P0-1 for Photos: Chat › + › Photos › this run's synthetic photo leaves its chip. Nothing is sent; its empty "Picker <tag>" chat stays on the demo Hermes for the lane's cleanup. */
    /** P0-1 for Camera: Chat › + › Camera › shutter › Done leaves the photo's chip (Android's full-screen camera stops Beacon, as the file picker does). */
    @Test(timeout = 300_000) fun aCameraPhotoShowsItsChip() = cameraJourney(cancel = false)

    @Test(timeout = 300_000) fun cancellingTheSystemCameraRemovesItsReservation() = cameraJourney(cancel = true)

    // The host probe drives the camera and kills this process while Android is still holding its result.
    @Test(timeout = 300_000) fun preparesCameraResultForTaskRestoreProbe() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Requires the host camera process probe and the staged demo sign-in",
            InstrumentationRegistry.getArguments().getString("beaconCameraProcessProbe") == "1" && signIn.staged)
        require(app.packageName.endsWith(".debug"))
        val scenario = ActivityScenario.launch(BeaconActivity::class.java)
        lateinit var activity: BeaconActivity
        lateinit var vm: BeaconViewModel
        scenario.onActivity { activity = it; vm = ViewModelProvider(it)[BeaconViewModel::class.java] }
        val monitor = object : android.app.Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: android.content.Intent): android.app.Instrumentation.ActivityResult? {
                if (intent.action == MediaStore.ACTION_IMAGE_CAPTURE) {
                    check(intent.hasExtra(MediaStore.EXTRA_OUTPUT))
                    // The host writes the reservation. The stock camera returns success with no second write.
                    intent.removeExtra(MediaStore.EXTRA_OUTPUT)
                    intent.clipData = null
                    status("picker_camera_result_only", "true")
                }
                return null
            }
        }
        try {
            withTimeout(90_000) { vm.ui.first { it.connected && it.authenticated && vm.client != null && !it.restoringSession } }
            val tag = java.util.UUID.randomUUID().toString().take(6)
            status("picker_camera_process_tag", tag)
            val before = vm.chat.value.sessionId
            withContext(Dispatchers.Main.immediate) {
                vm.newChat(json("title" to "Picker $tag", "thread" to true, "request_id" to "picker-$tag-" + java.util.UUID.randomUUID()))
            }.join()
            withTimeout(30_000) {
                combine(vm.ui, vm.chat) { ui, chat ->
                    chat.sessionId.isNotBlank() && chat.sessionId != before && chat.projectionReady && !ui.newChatOpening
                }.first { it }
            }
            withContext(Dispatchers.Main.immediate) {
                vm.awaitSelection()
                vm.composer(TextFieldValue("Camera restore $tag"))
                vm.checkpointNow()
            }
            instrumentation.addMonitor(monitor)
            status("picker_camera_process_ready", "pid=${android.os.Process.myPid()} task=${activity.taskId}")
            awaitCancellation()
        } finally {
            instrumentation.removeMonitor(monitor)
            withContext(NonCancellable + Dispatchers.Main.immediate) { activity.finish() }
        }
    }

    private fun cameraJourney(cancel: Boolean) = runBlocking<Unit> {
        assumeTrue("Opt-in: device-test.py --isolated --arg beaconLiveService=1", InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        require(app.packageName.endsWith(".debug"))
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
        val tag = java.util.UUID.randomUUID().toString().take(6)
        captureTag = tag
        // Granted up front, so the run goes straight to the camera (Beacon's own permission prompt is not what this checks).
        automation.grantRuntimePermission(app.packageName, android.Manifest.permission.CAMERA)
        // Not ActivityScenario.close: it waits for an idle main thread, and an empty chat's presence animation never lets it idle.
        val scenario = ActivityScenario.launch(BeaconActivity::class.java)
        lateinit var vm: BeaconViewModel
        lateinit var activity: BeaconActivity
        scenario.onActivity { activity = it; vm = ViewModelProvider(it)[BeaconViewModel::class.java] }
        shownVm = vm
        var cameraChat = ""
        var reservation: File? = null
        try {
            withTimeout(90_000) { while (!(vm.ui.value.connected && vm.ui.value.authenticated && vm.client != null && !vm.ui.value.restoringSession)) delay(100) }
            val before = vm.chat.value.sessionId
            withContext(Dispatchers.Main.immediate) { vm.newChat(json("title" to "Picker $tag", "request_id" to "picker-$tag-" + java.util.UUID.randomUUID())) }.join()
            waitFor("the new chat opens", 30_000) { vm.chat.value.sessionId.let { it.isNotBlank() && it != before } && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            cameraChat = vm.chat.value.sessionId
            val shot = takeThroughCamera(cancel)
            reservation = shot
            if (cancel) {
                waitFor("the system camera closes", 30_000) { roots().any { it.packageName == app.packageName } }
                waitFor("Cancel removes the camera reservation", 10_000) { !shot.exists() }
                assertTrue(vm.attachments.value.isEmpty())
                return@runBlocking
            }
            // The app's own state only: a lost result leaves no chip, and the window tree can stall while the app redraws after the camera.
            val chipped = withTimeoutOrNull(60_000) { while (!(vm.attachments.value.isNotEmpty() && vm.attachmentPreparation.value.isEmpty())) delay(250); true } ?: false
            capture("camera-chip")
            status("picker_camera_chip", "shown=$chipped names=${vm.attachments.value.map { it.string("name") }} preparing=${vm.attachmentPreparation.value.map { it.string("error") }} " +
                "notice='${vm.ui.value.notice}' error='${vm.ui.value.error}'")
            assertTrue("the camera photo shows its chip", chipped)
            val name = vm.attachments.value.single().string("name")
            assertTrue("camera filename: $name", isCameraPhotoName(name))
            assertEquals(shot.name, name)
            waitFor("adoption removes the camera reservation", 10_000) { !shot.exists() }
        } catch (t: Throwable) { status("picker_failure", t.toString().take(1500)); throw t } finally { withContext(NonCancellable) {
            reservation?.delete()
            val removed = if (cameraChat.isBlank()) "none" else runCatching { removeChat(vm, cameraChat) }
                .getOrElse { "NOT deleted: ${it.javaClass.simpleName} ${it.message?.take(100)}" }
            status("picker_cleanup", "tag=$tag removed=$removed")
            withContext(Dispatchers.Main.immediate) { activity.finish() }
        } }
    }

    private fun isCameraPhotoName(name: String) =
        Regex("""IMG_[0-9]{8}_[0-9]{6}(?:_(?:[2-9]|[1-9][0-9]+))?\.jpg""").matches(name) && dev.hermes.android.data.validUploadName(name)

    @Test(timeout = 300_000) fun aPhotoPickedShowsItsChip() = runBlocking<Unit> {
        assumeTrue("Opt-in: device-test.py --isolated --arg beaconLiveService=1", InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        require(app.packageName.endsWith(".debug"))
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard")
        val tag = java.util.UUID.randomUUID().toString().take(6)
        captureTag = tag
        val values = ContentValues().apply { put(MediaStore.Images.Media.DISPLAY_NAME, "Synthetic pick photo $tag.png"); put(MediaStore.Images.Media.MIME_TYPE, "image/png") }
        val image = requireNotNull(app.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            requireNotNull(app.contentResolver.openOutputStream(image)).use { out ->
                android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(40, 120, 110)) }
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            }
            // Not ActivityScenario.close: it waits for an idle main thread, and an empty chat's presence animation never lets it idle.
            val scenario = ActivityScenario.launch(BeaconActivity::class.java)
            lateinit var vm: BeaconViewModel
            lateinit var activity: BeaconActivity
            scenario.onActivity { activity = it; vm = ViewModelProvider(it)[BeaconViewModel::class.java] }
            shownVm = vm
            try {
                withTimeout(90_000) { while (!(vm.ui.value.connected && vm.ui.value.authenticated && vm.client != null && !vm.ui.value.restoringSession)) delay(100) }
                val before = vm.chat.value.sessionId
                withContext(Dispatchers.Main.immediate) { vm.newChat(json("title" to "Picker $tag", "request_id" to "picker-$tag-" + java.util.UUID.randomUUID())) }.join()
                waitFor("the new chat opens", 30_000) { vm.chat.value.sessionId.let { it.isNotBlank() && it != before } && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
                status("picker_photo_chat", "tag=$tag session=${vm.chat.value.sessionId}")
                pickThroughPhotoPicker()
                // The app's own state only: a lost result leaves no chip, and the window tree can stall while the app redraws after the picker.
                val chipped = withTimeoutOrNull(60_000) { while (!(vm.attachments.value.isNotEmpty() && vm.attachmentPreparation.value.isEmpty())) delay(250); true } ?: false
                capture("photo-chip")
                status("picker_photo_chip", "shown=$chipped names=${vm.attachments.value.map { it.string("name") }} preparing=${vm.attachmentPreparation.value.map { it.string("error") }} " +
                    "notice='${vm.ui.value.notice}' error='${vm.ui.value.error}'")
                assertTrue("the picked photo shows its chip", chipped)
                val chip = vm.attachments.value.single().string("name")
                waitFor("the chip is on screen", 15_000) { appNode { "${it.text} ${it.contentDescription}".contains(chip) } != null }
            } finally { withContext(NonCancellable + Dispatchers.Main.immediate) { activity.finish() } }
        } catch (t: Throwable) { status("picker_failure", t.toString().take(1500)); throw t } finally { app.contentResolver.delete(image, null, null) }
    }
}
