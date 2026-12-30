package dev.hermes.android.push

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import dev.hermes.android.BeaconActivity
import dev.hermes.android.data.validPairingPlatform
import dev.hermes.android.data.validPairingRequestId
import org.json.JSONObject

internal const val PAIRING_APPROVE_ACTION = "dev.hermes.android.push.PAIRING_APPROVE"
internal const val PAIRING_DENY_ACTION = "dev.hermes.android.push.PAIRING_DENY"
internal const val PAIRING_DECISION_EXTRA = "pairing_decision"
internal const val PAIRING_PLATFORM_EXTRA = "pairing_platform"
internal const val PAIRING_REQUEST_EXTRA = "pairing_request_id"
internal const val PAIRING_CONVERSATION_EXTRA = "pairing_conversation"

internal data class PairingActionRequest(val platform: String, val requestId: String)

internal fun pairingRequest(data: Map<String, String>): PairingActionRequest? =
    pairingRequest(data["pairing_platform"].orEmpty(), data["pairing_request_id"].orEmpty())

internal fun pairingRequest(route: JSONObject): PairingActionRequest? =
    pairingRequest(route.optString("pairing_platform"), route.optString("pairing_request_id"))

internal fun pairingRequest(platform: String, requestId: String): PairingActionRequest? =
    PairingActionRequest(platform, requestId).takeIf { validPairingPlatform(it.platform) && validPairingRequestId(it.requestId) }

internal fun pairingActions(
    context: Context,
    source: String,
    event: String,
    conversation: String,
    request: PairingActionRequest?,
): List<NotificationCompat.Action> {
    if (request == null || !validOpaque(source) || !validOpaque(event) || !validOpaque(conversation)) return emptyList()
    return listOf(
        pairingAction(context, source, event, conversation, request, "approve", PAIRING_APPROVE_ACTION, "Approve"),
        pairingAction(context, source, event, conversation, request, "deny", PAIRING_DENY_ACTION, "Deny"),
    )
}

private fun pairingAction(
    context: Context,
    source: String,
    event: String,
    conversation: String,
    request: PairingActionRequest,
    decision: String,
    action: String,
    label: String,
): NotificationCompat.Action {
    val intent = Intent(context, BeaconActivity::class.java).setAction(action)
        .setData(Uri.parse("hermes://pairing/${source.hashCode()}/${event.hashCode()}/$decision"))
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra("push_source", source)
        .putExtra("push_event", event)
        .putExtra(PAIRING_DECISION_EXTRA, decision)
        .putExtra(PAIRING_PLATFORM_EXTRA, request.platform)
        .putExtra(PAIRING_REQUEST_EXTRA, request.requestId)
        .putExtra(PAIRING_CONVERSATION_EXTRA, conversation)
    val pending = PendingIntent.getActivity(context, (source + event + decision).hashCode(), intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Action.Builder(dev.hermes.android.R.drawable.ic_beacon_logo, serviceText(context, label), pending)
        .addExtras(android.os.Bundle().apply {
            putString(PAIRING_DECISION_EXTRA, decision)
            putString(PAIRING_PLATFORM_EXTRA, request.platform)
            putString(PAIRING_REQUEST_EXTRA, request.requestId)
            putString(PAIRING_CONVERSATION_EXTRA, conversation)
        }).build()
}

/** The posted action proves an intent came from this notice; a missing or replaced notice makes the old action inert. */
internal fun pairingActionCurrent(
    context: Context,
    source: String,
    event: String,
    conversation: String,
    request: PairingActionRequest,
    decision: String,
): Boolean {
    if (decision !in setOf("approve", "deny")) return false
    val tag = pushNoticeTag(source, event, conversation, "pairing_request")
    val posted = context.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.tag == tag && it.id == 1 }?.notification ?: return false
    return actionsOf(posted).any { action ->
        action.extras.getString(PAIRING_DECISION_EXTRA) == decision &&
            action.extras.getString(PAIRING_PLATFORM_EXTRA) == request.platform &&
            action.extras.getString(PAIRING_REQUEST_EXTRA) == request.requestId &&
            action.extras.getString(PAIRING_CONVERSATION_EXTRA) == conversation
    }
}

/** Hermes' receipt or refusal replaces the alert's actions; the content tap remains available. */
internal fun updatePairingNotification(context: Context, source: String, event: String, conversation: String, message: String) {
    val manager = context.getSystemService(NotificationManager::class.java)
    val tag = pushNoticeTag(source, event, conversation, "pairing_request")
    val posted = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }?.notification ?: return
    val builder = previewUpdate(context, posted, serviceText(context, "Pairing"), message)
        .clearActions()
        .setAutoCancel(true)
    try { manager.notify(tag, 1, builder.build()) } catch (_: SecurityException) { }
}
