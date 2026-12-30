package dev.hermes.android.ui.terminal

import android.hardware.biometrics.BiometricManager
import dev.hermes.android.AppState
import dev.hermes.android.isTerminalRoute
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.LoopbackSessionRecord
import dev.hermes.android.data.NativeBearerRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HostTerminalPolicyTest {
    private val origin = "https://hermes.example"

    private fun bearer(provider: String = "portal", owner: String = "owner", profile: String = "work", access: String = "access-token") =
        NativeBearerRecord(access, "refresh-token", Long.MAX_VALUE, origin, owner, profile, provider)

    private fun signedIn(profile: String = "work"): AuthContext {
        val record = bearer(profile = profile)
        return AuthContext(origin, emptyList(), record.owner, record.profile, backend = "hermes-dashboard", bearer = record, nativeProvider = record.provider)
    }

    @Test fun signedInHermesOwnerGetsHostTerminalAccount() {
        val auth = signedIn()
        val account = hostTerminalAccount(auth, auth.scope(), signedIn = true)
        assertEquals(HostTerminalAccount(origin, "owner", "work", "portal"), account)
    }

    @Test fun loopbackUsesAreRefusedBecauseThereIsNoHermesSignIn() {
        val session = LoopbackSessionRecord("local-token", origin, "local", verified = true, persisted = true)
        val auth = AuthContext(origin, emptyList(), "local", "work", backend = "hermes-dashboard", loopbackSession = session, nativeProvider = "loopback")
        assertNull(hostTerminalAccount(auth, auth.scope(), signedIn = true))
    }

    @Test fun signedOutOrMissingClientIsRefused() {
        val auth = signedIn()
        assertNull(hostTerminalAccount(null, auth.scope(), signedIn = true))
        assertNull(hostTerminalAccount(auth, null, signedIn = true))
        assertNull(hostTerminalAccount(auth, auth.scope(), signedIn = false))
    }

    @Test fun anotherAccountProfileOrProviderIsRefused() {
        val auth = signedIn()
        assertNull(hostTerminalAccount(auth, auth.scope().copy(profile = "other"), signedIn = true))
        assertNull(hostTerminalAccount(auth, auth.scope().copy(owner = "someone-else"), signedIn = true))
        assertNull(hostTerminalAccount(auth, auth.scope().copy(nativeProvider = "other"), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(backend = "other"), auth.scope(), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(owner = "local"), auth.scope().copy(owner = "local"), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(owner = ""), auth.scope().copy(owner = ""), signedIn = true))
    }

    @Test fun unverifiedOrMismatchedBearerIsRefused() {
        val auth = signedIn()
        assertNull(hostTerminalAccount(auth.copy(bearer = null), auth.scope(), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(nativeProvider = ""), auth.scope(), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(bearer = bearer(access = "bad token")), auth.scope(), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(bearer = bearer(owner = "other")), auth.scope(), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(bearer = bearer(profile = "other")), auth.scope(), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(bearer = bearer(provider = "other")), auth.scope(), signedIn = true))
        assertNull(hostTerminalAccount(auth.copy(loopbackSession = LoopbackSessionRecord("x", origin, "owner", verified = true)), auth.scope(), signedIn = true))
    }

    @Test fun theShellIsOfferedOnlyWhereThePublicInternetDoesNotAnswer() {
        for (origin in listOf("https://desktop.tail1234.ts.net", "https://100.101.102.103:9119", "https://[fd7a:115c:a1e0::1]", "https://192.168.1.20", "http://10.0.2.2:9139"))
            assertTrue(origin, hostTerminalReachable(origin))
        for (origin in listOf("https://hermes.example.com", "https://8.8.8.8", "https://desktop.tail1234.ts.net.example.com", "https://[2606:4700::1111]", ""))
            assertFalse(origin, hostTerminalReachable(origin))
    }

    @Test fun strictUnlockNeedsStrongBiometricOrDeviceCredentialAndNeverWeakFallback() {
        assertEquals(TerminalUnlockMode.Refused, terminalUnlockMode(deviceSecure = false, apiLevel = 30))
        assertEquals(TerminalUnlockMode.Refused, terminalUnlockMode(deviceSecure = false, apiLevel = 29))
        assertEquals(TerminalUnlockMode.StrongPrompt, terminalUnlockMode(deviceSecure = true, apiLevel = 30))
        assertEquals(TerminalUnlockMode.StrongPrompt, terminalUnlockMode(deviceSecure = true, apiLevel = 36))
        assertEquals(TerminalUnlockMode.DeviceCredential, terminalUnlockMode(deviceSecure = true, apiLevel = 29))
        val strong = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        assertEquals(strong, TERMINAL_STRONG_AUTHENTICATORS)
        assertNotEquals(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL, TERMINAL_STRONG_AUTHENTICATORS)
    }

    @Test fun terminalScreenIsAlwaysASecureWindow() {
        assertTrue(isTerminalRoute(AppState(tab = "More", morePage = "Terminal")))
        assertFalse(isTerminalRoute(AppState(tab = "More", morePage = "Terminal/child")))
        assertFalse(isTerminalRoute(AppState(tab = "Chat", morePage = "Terminal")))
    }

    @Test fun onlyForgotPinUsesStrongAuthenticatorsAndNeverWeakFallback() {
        val source = File(module(), "src/main/java/dev/hermes/android/ui/terminal/HostTerminalUnlock.kt").readText().replace("\r\n", "\n")
        assertTrue(source.contains(".setAllowedAuthenticators(TERMINAL_STRONG_AUTHENTICATORS)"))
        assertTrue(source.contains("createConfirmDeviceCredentialIntent"))
        assertFalse("No weak biometric fallback", source.contains("BIOMETRIC_WEAK"))
        assertFalse("No API 29 prompt that would accept weak biometrics", source.contains("setDeviceCredentialAllowed"))
        assertFalse("Terminal never uses the app-lock helper's fail-open mode", source.contains("askForUnlock"))
    }

    @Test fun shortKeyboardWindowsReserveThreeRowsBeforeGivingSpaceToKeys() {
        for (height in listOf(126f, 160f)) for (text in listOf(1f, 2f)) {
            assertEquals(TerminalRoom.Typing, terminalRoom(height, text, ime = true))
            assertEquals(TerminalRoom.Regular, terminalRoom(height, text, ime = false))
        }
        assertEquals(TerminalRoom.ShellOnly, terminalRoom(110f, 2f, ime = true))
        assertEquals(TerminalRoom.Typing, terminalRoom(110f, 1f, ime = true))
        assertEquals(TerminalRoom.Regular, terminalRoom(300f, 2f, ime = true))
    }

    @Test fun terminalPageInstallsWindowPrivacyAndRouteWiring() {
        val page = File(module(), "src/main/java/dev/hermes/android/ui/terminal/HostTerminalPage.kt").readText().replace("\r\n", "\n")
        assertFalse("The page does not reset the window privacy itself", page.contains("applyBeaconWindowPrivacy"))
        assertFalse("Page disposal never closes the shell", page.contains("controller?.close()"))
        assertFalse("Copied terminal text is not cleared on leave", page.contains("clearPrimaryClip"))
        assertTrue("Terminal page uses the retained controller", page.contains("vm.hostTerminalTabs(client, account)"))
        assertTrue("Terminal page uses the real feature gate", page.contains("HostTerminalGate(featureGate, onUpdate"))
        assertTrue("The gate starts the existing signed-in update path", page.contains("vm.app.updates.startUpdate(client)"))
        assertTrue("The gate opens App updates with the update", page.contains("vm.openAppUpdates()"))
        assertTrue(page.contains("HostTerminalGate(featureGate") && page.contains("TerminalAccess("))
        val activity = File(module(), "src/main/java/dev/hermes/android/BeaconActivity.kt").readText().replace("\r\n", "\n")
        assertTrue("The terminal route is checked once", activity.contains("internal fun isTerminalRoute(ui: AppState)"))
        assertTrue("The terminal route keeps the window secure", activity.contains("applyBeaconWindowPrivacy(this@BeaconActivity, terminalActive || blockScreenshots)"))
        assertTrue("Leaving the app keeps the terminal window secure", activity.contains("applyBeaconWindowPrivacy(this, terminal || LockLeaveStore.blockScreenshots(this))"))
        val webview = File(module(), "src/main/java/dev/hermes/android/ui/terminal/HostTerminalWebView.kt").readText().replace("\r\n", "\n")
        assertTrue("The terminal keyboard never learns input", webview.contains("IME_FLAG_NO_PERSONALIZED_LEARNING"))
        assertTrue("The terminal keyboard uses password-safe input", webview.contains("TYPE_TEXT_VARIATION_PASSWORD"))
        assertTrue("The terminal WebView is private", webview.contains("TerminalWebView(context: Context)"))
        assertTrue("A selection gets one short haptic tick", webview.contains("HapticFeedbackConstants.CLOCK_TICK"))
        val more = File(module(), "src/main/java/dev/hermes/android/ui/MoreScreen.kt").readText().replace("\r\n", "\n")
        assertTrue("Route opens the terminal page", more.contains("page == \"Terminal\" -> HostTerminalPage(vm, ui)"))
        assertTrue("Hub row carries the Terminal glyph", more.contains("\"Terminal\" -> Icons.Rounded.Terminal"))
    }

    @Test fun coveredTerminalTouchesAreRefusedBeforeChildrenAndInsideTheWebView() {
        val folder = File(module(), "src/main/java/dev/hermes/android/ui/terminal")
        val page = File(folder, "HostTerminalPage.kt").readText()
        val web = File(folder, "HostTerminalWebView.kt").readText()
        assertTrue("The entire page guards PIN, tabs and keys", "Column(touchGuard.fillMaxSize()" in page &&
            "DropdownMenuItem(modifier = touchGuard" in page && "ObscuredTouch::isObscured" in page &&
            "PointerEventPass.Initial" in page && "consume()" in page && ">= Build.VERSION_CODES.S) Modifier else" in page)
        assertTrue("The same refusal as the answer cards", "uiText(\"Another app covers this screen.\")" in page)
        assertTrue("WebView refuses obscured touches before Android 12", "< Build.VERSION_CODES.S) view.filterTouchesWhenObscured = true" in web)
    }

    private fun module(): File = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
}
