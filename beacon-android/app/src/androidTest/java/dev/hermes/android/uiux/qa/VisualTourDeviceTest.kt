package dev.hermes.android.uiux.qa

import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.loginLiveTest
import dev.hermes.android.ui.assertReadingStops
import dev.hermes.android.ui.settingsRoute
import dev.hermes.android.ui.settingsSearchRoutes
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Opt-in visual tour against the isolated demo Hermes: opens every Settings page and the main screens through the
 * app's own navigation and saves one screenshot each. Read-only: nothing is saved on the server.
 * Arguments: beaconVisualTour=1, tourCase=<folder name>, tourTheme=dark|light, tourWalkSetup=1 on a fresh fixture.
 */
class VisualTourDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<BeaconActivity>()
    private val args get() = InstrumentationRegistry.getArguments()
    private lateinit var vm: BeaconViewModel
    private val shots = JSONArray()
    private val drawerCaptures = setOf("Drawer", "Bot Mode drawer")

    private fun capture(index: Int, name: String) {
        compose.waitForIdle()
        // Lets cache-first pages finish their background refresh before the picture.
        Thread.sleep(2_500)
        compose.waitForIdle()
        compose.assertReadingStops(name)
        if (name !in drawerCaptures) check(!vm.ui.value.showSessions) { "The drawer is still open over $name" }
        val dir = File(compose.activity.filesDir, "visual-tour/${args.getString("tourCase", "default")}").apply { mkdirs() }
        val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val file = "%02d-%s.png".format(index, name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-'))
        File(dir, file).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
        shots.put(JSONObject().put("file", file).put("screen", name))
        File(dir, "shots.json").writeText(shots.toString(2), Charsets.UTF_8)
    }

    @Test(timeout = 900_000) fun everySettingsPageAndMainScreen() {
        assumeTrue(args.getString("beaconVisualTour") == "1")
        val credentials = JSONObject(File(compose.activity.filesDir, "live-auth.json").readText(Charsets.UTF_8).removePrefix("﻿"))
        val app = compose.activity.application as BeaconApplication
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        // Only the isolated demo Hermes (served on 8446) is ever signed in to.
        val origin = credentials.getString("origin")
        require(android.net.Uri.parse(origin).let { it.scheme == "https" && it.port == 8446 }) { "The tour only runs against the demo Hermes" }
        var index = 0
        val walkSetup = args.getString("tourWalkSetup") == "1"
        if (walkSetup) {
            compose.waitUntil(30_000) { vm.ui.value.setupWizard && vm.ui.value.setupStep == "connect" }
            capture(++index, "Setup connect")
            compose.onNodeWithTag("setup-address").performTextInput(origin)
            compose.onNodeWithTag("setup-connect").performClick()
            compose.waitUntil(60_000) { vm.ui.value.setupStep == "signin" && !vm.ui.value.loading }
            capture(++index, "Setup sign in")
        }
        runBlocking { loginLiveTest(app, origin, credentials) }
        compose.runOnIdle { vm.connect(origin) }
        compose.waitUntil(90_000) {
            vm.ui.value.authenticated && vm.client != null && !vm.ui.value.loading &&
                // A saved-screen restore publishes authenticated before connect computes the wizard step; wait for that step.
                (!walkSetup || vm.ui.value.setupStep !in setOf("connect", "probe", "signin"))
        }
        if (walkSetup) {
            for ((step, action) in listOf(
                "voice-provider" to "setup-voice-skip",
                "voice-customize" to "setup-voice-customize-continue",
                "permission-microphone" to "setup-permission-skip",
                "permission-notifications" to "setup-permission-skip",
                "permission-full-screen" to "setup-permission-skip",
            )) {
                if (vm.ui.value.setupStep != step) continue
                capture(++index, "Setup $step")
                compose.onNodeWithTag(action).performClick()
                compose.waitUntil(30_000) { vm.ui.value.setupStep != step }
            }
            assertEquals("done", vm.ui.value.setupStep)
            capture(++index, "Setup done")
            val keep = compose.onNodeWithTag("setup-keep-connected")
            if (keep.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On) {
                keep.performScrollTo().performClick()
            }
            compose.onNodeWithTag("setup-finish").performClick()
        } else {
            compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
        }
        compose.waitUntil(30_000) { !vm.ui.value.setupWizard && !vm.ui.value.loading }
        if (walkSetup) {
            // finishSetupWizard already selected Chat and started the first chat. Let that create settle before any other
            // navigation: a second tab("Chat") while it is in flight advances navigationGeneration, so the create finishes
            // without selecting the chat it made.
            compose.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() || vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
        }
        assertEquals("default", vm.ui.value.profile)
        args.getString("tourTheme")?.let { theme ->
            require(theme in setOf("dark", "light"))
            lateinit var saved: kotlinx.coroutines.Job
            compose.runOnIdle { saved = vm.nativePreferences(json("theme" to theme, "reduced_motion" to true)) }
            runBlocking { saved.join() }
            // A refresh in flight from the previous case can land after the save: wait until the theme is really applied.
            compose.waitUntil(30_000) { vm.preferences.value.theme == theme }
        }
        /** Turns Bot Mode [on] or off with the Bots switch and waits until the switch has finished. */
        fun botMode(on: Boolean) {
            compose.runOnIdle { if (vm.ui.value.botModeEnabled != on) vm.navigate("Bots") }
            compose.waitUntil(30_000) { vm.ui.value.botModeEnabled == on && !vm.ui.value.botModeSwitching }
        }
        fun screen(name: String, open: BeaconViewModel.() -> Unit) {
            compose.runOnIdle { vm.open() }
            if (name !in drawerCaptures) {
                // The sidebar overlays a narrow window: wait for the destination, then close it explicitly and prove the
                // screen is the evidence, not the drawer over it (same rule as SettingsS3DeviceTest).
                compose.waitForIdle()
                compose.runOnIdle { if (vm.ui.value.showSessions) vm.toggleSessions(false) }
                compose.waitUntil(10_000) { !vm.ui.value.showSessions }
            }
            // Never capture a case in the wrong theme: fail instead (the light case was once captured dark).
            args.getString("tourTheme")?.let { theme -> check(vm.preferences.value.theme == theme) { "Theme drifted to ${vm.preferences.value.theme} before $name" } }
            capture(++index, name)
        }
        // Every case starts outside Bot Mode (an earlier case may have left it on), so Chat and the drawer compare across cases.
        botMode(false)
        screen("Chat") { if (ui.value.tab != "Chat") tab("Chat") }
        screen("Drawer") { toggleSessions(true) }
        screen("Model picker") { toggleSessions(false); if (ui.value.tab != "Chat") tab("Chat"); openCatalog("Model & provider") }
        screen("Reasoning") { openCatalog("Reasoning") }
        screen("Assistant chat") { closeCatalog(); tab("Beacon") }
        screen("Settings") { tab("More") }
        for (name in settingsSearchRoutes) screen(name) { more(settingsRoute(name)) }
        screen("Profile memory") { more("Memory") }
        screen("Commands") { more("Commands") }
        screen("Session usage") { more("Session usage") }
        screen("Schedules") { tab("Tasks") }
        screen("Files") { tab("Spaces") }
        screen("Projects") { tab("Projects") }
        screen("Kanban") { tab("Kanban") }
        // Bot Mode last: switching it on changes what the drawer and tabs show, so nothing captured after it is affected.
        screen("Bot Mode") { more("Bots") }
        // The Bots tile is the Bot Mode switch: turned on, the drawer shows Bot Mode's own top (New bot, New space, the switch).
        botMode(true)
        screen("Bot Mode drawer") { toggleSessions(true) }
        botMode(false)
    }
}
