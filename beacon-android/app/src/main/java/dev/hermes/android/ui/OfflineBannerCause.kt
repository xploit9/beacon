package dev.hermes.android.ui

import androidx.compose.runtime.compositionLocalOf
import dev.hermes.android.data.ReachNetwork
import dev.hermes.android.data.localNetworkHost
import dev.hermes.android.data.tailnetOrigin
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** A bar about Hermes stands on screen (signed out, no internet or Hermes not reachable): a line that would say the same stays quiet. */
internal val LocalOfflineBannerShown = compositionLocalOf { false }

internal enum class OfflineBannerCause {
    SignedOut,
    Reconnecting,
    Nearby,
    RefusedTailnet,
    TailscaleStuck,
    TailscaleOff,
    NoInternet,
    CannotReach,
    SavedOffline,
}

internal fun offlineBannerCause(
    origin: String,
    network: ReachNetwork,
    loading: Boolean,
    connected: Boolean,
    cantReach: Boolean,
    coldStall: Boolean,
    nearbyLine: String?,
    tailscaleStuck: Boolean,
    refusedTailnet: Boolean = false,
    signedOut: Boolean = false,
    slow: Boolean = false,
): OfflineBannerCause = when {
    // One fault, one bar: signed out is why nothing loads.
    signedOut -> OfflineBannerCause.SignedOut
    loading || connected && !cantReach -> OfflineBannerCause.Reconnecting
    nearbyLine != null -> OfflineBannerCause.Nearby
    refusedTailnet -> OfflineBannerCause.RefusedTailnet
    // With no network at all (airplane mode), Tailscale is not the thing to fix first (row 54).
    !network.internetValidated && !network.unconfirmed -> OfflineBannerCause.NoInternet
    tailscaleStuck -> OfflineBannerCause.TailscaleStuck
    tailnetOrigin(origin) && !network.vpn -> OfflineBannerCause.TailscaleOff
    // A network without confirmed internet may still carry a Hermes at home.
    !network.internetValidated && origin.toHttpUrlOrNull()?.host?.let(::localNetworkHost) != true -> OfflineBannerCause.NoInternet
    cantReach || coldStall -> OfflineBannerCause.CannotReach
    slow -> OfflineBannerCause.Reconnecting
    else -> OfflineBannerCause.SavedOffline
}
