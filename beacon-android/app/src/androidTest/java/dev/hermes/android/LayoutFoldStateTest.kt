package dev.hermes.android

import android.content.pm.ActivityInfo
import android.os.SystemClock
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.ui.TranscriptScrollProbe
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.voice.CallController
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

class LayoutFoldStateTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun expanded(vm: BeaconViewModel) = vm.composerExpanded.value == vm.composerScopeKey()
    private fun model(beacon: ResumedBeacon): BeaconViewModel {
        lateinit var result: BeaconViewModel
        instrumentation.runOnMainSync { result = ViewModelProvider(checkNotNull(beacon.activity))[BeaconViewModel::class.java] }
        return result
    }
    @Suppress("UNCHECKED_CAST")
    private fun callFlow(app: BeaconApplication) = CallController::class.java.getDeclaredField("_state")
        .apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>

    @Test(timeout = 300_000) fun rotationAndCoverSwitchKeepChatDraftScrollAndActiveCall() {
        assumeTrue("requires the leased fold driver", FoldDrive.enabled)
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        assertFalse("never replace an active call", app.calls.state.value.active || app.calls.service != null)
        val priorPreferences = runBlocking { app.preferences.data.first() }
        val priorCall = app.calls.state.value
        val priorOwner = app.calls.ownerScope
        val acceleration = FoldDrive.sh("settings get system accelerometer_rotation").trim()
        val beacon = ResumedBeacon()
        try {
            runBlocking { app.preferences.edit {
                it[stringPreferencesKey("origin")] = ""
                it[booleanPreferencesKey("setup_complete")] = true
                it[booleanPreferencesKey("setup_active")] = false
            } }
            FoldDrive.hinge(180); FoldDrive.wake()
            FoldDrive.sh("settings put system accelerometer_rotation 0")
            FoldDrive.sh("settings put system user_rotation 0")
            beacon.launch(); beacon.on(inner = true, what = "before the test")
            val original = model(beacon)
            val draft = TextFieldValue("A synthetic draft", TextRange(2, 8))
            instrumentation.runOnMainSync {
                original.openSyntheticChat("layout-state", "Synthetic chat", scoped = true)
                original.appFlow.value = original.appFlow.value.copy(tab = "Chat", showSessions = true, authenticated = true,
                    connected = false, loading = false, restoringSession = false, initialChatReady = true, setupWizard = false)
                original.chatFlow.value = original.chatFlow.value.copy(projectionReady = true, messages = (0..49).map { i ->
                    Message.from(json("role" to if (i % 2 == 0) "user" else "assistant", "content" to "Synthetic line $i", "row_id" to i + 1), i, "layout-state")
                })
                original.composer(draft)
                original.toggleSessions(true)
            }
            waitFor("chat list ready", 30_000) { TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount?.let { it > 20 } == true }
            var windowWidth = 0; var windowHeight = 0
            instrumentation.runOnMainSync { windowWidth = checkNotNull(beacon.activity).window.decorView.width; windowHeight = checkNotNull(beacon.activity).window.decorView.height }
            repeat(4) {
                if (original.chat.value.anchorId.isBlank()) {
                    val x = windowWidth * 3 / 4
                    FoldDrive.sh("input swipe $x ${windowHeight / 3} $x ${windowHeight * 3 / 4} 500")
                    SystemClock.sleep(600)
                }
            }
            waitFor("owner scroll was saved", 15_000) { original.chat.value.anchorId.isNotBlank() && TranscriptScrollProbe.state?.isScrollInProgress == false }
            val beforeScroll = checkNotNull(TranscriptScrollProbe.state).firstVisibleItemIndex
            val beforeList = TranscriptScrollProbe.state
            instrumentation.runOnMainSync { original.toggleSessions(true) }
            waitFor("drawer stays open before rotation", 15_000) { original.ui.value.showSessions }
            SystemClock.sleep(1000)
            assertTrue("drawer is open before rotation", original.ui.value.showSessions)
            val first = beacon.activity
            FoldDrive.sh("settings put system user_rotation 1")
            waitFor("rotated activity", 30_000) { beacon.activity != null && beacon.activity !== first }
            waitFor("rotated chat list", 30_000) { TranscriptScrollProbe.state !== beforeList && TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount?.let { it > 20 } == true }
            val rotated = model(beacon)
            assertEquals("layout-state", rotated.chat.value.sessionId)
            assertEquals(draft, rotated.composer.value)
            assertTrue(rotated.ui.value.showSessions)
            assertEquals("scroll on rotation", beforeScroll, checkNotNull(TranscriptScrollProbe.state).firstVisibleItemIndex)
            val expandedDraft = TextFieldValue("A synthetic long draft for the fold test that keeps the expanded field and its words through rotation and the cover. ".repeat(2).trim(), TextRange(2, 8))
            instrumentation.runOnMainSync {
                rotated.composer(expandedDraft)
                rotated.setComposerExpanded(true)
            }
            assertTrue("the expanded field is set on the rotated chat", expanded(rotated))
            val call = CallState(active = true, state = "listening", callId = "layout-call", conversationScope = GapsOwner.session("layout-state"))
            instrumentation.runOnMainSync { app.calls.ownerScope = GapsOwner; callFlow(app).value = call }
            val second = beacon.activity
            FoldDrive.sh("settings put system user_rotation 0")
            waitFor("call activity rotates", 30_000) { beacon.activity != null && beacon.activity !== second }
            assertEquals("layout-call", app.calls.state.value.callId)
            assertTrue(app.calls.state.value.active)
            assertEquals(expandedDraft, model(beacon).composer.value)
            assertTrue("expanded state survives rotation with a call", expanded(model(beacon)))
            FoldDrive.hinge(0); FoldDrive.wake(); beacon.on(inner = false, what = "on the cover")
            assertEquals("layout-call", app.calls.state.value.callId)
            assertTrue(app.calls.state.value.active)
            assertEquals("layout-state", model(beacon).chat.value.sessionId)
            assertEquals(expandedDraft, model(beacon).composer.value)
            assertTrue("expanded state survives folding to the cover", expanded(model(beacon)))
            assertTrue("open drawer survives folding", model(beacon).ui.value.showSessions)
            val cover = model(beacon)
            instrumentation.runOnMainSync { cover.toggleSessions(false) }
            waitFor("drawer closes on cover", 15_000) { !cover.ui.value.showSessions }
            FoldDrive.hinge(180); FoldDrive.wake(); beacon.on(inner = true, what = "after unfolding")
            assertEquals("layout-call", app.calls.state.value.callId)
            assertTrue(app.calls.state.value.active)
            assertEquals("layout-state", model(beacon).chat.value.sessionId)
            assertEquals(expandedDraft, model(beacon).composer.value)
            assertTrue("expanded state survives unfolding", expanded(model(beacon)))
            instrumentation.runOnMainSync { model(beacon).setComposerExpanded(false) }
            assertFalse("closed drawer survives unfolding", model(beacon).ui.value.showSessions)
            val beforeClosedRotation = beacon.activity
            FoldDrive.sh("settings put system user_rotation 1")
            waitFor("closed drawer activity rotates", 30_000) { beacon.activity != null && beacon.activity !== beforeClosedRotation }
            assertFalse("closed drawer survives rotation", model(beacon).ui.value.showSessions)
            instrumentation.runOnMainSync { callFlow(app).value = priorCall }
            waitFor("chat after the call", 30_000) { TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount?.let { it > 20 } == true }
            assertEquals("scroll after cover and inner", beforeScroll, checkNotNull(TranscriptScrollProbe.state).firstVisibleItemIndex)
        } finally {
            instrumentation.runOnMainSync { callFlow(app).value = priorCall; app.calls.ownerScope = priorOwner }
            runCatching { FoldDrive.hinge(180); FoldDrive.wake() }
            FoldDrive.sh("settings put system user_rotation 0")
            if (acceleration in setOf("0", "1")) FoldDrive.sh("settings put system accelerometer_rotation $acceleration")
            beacon.close()
            runBlocking { app.preferences.updateData { priorPreferences } }
        }
    }
}
