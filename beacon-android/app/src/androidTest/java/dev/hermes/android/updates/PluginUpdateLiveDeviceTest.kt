package dev.hermes.android.updates

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.string
import dev.hermes.android.core.trustedOrigin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * migrate-129 Part 2 (Root, 30 Nov), live on the isolated demo Hermes: the app's update screen updates the Beacon plugin end to end. The
 * demo starts on a plugin that reports 1.2.7 (the plugin this lane delivers with only its plugin.yaml version lowered, deployed with
 * update-demo-plugin.py --from-worktree, so the restart the phone asks for is served by the delivered plugin); one tap on Update has Hermes'
 * own installer fetch the published 1.2.8 commit from GitHub, then restarts the gateway and the dashboard, and the new versions are read back.
 * Two things are set up, and only these: that start version, and the release Beacon checks (the real 1.2.8 facts: version, plugin version,
 * tag commit, APK checksum, under this debug build's package and signer, which a debug build needs). Everything after the tap is Hermes.
 * Opt-in: `beaconPluginUpdate=1` with the demo sign-in staged (device-test.py --isolated), signed in as loginLiveTest does.
 * migrate-129 Part 4: the same run against an isolated Hermes whose dashboard runs inside its gateway (Webapp), with the delivered plugin as the
 * target: `pluginFrom`, `pluginTo`, `pluginCommit` and `releaseCode` name the start, the release and its commit, and the staged sign-in may be
 * that Hermes' own synthetic one (purpose `migrate_isolated_hermes`). The defaults are Part 2's demo run.
 */
class PluginUpdateLiveDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun status(key: String, value: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString(key, value) })

    @Test(timeout = 900_000) fun theUpdateScreenUpdatesTheDemoPluginEndToEnd() {
        assumeTrue("Opt-in: --arg beaconPluginUpdate=1", InstrumentationRegistry.getArguments().getString("beaconPluginUpdate") == "1")
        val app = compose.activity.application as BeaconApplication
        val file = File(app.filesDir, "live-auth.json")
        assumeTrue("the demo sign-in is staged (device-test.py --isolated)", file.isFile)
        val credentials = JSONObject(file.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        check(file.delete() && credentials.string("purpose") in setOf("beacon_visual_tour_demo", "migrate_isolated_hermes"))
        val origin = trustedOrigin(credentials.getString("origin"))
        // The same sign-in the demo live tests make (loginLiveTest), kept as this test's own client: the update screen needs only a signed-in client.
        val client = dev.hermes.android.data.BeaconClient(dev.hermes.android.data.AuthContext(origin, emptyList()))
        runBlocking {
            client.login(credentials.getString("password"), username = credentials.getString("username"))
            run(app, client)
        }
    }

    private suspend fun run(app: BeaconApplication, client: dev.hermes.android.data.BeaconClient) = kotlinx.coroutines.coroutineScope {
        val screen = SelfUpdatingScreen(app)
        val args = InstrumentationRegistry.getArguments()
        val from = args.getString("pluginFrom") ?: "1.2.7"
        val to = args.getString("pluginTo") ?: "1.2.8"
        val commit = args.getString("pluginCommit") ?: "9a37d8adff0a533bd339c413343e99aecb1b0517"
        val code = args.getString("releaseCode")?.toLong() ?: 154L
        try {
            val before = HermesPluginUpdater(client).version()
            status("before", before.toString())
            assertEquals("Hermes must start on a plugin that reports $from", from, before.installed)
            val updates = screen.manager(screen.release(code, to, to, commit,
                sha = "a1a5fbbd9a3e10d1f2e4895a01877d7e9693ffbc7c3e51ec21169b38d1ecf0ea", size = 12_060_120))
            compose.setContent { dev.hermes.android.ui.NativeLocalization("en") { BeaconTheme(dark = false) { Surface {
                AppUpdateScreen(updates, client, connected = true, pluginAbsent = false, callBusy = false)
            } } } }
            // Every change the update goes through, with its time, for the report.
            val started = System.currentTimeMillis()
            val timeline = mutableListOf<String>()
            val watcher = launch(Dispatchers.Default) {
                var last = ""
                updates.state.collect { s ->
                    val now = "${s.plugin.status} ${s.plugin.installed}->${s.plugin.target} " +
                        s.pluginSteps.joinToString(" ") { "${it.step}:${it.state}${if (it.note.isBlank()) "" else "(${it.note})"}" }
                    if (now != last) { last = now; val line = "+${(System.currentTimeMillis() - started) / 1000}s $now"; synchronized(timeline) { timeline += line }; status("timeline", line) }
                }
            }
            compose.waitUntil(60_000) { updates.state.value.plugin.status == PluginStatus.Available &&
                compose.onAllNodes(hasTestTag("update-primary") and hasText("Update")).fetchSemanticsNodes().isNotEmpty() }
            SelfUpdatingScreen.capture(app, "plugin-update-e2e", "1-available")
            compose.onNodeWithTag("update-primary").assertTextEquals("Update").performClick()
            val settled = setOf(PluginStatus.Updated, PluginStatus.UpToDate, PluginStatus.Failed, PluginStatus.Restart, PluginStatus.RestartFailed,
                PluginStatus.DashboardFailed, PluginStatus.Busy, PluginStatus.Waiting)
            var shot = 2
            var lastSteps = ""
            compose.waitUntil(600_000) {
                val s = updates.state.value
                val steps = s.pluginSteps.joinToString { "${it.step}:${it.state}" }
                if (steps != lastSteps) { lastSteps = steps; SelfUpdatingScreen.capture(app, "plugin-update-e2e", "${shot++}-steps") }
                s.plugin.status in settled
            }
            SelfUpdatingScreen.capture(app, "plugin-update-e2e", "${shot}-end")
            watcher.cancel()
            status("end", updates.state.value.plugin.toString())
            assertEquals(synchronized(timeline) { timeline.joinToString("\n") }, PluginStatus.Updated, updates.state.value.plugin.status)
            val after = HermesPluginUpdater(client).version()
            status("after", after.toString())
            assertEquals(to, after.running)
            assertEquals(to, after.installed)
            if (after.gateway.isNotBlank()) assertEquals(to, after.gateway)
        } finally {
            client.closeNative()
            screen.restore()
        }
    }
}
