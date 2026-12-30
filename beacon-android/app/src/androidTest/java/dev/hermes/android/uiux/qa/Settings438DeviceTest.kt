package dev.hermes.android.uiux.qa

import android.graphics.Bitmap
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import dev.hermes.android.data.newProfileBody
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.ui.checkupJob
import dev.hermes.android.ui.fetchCheckupCrons
import dev.hermes.android.ui.settingsRoute
import dev.hermes.android.ui.updateCheckups
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** The live demo only: a disposable second profile leaves the assistant's check-ins in charge. */
class Settings438DeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()

    @Test(timeout = 900_000) fun checkupCallsFollowTheAssistantWhileAnotherProfileIsActive() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("beaconLiveService") == "1" && signIn.staged)
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        if (!vm.ui.value.connected) runBlocking { compose.runOnIdle { vm.connect(signIn.origin) }.join() }
        compose.waitUntil(90_000) { vm.ui.value.connected && vm.client != null && !vm.ui.value.restoringSession }
        val admin = checkNotNull(vm.client).detached()
        val assistant = admin.scope.profile
        val other = "qa-" + UUID.randomUUID().toString().replace("-", "")
        fun mark(phase: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("settings438_phase", phase) })
        mark("profile=$other")
        var created = false
        var enabled = false
        try {
            check(runBlocking { checkupJob(fetchCheckupCrons(admin, assistant)) } == null) { "Demo already has a check-in task" }
            created = runBlocking { admin.nativeRequest("/api/profiles", "POST", newProfileBody(other, assistant, "Check-in fixture")).optBoolean("ok") }
            check(created)
            check(InstrumentationRegistry.getArguments().getString("settings438FailAfterCreate") != "1") { "Cleanup probe: intentional assertion failure" }
            runBlocking { compose.runOnIdle { vm.setAssistantProfile(assistant) }.join() }
            runBlocking { compose.runOnIdle { vm.switchProfile(other) }.join() }
            compose.waitUntil(90_000) { vm.client?.scope?.profile == other && vm.ui.value.connected }
            mark("switched")
            compose.runOnIdle { vm.tab("Chat"); vm.toggleSessions(false) }
            mark("opening chat")
            compose.runOnIdle { vm.newChat() }
            val sourceScope = BeaconViewModel::class.java.getDeclaredField("sourceScope").apply { isAccessible = true }
            compose.waitUntil(90_000) {
                val source = sourceScope.get(vm) as? Scope
                source?.profile == other && source.session.isNotBlank() && source.session == vm.chat.value.sessionId
            }
            mark("session open")
            compose.runOnIdle { vm.more(settingsRoute("Assistant")) }
            compose.waitUntil(30_000) { vm.ui.value.tab == "More" && vm.ui.value.morePage == settingsRoute("Assistant") }
            compose.waitUntil(45_000) {
                runCatching {
                    compose.onNodeWithTag("assistant-settings").performScrollToNode(hasTestTag("assistant-checkups-toggle"))
                    compose.onNodeWithTag("assistant-checkups-toggle").assertIsEnabled().assertIsOff()
                }.isSuccess
            }
            enabled = true
            compose.onNodeWithTag("assistant-checkups-toggle").performClick()
            compose.waitUntil(60_000) { runCatching { compose.onNodeWithTag("assistant-checkups-toggle").assertIsOn() }.isSuccess }
            runBlocking {
                check(checkupJob(fetchCheckupCrons(admin, assistant)) != null) { "Assistant profile has no check-in task" }
                check(checkupJob(fetchCheckupCrons(admin, other)) == null) { "The other profile received a check-in task" }
            }
            mark("assistant task confirmed")
            val image = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            try {
                val file = File(compose.activity.filesDir, "settings-s3/438-live/checkup-on.png")
                file.parentFile?.mkdirs()
                file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        } finally {
            try {
                if (enabled) runBlocking {
                    val task = checkupJob(fetchCheckupCrons(admin, assistant))
                    if (task != null) updateCheckups(admin, assistant, "/api/crons/delete", json("job_id" to task.string("id")))
                    check(checkupJob(fetchCheckupCrons(admin, assistant)) == null) { "Check-in cleanup was not confirmed" }
                }
            } finally {
                try {
                    if (created) runBlocking {
                        check(admin.nativeRequest("/api/profiles/$other", "DELETE").optBoolean("ok"))
                        mark("profile deleted")
                    }
                } finally { admin.closeNative() }
            }
        }
    }
}
