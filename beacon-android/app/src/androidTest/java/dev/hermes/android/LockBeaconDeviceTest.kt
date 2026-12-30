package dev.hermes.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.ActivityInfo
import android.app.PictureInPictureParams
import android.app.Activity
import android.content.res.Configuration
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.WindowManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.lifecycle.Lifecycle
import dev.hermes.android.agentphone.APPROVAL_GUARD_MS
import dev.hermes.android.agentphone.AgentApprovalActivity
import dev.hermes.android.agentphone.AgentApprovals
import dev.hermes.android.agentphone.AgentPhoneLogActivity
import dev.hermes.android.agentphone.AgentPhoneActivity
import dev.hermes.android.agentphone.ApprovalLink
import dev.hermes.android.agentphone.PaymentConfirmStore
import dev.hermes.android.agentphone.PaymentUnlock
import dev.hermes.android.phone.HandledRequests
import dev.hermes.android.phone.HermesPhoneCard
import dev.hermes.android.phone.HermesPhoneEngine
import dev.hermes.android.phone.HermesPhoneRequest
import dev.hermes.android.phone.HermesPhoneRequests
import dev.hermes.android.phone.PhoneCard
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.phone.PhoneLink
import dev.hermes.android.phone.PhoneOutcome
import dev.hermes.android.phone.PhonePrepared
import dev.hermes.android.phone.PhoneRequestAction
import dev.hermes.android.phone.RealPhoneTools
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.AgentPhoneAnswer
import dev.hermes.android.data.AgentPhoneEndpoint
import dev.hermes.android.push.serviceText
import dev.hermes.android.share.ShareActivity
import dev.hermes.android.ui.ChatVideoActivity
import dev.hermes.android.ui.ChatVideoCache
import dev.hermes.android.ui.ChatVideoPlayback
import dev.hermes.android.ui.LockGate
import dev.hermes.android.ui.LockLeave
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.VideoPoster
import dev.hermes.android.ui.VideoPositions
import dev.hermes.android.ui.bootCount
import dev.hermes.android.voice.CallState
import dev.hermes.android.core.digest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 270, Root review 15 Dec 2026 (Must 1): the cover used to be two plain activity fields, so a fold, a rotation or a killed
 * process opened the chats. Two cases, two runs — the fold on the phone in front of the owner, and the cold start after a
 * process the phone killed in the background (`am kill` between the two, done by whoever drives these runs).
 *
 * Drives the activity itself rather than a rule-launched one, because the cold start must be decided from a leave the process
 * wrote *before* it launches: [createEmptyComposeRule] tests the composition of whatever is on screen.
 */
class LockBeaconDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BeaconApplication
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private var restoreSize: String? = null
    private var restoreNight: String? = null
    private var savedPreferences: androidx.datastore.preferences.core.Preferences? = null

    /** A run another lane had cut short can leave its server saved here, and connecting to that ends this test's call, which has no account. */
    @Before fun forgetASavedServer() = runBlocking<Unit> {
        savedPreferences = app.preferences.data.first()
        app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
    }

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use { fd ->
        ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().readText().trim()
    }

    /**
     * The Settings row's own write, waited for: the screen reads the stored value, not this test's memory of it. The row writes
     * [LockLeaveStore] alone (pass 4, item 3: the store a cold start's cover is decided from is the one store the choice lives in),
     * so that is also what the run waits on.
     */
    private fun setLock(choice: String) = runBlocking {
        LockLeaveStore.writeChoice(app, choice)
        while (LockLeaveStore.choice(app) != choice) SystemClock.sleep(50)
    }

    private fun covered() = compose.onAllNodesWithTag("beacon-locked").fetchSemanticsNodes().isNotEmpty()

    @Test fun aPastedKeyWhoseSaveEndsBehindAnotherAppComesOffWhenBeaconIsBackInFront() {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            fun focused(check: () -> Boolean = { true }): Boolean {
                var result = false
                beacon.onActivity { result = it.hasWindowFocus() && check() }
                return result
            }
            compose.waitUntil("Beacon has the clipboard focus", 20_000) { focused() }
            var pastedAt: Long? = null
            beacon.onActivity {
                clipboard.setPrimaryClip(ClipData.newPlainText("synthetic-275", "synthetic-275-behind"))
                pastedAt = checkNotNull(clipboard.primaryClipDescription).timestamp
            }
            try {
                beacon.moveToState(Lifecycle.State.CREATED)
                beacon.onActivity {
                    assertFalse("Beacon lost focus before the save completed", it.hasWindowFocus())
                    assertEquals("Android withholds the clipboard while the window is behind", null, clipboard.primaryClipDescription)
                    dev.hermes.android.ui.clearPastedSecret(clipboard, pastedAt)
                }
                beacon.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil("Beacon's focus callback cleared the owed clip", 10_000) { focused { !clipboard.hasPrimaryClip() } }
            } finally {
                beacon.moveToState(Lifecycle.State.RESUMED)
                beacon.onActivity { if (clipboard.primaryClipDescription?.timestamp == pastedAt) clipboard.clearPrimaryClip() }
            }
        }
    }

    /** The Unlock button in the activity's own Compose tree, including an activity Android launched through `am start`. */
    private fun coveredInWindow(activity: Activity): Boolean {
        var shown = false
        instrumentation.runOnMainSync {
            val decor = activity.window.decorView
            val nodes = composeRoot(decor)?.semanticsOwner?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
            shown = nodes.any {
                it.config.getOrNull(SemanticsProperties.TestTag) == "beacon-unlock" &&
                    it.boundsInWindow.width > 0f && it.boundsInWindow.height > 0f
            }
        }
        return shown
    }

    private fun liveBeacon(inPip: Boolean? = null): BeaconActivity? {
        var found: BeaconActivity? = null
        instrumentation.runOnMainSync {
            found = listOf(Stage.RESUMED, Stage.PAUSED, Stage.STARTED, Stage.STOPPED, Stage.CREATED).asSequence()
                .flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it).asSequence() }
                .filterIsInstance<BeaconActivity>()
                .distinct()
                .firstOrNull { inPip == null || it.isInPictureInPictureMode == inPip }
        }
        return found
    }

    private fun pipOwner(): android.app.Activity? {
        var owner: android.app.Activity? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { owner = LockLeaveStore.pipActivity?.get() }
        return owner
    }

    private fun setGateLeftAt(activity: android.app.Activity, value: Long) {
        val gate = activity.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(activity)
        gate.javaClass.getDeclaredField("leftAt").apply { isAccessible = true }.setLong(gate, value)
    }

    private fun setGateAway(activity: android.app.Activity, value: Boolean) {
        val gate = activity.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(activity)
        gate.javaClass.getDeclaredField("awaySince").apply { isAccessible = true }.setBoolean(gate, value)
    }

    private fun unlockGate(activity: android.app.Activity) {
        val gate = activity.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(activity) as LockGate
        gate.unlocked()
    }

    private class ApprovalFake : AgentPhoneEndpoint {
        val decisions = CopyOnWriteArrayList<JSONObject>()

        override suspend fun call(method: String, route: String, body: JSONObject?, timeoutMillis: Long): AgentPhoneAnswer {
            if (method == "GET") return AgentPhoneAnswer(200, JSONObject().put("approvals", JSONArray().put(
                JSONObject().put("id", "27000000000000000000000000000002").put("kind", "agent_phone_action")
                    .put("risk", "payment").put("app", "Example Shop").put("label", "Buy synthetic item")
                    .put("amount", "GBP 12.40").put("expires_in_seconds", 110))))
            decisions += body ?: JSONObject()
            return AgentPhoneAnswer(200, JSONObject().put("approved", true))
        }
    }

    private fun openApproval(fake: ApprovalFake): ActivityScenario<AgentApprovalActivity> {
        AgentApprovals.testLink = ApprovalLink("lock-test-${System.nanoTime()}", fake)
        return ActivityScenario.launch(AgentApprovalActivity.intent(app, null, null))
    }

    private fun waitForTag(tag: String) = compose.waitUntil(30_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }

    private fun assertApprovalHidden() {
        assertTrue("the shared cover is shown", covered())
        for (tag in listOf("agent-approval-scrim", "agent-approval-card", "agent-approval-yes", "agent-approval-no", "agent-approval-amount", "agent-approval-purpose"))
            assertTrue("$tag stays hidden while locked", compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
        for (text in listOf("GBP 12.40", "Buy synthetic item"))
            assertTrue("$text stays hidden while locked", compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty())
    }

    private fun assertVideoHidden() {
        assertTrue("the shared cover is shown", covered())
        for (tag in listOf("chat-video-fullscreen", "chat-video-surface", "chat-video-gestures", "chat-video-toggle"))
            assertTrue("$tag stays hidden while locked", compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
        assertTrue("the video title stays hidden while locked", compose.onAllNodesWithText("synthetic.mp4").fetchSemanticsNodes().isEmpty())
    }

    private fun videoPlayback(): ChatVideoPlayback {
        val origin = Scope("https://example.com", "owner", "lock-test-${System.nanoTime()}", "synthetic")
        val reference = NativeReference.ExternalMedia("https://example.com/synthetic.mp4".toHttpUrl())
        return ChatVideoPlayback(app, "lock-video-${System.nanoTime()}", origin, "synthetic.mp4", "video/mp4", reference, null,
            ChatVideoCache.version(origin), VideoPoster(null, 1_000L, 16f / 9f), false, "default")
    }

    private data class LocalVideo(val player: ChatVideoPlayback, val folder: File)

    private fun localAudioVideo(): LocalVideo {
        val scope = Scope("https://example.com", "owner", "lock-test-${System.nanoTime()}", "synthetic")
        val path = "/synthetic-${System.nanoTime()}.wav"
        val account = Scope(scope.origin, scope.owner, "", "", scope.nativeProvider).key
        val folder = File(app.filesDir, "received/$account/${(scope.key + "\u0000" + path).digest()}").apply { mkdirs() }
        val file = File(folder, "synthetic.wav")
        file.writeBytes(silentWav(seconds = 30))
        File(folder, ".record.json").writeText(JSONObject().put("size", file.length()).put("mime", "audio/wav")
            .put("used", System.currentTimeMillis()).put("file", file.name).toString())
        val reference = NativeReference.LocalMedia(path, scope.session, null)
        val player = ChatVideoPlayback(app, "lock-video-${System.nanoTime()}", scope, "synthetic.wav", "audio/wav", reference, null,
            ChatVideoCache.version(scope), VideoPoster(null, 30_000L, 16f / 9f), false, "default")
        return LocalVideo(player, folder)
    }

    private fun silentWav(seconds: Int): ByteArray {
        val rate = 8_000
        val bytes = rate * 2 * seconds
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + bytes); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(bytes)
        }.array()
    }

    private fun resumedBeacon(): BeaconActivity? {
        var found: BeaconActivity? = null
        instrumentation.runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<BeaconActivity>().lastOrNull()
        }
        return found
    }

    private fun resumedApproval(): AgentApprovalActivity? {
        var found: AgentApprovalActivity? = null
        instrumentation.runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<AgentApprovalActivity>().lastOrNull()
        }
        return found
    }

    private fun resumedPhone(): AgentPhoneActivity? {
        var found: AgentPhoneActivity? = null
        instrumentation.runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<AgentPhoneActivity>().lastOrNull()
        }
        return found
    }

    private fun resumedVideo(): ChatVideoActivity? {
        var found: ChatVideoActivity? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<ChatVideoActivity>().lastOrNull()
        }
        return found
    }

    private fun recreateVideo(old: ChatVideoActivity): ChatVideoActivity {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { old.recreate() }
        compose.waitUntil(30_000) { resumedVideo()?.let { it !== old } == true }
        return checkNotNull(resumedVideo())
    }

    private fun finishResumedVideos() {
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<ChatVideoActivity>().forEach { it.finish() }
        }
        runCatching { compose.waitUntil(10_000) { resumedVideo() == null } }
    }

    private fun withVideo(block: (ChatVideoPlayback, ChatVideoActivity) -> Unit) {
        ActivityScenario.launch(ShareActivity::class.java).use { host ->
            var player: ChatVideoPlayback? = null
            try {
                host.onActivity {
                    player = videoPlayback()
                    player!!.openFull(it)
                }
                compose.waitUntil(30_000) { resumedVideo() != null }
                compose.waitUntil(30_000) {
                    resumedVideo()?.resources?.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE
                }
                try {
                    block(checkNotNull(player), checkNotNull(resumedVideo()))
                } finally {
                    finishResumedVideos()
                }
            } finally {
                instrumentation.runOnMainSync { player?.close() }
            }
        }
    }

    private fun withPlayingVideo(block: (ChatVideoPlayback, ChatVideoActivity) -> Unit) {
        ActivityScenario.launch(ShareActivity::class.java).use { host ->
            var local: LocalVideo? = null
            try {
                host.onActivity {
                    local = localAudioVideo()
                    local!!.player.openFull(it)
                }
                compose.waitUntil(30_000) { resumedVideo() != null }
                compose.waitUntil(30_000) {
                    resumedVideo()?.resources?.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE
                }
                val player = checkNotNull(local).player
                val video = checkNotNull(resumedVideo())
                compose.waitUntil(30_000) { player.playing }
                compose.waitUntil(30_000) { player.position >= 1_500L }
                try {
                    block(player, video)
                } finally {
                    finishResumedVideos()
                }
            } finally {
                instrumentation.runOnMainSync { local?.player?.close() }
                local?.let { cleanupLocalVideo(it) }
            }
        }
    }

    private fun cleanupLocalVideo(local: LocalVideo) {
        app.getSharedPreferences("chat-video-position", 0).edit().remove(local.player.key).remove("${local.player.key}-time").apply()
        local.folder.listFiles().orEmpty().forEach { it.delete() }
        local.folder.delete()
    }

    private fun withVideoPip(lock: String = "off", block: (ChatVideoPlayback, ChatVideoActivity) -> Unit) {
        setLock(lock)
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        withVideo { player, video ->
            waitForTag("chat-video-fullscreen")
            assertFalse(covered())
            InstrumentationRegistry.getInstrumentation().runOnMainSync { video.onPictureInPictureModeChanged(true, Configuration()) }
            compose.waitForIdle()
            assertEquals("video PiP owns the single PiP slot", video, pipOwner())
            block(player, video)
        }
    }

    @Test fun lockedBeaconKeepsTheNotificationLogCoveredAfterStopping() {
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { covered() }
            beacon.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            ActivityScenario.launch<AgentPhoneLogActivity>(AgentPhoneLogActivity.intent(app, null)).use {
                compose.waitUntil(30_000) { covered() }
                assertTrue(compose.onAllNodesWithTag("agent-phone-log").fetchSemanticsNodes().isEmpty())
            }
        }
    }

    @Test fun logOpensWithLockOffOrWithinTheGracePeriod() {
        for (choice in listOf("off", "1m")) {
            setLock(choice)
            LockLeaveStore.locked = false
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
            ActivityScenario.launch<AgentPhoneLogActivity>(AgentPhoneLogActivity.intent(app, null)).use {
                compose.waitUntil(30_000) { compose.onAllNodesWithTag("agent-phone-log").fetchSemanticsNodes().isNotEmpty() }
                assertFalse(covered())
            }
        }
    }

    @Test fun logOpenedFromAnOpenBeaconIgnoresAnOldLeave() {
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        ActivityScenario.launch(BeaconActivity::class.java).use {
            compose.waitUntil(30_000) { !covered() }
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
            ActivityScenario.launch<AgentPhoneLogActivity>(AgentPhoneLogActivity.intent(app, null)).use {
                compose.waitUntil(30_000) { compose.onAllNodesWithTag("agent-phone-log").fetchSemanticsNodes().isNotEmpty() }
                assertFalse(covered())
            }
        }
    }

    @Test fun immediateReturnWithAtOnceCoversTheLog() {
        setLock("now")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { covered() }
            beacon.onActivity { LockLeaveStore.locked = false; LockLeaveStore.recordLeave(it) }
            compose.waitUntil(30_000) { !covered() }
            beacon.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            ActivityScenario.launch<AgentPhoneLogActivity>(AgentPhoneLogActivity.intent(app, null)).use {
                compose.waitUntil(30_000) { covered() }
                assertTrue(compose.onAllNodesWithTag("agent-phone-log").fetchSemanticsNodes().isEmpty())
            }
        }
    }

    @Test fun logUnlockThenBackDoesNotReprompt() {
        for (choice in listOf("now", "1m")) {
            setLock("off")
            LockLeaveStore.locked = false
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
            ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
                compose.waitUntil(30_000) { !covered() }
                setLock(choice)
                beacon.moveToState(Lifecycle.State.CREATED)
                val left = SystemClock.elapsedRealtime() - 120_000L
                beacon.onActivity { activity ->
                    setGateLeftAt(activity, left)
                    LockLeaveStore.write(activity, LockLeave(left, bootCount(activity)))
                }
                fun resumedLog(): AgentPhoneLogActivity? {
                    var found: AgentPhoneLogActivity? = null
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        found = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                            .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                            .filterIsInstance<AgentPhoneLogActivity>().lastOrNull()
                    }
                    return found
                }
                beacon.onActivity {
                    it.startActivity(AgentPhoneLogActivity.intent(it, null).setFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP))
                }
                compose.waitUntil(30_000) { resumedLog() != null }
                val log = checkNotNull(resumedLog())
                try {
                    compose.waitUntil(30_000) { covered() }
                    assertTrue("the log asks once before its unlock", compose.onAllNodesWithTag("beacon-unlock").fetchSemanticsNodes().size == 1)
                    InstrumentationRegistry.getInstrumentation().runOnMainSync { LockLeaveStore.locked = false; LockLeaveStore.recordLeave(log) }
                    compose.waitUntil(30_000) { compose.onAllNodesWithTag("agent-phone-log").fetchSemanticsNodes().isNotEmpty() }
                    if (choice == "1m") LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 61_000L, bootCount(app)))
                    InstrumentationRegistry.getInstrumentation().runOnMainSync { log.finish() }
                    compose.waitUntil(30_000) { beacon.state == Lifecycle.State.RESUMED }
                    compose.waitForIdle()
                    assertFalse("Back from the unlocked log must not re-cover Beacon under $choice", covered())
                    assertTrue("Back must not ask a second time", compose.onAllNodesWithTag("beacon-unlock").fetchSemanticsNodes().isEmpty())
                } finally {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync { if (!log.isFinishing) log.finish() }
                }
            }
        }
    }

    @Test fun homeAfterRotationStillLocksAtOnce() {
        setLock("now")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { covered() }
            beacon.onActivity { unlockGate(it) }
            compose.waitUntil(30_000) { !covered() }
            beacon.recreate()
            compose.waitForIdle()
            assertFalse("a rotation while inside stays unlocked even at once", covered())
            beacon.moveToState(Lifecycle.State.CREATED)
            ActivityScenario.launch(BeaconActivity::class.java).use {
                compose.waitUntil(30_000) { covered() }
            }
        }
    }

    @Test fun oneMinuteLockDoesNotPromptOnRotationWhileOpen() {
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { !covered() }
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
            beacon.recreate()
            compose.waitUntil(30_000) { !covered() }
        }
    }

    @Test fun atOnceDoesNotPromptOnRecreationWhileOpen() {
        setLock("now")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { covered() }
            beacon.onActivity { unlockGate(it) }
            compose.waitUntil(30_000) { !covered() }
            beacon.recreate()
            compose.waitForIdle()
            assertFalse("an in-app recreation under At once stays unlocked", covered())
        }
    }

    @Test fun atOnceStaysUnlockedAcrossRotationWhileInside() {
        setLock("now")
        LockLeaveStore.locked = false
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { covered() }
            beacon.onActivity { unlockGate(it) }
            compose.waitUntil(30_000) { !covered() }
            var desired = Configuration.ORIENTATION_LANDSCAPE
            lateinit var old: BeaconActivity
            beacon.onActivity { activity ->
                old = activity
                desired = if (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                    Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
                activity.requestedOrientation = if (desired == Configuration.ORIENTATION_LANDSCAPE)
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            compose.waitUntil(30_000) { resumedBeacon()?.let { it !== old } == true }
            compose.waitUntil(30_000) { resumedBeacon()?.resources?.configuration?.orientation == desired }
            compose.waitForIdle()
            assertFalse("a real rotation while inside stays unlocked at once", covered())
            beacon.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            Thread.sleep(1_500)
        }
    }

    @Test fun atOnceStaysUnlockedAcrossFoldSizeChangeWhileInside() {
        setLock("now")
        LockLeaveStore.locked = false
        val original = shell("wm size")
        val override = Regex("Override size: (\\d+)x(\\d+)").find(original)
        restoreSize = override?.value?.substringAfter(": ") ?: "reset"
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { covered() }
            beacon.onActivity { unlockGate(it) }
            compose.waitUntil(30_000) { !covered() }
            val old = checkNotNull(resumedBeacon())
            shell("wm size 1800x2400")
            compose.waitUntil(30_000) { resumedBeacon()?.let { it !== old && it.resources.configuration.smallestScreenWidthDp >= 600 } == true }
            compose.waitForIdle()
            assertFalse("a fold-size recreation while inside stays unlocked at once", covered())
        }
        shell("wm size ${restoreSize}")
        restoreSize = null
        Thread.sleep(2_000)
    }

    @Test fun atOnceStaysUnlockedAcrossThemeChangeWhileInside() {
        setLock("now")
        LockLeaveStore.locked = false
        val original = shell("cmd uimode night").substringAfter(':').trim()
        restoreNight = original
        val next = if (original == "yes") "no" else "yes"
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { covered() }
            beacon.onActivity { unlockGate(it) }
            compose.waitUntil(30_000) { !covered() }
            val old = checkNotNull(resumedBeacon())
            shell("cmd uimode night $next")
            compose.waitUntil(30_000) { resumedBeacon()?.let { it !== old } == true }
            compose.waitForIdle()
            assertFalse("a theme recreation while inside stays unlocked at once", covered())
        }
        shell("cmd uimode night $original")
        restoreNight = null
        Thread.sleep(2_000)
    }

    @Test fun aLogOpenedAfterLeavingBeaconInPipIsLocked() {
        setLock("off")
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { !covered() }
            setLock("1m")
            beacon.onActivity { it.onPictureInPictureModeChanged(true, android.content.res.Configuration()) }
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
            ActivityScenario.launch<AgentPhoneLogActivity>(AgentPhoneLogActivity.intent(app, null)).use {
                compose.waitUntil(30_000) { covered() }
                assertTrue(compose.onAllNodesWithTag("agent-phone-log").fetchSemanticsNodes().isEmpty())
            }
        }
    }

    /** The emulator is shared: never leave the lock, display mode or test hooks on for the next lane. */
    @After fun clearTestState() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { ChatVideoPlayback.current?.close() }
        AgentApprovals.testLink = null
        PaymentUnlock.testPrompt = null
        PaymentUnlock.testSecure = null
        PaymentConfirmStore.setEnabled(app, false)
        setLock("off")
        LockLeaveStore.pipActivity = null
        LockLeaveStore.configurationChanging = false
        savedPreferences?.let { saved -> runBlocking { app.preferences.updateData { saved } } }
        restoreSize?.let { runCatching { shell("wm size $it") }; restoreSize = null; Thread.sleep(1_500) }
        restoreNight?.let { runCatching { shell("cmd uimode night $it") }; restoreNight = null; Thread.sleep(1_500) }
    }

    @Test fun theCoverHoldsThroughAFoldOrARotation() {
        setLock("now")
        // Nothing was left behind on this phone yet; a missing record counts as away, which is what "at once" rests on.
        LockLeaveStore.write(app, LockLeave(0L, bootCount(app)))
        ActivityScenario.launch(BeaconActivity::class.java).use { scenario ->
            compose.waitUntil(30_000) { covered() }
            // The fold the owner's phone makes: the activity is destroyed and made again. The cover must still be there —
            // before this fix the new instance started with no leave and no cover, and the chats were readable.
            scenario.recreate()
            compose.waitUntil(30_000) { covered() }
            compose.onNodeWithTag("beacon-unlock").assertIsDisplayed()
        }
    }

    @Test fun theCoverHoldsWhenTheProcessWasKilled() {
        setLock("now")
        // What the killed process wrote at its own onStop, in this boot: with "at once" any age is due.
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 1_000L, bootCount(app)))
        // A launch with no saved state is the cold start: the leave in memory is gone, only the record is left.
        ActivityScenario.launch(BeaconActivity::class.java).use {
            compose.waitUntil(30_000) { covered() }
            compose.onNodeWithTag("beacon-unlock").assertIsDisplayed()
        }
    }

    @Test fun theLockAsksWhenAPipIsEnteredAndExpanded() {
        // B5 review fix 3 (Must): a PiP activity is only paused, so onStop and onStart never ran — Home during a call used to
        // open every chat on the expand with no unlock. The mode-change handler is driven directly (the OS's own PiP window
        // order is Android's, not this test's); what is proved here is what Beacon does on the entry and on the expand.
        setLock("off")
        ActivityScenario.launch(BeaconActivity::class.java).use { scenario ->
            compose.waitUntil(30_000) { !covered() }
            setLock("now")
            scenario.onActivity { it.onPictureInPictureModeChanged(true, android.content.res.Configuration()) }
            val leave = LockLeaveStore.read(app)
            assertTrue("entering PiP records the leave in this boot", leave != null && leave.bootCount == bootCount(app))
            assertTrue("and the leave is the entry, not an older record",
                leave != null && Math.abs(SystemClock.elapsedRealtime() - leave.elapsedMillis) < 60_000L)
            compose.waitForIdle()
            assertFalse("the PiP still on screen is not a return", covered())
            scenario.onActivity { it.onPictureInPictureModeChanged(false, android.content.res.Configuration()) }
            compose.waitUntil(30_000) { covered() }
            compose.onNodeWithTag("beacon-unlock").assertIsDisplayed()
        }
    }

    @Test fun lockedApprovalCoversContentAndCannotAnswer() {
        val fake = ApprovalFake()
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
        openApproval(fake).use { scenario ->
            compose.waitUntil(30_000) { covered() }
            assertApprovalHidden()
            scenario.onActivity { activity ->
                assertTrue("FLAG_SECURE stays on the approval window", activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
            compose.onRoot().performTouchInput { click(Offset(width * 0.5f, height * 0.8f)) }
            Thread.sleep(300)
            compose.waitForIdle()
            assertTrue("a tap on the cover cannot send an approval", fake.decisions.isEmpty())
        }
    }

    @Test fun approvalOpensOffAndWithinGrace() {
        setLock("now")
        LockLeaveStore.locked = true
        setLock("off")
        assertFalse("off clears the shared lock", LockLeaveStore.locked)
        for (choice in listOf("off", "1m")) {
            setLock(choice)
            LockLeaveStore.locked = false
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
            val fake = ApprovalFake()
            openApproval(fake).use {
                waitForTag("agent-approval-yes")
                assertFalse("approval opens under $choice", covered())
            }
        }
    }

    @Test fun approvalRelaunchAndRotationKeepTheLock() {
        val fake = ApprovalFake()
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        openApproval(fake).use { scenario ->
            waitForTag("agent-approval-yes")
            assertFalse(covered())
            scenario.moveToState(Lifecycle.State.CREATED)
            val aged = SystemClock.elapsedRealtime() - 120_000L
            scenario.onActivity { activity ->
                setGateLeftAt(activity, aged)
                LockLeaveStore.write(activity, LockLeave(aged, bootCount(activity)))
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                app.startActivity(AgentApprovalActivity.intent(app, null, null))
            }
            compose.waitUntil(30_000) { scenario.state == Lifecycle.State.RESUMED }
            compose.waitUntil(30_000) { covered() }
            assertApprovalHidden()
            scenario.recreate()
            compose.waitUntil(30_000) { covered() }
            assertApprovalHidden()
            assertTrue(fake.decisions.isEmpty())
        }
    }

    @Test fun approvalOpenedOverPipBeaconIsCovered() {
        setLock("off")
        ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
            compose.waitUntil(30_000) { !covered() }
            setLock("1m")
            beacon.onActivity { it.onPictureInPictureModeChanged(true, Configuration()) }
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
            val fake = ApprovalFake()
            openApproval(fake).use {
                compose.waitUntil(30_000) { covered() }
                assertApprovalHidden()
                assertTrue(fake.decisions.isEmpty())
            }
        }
    }

    @Test fun pendingPaymentCredentialCannotSendAfterAppLocks() {
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        PaymentConfirmStore.setEnabled(app, true)
        PaymentUnlock.testSecure = true
        var finishPayment: ((Boolean) -> Unit)? = null
        var prompts = 0
        PaymentUnlock.testPrompt = { _, done -> prompts++; finishPayment = done }
        val fake = ApprovalFake()
        openApproval(fake).use {
            waitForTag("agent-approval-yes")
            compose.waitForIdle()
            Thread.sleep(APPROVAL_GUARD_MS + 400)
            compose.waitForIdle()
            compose.onNodeWithTag("agent-approval-yes").performClick()
            compose.waitUntil(10_000) { finishPayment != null }
            assertTrue("the payment prompt started while unlocked", prompts == 1 && fake.decisions.isEmpty())
            setLock("1m")
            LockLeaveStore.locked = true
            compose.waitUntil(30_000) { covered() }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { finishPayment?.invoke(true) }
            Thread.sleep(500)
            assertApprovalHidden()
            assertTrue("a payment authenticated after the app locked sends nothing", fake.decisions.isEmpty())
        }
    }

    @Test fun approvalRotationStaysOpenWithinGraceAndAtOnce() {
        val fake = ApprovalFake()
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        openApproval(fake).use { scenario ->
            waitForTag("agent-approval-yes")
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
            scenario.recreate()
            waitForTag("agent-approval-yes")
            assertFalse("a foreground rotation keeps the one-minute grace", covered())
            setLock("now")
            scenario.recreate()
            waitForTag("agent-approval-yes")
            compose.waitForIdle()
            assertFalse("an in-app recreation at once stays unlocked over approval", covered())
        }
    }

    @Test fun approvalStillAnswersAfterStopAndRecreationWithLockOff() {
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        val fake = ApprovalFake()
        openApproval(fake).use { scenario ->
            waitForTag("agent-approval-yes")
            scenario.onActivity { setGateAway(it, true) }
            scenario.recreate()
            waitForTag("agent-approval-yes")
            compose.waitForIdle()
            Thread.sleep(APPROVAL_GUARD_MS + 400)
            compose.waitForIdle()
            compose.onNodeWithTag("agent-approval-yes").performClick()
            compose.waitUntil(10_000) { fake.decisions.isNotEmpty() }
            assertTrue("approval answers work after the restarted dialog", fake.decisions.isNotEmpty())
        }
    }

    @Test fun approvalStaysUnlockedAcrossRotationFoldAndThemeAtOnce() {
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        val fake = ApprovalFake()
        openApproval(fake).use { scenario ->
            waitForTag("agent-approval-yes")
            setLock("now")
            var desired = Configuration.ORIENTATION_LANDSCAPE
            scenario.onActivity { activity ->
                desired = if (activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                    Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
                activity.requestedOrientation = if (desired == Configuration.ORIENTATION_LANDSCAPE)
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            compose.waitUntil(30_000) { resumedApproval()?.resources?.configuration?.orientation == desired }
            compose.waitForIdle()
            assertFalse("an approval rotation while inside stays unlocked at once", covered())
            waitForTag("agent-approval-yes")
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            Thread.sleep(1_500)
            waitForTag("agent-approval-yes")

            val originalSize = shell("wm size")
            val override = Regex("Override size: (\\d+)x(\\d+)").find(originalSize)
            restoreSize = override?.value?.substringAfter(": ") ?: "reset"
            val beforeWidth = checkNotNull(resumedApproval()).resources.configuration.screenWidthDp
            shell("wm size 1800x2400")
            compose.waitUntil(30_000) { resumedApproval()?.resources?.configuration?.screenWidthDp != beforeWidth }
            compose.waitForIdle()
            assertFalse("an approval fold size change while inside stays unlocked at once", covered())
            waitForTag("agent-approval-yes")
            shell("wm size ${restoreSize}")
            restoreSize = null
            Thread.sleep(1_500)
            waitForTag("agent-approval-yes")

            val originalNight = shell("cmd uimode night").substringAfter(':').trim()
            restoreNight = originalNight
            val nextNight = if (originalNight == "yes") "no" else "yes"
            val old = checkNotNull(resumedApproval())
            shell("cmd uimode night $nextNight")
            compose.waitUntil(30_000) { resumedApproval()?.let { it !== old } == true }
            compose.waitForIdle()
            assertFalse("an approval theme recreation while inside stays unlocked at once", covered())
            waitForTag("agent-approval-yes")
            shell("cmd uimode night $originalNight")
            restoreNight = null
            Thread.sleep(1_500)
        }
    }

    @Test fun lockedApprovalStopDoesNotRenewGrace() {
        val fake = ApprovalFake()
        val aged = SystemClock.elapsedRealtime() - 120_000L
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(aged, bootCount(app)))
        openApproval(fake).use { scenario ->
            compose.waitUntil(30_000) { covered() }
            scenario.moveToState(Lifecycle.State.CREATED)
            assertEquals("a locked stop cannot refresh the leave", aged, LockLeaveStore.read(app)?.elapsedMillis)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(30_000) { covered() }
            assertApprovalHidden()
        }
    }

    @Test fun lockedVideoLaunchCoversStageAndSurvivesRotationAndPip() {
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
        withVideo { player, video ->
            compose.waitUntil(30_000) { covered() }
            assertVideoHidden()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertTrue("locked video keeps its secure window", video.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                video.onPictureInPictureModeChanged(true, Configuration())
            }
            compose.waitForIdle()
            assertVideoHidden()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                video.onPictureInPictureModeChanged(false, Configuration())
            }
            compose.waitForIdle()
            assertVideoHidden()
            assertTrue("the player remains alive for its PiP and recreation lifecycle", player.full && !player.released)
            val rotated = recreateVideo(video)
            compose.waitUntil(30_000) { covered() }
            assertVideoHidden()
            assertTrue(rotated !== video && player.full && !player.released)
        }
    }

    @Test fun videoOpensOffAndWithinGrace() {
        setLock("now")
        LockLeaveStore.locked = true
        setLock("off")
        assertFalse("off clears the shared lock", LockLeaveStore.locked)
        for (choice in listOf("off", "1m")) {
            setLock(choice)
            LockLeaveStore.locked = false
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
            withVideo { _, _ ->
                waitForTag("chat-video-fullscreen")
                assertFalse("video opens under $choice", covered())
            }
        }
    }

    @Test fun videoRotationStaysOpenWithinGraceAndAtOnce() {
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        withVideo { _, video ->
            waitForTag("chat-video-fullscreen")
            assertFalse(covered())
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
            val rotated = recreateVideo(video)
            waitForTag("chat-video-fullscreen")
            assertFalse("a foreground rotation keeps the one-minute grace", covered())
            setLock("now")
            recreateVideo(rotated)
            waitForTag("chat-video-fullscreen")
            compose.waitForIdle()
            assertFalse("an in-app recreation at once stays unlocked on video", covered())
        }
    }

    @Test fun videoPipRespectsGraceAppliesLockAndDoesNotRenewWhileLocked() {
        withVideoPip("1m") { _, video ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync { video.onPictureInPictureModeChanged(false, Configuration()) }
            compose.waitForIdle()
            assertFalse("a fresh PiP leave keeps the one-minute grace", covered())
            assertTrue("leaving PiP releases its slot", pipOwner() == null)
            setLock("now")
            InstrumentationRegistry.getInstrumentation().runOnMainSync { video.onPictureInPictureModeChanged(true, Configuration()) }
            compose.waitForIdle()
            assertFalse("the PiP window stays as it was until it expands", covered())
            InstrumentationRegistry.getInstrumentation().runOnMainSync { video.onPictureInPictureModeChanged(false, Configuration()) }
            compose.waitUntil(30_000) { covered() }
            assertVideoHidden()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { video.onPictureInPictureModeChanged(true, Configuration()) }
            compose.waitForIdle()
            assertVideoHidden()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { video.onPictureInPictureModeChanged(false, Configuration()) }
            compose.waitForIdle()
            assertVideoHidden()
        }
    }

    @Test fun videoPipCoversNotificationScreensAfterTheGraceWindow() {
        withVideoPip("1m") { _, _ ->
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
            ActivityScenario.launch<AgentPhoneLogActivity>(AgentPhoneLogActivity.intent(app, null)).use {
                compose.waitUntil(30_000) { covered() }
                assertTrue("the notification log stays hidden behind the lock",
                    compose.onAllNodesWithTag("agent-phone-log").fetchSemanticsNodes().isEmpty())
                compose.waitUntil(30_000) { pipOwner() == null }
                InstrumentationRegistry.getInstrumentation().runOnMainSync { LockLeaveStore.locked = false; LockLeaveStore.recordLeave(app) }
                compose.waitUntil(30_000) { compose.onAllNodesWithTag("agent-phone-log").fetchSemanticsNodes().isNotEmpty() }
                assertFalse("unlocking the shared cover reveals the log", covered())
            }
        }
        withVideoPip("1m") { _, video ->
            LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
            val fake = ApprovalFake()
            openApproval(fake).use {
                compose.waitUntil(30_000) { covered() }
                assertApprovalHidden()
                assertTrue("a locked PiP leaves no approval action available", fake.decisions.isEmpty())
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { if (!video.isFinishing) video.finish() }
            compose.waitUntil(30_000) { pipOwner() == null && resumedVideo() == null }
        }
    }

    @Test fun approvalStoppedWhileVideoPipIsUpRecordsLeaveAndLocksOnReturn() {
        withVideoPip("1m") { _, _ ->
            val fake = ApprovalFake()
            openApproval(fake).use { scenario ->
                waitForTag("agent-approval-yes")
                assertFalse("approval opens within grace while the PiP owns the slot", covered())
                val before = LockLeaveStore.read(app)?.elapsedMillis
                scenario.moveToState(Lifecycle.State.CREATED)
                val recorded = LockLeaveStore.read(app)?.elapsedMillis
                assertTrue("the stop records a leave even while the video PiP is counted",
                    recorded != null && (before == null || recorded > before))
                val aged = SystemClock.elapsedRealtime() - 120_000L
                scenario.onActivity { activity ->
                    setGateLeftAt(activity, aged)
                    LockLeaveStore.write(activity, LockLeave(aged, bootCount(activity)))
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil(30_000) { covered() }
                assertApprovalHidden()
            }
        }
    }

    @Test fun lockedAgentPhoneShowsTheCoverBeforeTheLiveViewer() {
        setLock("1m")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime() - 120_000L, bootCount(app)))
        ActivityScenario.launch<AgentPhoneActivity>(AgentPhoneActivity.intent(app)).use {
            compose.waitUntil(30_000) { covered() }
            for (tag in listOf("agent-phone-view", "agent-phone-frame", "agent-phone-call"))
                assertTrue("$tag stays hidden behind the lock", compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
        }
    }

    @Test fun lookingAtTheAgentPhoneAndReturningDoesNotPromptAtOnce() {
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        val fake = ApprovalFake()
        openApproval(fake).use { scenario ->
            waitForTag("agent-approval-yes")
            setLock("now")
            scenario.onActivity { it.startActivity(AgentPhoneActivity.intent(it)) }
            compose.waitUntil(30_000) { resumedPhone() != null }
            compose.waitForIdle()
            val phone = checkNotNull(resumedPhone())
            instrumentation.runOnMainSync { phone.finish() }
            compose.waitUntil(30_000) { scenario.state == Lifecycle.State.RESUMED && resumedPhone() == null }
            compose.waitForIdle()
            assertFalse("returning from the agent phone does not lock at once", covered())
            waitForTag("agent-approval-yes")
        }
    }

    @Test fun lockedVideoPausesAndUnlockStaysPausedAtRememberedPosition() {
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        withPlayingVideo { player, video ->
            assertTrue("the synthetic source reports a real duration: ${player.duration}", player.duration >= 25_000L)
            instrumentation.runOnMainSync { LockLeaveStore.locked = true }
            compose.waitUntil(30_000) { covered() }
            compose.waitUntil(30_000) { !player.playing }
            assertFalse("the player reports not playing while the cover shows", player.playing)
            val remembered = player.position
            assertTrue("the pause remembered a real playback position: $remembered", remembered >= 1_500L)
            assertEquals("pause saved the remembered position", remembered, VideoPositions(app).read(player.key))
            instrumentation.runOnMainSync { LockLeaveStore.locked = false; LockLeaveStore.recordLeave(video) }
            waitForTag("chat-video-fullscreen")
            compose.waitForIdle()
            Thread.sleep(1_000)
            assertFalse("unlock never auto-resumes a paused video", player.playing)
            assertEquals("unlock keeps the remembered position", remembered, player.position)
        }
    }

    @Test fun lockedRotationRecreatesOverAPausedPlayerAtItsPosition() {
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        withPlayingVideo { player, video ->
            val before = player.position
            instrumentation.runOnMainSync {
                LockLeaveStore.locked = true
                video.recreate()
            }
            compose.waitUntil(30_000) { resumedVideo()?.let { it !== video } == true }
            val rotated = checkNotNull(resumedVideo())
            compose.waitUntil(30_000) { covered() }
            assertVideoHidden()
            compose.waitUntil(30_000) { !player.playing }
            assertFalse("a locked rotation keeps the player paused under the cover", player.playing)
            assertTrue("the remembered position survived rotation", player.position >= before)
            assertTrue("the saved position survived rotation", VideoPositions(app).read(player.key) >= before)
            assertTrue("the same playback object stays alive across the locked rotation", rotated !== video && player.full && !player.released)
        }
    }

    @Test fun unlockedPiPKeepsPlayingUntilExpansionAppliesTheLockAndPauses() {
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        withPlayingVideo { player, video ->
            waitForTag("chat-video-fullscreen")
            setLock("now")
            instrumentation.runOnMainSync { video.onPictureInPictureModeChanged(true, Configuration()) }
            compose.waitForIdle()
            assertTrue("an unlocked PiP may keep playing", player.playing)
            val before = player.position
            instrumentation.runOnMainSync { video.onPictureInPictureModeChanged(false, Configuration()) }
            compose.waitUntil(30_000) { covered() }
            compose.waitUntil(30_000) { !player.playing }
            assertFalse("expanding a PiP that applies the lock pauses the player", player.playing)
            assertTrue("the expanded PiP kept its position", player.position >= before)
            assertTrue("the expanded PiP saved its position", VideoPositions(app).read(player.key) >= before)
        }
    }

    @Test fun choosingAnyLockIntervalClosesLiveVideoAndAgentPhonePip() {
        withVideoPip { _, video ->
            setLock("1m")
            compose.waitUntil(30_000) { resumedVideo() == null && pipOwner() == null }
            assertTrue("the live video PiP closes when a lock interval is chosen", video.isFinishing || video.isDestroyed)
        }
        setLock("off")
        LockLeaveStore.locked = false
        ActivityScenario.launch<AgentPhoneActivity>(AgentPhoneActivity.intent(app)).use { scenario ->
            scenario.onActivity { it.onPictureInPictureModeChanged(true, Configuration()) }
            compose.waitUntil(30_000) { pipOwner() === resumedPhone() }
            setLock("now")
            compose.waitUntil(30_000) { resumedPhone() == null && pipOwner() == null }
        }
    }

    @Test fun enteringPipWhileLockedKeepsThePlayerPaused() {
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        withPlayingVideo { player, video ->
            instrumentation.runOnMainSync { LockLeaveStore.locked = true }
            compose.waitUntil(30_000) { covered() }
            compose.waitUntil(30_000) { !player.playing }
            instrumentation.runOnMainSync { video.onPictureInPictureModeChanged(true, Configuration()) }
            compose.waitForIdle()
            assertVideoHidden()
            assertFalse("entering PiP while locked does not resume playback", player.playing)
            instrumentation.runOnMainSync { video.onPictureInPictureModeChanged(false, Configuration()) }
            compose.waitForIdle()
            assertVideoHidden()
            assertFalse("expanding a locked PiP does not resume playback", player.playing)
        }
    }

    @Test(timeout = 180_000) fun aSmallCallShowsOnlyTheCallAndReturnsToTheTypedPage() = callPage("off", "light")

    @Test(timeout = 180_000) fun aSmallCallShowsOnlyTheCallUntilUnlock() = callPage("now", "dark")

    private fun callPage(choice: String, theme: String) {
        setLock("off")
        runBlocking { app.preferences.edit {
            it[stringPreferencesKey("theme")] = theme
            it[stringPreferencesKey("setup_origin")] = "https://example.com"
        } }
        // A short screen makes the page scroll even without a software keyboard.
        restoreSize = shell("wm size").lineSequence().firstOrNull { it.startsWith("Override size:") }?.substringAfter(": ") ?: "reset"
        val density = app.resources.displayMetrics.density
        shell("wm size ${(360 * density).toInt()}x${(500 * density).toInt()}")
        val words = "example.com/" + "call-page-".repeat(10)
        val chat = Scope("https://example.com", "synthetic", "default", "chat-256", "fixture")
        val notices = app.getSystemService(android.app.NotificationManager::class.java)
        fun replyPosted() = notices.activeNotifications.any { it.tag == "reply-256" && it.id == 1 }
        app.calls.update { CallState(active = true, state = "listening", callId = "fixture-call-256", startedAt = System.currentTimeMillis()) }
        try {
            ResumedBeacon().use { beacon ->
                val first = typedPage(beacon, words, chat.takeIf { choice == "off" })
                // The page as he left it: no keyboard over it, and its scroll standing still (ROW 256).
                val scroll = pageWithoutKeyboard(first)
                val end = pageRange(first)?.maxValue?.invoke()
                val full = android.util.Size(first.window.decorView.width, first.window.decorView.height)
                if (choice == "now") {
                    val link = android.net.Uri.parse("beacon://connect?url=https%3A%2F%2Fother.example.com")
                    instrumentation.runOnMainSync { instrumentation.callActivityOnNewIntent(first, android.content.Intent(android.content.Intent.ACTION_VIEW, link)) }
                    compose.onNode(isDialog()).assertExists()
                }
                setLock(choice)
                instrumentation.runOnMainSync { first.enterPictureInPictureMode(PictureInPictureParams.Builder().build()) }
                waitFor("the small call window is drawn", 30_000) {
                    liveBeacon(true)?.let { it !== first && it.window.decorView.width > 0 && !it.isChangingConfigurations } == true
                }
                val small = checkNotNull(liveBeacon(true))
                var tags = emptyList<String>()
                waitFor("the call or the old page is visible", 15_000) {
                    instrumentation.runOnMainSync {
                        tags = windowNodes(small).mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                    }
                    tags.any { it.startsWith("setup-") || it == "beacon-voice-presence" || it == "beacon-call-dock" }
                }
                instrumentation.runOnMainSync {
                    assertFalse("no dialog above the call", android.view.inspector.WindowInspector.getGlobalWindowViews().any {
                        it.isShown && it !== small.window.decorView && composeRoot(it) != null
                    })
                }
                val shownSmall = dev.hermes.android.push.ShownChat.scope
                if (choice == "off") {
                    val channel = dev.hermes.android.push.alertingChannel(notices, "hermes-messages", app)
                    val reply = androidx.core.app.NotificationCompat.Builder(app, channel).setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setSilent(true).setContentText("Synthetic reply").addExtras(android.os.Bundle().apply {
                            putString(dev.hermes.android.push.NOTICE_CHAT_EXTRA, chat.key)
                        }).build()
                    notices.notify("reply-256", 1, reply)
                    waitFor("the finished reply reaches the shade") { replyPosted() }
                }
                val measure = InstrumentationRegistry.getArguments().getString("measure_pip") == "1"
                if (measure) measureExpand(small, full, words, scroll, choice, theme)
                val pageVisible = tags.any { it.startsWith("setup-") }
                assertFalse("small call drew page=$pageVisible, counted chat as shown=${shownSmall != null}", pageVisible || choice == "off" && shownSmall != null)
                assertFalse("the dock was still drawn in the small call", "beacon-call-dock" in tags)
                assertTrue("the small window draws the call", "beacon-voice-presence" in tags)
                if (!measure) bringTheCallBack(beacon)
                if (choice == "now") {
                    waitForTag("beacon-unlock")
                    instrumentation.runOnMainSync { unlockGate(checkNotNull(beacon.activity)) }
                    compose.onNode(isDialog()).assertExists()
                }
                waitForTag("setup-address")
                compose.onNodeWithTag("setup-address").assertTextContains(words)
                // Android may have made the page shorter while he left it: grown again, it can end before that place, and then it stands at its end.
                val back = pageRange(checkNotNull(beacon.activity))
                assertEquals("the same scroll (left at $scroll of $end; now ends at ${back?.maxValue?.invoke()}, keyboards=${keyboardWindows()})",
                    minOf(scroll, back?.maxValue?.invoke() ?: 0f), back?.value?.invoke() ?: 0f)
                if (choice == "off") {
                    assertTrue("behind the setup page the chat is not read, and its reply stays in the shade", dev.hermes.android.push.ShownChat.scope == null && replyPosted())
                    instrumentation.runOnMainSync { endSetupInFixture(checkNotNull(beacon.activity)) }
                    waitFor("the chat setup had covered takes its own reply") { dev.hermes.android.push.ShownChat.scope == chat && !replyPosted() }
                }
            }
        } finally {
            notices.cancel("reply-256", 1)
            app.calls.update { CallState() }
        }
    }

    private fun windowNodes(activity: Activity) = composeRoot(activity.window.decorView)?.semanticsOwner
        ?.getAllSemanticsNodes(mergingEnabled = false).orEmpty().filter { it.boundsInWindow.width > 0f && it.boundsInWindow.height > 0f }

    private fun pageRange(activity: Activity): androidx.compose.ui.semantics.ScrollAxisRange? {
        var range: androidx.compose.ui.semantics.ScrollAxisRange? = null
        instrumentation.runOnMainSync {
            range = windowNodes(activity).mapNotNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }.maxByOrNull { it.value() }
        }
        return range
    }

    private fun pageScroll(activity: Activity): Float = pageRange(activity)?.value?.invoke() ?: 0f

    /** The typed setup page, scrolled, with an open chat behind it when one is given: the start both cases above and the measurement share. */
    private fun typedPage(beacon: ResumedBeacon, words: String, chat: Scope?): BeaconActivity {
        beacon.launch()
        waitForTag("setup-address")
        // Keep the same viewport on return: focusing the field would open the keyboard.
        compose.onNodeWithTag("setup-address").performSemanticsAction(SemanticsActions.SetText) {
            it(androidx.compose.ui.text.AnnotatedString(words))
        }
        compose.onNodeWithTag("setup-address-help").performScrollTo().performClick()
        // The help button may already fit. Move the page after the extra text opens.
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("setup-address-help")), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 48f) }
        compose.waitForIdle()
        val page = checkNotNull(beacon.activity)
        if (chat != null) {
            // Keep the typed setup page as the visible fixture and give the model an open chat without signing in.
            instrumentation.runOnMainSync { openChatInFixture(page, chat) }
        }
        waitFor("the page has moved") { pageScroll(page) > 0f }
        return page
    }

    /**
     * The page as he left it, ready for the small window: no keyboard over it, and its scroll standing still in two reads 150 ms apart. A keyboard
     * makes the page shorter, so the scroll read with one up would not be the one the grown page has to keep; a page still settling would hand it a
     * scroll he never had (ROW 256: 561 against 138 in the first probe). Android's own back press puts a keyboard down and leaves the page as it was.
     */
    private fun pageWithoutKeyboard(activity: Activity): Float {
        val decor = activity.window.decorView
        fun ime() = Build.VERSION.SDK_INT >= 30 && decor.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
        var dismissed = false
        waitFor("the page has no keyboard over it", 10_000, { "ime=${ime()} keyboards=${keyboardWindows()}" }) {
            val up = ime()
            if (up && !dismissed) {
                dismissed = true
                shell("input keyevent 4")
            }
            !up
        }
        var last = pageScroll(activity)
        var still = 0
        waitFor("the page's scroll stands still", 10_000, { "scroll=$last" }) {
            Thread.sleep(150)
            val now = pageScroll(activity)
            still = if (kotlin.math.abs(now - last) <= 0.5f) still + 1 else 0
            last = now
            still >= 2
        }
        return last
    }

    /** The keyboard windows Android reports, for the message when the insets say one stands over the page. */
    private fun keyboardWindows(): String = runCatching {
        instrumentation.uiAutomation.windows.filter { it.type == WindowManager.LayoutParams.TYPE_INPUT_METHOD }
            .joinToString { window -> (window.root?.packageName?.toString()).orEmpty() }
    }.getOrDefault("none")

    /** The typed setup page as the visible fixture, with an open chat behind it and no sign-in (the two cases' own stand-in). */
    private fun openChatInFixture(activity: BeaconActivity, chat: Scope) {
        val model = androidx.lifecycle.ViewModelProvider(activity)[BeaconViewModel::class.java]
        model.javaClass.getDeclaredField("sourceScope").apply { isAccessible = true }.set(model, chat)
        @Suppress("UNCHECKED_CAST")
        val state = model.javaClass.getDeclaredField("_chat").apply { isAccessible = true }.get(model) as kotlinx.coroutines.flow.MutableStateFlow<ChatState>
        // The baseline app has a different ChatState constructor with default arguments.
        state.value = ChatState::class.java.getDeclaredConstructor().newInstance().also {
            ChatState::class.java.getDeclaredField("sessionId").apply { isAccessible = true }.set(it, chat.session)
        }
    }

    private fun endSetupInFixture(activity: BeaconActivity) {
        val model = androidx.lifecycle.ViewModelProvider(activity)[BeaconViewModel::class.java]
        @Suppress("UNCHECKED_CAST")
        val ui = model.javaClass.getDeclaredField("_ui").apply { isAccessible = true }.get(model) as kotlinx.coroutines.flow.MutableStateFlow<AppState>
        ui.value = ui.value.copy(setupWizard = false)
    }

    /** What stands on the phone now, named for the look and the run, in the folder the measurement writes its line to. */
    private fun savePipPicture(name: String) {
        val directory = File(requireNotNull(app.getExternalFilesDir(null)), "pip-256").apply { mkdirs() }
        val shot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(directory, name).outputStream().use { check(shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
    }

    /**
     * ROW 256 (Root, 25 Dec): one measured expand. It writes one line per run - the look, both spans from the tap, the frames in between, the scroll
     * before and after, whether a keyboard stands over the grown page - to instrumentation status and to `pip-256/measure.txt` in the app's own files,
     * with a picture taken after the first verified frame and one of the settled page. It judges only what the owner reads: his words kept, his scroll kept, and no
     * frame at the page's own size without the page or its cover. The milliseconds are written, never judged: the old build and this one are compared
     * by what they show, not by how fast. Frames are counted at pre-draw, so a span ends on the frame that first shows what it names.
     */
    private fun measureExpand(small: BeaconActivity, full: android.util.Size, words: String, scroll: Float, choice: String, theme: String, run: Int = 1): String {
        if (Build.VERSION.SDK_INT < 30) error("Measuring PiP requires Android 11")
        val automation = instrumentation.uiAutomation
        val info = automation.serviceInfo
        val flags = info.flags
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val firstFull = java.util.concurrent.CompletableFuture<Long>()
        val firstShown = java.util.concurrent.CompletableFuture<Long>()
        val fullFrames = java.util.concurrent.atomic.AtomicInteger()
        val blindFrames = java.util.concurrent.atomic.AtomicInteger()
        var lastSize = ""
        var firstCover = false
        var firstScroll = 0f
        var grown: BeaconActivity? = null
        val observer = androidx.test.runner.lifecycle.ActivityLifecycleCallback { activity, stage ->
            if (activity is BeaconActivity && activity !== small && stage == Stage.CREATED) {
                grown = activity
                val decor = activity.window.decorView
                decor.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        if (activity.isInPictureInPictureMode || decor.width != full.width || decor.height != full.height) {
                            lastSize = "decor ${decor.width}x${decor.height} inPiP=${activity.isInPictureInPictureMode}"
                            return true
                        }
                        val now = System.nanoTime()
                        fullFrames.incrementAndGet()
                        if (!firstFull.isDone) firstFull.complete(now)
                        val nodes = windowNodes(activity)
                        val cover = nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "beacon-unlock" }
                        val page = nodes.any {
                            it.config.getOrNull(SemanticsProperties.TestTag) == "setup-address" &&
                                it.config.getOrNull(SemanticsActions.SetText) != null &&
                                it.config.getOrNull(SemanticsProperties.EditableText)?.text == words
                        }
                        if (!(if (choice == "now") cover else page && !cover)) blindFrames.incrementAndGet()
                        else if (!firstShown.isDone) {
                            firstCover = cover
                            firstScroll = nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.value?.invoke() }.maxOrNull() ?: 0f
                            decor.viewTreeObserver.removeOnPreDrawListener(this)
                            firstShown.complete(now)
                        }
                        return true
                    }
                })
            }
        }
        monitor.addLifecycleCallback(observer)
        try {
            automation.serviceInfo = info.apply { this.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
            val bounds = android.graphics.Rect()
            val decor = small.window.decorView
            fun details() = "bounds=$bounds decor=${decor.width}x${decor.height} full=${full.width}x${full.height} last=$lastSize"
            waitFor("Android's PiP bounds", 10_000, ::details) {
                val current = small.windowManager.currentWindowMetrics.bounds
                val settled = current == bounds && !current.isEmpty && current.width() == decor.width && current.height() == decor.height
                bounds.set(current)
                settled
            }
            val expand = android.graphics.Rect()
            var tapped = 0L
            waitFor("Android's Expand button", 10_000, ::details) {
                // Android's own menu does not always answer the first tap on a window it has only just placed.
                if (SystemClock.uptimeMillis() - tapped > 3_000) { shell("input tap ${bounds.centerX()} ${bounds.centerY()}"); tapped = SystemClock.uptimeMillis() }
                automation.windows.firstNotNullOfOrNull { it.root?.findAccessibilityNodeInfosByViewId("com.android.systemui:id/expand_button")?.firstOrNull() }
                    ?.getBoundsInScreen(expand)
                !expand.isEmpty
            }
            val down = SystemClock.uptimeMillis()
            val tap = System.nanoTime()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val event = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, expand.exactCenterX(), expand.exactCenterY(), 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(automation.injectInputEvent(event, true))
                event.recycle()
            }
            fun await(what: String, future: java.util.concurrent.CompletableFuture<Long>): Long = try {
                future.get(30, java.util.concurrent.TimeUnit.SECONDS)
            } catch (timeout: java.util.concurrent.TimeoutException) {
                throw AssertionError("timed out in run $run of $theme: $what within 30 s, ${details()}")
            }
            val fullNs = await("the first frame at the page's own size", firstFull)
            val shownNs = await("the first frame holding the typed field or its cover", firstShown)
            val pictureAt = System.nanoTime()
            savePipPicture("after-verified-$theme-$run.png")
            // The very instance whose first full-size frame was judged, not whichever Beacon happens to be in front.
            val page = checkNotNull(grown) { "no Beacon built a window at the page's own size in run $run of $theme" }
            var settled = Float.NaN
            var kept = false
            var still = 0
            waitFor("the grown page stands still", 30_000, { "scroll=$settled words=$kept last=$lastSize" }) {
                Thread.sleep(150)
                var nodes: List<androidx.compose.ui.semantics.SemanticsNode> = emptyList()
                instrumentation.runOnMainSync { nodes = windowNodes(page) }
                kept = nodes.any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == words }
                val now = pageScroll(page)
                still = if (kotlin.math.abs(now - settled) <= 0.5f) still + 1 else 0
                settled = now
                still >= 2
            }
            val keyboard = Build.VERSION.SDK_INT >= 30 && page.window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
            savePipPicture("settled-$theme-$run.png")
            val line = "pip256 theme=$theme run=$run expand_ms=${(fullNs - tap) / 1_000_000} page_ms=${(shownNs - tap) / 1_000_000} " +
                "frames_in_between=${blindFrames.get()} frames_to_verified=${fullFrames.get()} picture_requested_ms=${(pictureAt - tap) / 1_000_000} " +
                "scroll_before=$scroll scroll_after=$settled first_scroll=$firstScroll keyboard=${if (keyboard) "yes" else "no"} " +
                "words_kept=$kept cover=$firstCover pictures=after-verified-$theme-$run.png,settled-$theme-$run.png"
            android.util.Log.i("Pip256", line)
            instrumentation.sendStatus(2, android.os.Bundle().apply { putString("pip256", line) })
            File(File(requireNotNull(app.getExternalFilesDir(null)), "pip-256").apply { mkdirs() }, "measure.txt").appendText(line + "\n")
            assertEquals("$line: no frame at the page's own size came before the page or its cover", 0, blindFrames.get())
            assertFalse("$line: the expanded activity must not bring up the keyboard", keyboard)
            if (choice == "off") {
                assertTrue("$line: the grown page keeps his words", kept)
                assertTrue("$line: the grown page keeps his scroll", kotlin.math.abs(settled - scroll) <= 0.5f)
            }
            return line
        } finally {
            monitor.removeLifecycleCallback(observer)
            automation.serviceInfo = info.apply { this.flags = flags }
        }
    }

    /**
     * ROW 256 (Root, 25 Dec): the measurement itself, three expands in each look. A call in a small window grows back to the page as he left it: his
     * words, his scroll, and no frame at the page's own size without the page. It runs only for `-e measure_pip 1`, so both cases above stay as they
     * were; every run writes its line to `pip-256/measure.txt` and its two pictures beside it, in the app's own files.
     */
    @Test(timeout = 600_000) fun aSmallCallGrowsBackMeasuredThreeTimesInEachLook() {
        assumeTrue("measure_pip=1 runs the measurement", InstrumentationRegistry.getArguments().getString("measure_pip") == "1")
        setLock("off")
        // The same short screen the two cases above measure on: the page scrolls without any keyboard.
        restoreSize = shell("wm size").lineSequence().firstOrNull { it.startsWith("Override size:") }?.substringAfter(": ") ?: "reset"
        val density = app.resources.displayMetrics.density
        shell("wm size ${(360 * density).toInt()}x${(500 * density).toInt()}")
        val words = "example.com/" + "call-page-".repeat(10)
        val chat = Scope("https://example.com", "synthetic", "default", "chat-256", "fixture")
        // This case owns the folder while it runs: no line or picture from another case can pass for one of its six.
        val folder = File(requireNotNull(app.getExternalFilesDir(null)), "pip-256").apply { mkdirs() }
        File(folder, "measure.txt").writeText("")
        val lines = mutableListOf<String>()
        app.calls.update { CallState(active = true, state = "listening", callId = "fixture-call-256", startedAt = System.currentTimeMillis()) }
        try {
            for (theme in listOf("light", "dark")) {
                runBlocking { app.preferences.edit {
                    it[stringPreferencesKey("theme")] = theme
                    it[stringPreferencesKey("setup_origin")] = "https://example.com"
                } }
                ResumedBeacon().use { beacon ->
                    val first = typedPage(beacon, words, chat)
                    val scroll = pageWithoutKeyboard(first)
                    val full = android.util.Size(first.window.decorView.width, first.window.decorView.height)
                    for (run in 1..3) {
                        val live = checkNotNull(beacon.activity) { "no Beacon in front before run $run of $theme" }
                        waitFor("the page stands at its own size before run $run of $theme", 10_000) {
                            !live.isInPictureInPictureMode && live.window.decorView.width == full.width && live.window.decorView.height == full.height
                        }
                        instrumentation.runOnMainSync { live.enterPictureInPictureMode(PictureInPictureParams.Builder().build()) }
                        waitFor("the small call window is drawn for run $run of $theme", 30_000) {
                            liveBeacon(true)?.let { it !== live && it.window.decorView.width > 0 && !it.isChangingConfigurations } == true
                        }
                        val small = checkNotNull(liveBeacon(true))
                        var tags = emptyList<String>()
                        waitFor("the call is drawn in the small window of run $run of $theme", 30_000) {
                            instrumentation.runOnMainSync {
                                tags = windowNodes(small).mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
                            }
                            "beacon-voice-presence" in tags
                        }
                        lines += measureExpand(small, full, words, scroll, "off", theme, run)
                    }
                }
            }
        } finally {
            app.calls.update { CallState() }
        }
        val saved = File(folder, "measure.txt").readLines()
        assertEquals("six runs, six lines: ${saved.joinToString("; ")}", 6, saved.size)
        assertTrue("each run's own line is in the file: ${lines.joinToString("; ")}", lines.all { it in saved })
    }

    /**
     * Case 1a of round 5 (Root, 22 Dec): Android itself puts the live call in a small window, and the expand asks for the
     * unlock. The window is real (the test reads `isInPictureInPictureMode`), not a call to the app's own mode-change hook.
     */
    @Test fun aRealCallWindowAsksOnExpandAtOnce() = realCallWindow("now", screenOff = false)

    /**
     * Case 1b of round 5: the screen goes off and on inside "After 5 minutes" and the phone changes its look while it is off, so
     * Android builds the small window again. The five minutes then pass and coming back still asks for the unlock. Both write to the log whether Android recreated Beacon and how the window came back.
     * The switch comes seconds after leaving, so only the stored leave shows whether the rebuild kept it; the older app passes the rest.
     */
    @Test fun aRealCallWindowAsksOnExpandAfterFiveMinutesWithTheScreenOff() = realCallWindow("5m", screenOff = true)

    /** Beacon is stopped normally and then built again before it starts: the order that loses the first leave without the guard. */
    @Test fun aSmallCallWindowRebuiltWhileStoppedKeepsItsFirstLeave() = realCallWindow("5m", screenOff = false, rebuildStopped = true)

    /**
     * Case 1 of the round, once for both choices: a fake live call, a real small window, the screen off and on inside it, then
     * the window back. The cover is polled rather than waited on, so the code without the fix fails on the assertion here
     * instead of on a test timeout.
     */
    private fun realCallWindow(choice: String, screenOff: Boolean, rebuildStopped: Boolean = false) {
        val record = JSONObject().put("lock", choice).put("screen_off", screenOff)
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        app.calls.update { CallState(active = true, state = "listening", callId = "fixture-call-270", startedAt = System.currentTimeMillis()) }
        try {
            ResumedBeacon().use { beacon ->
                beacon.launch()
                waitFor("Beacon starts before the small window", 30_000, check = {
                    beacon.activity?.let { !coveredInWindow(it) } == true
                })
                setLock(choice)
                val first = checkNotNull(beacon.activity)
                val standIn = LockLeaveStore.read(app)
                var asked = false
                instrumentation.runOnMainSync { asked = first.enterPictureInPictureMode(PictureInPictureParams.Builder().build()) }
                waitFor("Android puts the live call in a real small window", 30_000, check = { liveBeacon(inPip = true) != null })
                val small = checkNotNull(liveBeacon(inPip = true))
                record.put("enter_asked", asked).put("in_small_window", small.isInPictureInPictureMode)
                assertTrue("Android put the live call in a real small window", small.isInPictureInPictureMode)
                // Android calls the full window small at once, then builds the small one, and that one records the leave.
                waitFor("the small window stands and records its leave", 15_000, check = {
                    liveBeacon(inPip = true)?.let { it !== first } == true && LockLeaveStore.read(app) != standIn
                })
                val built = checkNotNull(liveBeacon(inPip = true))
                val firstLeave = LockLeaveStore.read(app)
                val leftBy = SystemClock.elapsedRealtime()
                if (rebuildStopped) {
                    shell("input keyevent KEYCODE_SLEEP")
                    waitFor("the small window stops with the screen", 15_000, check = { built.lifecycle.currentState == Lifecycle.State.CREATED && !built.isChangingConfigurations })
                    instrumentation.runOnMainSync { built.recreate() }
                    waitFor("the small window is built again", 30_000, check = { liveBeacon(inPip = true)?.let { it !== built } == true })
                    Thread.sleep(1_000)
                    assertEquals("the time away still counts from the first leave", firstLeave, LockLeaveStore.read(app))
                    return
                }
                if (screenOff) {
                    // The screen goes off: the app stops, and the first leave stands. The choice's five minutes then really pass
                    // (Root, 22 Dec: no aged stand-in, which the gate ignores as an older leave and would fake the wait). They
                    // count from the first leave: the screen is on again after one, and Beacon is a new window by then.
                    shell("input keyevent KEYCODE_SLEEP")
                    Thread.sleep(4_000)
                    record.put("screen_state", wakefulness())
                    assertTrue("the emulator really turned its screen off", "Asleep" in wakefulness())
                    val night = shell("cmd uimode night").substringAfter(':').trim()
                    restoreNight = night
                    shell("cmd uimode night ${if (night == "yes") "no" else "yes"}")
                    Thread.sleep(50_000)
                    shell("input keyevent KEYCODE_WAKEUP")
                    record.put("screen_on_after_seconds", (SystemClock.elapsedRealtime() - leftBy) / 1000)
                    waitFor("Android builds the small window again", 30_000, check = { liveBeacon(inPip = true)?.let { it !== built } == true })
                    assertEquals("the time away still counts from the first leave", firstLeave, LockLeaveStore.read(app))
                    Thread.sleep((leftBy + 310_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    shell("input keyevent KEYCODE_WAKEUP")
                    Thread.sleep(1_000)
                }
                waitFor("the live call stays in a real small window after screen on", 15_000, check = { liveBeacon(inPip = true) != null })
                val beforeExpand = checkNotNull(liveBeacon(inPip = true))
                record.put("recreated_by_android", beforeExpand !== first)
                record.put("still_in_small_window", beforeExpand.isInPictureInPictureMode)
                // Must 1 (Root, 22 Dec): a start inside the small window is not a return. The first leave stands until the
                // window grows back, so the lock must not fall at screen-on behind the call-only view.
                val smallUntil = SystemClock.elapsedRealtime() + 5_000
                while (!LockLeaveStore.locked && SystemClock.elapsedRealtime() < smallUntil) Thread.sleep(100)
                record.put("locked_while_small", LockLeaveStore.locked)
                val (how, expanded) = bringTheCallBack(beacon)
                record.put("expand", how).put("expanded_after_seconds", (SystemClock.elapsedRealtime() - leftBy) / 1000)
                val deadline = SystemClock.elapsedRealtime() + 20_000
                var cover = coveredInWindow(expanded)
                while (!cover && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(100)
                    cover = coveredInWindow(beacon.activity?.takeIf { !it.isInPictureInPictureMode } ?: expanded)
                }
                record.put("locked_after_expand", LockLeaveStore.locked).put("cover", cover)
                logCase(if (screenOff) "1b" else "1a", record)
                assertTrue("the return from the small window shows the Unlock button", cover)
            }
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            app.calls.update { CallState() }
        }
    }

    private fun wakefulness(): String = shell("dumpsys power | grep mWakefulness")

    /**
     * The owner's expand: the app is brought to the front the way a tap on its own task does, which makes Android grow the
     * small window back. An emulator whose window keeps its own controls is told the same thing through the app's hook, and
     * the log says which path it was so the run never claims more than it did.
     */
    private fun bringTheCallBack(beacon: ResumedBeacon): Pair<String, BeaconActivity> {
        fun expanded(): BeaconActivity? {
            var found: BeaconActivity? = null
            instrumentation.runOnMainSync {
                found = beacon.activity?.takeIf { !it.isInPictureInPictureMode && it.window.decorView.width > 0 }
            }
            return found
        }
        val reorder = shell("am start -W --activity-reorder-to-front -n ${app.packageName}/dev.hermes.android.BeaconActivity")
        var until = SystemClock.elapsedRealtime() + 10_000
        while (expanded() == null && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
        expanded()?.let { return "reorder-to-front" to it }
        val launcher = shell("am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${app.packageName}/.MainActivity")
        until = SystemClock.elapsedRealtime() + 10_000
        while (expanded() == null && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
        expanded()?.let { return "launcher" to it }
        throw AssertionError("Android did not expand the small window: ${reorder.lineSequence().lastOrNull().orEmpty()} / ${launcher.lineSequence().lastOrNull().orEmpty()}")
    }

    /** Case 1 says in its own log whether Android recreated Beacon and how the window came back (Root, 22 Dec). */
    private fun logCase(name: String, record: JSONObject) {
        val line = JSONObject(record.toString()).put("case", name).put("sdk", Build.VERSION.SDK_INT).toString()
        android.util.Log.i("LockBeacon270", line)
        runCatching {
            val dir = File(requireNotNull(app.getExternalFilesDir(null)), "lock-270-r5").apply { mkdirs() }
            File(dir, "cases.jsonl").appendText(line + "\n")
        }
    }

    /**
     * Case 4 of round 5 (audit section 7): "At once", a request arrives while Beacon is open, then Home. The notice is posted
     * again in the words the lock allows, offers no Allow, keeps its first alert (no second sound), and nothing is approved.
     */
    @Test fun aRequestInsideBeaconGoesPublicAndSilentWhenHomeLocksAtOnce() {
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val decisions = CopyOnWriteArrayList<Boolean>()
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) { decisions += approved }
            override suspend fun result(id: String, result: JSONObject) = Unit
            override suspend fun state(state: JSONObject) = Unit
        }
        val clock = SystemClock::elapsedRealtime
        val engine = HermesPhoneEngine(RealPhoneTools(app), link, HandledRequests(mutableMapOf(), { true }, clock), clock, { true })
        val request = HermesPhoneRequest(id, "phone_calendar_create", json("title" to "Synthetic meeting"), SystemClock.elapsedRealtime() + 120_000)
        val card = PhoneCard(listOf(PhoneLine("{0}", listOf("Synthetic meeting in Calendar"))))
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        fun posted() = manager.activeNotifications.firstOrNull { it.tag == "phone:$id" && it.id == 6 }?.notification
        fun text() = posted()?.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
        setLock("off")
        LockLeaveStore.locked = false
        LockLeaveStore.write(app, LockLeave(SystemClock.elapsedRealtime(), bootCount(app)))
        @Suppress("UNCHECKED_CAST")
        val cardsFlow = HermesPhoneRequests::class.java.getDeclaredField("_cards").apply { isAccessible = true }
            .get(HermesPhoneRequests) as kotlinx.coroutines.flow.MutableStateFlow<List<HermesPhoneCard>>
        val priorCards = cardsFlow.value
        val scope = Scope("https://lock-fixture.invalid", "synthetic-owner", "default", nativeProvider = "fixture")
        val held = HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card))
        try {
            ActivityScenario.launch(BeaconActivity::class.java).use { beacon ->
                compose.waitUntil(30_000) { !covered() }
                setLock("now")
                // The open request is one of the app's waiting cards, so the leave's repost finds it.
                cardsFlow.value = listOf(HermesPhoneCard(scope, held, engine))
                HermesPhoneRequests.notify(app, request, card)
                val postedBy = SystemClock.elapsedRealtime() + 10_000
                while (posted() == null && SystemClock.elapsedRealtime() < postedBy) Thread.sleep(25)
                val open = requireNotNull(posted()) { "the request is posted while Beacon is open" }
                assertTrue("the open Beacon shows the request's own words: ${text()}", text().contains("Synthetic meeting"))
                assertEquals("an open Beacon offers Allow once and Deny", listOf("Allow once", "Deny"), open.actions.map { it.title.toString() })
                // Turning or folding the phone is no leave: the owner is still inside, so the notice keeps its words and its Allow.
                beacon.recreate()
                compose.waitUntil(30_000) { !covered() }
                Thread.sleep(1_000)
                assertTrue("a rebuilt Beacon keeps the request's own words: ${text()}", text().contains("Synthetic meeting"))
                // Home: Beacon leaves, the lock is due at once, and the open notice is posted again in the words the lock allows.
                beacon.moveToState(Lifecycle.State.CREATED)
                val until = SystemClock.elapsedRealtime() + 20_000
                while (text() != serviceText(app, "Open Beacon to review this request.") && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
                val locked = requireNotNull(posted()) { "the notice stays in the shade" }
                assertEquals("the repost shows the public words only", serviceText(app, "Open Beacon to review this request."), text())
                assertFalse("no private word of the request stays in the shade", text().contains("Synthetic meeting"))
                assertEquals("only Review is offered while locked", listOf(serviceText(app, "Review request")), locked.actions.map { it.title.toString() })
                assertTrue("the repost does not alert a second time", locked.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
                assertTrue("nothing was approved", decisions.isEmpty())
                // A request the owner swiped away does not come back with the next repost.
                manager.cancel("phone:$id", 6)
                val goneBy = SystemClock.elapsedRealtime() + 5_000
                while (posted() != null && SystemClock.elapsedRealtime() < goneBy) Thread.sleep(25)
                dev.hermes.android.push.LockDueNotices.due(app)
                Thread.sleep(1_500)
                assertTrue("a swiped request stays away", posted() == null)
                // Back: the cover asks for the unlock before anything else.
                beacon.moveToState(Lifecycle.State.RESUMED)
                compose.waitUntil(30_000) { covered() }
            }
        } finally {
            cardsFlow.value = priorCards
            setLock("off")
            LockLeaveStore.locked = false
            HermesPhoneRequests.cancelNotification(app, id)
        }
    }
}
