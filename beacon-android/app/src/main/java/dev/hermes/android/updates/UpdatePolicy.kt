package dev.hermes.android.updates

import dev.hermes.android.phone.joinDots

import android.app.ActivityManager
import dev.hermes.android.core.PLUGIN_VERSION_PATTERN
import dev.hermes.android.core.Release
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

/** Validate trust even when the latest release is already installed. */
fun newerRelease(release: Release, packageName: String, installedVersion: Long, signer: String): Release? {
    require(release.version > 0) { "Invalid release version" }
    require(release.name.isNotBlank() && release.name.length <= 100 && release.name.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }) { "Invalid release name" }
    release.validate(packageName, minOf(installedVersion, release.version - 1), signer)
    return release.takeIf { it.version > installedVersion }
}

/** A published version keeps its bytes: the same code with another checksum is a replaced release, never an update. */
internal fun sameCodeDifferentBytes(seenCode: Long, seenSha: String, release: Release): Boolean =
    seenCode != 0L && release.version == seenCode && !release.sha.equals(seenSha, true)

/** A release older than one already seen is never offered, so a withdrawn version cannot make way for bytes never published. */
internal fun olderThanSeen(seenCode: Long, release: Release): Boolean = seenCode != 0L && release.version < seenCode

internal const val UPDATE_CHECK_INTERVAL_MS = 6 * 60 * 60_000L
internal const val UPDATE_OFFER_REFRESH_MS = 30 * 60_000L
internal fun keepPendingInstall(live: Boolean, pendingVersion: Long, latestVersion: Long, created: Long, now: Long,
                                deferred: Boolean, progress: Float, previous: Float, observed: Long): Boolean =
    live && pendingVersion > 0 && pendingVersion == latestVersion && created > 0 && now >= created && now - created <= 24 * 60 * 60_000L &&
        (deferred || progress != previous || observed <= 0 || now < observed || now - observed < 10 * 60_000L)
/** Only one caller may spend a staged approval, even if readiness and ON_STOP race. */
internal class ApprovedInstallGate(private val commit: () -> Unit) {
    private var waiting = false
    @Synchronized fun restore(pending: Boolean) { waiting = pending }
    @Synchronized fun ready(foreground: Boolean) { waiting = true; if (!foreground) spend() }
    @Synchronized fun onStop() { spend() }
    private fun spend() { if (waiting) { waiting = false; commit() } }
}

private const val UPDATE_RETRY_MS = 15 * 60_000L

/** A check is due every [window] (6 hours); a failed attempt waits 15 minutes. A manual check is always due. */
internal fun updateCheckDue(lastCheck: Long, now: Long, force: Boolean, lastAttempt: Long = 0, window: Long = UPDATE_CHECK_INTERVAL_MS): Boolean {
    fun aged(last: Long, span: Long) = last == 0L || now < last || now - last >= span
    return force || aged(lastCheck, window) && aged(lastAttempt, UPDATE_RETRY_MS)
}

/**
 * Opening the update screen on an offer refreshes it after 30 minutes; the rest keep the 6-hour schedule. Keep connected does not
 * shorten it: Hermes' app_update notice already tells the phone about a new release.
 */
internal fun checkWindow(offered: Boolean, onUpdateScreen: Boolean): Long =
    if (offered && onUpdateScreen) UPDATE_OFFER_REFRESH_MS else UPDATE_CHECK_INTERVAL_MS

/** The update notice pops up like Beacon's alerts; an update category the owner had turned off stays off. */
internal fun updateChannelImportance(previous: Int?): Int =
    if (previous == android.app.NotificationManager.IMPORTANCE_NONE) android.app.NotificationManager.IMPORTANCE_NONE
    else android.app.NotificationManager.IMPORTANCE_HIGH

/**
 * The release an Update tap goes on with: what [ask] (GitHub's latest, vetted; null when nothing is newer) answers now, never the
 * release found at the last check. Only when GitHub cannot be reached does the [stored] one stand in, and only while it
 * [stillVerifies]; every other failure, and an unreachable GitHub with nothing verified stored, is rethrown for the check failure.
 */
internal suspend fun releaseForUpdate(stored: Release?, ask: suspend () -> Release?, stillVerifies: (Release) -> Boolean): Release? =
    try { ask() } catch (error: UpdateException) {
        if (error.kind == UpdateException.Kind.Network && stored != null && stillVerifies(stored)) stored else throw error
    }

internal fun updateNotificationDue(version: Long, lastNotified: Long): Boolean = version > lastNotified

internal fun validUpdateToken(token: String): Boolean = token.matches(Regex("[a-f0-9]{32}"))

/** On screen, not merely running: Keep connected's foreground service alone is not on screen. */
internal fun beaconVisible(importance: Int): Boolean =
    importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE && importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE

private fun versionTriple(value: String): List<Int>? = PLUGIN_VERSION_PATTERN.matchEntire(value.trim())?.groupValues?.drop(1)?.map(String::toInt)

/** Plain major.minor.patch ordering; anything else is never "older", so an odd version is never offered. */
internal fun olderVersion(current: String, target: String): Boolean {
    val have = versionTriple(current) ?: return false
    val want = versionTriple(target) ?: return false
    for (part in 0..2) if (have[part] != want[part]) return have[part] < want[part]
    return false
}

/**
 * 279: Add Beacon and Repair never install a signed release that is older than the app, so a release marked "latest" by someone else
 * cannot take a newer Beacon backwards. A test build is newer than the public release by nature, so a debug build may install it.
 */
internal fun refusesOlderRelease(version: String, app: String, debug: Boolean): Boolean = !debug && olderVersion(version, app)

private fun megabytes(bytes: Long, decimals: Boolean, locale: Locale): String {
    val number = NumberFormat.getNumberInstance(locale).apply {
        isGroupingUsed = false
        minimumFractionDigits = if (decimals) 1 else 0
        maximumFractionDigits = if (decimals) 1 else 0
        roundingMode = RoundingMode.HALF_UP
    }
    return number.format(bytes / (1024.0 * 1024.0))
}

/** "31 MB"; one decimal under 10 MB. */
internal fun formatSize(bytes: Long, locale: Locale): String =
    if (bytes < 1024 * 1024 * 95 / 100) "<1 MB" else "${megabytes(bytes, bytes < 10L * 1024 * 1024, locale)} MB"

internal fun progressPercent(done: Long, total: Long): Int = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)

/** "42%" in English, with the shown language's digits, spacing and percent sign. */
internal fun formatPercent(percent: Int, locale: Locale): String =
    NumberFormat.getPercentInstance(locale).apply {
        minimumFractionDigits = 0
        maximumFractionDigits = 0
        roundingMode = RoundingMode.HALF_UP
    }.format(percent / 100.0)

/** "13 of 31 MB": the figures alone, for a hero whose checklist already shows the percent on the download step. [of] is "{0} of {1}" in the phone's language. */
internal fun progressSizeLine(done: Long, total: Long, of: String = "{0} of {1}", locale: Locale): String =
    of.replace("{0}", megabytes(done, total < 10L * 1024 * 1024, locale)).replace("{1}", formatSize(total, locale))

/** "42% · 13 of 31 MB" */
internal fun progressLine(done: Long, total: Long, of: String = "{0} of {1}", locale: Locale): String =
    joinDots(formatPercent(progressPercent(done, total), locale), progressSizeLine(done, total, of, locale))

/** 279: an update tap starts once Hermes has answered or is known to be out of reach; a cold start says connected before that. */
internal fun updateTapReady(ui: dev.hermes.android.AppState) = !ui.loading && !ui.restoringSession && (!ui.connected || ui.bootstrap.length() > 0)
