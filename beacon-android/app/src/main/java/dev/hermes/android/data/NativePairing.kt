package dev.hermes.android.data

import android.content.Context
import android.os.Build
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.recordedMessageTime
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal data class PairedDevice(val id: String, val name: String, val lastSeen: String, val createdAt: Long = 0L)

/** 264: the phone a notice's Remove named, by its id: gone already, or this phone itself, is nothing to ask about. */
internal fun phoneAskedToRemove(devices: List<PairedDevice>, asked: String?, thisDeviceId: String?): PairedDevice? =
    devices.firstOrNull { it.id == asked && it.id != thisDeviceId }

internal const val STALE_PHONE_MILLIS = 30L * 24 * 60 * 60 * 1000L

/**
 * Other phones not seen for thirty days. This phone is never selected, an unreadable or future stamp is not old, and when this phone's
 * own id is unknown nothing is offered for removal.
 */
internal fun stalePairedDevices(devices: List<PairedDevice>, thisDeviceId: String?, now: Long): List<PairedDevice> {
    if (thisDeviceId.isNullOrBlank() || now <= 0L) return emptyList()
    return devices.filter { device ->
        device.id != thisDeviceId && recordedMessageTime(device.lastSeen).let { seen -> seen > 0 && now - seen >= STALE_PHONE_MILLIS }
    }
}

/**
 * Rechecks the phone list and this phone's id before a bulk stale-phone removal: [fetch] returns the fresh list and host id,
 * and only phones stale in that fresh list are removed. A failed removal does not stop the others; false reports a partial failure.
 */
internal suspend fun removeStalePairedDevices(
    fetch: suspend () -> Pair<List<PairedDevice>, String?>,
    now: () -> Long,
    remove: suspend (String) -> Unit,
): Boolean {
    val (devices, thisDeviceId) = fetch()
    var failed = false
    for (device in stalePairedDevices(devices, thisDeviceId, now())) {
        try { remove(device.id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true }
    }
    return !failed
}

/** Device display details. Credentials never reach this snapshot. */
internal const val PAIRED_DEVICES_KEY = "paired-devices"
internal fun pairedDevicesJson(devices: List<PairedDevice>): org.json.JSONObject =
    json("devices" to org.json.JSONArray(devices.map { json("id" to it.id, "name" to it.name, "last_seen" to it.lastSeen, "created_at" to it.createdAt) }))
internal fun pairedDevicesOf(snapshot: org.json.JSONObject?): List<PairedDevice>? =
    snapshot?.takeIf { it.has("devices") }?.rows("devices")?.map { PairedDevice(it.string("id"), it.string("name"), it.string("last_seen"), recordedMessageTime(it.opt("created_at"))) }

internal class PairingFailure(message: String, cause: Throwable? = null) : IOException(message, cause)
internal class DeviceRemovedFailure : IOException("This phone was removed from Beacon on your PC.")

/** Hermes names this phone's record; the first link creates it and every later one refreshes it. */
internal fun deviceLinkBody(name: String, deviceId: String?): JSONObject =
    json("device_name" to name).also { body -> deviceId?.let { body.put("device_id", it) } }

internal const val REMOVED_STALL_PURGE_PREFIX = "stall-purge:"

internal object NativePairing {
    private const val PLUGIN_PREFIX = "/api/plugins/beacon/"
    private const val LINK_PATH = "/api/plugins/beacon/devices/link"
    @Volatile private var store: android.content.SharedPreferences? = null
    private val linkLock = Mutex()
    private val pairingState = Any()
    private val linkGenerations = ConcurrentHashMap<String, Any>()
    private var retryStallPurges: () -> Unit = {}

    /** Lets every plugin request name this phone, so Hermes updates "last seen" and can refuse a removed phone. */
    fun attach(context: Context, onRemovalPurges: () -> Unit) = synchronized(pairingState) {
        retryStallPurges = onRemovalPurges
        store = context.applicationContext.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
    }

    /** Identity captured before a request starts. Completion checks only its generation. */
    internal class Link(val scope: Scope, val deviceId: String?, val unlinked: Boolean, private val generation: Any?) {
        private val key = unlinkedKey(scope)

        /** Lock-free: projection transactions read this while a removal or relink may hold the pairing monitor for its prefs save. */
        fun isCurrent(): Boolean = linkGenerations[key] === generation

        /**
         * The phone linked (or relinked) this account to a device after this link was captured: Hermes still knows the
         * account, and the link it names now is this link's own device, not the different one a removal leaves behind.
         * Work already on the wire belongs to the same sign-in, so it does not lose its turn-on to the link the phone
         * made for it a moment later. A link captured before a device removal names the device that removal took away:
         * it is never relinked, even once the phone has linked again.
         */
        fun relinked(): Boolean = renewed() !== this

        /** The link the phone made after this one ([relinked]), or this one: a removal's link stays the retired one it is. */
        fun renewed(): Link = if (isCurrent()) this else capture(scope).takeIf(::sameDevice) ?: this

        /** [now] still names this link's device (or the first one it was waiting for), and no removal stands between them. */
        private fun sameDevice(now: Link) = !now.unlinked && now.deviceId != null && (deviceId == null || deviceId == now.deviceId)

        fun ifCurrent(action: () -> Unit): Boolean = synchronized(pairingState) {
            if (!isCurrent()) false else { action(); true }
        }

        fun withLinked(action: () -> Unit): Boolean = deviceId != null && ifCurrent(action)

        /** A removal can finish its cleanup after its own unlink, up to the next link change. */
        fun removalPermit(): SignInPermit {
            var current = generation
            return { action ->
                synchronized(pairingState) {
                    if (unlinked || linkGenerations[key] !== current) false
                    else {
                        action()
                        current = linkGenerations[key]
                        true
                    }
                }
            }
        }
    }

    internal fun capture(scope: Scope): Link = synchronized(pairingState) {
        val key = unlinkedKey(scope)
        val unlinked = store?.getBoolean(key, false) == true
        Link(scope, if (unlinked) null else store?.let { linkedDeviceId(it, scope) }, unlinked, linkGenerations[key])
    }

    /** The linked device ID to send with [path], or null: the link itself never carries one as a header. */
    internal fun deviceHeader(path: String, link: Link): String? =
        link.deviceId?.takeIf { path.startsWith(PLUGIN_PREFIX) && path != LINK_PATH }
    private const val DEVICES_PATH = "/api/plugins/beacon/devices"
    private const val MAX_DEVICE_RESPONSE = 1024 * 1024L
    private val deviceIdPattern = Regex("[A-Za-z0-9_-]{1,128}")

    /**
     * Links this phone to the signed-in account and keeps the one id Hermes gives it for that account.
     * An [explicit] link (a sign-in, or "Add this phone") also re-adds a phone that was removed on the PC; an automatic one
     * leaves a removed phone alone and returns null.
     */
    suspend fun link(context: Context, client: BeaconClient, explicit: Boolean = true): String? =
        linkWithAuthority(context, client, explicit)?.deviceId

    /** Keep the sign-in that initiated the request and the generation of any link it replaced itself. */
    internal suspend fun linkWithAuthority(context: Context, client: BeaconClient, explicit: Boolean, expected: Link? = null,
        admission: SignInAdmission? = client.capturedSignInAdmission()): Link? = linkLock.withLock {
        require(client.auth.backend == "hermes-dashboard" && client.auth.owner.isNotBlank() && client.scope.nativeProvider.isNotBlank()) {
            "Sign in with Hermes before linking this phone."
        }
        val prefs = context.applicationContext.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
        val scope = client.scope
        val unlinkedKey = unlinkedKey(scope)
        val unlinked: Boolean
        val generation: Any?
        val known: String?
        synchronized(pairingState) {
            if (expected != null && (expected.scope != scope || !expected.isCurrent())) throw DeviceRemovedFailure()
            unlinked = prefs.getBoolean(unlinkedKey, false)
            generation = linkGenerations[unlinkedKey]
            known = if (unlinked) null else linkedDeviceId(prefs, scope)
        }
        if (unlinked && !explicit) return@withLock null
        val result = client.nativeRequest(LINK_PATH, "POST", deviceLinkBody(deviceName(), known))
        val id = result.string("device_id").takeIf(deviceIdPattern::matches)
            ?: throw PairingFailure("Hermes didn't return a valid device for this phone.")
        withContext(Dispatchers.IO) {
            var linked: Link? = null
            fun commit() {
                synchronized(pairingState) {
                    if (linkGenerations[unlinkedKey] !== generation) throw DeviceRemovedFailure()
                    if (id != known || unlinked) {
                        // Retire the old link before the save; a reader never sees it current while the save is in flight.
                        linkGenerations[unlinkedKey] = Any()
                        val saved = prefs.edit().putString(accountKey(scope), id).remove(unlinkedKey).commit()
                        if (!saved) throw PairingFailure("This phone linked, but Beacon couldn't save its device ID.")
                    }
                    linked = Link(scope, id, false, linkGenerations[unlinkedKey])
                }
            }
            // The app publishes a saved admission before linking. Storeless clients serve isolated fixtures.
            if (admission == null && client.holdsSignInAdmission() && client.capturedSignInAdmission() == null) commit()
            else if (!(context.applicationContext as BeaconApplication).auth.withCurrentSignIn(scope.origin, admission, ::commit)) {
                throw PairingFailure("Sign in with Hermes before linking this phone.")
            }
            linked
        }
    }

    suspend fun devices(client: BeaconClient, permit: StallPermit = client.stallPermit()): List<PairedDevice> {
        val request = client.request(DEVICES_PATH, mapOf("beacon_profile" to permit.scope.profile), stalls = permit).build()
        return client.nativeResponse(request, 20_000) { readDevices(it) }
    }

    suspend fun remove(client: BeaconClient, deviceId: String) {
        require(deviceId.matches(deviceIdPattern)) { "Invalid device ID" }
        client.nativeRequest("$DEVICES_PATH/$deviceId", "DELETE")
    }

    /** 265: every other phone of this account goes in one call, and this phone keeps its own link, calls and alerts. */
    suspend fun removeOthers(client: BeaconClient): Int = client.nativeRequest(DEVICES_PATH, "DELETE").optInt("removed", 0)

    fun deviceId(context: Context, scope: Scope): String? =
        linkedDeviceId(context.applicationContext.getSharedPreferences("native-pairing", Context.MODE_PRIVATE), scope)

    private fun linkedDeviceId(prefs: android.content.SharedPreferences, scope: Scope): String? =
        storedDeviceId(scope, { prefs.getString(it, null) }) { key, id -> prefs.edit().putString(key, id).apply() }

    /** 1.1.1 kept the id under the provider-less key; copy it forward once so an update keeps this phone linked. */
    internal fun storedDeviceId(scope: Scope, read: (String) -> String?, write: (String, String) -> Unit): String? {
        if (scope.nativeProvider.isBlank()) return null
        val key = accountKey(scope)
        read(key)?.let { return it.takeIf(deviceIdPattern::matches) }
        return read(legacyAccountKey(scope))?.takeIf(deviceIdPattern::matches)?.also { write(key, it) }
    }

    /** At a sign-out: this phone's id, forgotten here first. Hermes answers a removed id with "removed", which at the next sign-in would delete all he left here. */
    fun takeDeviceId(context: Context, scope: Scope): String? = synchronized(pairingState) {
        // Not saved on a full phone: the id would be back after a restart, so it stays good and Hermes is not told.
        deviceId(context, scope)?.takeIf {
            context.applicationContext.getSharedPreferences("native-pairing", Context.MODE_PRIVATE).edit().remove(accountKey(scope)).remove(legacyAccountKey(scope)).commit()
        }?.also { linkGenerations[unlinkedKey(scope)] = Any() }
    }

    /** This phone was removed on the PC. Dropping the 1.1.1 key too keeps it from being linked again by the copy above, and the mark stops an automatic link. */
    fun clearDeviceId(context: Context, scope: Scope) {
        if (scope.nativeProvider.isBlank()) return
        synchronized(pairingState) {
            val key = unlinkedKey(scope)
            // Retire the link before the save; a projection predicate must not wait for this disk commit.
            linkGenerations[key] = Any()
            val saved = context.applicationContext.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
                .edit().remove(accountKey(scope)).remove(legacyAccountKey(scope)).putBoolean(key, true)
                .putBoolean("$REMOVED_STALL_PURGE_PREFIX${scope.origin.digest()}", true).commit()
            if (!saved) android.util.Log.w("BeaconPairing", "Could not retain device removal")
            retryStallPurges()
        }
    }

    internal fun unlinkedKey(scope: Scope) = "unlinked:${accountKey(scope).removePrefix("device:")}"

    internal fun mayReadLegacyAttachment(scope: Scope): Boolean = synchronized(pairingState) {
        store?.getBoolean(unlinkedKey(scope), false) != true
    }

    internal fun accountKey(scope: Scope) ="device:${if (scope.nativeProvider.isEmpty()) "${scope.origin}\u0000${scope.owner}".digest() else scope.copy(profile = "", session = "").key}"
    private fun legacyAccountKey(scope: Scope) = accountKey(scope.copy(nativeProvider = ""))

    private fun deviceName() = Build.MODEL.filterNot(Char::isISOControl).take(64).ifBlank { "Android phone" }

    private fun readDevices(response: Response): List<PairedDevice> {
        val raw = response.peekBody(MAX_DEVICE_RESPONSE + 1).string()
        require(raw.toByteArray(Charsets.UTF_8).size.toLong() <= MAX_DEVICE_RESPONSE) { "Hermes returned too many devices." }
        val result = JSONObject(raw)
        if (!response.isSuccessful) {
            val code = listOf("code", "error", "detail").map { result.string(it) }.firstOrNull { it == "device_removed" }
            if (response.code == 403 && code == "device_removed") throw DeviceRemovedFailure()
            throw ApiFailure(response.code, nativeErrorMessage(result, response.code), plugin = true)
        }
        return result.rows("devices").mapNotNull { row ->
            val id = row.string("device_id").takeIf(deviceIdPattern::matches) ?: return@mapNotNull null
            PairedDevice(
                id,
                row.string("name").filterNot(Char::isISOControl).take(128).ifBlank { "Android device" },
                row.string("last_seen").filterNot(Char::isISOControl).take(128),
                recordedMessageTime(row.opt("created_at")),
            )
        }
    }
}
