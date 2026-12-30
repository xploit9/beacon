package dev.hermes.android.voice

import dev.hermes.android.VoiceHandoff
import dev.hermes.android.core.Scope
import dev.hermes.android.data.VoicePreferences
import dev.hermes.android.leavesVisionKeyPage
import dev.hermes.android.ui.VoiceKeySource
import dev.hermes.android.ui.voiceKeySource
import dev.hermes.android.ui.voiceModelChoiceStillShown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Root review fixes 3, 6 and 7: a missing key opens Voice & calls before the microphone or a call reservation,
 * a Hermes-reported key with a failed mint shows the provider line, and Hermes-key phones get live models and previews.
 */
class VoiceKeyCallGateTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }
        .firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "Run from the Android project" }

    private fun source(path: String) = File(app, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    @Test fun everyCallEntryChecksTheKeyBeforeTheMicrophoneOrReservation() {
        val vm = source("BeaconViewModel.kt")
        val request = vm.substringAfter("internal fun requestCall(active: BeaconClient, conversation: String").substringBefore("\n    }")
        val requestCheck = request.indexOf("voiceKeyAvailableForCall(active)")
        val requestMic = request.indexOf("checkSelfPermission")
        assertTrue("requestCall checks the key before the microphone prompt", requestCheck >= 0 && requestMic > requestCheck)
        assertTrue("no key opens Voice & calls", request.contains("openVoiceKeySettingsForCall(active, conversation)"))
        // The start asks for the key once more by itself, before it reserves anything (below).
        assertTrue("the microphone's answer comes before the start", request.indexOf("answer.await()") in requestMic until request.indexOf("app.calls.start("))

        val service = source("voice/BeaconCallService.kt")
        val start = service.substringAfter("private suspend fun start(").substringBefore("private suspend fun release(")
        val gate = start.indexOf("if (!voiceSettings.usable)")
        val active = start.indexOf("changeState { CallState(true")
        val grantSent = start.indexOf("earlyStage(early, \"grant_sent\"")
        assertTrue("the service checks for no key before reserving a call or sending a grant", gate in 0 until active && gate < grantSent)
        assertTrue(start.contains("callKeyAvailable(voiceSettings.provider, frozen.auth.profile, frozen)"))
        assertTrue("Hermes is asked for 4 s at most", source("data/VoiceKeyStore.kt").substringAfter("suspend fun callKeyAvailable(").contains("withTimeoutOrNull(4_000)"))
        assertTrue(start.contains("if (!hermesKey) throw MissingVoiceKeyException()"))
        assertTrue("a reported Hermes key with no token is a provider failure", start.contains("providerRejectionMessage(voiceSettings.provider, \"\")"))
        assertTrue(start.contains("needsToken = needsToken"))

        val callBeacon = vm.substringAfter("fun callBeacon() {").substringBefore("private suspend fun beaconChatOpened(")
        assertFalse("requestCall asks for the key, once the assistant's own profile is open", callBeacon.substringBefore("internal fun requestCall(").contains("voiceKeyAvailableForCall("))
        val retry = vm.substringAfter("fun retryCall(expectedId: String): Job = viewModelScope.launch {").substringBefore("fun closeCallFailure(")
        val retryCheck = retry.indexOf("voiceKeyAvailableForCall(active, target.profile)")
        assertTrue("retry opens Voice & calls instead of starting keyless", retryCheck >= 0 && retryCheck < retry.indexOf("app.calls.start"))

        val overlay = source("assist/AssistOverlayController.kt")
        assertTrue(overlay.contains("if (active != null && !model.voiceKeyAvailableForCall(active, model.preferences.value.assistantProfile)) { endWanted(OverlayLine.VoiceKey); return@launch }"))
        assertTrue(overlay.contains("if (!model.voiceKeyAvailableForCall(active)) { endWanted(OverlayLine.VoiceKey); return@launch }"))

        val agent = source("agentphone/AgentPhoneActivity.kt")
        val button = agent.substringAfter("TextButton(onClick = {").substringBefore("}, enabled = ui.phase == ViewPhase.Live")
        val agentCheck = button.indexOf("model.voiceKeyAvailable()")
        assertTrue("the agent-phone button checks the key before the microphone", agentCheck >= 0 && agentCheck < button.indexOf("microphone.launch"))
        val call = agent.substringAfter("fun call() {").substringBefore("init {")
        assertTrue("the agent-phone call rechecks before preparing a chat", call.indexOf("keyAvailable(callClient)") in 0 until call.indexOf("prepareFreshConversation"))
    }

    /** Unfolding or turning restarts the screen: that is no leaving, however long it takes. Behind Beacon's own lock it is not back yet. */
    @Test fun onlyARealLeavingTakesBeaconOutOfSightOfAPressOnCall() {
        val activity = source("BeaconActivity.kt")
        assertTrue(activity.contains("repeatOnLifecycle(Lifecycle.State.STARTED) { snapshotFlow { locked to (vm?.callOnlyWindow == true) }.collect { (behindLock, small) -> if (small) vm?.shown(false) else if (!behindLock) vm?.shown(true) } }"))
        assertEquals("nothing else says it is back", 1, Regex("shown\\(true\\)").findAll(activity).count())
        assertTrue(activity.substringAfter("internal fun leaveForeground() {").substringBefore("\n    }")
            .substringAfter("if (!isChangingConfigurations) {").substringBefore("\n        }").contains("vm?.shown(false)"))
    }

    @Test fun hermesKeyPhonesGetPreviewsAndLiveModelsThroughThePlugin() {
        val setup = source("ui/VoiceSetupPages.kt")
        assertTrue("a Hermes-key phone loads the live catalog through the plugin", setup.contains("VoiceCatalogCache.refresh(provider, \"\", store, identity) { p, _ -> pluginVoice?.catalog(p, identity)"))
        assertTrue("a Hermes-key phone gets preview controls", setup.contains("source.preview(provider, voice, language, sample)"))
        val cards = source("ui/VoicePreviewCards.kt")
        assertTrue(cards.contains("provider != \"openai\" && (canPreview || pluginPreview != null)"))
        assertTrue(cards.contains("controller.preview(voice, language, sample)"))
        val pluginVoice = source("ui/PluginVoice.kt")
        assertTrue(pluginVoice.contains("/api/plugins/beacon/mobile/voice-catalog"))
        assertTrue(pluginVoice.contains("/api/plugins/beacon/mobile/voice-preview"))
        val settings = source("ui/BeaconSettings.kt")
        assertTrue(settings.contains("pluginVoice = pluginVoice"))
        val wizard = source("ui/SetupWizard.kt")
        assertTrue(wizard.contains("pluginVoice = pluginVoice"))
    }

    @Test fun onlyTheAskingChatAndItsNavigationCanReceiveTheMediaAction() {
        val scope = Scope("https://fixture.invalid", "owner", "default", "chat")
        val ask = VoiceHandoff(scope, "screen", navigation = 5)
        assertTrue(ask.askingChatStillOpen(scope, 5))
        assertFalse(ask.askingChatStillOpen(scope.copy(session = "other"), 5))
        assertFalse(ask.askingChatStillOpen(scope.copy(profile = "work"), 5))
        assertFalse(ask.askingChatStillOpen(null, 5))
        assertFalse(ask.copy(targetCall = "ready").askingChatStillOpen(scope, 6))
    }

    @Test(timeout = 5_000) fun theReplacementKeepsItsLocalIdentityUntilTheGrantArrives() = runBlocking {
        val state = MutableStateFlow(CallState(active = true, state = "connecting", clientRequestId = "mine", visionAvailable = true))
        val handoff = async(start = CoroutineStart.UNDISPATCHED) { state.awaitVisionCall("mine") { true } }
        state.value = state.value.copy(state = "listening")
        yield()
        assertFalse(handoff.isCompleted)
        state.value = state.value.copy(callId = "gemini")
        assertEquals("gemini", handoff.await())
        assertTrue(runCatching { state.awaitVisionCall("other") { true } }.isFailure)
        assertTrue(runCatching { state.awaitVisionCall("mine") { false } }.isFailure)
    }

    @Test fun hiddenSwitchWaitsBeforeEndingGrok() {
        val switch = source("voice/BeaconCallService.kt").substringAfter("suspend fun switchToGemini(")
            .substringBefore("} catch (error:")
        val teardown = switch.indexOf("awaitHandoffTeardown(")
        val visibility = switch.indexOf("activityVisible", switch.indexOf("VoiceKeyAvailability.Available -> Unit"))
        assertTrue("Visibility must gate teardown", visibility in 0 until teardown)
    }

    @Test fun providerKeyBadgeWaitsForThePhoneKeyRead() {
        val page = source("ui/VoiceSetupPages.kt").substringAfter("fun voiceProviderPage(")
            .substringBefore("val options").substringAfter("var saved by remember")
        assertTrue(page.substringBefore('\n').contains("mutableStateOf<Set<String>?>(null)"))
    }

    @Test(timeout = 5_000) fun hiddenSwitchWakesOnCloseOrReturnToBeacon() = runBlocking {
        val visible = MutableStateFlow(false)
        val closing = MutableStateFlow(false)
        val closed = AtomicBoolean()
        val switching = AtomicBoolean()
        val destroyed = CompletableDeferred(Unit)
        var teardowns = 0
        suspend fun switch() {
            check(switching.compareAndSet(false, true))
            try {
                awaitHandoffVisibility(visible, closing)
                awaitHandoffTeardown(destroyed, { true }) {
                    finishCallOnce(closed, { closing.value = true }) { teardowns++ }
                }
            } finally {
                switching.set(false)
            }
        }

        val stopped = async(start = CoroutineStart.UNDISPATCHED) { runCatching { switch() } }
        yield()
        assertTrue(switching.get())
        assertEquals(0, teardowns)
        assertTrue(finishCallOnce(closed, { closing.value = true }) {})
        assertTrue(stopped.await().exceptionOrNull() is CancellationException)
        assertFalse(switching.get())
        assertEquals(0, teardowns)

        closed.set(false)
        closing.value = false
        val returned = async(start = CoroutineStart.UNDISPATCHED) { switch() }
        yield()
        assertEquals(0, teardowns)
        visible.value = true
        returned.await()
        assertEquals(1, teardowns)
        assertFalse(switching.get())
    }

    @Test fun switchUsesTheSameFenceAsARemoteEnd() = runBlocking {
        val closed = AtomicBoolean()
        val destroyed = CompletableDeferred(Unit)
        var closes = 0
        fun end() = finishCallOnce(closed) { closes++ }
        assertTrue(end())
        assertTrue(runCatching { awaitHandoffTeardown(destroyed, { true }, ::end) }.exceptionOrNull() is CancellationException)
        assertEquals(1, closes)
        closed.set(false)
        awaitHandoffTeardown(destroyed, { true }, ::end)
        assertEquals(2, closes)
        closed.set(false)
        assertTrue(runCatching { awaitHandoffTeardown(destroyed, { false }, ::end) }.isFailure)
        assertFalse(closed.get())
    }

    @Test fun newCallTrustGovernsReuseOfTheHandleAndWords() {
        val rejoin = CallRejoin("request", "call", "gemini", "prior")
        val words = listOf(CallTranscript("call:user:0", "user", "Private words"))
        assertEquals(null to emptyList<CallTranscript>(), CallTrust { true }.rejoinContext(rejoin, words))
        assertEquals(rejoin to words, CallTrust.open().rejoinContext(rejoin, words))
    }

    @Test fun backingOutOfTheInnerKeyPageClearsTheWish() {
        assertTrue(leavesVisionKeyPage("key", "home"))
        assertTrue(leavesVisionKeyPage("key", "provider"))
        assertFalse(leavesVisionKeyPage("key", "key"))
        assertFalse(leavesVisionKeyPage("home", "key"))
    }

    @Test fun bothVoicePagesChooseThePhoneKeyFirst() {
        assertEquals(VoiceKeySource.Phone, voiceKeySource(true, true))
        assertEquals(VoiceKeySource.Phone, voiceKeySource(true, false))
        assertEquals(VoiceKeySource.Hermes, voiceKeySource(false, true))
        assertEquals(VoiceKeySource.Missing, voiceKeySource(false, false))
    }

    @Test fun voiceAndPersonalityPicksDoNotInvalidateTheAutomaticModelLabel() {
        val pick = VoicePreferences()
        val shown = pick.copy(voice = "Puck", personality = "warm")
        val source = "default" to "source"
        assertTrue(voiceModelChoiceStillShown(pick, shown, source, source))
        assertFalse(voiceModelChoiceStillShown(pick, shown.copy(model = "explicit"), source, source))
        assertFalse(voiceModelChoiceStillShown(pick, shown.copy(provider = "grok"), source, source))
        assertFalse(voiceModelChoiceStillShown(pick, shown, source, "work" to "source"))
        assertFalse(voiceModelChoiceStillShown(pick, shown, source, "default" to "different"))
    }

    @Test fun allVoicesHasASingleRetryItem() {
        assertEquals(1, Regex("all-voices-retry").findAll(source("ui/FullVoicePage.kt")).count())
    }

    @Test fun voicePreviewsTakeTransientSpeechFocusAndReleaseIt() {
        val preview = source("ui/VoicePreviewController.kt")
        assertTrue(preview.contains("AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)"))
        assertTrue(preview.contains("setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)"))
        assertTrue(preview.contains("setWillPauseWhenDucked(true)"))
        assertTrue(preview.contains("if (change != AudioManager.AUDIOFOCUS_GAIN)"))
        assertTrue(preview.contains("audio.abandonAudioFocusRequest(focus)"))
    }

    @Test fun allVoicesUsesOfferedVoiceAndKeepsRetryForAFailedSmallListRead() {
        val full = source("ui/FullVoicePage.kt")
        assertTrue(full.contains("VoicePreferences(voice = selected).offeredVoice("))
        assertTrue(full.contains("!loading && full.isEmpty()"))
    }

    @Test fun finishedFullVoiceReadKeepsRetryEvenAfterAThrottledReopen() {
        val full = source("ui/FullVoicePage.kt")
        assertTrue("The Retry row depends on the missing full list after loading, including a throttled reopen",
            full.contains("if (!loading && full.isEmpty())"))
    }

    @Test fun removedModelsSayCallsUseNewestAndRefreshedSpecialtiesReplaceOld() {
        val setup = source("ui/VoiceSetupPages.kt")
        assertTrue(setup.contains("unavailable -> uiText(\"No longer offered. Calls use the newest model.\")"))
        assertTrue(setup.contains("specialModels = special"))
    }

    @Test fun theGrantSwitchMachineryAndPhoneKeyOnlyFallbackAreGone() {
        val direct = source("voice/DirectVoice.kt")
        for (gone in listOf("credentialLock", "attemptCredentials", "grantChanged", "refusedToken", "phoneKeyOnly", "granted("))
            assertFalse("$gone must not remain in DirectVoice", direct.contains(gone))
        assertFalse("phoneKeyOnly must not remain in VoiceKeyStore", source("data/VoiceKeyStore.kt").contains("phoneKeyOnly"))
        assertFalse("OpenAiWire must not carry a token request", source("voice/OpenAiWire.kt").contains("tokenRequest"))
        assertFalse("VoicePreview must not re-implement GeminiSpeech", source("voice/VoicePreview.kt").contains("GEMINI_MODEL"))
    }
}

