package dev.hermes.android.data

/**
 * 262: Android 17's nearby-devices permission. Reaching a Hermes on the owner's own Wi-Fi needs `ACCESS_LOCAL_NETWORK` once Beacon
 * targets that release; until now a missing grant would only look like a connection that times out. A tailnet address is a VPN
 * address, so the permission never covers it and is never asked for one.
 *
 * https://developer.android.com/privacy-and-security/local-network-permission
 */
internal const val LOCAL_NETWORK_TIMEOUT_ERROR = "Allow nearby devices to reach Hermes on this Wi-Fi."

/** The permission's name as the platform spells it: it exists from Android 17 and the app compiles against an older SDK. */
internal const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

/**
 * True for an address the phone's own network reaches without leaving it: RFC 1918 IPv4, link-local IPv4, unique-local or
 * link-local IPv6, a `.local` (mDNS) name, or the phone's own loopback. A tailnet address (100.64.0.0/10) is deliberately not local:
 * it is a VPN route, and Android's permission excludes VPN traffic.
 */
internal fun localNetworkHost(host: String): Boolean {
    val name = host.trim().trimEnd('.').lowercase().removePrefix("[").removeSuffix("]")
    if (name.isEmpty()) return false
    if (name == "localhost" || name.endsWith(".local") || name.endsWith(".localdomain")) return true
    if (tailnetHost(name)) return false
    val octets = name.split('.').takeIf { it.size == 4 }?.map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && part == it.toString() } ?: return false }
    if (octets != null) return when {
        octets[0] == 127 -> true                       // the phone itself
        octets[0] == 10 -> true                        // 10.0.0.0/8
        octets[0] == 192 && octets[1] == 168 -> true   // 192.168.0.0/16
        octets[0] == 172 && octets[1] in 16..31 -> true // 172.16.0.0/12
        octets[0] == 169 && octets[1] == 254 -> true   // 169.254.0.0/16
        else -> false
    }
    val groups = name.split(':').takeIf { it.size >= 3 } ?: return false
    val first = groups.first().let { runCatching { it.toInt(16) }.getOrNull() } ?: return false
    // fc00::/7 unique local, fe80::/10 link-local.
    return (first and 0xfe00) == 0xfc00 || (first and 0xffc0) == 0xfe80
}

/**
 * What a Hermes that timed out on a local address reads. Null when the address is not on the phone's network, when the grant is
 * already there, and when nothing timed out: in those cases the timeout really is the connection and the usual line is right.
 */
internal fun localNetworkTimeoutLine(host: String, timedOut: Boolean, granted: Boolean): String? =
    LOCAL_NETWORK_TIMEOUT_ERROR.takeIf { timedOut && !granted && localNetworkHost(host) }

/**
 * What the reach banner asks before it blames the connection. Device tests replace both, as they do for [TailscaleHint]: the
 * emulator's fixture host is no LAN address and this Android has no such permission.
 */
internal object LocalNetworkHint {
    /** Whether this phone would refuse a local address for want of the grant. False below Android 17, where there is nothing to grant. */
    @Volatile var missing: (android.content.Context) -> Boolean = { context ->
        runCatching {
            android.os.Build.VERSION.SDK_INT >= 37 && context.applicationInfo.targetSdkVersion >= 37 &&
                context.checkSelfPermission(ACCESS_LOCAL_NETWORK) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }
    /** The line to show instead of "check your connection", or null. */
    val line: (String, Boolean, Boolean) -> String? = ::localNetworkTimeoutLine
}
