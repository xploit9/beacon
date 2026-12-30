package dev.hermes.android.updates

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.Release
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import java.util.Collections

/**
 * The app's update screen as the production app runs it. A debug build never updates itself (UpdateManager's selfUpdates), so the manager
 * is built with it on and the app's own [AppUpdateScreen] is composed around it. The release is the stored one and GitHub answers 304
 * (nothing new), so no test reaches GitHub. The app's update preferences are put back exactly after each test.
 */
internal class SelfUpdatingScreen(private val app: BeaconApplication) {
    private val prefs = app.getSharedPreferences("android-updates", Context.MODE_PRIVATE)
    private val saved = prefs.all.filterKeys { !it.startsWith("plugin_restart_") }
    init { restore() } // a run that was cut off leaves its waiting restart behind

    fun manager(release: Release, onApkRequest: () -> Unit = {}): UpdateManager {
        check(prefs.edit().putString("release", release.encode()).putString("etag", "\"migrate-129\"").remove("seen_code").remove("seen_sha").commit())
        return UpdateManager(app, GitHubReleases(http = OkHttpClient.Builder().addInterceptor { chain ->
            val apk = chain.request().url.encodedPath.endsWith(".apk")
            if (apk) onApkRequest()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (apk) 503 else 304)
                .message("Fixture").body("".toResponseBody()).build()
        }.build()), selfUpdates = true, installAllowed = { true })
    }

    /** A release as this debug build would see it: its own package and signer, which a published release can never carry. */
    fun release(version: Long, name: String, pluginVersion: String, commit: String, sha: String = "c".repeat(64), size: Long = 1_000_000) =
        Release(version, name, app.packageName, "https://github.com/xploit9/beacon/releases/download/v$name/Beacon-$name.apk", sha, size,
            ApkUpdater(app).signer(), pluginVersion, published = "2026-11-27T14:20:08Z", commit = commit)

    fun restore() {
        val edit = prefs.edit().clear()
        saved.forEach { (key, value) ->
            @Suppress("UNCHECKED_CAST")
            when (value) {
                is Boolean -> edit.putBoolean(key, value); is Int -> edit.putInt(key, value); is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value); is String -> edit.putString(key, value); is Set<*> -> edit.putStringSet(key, value as Set<String>)
            }
        }
        check(edit.commit())
    }

    companion object {
        fun capture(context: Context, folder: String, name: String) {
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
            val directory = java.io.File(context.filesDir, folder).apply { mkdirs() }
            java.io.File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
}

/**
 * 414: a phone can kill Beacon during the Hermes step, so that step's ongoing notice leaves by itself. A fixture Hermes answers every
 * request, and the notice is read from Android while the plugin install is on its way.
 */
class PluginStepNoticeDeviceTest {
    @Test(timeout = 120_000) fun theHermesStepNoticeTimesOut() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BeaconApplication
        if (android.os.Build.VERSION.SDK_INT >= 33)
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        val system = app.getSystemService(android.app.NotificationManager::class.java)
        val screen = SelfUpdatingScreen(app)
        val timeout = java.util.concurrent.atomic.AtomicLong(-1)
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val answer = when (request.url.encodedPath) {
                    "/api/plugins/beacon/mobile/plugin/version" -> """{"running":"1.2.8","installed":"1.2.8","gateway":"1.2.8"}"""
                    "/api/dashboard/agent-plugins/install" -> {
                        // Android lists a post a moment after notify() returns.
                        val until = android.os.SystemClock.elapsedRealtime() + 5_000
                        while (timeout.get() < 0 && android.os.SystemClock.elapsedRealtime() < until) {
                            system.activeNotifications.firstOrNull { it.id == 4202 && it.notification.extras.getBoolean(android.app.Notification.EXTRA_PROGRESS_INDETERMINATE) }
                                ?.let { timeout.set(it.notification.timeoutAfter) }
                            Thread.sleep(25)
                        }
                        """{"ok":false}"""
                    }
                    "/api/status" -> """{"gateway_running":true,"gateway_state":"running"}"""
                    else -> null
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (answer == null) 404 else 200).message("Fixture")
                    .body((answer ?: """{"detail":"Not Found"}""").toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val updates = screen.manager(screen.release(ApkUpdater(app).installedVersion(), "1.2.9", "1.2.9", "0123456789abcdef0123456789abcdef01234567"))
            updates.startUpdate(client)
            val until = android.os.SystemClock.elapsedRealtime() + 60_000
            while (timeout.get() < 0 && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(50)
            assertEquals(15 * 60_000L, timeout.get())
        } finally {
            client.closeNative()
            system.cancel(4202)
            screen.restore()
        }
    }
}

/** 414: a phone can kill Beacon during the download too, so that notice leaves by itself, and its Cancel removes it when no download runs any more. */
class DownloadNoticeDeviceTest {
    @Test(timeout = 60_000) fun aLeftDownloadNoticeTimesOutAndItsCancelRemovesIt() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BeaconApplication
        if (android.os.Build.VERSION.SDK_INT >= 33)
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        val system = app.getSystemService(android.app.NotificationManager::class.java)
        fun shown() = system.activeNotifications.firstOrNull { it.id == 4202 }?.notification
        fun await(done: () -> Boolean) {
            val until = android.os.SystemClock.elapsedRealtime() + 10_000
            while (!done() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(25)
        }
        try {
            // What a killed Beacon leaves: the notice, and an app in which no update runs.
            UpdateManager::class.java.getDeclaredMethod("postDownloadProgress", Long::class.java, Long::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(app.updates, 43L, 100L, "1.2.9")
            await { shown() != null }
            val notice = checkNotNull(shown()) { "No download notice" }
            assertEquals(15 * 60_000L, notice.timeoutAfter)
            notice.actions.single().actionIntent.send()
            await { shown() == null }
            assertEquals("Cancel removes the notice", null, shown())
        } finally { system.cancel(4202) }
    }
}

/** 414: "When Hermes is free" takes the ready notice's place with the step's, so the version may be announced again. */
class WhenFreeNoticeDeviceTest {
    @Test(timeout = 120_000) fun whenHermesIsFreeLeavesTheReadyNoticeDueAgain() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BeaconApplication
        val prefs = app.getSharedPreferences("android-updates", Context.MODE_PRIVATE)
        val screen = SelfUpdatingScreen(app)
        // Only a version newer than the installed one is ever announced.
        val version = ApkUpdater(app).installedVersion() + 1
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val answer = when (request.url.encodedPath) {
                    "/api/plugins/beacon/mobile/plugin/version" -> """{"running":"1.2.8","installed":"1.2.9","gateway":"1.2.8","can_wait":true}"""
                    "/api/plugins/beacon/admin/plugin/restart" -> """{"restart_waiting":true}"""
                    "/api/status" -> """{"gateway_running":true,"gateway_state":"running"}"""
                    else -> null
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (answer == null) 404 else 200).message("Fixture")
                    .body((answer ?: """{"detail":"Not Found"}""").toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val updates = screen.manager(screen.release(version, "1.2.9", "1.2.9", "0123456789abcdef0123456789abcdef01234567"))
            // The state after the ready notice was posted for this version.
            check(prefs.edit().putLong("notified_version", version).commit())
            updates.startUpdate(client, whenFree = true)
            val until = android.os.SystemClock.elapsedRealtime() + 60_000
            fun waiting() = updates.state.value.let { it.plugin.whenFree && it.release != null && it.phase == UpdatePhase.Available }
            while (!waiting() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(50)
            check(waiting()) { "The update never settled on waiting: ${updates.state.value}" }
            assertEquals(0L, prefs.getLong("notified_version", 0))
        } finally {
            client.closeNative()
            screen.restore()
        }
    }
}

/**
 * migrate-129 Part 2 (Root, 30 Nov): while Hermes runs a scheduled job, the update screen waits with its line and offers Update now.
 * Coming back to the screen retries the restart without force, and only the owner's tap on Update now resends it with force.
 * A fixture Hermes answers every request; nothing leaves the phone.
 */
class ScheduledJobUpdateScreenDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val waitingLine = "A scheduled job is running. Beacon updates when it ends."
    private val restarts = Collections.synchronizedList(mutableListOf<Boolean>())
    @Volatile private var installed = "1.2.8"
    @Volatile private var running = "1.2.8"
    @Volatile private var broken = false
    @Volatile private var refusePluginInstall = false
    private val pluginInstalls = java.util.concurrent.atomic.AtomicInteger()

    /** The hero's one button says [label]; the run settles its phase a moment after the row changes, so this is waited for, not read once. */
    private fun heroSays(label: String) = compose.onAllNodes(hasTestTag("update-primary") and hasText(label)).fetchSemanticsNodes().isNotEmpty()

    /** Waits for [ready]; on a timeout, says what the update and the hero were, which a bare timeout does not. */
    private fun waitFor(updates: UpdateManager, what: String, ms: Long, ready: () -> Boolean) {
        try { compose.waitUntil(ms) { ready() } } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val s = updates.state.value
            throw AssertionError("$what: phase=${s.phase} plugin=${s.plugin} hero=${heroActions(s, s.phase)} release=${s.release?.version} latest=${s.latest?.pluginVersion} failure=${s.failure} restarts=$restarts", e)
        }
    }

    private fun json(value: String) = value.toResponseBody("application/json".toMediaType())

    private fun fixtureHermes() = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val answer = if (broken) null else when (request.url.encodedPath) {
                "/api/plugins/beacon/mobile/plugin/version" -> JSONObject().put("running", running).put("installed", installed).put("gateway", running).toString()
                "/api/dashboard/agent-plugins/install" -> {
                    pluginInstalls.incrementAndGet()
                    if (refusePluginInstall) """{"ok":false}""" else { installed = "1.2.9"; """{"ok":true}""" }
                }
                "/api/plugins/beacon/admin/plugin/restart" -> {
                    val forced = JSONObject(Buffer().also { request.body?.writeTo(it) }.readUtf8().ifBlank { "{}" }).optBoolean("force")
                    restarts += forced
                    if (forced) """{"restart_started":true,"restart_action":"gateway-restart","restart_pid":321}"""
                    else """{"restart_started":false,"restart_error_code":"cron_running","job_id":"job-synthetic"}"""
                }
                "/api/plugins/beacon/admin/plugin/restart/status" -> { running = "1.2.9"; """{"pid":321,"running":false,"completed":true,"failed":false}""" }
                "/api/status" -> """{"gateway_running":true,"gateway_state":"running"}"""
                else -> null
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (broken) 500 else if (answer == null) 404 else 200).message("Fixture")
                .body(json(answer ?: """{"detail":"Not Found"}""")).build()
        }
    }

    @Test(timeout = 90_000) fun failedPluginInstallDoesNotDownloadOrInstallTheApp() {
        val app = compose.activity.application as BeaconApplication
        val screen = SelfUpdatingScreen(app)
        val client = fixtureHermes()
        refusePluginInstall = true
        val downloads = java.util.concurrent.atomic.AtomicInteger()
        val release = screen.release(ApkUpdater(app).installedVersion() + 1, "1.2.9", "1.2.9", "0123456789abcdef0123456789abcdef01234567")
        val installer = app.packageManager.packageInstaller
        val sessions = java.util.concurrent.atomic.AtomicInteger()
        val callback = object : android.content.pm.PackageInstaller.SessionCallback() {
            override fun onCreated(id: Int) { sessions.incrementAndGet() }
            override fun onBadgingChanged(id: Int) = Unit
            override fun onActiveChanged(id: Int, active: Boolean) = Unit
            override fun onProgressChanged(id: Int, progress: Float) = Unit
            override fun onFinished(id: Int, success: Boolean) = Unit
        }
        installer.registerSessionCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
        val updates = screen.manager(release) { downloads.incrementAndGet() }
        try {
            updates.startUpdate(client)
            waitFor(updates, "plugin refusal", 60_000) { updates.state.value.phase == UpdatePhase.Failed }
            compose.runOnIdle { }
            assertEquals(1, pluginInstalls.get())
            assertEquals(UpdateFailure.Plugin, updates.state.value.failure)
            assertEquals(0, downloads.get())
            assertEquals(0, sessions.get())
        } finally {
            installer.unregisterSessionCallback(callback)
            updates.cancel(); client.closeNative(); screen.restore()
        }
    }

    /** The app is current and only the plugin is old: a tap Hermes never answered says so, and Try again sends the update. */
    @Test(timeout = 180_000) fun aPluginUpdateHermesNeverAnsweredOffersTryAgain() {
        val app = compose.activity.application as BeaconApplication
        val screen = SelfUpdatingScreen(app)
        val client = fixtureHermes()
        try {
            val updates = screen.manager(screen.release(ApkUpdater(app).installedVersion(), "1.2.9", "1.2.9", "0123456789abcdef0123456789abcdef01234567"))
            compose.setContent { dev.hermes.android.ui.NativeLocalization("en") { BeaconTheme(dark = false) { Surface {
                AppUpdateScreen(updates, client, connected = true, pluginAbsent = false, callBusy = false)
            } } } }
            waitFor(updates, "Update", 30_000) { updates.state.value.plugin.status == PluginStatus.Available && heroSays("Update") }
            broken = true
            compose.onNodeWithTag("update-primary").performClick()
            waitFor(updates, "Try again", 60_000) { heroSays("Try again") }
            compose.onNodeWithText("Beacon on Hermes didn't update").assertIsDisplayed()
            compose.onAllNodesWithText("You're up to date").assertCountEquals(0)
            assertEquals("nothing was installed", "1.2.8", installed)
            broken = false
            compose.onNodeWithTag("update-primary").performClick()
            // Its run ends with the restart that waits; a case that left earlier handed the run to the next one.
            waitFor(updates, "the update went out", 60_000) { installed == "1.2.9" && updates.state.value.plugin.status == PluginStatus.Waiting }
        } finally {
            client.closeNative()
            screen.restore()
        }
    }

    @Test(timeout = 180_000) fun aRunningScheduledJobHoldsTheUpdateAndOnlyUpdateNowForcesIt() {
        val app = compose.activity.application as BeaconApplication
        val screen = SelfUpdatingScreen(app)
        val client = fixtureHermes()
        try {
            val updates = screen.manager(screen.release(ApkUpdater(app).installedVersion(), "1.2.9", "1.2.9", "0123456789abcdef0123456789abcdef01234567"))
            compose.setContent { dev.hermes.android.ui.NativeLocalization("en") { BeaconTheme(dark = false) { Surface {
                AppUpdateScreen(updates, client, connected = true, pluginAbsent = false, callBusy = false)
            } } } }
            waitFor(updates, "Update", 30_000) { updates.state.value.plugin.status == PluginStatus.Available && heroSays("Update") }
            compose.onNodeWithTag("update-primary").assertTextEquals("Update").performClick()

            // Hermes runs a scheduled job: the restart waits, with the line and Update now.
            waitFor(updates, "the wait with Update now", 60_000) { updates.state.value.plugin.scheduledJob && heroSays("Update now") }
            compose.onNodeWithText(waitingLine).assertIsDisplayed()
            SelfUpdatingScreen.capture(app, "scheduled-job-update", "1-waiting")
            assertEquals(listOf(false), restarts.toList())

            // Back on the screen, the waiting restart is tried again, and that retry never forces past the job.
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            waitFor(updates, "the retry on resume", 30_000) { restarts.size >= 2 && updates.state.value.plugin.scheduledJob && heroSays("Update now") }
            assertEquals(listOf(false, false), restarts.toList())
            compose.onNodeWithText(waitingLine).assertIsDisplayed()

            // The owner's tap: the same restart, sent with force, and the update finishes.
            compose.onNodeWithTag("update-primary").assertTextEquals("Update now").performClick()
            waitFor(updates, "Updated", 60_000) { updates.state.value.plugin.status == PluginStatus.Updated }
            assertEquals(listOf(false, false, true), restarts.toList())
            compose.onAllNodesWithText(waitingLine).assertCountEquals(0)
            SelfUpdatingScreen.capture(app, "scheduled-job-update", "2-updated")
        } finally {
            client.closeNative()
            screen.restore()
        }
    }
}

/**
 * migrate-129 Part 2: two accounts, one check each. The older account asks first and its version answer is held back until the newer
 * account's row stands; then it is let through. The newest check owns the row, so the row and Go back stay the newest account's.
 */
class TwoAccountsPluginCheckDeviceTest {
    /** [installed] and [running] as this account's Hermes answers; [asked] says the version was asked, and [held] holds that answer back. */
    private fun fixture(installed: String, running: String, held: java.util.concurrent.CountDownLatch? = null, asked: java.util.concurrent.CountDownLatch? = null) =
        BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val version = request.url.encodedPath == "/api/plugins/beacon/mobile/plugin/version"
                if (version) { asked?.countDown(); held?.await(60, java.util.concurrent.TimeUnit.SECONDS) }
                val answer = when {
                    version -> JSONObject().put("running", running).put("installed", installed).put("gateway", running).toString()
                    request.url.encodedPath == "/api/status" -> """{"gateway_running":true,"gateway_state":"running"}"""
                    else -> null
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (answer == null) 404 else 200).message("Fixture")
                    .body((answer ?: """{"detail":"Not Found"}""").toResponseBody("application/json".toMediaType())).build()
            }
        }

    @Test(timeout = 120_000) fun anOlderAccountsCheckDoesNotOverwriteTheNewerOnesRowOrGoBack() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BeaconApplication
        val screen = SelfUpdatingScreen(app)
        val olderAsked = java.util.concurrent.CountDownLatch(1)
        val olderAnswer = java.util.concurrent.CountDownLatch(1)
        val older = fixture("1.2.8", "1.2.8", held = olderAnswer, asked = olderAsked)
        val newer = fixture("1.2.9", "1.2.9")
        try {
            val updates = screen.manager(screen.release(ApkUpdater(app).installedVersion(), "1.2.9", "1.2.9", "0123456789abcdef0123456789abcdef01234567"))
            // The older account asks first and waits; the newer account asks next and its answer stands in the row.
            updates.refreshPlugin(older, absent = false)
            check(olderAsked.await(60, java.util.concurrent.TimeUnit.SECONDS)) { "the older account never asked for the version" }
            updates.refreshPlugin(newer, absent = false)
            val until = android.os.SystemClock.elapsedRealtime() + 60_000
            while (updates.state.value.plugin.installed != "1.2.9" && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(50)
            assertEquals("the newer account's row", "1.2.9", updates.state.value.plugin.installed)
            assertEquals(PluginStatus.UpToDate, updates.state.value.plugin.status)
            val stood = updates.state.value.plugin
            // The older account's answer arrives last and changes nothing: not the row, not Go back.
            olderAnswer.countDown()
            Thread.sleep(3_000)
            assertEquals(stood, updates.state.value.plugin)
            assertEquals("1.2.9", updates.state.value.plugin.installed)
            assertFalse("Go back stays the newer account's", updates.state.value.plugin.canGoBack)
        } finally {
            older.closeNative()
            newer.closeNative()
            screen.restore()
        }
    }
}
