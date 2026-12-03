package dev.hermes.android.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.hermes.android.core.digest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** tailnet-129: the phone's networks when Hermes went silent, with no name or address: the validated non-VPN network's kind, and whether a VPN is up. */
internal data class ReachNetwork(val network: String = "none", val vpn: Boolean = false, val internetValidated: Boolean = false)

/** Reads [ReachNetwork] now. Listen-only, as CallNetworkSampler: nothing is requested, bound or changed. */
@Suppress("DEPRECATION")
internal fun readReachNetwork(context: Context): ReachNetwork {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return ReachNetwork()
    return reachNetwork(manager.allNetworks.mapNotNull { runCatching { manager.getNetworkCapabilities(it) }.getOrNull() })
}

internal fun reachNetwork(capabilities: Collection<NetworkCapabilities>): ReachNetwork {
    var vpn = false
    var kind = "none"
    for (caps in capabilities) {
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) { vpn = true; continue }
        if (kind == "none" && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            kind = when { caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"; caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"; else -> "other" }
    }
    return ReachNetwork(kind, vpn, kind != "none")
}

/** A Tailscale address: a MagicDNS name under ts.net, or an IPv4 literal in 100.64.0.0/10 (Tailscale's range). No lookup. */
internal fun tailnetHost(host: String): Boolean {
    val name = host.trim().trimEnd('.').lowercase()
    if (name.endsWith(".ts.net")) return true
    val octets = name.split('.').takeIf { it.size == 4 }?.map { part -> part.toIntOrNull()?.takeIf { it in 0..255 && part == it.toString() } ?: return false } ?: return false
    return octets[0] == 100 && octets[1] in 64..127
}

internal fun tailnetOrigin(origin: String): Boolean = origin.toHttpUrlOrNull()?.host?.let(::tailnetHost) == true

/** Hermes out of reach looks like Tailscale only for a tailnet Hermes, with a VPN up and the phone's own internet working. */
internal fun tailscaleMayBeStuck(origin: String, network: ReachNetwork): Boolean = network.vpn && network.internetValidated && tailnetOrigin(origin)

internal const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

/** What the "Can't reach Hermes" line reads. Device tests replace both: the emulator has no VPN or Tailscale, and the UI fixture's host is no tailnet name. */
internal object TailscaleHint {
    @Volatile var stuck: (String, ReachNetwork) -> Boolean = ::tailscaleMayBeStuck
    /** Tailscale's own launch screen; null hides the button (not installed). */
    @Volatile var launch: (Context) -> Intent? = { it.packageManager.getLaunchIntentForPackage(TAILSCALE_PACKAGE) }
}

internal class StallPermit(val link: NativePairing.Link, val scopeGeneration: Long, val signIn: SignInPermit) {
    val scope get() = link.scope
    val deviceId get() = link.deviceId

    fun ifCurrent(action: () -> Unit): Boolean {
        var applied = false
        signIn { applied = link.withLinked(action) }
        return applied
    }
}

/** Bounded, phone-only evidence of when Hermes went out of reach and the network state at the time. */
internal class HermesStallLog(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxRows: Int = 50,
    private val maxAgeMs: Long = 7 * 24 * 3_600_000L,
    private val purgeMarkers: SharedPreferences? = null,
    private val removalMarkers: SharedPreferences? = null,
) {
    private val lock = Any()
    private val temp = File(file.path + ".tmp")
    private val pendingPurges = purgeMarkers?.getStringSet("origins", emptySet()).orEmpty().toMutableSet()
    private val localFields = setOf("started_at", "ended_at", "network", "vpn", "tailnet_host", "internet_validated")

    private fun load(): List<JSONObject> {
        if (!file.exists()) return emptyList()
        val text = file.readText(Charsets.UTF_8)
        val rows = try { JSONArray(text) } catch (_: JSONException) { return emptyList() }
        val at = now()
        var scrubbed = false
        val local = (0 until rows.length()).mapNotNull { index ->
            val entry = rows.optJSONObject(index) ?: return@mapNotNull null
            val row = entry.optJSONObject("row") ?: return@mapNotNull null
            if (entry.length() == 2 && entry.has("hermes") && row.keys().asSequence().all { it in localFields }) return@mapNotNull entry
            scrubbed = true
            val retained = JSONObject()
            localFields.forEach { field -> if (row.has(field)) retained.put(field, row.get(field)) }
            JSONObject().put("hermes", entry.optString("hermes")).put("row", retained)
        }
            .filter { it.optString("hermes").isNotBlank() && it.optJSONObject("row") != null &&
                at - it.getJSONObject("row").optLong("started_at") in 0..maxAgeMs }
            .takeLast(maxRows)
        if (scrubbed) save(local)
        return local
    }

    private fun save(rows: List<JSONObject>) {
        file.parentFile?.mkdirs()
        FileOutputStream(temp).use {
            it.write(JSONArray(rows.takeLast(maxRows)).toString().toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun openRow(rows: List<JSONObject>, key: String): JSONObject? =
        rows.lastOrNull { it.optString("hermes") == key && !it.getJSONObject("row").has("ended_at") }?.getJSONObject("row")

    fun began(permit: StallPermit, network: ReachNetwork) = permit.ifCurrent {
        synchronized(lock) {
            retryRemovedPhonePurges()
            val origin = permit.scope.origin
            val key = origin.digest()
            if (purgePending(key)) return@synchronized
            val rows = load()
            if (openRow(rows, key) != null) return@synchronized
            val row = JSONObject().put("started_at", now()).put("network", network.network)
                .put("vpn", network.vpn).put("tailnet_host", tailnetOrigin(origin)).put("internet_validated", network.internetValidated)
            save(rows + JSONObject().put("hermes", key).put("row", row))
        }
    }

    fun ended(permit: StallPermit) = permit.ifCurrent {
        synchronized(lock) {
            retryRemovedPhonePurges()
            val key = permit.scope.origin.digest()
            if (purgePending(key)) return@synchronized
            val rows = load()
            val row = openRow(rows, key) ?: return@synchronized
            row.put("ended_at", now().coerceAtLeast(row.optLong("started_at")))
            save(rows)
        }
    }

    /** The caller holds the current sign-in or pairing lock while retiring that authority. */
    fun retire(origin: String, retireAuthority: () -> Unit) = synchronized(lock) {
        val key = origin.digest()
        savePurgeMarkers(pendingPurges + key)
        pendingPurges += key
        retireAuthority()
        finishPurge(key)
        retryRemovedPhonePurges()
    }

    fun replayPurges() = synchronized(lock) {
        pendingPurges.toList().forEach(::finishPurge)
        retryRemovedPhonePurges()
        try { Files.deleteIfExists(temp.toPath()); load() } catch (error: IOException) {
            android.util.Log.w("BeaconStalls", "Could not reduce saved stall rows", error)
        }
    }

    /** The unlink and its purge obligation were written together. Transfer the obligation before dropping it. */
    fun retryRemovedPhonePurges() = synchronized(lock) {
        val markers = removalMarkers ?: return@synchronized
        try {
            val keys = markers.all.keys.filter { it.startsWith(REMOVED_STALL_PURGE_PREFIX) }
            if (keys.isEmpty()) return@synchronized
            val origins = keys.map { it.removePrefix(REMOVED_STALL_PURGE_PREFIX) }
            savePurgeMarkers(pendingPurges + origins)
            pendingPurges += origins
            val edit = markers.edit()
            keys.forEach(edit::remove)
            if (!edit.commit()) android.util.Log.w("BeaconStalls", "Could not clear transferred phone purge obligations")
            origins.forEach(::finishPurge)
        } catch (error: Exception) {
            android.util.Log.w("BeaconStalls", "Could not retain removed phone stall purge", error)
        }
    }

    private fun purgePending(key: String) =
        key in pendingPurges || removalMarkers?.getBoolean("$REMOVED_STALL_PURGE_PREFIX$key", false) == true

    private fun finishPurge(key: String) {
        try {
            forgetHash(key)
            savePurgeMarkers(pendingPurges - key)
            pendingPurges -= key
        } catch (error: IOException) {
            android.util.Log.w("BeaconStalls", "Could not purge retired stall rows", error)
        }
    }

    private fun savePurgeMarkers(keys: Set<String>) {
        if (!checkNotNull(purgeMarkers).edit().putStringSet("origins", keys).commit()) {
            throw IOException("Could not retain stall purge")
        }
    }

    private fun forgetHash(key: String) {
        if (file.exists()) save(load().filterNot { it.optString("hermes") == key })
        else Files.deleteIfExists(temp.toPath())
    }

    fun forget(origin: String) = synchronized(lock) { forgetHash(origin.digest()) }

    fun completedRows(origin: String): List<JSONObject> = synchronized(lock) {
        val key = origin.digest()
        if (purgePending(key)) return@synchronized emptyList()
        load().filter { it.optString("hermes") == key && it.getJSONObject("row").has("ended_at") }.map { it.getJSONObject("row") }
    }
}
