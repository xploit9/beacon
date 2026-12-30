package dev.hermes.android

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.os.Bundle
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import dev.hermes.android.data.AppCipher
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.data.AuthStore
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.CACHE_LEASE_PATH
import dev.hermes.android.data.CacheLease
import dev.hermes.android.data.CacheLeaseManager
import dev.hermes.android.data.CacheLeaseStore
import dev.hermes.android.data.PrivateChats
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.core.Scope
import dev.hermes.android.data.cacheLeaseOf
import dev.hermes.android.data.cachedScopeFor
import dev.hermes.android.voice.CallController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.io.IOException

// A damaged file can be neither read nor written again: Beacon starts with fresh settings instead of failing at every start.
val android.content.Context.preferences by preferencesDataStore(name = "hermes-preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() })

internal fun <T : Any> Flow<T>.sharePreferences(scope: CoroutineScope): SharedFlow<T?> {
    var loaded = false
    return map<T, T?> { loaded = true; it }.retryWhen { error, attempt ->
        if (!loaded && attempt == 0L) emit(null)
        if (error !is IOException) return@retryWhen false
        handleStorageFailure(error)
        delay(250)
        true
    }.distinctUntilChanged().shareIn(scope, SharingStarted.Lazily, replay = 1)
}

class BeaconApplication : Application(), android.content.ComponentCallbacks2 {
    internal val phoneEraseScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + storageFailures) }
    private val storedPreferences by lazy { preferences.data.sharePreferences(phoneEraseScope) }
    internal val observedPreferences by lazy { storedPreferences.filterNotNull().map(AppPreferences::read) }
    private val temporaryCacheCutoff = System.currentTimeMillis()
    internal val appFilesDir by lazy { filesDir }
    val cipher by lazy { AppCipher() }
    val auth by lazy { AuthStore(this, cipher, stalls::retire, eraseMark) }
    internal val eraseMark by lazy { java.io.File(noBackupFilesDir, "erase-confirmed") }
    /** Android's own full wipe, which also ends the process; a test puts a stand-in here. */
    internal var wipeOwnData: () -> Boolean = { getSystemService(android.app.ActivityManager::class.java)?.clearApplicationUserData() == true }
    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(base)
        dev.hermes.android.data.finishErase(eraseMark, wipeOwnData)
    }
    internal val privateChats: PrivateChats by lazy {
        PrivateChats(this, cipher).apply { purge = { chat -> cache.purgePrivateChat(chat); runCatching { forgetChatFiles(chat) } } }
    }
    val cache: ProjectionCache by lazy {
        ProjectionCache(this, cipher,
            beforeUse = { cacheLeases.ensureUsable(it) },
            allows = { cacheLeases.allows(it) },
            privateChatIds = { privateChats.load(it) },
        )
    }
    internal val cacheLeases: CacheLeaseManager by lazy {
        CacheLeaseManager(
            CacheLeaseStore(this, cipher, auth),
            wipe = { account -> forgetScreens?.invoke(account); cache.wipeExpiredCache(account) },
            renew = { account, _ -> renewCacheLease(account) },
        )
    }
    val calls by lazy { CallController(this) }
    val push by lazy { dev.hermes.android.push.PushManager(this) }
    val updates by lazy { dev.hermes.android.updates.UpdateManager(this) }
    internal val stalls by lazy { dev.hermes.android.data.HermesStallLog(
        java.io.File(noBackupFilesDir, "hermes-stalls.json"),
        purgeMarkers = getSharedPreferences("hermes-stall-purges", MODE_PRIVATE),
        removalMarkers = getSharedPreferences("native-pairing", MODE_PRIVATE),
    ) }
    /**
     * 199: one language's catalog, read from its own asset the first time it is asked for. The build splits the 5.4 MB master
     * into one file per language, so a start parses about 250 KB in the language the phone is set to, not all sixteen.
     */
    private val catalogs = java.util.concurrent.ConcurrentHashMap<String, org.json.JSONObject>()
    @androidx.annotation.WorkerThread fun readTranslations(language: String): org.json.JSONObject =
        catalogs.computeIfAbsent(language) { wanted ->
            if (wanted == "en") org.json.JSONObject()
            else runCatching { assets.open("native-locales/$wanted.json").bufferedReader().use { org.json.JSONObject(it.readText()) } }.getOrDefault(org.json.JSONObject())
        }
    /** What a caller already read, without the disk: null until that language's catalog has been read. */
    fun cachedTranslations(language: String): org.json.JSONObject? = catalogs[language]

    /** The immutable bundled palettes are shared by every window and the Appearance tiles. */
    internal val skinPalettes by lazy { assets.open("native-skins.json").bufferedReader().use { JSONObject(it.readText()) } }

    /**
     * 201: the two caches a screen holds, dropped when Android backgrounds the app. A view model sets them while it exists and
     * clears them in onCleared; null means no screen is open.
     */
    var dropKeptProfileScreens: (() -> Unit)? = null

    /** An expired cache lease drops the open screens' answers in memory too, or they would be written back after the wipe. Set as above. */
    var forgetScreens: ((dev.hermes.android.core.Scope) -> Unit)? = null

    /** 201: under memory pressure, the row cache a long transcript keeps is cut back. */
    var shrinkRowCache: (() -> Unit)? = null

    /** Hidden screens release decoded pictures; deeper background pressure also drops payloads, Markdown and rows. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        runCatching { dev.hermes.android.ui.MediaCache.clearPictures() }
        runCatching { dropKeptProfileScreens?.invoke() }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            runCatching { dev.hermes.android.ui.MediaCache.clear() }
            runCatching { shrinkRowCache?.invoke() }
        }
    }

    /** A language change is a configuration change: every channel the phone already holds is renamed in the new language. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        runCatching { dev.hermes.android.push.renameBeaconChannels(this) }
    }

    var firebaseConfigured = false; private set
    override fun onCreate() {
        super.onCreate()
        // 165: the clock each Hermes taught this phone outlives the process, so a push-woken start reads a ring on Hermes' seconds,
        // and the boot it was read in says whether the elapsed clock can still carry it.
        dev.hermes.android.data.ServerClock.attach(getSharedPreferences("server-clock", MODE_PRIVATE), dev.hermes.android.ui.bootCount(this))
        dev.hermes.android.data.OutboxEvents.changed = { scope -> dev.hermes.android.push.ScheduleOutboxUpdates.changed(this, scope) }
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // A release build has no Bugsink: the stack goes to the log file at the crash and is sent at the next start.
            runCatching { dev.hermes.android.data.AppLog.crash(error) }
            previousCrashHandler?.uncaughtException(thread, error)
        }
        // Large picked chat files kept until they are sent (CHAT-121 follow-up 4); old ones go in the background with the rest of housekeeping.
        dev.hermes.android.data.ChatAttachmentStore.dir = java.io.File(appFilesDir, "chat-attachments")
        dev.hermes.android.data.ChatAttachmentStore.isPrivate = { privateChats.isPrivate(it) }
        // Test builds log main-thread disk and network IO to logcat while developing; it is never fatal.
        if (BuildConfig.DEBUG) android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().penaltyLog().build())
        getSystemService(NotificationManager::class.java)?.let { manager ->
            notificationChannelIdsToDelete(
                manager.notificationChannels.mapTo(mutableSetOf()) { it.id },
                CURRENT_NOTIFICATION_CHANNEL_IDS,
            ).forEach { manager.deleteNotificationChannel(it) }
        }
        // 271: windows ask this while they are created, before any screen has read a setting.
        dev.hermes.android.agentphone.setBlockScreenshots(dev.hermes.android.ui.LockLeaveStore.blockScreenshots(this))
        // Should 7 of the S3 review: one seam covers every window that can show a chat — the app, the share sheet, the dialer, the
        // agent phone's log and the assistant overlay — so a page added later cannot be forgotten.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                // These activities also protect the voice-key page, approvals, and calls that share the screen.
                if (activity is BeaconActivity || activity is dev.hermes.android.ui.ChatVideoActivity) return
                if (activity is dev.hermes.android.agentphone.AgentApprovalActivity) return
                if (activity is dev.hermes.android.agentphone.AgentPhoneActivity) return
                dev.hermes.android.ui.applyBeaconWindowPrivacy(activity)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (dev.hermes.android.agentphone.blockScreenshots) {
                    dev.hermes.android.agentphone.applyBlockScreenshots(activity.window, true)
                }
            }
            private fun lockActivity(activity: Activity) = activity is BeaconActivity ||
                activity is dev.hermes.android.agentphone.AgentApprovalActivity || activity is dev.hermes.android.agentphone.AgentPhoneLogActivity ||
                activity is dev.hermes.android.agentphone.AgentPhoneActivity || activity is dev.hermes.android.ui.ChatVideoActivity ||
                activity is dev.hermes.android.push.ChatBubbleActivity
            override fun onActivityStarted(activity: Activity) {
                if (lockActivity(activity)) {
                    dev.hermes.android.ui.LockLeaveStore.startedActivities++
                    if ((activity is BeaconActivity || activity is dev.hermes.android.ui.ChatVideoActivity ||
                            activity is dev.hermes.android.agentphone.AgentPhoneActivity) && activity.isInPictureInPictureMode)
                        dev.hermes.android.ui.LockLeaveStore.pipActivity = java.lang.ref.WeakReference(activity)
                    dev.hermes.android.ui.LockLeaveStore.configurationChanging = false
                }
            }
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                if (lockActivity(activity)) {
                    dev.hermes.android.ui.LockLeaveStore.startedActivities--
                    if (dev.hermes.android.ui.LockLeaveStore.pipActivity?.get() === activity)
                        dev.hermes.android.ui.LockLeaveStore.pipActivity = null
                    // Should 4: the small call window counts as foreground, so the slot is already cleared above; test the
                    // cleared count, or a rotation beside the call window looks like a leave and asks again.
                    // Should 5: the count has dropped, so a notice posted while Beacon was open is said again in the words the
                    // lock allows (nothing when the lock is not due yet). A turn or a fold is no leave, so the words stay.
                    if (dev.hermes.android.ui.LockLeaveStore.foregroundActivities == 0) {
                        dev.hermes.android.ui.LockLeaveStore.configurationChanging = activity.isChangingConfigurations
                        if (!activity.isChangingConfigurations) {
                            dev.hermes.android.ui.unlockRequests.left()
                            dev.hermes.android.push.LockDueNotices.due(this@BeaconApplication)
                        }
                    }
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // 204: the phone's own week of measurements — a socket, a job, a launch counts against the day it happened in.
        dev.hermes.android.data.PhoneMetrics.attach(this)
        // 473: the tailnet addresses Hermes last answered with, so a cold start with a failing resolver still reaches it. Only a VPN
        // can reach them, so with Tailscale off the lookup fails at once instead of waiting out a connect timeout.
        dev.hermes.android.data.attachHermesDnsMemory(java.io.File(noBackupFilesDir, "hermes-dns.json")) {
            dev.hermes.android.data.activeNetworkIsVpn(this@BeaconApplication)
        }
        dev.hermes.android.data.NativePairing.attach(this) { stalls.retryRemovedPhonePurges() }
        // tailnet-129: a stall's start (with the phone's networks then) and end, whichever screen or call saw it.
        dev.hermes.android.data.HermesReach.recordStall = { permit, out ->
            if (out) stalls.began(permit, dev.hermes.android.data.readReachNetwork(this)) else stalls.ended(permit)
        }
        // A secret question reaches the phone while no screen is listening (app away): tell the person, the question itself stays in the app.
        dev.hermes.android.data.NativeGateway.secureAwaiting = { chat, method, id, deadline ->
            dev.hermes.android.push.SecurePromptNotice.post(this, chat, method, id, deadline)
        }
        dev.hermes.android.data.NativeGateway.secureWithdrawn = { chat, method, id ->
            dev.hermes.android.push.SecurePromptNotice.withdrawn(this, chat, method, id)
        }
        val startup = CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures)
        startup.launch(start = CoroutineStart.UNDISPATCHED) {
            var shownAt: Long? = null
            storageAlerts.collect { error ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (shownAt?.let { now - it < 30_000 } == true) return@collect
                val inFront = withContext(Dispatchers.Main) { dev.hermes.android.ui.LockLeaveStore.foregroundActivities > 0 }
                if (!inFront) return@collect
                val line = if (dev.hermes.android.data.phoneStorageFull(error)) dev.hermes.android.data.PHONE_STORAGE_FULL_ERROR
                    else "Couldn't save a local copy. Refresh before leaving."
                val words = dev.hermes.android.push.serviceText(this@BeaconApplication, line)
                withContext(Dispatchers.Main) {
                    if (dev.hermes.android.ui.LockLeaveStore.foregroundActivities > 0) {
                        shownAt = now
                        android.widget.Toast.makeText(this@BeaconApplication, words, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        startup.launch {
            val savedPreferences = storedPreferences.first()
            withContext(Dispatchers.Main) {
                dev.hermes.android.push.initializePromptText(savedPreferences?.get(dev.hermes.android.push.promptMessageTextKey) != "off")
            }
            dev.hermes.android.data.SlowSendTrace.attach(this@BeaconApplication)
            // 199: only the phone's language used to be warmed, so a Beacon set to Arabic on an English phone painted English first.
            val warm = dev.hermes.android.ui.nativeLanguageFor(dev.hermes.android.assist.overlayLocale(this@BeaconApplication))
            if (warm != "en") launch { readTranslations(warm) }
            stalls.replayPurges()
            updates.schedule()
            // The log starts off: read the saved switch first, then load the files, and only then recover or record anything.
            val warmOrigin = dev.hermes.android.data.savedWarmOrigin(savedPreferences)
            launch {
                runCatching {
                    val active = warmOrigin.takeIf(String::isNotBlank)?.let { origin ->
                        runCatching { auth.read(origin) }.getOrNull()?.cachedScopeFor(origin, replacingAccount = false)
                    }
                    cacheLeases.reconcileStartup(active)
                }
            }
            if (warmOrigin.isNotBlank() && savedPreferences?.get(booleanPreferencesKey("setup_complete")) == true)
                dev.hermes.android.data.ChatWarmJob.schedule(this@BeaconApplication, warmOrigin)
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
            startup.launch { observedPreferences.collect { values ->
                dev.hermes.android.data.currentAssistantName = values.assistantName
                if (values.sendAppLogs != dev.hermes.android.data.AppLog.enabled) {
                    dev.hermes.android.data.AppLog.enabled = values.sendAppLogs
                    if (!values.sendAppLogs) dev.hermes.android.data.AppLog.clear()
                }
            } }
            runCatching { push.reconcileIncomingDeadlines() }
            // Why the last process ended (Android keeps only a few), then Keep connected back on if the owner wants it and Android stopped it.
            runCatching { dev.hermes.android.push.DeliveryLog.recordProcessExit(this@BeaconApplication) }
            // A fresh process loads the exit record first, then offers Fix if the last stop qualifies.
            runCatching { dev.hermes.android.push.KillDetector.showIfNeeded(this@BeaconApplication) }
            runCatching { dev.hermes.android.push.KeepConnectedService.startIfEnabled(this@BeaconApplication) }
            // The phone's channels carry this language's words, whatever language they were created in (or last renamed to).
            runCatching { dev.hermes.android.push.renameBeaconChannels(this@BeaconApplication) }
            // What a private chat had not sent does not wait for the daily sweep: its files, and a recording or paste the last process was still working on.
            runCatching { dev.hermes.android.data.ChatAttachmentStore.forgetPrivate(temporaryCacheCutoff) }
            // The files Hermes made there go too; one just handed to another app a little later.
            runCatching { dev.hermes.android.ui.ChatVideoCache.forgetPrivate(this@BeaconApplication) }
            runCatching { dev.hermes.android.data.forgetPrivateFiles(filesDir, cacheDir, temporaryCacheCutoff - dev.hermes.android.data.HANDED_FILE_KEEP_MILLIS) }
            launch {
                kotlinx.coroutines.delay(dev.hermes.android.data.HANDED_FILE_KEEP_MILLIS)
                runCatching { dev.hermes.android.data.forgetPrivateFiles(filesDir, cacheDir, temporaryCacheCutoff) }
            }
            runCatching { forgetUnfinishedInput(cacheDir, temporaryCacheCutoff) }
            // 55: the icon's menu is right before any chat list is read again, and empty once this phone is signed out. It opens the saved sign-in, which the
            // first screen needs too, so it comes last.
            runCatching { dev.hermes.android.shortcuts.publishSaved(this@BeaconApplication) }
            // 199: every sweep below walks the whole cache, and Android restarts this process each time it stops Keep connected. A day
            // is often enough for all of them, so a start that is not due pays none of it.
            val housekeeping = getSharedPreferences(HOUSEKEEPING_PREFS, MODE_PRIVATE)
            if (housekeepingDue(housekeeping.getLong(HOUSEKEEPING_LAST_RUN, 0), System.currentTimeMillis())) {
                runCatching { removeLegacyIncidentJournal(noBackupFilesDir) }
                runCatching { dev.hermes.android.data.ChatAttachmentStore.sweep() }
                runCatching { cache.trim() }
                // Only temporary content created by this client, within its private cache directory.
                val appTasks = runCatching {
                    getSystemService(android.app.ActivityManager::class.java)?.appTasks
                        ?.mapNotNullTo(mutableSetOf()) { it.taskInfo?.taskId }.orEmpty()
                }.getOrDefault(emptySet())
                runCatching { sweepTemporaryCache(cacheDir, temporaryCacheCutoff) { it in appTasks } }
                    .onFailure { android.util.Log.w("BeaconCache", "Temporary cache cleanup failed: " + dev.hermes.android.data.releaseLogCause(it)) }
                housekeeping.edit().putLong(HOUSEKEEPING_LAST_RUN, System.currentTimeMillis()).commit()
            }
        }
        if (BuildConfig.FIREBASE_APP_ID.isNotBlank() && BuildConfig.FIREBASE_API_KEY.isNotBlank() && BuildConfig.FIREBASE_PROJECT_ID.isNotBlank() && BuildConfig.FIREBASE_SENDER_ID.isNotBlank()) {
            firebaseConfigured = runCatching { FirebaseApp.initializeApp(this, FirebaseOptions.Builder().setApplicationId(BuildConfig.FIREBASE_APP_ID).setApiKey(BuildConfig.FIREBASE_API_KEY).setProjectId(BuildConfig.FIREBASE_PROJECT_ID).setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID).build()); true }
                .onFailure { android.util.Log.w("BeaconPush", "Push initialization failed: " + dev.hermes.android.data.releaseLogCause(it)) }.getOrDefault(false)
        }
        dev.hermes.android.push.PushRegistrationJob.schedule(this)
    }

    /** The files Hermes made in [chat] leave this phone: a private chat ended, or a chat turned out to be one. */
    internal suspend fun forgetChatFiles(chat: Scope) {
        withContext(Dispatchers.IO) { purgeCameraReservations(cacheDir, chat) }
        dev.hermes.android.data.ReceivedFiles.store(this).forgetChat(chat)
        dev.hermes.android.ui.clearAttachmentExports(cacheDir, dev.hermes.android.ui.videoChatPrefix(chat))
        if (dev.hermes.android.ui.ChatVideoCache.holds(this, chat)) dev.hermes.android.ui.ChatVideoCache.clear(this, chat, chatOnly = true)
    }

    private suspend fun renewCacheLease(account: Scope): CacheLease? {
        val saved = runCatching { auth.read(account.origin) }.getOrNull() ?: return null
        val active = saved.cachedScopeFor(account.origin, replacingAccount = false)?.takeIf { it.sameAccount(account) } ?: return null
        val client = BeaconClient(if (active.profile == saved.profile) saved else saved.copy(profile = active.profile), auth, persistContext = false)
        return try {
            val answer = withTimeoutOrNull(5_000L) { client.nativeRequest(CACHE_LEASE_PATH, "POST", JSONObject()) } ?: return null
            cacheLeaseOf(answer)
        } finally { client.closeNative() }
    }
}

internal const val CAMERA_RESERVATION_MAX_AGE_MILLIS = 24L * 60 * 60 * 1000
internal const val CAMERA_PENDING_SUFFIX = ".pending"

/** 199: where the day of the last housekeeping run is kept, and how far apart two runs may be. */
internal const val HOUSEKEEPING_PREFS = "hermes-housekeeping"
internal const val HOUSEKEEPING_LAST_RUN = "last_run"
internal const val HOUSEKEEPING_GAP_MILLIS = 24L * 60 * 60 * 1000

/**
 * True when the cache sweeps are due: never run here, a day since the last run, or a clock that moved backwards (which keeps
 * them from being skipped for longer than a day). [lastRun] of 0 is a phone that has not swept since this was added.
 */
internal fun housekeepingDue(lastRun: Long, now: Long): Boolean = lastRun <= 0 || now < lastRun || now - lastRun >= HOUSEKEEPING_GAP_MILLIS

internal fun cameraPendingMarker(reservation: java.io.File) =
    java.io.File(reservation.parentFile, reservation.name + CAMERA_PENDING_SUFFIX)

internal data class CameraReservation(val file: java.io.File, val request: String, val id: String, val account: String)

internal fun readCameraReservation(file: java.io.File): CameraReservation? = runCatching {
    val lines = cameraPendingMarker(file).readLines()
    CameraReservation(file, lines[1], java.util.UUID.fromString(lines[2]).toString(), lines.getOrElse(3) { "" })
}.getOrNull()

internal fun cameraReservations(cache: java.io.File): List<CameraReservation> =
    java.io.File(cache, "camera").listFiles { file -> file.isFile && file.extension == "jpg" }.orEmpty().mapNotNull(::readCameraReservation)

internal fun deleteCameraReservation(file: java.io.File) {
    cameraPendingMarker(file).delete()
    file.delete()
}

internal fun purgeCameraReservations(cache: java.io.File, scope: Scope) {
    val account = scope.copy(profile = "", session = "").key
    cameraReservations(cache).filter { if (scope.session.isBlank()) it.account == account else it.request.endsWith(":${scope.key}") }
        .forEach { deleteCameraReservation(it.file) }
}

/**
 * Delete only this client's temporary cache. A camera reservation with bytes and a pending marker stays while its task
 * can still deliver the result; an empty reservation is abandoned even with a marker. A capture from a build before the
 * marker follows the 24-hour rule. A task id reused after a reboot can only keep a file longer, never delete one early.
 */
internal fun sweepTemporaryCache(cacheDir: java.io.File, now: Long, taskExists: (Int) -> Boolean) {
    cacheDir.listFiles()?.filter { it.isFile && it.lastModified() < now && it.name.startsWithAny("preview", "read-aloud", "upload", "pasted", "recorded", "voice-note", "hermes-export-", "share") }?.forEach { it.delete() }
    val camera = java.io.File(cacheDir, "camera")
    val files = camera.listFiles()?.filter { it.isFile }.orEmpty()
    val markers = files.filter { it.name.endsWith(CAMERA_PENDING_SUFFIX) }
        .associateBy { it.name.removeSuffix(CAMERA_PENDING_SUFFIX) }
    val cutoff = now - CAMERA_RESERVATION_MAX_AGE_MILLIS
    for (file in files) {
        if (file.name.endsWith(CAMERA_PENDING_SUFFIX)) continue
        if (file.lastModified() >= cutoff) continue
        val marker = markers[file.name]
        val owner = marker?.let { runCatching { it.bufferedReader().use { reader -> reader.readLine()?.trim()?.toIntOrNull() } }.getOrNull() }
        if (file.length() > 0 && owner != null && taskExists(owner)) continue
        file.delete()
        marker?.delete()
    }
    for (marker in markers.values) {
        if (!marker.exists()) continue
        if (!java.io.File(camera, marker.name.removeSuffix(CAMERA_PENDING_SUFFIX)).exists()) marker.delete()
    }
}

/** Every start: what an earlier run of the app was still recording, pasting, reading or previewing. */
internal fun forgetUnfinishedInput(cacheDir: java.io.File, startedAt: Long) {
    cacheDir.listFiles()?.filter { it.isFile && it.lastModified() < startedAt && it.name.startsWithAny("upload", "pasted", "recorded", "voice-note", "preview", "share") }?.forEach { it.delete() }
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
    "hermes-working",
    "xara-incoming-call-v2",
    "xara-calls",
    // The quiet first update category stays until UpdateManager has carried an "off" over to its replacement and removed it.
    "hermes-updates",
    "hermes-updates-v2",
    "beacon_keep_connected",
    "beacon_sign_in",
)
