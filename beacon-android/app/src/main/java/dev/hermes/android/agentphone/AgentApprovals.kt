package dev.hermes.android.agentphone

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BuildConfig
import dev.hermes.android.R
import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.core.trustedOrigin
import dev.hermes.android.data.AgentPhoneEndpoint
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.CachedIdentityMismatch
import dev.hermes.android.data.ClientAgentPhoneEndpoint
import dev.hermes.android.data.DeviceRemovedFailure
import dev.hermes.android.data.LoopbackSessionRefreshFailed
import dev.hermes.android.data.NativeAuthException
import dev.hermes.android.data.NativeAuthExpiredException
import dev.hermes.android.data.PairingFailure
import dev.hermes.android.data.parseAgentPhoneActivity
import dev.hermes.android.data.currentAssistantName
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.preferences
import dev.hermes.android.push.noticeBadgeIcon
import dev.hermes.android.push.postBeaconNotice
import dev.hermes.android.push.BEACON_NOTICE_GOLD
import dev.hermes.android.push.alertingChannel
import dev.hermes.android.push.alertsPresentable
import dev.hermes.android.push.boundedNotificationText
import dev.hermes.android.push.ensureActivityChannels
import dev.hermes.android.push.matchesNotificationRoute
import dev.hermes.android.push.postQuestionReadNotice
import dev.hermes.android.push.promptNotificationChannel
import dev.hermes.android.push.promptTextAllowed
import dev.hermes.android.push.quietly
import dev.hermes.android.push.serviceText
import dev.hermes.android.push.validOpaque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException

/** The account a record belongs to: the owner on one Hermes (records are the owner's, whatever profile is open). */
internal fun approvalAccount(scope: Scope): String = listOf(scope.origin, scope.nativeProvider, scope.owner).joinToString("\u0000")

/** Where the app reads and answers one account's records. [scope]: the account and profile the link reads for (null in tests): the activity list keeps its first page there. */
internal class ApprovalLink(val account: String, val endpoint: AgentPhoneEndpoint, val scope: Scope? = null)

/** Whether [error] says Hermes could not be reached or was temporarily too busy, rather than refusing the sign-in. */
internal fun questionReadTransient(error: Throwable): Boolean = when (error) {
    is TimeoutCancellationException -> true
    is ApiFailure -> error.status == 408 || error.status == 429 || error.status in 500..599
    is NativeAuthExpiredException, is DeviceRemovedFailure, is CachedIdentityMismatch, is LoopbackSessionRefreshFailed, is PairingFailure -> false
    is NativeAuthException -> !error.sessionExpired && error.retryable
    is IOException -> true
    else -> false
}

/**
 * The agent phone's questions on this phone (approvals-v1 §6): pushes and an open Beacon read the owner's open records, each new one
 * is announced, and the secure dialog ([AgentApprovalActivity]) asks it. Records are never filtered by Phone access: that switch is
 * about this phone, and these questions are about the agent's own phone (EMU-DESIGN §5.4).
 */
object AgentApprovals {
    internal val board = AgentApprovalBoard(SystemClock::elapsedRealtime)
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Ids announced on this phone, so a second read never rings again for the same question. */
    private val announced = HashSet<String>()

    /** Beacon is open and in front (its host reads the records): a new question then shows at once, so its notice arrives quietly. */
    @Volatile internal var inFront = false

    /** Device tests answer from a fake of the routes; never set in the app. */
    @Volatile internal var testLink: ApprovalLink? = null

    /** The signed-in account (the one Beacon shows), or the account a push came from ([source]). Null: no sign-in for it on this phone. */
    internal suspend fun link(context: Context, source: String? = null): ApprovalLink? = testLink ?: withContext(Dispatchers.IO) {
        val app = context.applicationContext as BeaconApplication
        if (!source.isNullOrBlank()) {
            if (!app.push.permitsIncoming(source)) return@withContext null
            val binding = app.push.binding(source) ?: return@withContext null
            val bound = Scope(trustedOrigin(binding.getString("origin")), binding.getString("owner"), binding.getString("profile"), nativeProvider = binding.string("native_provider"))
            val client = try {
                app.push.clientFor(binding).also { it.bootstrap() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (questionReadTransient(error)) throw error
                return@withContext null
            }
            if (client.scope != bound || !app.push.permitsIncoming(source)) return@withContext null
            return@withContext ApprovalLink(approvalAccount(bound), ClientAgentPhoneEndpoint(client), bound)
        }
        signedIn(app)?.let { ApprovalLink(approvalAccount(it.scope), ClientAgentPhoneEndpoint(it), it.scope) }
    }

    /** Beacon's own sign-in on this phone (the account and profile the app is on), as the setup view reads it. */
    private suspend fun signedIn(app: BeaconApplication): BeaconClient? {
        val origin = runCatching { app.preferences.data.first()[stringPreferencesKey("origin")] }.getOrNull().orEmpty().ifBlank { BuildConfig.DEFAULT_ORIGIN }
        if (origin.isBlank()) return null
        val auth = runCatching { app.auth.read(origin) }.getOrNull() ?: return null
        if (auth.backend != "hermes-dashboard" || auth.owner.isBlank()) return null
        return BeaconClient(auth, app.auth, persistContext = false)
    }

    /** An open Beacon's client: the same account the app shows. */
    internal fun linkFor(client: BeaconClient): ApprovalLink = testLink ?: ApprovalLink(approvalAccount(client.scope), ClientAgentPhoneEndpoint(client), client.scope)

    /**
     * Reads [link]'s open records; a record not seen before is announced (a notification that opens the secure dialog; the record's
     * words stay in the app). Records that ended lose their notification.
     */
    internal suspend fun refresh(context: Context, link: ApprovalLink, source: String? = null): ApprovalsRead = withContext(Dispatchers.IO) {
        val read = board.refresh(link.account, link.endpoint)
        if (!read.unreachable) runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(UNREAD_TAG, NOTIFICATION_ID) }
        read.gone.forEach { cancel(context, it) }
        val fresh = synchronized(announced) { read.fresh.filter { announced.add(it.id) } }
        fresh.forEach { record ->
            try { notifyRecord(context, record, source, link.scope) }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { dev.hermes.android.reportLocalFailure(error, announce = false) }
        }
        read
    }

    /** The owner's answer from the dialog; the record's notification goes once the plugin has it, or once it ended. */
    internal suspend fun decide(context: Context, link: ApprovalLink, record: AgentApproval, approved: Boolean, code: String? = null): DecisionResult? {
        val result = board.decide(link.account, record, approved, link.endpoint, code) ?: return null
        if (result in setOf(DecisionResult.Sent, DecisionResult.Ended, DecisionResult.Elsewhere)) cancel(context, record.id)
        return result
    }

    /** A record whose time ran out on this phone. */
    internal suspend fun ended(context: Context, link: ApprovalLink, record: AgentApproval) {
        board.remove(link.account, record.id)
        cancel(context, record.id)
    }

    /**
     * A push (FCM or Keep connected) for one of the two agent-phone notices. `agent_phone_approval` reads the open records of the
     * account the push came from; `agent_phone_done` posts the line for the activity row it names (approvals-v1 §6b). The push itself
     * carries no content: everything shown is read here, over Hermes.
     */
    fun onPush(context: Context, source: String, event: String, conversation: String, kind: String) {
        val app = context.applicationContext as BeaconApplication
        work.launch {
            try {
                withTimeout(20_000) {
                    when (kind) {
                        AGENT_APPROVAL_KIND -> {
                            val linked = link(app, source)
                            if (linked != null) {
                                val read = refresh(app, linked, source)
                                if (read.unreachable) showUnread(app, source)
                            }
                        }
                        AGENT_DONE_KIND -> if (!app.push.hasArrived(source, event)) postDone(app, source, event, conversation)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                if (kind == AGENT_APPROVAL_KIND) showUnread(app, source)
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (kind == AGENT_APPROVAL_KIND && questionReadTransient(e)) showUnread(app, source)
            }
        }
    }

    private fun tag(id: String) = "agent-phone:$id"

    private fun showUnread(context: Context, source: String) {
        val app = context.applicationContext as BeaconApplication
        if (inFront || AgentApprovalActivity.visible || !app.push.permitsIncoming(source)) return
        val open = PendingIntent.getActivity(context, 0, AgentApprovalActivity.intent(context, source, null), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        postQuestionReadNotice(context, UNREAD_TAG, NOTIFICATION_ID, "approval", "Approval needed", "Open Beacon to review the request.", open, source)
    }

    /** An account's notices left the shade with it: a question still open when it comes back is announced again. */
    internal fun forgetAnnounced() = synchronized(announced) { announced.clear() }

    private fun cancel(context: Context, id: String) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(tag(id), NOTIFICATION_ID) }
    }

    /** The question's title only ("Maya wants to pay"), and on the lock screen not even that: amounts, shops and codes stay in the app. */
    private fun notifyRecord(context: Context, record: AgentApproval, source: String?, account: Scope?) {
        if (!alertsPresentable(context)) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureActivityChannels(manager, context)
        val channel = promptNotificationChannel(manager, context)
        val open = PendingIntent.getActivity(context, record.id.hashCode(), AgentApprovalActivity.intent(context, source, record.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = serviceText(context, approvalFace(record).title).replace("{name}", currentAssistantName)
        val public = NotificationCompat.Builder(context, channel).setSmallIcon(noticeBadgeIcon("approval")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(serviceText(context, "Approval needed")).setContentText(serviceText(context, "Open Beacon to review the request.")).build()
        val left = record.deadline - SystemClock.elapsedRealtime()
        if (left <= 0) return
        val notice = NotificationCompat.Builder(context, channel).setSmallIcon(noticeBadgeIcon("approval")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(boundedNotificationText(title, 120)).setContentText(serviceText(context, "Tap to answer."))
            .setCategory(NotificationCompat.CATEGORY_REMINDER).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
            // It stays until the question is answered or ends: it is the way back after a trip to Messages for a code.
            .setContentIntent(open).setAutoCancel(false).setOnlyAlertOnce(true).setTimeoutAfter(left)
            .addExtras(android.os.Bundle().apply { account?.let { putString(dev.hermes.android.push.NOTICE_ACCOUNT_EXTRA, dev.hermes.android.push.noticeAccount(it)) } })
            .quietly(inFront || AgentApprovalActivity.visible).build()
        try { manager.notify(tag(record.id), NOTIFICATION_ID, notice) } catch (_: SecurityException) { /* Notification permission was revoked. */ }
    }

    /**
     * The activity row's own action label, read over Hermes. The tap is not a receipt from the shop or the other app.
     */
    private suspend fun postDone(app: BeaconApplication, source: String, event: String, conversation: String) {
        if (!alertsPresentable(app) || !validOpaque(event)) return
        val binding = app.push.binding(source) ?: return
        val scope = Scope(trustedOrigin(binding.getString("origin")), binding.getString("owner"), binding.getString("profile"), nativeProvider = binding.string("native_provider"))
        val client = app.push.clientFor(binding)
        client.bootstrap()
        if (client.scope != scope || !app.push.permitsIncoming(source)) return
        val route = client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event")
        if (!matchesNotificationRoute(route, source, event, scope, conversation, AGENT_DONE_KIND)) return
        val seq = activitySeq(route.string("activity_ref"))
        val row = seq?.let { wanted ->
            ClientAgentPhoneEndpoint(client).call("GET", "$ACTIVITY_ROUTE?limit=50", null, APPROVAL_CALL_MS).takeIf { it.ok }
                ?.let { answer -> parseAgentPhoneActivity(answer.body).firstOrNull { it.seq == wanted } }
        }
        val preview = route.optJSONObject("preview")
        val title = serviceText(app, AGENT_DONE_TITLE).replace("{name}", currentAssistantName)
        val plain = serviceText(app, "Open Beacon to see it.")
        val body = if (dev.hermes.android.ui.LockLeaveStore.dueNow(app) || promptTextAllowed == false) plain else row?.let { doneBody(app, it) } ?: boundedNotificationText((preview?.opt("body") as? String).orEmpty(), 240).ifBlank { plain }
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        ensureActivityChannels(manager, app)
        val channel = alertingChannel(manager, "hermes-tasks", app)
        val open = PendingIntent.getActivity(app, "$source:$event".hashCode(), AgentPhoneLogActivity.intent(app, seq),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val public = NotificationCompat.Builder(app, channel).setSmallIcon(noticeBadgeIcon("approval")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(title).setContentText(plain).build()
        val notice = NotificationCompat.Builder(app, channel).setSmallIcon(noticeBadgeIcon("approval")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(boundedNotificationText(title, 120)).setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public).setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(DONE_NOTICE_MS)
            .addExtras(app.push.noticeMarks(source)).quietly(false).build()
        // Seen only once it stands: words that could not be read this time may still arrive over Keep connected.
        app.push.postArrival(source, event) { manager.postBeaconNotice("agent-phone-done:$event", NOTIFICATION_ID, notice) }
    }

    /** "<app>: <label>" from the row, the owner's words isolated, in the phone's language where the row is the plugin's own sentence. */
    private fun doneBody(context: Context, row: AgentPhoneLogRow): String {
        val label = plainLabel(row.label)
        val title = if (label.isNotBlank() && row.action in setOf("tap", "long_press", "key", "swipe", "type")) PhoneLine("{0}", listOf(label)).shown()
            else logLine(row).title.let { PhoneLine(serviceText(context, it.template), it.args).shown() }
        val app = appWords(row.app) { serviceText(context, it) }
        return boundedNotificationText(if (app.isNotBlank() && row.action != "save") "${PhoneLine("{0}", listOf(app)).shown()}: $title" else title, 240)
    }

    private const val NOTIFICATION_ID = 7
    private const val DONE_NOTICE_MS = 3_600_000L
    private const val UNREAD_TAG = "agent-phone:unread"
}

/** The notice kinds the plugin raises for the agent phone (approvals-v1 §6, §6b). */
internal const val AGENT_APPROVAL_KIND = "agent_phone_approval"
internal const val AGENT_DONE_KIND = "agent_phone_done"

/** A push this file answers: receivePush hands both kinds here before its own kind list, for FCM and Keep connected alike. */
internal fun isAgentPhoneNotice(kind: String): Boolean = kind == AGENT_APPROVAL_KIND || kind == AGENT_DONE_KIND

private const val AGENT_DONE_TITLE = "Done on {name}'s phone"

/** The notification and done words the app shows outside Compose (serviceText); the words test checks each one. */
internal val AgentApprovalNoticeWords = listOf("Approval needed", "Open Beacon to review the request.", "Tap to answer.", "Open Beacon to see it.", AGENT_DONE_TITLE, "Couldn't finish · Open", "{name}'s phone is ready · Set it up", "1 step", "{0} steps")
