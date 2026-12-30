package dev.hermes.android.ui.terminal

import android.hardware.biometrics.BiometricManager
import dev.hermes.android.core.Scope
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.validNativeBearerToken

internal const val HOST_TERMINAL_TICKET_PATH = "/api/plugins/beacon/mobile/host-terminal/ticket"
internal const val HOST_TERMINAL_SOCKET_PATH = "/api/plugins/beacon/host-terminal/ws"
internal const val HOST_TERMINAL_PROTOCOL = "beacon-host-terminal-v1"
internal const val HOST_TERMINAL_TICKET_PREFIX = "beacon-ticket."
internal const val HOST_TERMINAL_UNSUPPORTED_DETAIL = "Webapp host-terminal tickets are unavailable on this surface"

internal val TERMINAL_STRONG_AUTHENTICATORS =
    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL

internal enum class TerminalUnlockMode { StrongPrompt, DeviceCredential, Refused }

internal fun terminalUnlockMode(deviceSecure: Boolean, apiLevel: Int): TerminalUnlockMode = when {
    !deviceSecure -> TerminalUnlockMode.Refused
    apiLevel >= 30 -> TerminalUnlockMode.StrongPrompt
    else -> TerminalUnlockMode.DeviceCredential
}

internal data class HostTerminalAccount(val origin: String, val owner: String, val profile: String, val provider: String)

internal fun hostTerminalAccount(auth: AuthContext?, scope: Scope?, signedIn: Boolean): HostTerminalAccount? {
    if (!signedIn || auth == null || scope == null) return null
    if (auth.backend != "hermes-dashboard" || auth.loopbackSession != null) return null
    val provider = auth.nativeProvider
    val bearer = auth.bearer ?: return null
    if (provider.isBlank() || auth.origin.isBlank() || auth.owner.isBlank() || auth.owner == "local" || auth.profile.isBlank()) return null
    if (scope.origin != auth.origin || scope.owner != auth.owner || scope.profile != auth.profile || scope.nativeProvider != provider) return null
    if (bearer.origin != auth.origin || bearer.owner != auth.owner || bearer.profile != auth.profile || bearer.provider != provider) return null
    if (!validNativeBearerToken(bearer.accessToken)) return null
    return HostTerminalAccount(auth.origin, auth.owner, auth.profile, provider)
}
