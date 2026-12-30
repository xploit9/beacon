package dev.hermes.android.data

import dev.hermes.android.core.Scope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject

internal const val HERMES_PAIRING_PATH = "/api/pairing"
internal const val HERMES_PAIRING_APPROVE_PATH = "/api/pairing/approve"
internal const val HERMES_PAIRING_CLEAR_PATH = "/api/pairing/clear-pending"
internal const val HERMES_PAIRING_REVOKE_PATH = "/api/pairing/revoke"
internal const val HERMES_PAIRING_CACHE_KEY = "hermes-pairing"

private val PairingPlatform = Regex("[a-z0-9_]{1,32}")
private val PairingRequestId = Regex("[0-9a-f]{16}")
private val PairingProfile = Regex("[a-z0-9][a-z0-9_-]{0,63}")

internal fun validPairingPlatform(value: String): Boolean = PairingPlatform.matches(value)
internal fun validPairingRequestId(value: String): Boolean = PairingRequestId.matches(value)

internal data class HermesPairingRequest(
    val platform: String,
    val requestId: String,
    val userId: String,
    val userName: String,
    val ageMinutes: Int,
) {
    val canApprove: Boolean get() = PairingPlatform.matches(platform) && PairingRequestId.matches(requestId)
    val person: String get() = userName.ifBlank { userId }
    val identity: String get() = pairingIdentity(platform, requestId, userId, userName)
}

internal data class HermesPairingApproved(val platform: String, val userId: String, val userName: String) {
    val identity: String get() = "$platform:$userId"
}

internal data class HermesPairingSnapshot(
    val profile: String,
    val pending: List<HermesPairingRequest>,
    val approved: List<HermesPairingApproved>,
) {
    fun pendingSet(): List<String> = pending.map(HermesPairingRequest::identity).sorted()

    fun toJson(): JSONObject = JSONObject()
        .put("profile", profile)
        .put("pending", JSONArray(pending.map { request ->
            JSONObject().put("platform", request.platform).put("request_id", request.requestId)
                .put("user_id", request.userId).put("user_name", request.userName).put("age_minutes", request.ageMinutes)
        }))
        .put("approved", JSONArray(approved.map { approved ->
            JSONObject().put("platform", approved.platform).put("user_id", approved.userId).put("user_name", approved.userName)
        }))
}

internal class HermesPairingUnsupported : IllegalStateException("Pairing is not available in this Hermes")

internal sealed interface HermesPairingClear {
    data class Cleared(val receipt: JSONObject) : HermesPairingClear
    data class Changed(val snapshot: HermesPairingSnapshot) : HermesPairingClear
}

internal fun pairingIdentity(platform: String, requestId: String, userId: String, userName: String): String =
    if (PairingRequestId.matches(requestId)) "request:$platform:$requestId"
    else "legacy:$platform:${userId.take(160)}:${userName.take(160)}"

/** Only the fields a pairing row needs; unknown or credential-shaped fields never cross into the phone's model. */
internal fun parseHermesPairing(profile: String, raw: JSONObject): HermesPairingSnapshot? {
    val pendingRows = raw.optJSONArray("pending") ?: return null
    val approvedRows = raw.optJSONArray("approved") ?: return null
    val pending = ArrayList<HermesPairingRequest>(pendingRows.length())
    for (index in 0 until pendingRows.length()) {
        val row = pendingRows.optJSONObject(index) ?: return null
        val platform = row.optString("platform").trim()
        if (!PairingPlatform.matches(platform)) return null
        val rawId = row.optString("request_id").trim()
        val requestId = rawId.takeIf(PairingRequestId::matches).orEmpty()
        pending += HermesPairingRequest(
            platform = platform,
            requestId = requestId,
            userId = safePairingText(row.optString("user_id"), 160),
            userName = safePairingText(row.optString("user_name"), 120),
            ageMinutes = ((row.opt("age_minutes") as? Number)?.toInt() ?: 0).coerceIn(0, 525_600),
        )
    }
    val approved = ArrayList<HermesPairingApproved>(approvedRows.length())
    for (index in 0 until approvedRows.length()) {
        val row = approvedRows.optJSONObject(index) ?: continue
        val platform = row.optString("platform").trim()
        if (!PairingPlatform.matches(platform)) continue
        approved += HermesPairingApproved(platform, safePairingText(row.optString("user_id"), 160), safePairingText(row.optString("user_name"), 120))
    }
    return HermesPairingSnapshot(profile, pending, approved)
}

internal fun cachedHermesPairing(profile: String, raw: JSONObject): HermesPairingSnapshot? =
    raw.takeIf { it.optString("profile") == profile }?.let { parseHermesPairing(profile, it) }

private fun safePairingText(value: String, limit: Int): String =
    value.filter { !it.isISOControl() }.trim().take(limit)

internal suspend fun readHermesPairing(client: BeaconClient): HermesPairingSnapshot {
    val profile = client.scope.profile
    val raw = try {
        client.nativeGet(HERMES_PAIRING_PATH, mapOf("profile" to profile), maxBytes = 512 * 1024)
    } catch (error: ApiFailure) {
        if (error.status in setOf(404, 405, 501)) throw HermesPairingUnsupported()
        throw error
    }
    return parseHermesPairing(profile, raw) ?: throw HermesPairingUnsupported()
}

internal suspend fun approveHermesPairing(client: BeaconClient, request: HermesPairingRequest): JSONObject {
    require(request.canApprove) { "Pairing request cannot be approved by id" }
    val body = JSONObject()
        .put("platform", request.platform)
        .put("request_id", request.requestId)
        .put("profile", client.scope.profile)
    return client.nativeRequest(HERMES_PAIRING_APPROVE_PATH, "POST", body)
}

/** Removes one approved person, through Hermes' own revoke. */
internal suspend fun revokeHermesPairing(client: BeaconClient, person: HermesPairingApproved): JSONObject = client.nativeRequest(
    HERMES_PAIRING_REVOKE_PATH, "POST",
    JSONObject().put("platform", person.platform).put("user_id", person.userId).put("profile", client.scope.profile),
)

internal fun hermesPairingRevokeBodyAllowed(body: JSONObject?): Boolean {
    if (body == null || body.length() != 3) return false
    val platform = body.opt("platform") as? String ?: return false
    val user = body.opt("user_id") as? String ?: return false
    val profile = body.opt("profile") as? String ?: return false
    return PairingPlatform.matches(platform) && PairingProfile.matches(profile) &&
        user.isNotBlank() && user.length <= 160 && user.none(Char::isISOControl)
}

/** The exact pre-clear read: one fresh GET, then clear only when the whole pending set still matches the action. */
internal suspend fun clearHermesPairingIfUnchanged(client: BeaconClient, expected: List<String>): HermesPairingClear {
    require(expected.isNotEmpty()) { "A pairing clear needs the pending set it was drawn from" }
    val fresh = readHermesPairing(client)
    if (fresh.pendingSet() != expected.sorted()) return HermesPairingClear.Changed(fresh)
    val receipt = client.nativeGet(HERMES_PAIRING_CLEAR_PATH, mapOf("profile" to client.scope.profile), method = "POST", data = JSONObject())
    return HermesPairingClear.Cleared(receipt)
}

/** Cache-first storage for this account and profile; only the safe projection above is written. */
internal class HermesPairingStore(private val client: BeaconClient, private val screens: ScreenCache) {
    private val scope = client.scope.copy(session = "")
    private val request = screenRequest(HERMES_PAIRING_PATH, mapOf("profile" to scope.profile))

    suspend fun cached(): HermesPairingSnapshot? {
        screens.open(scope)
        val value = screens.exact(scope, HERMES_PAIRING_CACHE_KEY, request)?.value ?: return null
        if (value.optString("profile") != scope.profile) return null
        return parseHermesPairing(scope.profile, value)
    }

    suspend fun refresh(): HermesPairingSnapshot {
        val snapshot = readHermesPairing(client)
        screens.set(scope, HERMES_PAIRING_CACHE_KEY, snapshot.toJson(), request)
        return snapshot
    }

    suspend fun approve(request: HermesPairingRequest): JSONObject = approveHermesPairing(client, request)

    suspend fun deny(expected: List<String>): HermesPairingClear = clearHermesPairingIfUnchanged(client, expected)

    suspend fun revoke(person: HermesPairingApproved): JSONObject = revokeHermesPairing(client, person)
}

/** A push decision changes the same profile an open Pairing page reads. */
internal object HermesPairingEvents {
    private val mutable = MutableSharedFlow<Scope>(extraBufferCapacity = 4)
    val changed = mutable.asSharedFlow()
    fun report(scope: Scope) { mutable.tryEmit(scope.copy(session = "")) }
}
