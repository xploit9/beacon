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
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first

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
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // A release build has no Bugsink: the stack goes to the log file at the crash and is sent at the next start.
            runCatching { dev.hermes.android.data.AppLog.crash(error) }
            previousCrashHandler?.uncaughtException(thread, error)
        }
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
            // The log starts off: read the saved switch first, then load the files, and only then recover or record anything.
            val savedPreferences = runCatching { preferences.data.first() }.getOrNull()
            val sendLogs = savedPreferences?.let { dev.hermes.android.data.AppPreferences.read(it).sendAppLogs }
            dev.hermes.android.data.AppLog.open(java.io.File(noBackupFilesDir, "app-log.json"),
                java.io.File(noBackupFilesDir, "app-log-crash.txt"))
            dev.hermes.android.data.AppLog.enabled = sendLogs == true
            when (sendLogs) {
                true -> {
                    dev.hermes.android.data.AppLog.recover()
                    dev.hermes.android.data.AppLog.record("app_start", "start " + BuildConfig.VERSION_NAME)
                }
                false -> dev.hermes.android.data.AppLog.clear()
                null -> Unit
            }
            launch { preferences.data.collect { dev.hermes.android.data.currentAssistantName = dev.hermes.android.data.AppPreferences.read(it).assistantName } }
            launch { preferences.data.drop(1).collect { values ->
                val on = dev.hermes.android.data.AppPreferences.read(values).sendAppLogs
                if (on != dev.hermes.android.data.AppLog.enabled) {
                    dev.hermes.android.data.AppLog.enabled = on
                    if (!on) dev.hermes.android.data.AppLog.clear()
                }
            } }
            runCatching { push.reconcileIncomingDeadlines() }
            // Why the last process ended (Android keeps only a few), then Keep connected back on if the owner wants it and Android stopped it.
            runCatching { dev.hermes.android.push.DeliveryLog.recordProcessExit(this@BeaconApplication) }
            runCatching { removeLegacyIncidentJournal(noBackupFilesDir) }
            runCatching { dev.hermes.android.push.KeepConnectedService.startIfEnabled(this@BeaconApplication) }
            runCatching { cache.trim() }
            // Only temporary content created by this client, within its private cache directory.
            val appTasks = runCatching {
                getSystemService(android.app.ActivityManager::class.java)?.appTasks
                    ?.mapTo(mutableSetOf()) { it.taskInfo.taskId }.orEmpty()
            }.getOrDefault(emptySet())
            runCatching {
                sweepTemporaryCache(cacheDir, temporaryCacheCutoff) { it in appTasks }
            }.onFailure { android.util.Log.w("BeaconCache", "Temporary cache cleanup failed", it) }
        }
        if (BuildConfig.FIREBASE_APP_ID.isNotBlank() && BuildConfig.FIREBASE_API_KEY.isNotBlank() && BuildConfig.FIREBASE_PROJECT_ID.isNotBlank() && BuildConfig.FIREBASE_SENDER_ID.isNotBlank()) {
            firebaseConfigured = runCatching { FirebaseApp.initializeApp(this, FirebaseOptions.Builder().setApplicationId(BuildConfig.FIREBASE_APP_ID).setApiKey(BuildConfig.FIREBASE_API_KEY).setProjectId(BuildConfig.FIREBASE_PROJECT_ID).setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID).build()); true }
                .onFailure { android.util.Log.w("BeaconPush", "Push initialization failed", it) }.getOrDefault(false)
        }
        dev.hermes.android.push.PushRegistrationJob.schedule(this)
    }
}

internal const val CAMERA_RESERVATION_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000
internal const val CAMERA_PENDING_SUFFIX = ".pending"

internal fun cameraPendingMarker(reservation: java.io.File) =
    java.io.File(reservation.parentFile, reservation.name + CAMERA_PENDING_SUFFIX)

/**
 * Delete only this client's temporary cache. A camera reservation with bytes and a pending marker stays while its task
 * can still deliver the result; an empty reservation is abandoned even with a marker. A capture from a build before the
 * marker follows the 24-hour rule. A task id reused after a reboot can only keep a file longer, never delete one early.
 */
internal fun sweepTemporaryCache(cacheDir: java.io.File, now: Long, taskExists: (Int) -> Boolean) {
    cacheDir.listFiles()?.filter { it.isFile && it.lastModified() < now && it.name.startsWithAny("preview", "read-aloud", "upload", "pasted", "recorded", "hermes-export-") }?.forEach { it.delete() }
    val camera = java.io.File(cacheDir, "camera")
    val files = camera.listFiles()?.filter { it.isFile }.orEmpty()
    val markers = files.filter { it.name.endsWith(CAMERA_PENDING_SUFFIX) }
        .associateBy { it.name.removeSuffix(CAMERA_PENDING_SUFFIX) }
    val cutoff = now - CAMERA_RESERVATION_MAX_AGE_MILLIS
    for (file in files) {
        if (file.name.endsWith(CAMERA_PENDING_SUFFIX)) continue
        if (file.lastModified() >= cutoff) continue
        val marker = markers[file.name]
        val owner = marker?.let { runCatching { it.readText().trim().toIntOrNull() }.getOrNull() }
        if (file.length() > 0 && owner != null && taskExists(owner)) continue
        file.delete()
        marker?.delete()
    }
    for (marker in markers.values) {
        if (!marker.exists()) continue
        if (!java.io.File(camera, marker.name.removeSuffix(CAMERA_PENDING_SUFFIX)).exists()) marker.delete()
    }
}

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
