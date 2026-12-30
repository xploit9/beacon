package dev.hermes.android.updates

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BuildConfig
import dev.hermes.android.core.Release
import dev.hermes.android.core.sha256
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import dev.hermes.android.push.noticeBadgeIcon
import dev.hermes.android.push.BEACON_NOTICE_GOLD
import dev.hermes.android.push.quietly
import dev.hermes.android.push.serviceText

internal enum class UpdatePhase { Idle, Checking, Available, Downloading, Verifying, NeedsPermission, Installing, Failed }

/** Each failure is one short sentence; [retriesCheck] says whether "Try again" asks GitHub again or repeats the update. */
internal enum class UpdateFailure(val text: String, val retriesCheck: Boolean = false) {
    Check("Couldn't check for updates. Check your connection.", true),
    CheckBusy("GitHub is busy. Try again later.", true),
    CheckVerification("The download didn't check out. Nothing was installed.", true),
    Download("Couldn't download the update. Check your connection."),
    Verification("The download didn't check out. Nothing was installed."),
    /** 279: the release GitHub served carries no signature from Beacon's release key. */
    NotSigned("This release isn't signed by Beacon's key.", true),
    Install("Android couldn't install the update. Try again."),
    Call("End your call before updating Beacon."),
    Plugin("Beacon on Hermes didn't update, so the app didn't either."),
    // 172: with no Hermes there is no plugin step, and installing alone leaves a new app talking to an old plugin.
    NoHermes("Connect to Hermes to update both."),
    // 226: a full disk and GitHub's own rate limit are not the connection, so each says what it is and what fixes it.
    NoSpace("Not enough space for the update."),
    BusyUntil("GitHub is busy. Try after {0}."),
    // 263: Android's own Advanced Protection refuses installs from outside the store, which is every GitHub update.
    AdvancedProtection("Advanced Protection blocks app updates from GitHub."),
}

/**
 * 263: whether this phone's Advanced Protection would refuse Beacon's own update. Android 16 and later only; the check reads the
 * mode and changes nothing.
 * https://developer.android.com/reference/android/security/advancedprotection/AdvancedProtectionManager
 */
internal fun advancedProtectionEnabled(context: android.content.Context): Boolean =
    android.os.Build.VERSION.SDK_INT >= 36 && runCatching {
        context.getSystemService(android.security.advancedprotection.AdvancedProtectionManager::class.java)?.isAdvancedProtectionEnabled()
    }.getOrNull() == true

/**
 * 226: the sentence a failure shows, with the time GitHub named filled in. It runs after the text is translated, so every language
 * keeps its own wording and only the clock time is data. A time the phone could not name drops the whole tail rather than leaving a
 * placeholder on the screen.
 */
internal fun failureWithTime(text: String, time: String): String =
    if (time.isBlank()) text.replace(" {0}", "").replace("{0}", "") else text.replace("{0}", time)

/** Every failure text the update screen shows through uiText. */
internal val UpdateFailureStrings = UpdateFailure.entries.map { it.text }

/**
 * 226: room for one update. A phone that keeps a few megabytes free is not sending its last bytes to a download, so the check asks
 * for the file's own size plus a twentieth of it. An unavailable figure (a filesystem that cannot answer) never blocks an update.
 */
internal fun updateSpaceAvailable(available: Long, size: Long): Boolean = available < 0 || available >= size + size / 20

/** 279: the decision a tap saves before it opens Android's install page: the app alone, or the key of the Hermes account it was for. */
internal const val APP_ONLY = "app"

/** 279: what the return from Android's install page does. */
internal enum class AfterPermission { AppOnly, Both, Wait, Nothing }

/**
 * 279: that return as one rule: the decision the tap saved ([saved]), whether Android allows installs now ([canInstall]) and the
 * account that is here now ([account], null while Hermes has not answered). [Wait] starts nothing and leaves the page offering
 * Update: the Hermes the update was for is not back yet, or another account is connected.
 */
internal fun afterPermission(saved: String?, canInstall: Boolean, account: String?): AfterPermission = when {
    saved == null || !canInstall -> AfterPermission.Nothing
    saved == APP_ONLY -> AfterPermission.AppOnly
    saved == account -> AfterPermission.Both
    else -> AfterPermission.Wait
}

/** 226: whether a partial file is still here, which is what a download the system killed leaves behind. */
internal fun killedDownloadLeftParts(updatesDir: File): Boolean =
    updatesDir.listFiles().orEmpty().any { it.isFile && it.name.endsWith(PART_SUFFIX) }

/**
 * 226: a killed download leaves its partial file and the version it had already announced, so that version was never offered again.
 * The mark goes, and the next check posts the notice; a completed update deletes the part file, so only a killed one is found here.
 */
internal fun clearKilledDownloadMark(prefs: android.content.SharedPreferences, updatesDir: File): Boolean {
    if (!killedDownloadLeftParts(updatesDir)) return false
    return prefs.edit().remove("notified_version").commit()
}

/** The suffix a part-downloaded APK keeps, so a killed process finds it again. */
internal const val PART_SUFFIX = ".part"

/** Shown once, on the first launch after the update this phone asked for. */
internal data class UpdatedNotice(val name: String, val notes: String)

/**
 * What the update screen shows. [release] is the newer app release (null when the app is current); [latest] is the newest
 * verified release either way, because its plugin version is the plugin's target.
 */
internal data class AppUpdateUi(
    val phase: UpdatePhase = UpdatePhase.Idle,
    val release: Release? = null,
    val latest: Release? = null,
    val checkedAt: Long = 0,
    val downloaded: Long = 0,
    val failure: UpdateFailure? = null,
    /** 226: when GitHub said it answers again, in the phone's own clock, so a rate limit says when to come back. */
    val failureTime: String = "",
    val plugin: PluginRow = PluginRow(),
    val updated: UpdatedNotice? = null,
    /** 257: the tap's own approval is waiting, so the install lands when Beacon leaves the front rather than now. */
    val installsOnLeave: Boolean = false,
    val supported: Boolean = true,
    /** The Beacon plugin's checklist while it updates, and as it ended; empty when no plugin update has run on this screen. */
    val pluginSteps: List<StepRow> = emptyList(),
    /** The app's own checklist: downloading, verifying and installing. */
    val appSteps: List<StepRow> = emptyList(),
    /** Stable releases between this installed app and [release], newest first; notes only. */
    val skippedNotes: List<SkippedReleaseNotes> = emptyList(),
)

/**
 * Beacon updates itself from the public GitHub latest release, with no Hermes and no sign-in. A newer release posts one
 * notification; nothing downloads or installs until the user taps Update. When this phone is signed in to a Hermes that runs
 * the Beacon plugin, the same tap updates the plugin first through Hermes' own updater, and the app installs only once the plugin runs the
 * release's version: the two are always one version.
 */
class UpdateManager internal constructor(
    private val app: BeaconApplication,
    private val releases: GitHubReleases,
    private val selfUpdates: Boolean,
    /** 279: tests hand in these two Android answers; the app reads the phone's own. */
    private val advancedProtection: () -> Boolean = { advancedProtectionEnabled(app) },
    private val installAllowed: () -> Boolean = { app.packageManager.canRequestPackageInstalls() },
    private val onScreen: () -> Boolean = { beaconVisible(ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance) },
) {
    // Debug, preview and candidate builds never check, notify or install.
    constructor(app: BeaconApplication) : this(app, GitHubReleases(userAgent = "Beacon-Android/${BuildConfig.VERSION_NAME}"),
        app.packageName == "dev.hermes.android" || app.packageName == "dev.hermes.android.stable")

    private val prefs = app.getSharedPreferences("android-updates", Context.MODE_PRIVATE)
    private val lock = Any()
    private val updater = ApkUpdater(app)
    private val main = Handler(Looper.getMainLooper())
    private val approvedGate = ApprovedInstallGate(::commitApprovedOnLeave)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures)
    private val notifications get() = app.getSystemService(NotificationManager::class.java)
    private val _state = MutableStateFlow(AppUpdateUi(supported = selfUpdates))
    internal val state: StateFlow<AppUpdateUi> = _state.asStateFlow()
    private val _pluginVersion = MutableStateFlow<PluginVersionObservation?>(null)
    internal val pluginVersion: StateFlow<PluginVersionObservation?> = _pluginVersion.asStateFlow()
    // Only the latest account asked for can publish; an answer for an account switched away from is never shown to the next one.
    private val pluginVersionWatch = AtomicReference<dev.hermes.android.core.Scope?>(null)

    /** Reads this account's plugin version for the feature gates; the profile is deliberately not part of the account key. */
    internal suspend fun observePluginVersion(client: BeaconClient) {
        val account = pluginVersionAccount(client.scope)
        pluginVersionWatch.set(account)
        val detached = client.detached()
        val outcome = try {
            Result.success(HermesPluginUpdater(detached).version())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        } finally {
            detached.closeNative()
        }
        if (pluginVersionWatch.get() != account) return
        _pluginVersion.value = pluginVersionObservation(account, outcome, _pluginVersion.value)
    }

    // Every change in these lists is something that really happened to the update: a reply, a finished download, a version read.
    private val pluginSteps = StepTracker { rows -> _state.update { it.copy(pluginSteps = rows) } }
    private val appSteps = StepTracker { rows -> _state.update { it.copy(appSteps = rows) } }
    private var job: Job? = null
    // Held by every GitHub check, including the one an Update tap starts, so only one runs at a time.
    private val checking = Mutex()
    @Volatile private var probe: PluginProbe = PluginProbe.None
    @Volatile private var pluginResult: PluginRow? = null
    private var pluginRefreshJob: Job? = null
    // The restart this phone last asked Hermes for, as the plugin row reads it (a finished restart explains a still-old dashboard).
    @Volatile private var restartMemoSeen = RestartMemo()
    // 304: the stable release Go back restores, remembered for the plugin version it was read against; null: GitHub lists none older.
    @Volatile private var goBackRef: Pair<String, PublishedCommit?>? = null
    // Android ended the process that installed the update, so the first one of the new version says it (414).
    private var tellsUpdated = false

    // 226: a download the system killed is announced again on the next check, not silently never offered. A part that is an hour old
    // is dropped first, so a download that failed on the network does not re-post its notice at every start.
    init { migrate(); prunePartialUpdates(File(app.filesDir, "updates")); clearKilledDownloadMark(prefs, File(app.filesDir, "updates")); restore() }
    init {
        main.post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) approvedGate.onStop()
            })
        }
    }

    /** Settles Idle/Available from what is known, so a caller only states what changed. */
    private fun publish(change: AppUpdateUi.() -> AppUpdateUi) {
        _state.update { current ->
            val next = current.change()
            val built = pluginRowFor(probe, next.latest?.pluginVersion.orEmpty(), restartMemoSeen)
            // 304: Go back comes from the remembered resolution for exactly the plugin version Hermes runs now.
            val row = pluginRowWithGoBack(pluginResult, built, goBackRef)
            val shown = next.copy(plugin = row)
            val settled = if (shown.phase == UpdatePhase.Idle || shown.phase == UpdatePhase.Available) shown.copy(phase = if (shown.release != null || row.attention) UpdatePhase.Available else UpdatePhase.Idle) else shown
            // The tap's approval explains the Installing state only while it is happening.
            if (settled.phase != UpdatePhase.Installing && settled.installsOnLeave) settled.copy(installsOnLeave = false) else settled
        }
    }

    private fun fail(failure: UpdateFailure, retryAt: Long? = null) {
        // A failed update may have nothing on screen to show it (signed out); the next check posts the notice again.
        if (!failure.retriesCheck) synchronized(lock) { prefs.edit().remove("notified_version").commit() }
        // The step that was running is the one that failed; a failure before any step (a check, a call) marks none.
        val failed = appSteps.rows.active?.step ?: when (failure) {
            UpdateFailure.Download, UpdateFailure.NoSpace -> UpdateStep.AppDownload
            UpdateFailure.Verification -> UpdateStep.AppVerify
            UpdateFailure.Install -> UpdateStep.AppInstall
            else -> null
        }
        if (failed != null && appSteps.rows.isNotEmpty()) appSteps.fail(failed, failure.text)
        publish { copy(phase = UpdatePhase.Failed, failure = failure, failureTime = retryAt?.let(::clockTime).orEmpty()) }
    }

    /** Updates from Hermes-staged builds (1.1.x) kept bytes and ids this flow never trusts; discard them, the update downloads again from GitHub. */
    private fun migrate() {
        if (prefs.getInt(FORMAT, 0) >= FORMAT_VERSION) return
        prefs.getInt("pending_session_id", -1).takeIf { it >= 0 }?.let { runCatching { app.packageManager.packageInstaller.abandonSession(it) } }
        File(app.filesDir, "updates").listFiles()?.forEach { it.delete() }
        notifications.cancel(NOTIFICATION_ID)
        prefs.edit().clear().putInt(FORMAT, FORMAT_VERSION).commit()
    }

    /** Local facts only: the last verified release, a retained download, and whether this process was started by an update. */
    private fun restore() {
        val installed = runCatching { updater.installedVersion() }.getOrDefault(0L)
        synchronized(lock) {
            val pending = prefs.getLong("pending_version", 0)
            if (pending in 1..installed) {
                prefs.edit().putString("updated_name", prefs.getString("pending_version_name", "")).putString("updated_notes", prefs.getString("pending_notes", "")).commit()
                clearPending()
                tellsUpdated = true
            }
        }
        val latest = Release.decode(prefs.getString("release", null))?.takeIf { it.packageName == app.packageName && !olderThanSeen(prefs.getLong("seen_code", 0), it) }
        val sessionId = prefs.getInt("pending_session_id", -1)
        val session = sessionId.takeIf { it >= 0 }?.let { runCatching { app.packageManager.packageInstaller.getSessionInfo(it) }.getOrNull() }
        val now = System.currentTimeMillis()
        if (session?.isCommitted == true && prefs.getBoolean("pending_deferred", false)) {
            synchronized(lock) { prefs.edit().putBoolean("pending_deferred", false).commit() }
        }
        val progress = session?.progress ?: -1f
        val previous = prefs.getFloat("pending_progress", -1f)
        val observed = prefs.getLong("pending_progress_at", 0)
        val waiting = keepPendingInstall(session != null && session.appPackageName == app.packageName,
            prefs.getLong("pending_version", 0), latest?.version ?: 0,
            prefs.getLong("pending_session_at", 0), now,
            prefs.getBoolean("pending_deferred", false), progress, previous, observed)
        if (waiting && (progress != previous || observed <= 0 || observed > now)) synchronized(lock) {
            prefs.edit().putFloat("pending_progress", progress).putLong("pending_progress_at", now).commit()
        }
        if (sessionId >= 0 && !waiting) {
            runCatching { app.packageManager.packageInstaller.abandonSession(sessionId) }
            synchronized(lock) { prefs.edit().remove("pending_session_id").remove("pending_session_at").remove("pending_deferred")
                .remove("pending_progress").remove("pending_progress_at").remove(PREAPPROVED_SESSION).commit() }
        }
        approvedGate.restore(waiting && prefs.getBoolean("pending_deferred", false) && session?.isCommitted == false)
        val updated = prefs.getString("updated_name", null)?.takeIf(String::isNotBlank)?.let { UpdatedNotice(it, prefs.getString("updated_notes", "").orEmpty()) }
        publish { copy(latest = latest, release = latest?.takeIf { it.version > installed }, checkedAt = prefs.getLong("last_check", 0), updated = updated,
            phase = if (waiting) UpdatePhase.Installing else UpdatePhase.Idle, installsOnLeave = waiting && prefs.getBoolean("pending_deferred", false)) }
    }

    private fun callActive() = app.calls.state.value.active || app.calls.state.value.state == "ending" ||
        app.calls.service != null || app.calls.spec != null || app.push.incoming.value != null
    private fun ensureChannel() {
        if (notifications.getNotificationChannel(CHANNEL) != null) return
        // The first update category was quiet, so a ready update could sit unseen; Android keeps a category's importance, so the
        // one that pops up is new. An owner who had turned update notices off keeps them off.
        val previous = notifications.getNotificationChannel(LEGACY_CHANNEL)?.importance
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, dev.hermes.android.push.serviceText(app, "Beacon app updates"), updateChannelImportance(previous)))
        notifications.deleteNotificationChannel(LEGACY_CHANNEL)
    }

    /** Called at launch and after a restart; Android defers the periodic job in Doze and while offline. */
    fun schedule(checkNow: Boolean = true) {
        // Every build lists the category in its notification settings; only stable builds post to it.
        ensureChannel()
        if (!selfUpdates) return
        // Opened before the notice went out: the sheet in Beacon says it.
        if (synchronized(lock) { tellsUpdated.also { tellsUpdated = false } } && !onScreen()) _state.value.updated?.let(::postUpdatedNotice)
        val scheduler = app.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(JOB_ID) == null) scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(app, UpdateCheckJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).setPeriodic(UPDATE_CHECK_INTERVAL_MS).build())
        if (checkNow) scope.launch { runCheck(force = false, visible = false) }
    }

    /** The periodic job. */
    suspend fun backgroundCheck() { if (selfUpdates) runCheck(force = false, visible = false, window = checkWindow(offered = false, onUpdateScreen = false)) }
    /**
     * Beacon came to the foreground; checks only when the last check is older than 6 hours.
     * An offer already on screen stays put while it refreshes behind it, and on the update screen ([onUpdateScreen]) that refresh is due after 30 minutes.
     */
    internal fun checkIfDue(onUpdateScreen: Boolean = false) {
        if (!selfUpdates) return
        val offered = _state.value.phase == UpdatePhase.Available
        scope.launch { runCheck(force = false, visible = !offered, window = checkWindow(offered, onUpdateScreen)) }
    }
    /**
     * Hermes saw a new Beacon release on GitHub and said so over Keep connected (owner, 3 Nov: a published release always reaches the
     * phone). The [document] it relays is checked like GitHub's own answer, so the notice comes at once even when this phone's own GitHub
     * check is late or refused; without a usable document the phone asks GitHub itself, at once.
     */
    suspend fun releaseAnnounced(document: org.json.JSONObject?) {
        if (!selfUpdates) return
        val relayed = try { document?.let { releases.relayed(it) }?.let(::vet) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { null }
        val release = relayed?.takeIf { it.version > updater.installedVersion() } ?: return runCheck(force = true, visible = false)
        val now = System.currentTimeMillis()
        val skipped = releaseHistoryOrEmpty { releases.skippedNotes(BuildConfig.VERSION_NAME, release.name) }
        checking.withLock {
            synchronized(lock) { prefs.edit().putString("release", release.encode()).putLong("last_check", now).commit() }
            publish { copy(latest = release, release = release, checkedAt = now, skippedNotes = skipped) }
        }
        notifyRelease(release)
    }

    /** "Check for updates": always asks GitHub. */
    internal fun checkNow() { if (selfUpdates) scope.launch { runCheck(force = true, visible = true) } }

    private fun installerPending(): Boolean = _state.value.phase in setOf(UpdatePhase.Installing, UpdatePhase.NeedsPermission) || prefs.getInt("pending_session_id", -1) >= 0

    private suspend fun runCheck(force: Boolean, visible: Boolean, window: Long = UPDATE_CHECK_INTERVAL_MS) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (job?.isActive == true || !checking.tryLock()) return
        }
        try {
            if (!updateCheckDue(prefs.getLong("last_check", 0), now, force, prefs.getLong("last_attempt", 0), window)) {
                synchronized(lock) {
                    if (job?.isActive != true && !installerPending()) {
                        Release.decode(prefs.getString("release", null))?.let(::vet)?.takeIf { it.version > updater.installedVersion() }?.let(::notifyRelease)
                    }
                }
                return
            }
            // An install waiting on Android keeps its own state on screen.
            if (visible) publish { if (phase == UpdatePhase.Idle || phase == UpdatePhase.Available || phase == UpdatePhase.Failed) copy(phase = UpdatePhase.Checking, failure = null) else this }
            fetchLatest(now, visible)?.let(::notifyRelease)
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { if (visible) fail(checkFailure(error)) }
        finally { checking.unlock() }
    }

    /** Asks GitHub for its latest release (the stored ETag makes "nothing new" a free 304), vets and publishes it; returns it when it is newer than this build. */
    private suspend fun fetchLatest(now: Long, visible: Boolean): Release? {
        synchronized(lock) { prefs.edit().putLong("last_attempt", now).commit() }
        val installed = updater.installedVersion()
        // A 304 is only useful while the release it vouches for is still stored.
        // A release kept by an earlier build has no commit for the plugin to pin: it is read again, not vouched for by a 304.
        val stored = Release.decode(prefs.getString("release", null))
        val found = releases.latest(prefs.getString("etag", null)?.takeIf { stored != null && stored.commit.isNotEmpty() })
        val latest = when (found) {
            is LatestRelease.NotModified -> stored
            is LatestRelease.Found -> found.release
        }
        val vetted = latest?.let { vet(it) }
        val release = vetted?.takeIf { it.version > installed }
        val skipped = release?.let { releaseHistoryOrEmpty { releases.skippedNotes(BuildConfig.VERSION_NAME, it.name) } }.orEmpty()
        synchronized(lock) {
            val edit = prefs.edit().putLong("last_check", now)
            if (found is LatestRelease.Found) {
                edit.putString("etag", found.etag.orEmpty())
                // Only what vet accepted is kept: a start-up offer and the permission-return install read this back unchecked.
                if (vetted != null) edit.putString("release", vetted.encode()) else edit.remove("release")
            }
            edit.commit()
        }
        publish { copy(latest = vetted, release = release, checkedAt = now, failure = null, skippedNotes = skipped,
            phase = if (visible && (phase == UpdatePhase.Checking || phase == UpdatePhase.Failed)) UpdatePhase.Idle else phase) }
        if (release == null) synchronized(lock) { if (!installerPending()) { notifications.cancel(NOTIFICATION_ID); prefs.edit().remove("notification_token").commit() } }
        return release
    }

    /** The phone's clock time in the owner's own style ("14:20", "2:20 pm"), for a line that says when to come back. */
    private fun clockTime(at: Long): String = runCatching {
        val locale = runCatching { app.resources.configuration.locales[0] }.getOrNull() ?: java.util.Locale.getDefault()
        java.time.format.DateTimeFormatter.ofPattern(dev.hermes.android.ui.nativeClockPattern(locale, android.text.format.DateFormat.is24HourFormat(app)))
            .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(at))
    }.getOrDefault(dev.hermes.android.data.AppLog.timeOfDay(at))

    private fun checkFailure(error: Exception): UpdateFailure {
        if (error is UpdateException && error.kind == UpdateException.Kind.Busy) return UpdateFailure.CheckBusy
        // 279: an unsigned release is named as such, and the next check asks GitHub again rather than repeating this one.
        if (error is UpdateException && error.kind == UpdateException.Kind.Signature) return UpdateFailure.NotSigned
        val network = error is UpdateException && error.kind == UpdateException.Kind.Network
        return if (error is UpdateException && !network || error is IllegalArgumentException || error is IllegalStateException) UpdateFailure.CheckVerification else UpdateFailure.Check
    }

    /** Fails closed: returns the release for this build, null when it is for another package or older than one already seen, and throws when it is not trustworthy. */
    private fun vet(candidate: Release): Release? {
        if (candidate.packageName != app.packageName) return null
        try { newerRelease(candidate, app.packageName, updater.installedVersion(), updater.signer()) }
        catch (error: IllegalArgumentException) { throw UpdateException(UpdateException.Kind.Verification, error.message.orEmpty(), error) }
        synchronized(lock) {
            // Only the highest version's bytes are pinned, so an older one than that is not offered at all.
            if (olderThanSeen(prefs.getLong("seen_code", 0), candidate)) return null
            if (sameCodeDifferentBytes(prefs.getLong("seen_code", 0), prefs.getString("seen_sha", "").orEmpty(), candidate))
                throw UpdateException(UpdateException.Kind.Verification, "A published Beacon version cannot be replaced with different APK bytes.")
            if (candidate.version >= prefs.getLong("seen_code", 0)) prefs.edit().putLong("seen_code", candidate.version).putString("seen_sha", candidate.sha).commit()
        }
        return candidate
    }

    /** The stored release as the last check vetted it: this build's package, signer, version and the bytes first seen for that version. */
    private fun stillVerifies(release: Release) = runCatching { vet(release) }.getOrNull() != null

    private fun notifyRelease(release: Release) {
        synchronized(lock) {
            if (job?.isActive == true || installerPending() || !updateNotificationDue(release.version, prefs.getLong("notified_version", 0))) return
            if (postNotification(release)) prefs.edit().putLong("notified_version", release.version).commit()
        }
    }

    /** A notification can be shown now: Android 13's permission, notifications on, and the update channel not muted. */
    private fun canNotify(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        ensureChannel()
        return notifications.areNotificationsEnabled() && notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun postNotification(release: Release): Boolean {
        if (!canNotify()) return false
        // The same token as long as an update is offered: a notice posted between his tap and Hermes' answer does not undo the tap.
        val token = prefs.getString("notification_token", null) ?: UUID.randomUUID().toString().replace("-", "")
        val intent = Intent(app, BeaconActivity::class.java).setData(Uri.parse("hermes://update/$token"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(EXTRA_TOKEN, token)
        val pending = PendingIntent.getActivity(app, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // Retain before posting so the immediately actionable handle already resolves.
        synchronized(lock) { check(prefs.edit().putString("notification_token", token).putLong("notification_version", release.version).commit()) }
        notifications.notify(NOTIFICATION_ID, NotificationCompat.Builder(app, CHANNEL).setSmallIcon(noticeBadgeIcon("update")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(serviceText(app, "Beacon {0} is ready").replace("{0}", release.name)).setContentText(updateNoteLines(release.notes).joinToString("\n"))
            .setStyle(NotificationCompat.BigTextStyle().bigText(updateNoteLines(release.notes).joinToString("\n")))
            .setContentIntent(pending).addAction(0, serviceText(app, "Update now"), pending).setAutoCancel(true).quietly(false).build())
        return true
    }

    /**
     * 414: the download says how far it has got, as a bar that really follows the bytes, and Cancel stops it. A release whose size
     * the check could not read draws an indeterminate bar instead of a made-up percentage.
     */
    private fun postDownloadProgress(downloaded: Long, size: Long, name: String) {
        if (!canNotify()) return
        val percent = updateProgressPercent(downloaded, size)
        val cancel = PendingIntent.getBroadcast(app, NOTIFICATION_ID, Intent(app, UpdateInstallReceiver::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val body = if (percent < 0) serviceText(app, "Downloading") else "$percent%"
        try {
            notifications.notify(NOTIFICATION_ID, NotificationCompat.Builder(app, CHANNEL).setSmallIcon(noticeBadgeIcon("update")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle("Beacon $name").setContentText(body)
                // As with the Hermes step below: nothing else removes it when the phone kills Beacon. Each new percentage starts the time again.
                .setProgress(100, percent.coerceAtLeast(0), percent < 0).setOngoing(true).setOnlyAlertOnce(true).setTimeoutAfter(15 * 60_000L)
                .addAction(0, serviceText(app, "Cancel"), cancel).build())
        } catch (_: SecurityException) { /* Notification permission was revoked. */ }
    }

    /** 414: the plugin goes before the download, so the notice says that step too while it runs. */
    private fun postPluginStepNotice(name: String) {
        if (!canNotify()) return
        try {
            notifications.notify(NOTIFICATION_ID, NotificationCompat.Builder(app, CHANNEL).setSmallIcon(noticeBadgeIcon("update")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle("Beacon $name".trim()).setContentText(serviceText(app, "Updating Beacon on Hermes…"))
                // The phone may kill Beacon during the step, and then nothing else removes this ongoing notice.
                .setProgress(0, 0, true).setOngoing(true).setOnlyAlertOnce(true).setTimeoutAfter(15 * 60_000L).build())
        } catch (_: SecurityException) { /* Notification permission was revoked. */ }
    }

    /** 414: the version that installed says so, with the top change of the notes it was offered with. */
    private fun postUpdatedNotice(notice: UpdatedNotice) {
        if (!canNotify()) return
        val line = updatedNoticeLine(notice.notes)
        val open = PendingIntent.getActivity(app, 0, Intent(app, BeaconActivity::class.java)
            .setData(Uri.parse("hermes://update/updated")).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            notifications.notify(UPDATED_NOTIFICATION_ID, NotificationCompat.Builder(app, CHANNEL).setSmallIcon(noticeBadgeIcon("update")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle("${serviceText(app, "Updated to")} ${notice.name}")
                .setContentText(line).setStyle(NotificationCompat.BigTextStyle().bigText(line))
                .setContentIntent(open).setAutoCancel(true).quietly(false).build())
        } catch (_: SecurityException) { /* Notification permission was revoked. */ }
    }

    private fun scopeKey(client: BeaconClient) = client.scope.copy(session = "").key
    private fun restartKey(client: BeaconClient) = "plugin_restart_" + scopeKey(client)
    private fun waitKey(client: BeaconClient) = "plugin_restart_wait_" + scopeKey(client)
    private fun memoKey(client: BeaconClient) = "plugin_restart_memo_" + scopeKey(client)
    private fun dashboardKey(client: BeaconClient) = "plugin_dashboard_failed_" + scopeKey(client)
    private fun restartPending(client: BeaconClient) = prefs.getBoolean(restartKey(client), false)
    /** Hermes refused the restart because it was working, so the phone retries it once Hermes is idle. */
    private fun restartWaiting(client: BeaconClient) = restartPending(client) && prefs.getBoolean(waitKey(client), false)
    /** The restart already asked for; a finished one counts for a day, after which the versions speak for themselves. */
    private fun restartMemo(client: BeaconClient): RestartMemo = RestartMemo.decode(prefs.getString(memoKey(client), null)).let {
        if (it.completed && System.currentTimeMillis() - it.at !in 0..RESTART_DONE_MEMORY_MS) it.copy(completed = false) else it
    }
    private fun saveMemo(client: BeaconClient, memo: RestartMemo) { synchronized(lock) { prefs.edit().putString(memoKey(client), memo.encode()).commit() } }
    /** The dashboard restart this phone asked for failed: the dashboard can restart itself, so the app offers that restart again. */
    private fun dashboardFailed(client: BeaconClient) = prefs.getBoolean(dashboardKey(client), false)
    private fun saveDashboardFailed(client: BeaconClient, failed: Boolean) {
        synchronized(lock) { prefs.edit().apply { if (failed) putBoolean(dashboardKey(client), true) else remove(dashboardKey(client)) }.commit() }
    }
    /** The restart is over (the versions agree): drop the flag, the waiting mark and the remembered pid. */
    private fun forgetRestart(client: BeaconClient) {
        synchronized(lock) { prefs.edit().remove(restartKey(client)).remove(waitKey(client)).remove(memoKey(client)).remove(dashboardKey(client)).commit() }
        restartMemoSeen = RestartMemo()
    }

    /**
     * What Hermes reports decides the row. Only a pending restart the phone remembers can differ: waiting for an idle Hermes, or, for a
     * plugin too old to report its gateway, "Restart Hermes" while the versions look equal. Null means the reported versions speak for themselves.
     */
    private fun settledPluginRow(client: BeaconClient, read: PluginProbe.Read, target: String): PluginRow? {
        val memo = restartMemo(client)
        restartMemoSeen = memo
        val plain = pluginRowFor(read, target, memo)
        // A dashboard that failed to restart stays one the app can restart again, until the versions say otherwise.
        val failedBefore = dashboardFailed(client)
        if (failedBefore && plain.status != PluginStatus.DashboardRestart) saveDashboardFailed(client, false)
        val facts = plain.afterDashboardFailure(failedBefore)
        val flagged = restartPending(client)
        val gatewayKnown = read.versions.gateway.isNotBlank()
        if (facts.status !in setOf(PluginStatus.Restart, PluginStatus.DashboardRestart, PluginStatus.DashboardFailed) && memo != RestartMemo()) saveMemo(client, RestartMemo())
        return when {
            facts.status == PluginStatus.DashboardFailed -> facts
            facts.status == PluginStatus.Restart && restartWaiting(client) -> facts.copy(status = PluginStatus.Waiting)
            flagged && gatewayKnown && facts.status == PluginStatus.UpToDate -> { forgetRestart(client); null }
            flagged && !gatewayKnown && facts.status == PluginStatus.UpToDate -> facts.copy(status = if (restartWaiting(client)) PluginStatus.Waiting else PluginStatus.Restart)
            else -> null
        }
    }

    /**
     * The update screen was opened: a checklist left by an update that has ended belongs to that visit, not to this one. Reading Hermes again
     * (which also happens when the connection comes back after the dashboard restarts) keeps it, so the end of the update stays on screen.
     */
    internal fun screenOpened() {
        synchronized(lock) { if (job?.isActive == true) return }
        pluginSteps.clear(); appSteps.clear()
    }

    /** The Beacon plugin row of the update screen: read what Hermes runs. [absent] is the sign-in's own word that the plugin is not installed. */
    internal fun refreshPlugin(client: BeaconClient?, absent: Boolean) {
        synchronized(lock) {
            pluginRefreshJob?.cancel()
            pluginRefreshJob = scope.launch { refreshPluginCheck(client, absent) }
        }
    }

    private suspend fun refreshPluginCheck(client: BeaconClient?, absent: Boolean) {
        // A replaced check is cancelled under this lock, so a check a newer one superseded is no longer active: it writes nothing, its end included.
        val self = currentCoroutineContext()[Job]
        fun writeToRow(block: () -> Unit): Boolean = synchronized(lock) {
            if (self?.isActive == false || job?.isActive == true) false else { block(); true }
        }
        var detached: BeaconClient? = null
        try {
            if (!writeToRow { pluginResult = null }) return
            if (client == null || absent || !selfUpdates) {
                writeToRow { probe = PluginProbe.None; publish { this } }
                return
            }
            if (!writeToRow { probe = PluginProbe.Checking; publish { this } }) return
            detached = client.detached()
            val checked = probePlugin(HermesPluginUpdater(detached))
            if (!writeToRow { probe = checked }) return
            // 303: "When Hermes is free" is offered only while Hermes is working, and only where it can wait.
            val known = checked as? PluginProbe.Read
            val read = if (known != null && known.versions.canWait) {
                val busy = attempt { HermesPluginInstaller(detached).gateway().busy } == true
                val found = known.copy(busy = busy)
                if (!writeToRow { probe = found }) return
                found
            } else known
            val target = _state.value.latest?.pluginVersion.orEmpty()
            if (read != null) {
                // A step that began meanwhile (the idle retry) owns the row. The row shows before GitHub is asked anything else.
                if (!writeToRow { pluginResult = settledPluginRow(detached, read, target); publish { this } }) return
                // 304: what Hermes runs now decides whether an older stable release is offered as Go back.
                val previous = attempt { releases.previousCommit(read.versions.installed) }
                writeToRow {
                    goBackRef = read.versions.installed to previous
                    publish { this }
                }
            }
        } finally {
            detached?.closeNative()
            // The newest check's end always turns Checking into None and shows it, job or no job, so no row stands at Checking.
            synchronized(lock) {
                if (self?.isActive != false) {
                    if (probe == PluginProbe.Checking) probe = PluginProbe.None
                    publish { this }
                }
            }
        }
    }

    /**
     * Beacon is on screen with a restart waiting for Hermes to go idle: once Hermes reports idle it restarts, safely (never interrupting a
     * session), and never during a call or beside an update already running.
     */
    internal fun retryWaitingRestart(client: BeaconClient?, pluginAbsent: Boolean) {
        if (client == null || pluginAbsent || !selfUpdates || !restartWaiting(client)) return
        val detached = client.detached()
        synchronized(lock) {
            if (job?.isActive == true) { detached.closeNative(); return }
            // The restart belongs to an update the owner asked for, so it goes ahead whatever Hermes is doing.
            job = scope.launch { try { if (!callActive()) pluginStep(detached) } finally { detached.closeNative() } }
        }
    }

    /**
     * The Update button: asks GitHub for the newest release, then the plugin first when Hermes has one to update, then download,
     * check and hand the app to Android. [refresh] is false only for the return from Android's install page, which continues the
     * update the release the tap found already belongs to. [forceRestart]: the owner tapped Update now while the plugin row waits
     * for a scheduled job, so the restart goes past the job.
     */
    internal fun startUpdate(client: BeaconClient?, pluginAbsent: Boolean = false, refresh: Boolean = true, forceRestart: Boolean = false,
                             appOnly: Boolean = false, whenFree: Boolean = false) {
        if (!selfUpdates) return
        val detached = client?.detached()
        synchronized(lock) {
            if (job?.isActive == true) { detached?.closeNative(); return }
            // 279: a new tap replaces the decision the last one saved for Android's install page.
            // 303: "When Hermes is free" is part of that decision, so the return from Android's page does not turn it into a restart now.
            prefs.edit().remove(AFTER_PERMISSION).putBoolean(AFTER_PERMISSION_FREE, whenFree).commit()
            pluginResult = null
            job = scope.launch { try { runUpdate(detached, pluginAbsent, refresh, forceRestart, appOnly, whenFree) } finally { detached?.closeNative() } }
        }
    }

    /**
     * A notification tap: only the notification this phone posted last may start an update, and [pluginAbsent] says whether this
     * Hermes has no Beacon to update: then the tap installs the app alone and never the plugin unasked.
     */
    internal fun updateFromNotification(token: String, client: BeaconClient?, pluginAbsent: Boolean = false) {
        val ours = synchronized(lock) { validUpdateToken(token) && token == prefs.getString("notification_token", null) }
        if (!ours) { checkNow(); return }
        startUpdate(client, pluginAbsent)
    }

    /** Without a running update this is Cancel on a notice left by a process the phone killed: only the notice goes. */
    internal fun cancel() { job?.takeIf { it.isActive }?.cancel() ?: notifications.cancel(NOTIFICATION_ID) }

    /** A verified download is waiting for the user's Update, or for Android's prompt. */
    fun hasPendingInstall(): Boolean = synchronized(lock) {
        val name = prefs.getString("pending_file", null) ?: return false
        runCatching { pendingFile(name).isFile }.getOrDefault(false)
    }

    /**
     * Beacon is back on screen: finish the update a tap asked for and Android's install page interrupted, or check if due.
     * 279: the return only counts once Hermes has answered ([client] null until then), so the plugin step runs for the right
     * account and after Android really allowed installs.
     */
    internal fun resume(client: BeaconClient?, pluginAbsent: Boolean = false) {
        // A page left for room, or for Advanced Protection, offers Update again now that the owner is back.
        publish { if (phase == UpdatePhase.Failed && failure in BLOCKED_FAILURES) copy(phase = UpdatePhase.Idle, failure = null) else this }
        // Android's question waits in a notice he may have swiped away: back on this page it opens by itself, after a call at the next look.
        waitingPrompt?.takeIf { !callActive() }?.let { (session, prompt) ->
            waitingPrompt = null
            if (app.packageManager.packageInstaller.getSessionInfo(session) != null) {
                notifications.cancel(NOTIFICATION_ID)
                app.startActivity(prompt)
                return
            }
        }
        // Android may restart Beacon when the permission changes, so the decision the tap saved is kept on disk, not only in state.
        val saved = prefs.getString(AFTER_PERMISSION, null)
        when (afterPermission(saved, installAllowed(), client?.let { pluginVersionAccount(it.scope).key })) {
            AfterPermission.AppOnly -> startUpdate(null, refresh = false, appOnly = true)
            AfterPermission.Both -> startUpdate(client, pluginAbsent, refresh = false, whenFree = prefs.getBoolean(AFTER_PERMISSION_FREE, false))
            // Hermes is not back yet: the host calls again once it is, and the page offers Update meanwhile.
            AfterPermission.Wait -> {
                publish { if (phase == UpdatePhase.NeedsPermission) copy(phase = UpdatePhase.Idle) else this }
                checkIfDue()
            }
            AfterPermission.Nothing -> checkIfDue()
        }
    }

    internal fun dismissUpdated() {
        synchronized(lock) { prefs.edit().remove("updated_name").remove("updated_notes").commit() }
        notifications.cancel(UPDATED_NOTIFICATION_ID)
        publish { copy(updated = null) }
    }

    private suspend fun runUpdate(client: BeaconClient?, pluginAbsent: Boolean, refresh: Boolean, forceRestart: Boolean = false, appOnly: Boolean = false,
                                  whenFree: Boolean = false) {
        if (callActive()) return fail(UpdateFailure.Call)
        publish { copy(phase = UpdatePhase.Downloading, downloaded = 0, failure = null) }
        try {
            // The newest release goes first, so the plugin step and the download below are for it and not for the last check's answer.
            val release = try {
                if (refresh) releaseForUpdate(_state.value.release, { checking.withLock { fetchLatest(System.currentTimeMillis(), visible = false) } }, ::stillVerifies)
                else _state.value.release
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { return fail(checkFailure(error)) }
            pluginSteps.clear()
            // The app's steps wait their turn: the plugin goes first, then the download.
            if (release != null) appSteps.plan(UpdateStep.AppDownload, UpdateStep.AppVerify, UpdateStep.AppInstall) else appSteps.clear()
            // 279: every refusal stands in front of the plugin step, and only a tap that has an app release to install asks for anything.
            if (release != null) {
                // 172: the app and the plugin ship one version. Without Hermes the plugin step cannot run, so nothing installs
                // until the owner says to update the app alone.
                if (client == null && !appOnly) { publish { copy(latest = release) }; return fail(UpdateFailure.NoHermes) }
                // 263: Advanced Protection refuses installs from outside the store, so it is asked before a byte is spent as well
                // as right before the install: the mode can be turned on at any time.
                if (advancedProtection()) { appSteps.clear(); return fail(UpdateFailure.AdvancedProtection) }
                // 226: room for the file is asked for here, not once Hermes has already changed.
                if (!updateSpaceAvailable(spaceAvailable(), release.size)) { appSteps.clear(); return fail(UpdateFailure.NoSpace) }
                // 279: Android's install permission is asked before the plugin is touched, so a refused tap has changed nothing on
                // Hermes. The decision names this account, so an update asked for another one never starts on it.
                if (permissionMissing(if (appOnly) APP_ONLY else pluginVersionAccount(client!!.scope).key)) return
            }
            // "Update the app only" skips the plugin step on purpose: the owner chose an app with the plugin it has.
            if (client != null && !pluginAbsent && selfUpdates && !appOnly) {
                probe = probePlugin(HermesPluginUpdater(client))
                if (probe == PluginProbe.Unreadable) {
                    // 279: unreadable is an old plugin or none; only Hermes saying Beacon is absent means none.
                    val optional = try { client.probeOptionalFeatures().optString("plugin") } catch (error: CancellationException) { throw error }
                        catch (_: Exception) { null }
                    probe = when (optional) {
                        "absent" -> PluginProbe.None
                        "available" -> PluginProbe.Unreadable
                        else -> PluginProbe.Failed
                    }
                }
                // Only the plugin is old and Hermes never answered: nothing was sent, so the tap never ends in "You're up to date".
                if (release == null && probe == PluginProbe.Failed && !restartPending(client)) {
                    pluginResult = _state.value.plugin.copy(status = PluginStatus.Failed)
                    return publish { copy(phase = UpdatePhase.Idle) }
                }
                publish { this }
                // 172: a check Hermes never answered is not a plugin that needs nothing, so the app does not install alone.
                if (release != null && probe == PluginProbe.Failed) { publish { copy(latest = release) }; return fail(UpdateFailure.NoHermes) }
                if (restartPending(client) || _state.value.plugin.status in setOf(PluginStatus.Available, PluginStatus.Restart, PluginStatus.Waiting, PluginStatus.RestartFailed,
                        PluginStatus.DashboardFailed)) {
                    // 414: the step's notice takes the ready notice's place, so the next check may announce the version again.
                    synchronized(lock) { prefs.edit().remove("notified_version").commit() }
                    postPluginStepNotice(release?.name.orEmpty())
                    try { pluginStep(client, forceRestart, whenFree) } finally { notifications.cancel(NOTIFICATION_ID) }
                }
                // One release is one version: the app installs only once the plugin runs the release's version; the plugin row says why not.
                if (release != null && !pluginAllowsApp(_state.value.plugin)) {
                    appSteps.clear()
                    // 303: waiting for Hermes is not a failure; the app's own update stays offered for after the restart.
                    if (!_state.value.plugin.whenFree) return fail(UpdateFailure.Plugin)
                    return publish { copy(phase = UpdatePhase.Idle) }
                }
            }
            if (release == null) { publish { copy(phase = UpdatePhase.Idle) }; return }
            val retained = pendingFor(release)
            // A verified download kept from an earlier tap needs neither step again.
            if (retained != null) { appSteps.done(UpdateStep.AppDownload); appSteps.done(UpdateStep.AppVerify) }
            // 257: the owner's tap is the decision, so Android asks for it now and the session waits for the verified file. A
            // retained file already has its session, and a phone before Android 14 keeps the prompt after the download.
            if (retained == null) preapprovedSession()
            install(retained ?: download(release))
        } catch (error: CancellationException) {
            pluginSteps.clear(); appSteps.clear()
            releasePreapproval()
            // Cancelling never stops Hermes: the plugin row reads what Hermes has now, not the update that was being watched.
            pluginResult = null
            publish { copy(phase = UpdatePhase.Idle, downloaded = 0) }
            refreshPlugin(client, pluginAbsent)
            throw error
        } catch (error: UpdateException) {
            releasePreapproval()
            // 226: each cause keeps its own line; only a rate limit carries the time GitHub answers again.
            fail(when (error.kind) {
                UpdateException.Kind.Verification -> UpdateFailure.Verification
                UpdateException.Kind.Signature -> UpdateFailure.NotSigned
                // Without a time to name, GitHub's limits keep the sentence that promises nothing it cannot keep.
                UpdateException.Kind.Busy -> if (error.retryAt != null) UpdateFailure.BusyUntil else UpdateFailure.CheckBusy
                UpdateException.Kind.Network -> UpdateFailure.Download
            }, error.retryAt)
        } catch (error: Exception) {
            releasePreapproval()
            fail(UpdateFailure.Download)
        }
    }

    /** Hermes' own updater; whatever it answers lands on the plugin row, and the app goes on only when that row matches the release. Hermes carries on if the phone stops watching.
     *  [forceRestart] only from the owner's Update now tap; the automatic retry of a waiting restart never forces past a scheduled job. */
    private suspend fun pluginStep(client: BeaconClient, forceRestart: Boolean = false, whenFree: Boolean = false) {
        val target = _state.value.latest?.pluginVersion.orEmpty()
        // Repair and the missing-plugin install post the same forced install: one plugin change at a time, and this one says it must wait.
        if (!PluginChange.begin()) { pluginResult = PluginRow(PluginStatus.Busy, _state.value.plugin.installed, target); publish { this }; return }
        try {
            val restartOnly = restartPending(client)
            // The commit the last check found with this release: the tap asks GitHub for nothing. Without one (a release kept by an earlier build) it is looked up.
            val known = _state.value.latest?.takeIf { it.pluginVersion == target }?.commit?.takeIf { COMMIT_SHA.matches(it) }
            // Keep the recovery step before either native mutation, including cancellation or process death.
            check(prefs.edit().putBoolean(restartKey(client), true).commit()) { "Plugin restart state could not be saved" }
            pluginResult = PluginRow(PluginStatus.Updating, _state.value.plugin.installed, target)
            publish { this }
            val row = try {
                runPluginUpdate(HermesPluginUpdater(client, commitFor = { known ?: releases.latestCommit(target).commit }), target, restartOnly = restartOnly,
                    memo = restartMemo(client), remember = { saveMemo(client, it) }, steps = pluginSteps, forceRestart = forceRestart, whenFree = whenFree)
            } catch (error: CancellationException) { pluginResult = null; throw error }
            check(prefs.edit().putBoolean(restartKey(client), row.status in RESTART_KEPT).putBoolean(waitKey(client), row.status == PluginStatus.Waiting && !row.whenFree).commit()) { "Plugin restart state could not be saved" }
            saveDashboardFailed(client, row.status == PluginStatus.DashboardFailed)
            restartMemoSeen = restartMemo(client)
            pluginResult = row.takeIf { it.status != PluginStatus.Hidden }
            if (row.status == PluginStatus.Hidden) probe = PluginProbe.None
            publish { this }
            // 304: the plugin Hermes runs now has a previous stable release again, and that is what Go back restores.
            goBackRef = row.installed.takeIf(String::isNotBlank)?.let { it to attempt { releases.previousCommit(it) } }
            if (goBackRef != null) publish { this }
        } finally { PluginChange.finish() }
    }

    /**
     * 304: "Go back": Hermes installs the previous stable release's signed commit on the route the update uses. The owner's tap is the
     * decision, so no confirm stands between it and the install.
     */
    internal fun goBack(client: BeaconClient?, pluginAbsent: Boolean = false) {
        if (!selfUpdates) return
        val detached = client?.detached() ?: return
        synchronized(lock) {
            if (job?.isActive == true) { detached.closeNative(); return }
            job = scope.launch { try { runGoBack(detached, pluginAbsent) } finally { detached.closeNative() } }
        }
    }

    private suspend fun runGoBack(client: BeaconClient, pluginAbsent: Boolean) {
        if (pluginAbsent) return
        if (callActive()) return fail(UpdateFailure.Call)
        val row = _state.value.plugin
        val previous = row.previous?.takeIf { row.canGoBack } ?: return
        // Repair, the missing-plugin install and the update post the same install: one plugin change at a time.
        if (!PluginChange.begin()) return
        try {
            pluginResult = row.goingBack(previous)
            publish { this }
            val result = runPluginGoBack(HermesPluginUpdater(client, commitFor = { previous.commit }), previous, row, restartMemo(client))
            // Hermes runs the restored plugin now, so the next Go back target is read for that version.
            goBackRef = null
            pluginResult = result.takeIf { it.status != PluginStatus.Hidden }
            if (result.status == PluginStatus.Hidden) probe = PluginProbe.None
            publish { this }
        } finally { PluginChange.finish() }
    }

    private fun pendingFile(name: String): File {
        require(name == File(name).name && name.endsWith(".apk")) { "Invalid retained update" }
        return File(File(app.filesDir, "updates"), name).also {
            require(it.canonicalFile.parentFile == File(app.filesDir, "updates").canonicalFile) { "Invalid retained update" }
        }
    }

    private fun clearPending() {
        val obsolete = prefs.getString("pending_file", null)?.let { runCatching { pendingFile(it) }.getOrNull() }
        prefs.edit().remove("pending_file").remove("pending_sha").remove("pending_size").remove("pending_version")
            .remove("pending_version_name").remove("pending_notes").remove("pending_session_id").remove("pending_session_at").remove("pending_deferred")
            .remove("pending_progress").remove("pending_progress_at").remove(AFTER_PERMISSION).commit()
        obsolete?.delete()
    }

    /** A verified download kept from an earlier tap (a cancelled Android prompt, or a permission detour), if it is still exactly this release. */
    private fun pendingFor(release: Release): File? = synchronized(lock) {
        val name = prefs.getString("pending_file", null) ?: return null
        val file = runCatching { pendingFile(name) }.getOrNull()
        if (file != null && file.isFile && prefs.getLong("pending_version", 0) == release.version && file.length() == release.size && sha256(file).equals(release.sha, true)) file
        else { clearPending(); null }
    }

    /** 279: the folder a download lands in, and the room a filesystem reports for it (-1 when it cannot answer). */
    private fun updatesDir() = File(app.filesDir, "updates").apply { mkdirs() }
    private fun spaceAvailable(): Long = runCatching { android.os.StatFs(updatesDir().path).availableBytes }.getOrDefault(-1L)

    private suspend fun download(release: Release): File {
        val dir = updatesDir()
        prunePartialUpdates(dir)
        // 226: the part file is named for the release, so a dropped connection or a killed process resumes the same bytes.
        val part = File(dir, "Beacon-${release.version}-${release.sha.take(16)}$PART_SUFFIX")
        var lastPublished = 0L
        // The bar in the app follows every update; the notice in the shade follows whole percentages, a second apart at most.
        var shownPercent = updateProgressPercent(0, release.size)
        var noticeAt = System.currentTimeMillis()
        appSteps.active(UpdateStep.AppDownload)
        postDownloadProgress(0, release.size, release.name)
        try {
            releases.download(release, part) { bytes ->
                val now = System.currentTimeMillis()
                if (bytes == release.size || now - lastPublished >= 120) {
                    lastPublished = now
                    _state.update { it.copy(downloaded = bytes) }
                    val percent = updateProgressPercent(bytes, release.size)
                    if (downloadNoticeDue(percent, shownPercent, noticeAt, now)) {
                        shownPercent = percent
                        noticeAt = now
                        postDownloadProgress(bytes, release.size, release.name)
                    }
                }
            }
            // Every byte is here; now the file is checked against the release's size and hash.
            appSteps.done(UpdateStep.AppDownload); appSteps.active(UpdateStep.AppVerify)
            publish { copy(phase = UpdatePhase.Verifying) }
            // Whatever the check throws, those bytes are not an update: keeping them would resume from a file that never verifies.
            try { updater.verifyDownloaded(part, release) } catch (error: Throwable) { part.delete(); throw error }
            appSteps.done(UpdateStep.AppVerify)
            currentCoroutineContext().ensureActive()
            val artifact = File(dir, "Beacon-${release.version}-${release.sha.take(16)}.apk")
            artifact.delete()
            check(part.renameTo(artifact)) { "Could not retain the verified update" }
            synchronized(lock) {
                dir.listFiles()?.filter { it.isFile && it.name.endsWith(".apk") && it != artifact }?.forEach { it.delete() }
                check(prefs.edit().putString("pending_file", artifact.name).putString("pending_sha", release.sha).putLong("pending_size", release.size)
                    .putLong("pending_version", release.version).putString("pending_version_name", release.name).putString("pending_notes", release.notes)
                    .remove("pending_session_id").commit())
            }
            return artifact
        } catch (error: UpdateException) {
            // A part whose bytes do not hash is never resumed: the next attempt starts at zero rather than trusting them.
            if (error.kind == UpdateException.Kind.Verification) part.delete()
            throw error
        } finally {
            notifications.cancel(NOTIFICATION_ID)
        }
    }

    /**
     * 257: asks Android for the owner's approval at the tap and keeps the session id, so the prompt and the download happen in the
     * order the owner expects and one tap is the whole update. Nothing is kept when this Android has no pre-approval, and the
     * download then installs the way it always did.
     */
    private fun preapprovedSession() {
        releasePreapproval()
        val asked = updater.requestPreapproval(::resultIntent) ?: return
        synchronized(lock) { prefs.edit().putInt(PREAPPROVED_SESSION, asked.sessionId).commit() }
    }

    private fun releasePreapproval() {
        // 257: an approval that will not be used is given back rather than left open, so repeated taps keep no sessions behind them.
        preapprovedId().takeIf { it >= 0 }?.let { runCatching { app.packageManager.packageInstaller.abandonSession(it) } }
        forgetPreapproved()
    }

    /** 257: the session the owner approved at the tap, which is not the one Android asks about after a download. */
    private fun preapprovedId(): Int = synchronized(lock) { prefs.getInt(PREAPPROVED_SESSION, -1) }
    private fun forgetPreapproved() = synchronized(lock) { prefs.edit().remove(PREAPPROVED_SESSION).commit() }

    /**
     * True when Android has not allowed installs from Beacon yet: says so, keeps [decision] for the return, and opens the phone's
     * own page. 279: the decision is the one value a return reads: the app alone, or the key of the account this update was for.
     */
    private fun permissionMissing(decision: String): Boolean {
        if (installAllowed()) return false
        synchronized(lock) { prefs.edit().putString(AFTER_PERMISSION, decision).commit() }
        publish { copy(phase = UpdatePhase.NeedsPermission, failure = null) }
        // Signed out there is no update page with Allow; the tap that started this opens Android's page, and resume() installs on return.
        // Off screen it cannot open, so the notice comes back and its tap reuses the verified download.
        if (onScreen()) runCatching { app.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        else _state.value.release?.let(::postNotification)
        return true
    }

    private fun install(file: File) {
        if (callActive()) return fail(UpdateFailure.Call)
        // 279: the plugin has already updated by now, so the last ask is for the app alone.
        if (permissionMissing(APP_ONLY)) return
        // 263: Android's Advanced Protection refuses installs from outside the store; a failure line is the honest answer, not a
        // broken install. It is asked here because that is when it is: the mode can be turned on at any time.
        if (advancedProtection()) { appSteps.clear(); return fail(UpdateFailure.AdvancedProtection) }
        // 257: the session the owner approved at the tap installs once Beacon is not in front; without one, Android asks now.
        val approved = preapprovedId().takeIf { it >= 0 }?.let(::Preapproved)
        publish { copy(phase = UpdatePhase.Installing, failure = null, installsOnLeave = approved != null) }
        appSteps.active(UpdateStep.AppInstall)
        try {
            if (approved != null && android.os.Build.VERSION.SDK_INT >= 34) {
                updater.stagePreapproved(approved, file)
                val now = System.currentTimeMillis()
                val progress = runCatching { app.packageManager.packageInstaller.getSessionInfo(approved.sessionId)?.progress }.getOrNull() ?: -1f
                synchronized(lock) { check(prefs.edit().putInt("pending_session_id", approved.sessionId).putLong("pending_session_at", now)
                    .putBoolean("pending_deferred", true).putFloat("pending_progress", progress).putLong("pending_progress_at", now)
                    .remove(PREAPPROVED_SESSION).commit()) }
                main.post { approvedGate.ready(ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
            } else updater.installSession(file, ::resultIntent) { id -> synchronized(lock) {
                val now = System.currentTimeMillis()
                val progress = runCatching { app.packageManager.packageInstaller.getSessionInfo(id)?.progress }.getOrNull() ?: -1f
                check(prefs.edit().putInt("pending_session_id", id).putLong("pending_session_at", now).putBoolean("pending_deferred", false)
                    .putFloat("pending_progress", progress).putLong("pending_progress_at", now).commit())
            } }
        } catch (error: IllegalArgumentException) {
            abandon(approved)
            forgetPreapproved()
            synchronized(lock) { clearPending() }
            fail(UpdateFailure.Verification)
        } catch (error: Exception) {
            abandon(approved)
            forgetPreapproved()
            synchronized(lock) { prefs.edit().remove("pending_session_id").remove("pending_session_at").remove("pending_deferred")
                .remove("pending_progress").remove("pending_progress_at").commit() }
            fail(UpdateFailure.Install)
        }
    }

    private fun commitApprovedOnLeave() {
        // 257: the install waits for Beacon to leave the front, but it never cuts a call: the next leave tries again.
        if (callActive()) { approvedGate.restore(true); return }
        val id = synchronized(lock) {
            if (!prefs.getBoolean("pending_deferred", false)) return
            prefs.getInt("pending_session_id", -1)
        }
        try {
            val session = app.packageManager.packageInstaller.getSessionInfo(id) ?: error("Approved update session disappeared")
            val created = prefs.getLong("pending_session_at", 0)
            val now = System.currentTimeMillis()
            check(created > 0 && now >= created && now - created <= 24 * 60 * 60_000L) { "Approved update expired" }
            if (!session.isCommitted) updater.commitPreapproved(id, ::resultIntent)
            synchronized(lock) { check(prefs.edit().putBoolean("pending_deferred", false).putLong("pending_progress_at", now).commit()) }
            publish { copy(installsOnLeave = false) }
        } catch (_: Exception) {
            runCatching { app.packageManager.packageInstaller.abandonSession(id) }
            synchronized(lock) { prefs.edit().remove("pending_session_id").remove("pending_session_at").remove("pending_deferred")
                .remove("pending_progress").remove("pending_progress_at").commit() }
            fail(UpdateFailure.Install)
        }
    }

    /** A session that will not be used again is given back, so Android does not keep an approval open. */
    private fun abandon(approved: Preapproved?) {
        if (approved != null) runCatching { app.packageManager.packageInstaller.abandonSession(approved.sessionId) }
    }

    private fun resultIntent(sessionId: Int): PendingIntent {
        val intent = Intent(app, UpdateInstallReceiver::class.java).setAction(ACTION_INSTALL_RESULT)
        return PendingIntent.getBroadcast(app, sessionId, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    }

    /** Android's answer to the install session: its confirmation prompt, the user's yes or no, or a failure. */
    internal fun handleInstallResult(result: Intent) {
        val sessionId = result.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        // 257: Android answers for either session Beacon opened: the one approved at the tap, or the one it asked about later.
        synchronized(lock) {
            if (sessionId < 0) return
            SESSION_KEYS.firstOrNull { prefs.getInt(it, -1) == sessionId } ?: return
        }
        fun forgetSession() = synchronized(lock) {
            val edit = prefs.edit()
            SESSION_KEYS.filter { prefs.getInt(it, -1) == sessionId }.forEach(edit::remove)
            edit.remove("pending_session_at").remove("pending_deferred").remove("pending_progress").remove("pending_progress_at").commit()
        }
        fun giveUp(failure: UpdateFailure) { runCatching { app.packageManager.packageInstaller.abandonSession(sessionId) }; forgetSession(); fail(failure) }
        when (result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            // 257: a successful pre-approval is only the owner's yes at the tap; the file is still downloading.
            PackageInstaller.STATUS_SUCCESS -> if (result.getBooleanExtra(PackageInstaller.EXTRA_PRE_APPROVAL, false)) Unit
                else { notifications.cancel(NOTIFICATION_ID); restore() }
            // 257: this Android would not pre-approve, so the download's own prompt asks as it always did.
            PackageInstaller.STATUS_FAILURE_BLOCKED -> if (result.getBooleanExtra(PackageInstaller.EXTRA_PRE_APPROVAL, false)) {
                runCatching { app.packageManager.packageInstaller.abandonSession(sessionId) }
                forgetSession()
                publish { copy(phase = UpdatePhase.Idle) }
            } else { forgetSession(); fail(UpdateFailure.Install) }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val prompt = installPrompt(result)
                when {
                    prompt == null -> giveUp(UpdateFailure.Install)
                    callActive() -> giveUp(UpdateFailure.Call)
                    onScreen() -> app.startActivity(prompt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    // In the background with notifications off nothing can show Android's prompt; do not wait on "Installing…".
                    canNotify() -> postInstallerPrompt(sessionId, prompt)
                    else -> giveUp(UpdateFailure.Install)
                }
            }
            // The user said no in Android's prompt: the verified file stays, Update offers it again. At the tap the same "no"
            // stops the update it declined, because nothing has been downloaded yet.
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                forgetSession(); appSteps.clear()
                if (result.getBooleanExtra(PackageInstaller.EXTRA_PRE_APPROVAL, false)) job?.cancel()
                publish { copy(phase = UpdatePhase.Idle) }
            }
            else -> { forgetSession(); fail(UpdateFailure.Install) }
        }
    }

    @Suppress("DEPRECATION")
    private fun installPrompt(result: Intent): Intent? = if (Build.VERSION.SDK_INT >= 33)
        result.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else result.getParcelableExtra(Intent.EXTRA_INTENT)

    /** Android's question that only a notice offers so far, with its session. */
    @Volatile private var waitingPrompt: Pair<Int, Intent>? = null

    private fun postInstallerPrompt(sessionId: Int, prompt: Intent) {
        waitingPrompt = sessionId to prompt
        val pending = PendingIntent.getActivity(app, sessionId, prompt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        notifications.notify(NOTIFICATION_ID, NotificationCompat.Builder(app, CHANNEL).setSmallIcon(noticeBadgeIcon("update")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(serviceText(app, "Beacon {0} is ready").replace("{0}", prefs.getString("pending_version_name", "").orEmpty()))
            .setContentText(serviceText(app, "Tap to confirm the update in Android."))
            .setContentIntent(pending).addAction(0, serviceText(app, "Install"), pending).setAutoCancel(true).quietly(false).build())
    }

    companion object {
        const val EXTRA_TOKEN = "update_token"
        const val CHANNEL = "hermes-updates-v2"
        private const val LEGACY_CHANNEL = "hermes-updates"
        const val ACTION_INSTALL_RESULT = "dev.hermes.android.updates.INSTALL_RESULT"
        /** 414: the Cancel button on the download's own notice. */
        const val ACTION_CANCEL = "dev.hermes.android.updates.CANCEL"
        private const val JOB_ID = 4202
        private const val NOTIFICATION_ID = 4202
        /** 414: the notice that says the version installed, beside the one that offers it. */
        private const val UPDATED_NOTIFICATION_ID = 4203
        private const val FORMAT = "format"
        private const val FORMAT_VERSION = 2
        /** 279: the decision a tap saves for the return from Android's install page (a new name: the old one held a boolean). */
        private const val AFTER_PERMISSION = "after_permission"
        private const val AFTER_PERMISSION_FREE = "after_permission_free"
        /** 279: the failures a page the owner leaves can lift: room made, Advanced Protection turned off again. */
        private val BLOCKED_FAILURES = setOf(UpdateFailure.NoSpace, UpdateFailure.AdvancedProtection)
        /** 257: the session approved at the tap, and the one Android asked about after a download. */
        private const val PREAPPROVED_SESSION = "preapproved_session_id"
        private val SESSION_KEYS = listOf(PREAPPROVED_SESSION, "pending_session_id")
        /** A restart that finished explains a dashboard still on old code for a day; after that only the reported versions count. */
        private const val RESTART_DONE_MEMORY_MS = 24 * 60 * 60_000L
        /** Rows whose restart is still owed: the recovery flag stays until one finishes. */
        private val RESTART_KEPT = setOf(PluginStatus.Restart, PluginStatus.Busy, PluginStatus.Failed, PluginStatus.Waiting, PluginStatus.RestartFailed, PluginStatus.DashboardFailed)
        fun validToken(token: String): Boolean = validUpdateToken(token)
    }
}
