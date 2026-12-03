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
    private val saved = prefs.all.toMap()

    fun manager(release: Release): UpdateManager {
        check(prefs.edit().putString("release", release.encode()).putString("etag", "\"migrate-129\"").remove("seen_code").remove("seen_sha").commit())
        return UpdateManager(app, GitHubReleases(http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(304).message("Not Modified").body("".toResponseBody()).build()
        }.build()), selfUpdates = true)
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
            val answer = when (request.url.encodedPath) {
                "/api/plugins/beacon/mobile/plugin/version" -> JSONObject().put("running", running).put("installed", installed).put("gateway", running).toString()
                "/api/dashboard/agent-plugins/install" -> { installed = "1.2.9"; """{"ok":true}""" }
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
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (answer == null) 404 else 200).message("Fixture")
                .body(json(answer ?: """{"detail":"Not Found"}""")).build()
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
