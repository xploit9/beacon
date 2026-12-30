package dev.hermes.android.voice

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.digest
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.data.defaultVoiceModel
import dev.hermes.android.data.defaultVoiceName
import dev.hermes.android.ui.BeaconSettings
import dev.hermes.android.liveTestProfile
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Release fixture for the delta-5 call repairs: the key screen, a fresh live greeting, and a start that fails after the tap. */
class CallsFix5Probe {
    @get:Rule(order = 0) val signIn = DemoCallSignIn("beaconFix5")
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private val args get() = InstrumentationRegistry.getArguments()
    private val app get() = ui.activity.application as BeaconApplication
    private val vm get() = ui.runOnIdle { ViewModelProvider(ui.activity)[BeaconViewModel::class.java] }
    private val store get() = VoiceKeyStore(app)
    private fun artifact(name: String) = File(app.filesDir, "calls-fix5-$name")
    private fun tag(name: String) = ui.onNodeWithTag(name)
    private fun haveTag(name: String) = ui.onAllNodesWithTag(name).fetchSemanticsNodes().isNotEmpty()
    private fun waitTag(name: String) = ui.waitUntil(20_000) { haveTag(name) }
    private fun tap(name: String) = tag(name).performScrollTo().performClick()
    private fun guard() {
        check(args.getString("beaconFix5") == "1" && signIn.staged &&
            signIn.origin.digest() == args.getString("isolatedOriginSha256") &&
            args.getString("fixtureSerial") in setOf("emulator-5574", "emulator-5576", "emulator-5578", "emulator-5582", "emulator-5584"))
    }
    private fun settings() {
        val model = vm
        ui.setContent { BeaconTheme(dark = true) { BeaconSettings(model, pluginAbsent = false) } }
        waitTag("voice-hero")
    }

    @Test(timeout = 120_000) fun identifyDemoPairing() = runBlocking<Unit> {
        guard()
        val source = BeaconClient(app.auth.read(signIn.origin), app.auth, persistContext = false)
        try {
            check(source.auth.origin.digest() == signIn.origin.digest())
            val id = requireNotNull(dev.hermes.android.data.NativePairing.link(app, source)) { "Beacon did not link this emulator" }
            artifact("pairing.txt").writeText(id)
            check(dev.hermes.android.data.NativePairing.devices(source).any { it.id == id })
        } finally { source.closeNative() }
    }

    @Test fun enterGeminiKeyOnSettingsScreen() {
        guard()
        settings()
        if (store.hasKey("gemini")) return
        if (haveTag("voice-add-key")) tap("voice-add-key") else tap("voice-manage-key")
        waitTag("voice-provider-key")
        tag("voice-provider-key").performScrollTo().performClick()
        artifact("key-ready").writeText("ready")
        // Entry passes only privately typed characters. Do not report semantics from this page.
        val typed = artifact("key-typed")
        val inputDeadline = SystemClock.elapsedRealtime() + 45_000
        while (!typed.exists() && SystemClock.elapsedRealtime() < inputDeadline) Thread.sleep(100)
        check(typed.delete()) { "The host did not finish entering the Gemini key" }
        if (runCatching { tag("voice-provider-key").performImeAction() }.isFailure) error("Could not submit the key form")
        val end = SystemClock.elapsedRealtime() + 95_000
        while (SystemClock.elapsedRealtime() < end) {
            if (store.hasKey("gemini") && store.settings(liveTestProfile).provider == "gemini" && haveTag("voice-manage-key") && !haveTag("voice-provider-key")) return
            if (haveTag("voice-key-continue-anyway") && store.hasKey("gemini")) {
                if (runCatching { tap("voice-key-continue-anyway") }.isFailure) error("Could not leave the tested key form")
            }
            Thread.sleep(200)
        }
        error("Gemini key verification did not return to the Voice & calls page")
    }

    @Test fun removeGeminiKeyThroughSettingsAndCaptureAbsence() {
        guard()
        ui.runOnIdle { app.calls.hangup() }
        ui.waitUntil(20_000) { app.calls.service == null && !app.calls.state.value.active }
        settings()
        if (store.hasKey("gemini")) {
            tap("voice-manage-key")
            waitTag("voice-key-remove")
            tap("voice-key-remove")
            waitTag("voice-key-remove-confirm")
            tag("voice-key-remove-confirm").performClick()
        }
        waitTag("voice-add-key")
        check(!store.hasKey("gemini") && store.settings(liveTestProfile).provider == "gemini")
        tag("voice-add-key").performScrollTo().assertIsDisplayed()
        ui.waitForIdle()
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        artifact("add-key.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test(timeout = 180_000) fun aFreshChatGreetsWithTheModelsOwnWords() = runBlocking<Unit> {
        guard()
        check(store.settings(liveTestProfile).provider == "gemini" && store.hasKey("gemini"))
        val source = BeaconClient(app.auth.read(signIn.origin), app.auth, persistContext = false)
        val calls = app.calls
        val proof = JSONObject()
        var session = ""
        var callId = ""
        try {
            calls.prewarm.paused = true
            calls.ownerScope = source.scope
            calls.uiVisible = true
            val enteredAt = SystemClock.elapsedRealtime()
            val entry = calls.prepareFreshConversation(source)
            session = entry.storedSessionId
            val row = source.nativeGet("/api/sessions/$session", mapOf("profile" to source.scope.profile))
            check(dev.hermes.android.data.nativeSessionFlag(row, "hidden")) { "The fresh chat is hidden before the tap" }
            assertEquals(0, row.optInt("message_count", -1))
            proof.put("session", session).put("prepared_hidden", true).put("preparation_ms", SystemClock.elapsedRealtime() - enteredAt)
            withContext(Dispatchers.Main.immediate) { calls.start(source, null, preparedFresh = entry) }
            withTimeout(60_000) {
                while (true) {
                    val state = calls.state.value
                    if (state.callId.isNotBlank()) { callId = state.callId; proof.put("call", callId) }
                    val first = calls.stageLog.firstOrNull { it.optString("stage") == "first_model_audio" }
                    val greeting = state.transcripts.firstOrNull { it.role == "assistant" && it.text.isNotBlank() }
                    if (callId.isNotBlank() && first != null && greeting != null) {
                        proof.put("greeting_text", greeting.text).put("greeting_characters", greeting.text.length)
                        proof.put("first_model_audio_ms", first.getLong("elapsed_ms"))
                        for (name in listOf("grant_ok", "context_ok", "provider_open", "provider_setup_ok", "mic_streaming"))
                            proof.put(name, calls.stageLog.firstOrNull { it.optString("stage") == name }?.getLong("elapsed_ms") ?: -1)
                        break
                    }
                    check(state.active) { "The call ended before the model greeted" }
                    delay(25)
                }
            }
            check(calls.state.value.voiceProvider == "gemini")
            check(calls.state.value.conversationScope?.session == session)
            proof.put("provider", "gemini").put("greeting_from_provider", true)
            delay(1200)
            withContext(Dispatchers.Main.immediate) { calls.hangup() }
            withTimeout(45_000) { while (calls.service != null || calls.state.value.active) delay(100) }
            var callStatus = source.nativeRequest("/api/plugins/beacon/mobile/calls/$callId")
            val closed = callStatus.optBoolean("closed")
            proof.put("server_closed", closed)
            assertTrue("Hermes closes the hangup", closed)
            // The plugin writes the call's final receipt just after the close; give it a moment rather than read a stale row.
            val receiptDeadline = SystemClock.elapsedRealtime() + 20_000
            while (callStatus.optInt("transcript_events", 0) == 0 &&
                SystemClock.elapsedRealtime() < receiptDeadline) {
                delay(250)
                callStatus = source.nativeRequest("/api/plugins/beacon/mobile/calls/$callId")
            }
            val transcriptEvents = callStatus.optInt("transcript_events", 0)
            proof.put("transcript_events", transcriptEvents).put("transcript_complete", callStatus.optBoolean("complete"))
            assertTrue("The model's greeting reached the call transcript", transcriptEvents > 0)
            val kept = runCatching { source.nativeGet("/api/sessions/$session", mapOf("profile" to source.scope.profile)) }.getOrNull()
            proof.put("chat_kept", kept != null).put("chat_kept_messages", kept?.optInt("message_count", -1) ?: -1)
            assertTrue("A call that became active keeps its chat", kept != null)
            proof.put("passed", true)
        } finally {
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.Main.immediate) { calls.hangup() }
                    withTimeout(45_000) { while (calls.service != null || calls.state.value.active) delay(100) }
                } catch (_: Throwable) {}
                calls.prewarm.paused = false
                calls.ownerScope = null
                calls.uiVisible = false
                artifact("live-proof.json").writeText(proof.toString())
                if (session.isNotBlank()) artifact("live-session.txt").writeText(session)
                source.closeNative()
            }
        }
    }

    @Test(timeout = 180_000) fun aFailedStartRetiresItsPreparedChat() = runBlocking<Unit> {
        guard()
        val source = BeaconClient(app.auth.read(signIn.origin), app.auth, persistContext = false)
        val calls = app.calls
        val proof = JSONObject()
        var session = ""
        try {
            calls.prewarm.paused = true
            calls.ownerScope = source.scope
            calls.uiVisible = true
            val entry = calls.prepareFreshConversation(source)
            session = entry.storedSessionId
            val row = source.nativeGet("/api/sessions/$session", mapOf("profile" to source.scope.profile))
            check(dev.hermes.android.data.nativeSessionFlag(row, "hidden"))
            proof.put("session", session)
            val refused = VoiceSessionCredentials("gemini", "synthetic-refused-provider-key", defaultVoiceModel("gemini"),
                defaultVoiceName("gemini"), "balanced")
            // The tap took the prepared chat; the provider refuses its setup, so the start fails after the tap and never connects.
            withContext(Dispatchers.Main.immediate) { privateStart(source, entry, refused) }
            withTimeout(120_000) {
                while (true) {
                    val state = calls.state.value
                    if (!state.active && calls.service == null && state.error.isNotBlank()) break
                    delay(100)
                }
            }
            proof.put("shown_error", calls.state.value.error)
            proof.put("stages_seen", calls.stageLog.map { it.optString("stage") }.distinct().toString())
            val deadline = SystemClock.elapsedRealtime() + 30_000
            var gone = false
            while (SystemClock.elapsedRealtime() < deadline) {
                try {
                    source.nativeGet("/api/sessions/$session", mapOf("profile" to source.scope.profile))
                    delay(250)
                } catch (error: ApiFailure) {
                    if (error.status == 404) { gone = true; break }
                    throw error
                }
            }
            assertTrue("The failed start's prepared chat is gone from Hermes", gone)
            proof.put("chat_gone", true).put("readback_status", 404).put("passed", true)
        } finally {
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.Main.immediate) { calls.hangup() }
                    withTimeout(45_000) { while (calls.service != null || calls.state.value.active) delay(100) }
                } catch (_: Throwable) {}
                calls.prewarm.paused = false
                calls.ownerScope = null
                calls.uiVisible = false
                artifact("failure-proof.json").writeText(proof.toString())
                if (session.isNotBlank()) artifact("failure-session.txt").writeText(session)
                source.closeNative()
            }
        }
    }

    /** The tap's own start, with credentials the provider refuses: the service fails it the way a refused setup does. */
    private suspend fun privateStart(client: BeaconClient, prepared: dev.hermes.android.data.NativeSessionBinding,
                                     credentials: VoiceSessionCredentials) = suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
        val method = CallController::class.java.declaredMethods.single {
            it.name == "start" && it.parameterTypes.size >= 2 &&
                it.parameterTypes[0] == BeaconClient::class.java && it.parameterTypes[1] == IncomingCall::class.java
        }
        method.isAccessible = true
        try {
            method.invoke(app.calls, client, null, prepared.storedSessionId, credentials, SystemClock.elapsedRealtime(),
                dev.hermes.android.phone.PhoneOrigin.LiveCall, prepared, null, emptyList<CallTranscript>(), null, continuation)
        } catch (error: java.lang.reflect.InvocationTargetException) { throw error.targetException }
    }
}
