package dev.hermes.android.voice

import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconActivity
import dev.hermes.android.core.digest
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativePairing
import dev.hermes.android.preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Rule

/**
 * Opt-in against the isolated demo: a real call records its networks at the start and when the phone's connection changes. The call
 * itself is synthetic: text only, no audio kept. The host checks the uploaded call_diagnostics row afterwards.
 */
class CallNetworkDiagnosticsDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn("beaconNetworkProbe")
    @get:Rule(order = 1) val screen = createAndroidComposeRule<BeaconActivity>()
    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).let { descriptor -> android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() } }

    /** Real demo grant and timeline, with the phone's radios and uploader. This test does not open a voice provider. */
    @Test(timeout = 150_000) fun anAdmittedDemoTimelineKeepsTheOfflineTransition() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("fixtureSerial") == "emulator-5578" && args.getString("beaconNetworkTransport") == "1")
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val origin = signIn.origin
        check(origin.isNotBlank() && origin.digest() == args.getString("isolatedOriginSha256"))
        val client = BeaconClient(app.auth.read(origin), app.auth, persistContext = false)
        val paired = checkNotNull(NativePairing.deviceId(app, client.scope))
        check(NativePairing.devices(client).single().id == paired)
        check(!app.calls.state.value.active && shell("cmd connectivity airplane-mode").trim() == "disabled")
        val grant = client.nativeRequest("/api/plugins/beacon/mobile/calls", "POST",
            phoneKeyCallBody("gemini", client.scope.profile, null))
        val id = grant.getString("call_id")
        try {
            check(takesNetworkDiagnostics(client.nativeCallContext(id)))
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("call_probe_id", id) })
            val sync = NativeCallTranscriptSync(client::nativeRequest, id, this) {}
            val offline = kotlinx.coroutines.CompletableDeferred<Unit>()
            val recovered = kotlinx.coroutines.CompletableDeferred<Unit>()
            val sampler = CallNetworkSampler(checkNotNull(callNetworkSource(app))) { sample ->
                sync.event(networkStage(sample).put("turn_id", "connection").put("at_ms", sample.elapsedMs))
                if (!sample.state.wifi && !sample.state.cellular) offline.complete(Unit)
                else if (offline.isCompleted) recovered.complete(Unit)
            }
            try {
                sampler.start()
                try {
                    shell("cmd connectivity airplane-mode enable")
                    withTimeout(20_000) { offline.await() }
                    delay(2500)
                } finally { shell("cmd connectivity airplane-mode disable") }
                withTimeout(40_000) {
                    recovered.await()
                    while (runCatching { NativePairing.devices(client).single().id }.getOrNull() != paired) delay(250)
                }
            } finally {
                sampler.stop()
                check(sync.finish()) { "Hermes did not acknowledge finalization" }
            }
        } finally {
            confirmHostCallCleanup { method ->
                client.nativeRequest("/api/plugins/beacon/mobile/calls/$id", method, if (method == "DELETE") JSONObject() else null)
            }
        }
    }

    @Test(timeout = 300_000) fun aCallReportsItsNetworkAtStartAndOnAChange() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val origin = args.getString("isolatedOriginSha256").orEmpty()
        assumeTrue(args.getString("fixtureSerial") == "emulator-5578" && origin.matches(Regex("[a-f0-9]{64}")))
        check(args.getString("beaconNetworkProbe") == "1") { "Opt-in with --arg beaconNetworkProbe=1" }
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val address = app.preferences.data.first()[stringPreferencesKey("origin")].orEmpty()
        check(address.isNotBlank() && address.digest() == origin) { "The app is signed in to a different Hermes" }
        val client = BeaconClient(app.auth.read(address), app.auth, persistContext = false)
        check(NativePairing.devices(client).single().id == NativePairing.deviceId(app, client.scope))
        check(!app.calls.state.value.active) { "A call is already on" }
        fun samples() = app.calls.stageLog.filter { it.optString("stage") == NETWORK_SAMPLE_STAGE }
        var callId = ""
        try {
            withContext(Dispatchers.Main.immediate) { app.calls.start(client) }
            withTimeout(60_000) {
                app.calls.state.first { it.active && it.callId.isNotBlank() && it.state in setOf("listening", "speaking") }
                while (app.calls.stageLog.none { it.optString("stage") == "first_model_audio" }) {
                    check(app.calls.state.value.active) { "Call ended before Gemini produced audio" }
                    delay(50)
                }
            }
            callId = app.calls.state.value.callId
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("call_probe_id", callId) })
            val first = withTimeout(30_000) {
                var found: JSONObject? = null
                while (found == null) {
                    found = samples().firstOrNull()
                    if (found == null) delay(200)
                }
                found
            }
            check(listOf("vpn", "vpn_validated", "wifi", "cellular").all { first.opt(it) is Boolean })
            check(setOf("type", "stage", "elapsed_ms", "vpn", "vpn_validated", "wifi", "cellular", "changes")
                == first.keys().asSequence().toSet()) { "The sample carries only its own fields" }
            val initialChanges = first.getInt("changes")
            var changed: JSONObject? = null
            check(shell("cmd connectivity airplane-mode").trim() == "disabled") { "Airplane mode must start disabled" }
            try {
                shell("cmd connectivity airplane-mode enable")
                changed = withTimeout(45_000) {
                    var found: JSONObject? = null
                    while (found == null) {
                        val newest = samples().maxByOrNull { it.optInt("changes") }
                        if (newest != null && newest.optInt("changes") > initialChanges) found = newest else delay(500)
                    }
                    found
                }
            } finally {
                shell("cmd connectivity airplane-mode disable")
            }
            val change = checkNotNull(changed) { "The network change was not recorded" }
            check(change.getInt("changes") > initialChanges) { "The network change was not recorded" }
            withTimeout(45_000) {
                while (samples().none { sample ->
                    sample.getInt("changes") > change.getInt("changes") &&
                        (sample.getBoolean("wifi") || sample.getBoolean("cellular"))
                }) delay(200)
                while (runCatching { NativePairing.devices(client).single().id }.getOrNull() != NativePairing.deviceId(app, client.scope)) delay(250)
            }
            println("NETWORK_SAMPLE_CHANGES " + change.getInt("changes"))
        } finally {
            if (app.calls.state.value.active) app.calls.hangup()
            withTimeout(60_000) { app.calls.state.first { !it.active } }
        }
    }
}
