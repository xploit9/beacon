package dev.hermes.android.uiux.platform

import android.content.Context
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.sha256
import dev.hermes.android.updates.AppUpdateUi
import dev.hermes.android.updates.GitHubReleases
import dev.hermes.android.updates.ReleaseSigner
import dev.hermes.android.updates.UpdateManager
import dev.hermes.android.updates.UpdatePhase
import okhttp3.OkHttpClient
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.cert.CertificateFactory
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 257 on a device, end to end: a locally served test release (synthetic, example data only), the owner's one tap, Android's own
 * approval asked for at that tap, and the install landing afterwards without a second prompt.
 *
 * The release is served from a socket inside this process, so no GitHub call and no Hermes is involved; the APK is a real debug
 * build of Beacon with a higher versionCode that the update driver pushes. 279: the test ends where the install waits, because an
 * install that runs replaces the app this test runs in. It leaves the approved session saved and the phase Installing, and a person
 * finishes it by pressing Home (the steps are in POSTAUDIT-1222-279-round3.md section 8). The step log and what Android recorded
 * are written for the driver to read: `files/platform-257/`.
 *
 * Run it with `--arg native_ui_probe=1` and the served APK in `files/update-inbox/Beacon-1.2.11.apk`.
 */
class PlatformUpdateInstallDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity.application as BeaconApplication
    private val args get() = InstrumentationRegistry.getArguments()
    private val log = StringBuilder()
    private val steps by lazy { File(app.filesDir, "platform-257").apply { mkdirs() } }

    private fun step(name: String, detail: String = "") {
        val line = "${System.currentTimeMillis()} $name${if (detail.isBlank()) "" else " :: $detail"}"
        log.appendLine(line)
        File(steps, "steps.log").writeText(log.toString(), Charsets.UTF_8)
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().readText()
    }

    /** The APK a test release serves: a real debug build with a versionCode the app reads as newer. */
    private fun servedApk() = File(File(app.filesDir, "update-inbox"), "Beacon-1.2.11.apk")

    /** The one certificate the served APK is signed with: the key its metadata fixture is signed with too. */
    private fun certificateOf(apk: File) = requireNotNull(
        requireNotNull(app.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)) { "the served APK cannot be read" }
            .signingInfo?.apkContentsSigners?.singleOrNull()) { "the served APK has no single signer" }

    private fun signerOf(apk: File): String = sha256(certificateOf(apk).toByteArray())

    /**
     * GitHub's two answers, served from this process: the latest-release document and the commit its tag names, plus the two
     * assets and detached signature. Only `127.0.0.1` is trusted, over plain HTTP, which is what the class's own seams are for.
     */
    private inner class ServedRelease(private val apk: File, private val metadata: ByteArray, private val signature: ByteArray) {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        private val stop = AtomicReference(false)
        private val latest: ByteArray by lazy {
            JSONObject()
                .put("tag_name", "v1.2.11").put("name", "Beacon 1.2.11").put("draft", false).put("prerelease", false)
                .put("body", "A test release served on the phone itself.").put("published_at", "2026-12-15T09:00:00Z")
                .put("assets", JSONArray().put(asset("Beacon-1.2.11.json", metadata.size.toLong())).put(asset("Beacon-1.2.11.json.sig", signature.size.toLong())).put(asset("Beacon-1.2.11.apk", apk.length())))
                .toString().toByteArray()
        }

        private fun asset(name: String, size: Long) = JSONObject().put("name", name).put("state", "uploaded").put("size", size)
            .put("browser_download_url", "http://127.0.0.1:$port/$name")

        fun start() = thread(isDaemon = true, name = "served-release") {
            while (!stop.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: continue
                runCatching { client.use { answer(it) } }
            }
        }

        private fun answer(client: Socket) {
            val reader = client.getInputStream().bufferedReader()
            val request = reader.readLine().orEmpty()
            var header: String? = reader.readLine()
            while (!header.isNullOrBlank()) header = reader.readLine()
            val path = request.split(' ').getOrNull(1).orEmpty()
            val answer = when {
                path.endsWith("/releases/latest") -> Triple("application/json", latest, true)
                path.endsWith("/commits/v1.2.11") -> Triple("text/plain", "4f".repeat(20).toByteArray(), true)
                path.endsWith("Beacon-1.2.11.json.sig") -> Triple("application/octet-stream", signature, true)
                path.endsWith("Beacon-1.2.11.json") -> Triple("application/json", metadata, true)
                path.endsWith("Beacon-1.2.11.apk") -> Triple("application/vnd.android.package-archive", apk.readBytes(), true)
                else -> Triple("text/plain", "not found".toByteArray(), false)
            }
            val (type, body, found) = answer
            val out = client.getOutputStream()
            out.write("HTTP/1.1 ${if (found) "200 OK" else "404 Not Found"}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(body)
            out.flush()
        }

        fun close() { stop.set(true); runCatching { server.close() } }
    }

    /**
     * The one prompt: Android's own approval, asked for at the tap, answered here the way a person would. It is a system window
     * outside this process, so it is found through the accessibility tree the instrumentation already holds.
     */
    private fun approveTheTap(): Boolean {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = System.currentTimeMillis() + 90_000
        var clicks = 0
        while (System.currentTimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            val owner = root?.packageName?.toString().orEmpty()
            val clicked = if (owner.contains("packageinstaller") || owner.contains("permissioncontroller")) root?.let { findApprove(it) } else null
            root?.recycle()
            if (clicked != null) {
                step("preapproval-prompt", "${clicked.packageName} \"${clicked.text}\" enabled=${clicked.isEnabled}")
                clicked.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                clicked.recycle()
                clicks++
                // A dialog that is still up did not take the click: its own button is disabled until the session is ready.
                if (clicks >= 1 && promptGone(automation, 5_000)) {
                    step("prompt-closed", "after $clicks click(s)")
                    return true
                }
                continue
            }
            Thread.sleep(300)
        }
        step("prompt-closed", "still up after $clicks click(s)")
        return false
    }

    /** Android's window is not this app's, so "the question is answered" is read as "that window is no longer in front". */
    private fun promptGone(automation: android.app.UiAutomation, waitMillis: Long): Boolean {
        val deadline = System.currentTimeMillis() + waitMillis
        while (System.currentTimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            val inFront = root?.packageName?.toString().orEmpty()
            root?.recycle()
            if (!inFront.contains("packageinstaller") && !inFront.contains("permissioncontroller")) return true
            Thread.sleep(200)
        }
        return false
    }

    /** The positive button of Android's install or update question, as deep as the dialog nests it. */
    private fun findApprove(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val label = node.text?.toString().orEmpty().lowercase()
        val id = node.viewIdResourceName.orEmpty()
        val approve = node.isClickable && node.isEnabled && label in setOf("update", "install", "allow", "continue", "ok") && !id.endsWith(":id/cancel")
        if (approve) return AccessibilityNodeInfo.obtain(node)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = findApprove(child)
            child.recycle()
            if (found != null) return found
        }
        return null
    }

    @Test(timeout = 600_000) fun theTapIsTheWholeDecision() {
        check(args.getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
        if (args.getString("keep_connected") == "1") {
            check(dev.hermes.android.push.KeepConnectedService.isEnabled(app)) { "Keep connected is not enabled" }
            dev.hermes.android.push.KeepConnectedService.startIfEnabled(app)
            val deadline = System.currentTimeMillis() + 60_000
            while (dev.hermes.android.push.KeepConnectedService.status(app) != dev.hermes.android.push.KeepConnectedService.STATUS_CONNECTED && System.currentTimeMillis() < deadline) Thread.sleep(100)
            check(dev.hermes.android.push.KeepConnectedService.status(app) == dev.hermes.android.push.KeepConnectedService.STATUS_CONNECTED)
            step("keep-connected", "connected")
        }
        val apk = servedApk()
        org.junit.Assume.assumeTrue("Put the served update APK on the phone first: $apk", apk.isFile)
        val facts = requireNotNull(app.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)) { "unreadable APK" }
        val signer = signerOf(apk)
        step("served", "${apk.name} ${apk.length()} bytes, version ${facts.longVersionCode}, signer $signer")
        assertTrue("the served APK is not newer than the installed app", facts.longVersionCode > app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode)

        val metadata = JSONObject()
            .put("package_name", facts.packageName).put("version_code", facts.longVersionCode).put("version_name", "1.2.11")
            .put("artifact_filename", "Beacon-1.2.11.apk").put("size_bytes", apk.length())
            .put("sha256", sha256(apk.readBytes())).put("certificate_sha256", signer).put("plugin_version", "1.2.11")
            .put("plugin_commit", "4f".repeat(20))
            .toString().toByteArray()
        val metadataFile = File(apk.parentFile, "Beacon-1.2.11.json")
        if (args.getString("platform_prepare_metadata") == "1") {
            metadataFile.writeBytes(metadata)
            return
        }
        check(metadataFile.isFile && metadataFile.readBytes().contentEquals(metadata)) { "Prepare and sign this exact synthetic metadata first" }
        val signature = File(apk.parentFile, "Beacon-1.2.11.json.sig").readBytes()
        val served = ServedRelease(apk, metadata, signature)
        served.start()
        step("server", "http://127.0.0.1:${served.port}/repos/xploit9/beacon/releases/latest")
        try {
            // 279: the metadata fixture is signed with the test key the served APK carries, so that key is the trust anchor here.
            ReleaseSigner.key = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certificateOf(apk).toByteArray())).publicKey
            val releases = GitHubReleases(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(), apiBase = "http://127.0.0.1:${served.port}", repo = "xploit9/beacon",
                secureOnly = false, assetHosts = setOf("127.0.0.1"))
            try {
                runBlocking { releases.latest(null) }
                step("fixture-check", "synthetic release reachable")
            } catch (error: Exception) {
                step("fixture-check", "${error.javaClass.simpleName}: ${error.message}")
                throw error
            }
            val prefs = app.getSharedPreferences("android-updates", Context.MODE_PRIVATE)
            // A download an earlier run kept is installed without the early question, and that install ends this process.
            prefs.edit().clear().commit()
            val updates = UpdateManager(app, releases, selfUpdates = true)
            shell("logcat -c")
            // The owner's tap: one tap, and Android asks for its own approval here rather than after the download.
            compose.runOnIdle { updates.startUpdate(null, pluginAbsent = true, appOnly = true) }
            step("tap", "startUpdate")
            // The session the tap's approval answers exists while that dialog is up, so its id is read here rather than after the
            // answer: the 94 MB download runs from the tap, and the id is spent as soon as the verified file is staged into it.
            val tapSession = runCatching { compose.waitUntil(60_000) { prefs.getInt("preapproved_session_id", -1) >= 0 } }
                .let { prefs.getInt("preapproved_session_id", -1) }
            step("tap-session", tapSession.toString())
            val approved = approveTheTap()
            step("approved", approved.toString())
            val reachedInstall = runCatching {
                compose.waitUntil(180_000) {
                    prefs.getBoolean("pending_deferred", false) && prefs.getInt("pending_session_id", -1) == tapSession ||
                        updates.state.value.phase == UpdatePhase.Failed
                }
            }.isSuccess
            val ui: AppUpdateUi = updates.state.value
            step("state", "phase=${ui.phase} failure=${ui.failure?.name} installsOnLeave=${ui.installsOnLeave} reached=$reachedInstall preapproved=$approved")
            // Android's own record of the session: the flag that decides whether a second prompt can follow.
            val sessions = shell("dumpsys package installer")
            File(steps, "install-sessions.txt").writeText(sessions, Charsets.UTF_8)
            File(steps, "logcat.txt").writeText(shell("logcat -d -v brief"), Charsets.UTF_8)
            assertTrue("Android never asked for its own approval at the tap, so nothing could be pre-approved\n$log", approved)
            assertTrue("the tap never reached the install: phase=${ui.phase} failure=${ui.failure?.name}\n$log",
                ui.phase == UpdatePhase.Installing || updates.hasPendingInstall())
            assertTrue("the tap opened no pre-approved session, so nothing carried its yes\n$log", tapSession >= 0)
            assertEquals("the session waiting for Beacon to leave the front is the one the tap approved", tapSession, prefs.getInt("pending_session_id", -1))
            assertTrue("and it waits rather than asking again", prefs.getBoolean("pending_deferred", false))
            assertTrue("the install failed before Android could complete it\n$log", ui.phase != UpdatePhase.Failed)
            assertTrue("the install is not the one Android approved at the tap", ui.installsOnLeave || updates.hasPendingInstall())
            assertTrue("Android holds no session for this package", sessions.contains(app.packageName))
        } finally {
            ReleaseSigner.key = null
            served.close()
        }
    }
}
