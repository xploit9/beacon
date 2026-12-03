package dev.hermes.android

import android.app.Application
import android.app.NotificationManager
import android.os.Build
import androidx.datastore.preferences.preferencesDataStore
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import dev.hermes.android.data.AppCipher
import dev.hermes.android.data.AuthStore
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.voice.CallController
import kotlinx.coroutines.*

val android.content.Context.preferences by preferencesDataStore(name = "hermes-preferences")

class BeaconApplication : Application() {
    private val temporaryCacheCutoff = System.currentTimeMillis()
    val cipher by lazy { AppCipher() }
    val auth by lazy { AuthStore(this, cipher, stalls::retire) }
    val cache by lazy { ProjectionCache(this, cipher) }
    val calls by lazy { CallController(this) }
    val push by lazy { dev.hermes.android.push.PushManager(this) }
    val updates by lazy { dev.hermes.android.updates.UpdateManager(this) }
    internal val stalls by lazy { dev.hermes.android.data.HermesStallLog(
        java.io.File(noBackupFilesDir, "hermes-stalls.json"),
        purgeMarkers = getSharedPreferences("hermes-stall-purges", MODE_PRIVATE),
        removalMarkers = getSharedPreferences("native-pairing", MODE_PRIVATE),
    ) }
    private val translations = lazy { runCatching { assets.open("native-locales.json").bufferedReader().use { org.json.JSONObject(it.readText()) } }.getOrDefault(org.json.JSONObject()) }
    val cachedTranslations get() = if (translations.isInitialized()) translations.value else null
    @androidx.annotation.WorkerThread fun readTranslations() = translations.value
    var firebaseConfigured = false; private set
    override fun onCreate() {
        super.onCreate()
        // Large picked chat files kept until they are sent (CHAT-121 follow-up 4); old ones go in the background.
        dev.hermes.android.data.ChatAttachmentStore.dir = java.io.File(filesDir, "chat-attachments")
        Thread { runCatching { dev.hermes.android.data.ChatAttachmentStore.sweep() } }.start()
        // Test builds log main-thread disk and network IO to logcat while developing; it is never fatal.
        if (BuildConfig.DEBUG) android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().penaltyLog().build())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.let { manager ->
                notificationChannelIdsToDelete(
                    manager.notificationChannels.mapTo(mutableSetOf()) { it.id },
                    CURRENT_NOTIFICATION_CHANNEL_IDS,
                ).forEach { manager.deleteNotificationChannel(it) }
            }
        }
        stalls.replayPurges()
        dev.hermes.android.data.NativePairing.attach(this, stalls::retryRemovedPhonePurges)
        // tailnet-129: a stall's start (with the phone's networks then) and end, whichever screen or call saw it.
        dev.hermes.android.data.HermesReach.recordStall = { permit, out ->
            if (out) stalls.began(permit, dev.hermes.android.data.readReachNetwork(this)) else stalls.ended(permit)
        }
        // A secret question reaches the phone while no screen is listening (app away): tell the person, the question itself stays in the app.
        dev.hermes.android.data.NativeGateway.secureAwaiting = { _, method ->
            dev.hermes.android.push.SecurePromptNotice.post(this, method, dev.hermes.android.data.securePromptWindowMs(method))
        }
        updates.schedule()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            if (dev.hermes.android.ui.nativeLanguageFor(java.util.Locale.getDefault()) != "en") launch { readTranslations() }
            launch { preferences.data.collect { dev.hermes.android.data.currentAssistantName = dev.hermes.android.data.AppPreferences.read(it).assistantName } }
            runCatching { push.reconcileIncomingDeadlines() }
            // Why the last process ended (Android keeps only a few), then Keep connected back on if the owner wants it and Android stopped it.
            runCatching { dev.hermes.android.push.DeliveryLog.recordProcessExit(this@BeaconApplication) }
            runCatching { removeLegacyIncidentJournal(noBackupFilesDir) }
            runCatching { dev.hermes.android.push.KeepConnectedService.startIfEnabled(this@BeaconApplication) }
            runCatching { cache.trim() }
            // Only temporary content created by this client, within its private cache directory.
            runCatching {
                cacheDir.listFiles()?.filter { it.isFile && it.lastModified() < temporaryCacheCutoff && it.name.startsWithAny("preview", "read-aloud", "upload", "pasted", "recorded", "hermes-export-") }?.forEach { it.delete() }
                // A camera result can still be waiting in another task after a process restart.
                val cameraCutoff = temporaryCacheCutoff - CAMERA_RESERVATION_MAX_AGE_MILLIS
                cacheDir.resolve("camera").listFiles()?.filter { it.isFile && it.lastModified() < cameraCutoff }?.forEach { it.delete() }
            }.onFailure { android.util.Log.w("BeaconCache", "Temporary cache cleanup failed", it) }
        }
        if (BuildConfig.FIREBASE_APP_ID.isNotBlank() && BuildConfig.FIREBASE_API_KEY.isNotBlank() && BuildConfig.FIREBASE_PROJECT_ID.isNotBlank() && BuildConfig.FIREBASE_SENDER_ID.isNotBlank()) {
            firebaseConfigured = runCatching { FirebaseApp.initializeApp(this, FirebaseOptions.Builder().setApplicationId(BuildConfig.FIREBASE_APP_ID).setApiKey(BuildConfig.FIREBASE_API_KEY).setProjectId(BuildConfig.FIREBASE_PROJECT_ID).setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID).build()); true }
                .onFailure { android.util.Log.w("BeaconPush", "Push initialization failed", it) }.getOrDefault(false)
        }
        dev.hermes.android.push.PushRegistrationJob.schedule(this)
    }
}

private const val CAMERA_RESERVATION_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000

private fun String.startsWithAny(vararg prefixes: String) = prefixes.any(::startsWith)

/**
 * Earlier apps kept a sealed list of failure codes here (the file and the copies Android's AtomicFile makes). Nothing reads it any more,
 * so the first start deletes it. Best effort: a file that cannot be deleted stays and the start goes on. True when something was removed.
 */
internal fun removeLegacyIncidentJournal(dir: java.io.File): Boolean =
    listOf("", ".bak", ".new").map { suffix -> runCatching { java.io.File(dir, "beacon-incidents-v1$suffix").takeIf { it.isFile }?.delete() == true }.getOrDefault(false) }.any { it }

internal fun notificationChannelIdsToDelete(existingIds: Set<String>, currentIds: Set<String>): Set<String> = existingIds - currentIds

// shortcut: IDs stay with their services; centralize if adding channels makes this set hard to keep in sync.
internal val CURRENT_NOTIFICATION_CHANNEL_IDS = setOf(
    "hermes-messages",
    "hermes-messages-v2",
    "hermes-tasks",
    "hermes-tasks-v2",
    "hermes-approvals",
    "hermes-prompts-v2",
    "hermes-prompts-in-call",
    "xara-incoming-call-v2",
    "xara-calls",
    // The quiet first update category stays until UpdateManager has carried an "off" over to its replacement and removed it.
    "hermes-updates",
    "hermes-updates-v2",
    "beacon_keep_connected",
    "beacon_sign_in",
)
