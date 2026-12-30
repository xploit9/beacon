package dev.hermes.android.data

import dev.hermes.android.core.json
import org.json.JSONArray
import org.json.JSONObject

internal data class NativeInboxItem(
    val sessionId: String,
    val jobId: String,
    val jobName: String,
    val deliveredAt: Double,
    val preview: String,
    val unread: Boolean,
    val running: Boolean,
)

internal data class NativeInboxPage(val items: List<NativeInboxItem>, val unreadCount: Int)

private fun inboxString(row: JSONObject, key: String): String {
    val value = row.opt(key) ?: return ""
    if (value == JSONObject.NULL) return ""
    require(value is String) { "Invalid inbox $key" }
    return value
}

private fun inboxBoolean(row: JSONObject, key: String): Boolean {
    val value = row.opt(key) ?: return false
    if (value == JSONObject.NULL) return false
    require(value is Boolean) { "Invalid inbox $key" }
    return value
}

private fun inboxDeliveredAt(row: JSONObject): Double {
    val value = row.opt("delivered_at") ?: return 0.0
    if (value == JSONObject.NULL) return 0.0
    require(value is Number) { "Invalid inbox delivered_at" }
    val delivered = value.toDouble()
    require(delivered.isFinite() && delivered >= 0.0) { "Invalid inbox delivered_at" }
    return delivered
}

private fun inboxUnreadCount(response: JSONObject): Int {
    val value = response.opt("unread_count") ?: return 0
    if (value == JSONObject.NULL) return 0
    require(value is Number) { "Invalid inbox unread_count" }
    val count = value.toDouble()
    require(count.isFinite() && count >= 0.0 && count <= Int.MAX_VALUE && count % 1.0 == 0.0) { "Invalid inbox unread_count" }
    return count.toInt()
}

private fun inboxPage(response: JSONObject): NativeInboxPage {
    val value = response.opt("items")
    if (value == null || value == JSONObject.NULL) return NativeInboxPage(emptyList(), inboxUnreadCount(response))
    require(value is JSONArray) { "Invalid inbox items" }
    val items = (0 until value.length()).map { index ->
        val row = value.opt(index)
        require(row is JSONObject) { "Invalid inbox item at $index" }
        NativeInboxItem(
            sessionId = inboxString(row, "session_id"),
            jobId = inboxString(row, "job_id"),
            jobName = inboxString(row, "job_name"),
            deliveredAt = inboxDeliveredAt(row),
            preview = inboxString(row, "preview"),
            unread = inboxBoolean(row, "unread"),
            running = inboxBoolean(row, "running"),
        )
    }
    return NativeInboxPage(items, inboxUnreadCount(response))
}

internal class NativeInbox(private val rpc: suspend (String, JSONObject) -> JSONObject) {
    constructor(client: BeaconClient) : this({ method, params -> client.nativeRpc(method, params) })

    suspend fun list(): NativeInboxPage = inboxPage(rpc("inbox.list", JSONObject()))

    suspend fun markRead(sessionId: String, read: Boolean = true): JSONObject {
        require(sessionId.isNotBlank()) { "Invalid inbox session identity" }
        return rpc("inbox.read", json("session_id" to sessionId, "read" to read))
    }
}
