package dev.hermes.android.voice

import android.app.*
import android.content.*
import android.media.AudioManager
import android.os.IBinder
import android.os.Vibrator
import android.os.VibrationEffect
import androidx.core.app.NotificationCompat
import dev.hermes.android.core.digest
import dev.hermes.android.storageFailures
import dev.hermes.android.BeaconApplication
import dev.hermes.android.push.BEACON_NOTICE_GOLD
import dev.hermes.android.push.noticeBadgeIcon
import dev.hermes.android.data.releaseLogCause
import dev.hermes.android.push.incomingCallCardOptions
import dev.hermes.android.push.incomingCallChannel
import dev.hermes.android.push.notificationStorage
import dev.hermes.android.push.quietly
import dev.hermes.android.push.incomingCallMayAlert
import dev.hermes.android.push.incomingCallMayVibrate
import kotlinx.coroutines.*

/** Keeps the phone-call foreground slot and deadline; Android's call channel owns the ringtone. Never opens the microphone. */
class IncomingRingtoneService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + storageFailures)
    private var vibrating = false
    private val vibrator get() = getSystemService(Vibrator::class.java)
    @Volatile private var source = ""
    @Volatile private var event = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        scope.coroutineContext.cancelChildren()
        vibrator.cancel(); vibrating = false
        source = intent?.getStringExtra("push_source").orEmpty()
        event = intent?.getStringExtra("push_event").orEmpty()
        val app = application as BeaconApplication
        val manager = getSystemService(NotificationManager::class.java)
        val invite = notificationStorage { app.push.ringingInvitation(source, event) } ?: return stopWithoutRinging(manager, startId)
        val audio = getSystemService(AudioManager::class.java)
        if (!callbackMayAlert(app.calls.state.value.active, audio.mode == AudioManager.MODE_NORMAL) || suppressed(source, event)) {
            return stopWithoutRinging(manager, startId)
        }
        val posted = intent?.getParcelableExtra<Notification>("notification") ?: return stopWithoutRinging(manager, startId)
        val duration = invite.ringDurationMillis()
        if (duration <= 0) {
            notificationStorage { app.push.expireInvitation(source, event) }
            return stopWithoutRinging(manager, startId)
        }
        val channel = manager.getNotificationChannel(incomingCallChannel(manager, app))
        val alert = posted.group != "silent" && incomingCallMayAlert(
            activeCall = app.calls.state.value.active,
            audioModeNormal = audio.mode == AudioManager.MODE_NORMAL,
            invitationLive = duration > 0,
            invitationSilenced = suppressed(source, event),
            notificationsEnabled = manager.areNotificationsEnabled(),
            channelImportance = channel?.importance ?: NotificationManager.IMPORTANCE_NONE,
            channelSound = channel?.sound != null,
            ringerMode = audio.ringerMode,
            ringVolume = audio.getStreamVolume(AudioManager.STREAM_RING),
        )
        val options = incomingCallCardOptions(duration, silent = !alert)
        val builder = NotificationCompat.Builder(this, posted)
            .setCategory(options.category)
            .setTimeoutAfter(options.timeoutAfterMillis)
            .setOnlyAlertOnce(options.onlyAlertOnce)
            .quietly(options.silent)
        if (!options.fullScreenIntent) builder.setFullScreenIntent(null, false)
        val notification = builder.build().apply {
            this.flags = if (options.insistent) this.flags or Notification.FLAG_INSISTENT else this.flags and Notification.FLAG_INSISTENT.inv()
        }
        try { startForeground(42, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL) }
        catch (error: RuntimeException) {
            android.util.Log.w("BeaconRinging", "Phone-call foreground launch rejected; retaining the call card: " + releaseLogCause(error))
            try { manager.notify("$source\u0000$event".digest(), 2, notification) }
            catch (_: RuntimeException) { }
            finally { stopSelf(startId) }
            return START_NOT_STICKY
        }
        active?.takeIf { it !== this }?.stopSelf()
        active = this
        manager.cancel("$source\u0000$event".digest(), 2)
        scope.launch {
            try {
                val ringUntil = android.os.SystemClock.elapsedRealtime() + duration
                withTimeoutOrNull(duration) {
                    while (isActive && android.os.SystemClock.elapsedRealtime() < ringUntil &&
                        !suppressed(source, event) && app.push.invitation(source, event) == invite) {
                        val audioNow = getSystemService(AudioManager::class.java)
                        if (!callbackMayAlert(app.calls.state.value.active, audioNow.mode == AudioManager.MODE_NORMAL)) break
                        val currentChannel = manager.getNotificationChannel(incomingCallChannel(manager, app))
                        val mayVibrate = incomingCallMayVibrate(
                            notificationSilent = options.silent,
                            notificationsEnabled = manager.areNotificationsEnabled(),
                            channelImportance = currentChannel?.importance ?: 0,
                            channelVibrates = currentChannel?.shouldVibrate() == true,
                            ringerMode = audioNow.ringerMode,
                            dndAllows = manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL,
                        )
                        if (mayVibrate && !vibrating) {
                            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 500, 1000), 0)); vibrating = true
                        } else if (!mayVibrate && vibrating) { vibrator.cancel(); vibrating = false }
                        delay(250)
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: RuntimeException) { android.util.Log.w("BeaconRinging", "Incoming call alert unavailable: " + releaseLogCause(error)) }
            finally {
                try {
                    try { vibrator.cancel() } catch (error: RuntimeException) { dev.hermes.android.reportLocalFailure(error, announce = false) }
                    vibrating = false
                    notificationStorage { app.push.expireInvitation(invite.source, invite.event) }
                } finally { stopSelf(startId) }
            }
        }
        return START_NOT_STICKY
    }

    /** Every startForegroundService() start must reach startForeground() before the service stops, or Android crashes the app. */
    private fun stopWithoutRinging(manager: NotificationManager, startId: Int): Int {
        try {
            startForeground(42, NotificationCompat.Builder(this, incomingCallChannel(manager, this)).setSmallIcon(noticeBadgeIcon("incoming_call")).setColor(BEACON_NOTICE_GOLD)
                .quietly().build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        } catch (error: RuntimeException) { android.util.Log.w("BeaconRinging", "Phone-call foreground launch rejected while stopping: " + releaseLogCause(error)) }
        // A newer queued start keeps the service; it replaces or removes this silent placeholder.
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel(); vibrator.cancel(); vibrating = false
        if (active === this) active = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        @Volatile private var active: IncomingRingtoneService? = null
        private val silenced = java.util.concurrent.ConcurrentHashMap<String, Long>()

        private fun suppressed(source: String, event: String): Boolean {
            val now = android.os.SystemClock.elapsedRealtime()
            silenced.entries.removeIf { it.value <= now }
            return silenced.containsKey("$source\u0000$event")
        }

        internal fun isSilenced(source: String, event: String): Boolean = suppressed(source, event)

        /** The ring stops at once when the user taps Answer or Decline, so their tap haptic is not outranked by the ring vibration. */
        fun silenceActive() { active?.let { silence(it.source, it.event) } }

        /** The confirming tick of Answer or Decline. The ring vibration outranks it until Android has cancelled it, so it follows a moment later and does not depend on the screen still being there. */
        fun tapHaptic(context: Context, delayMillis: Long = 120) {
            val vibrator = context.applicationContext.getSystemService(Vibrator::class.java) ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 33) vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK),
                        android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_TOUCH))
                    else vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK))
                } catch (_: RuntimeException) { /* No haptic motor, or the vibrator is busy. */ }
            }, delayMillis)
        }

        fun silence(source: String, event: String) {
            silenced["$source\u0000$event"] = android.os.SystemClock.elapsedRealtime() + INCOMING_RING_SECONDS * 1000
            // Push/storage callbacks can run off-main; serialize with Service lifecycle and a new invitation.
            active?.let { service -> service.scope.launch {
                if (service.source == source && service.event == event) {
                    service.vibrator.cancel(); service.vibrating = false; service.stopSelf()
                }
            } }
        }
    }
}
