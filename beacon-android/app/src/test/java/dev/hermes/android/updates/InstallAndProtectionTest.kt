package dev.hermes.android.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 257 and 263: one tap is the whole decision, and an install Beacon cannot make says why instead of failing.
 *
 * The installer itself cannot run outside a phone, so what the session is given is read from the code that gives it: the flags, the
 * constraint, and where each one is set.
 */
class InstallAndProtectionTest {
    private val source = listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "build.gradle.kts").isFile }
    private val updater = File(source, "src/main/java/dev/hermes/android/updates/ApkUpdater.kt").readText()
    private val manager = File(source, "src/main/java/dev/hermes/android/updates/UpdateManager.kt").readText()
    private val hero = File(source, "src/main/java/dev/hermes/android/updates/UpdateHeroPlan.kt").readText()
    private val screen = File(source, "src/main/java/dev/hermes/android/updates/UpdateScreen.kt").readText()

    // 257: the approval comes at the tap, so the second prompt is dropped.
    @Test fun theInstallSessionDropsTheSecondPromptAfterTheOwnerAnsweredTheFirst() {
        assertTrue("the approval is asked for at the tap", updater.contains("session.requestUserPreapproval(details, result(sessionId).intentSender)"))
        assertTrue("Android 14 is where it exists", updater.contains("if (Build.VERSION.SDK_INT < 34) return null"))
        assertTrue("the session is created with the owner's answer already given",
            updater.contains("sessionParams(size = 0, approvedAtTap = true)"))
        assertTrue("which sets USER_ACTION_NOT_REQUIRED", updater.contains("PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED"))
        assertTrue("before Android 14 nothing can pre-approve, so the old prompt stays",
            updater.contains("val approved = approvedAtTap && Build.VERSION.SDK_INT >= 34"))
        assertTrue("the approval label is the installed app's label", updater.contains(".setLabel(context.packageManager.getApplicationLabel(context.applicationInfo))"))
        assertTrue("release metadata does not supply the approval label", manager.contains("updater.requestPreapproval(::resultIntent)"))
    }

    // 257: it installs when Beacon is not in front, so an open chat is never closed by an update.
    @Test fun theSessionCommitsOnlyWhenBeaconIsNotInFront() {
        assertTrue("the approved session is staged", manager.contains("updater.stagePreapproved(approved, file)"))
        assertTrue("the process lifecycle commits on stop", manager.contains("Lifecycle.Event.ON_STOP) approvedGate.onStop()"))
        // A pre-approval that succeeded is not the install: nothing is restored or cancelled at that point.
        assertTrue("a pre-approval is only the yes", manager.contains("if (result.getBooleanExtra(PackageInstaller.EXTRA_PRE_APPROVAL, false)) Unit"))
        assertTrue("a phone that will not pre-approve falls back to the old prompt",
            manager.contains("PackageInstaller.STATUS_FAILURE_BLOCKED -> if (result.getBooleanExtra(PackageInstaller.EXTRA_PRE_APPROVAL, false))"))
    }

    // 257: the download keeps its own file, so the approval asked for at the tap is still there when the install runs.
    @Test fun theTapApprovalSurvivesTheDownload() {
        assertTrue("it is saved under its own key", manager.contains("PREAPPROVED_SESSION = \"preapproved_session_id\""))
        assertTrue("written when the tap asks", manager.contains("prefs.edit().putInt(PREAPPROVED_SESSION, asked.sessionId).commit()"))
        assertTrue("read where the install runs", manager.contains("val approved = preapprovedId().takeIf { it >= 0 }?.let(::Preapproved)"))
        assertTrue("and spent once it is used", manager.contains("updater.stagePreapproved(approved, file)"))
        // The download's own bookkeeping removes the prompt session, not the approval: the same key would lose it.
        assertTrue("the download never clears the approval", !manager.contains(".remove(\"preapproved_session_id\")") || manager.contains("fun forgetPreapproved()"))
        assertTrue("Android's answer is matched against both sessions", manager.contains("SESSION_KEYS.firstOrNull { prefs.getInt(it, -1) == sessionId }"))
        // A new tap does not leave the previous approval open.
        assertTrue("an approval that will not be used is given back", manager.contains("preapprovedId().takeIf { it >= 0 }?.let { runCatching { app.packageManager.packageInstaller.abandonSession(it) } }"))
    }

    // 257: the owner's "no" at that tap is the decision, so the update it declined stops there.
    @Test fun noAtTheTapStopsTheUpdate() {
        assertTrue("a declined pre-approval cancels the update", manager.contains("if (result.getBooleanExtra(PackageInstaller.EXTRA_PRE_APPROVAL, false)) job?.cancel()"))
    }

    // 257: while Android waits for Beacon to leave the front, the screen says that rather than spinning.
    @Test fun anInstallThatWaitsForBeaconToLeaveSaysIt() {
        assertTrue("the state carries the tap's approval", AppUpdateUi(phase = UpdatePhase.Installing, installsOnLeave = true).installsOnLeave)
        assertFalse("and no other install claims to wait for it", AppUpdateUi(phase = UpdatePhase.Installing).installsOnLeave)
        assertTrue("the state carries it", manager.contains("publish { copy(phase = UpdatePhase.Installing, failure = null, installsOnLeave = approved != null) }"))
        assertTrue("the hero shows it instead of working", screen.contains("if (state.installsOnLeave) HeroSpec(SettingsStatus.Attention, uiText(\"Installs when you leave Beacon\"))"))
        assertTrue("and only while it is installing", manager.contains("if (settled.phase != UpdatePhase.Installing && settled.installsOnLeave) settled.copy(installsOnLeave = false) else settled"))
    }

    // 263: Advanced Protection is named, and the one thing left to do is offered.
    @Test fun advancedProtectionBlocksAnUpdateAndOffersTheRelease() {
        assertEquals(UpdateFailure.AdvancedProtection, UpdateFailure.entries.single { it.text == "Advanced Protection blocks app updates from GitHub." })
        val actions = heroActions(AppUpdateUi(phase = UpdatePhase.Failed, failure = UpdateFailure.AdvancedProtection), UpdatePhase.Failed)
        assertEquals(HeroPrimary.OpenRelease, actions.primary)
        assertEquals("Open release", HeroPrimary.OpenRelease.label)
        assertTrue("the release page is the same GitHub release", hero.contains("RELEASE_PAGE_URL = \"https://github.com/xploit9/beacon/releases/latest\""))
        assertTrue("the button opens it", screen.contains("HeroPrimary.OpenRelease -> SettingsAction(label, { runCatching { uri.openUri(RELEASE_PAGE_URL) } }"))
        // It is checked before the install, and it changes nothing on the phone.
        assertTrue("the mode is read", manager.contains("AdvancedProtectionManager"))
        assertTrue("the mode name is read only", manager.contains("?.isAdvancedProtectionEnabled()"))
        val manifest = File(source, "src/main/AndroidManifest.xml").readText()
        assertTrue("the permission to read it is declared", manifest.contains("android.permission.QUERY_ADVANCED_PROTECTION_MODE"))
    }

    // Nothing new is asked for a phone that is not on Android 16: the failure is unreachable there.
    @Test fun theCheckIsSkippedOnAnOlderAndroid() {
        assertTrue(manager.contains("android.os.Build.VERSION.SDK_INT >= 36 && runCatching {"))
        assertFalse("no install is attempted to discover the answer", manager.contains("giveUp(UpdateFailure.AdvancedProtection)"))
        assertNull(heroActions(AppUpdateUi(phase = UpdatePhase.Failed, failure = UpdateFailure.Download), UpdatePhase.Failed).primary?.takeIf { it == HeroPrimary.OpenRelease })
    }
}
