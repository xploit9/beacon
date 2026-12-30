package dev.hermes.android

import dev.hermes.android.data.eraseAfterSignOut
import dev.hermes.android.data.finishErase
import dev.hermes.android.data.markErase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ErasePhoneSettingsTest {
    private val module = listOf(File("."), File("app"), File("beacon-android/app"))
        .first { File(it, "src/main/assets/native-locales.json").isFile }
    private fun source(name: String) = File(module, "src/main/java/dev/hermes/android/$name").readText()

    @Test fun leavingSetupDoesNotCancelTheConfirmedErase() {
        val logout = source("BeaconViewModel.kt").substringAfter("fun logout(erase: Boolean")
            .substringBefore("internal fun finishLapsedSignIn")
        assertTrue("the erase runs in the application lifetime", "if (erase) app.phoneEraseScope else viewModelScope" in logout)
    }

    @Test fun eraseUsesThePlatformFullStorageWipeAfterBoundedRevocation() {
        val logout = source("BeaconViewModel.kt").substringAfter("fun logout(erase: Boolean")
            .substringBefore("internal fun finishLapsedSignIn")
        val completion = logout.substringAfter("if (erase) {", missingDelimiterValue = "")
        assertTrue("the confirmed exit passes its revocation job to the bounded erase", "eraseAfterSignOut(revoking" in completion)
        assertTrue("the platform wipes the package's preferences and voice storage", "}, app.wipeOwnData)" in completion &&
            "wipeOwnData: () -> Boolean = { getSystemService(android.app.ActivityManager::class.java)?.clearApplicationUserData()" in source("BeaconApplication.kt"))
        assertTrue("sign-out alone never calls the full wipe", "eraseAfterSignOut(" !in logout.substringBefore("if (erase) {"))
    }

    /** Ended while it waits for Hermes, the erase is finished by whatever starts Beacon next, before anything is opened. */
    @Test fun anEraseThatWasCutOffIsFinishedAtTheNextStart() {
        val folder = java.nio.file.Files.createTempDirectory("erase-start").toFile()
        val mark = File(folder, "mark")
        var wipes = 0
        try {
            finishErase(mark) { wipes++; true }
            assertEquals("an ordinary start wipes nothing", 0, wipes)
            markErase(mark)
            finishErase(mark) { wipes++; false }
            finishErase(mark) { wipes++; error("Synthetic: Android refused") }
            assertEquals(2, wipes)
            assertTrue("refused, it stays for the next start", mark.isFile)
        } finally { folder.deleteRecursively() }

        val logout = source("BeaconViewModel.kt").substringAfter("fun logout(erase: Boolean")
        assertTrue("the mark is on the disk before the sign-in goes",
            logout.indexOf("dev.hermes.android.data.markErase(app.eraseMark)") in 0 until logout.indexOf("retireIfUnchanged("))
        assertTrue("an erase that is given up takes its mark along",
            "app.eraseMark.delete()" in logout.substringAfter("private fun eraseNotDone(").substringBefore("val message"))
        val attach = source("BeaconApplication.kt").substringAfter("override fun attachBaseContext(").substringBefore("\n    }")
        assertEquals("nothing but the wipe runs that early", listOf("super.attachBaseContext(base)", "dev.hermes.android.data.finishErase(eraseMark, wipeOwnData)"),
            attach.lines().drop(1).map(String::trim).filter(String::isNotEmpty))
    }

    @Test fun confirmationExplainsTheWipeAndClosingBeacon() {
        val screen = source("ui/MoreScreen.kt")
        val warning = "Everything Beacon keeps on this phone goes, and Beacon closes. It can't be undone."
        assertTrue("the erase choice opens the confirmation", "eraseAsk -> ErasePhoneConfirm(" in screen)
        assertTrue("the confirmation describes the full erase and the immediate close",
            "uiText(\"$warning\")" in screen.substringAfter("internal fun ErasePhoneConfirm(").substringBefore("App updates"))
        val catalogs = JSONObject(File(module, "src/main/assets/native-locales.json").readText())
        for (language in catalogs.keys()) {
            val locale = catalogs.getJSONObject(language)
            assertTrue("$language provides the erase warning", locale.getString(warning.lowercase()).isNotBlank())
            assertTrue("$language explains the failure recovery", locale.getString(
                "couldn't erase this phone. clear beacon's storage in android settings.",
            ).isNotBlank())
        }
    }

    @Test fun fullWipeClearsVoiceKeysNamesAndPreferencesAfterRevocation() = runTest {
        val packageData = mutableMapOf(
            "voice key" to "fixture", "owner name" to "Owner", "assistant name" to "Assistant",
            "preferences" to "dark", "old account chats" to "fixture",
        )
        var revoked = false
        val revoking = launch { delay(50); revoked = true }

        assertTrue(eraseAfterSignOut(revoking, isCurrent = { true }) {
            assertTrue("the revocation completed before the platform wipes storage", revoked)
            packageData.clear()
            true
        })
        assertTrue(packageData.isEmpty())
    }

    @Test fun closingTheScreenWhileRevocationWaitsStillWipes() = runTest {
        val viewModelRevocation = backgroundScope.launch { awaitCancellation() }
        val erase = async { eraseAfterSignOut(viewModelRevocation, isCurrent = { true }, wipe = { true }) }
        runCurrent()
        assertFalse("the erase is waiting for revocation", erase.isCompleted)
        viewModelRevocation.cancel()
        assertTrue(erase.await())
    }

    @Test fun anUnreachableServerCannotBlockLocalErase() = runTest {
        val revoking = backgroundScope.launch { awaitCancellation() }
        assertTrue(eraseAfterSignOut(revoking, isCurrent = { true }, wipe = { true }))
        assertEquals(5_000L, currentTime)
    }

    @Test fun aChangedAccountOrPlatformRefusalCannotReportSuccess() = runTest {
        var attempted = false
        assertFalse(eraseAfterSignOut(null, isCurrent = { false }) { attempted = true; true })
        assertFalse("a changed account never reaches the platform wipe", attempted)
        assertFalse(eraseAfterSignOut(null, isCurrent = { true }, wipe = { false }))
    }
}
