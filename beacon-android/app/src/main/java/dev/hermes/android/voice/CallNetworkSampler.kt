package dev.hermes.android.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import org.json.JSONObject

/** The phone's networks at one moment, with no name, address or other identifier. */
internal data class CallNetworkState(
    val vpn: Boolean = false,
    val vpnValidated: Boolean = false,
    val wifi: Boolean = false,
    val cellular: Boolean = false,
)

/** One call's network sample: [elapsedMs] from the call's tap, and how many times the state changed since that first sample. */
internal data class CallNetworkSample(val elapsedMs: Long, val changes: Int, val state: CallNetworkState)

/** The diagnostics stage a network sample travels as (CALLS-CONTRACT.md section 5). */
internal const val NETWORK_SAMPLE_STAGE = "network_sample"

internal val NETWORK_SAMPLE_BOOLS = listOf("vpn", "vpn_validated", "wifi", "cellular")
internal val NETWORK_SAMPLE_FIELDS = NETWORK_SAMPLE_BOOLS + "changes"

/** A sample as the call's timeline and start row keep it: only booleans, a change count and elapsed ms. */
internal fun networkStage(sample: CallNetworkSample): JSONObject = JSONObject()
    .put("type", "media_diagnostic")
    .put("stage", NETWORK_SAMPLE_STAGE)
    .put("elapsed_ms", sample.elapsedMs.coerceAtLeast(0))
    .put("vpn", sample.state.vpn)
    .put("vpn_validated", sample.state.vpnValidated)
    .put("wifi", sample.state.wifi)
    .put("cellular", sample.state.cellular)
    .put("changes", sample.changes.coerceAtLeast(0))

/** The next sample: the first is change 0, and only a changed state raises the counter. */
internal fun nextNetworkSample(previous: CallNetworkSample?, state: CallNetworkState, elapsedMs: Long): CallNetworkSample =
    if (previous == null) CallNetworkSample(elapsedMs.coerceAtLeast(0), 0, state)
    else CallNetworkSample(elapsedMs.coerceAtLeast(0), previous.changes + if (state == previous.state) 0 else 1, state)

/** Where a sampler reads the phone's networks and hears about a change. */
internal interface CallNetworkSource {
    fun now(): CallNetworkState
    /** Starts listening; the returned function stops it. Listen only: nothing is requested, bound or changed. */
    fun listen(onChange: () -> Unit): () -> Unit
}

/**
 * Samples a call's networks at its start and on every change the platform reports. It only listens: no network is requested or bound,
 * and nothing the phone routes is altered. The callback runs on the platform's connectivity thread.
 */
internal class CallNetworkSampler(
    private val source: CallNetworkSource,
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    /** The call's tap on [clock]; the first sample is 0 ms from it. */
    private val origin: Long = -1,
    private val onSample: (CallNetworkSample) -> Unit,
) {
    private val lock = Any()
    private var started = false
    /** A sampler belongs to one call: a stopped one never starts again. */
    private var retired = false
    private var originAt = 0L
    private var previous: CallNetworkSample? = null
    private var stopListening: (() -> Unit)? = null

    fun start() {
        synchronized(lock) {
            if (started || retired) return
            started = true
            originAt = if (origin >= 0) origin else clock()
            previous = null
        }
        sample()
        val stop = runCatching { source.listen(::sample) }.getOrNull()
        synchronized(lock) { if (started) stopListening = stop else stop?.invoke() }
    }

    fun stop() {
        val stop = synchronized(lock) { retired = true; started = false; stopListening.also { stopListening = null } }
        stop?.invoke()
    }

    private fun sample() {
        if (!synchronized(lock) { started }) return
        val state = try { source.now() } catch (_: RuntimeException) { return }
        emit(state)
    }

    private fun emit(state: CallNetworkState) {
        val sample = synchronized(lock) {
            if (!started) return
            val next = nextNetworkSample(previous, state, clock() - originAt)
            // A callback that hears the same network twice is not a change.
            if (previous != null && next.changes == previous!!.changes) return
            previous = next
            next
        }
        onSample(sample)
    }
}

/** Reads the phone's networks and listens for their changes; null when the platform has no connectivity service. */
internal fun callNetworkSource(context: Context): CallNetworkSource? =
    context.getSystemService(ConnectivityManager::class.java)?.let(::AndroidCallNetworkSource)

/**
 * 220: a call checks its link as soon as the phone's default network changes (Wi-Fi to 5G), so a socket that died with the old
 * network is found then instead of at the next retry's backoff. At most one check per [minGapMs], so a network that flaps between
 * Wi-Fi and cellular adds one check per 2 s rather than one per callback.
 */
internal class CallNetworkNudge(private val nowMillis: () -> Long, private val minGapMs: Long = CALL_NETWORK_NUDGE_MS) {
    private var lastAt: Long? = null

    @Synchronized fun allow(): Boolean {
        val now = nowMillis()
        if (lastAt?.let { now - it in 0 until minGapMs } == true) return false
        lastAt = now
        return true
    }
}

/** The gap between two network-change checks of one call: at most one per 2 s. */
internal const val CALL_NETWORK_NUDGE_MS = 2_000L

private class AndroidCallNetworkSource(private val manager: ConnectivityManager) : CallNetworkSource {
    override fun now(): CallNetworkState = readNetworkState(manager)

    override fun listen(onChange: () -> Unit): () -> Unit {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange()
            override fun onLost(network: Network) = onChange()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onChange()
        }
        // Observe VPNs as well as their physical networks, including networks that are not the default.
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()
        manager.registerNetworkCallback(request, callback)
        return { runCatching { manager.unregisterNetworkCallback(callback) }; Unit }
    }
}

/** The booleans a sample is made of: every VPN network, and the non-VPN networks that carry internet. */
@Suppress("DEPRECATION")
internal fun readNetworkState(manager: ConnectivityManager): CallNetworkState {
    var vpn = false
    var vpnValidated = false
    var wifi = false
    var cellular = false
    for (network in manager.allNetworks) {
        val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull() ?: continue
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            vpn = true
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) vpnValidated = true
        } else if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = true
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cellular = true
        }
    }
    return CallNetworkState(vpn, vpnValidated, wifi, cellular)
}
