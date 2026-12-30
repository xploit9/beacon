package dev.hermes.android.updates

import android.app.ActivityManager.RunningAppProcessInfo
import dev.hermes.android.core.Release
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class UpdatePolicyTest {
    private val signer = "a".repeat(64)
    private val sha = "b".repeat(64)
    private val release = Release(22, "0.4.1", "dev.hermes.android", "https://github.com/xploit9/beacon/releases/download/v0.4.1/Beacon-0.4.1.apk", sha, 1024, signer, "0.4.1", "Faster updates", "2026-10-24T09:00:00Z")
    private fun candidate(value: Release = release, installed: Long = 2): Release? = newerRelease(value, "dev.hermes.android", installed, signer)
    private fun rejected(value: Release, installed: Long = 2) {
        try { candidate(value, installed); fail("Untrusted release accepted") } catch (_: IllegalArgumentException) { }
    }
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private fun source(path: String) = File(module(), path).readText().replace("\r\n", "\n")

    @Test fun newerOrInstalledOrOlder() {
        assertEquals(release, candidate())
        assertNull(candidate(installed = 22))
        assertNull(candidate(installed = 23))
    }

    @Test fun installedVersionDoesNotHideUntrustedMetadata() {
        rejected(release.copy(packageName = "another.app"), 22)
        rejected(release.copy(signer = "c".repeat(64)), 22)
        rejected(release.copy(sha = "bad"), 22)
        rejected(release.copy(size = 0), 22)
        rejected(release.copy(pluginVersion = "1.2"), 22)
        rejected(release.copy(url = ""), 22)
        rejected(release.copy(version = 0), 22)
        rejected(release.copy(name = ""), 22)
        rejected(release.copy(name = "rc3\nmisleading"), 22)
        rejected(release.copy(name = "0.4.1‮hidden"), 22)
        rejected(release.copy(name = "0.4.1\u007f"), 22)
    }

    @Test fun signedCandidateKeepsAllTrustBoundaries() {
        rejected(release.copy(packageName = "another.app"))
        rejected(release.copy(signer = "c".repeat(64)))
        rejected(release.copy(size = 256L * 1024 * 1024 + 1))
        rejected(release.copy(pluginVersion = "one.two.three"))
    }

    @Test fun aPublishedVersionKeepsItsBytes() {
        assertFalse(sameCodeDifferentBytes(0, "", release))
        assertFalse(sameCodeDifferentBytes(22, sha, release))
        assertFalse(sameCodeDifferentBytes(22, sha.uppercase(), release))
        assertTrue(sameCodeDifferentBytes(22, "c".repeat(64), release))
        // Another version code is a different release, whatever it hashes to.
        assertFalse(sameCodeDifferentBytes(21, "c".repeat(64), release))
        assertFalse(sameCodeDifferentBytes(23, "c".repeat(64), release))
    }

    @Test fun aReleaseOlderThanOneAlreadySeenIsNotOffered() {
        assertFalse(olderThanSeen(0, release))
        assertFalse(olderThanSeen(22, release))
        assertFalse(olderThanSeen(21, release))
        // A newer one was published and withdrawn: this older version could carry bytes that were never published.
        assertTrue(olderThanSeen(23, release))
    }

    @Test fun releasesSurviveTheirPhoneLocalCopy() {
        assertEquals(release, Release.decode(release.encode()))
        assertNull(Release.decode(null))
        assertNull(Release.decode("{}"))
        assertNull(Release.decode("not json"))
    }

    @Test fun checksRunEverySixHoursAndFailedAttemptsWaitFifteenMinutes() {
        val hour = 60 * 60_000L
        assertTrue(updateCheckDue(0, 1, false))
        assertFalse(updateCheckDue(1_000, 1_000 + 6 * hour - 1, false))
        assertTrue(updateCheckDue(1_000, 1_000 + 6 * hour, false))
        assertTrue(updateCheckDue(2_000, 1_000, false)) // the clock went backwards
        assertTrue(updateCheckDue(1_000, 2_000, true)) // a manual check is always due
        // The last check is old, but an attempt just failed: not again for 15 minutes.
        val now = 10 * hour
        assertFalse(updateCheckDue(1_000, now, false, lastAttempt = now - 14 * 60_000L))
        assertTrue(updateCheckDue(1_000, now, false, lastAttempt = now - 15 * 60_000L))
        assertTrue(updateCheckDue(1_000, now, true, lastAttempt = now))
    }

    @Test fun keepConnectedDoesNotShortenTheSixHourSchedule() {
        val minute = 60_000L
        val hour = 60 * minute
        assertEquals(6 * hour, checkWindow(offered = false, onUpdateScreen = false))
        assertEquals(6 * hour, checkWindow(offered = true, onUpdateScreen = false))
        assertEquals(30 * minute, checkWindow(offered = true, onUpdateScreen = true))
        val window = checkWindow(offered = false, onUpdateScreen = false)
        // Keep connected asks every minute; the 6-hour window leaves the phone's own GitHub check to the periodic job. Hermes' app_update
        // notice is what reaches the phone when a release is published.
        assertFalse(updateCheckDue(1_000, 1_000 + 5 * minute - 1, false, window = window))
        assertFalse(updateCheckDue(1_000, 1_000 + 5 * minute, false, window = window))
        assertTrue(updateCheckDue(1_000, 1_000 + 6 * hour, false, window = window))
        assertFalse(updateCheckDue(1_000, 1_000 + 6 * hour, false, lastAttempt = 1_000 + 6 * hour - 14 * minute, window = window))
        assertFalse(updateCheckDue(1_000, 1_000 + 5 * minute, false, window = checkWindow(false, false)))
    }

    @Test fun thePhoneNoLongerRunsItsOwnFiveMinuteCheckWhileConnected() {
        val policy = source("src/main/java/dev/hermes/android/updates/UpdatePolicy.kt")
        val manager = source("src/main/java/dev/hermes/android/updates/UpdateManager.kt")
        assertFalse("the live 5-minute window is gone", policy.contains("UPDATE_LIVE_REFRESH_MS"))
        assertFalse("nothing derives a window from Keep connected", policy.contains("keepConnectedLive"))
        assertFalse("the manager no longer reads Keep connected's state", manager.contains("keepConnectedOn") || manager.contains("keepConnectedLive"))
        assertFalse("the manager no longer imports the service", manager.contains("push.KeepConnectedService"))
    }

    @Test fun theUpdateNoticePopsUpUnlessTheOwnerHadTurnedUpdatesOff() {
        assertEquals(android.app.NotificationManager.IMPORTANCE_HIGH, updateChannelImportance(null))
        assertEquals(android.app.NotificationManager.IMPORTANCE_HIGH, updateChannelImportance(android.app.NotificationManager.IMPORTANCE_DEFAULT))
        assertEquals(android.app.NotificationManager.IMPORTANCE_HIGH, updateChannelImportance(android.app.NotificationManager.IMPORTANCE_LOW))
        assertEquals(android.app.NotificationManager.IMPORTANCE_NONE, updateChannelImportance(android.app.NotificationManager.IMPORTANCE_NONE))
    }

    @Test fun oneNotificationPerVersion() {
        assertTrue(updateNotificationDue(3, 0))
        assertFalse(updateNotificationDue(3, 3))
        assertFalse(updateNotificationDue(2, 3))
        assertTrue(updateNotificationDue(4, 3))
    }

    @Test fun externalIntentCannotSupplyUrlIdentityOrCredentials() {
        assertTrue(validUpdateToken("a".repeat(32)))
        listOf("", "a".repeat(31), "a".repeat(33), "A".repeat(32), "https://hermes.test/update", "owner-a", "cookie=secret").forEach { assertFalse(validUpdateToken(it)) }
    }

    @Test fun onlyAVisibleBeaconCountsAsOnScreen() {
        assertTrue(beaconVisible(RunningAppProcessInfo.IMPORTANCE_FOREGROUND))
        assertTrue(beaconVisible(RunningAppProcessInfo.IMPORTANCE_VISIBLE))
        // Keep connected's foreground service alone is not on screen.
        assertFalse(beaconVisible(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE))
        assertFalse(beaconVisible(RunningAppProcessInfo.IMPORTANCE_CACHED))
    }

    @Test fun pluginVersionsCompareAsPlainTriples() {
        assertTrue(olderVersion("1.1.1", "1.1.2"))
        assertTrue(olderVersion("1.9.9", "1.10.0"))
        assertTrue(olderVersion("0.9.9", "1.0.0"))
        assertFalse(olderVersion("1.1.2", "1.1.2"))
        assertFalse(olderVersion("1.1.3", "1.1.2"))
        // Anything else is never "older", so an odd version is never offered.
        listOf("", "1.1", "1.1.x", "01.1.1", "1.1.1-rc1", "v1.1.1").forEach {
            assertFalse(olderVersion(it, "9.9.9")); assertFalse(olderVersion("1.0.0", it))
        }
    }

    @Test fun anUnsignedReleaseSaysSoAndTryAgainAsksGitHubAgain() {
        // 279: a release the key did not sign is refused before anything is downloaded, so nothing was replaced on the phone.
        assertEquals("This release isn't signed by Beacon's key.", UpdateFailure.NotSigned.text)
        assertTrue(UpdateFailureStrings.contains(UpdateFailure.NotSigned.text))
        assertTrue("Try again asks GitHub again rather than repeating a download", UpdateFailure.NotSigned.retriesCheck)
        assertEquals(HeroPrimary.RetryFailed, heroActions(AppUpdateUi(phase = UpdatePhase.Failed, failure = UpdateFailure.NotSigned), UpdatePhase.Failed).primary)
        // A check's own signature refusal is this failure, not the download one that would send the owner looking at their connection.
        val manager = source("src/main/java/dev/hermes/android/updates/UpdateManager.kt")
        assertTrue("checkFailure maps a signature refusal to NotSigned", manager.contains("UpdateException.Kind.Signature) return UpdateFailure.NotSigned"))
    }

    @Test fun sizesAndProgressReadAtAGlance() {
        val mb = 1024L * 1024
        assertEquals("31 MB", formatSize(31 * mb + 200_000, java.util.Locale.ROOT))
        assertEquals("4.2 MB", formatSize(4 * mb + 200_000, java.util.Locale.ROOT))
        assertEquals("<1 MB", formatSize(900_000, java.util.Locale.ROOT))
        assertEquals("41% · 13 of 31 MB", progressLine(13 * mb, 31 * mb, locale = java.util.Locale.ROOT))
        assertEquals("50% · 2.0 of 4.0 MB", progressLine(2 * mb, 4 * mb, locale = java.util.Locale.ROOT))
        assertEquals(0, progressPercent(5, 0))
        assertEquals(100, progressPercent(11, 10))
    }

    /** 279 (Must A): a tap on the notice before Hermes has answered would find no plugin answer and stop at "no Hermes". */
    @Test fun anUpdateTapWaitsForHermesOnAColdStart() {
        val answered = org.json.JSONObject().put("optional_features", org.json.JSONObject())
        val state = dev.hermes.android.AppState(origin = "https://example.com", authenticated = true, loading = false, restoringSession = false)
        assertFalse("Beacon is still starting", updateTapReady(state.copy(restoringSession = true, connected = true, bootstrap = answered)))
        assertFalse("connected, but Hermes has not answered yet", updateTapReady(state.copy(connected = true)))
        assertTrue("Hermes answered", updateTapReady(state.copy(connected = true, bootstrap = answered)))
        assertTrue("out of reach, so the page says it", updateTapReady(state.copy(connected = false)))
    }
}
