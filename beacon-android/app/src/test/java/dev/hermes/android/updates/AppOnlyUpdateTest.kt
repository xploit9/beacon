package dev.hermes.android.updates

import dev.hermes.android.core.Release
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 172, owner 14 Dec 2026: with Hermes out of reach the plugin step was skipped and the app installed alone, so a newer app
 * talked to an older plugin. Nothing installs now until the owner says to update the app only, which is the quiet second
 * choice beside Try again.
 *
 * 279, owner 22 Dec 2026: what the return from Android's install page does is one saved string read by one rule. The rule is
 * [afterPermission], and its tests are here rather than tests on the source text that wrote it.
 */
class AppOnlyUpdateTest {
    private fun release() = Release(version = 157, name = "1.2.11", packageName = "dev.hermes.android", url = "https://example.com/beacon.apk",
        sha = "0".repeat(64), size = 1024, signer = "0".repeat(64), pluginVersion = "1.2.11", published = "2026-12-14T00:00:00Z", commit = "a".repeat(40))

    @Test fun theUpdateSaysWhatToDoInsteadOfInstallingTheAppAlone() {
        assertEquals("Connect to Hermes to update both.", UpdateFailure.NoHermes.text)
        assertTrue(UpdateFailureStrings.contains(UpdateFailure.NoHermes.text))
        assertEquals("Update the app only", HeroSecondary.AppOnly.label)
        assertTrue(HeroActionStrings.contains(HeroSecondary.AppOnly.label))
    }

    @Test fun theFailureOffersTryAgainAndUpdateTheAppOnly() {
        val failed = AppUpdateUi(phase = UpdatePhase.Failed, failure = UpdateFailure.NoHermes, latest = release())
        assertEquals(HeroPrimary.RetryFailed, heroActions(failed, UpdatePhase.Failed).primary)
        assertEquals(HeroSecondary.AppOnly, heroActions(failed, UpdatePhase.Failed).secondary)
        // Any other failure keeps the single Try again: no second way past the plugin.
        val other = AppUpdateUi(phase = UpdatePhase.Failed, failure = UpdateFailure.Download, latest = release())
        assertEquals(null, heroActions(other, UpdatePhase.Failed).secondary)
    }

    /** A return that has nothing to continue is a plain visit: no saved decision, or Android still refusing installs. */
    @Test fun aReturnWithNoDecisionOrWithoutThePermissionStartsNothing() {
        assertEquals(AfterPermission.Nothing, afterPermission(saved = null, canInstall = true, account = "hermes:demo"))
        assertEquals(AfterPermission.Nothing, afterPermission(saved = null, canInstall = false, account = null))
        assertEquals(AfterPermission.Nothing, afterPermission(saved = APP_ONLY, canInstall = false, account = "hermes:demo"))
        assertEquals(AfterPermission.Nothing, afterPermission(saved = "hermes:demo", canInstall = false, account = "hermes:demo"))
    }

    /** Given the permission, the tap that asked for the app alone installs the app alone: the plugin was never part of it. */
    @Test fun anAppOnlyTapInstallsTheAppAlone() {
        assertEquals(AfterPermission.AppOnly, afterPermission(saved = APP_ONLY, canInstall = true, account = null))
        assertEquals(AfterPermission.AppOnly, afterPermission(saved = APP_ONLY, canInstall = true, account = "hermes:demo"))
    }

    /** The tap that was for both continues both, on the account it was for, once that account has answered again. */
    @Test fun theAccountThatAskedIsTheOneThatCarriesOn() {
        assertEquals(AfterPermission.Both, afterPermission(saved = "hermes:demo", canInstall = true, account = "hermes:demo"))
    }

    /** Hermes has not answered yet, or another account is connected: nothing starts, and the page offers Update meanwhile. */
    @Test fun anAccountThatIsNotBackYetWaits() {
        assertEquals(AfterPermission.Wait, afterPermission(saved = "hermes:demo", canInstall = true, account = null))
        assertEquals(AfterPermission.Wait, afterPermission(saved = "hermes:a", canInstall = true, account = "hermes:b"))
    }

    /** Add Beacon and Repair never take a newer Beacon backwards; a debug build is newer than the public release by nature. */
    @Test fun anOlderReleaseIsRefusedExceptInATestBuild() {
        assertTrue(refusesOlderRelease(version = "1.2.10", app = "1.2.11", debug = false))
        assertFalse(refusesOlderRelease(version = "1.2.11", app = "1.2.11", debug = false))
        assertFalse(refusesOlderRelease(version = "1.2.12", app = "1.2.11", debug = false))
        assertFalse(refusesOlderRelease(version = "1.2.10", app = "1.2.11", debug = true))
        // An odd version is never read as older, so a release the app cannot parse is never refused for it.
        assertFalse(refusesOlderRelease(version = "1.2.11-rc1", app = "1.2.11", debug = false))
    }
}
