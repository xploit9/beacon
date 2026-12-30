package dev.hermes.android.voice

import android.app.NotificationManager
import android.media.AudioManager
import dev.hermes.android.push.incomingCallMayAlert
import dev.hermes.android.push.incomingCallMayVibrate
import org.junit.Assert.*
import org.junit.Test

class VoiceReadinessTest {
    @Test fun incomingCallAlertHonorsAudioMuteAndNotificationSuppression() {
        fun mayAlert(
            activeCall: Boolean = false,
            audioModeNormal: Boolean = true,
            invitationLive: Boolean = true,
            invitationSilenced: Boolean = false,
            notificationsEnabled: Boolean = true,
            channelImportance: Int = NotificationManager.IMPORTANCE_HIGH,
            channelSound: Boolean = true,
            ringerMode: Int = AudioManager.RINGER_MODE_NORMAL,
            ringVolume: Int = 5,
        ) = incomingCallMayAlert(activeCall, audioModeNormal, invitationLive, invitationSilenced,
            notificationsEnabled, channelImportance, channelSound, ringerMode, ringVolume)

        assertTrue(mayAlert())
        assertFalse(mayAlert(activeCall = true))
        assertFalse(mayAlert(audioModeNormal = false))
        assertFalse(mayAlert(invitationLive = false))
        assertFalse(mayAlert(invitationSilenced = true))
        assertFalse(mayAlert(notificationsEnabled = false))
        assertFalse(mayAlert(channelImportance = NotificationManager.IMPORTANCE_NONE))
        assertFalse(mayAlert(channelSound = false))
        assertFalse(mayAlert(ringerMode = AudioManager.RINGER_MODE_SILENT))
        assertFalse(mayAlert(ringerMode = AudioManager.RINGER_MODE_VIBRATE))
        assertFalse(mayAlert(ringVolume = 0))

        assertTrue(incomingCallMayVibrate(true, true, NotificationManager.IMPORTANCE_HIGH, true, AudioManager.RINGER_MODE_VIBRATE, true))
        assertTrue(incomingCallMayVibrate(true, true, NotificationManager.IMPORTANCE_HIGH, true, AudioManager.RINGER_MODE_NORMAL, true))
        assertFalse(incomingCallMayVibrate(false, true, NotificationManager.IMPORTANCE_HIGH, true, AudioManager.RINGER_MODE_VIBRATE, true))
        assertFalse(incomingCallMayVibrate(true, false, NotificationManager.IMPORTANCE_HIGH, true, AudioManager.RINGER_MODE_VIBRATE, true))
        assertFalse(incomingCallMayVibrate(true, true, NotificationManager.IMPORTANCE_NONE, true, AudioManager.RINGER_MODE_VIBRATE, true))
        assertFalse(incomingCallMayVibrate(true, true, NotificationManager.IMPORTANCE_HIGH, false, AudioManager.RINGER_MODE_VIBRATE, true))
        assertFalse(incomingCallMayVibrate(true, true, NotificationManager.IMPORTANCE_HIGH, true, AudioManager.RINGER_MODE_SILENT, true))
        assertFalse(incomingCallMayVibrate(true, true, NotificationManager.IMPORTANCE_HIGH, true, AudioManager.RINGER_MODE_VIBRATE, false))
        assertFalse(incomingCallMayVibrate(false, true, NotificationManager.IMPORTANCE_HIGH, true, AudioManager.RINGER_MODE_NORMAL, true))
    }

    @Test fun healthyConnectionsRestoreRecoveryButRapidFlappingStillStops() {
        var now=0L
        val reconnects=VoiceReconnects { now }
        repeat(10) { reconnects.admitted();now+=30_000;reconnects.failed();assertEquals(1,reconnects.failures) }
        repeat(4) { reconnects.admitted();now+=100;reconnects.failed() }
        assertTrue(reconnects.exhausted)
    }

    @Test fun providerClosesCannotRestartAnOutageAndAdmissionGivesTheNextOneItsOwnMinute() {
        var now = 0L
        val reconnects = VoiceReconnects { now }
        reconnects.admitted()
        reconnects.failed(offline = true)
        now = 35_000L
        reconnects.failed()
        assertEquals(1, reconnects.failures)
        assertEquals(25_000L, reconnects.offlineLeft)
        reconnects.failed(offline = true)
        now = 59_999L
        assertFalse(reconnects.exhausted)
        reconnects.admitted()
        now = 60_000L
        reconnects.failed(offline = true)
        assertEquals(60_000L, reconnects.offlineLeft)
        now = 119_999L
        assertFalse(reconnects.exhausted)
        now++
        assertTrue(reconnects.exhausted)
        assertEquals(1, reconnects.failures)
    }

    @Test fun transportCauseNeverIncludesPrivateExceptionMessages() {
        val secret="token=private-secret"
        assertEquals("ssl_handshake",voiceTransportCause(javax.net.ssl.SSLHandshakeException(secret)))
        assertEquals("ssl_peer",voiceTransportCause(javax.net.ssl.SSLPeerUnverifiedException(secret)))
        assertEquals("ssl_protocol",voiceTransportCause(javax.net.ssl.SSLProtocolException(secret)))
        assertEquals("io",voiceTransportCause(java.io.IOException(secret)))
        assertEquals("other",voiceTransportCause(IllegalArgumentException(secret)))
    }

    @Test fun voiceRefusalsBeatMoneyWordsAndUnknownStartsStayNeutral() {
        for (reason in listOf("No matching speaker voice found for name: credits", "voice " + "not supported", "voice 'credits' not found")) {
            assertTrue(reason, providerVoiceRefused(reason))
            assertNull(reason, providerRefusal(reason))
            assertFalse(reason, providerModelRefused(reason))
            assertEquals("Gemini couldn't start the call. Choose another voice in Settings › Voice & calls.",
                providerRejectionMessage("gemini", reason))
        }
        for (reason in listOf("Model grok-voice-latest not found", "The model `grok-voice-think-fast-1.0` is not supported")) {
            assertFalse(reason, providerVoiceRefused(reason))
            assertTrue(reason, providerModelRefused(reason))
        }
        assertEquals("Gemini couldn't start the call. Choose another model in Settings › Voice & calls.",
            providerRejectionMessage("gemini", "model"))
        assertEquals("Gemini couldn't start the call. Choose another model in Settings › Voice & calls.",
            providerRejectionMessage("gemini", "models/gemini-x is not found"))
        assertEquals("Gemini didn't accept the API key. Check it in Settings › Voice & calls.",
            providerRejectionMessage("gemini", "API key not valid"))
        assertEquals("Gemini's voice limit is used up for now.", providerRejectionMessage("gemini", PROVIDER_LIMIT_REFUSAL))
        assertEquals("Your Gemini credits ran out.", providerRejectionMessage("gemini", PROVIDER_MONEY_REFUSAL))
        assertEquals("Grok couldn't start the call. Try again.", providerRejectionMessage("grok", "region not supported"))
        assertEquals("OpenAI couldn't start the call. Try again.", providerRejectionMessage("openai", "missing token"))
        assertFalse("Gemini couldn't start the call. Try again." in ProviderRejectionLines)
        assertFalse("Grok couldn't start the call. Try again." in ProviderRejectionLines)
        assertFalse("OpenAI couldn't start the call. Try again." in ProviderRejectionLines)
        assertEquals(PROVIDER_LIMIT_REFUSAL, providerRefusal("quota_exceeded while the model is not found"))
        assertEquals(PROVIDER_MONEY_REFUSAL, providerRefusal("billing disabled while the model is not found"))
    }

    @Test fun nativeJobApiVocabularyStartsOnlyActiveSubscriptions() {
        assertTrue(voiceNeedsNativeEvents("working"));assertTrue(voiceNeedsNativeEvents("needs_input"))
        for(status in listOf("watching","running","done","failed","cancelled")) assertFalse(voiceNeedsNativeEvents(status))
    }

    @Test fun endedTransportRejectsLateSetupAndPlannedCloseDiagnostics() {
        assertTrue(voiceProviderCurrent(1,1,false,false))
        assertFalse(voiceProviderCurrent(1,1,false,true))
        assertFalse(voiceProviderCurrent(1,2,false,false))
        assertFalse(voiceProviderCurrent(1,1,true,false))
        // goAway completes ended before closing; its echoed onClosed is no longer current.
        assertFalse(voiceProviderCurrent(1,1,false,true))
    }

}
