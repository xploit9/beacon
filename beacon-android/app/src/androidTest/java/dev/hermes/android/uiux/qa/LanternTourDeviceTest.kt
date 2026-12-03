package dev.hermes.android.uiux.qa

import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.loginLiveTest
import dev.hermes.android.ui.settingsRoute
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** The seeded demo chat every capture opens (Maya's "Remember promise to Daniel"), so before and after compare like for like. */
private const val TOUR_CHAT = "20261020_191227_f513bd"

/**
 * design-129 Phase C before/after pictures against the isolated demo Hermes: the main screens, from one sign-in, in the theme of
 * tourTheme; the runner sets the app language and font scale. Read-only apart from the new chat the last picture opens (recorded
 * in shots.json for the demo cleanup). Arguments: beaconLanternTour=1, tourCase=<folder>, tourTheme=dark|light.
 */
class LanternTourDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<BeaconActivity>()
    private val args get() = InstrumentationRegistry.getArguments()
    private lateinit var vm: BeaconViewModel
    private val shots = JSONArray()

    private fun capture(index: Int, name: String) {
        compose.waitForIdle(); Thread.sleep(2_200); compose.waitForIdle()
        val dir = File(compose.activity.filesDir, "lantern-tour/${args.getString("tourCase", "default")}").apply { mkdirs() }
        val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val file = "%02d-%s.png".format(index, name)
        File(dir, file).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        shots.put(JSONObject().put("file", file).put("chat", vm.chat.value.sessionId))
        File(dir, "shots.json").writeText(shots.toString(2), Charsets.UTF_8)
    }

    @Test(timeout = 900_000) fun mainScreens() {
        assumeTrue(args.getString("beaconLanternTour") == "1")
        val credentials = JSONObject(File(compose.activity.filesDir, "live-auth.json").readText(Charsets.UTF_8).removePrefix("﻿"))
        val app = compose.activity.application as BeaconApplication
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        val origin = credentials.getString("origin")
        require(android.net.Uri.parse(origin).let { it.scheme == "https" && it.port == 8446 }) { "The tour only runs against the demo Hermes" }
        runBlocking { loginLiveTest(app, origin, credentials) }
        compose.runOnIdle { vm.connect(origin) }
        compose.waitUntil(90_000) { vm.ui.value.authenticated && vm.client != null && !vm.ui.value.loading }
        compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
        compose.waitUntil(30_000) { !vm.ui.value.setupWizard && !vm.ui.value.loading }
        assertEquals("default", vm.ui.value.profile)
        val theme = args.getString("tourTheme", "dark")
        require(theme in setOf("dark", "light"))
        lateinit var saved: kotlinx.coroutines.Job
        compose.runOnIdle { saved = vm.nativePreferences(json("theme" to theme, "reduced_motion" to true)) }
        runBlocking { saved.join() }
        compose.waitUntil(30_000) { vm.preferences.value.theme == theme }
        var index = 0
        fun screen(name: String, open: BeaconViewModel.() -> Unit) {
            compose.runOnIdle { vm.open() }
            check(vm.preferences.value.theme == theme) { "Theme drifted before $name" }
            capture(++index, name)
        }
        compose.runOnIdle { vm.toggleSessions(false); vm.tab("Chat"); vm.selectSession(TOUR_CHAT) }
        compose.waitUntil(30_000) { (vm.chat.value.sessionId == TOUR_CHAT || vm.chat.value.title.contains("Daniel")) && vm.chat.value.messages.size >= 2 }
        screen("chat") { }
        screen("drawer") { toggleSessions(true) }
        screen("assistant") { toggleSessions(false); tab("Beacon") }
        screen("settings") { tab("More") }
        screen("appearance") { more(settingsRoute("Appearance")) }
        screen("voice-calls") { more(settingsRoute("Voice & calls")) }
        screen("schedules") { tab("Tasks") }
        screen("files") { tab("Spaces") }
        screen("projects") { tab("Projects") }
        screen("kanban") { tab("Kanban") }
        // Last: a new chat stays selected afterwards.
        screen("empty-chat") { tab("Chat"); newChat() }
    }
}
