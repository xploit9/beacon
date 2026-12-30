package dev.hermes.android.push

import android.app.PendingIntent
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationCompat
import dev.hermes.android.BeaconApplication
import dev.hermes.android.R
import dev.hermes.android.core.*
import dev.hermes.android.notSent
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.*
import org.json.JSONObject

private const val RUN_SCHEDULE = "dev.hermes.android.push.RUN_SCHEDULE"
internal const val SCHEDULE_ACTION = "beacon_schedule_action"
internal const val SCHEDULE_SOURCE = "beacon_schedule_source"
internal const val SCHEDULE_CONVERSATION = "beacon_schedule_conversation"
internal const val SCHEDULE_RETRY_ROW = "beacon_schedule_retry_row"
internal const val SCHEDULE_RETRY_EVENT = "beacon_schedule_retry_event"
internal enum class ScheduleAction { REPLY, RETRY, OPEN_THREAD, RUN_AGAIN }
internal fun scheduledActionOrder(hasRetry: Boolean) = listOf(if (hasRetry) ScheduleAction.RETRY else ScheduleAction.REPLY, ScheduleAction.OPEN_THREAD, ScheduleAction.RUN_AGAIN)

/** The tap on the notice, as a button. */
internal fun openThreadAction(context: Context, open: PendingIntent): NotificationCompat.Action =
    NotificationCompat.Action.Builder(R.drawable.ic_beacon_logo, serviceText(context, "Open thread"), open).build()

/**
 * Android takes a notice away for a tap on its body, never for a button, so the screen that serves the tap does it for both. Only a
 * scheduled result carries [SCHEDULE_SOURCE]: a call, approval or pairing tap brings the same two ids and its notice stays.
 */
internal fun dismissOpenedSchedule(context: Context, source: String, event: String) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.activeNotifications.filter {
        it.id == 1 && it.notification.extras.getString(SCHEDULE_SOURCE) == source && it.notification.extras.getString(NOTICE_EVENT_EXTRA) == event
    }.forEach { manager.cancel(it.tag, it.id) }
}

/** Restore Reply when the owner removes the saved failed row in the chat. */
internal object ScheduleOutboxUpdates {
    private val lock = Mutex()
    fun changed(app: BeaconApplication, chat: Scope) {
        if (chat.session.isBlank()) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            lock.withLock {
                try {
                    if (!app.preferences.data.first().let(AppPreferences::read).alertMessageText) return@withLock
                    val manager = app.getSystemService(NotificationManager::class.java)
                    for (posted in manager.activeNotifications.filter { it.notification.extras.getString(NOTICE_CHAT_EXTRA) == chat.key }) {
                        val notice = posted.notification
                        val actions = actionsOf(notice)
                        val retry = actions.firstOrNull { !it.extras.getString(RETRY_ROW_EXTRA).isNullOrBlank() }
                        val row = retry?.extras?.getString(RETRY_ROW_EXTRA) ?: notice.extras.getString(SCHEDULE_RETRY_ROW).orEmpty()
                        val retryEvent = retry?.extras?.getString(RETRY_EVENT_EXTRA) ?: notice.extras.getString(SCHEDULE_RETRY_EVENT).orEmpty()
                        if (!validOpaque(row) || !validOpaque(retryEvent)) continue
                        val saved = app.cache.read(chat, "draft")?.let(Draft::decodeStored)
                        val item = saved?.queued?.firstOrNull { it.id == row }
                        if (item != null && (!item.notSent() || retry != null) || item == null && retry == null) continue
                        val source = notice.extras.getString(SCHEDULE_SOURCE).orEmpty()
                        val conversation = notice.extras.getString(SCHEDULE_CONVERSATION).orEmpty()
                        val event = notice.extras.getString(NOTICE_EVENT_EXTRA).orEmpty()
                        val account = chat.copy(session = "")
                        val admission = noticeAdmission(app, account) ?: continue
                        if (!replyAuthorized(app, source, account, admission)) continue
                        val builder = NotificationCompat.Builder(app, notice).setOnlyAlertOnce(true).quietly(group = notice.group)
                        notice.publicVersion?.let(builder::setPublicVersion)
                        val restoredRetry = item?.takeIf { it.notSent() }?.let { sendAgainAction(app, source, retryEvent, conversation, row, chat.session, account, admission) }
                        if (restoreScheduleActions(builder, notice, app, source, event, conversation, chat.session, account, admission, restoredRetry) &&
                            manager.activeNotifications.any { it.tag == posted.tag && it.id == posted.id && it.postTime == posted.postTime })
                            manager.notify(posted.tag, posted.id, builder.build())
                    }
                } catch (_: Exception) { }
            }
        }
    }
}

internal fun restoreScheduleActions(builder: NotificationCompat.Builder, notice: Notification, context: Context, source: String,
                                    event: String, conversation: String, session: String, scope: Scope, admission: String,
                                    retry: NotificationCompat.Action?): Boolean {
    if (!notice.extras.containsKey(SCHEDULE_SOURCE)) return false
    // Absent once the job has been started again from this notice.
    val run = actionsOf(notice).firstOrNull { it.extras.getBoolean(SCHEDULE_ACTION) }
    val open = notice.contentIntent?.let { openThreadAction(context, it) }
    val reply = replyAction(context, source, event, conversation, session, scope, admission)
    builder.clearActions()
    retry?.let { action -> builder.addExtras(Bundle().apply {
        putString(SCHEDULE_RETRY_ROW, action.extras.getString(RETRY_ROW_EXTRA))
        putString(SCHEDULE_RETRY_EVENT, action.extras.getString(RETRY_EVENT_EXTRA))
    }) }
    scheduledActionOrder(retry != null).forEach { action -> when (action) {
        ScheduleAction.REPLY -> reply
        ScheduleAction.RETRY -> requireNotNull(retry)
        ScheduleAction.OPEN_THREAD -> open
        ScheduleAction.RUN_AGAIN -> run
    }?.let(builder::addAction) }
    return true
}
internal fun scheduleJobId(value: String): Boolean = value.matches(Regex("[A-Za-z0-9_-]{1,160}"))
/** Read the selected profile's list: Hermes' single-job endpoint can fall back to another profile. */
internal suspend fun scheduleNoticeJob(client: BeaconClient, profile: String, id: String): JSONObject? {
    if (!scheduleJobId(id) || client.scope.profile != profile) return null
    val result = dev.hermes.android.tasks.NativeSchedules(client).call("/api/crons", emptyMap(), "GET", null)
    return result.rows("jobs").singleOrNull { it.string("id") == id }
}

internal fun scheduleRunAction(context: Context, source: String, event: String, conversation: String, session: String,
                               account: Scope, admission: String, job: String): NotificationCompat.Action {
    val intent = Intent(context, ScheduleNoticeReceiver::class.java).setAction(RUN_SCHEDULE)
        .setData(android.net.Uri.parse("hermes://schedule/${"$source\u0000$event\u0000$job".digest()}"))
        .putExtra("source", source).putExtra("event", event).putExtra("conversation", conversation).putExtra("job", job)
        .replyScope(session, account, admission)
    val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Action.Builder(R.drawable.ic_beacon_logo, serviceText(context, "Run again"), pending)
        .addExtras(Bundle().apply { putBoolean(SCHEDULE_ACTION, true) }).setAuthenticationRequired(true).setShowsUserInterface(false).build()
}

class ScheduleNoticeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RUN_SCHEDULE) return
        val job = intent.getStringExtra("job").orEmpty()
        val (source, event, conversation, session, admission, account) = intent.noticeExtras() ?: return
        if (!scheduleJobId(job)) return
        // 270 M2: Run again obeys Beacon's own lock as well as the phone's, read here at the tap.
        val due = context.shadeTapRefused()
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures).launch {
            val app = context.applicationContext as BeaconApplication
            var ran = false
            var noRetry = false
            var sent = false
            try {
                if (due || !replyAuthorized(app, source, account, admission)) return@launch
                val binding = app.push.binding(source) ?: return@launch
                val client = app.push.clientFor(binding)
                try {
                    withTimeout(20_000) {
                        client.bootstrap()
                        if (client.scope != account || !replyAuthorized(app, source, account, admission)) return@withTimeout
                        val route = client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event")
                        if (!matchesNotificationRoute(route, source, event, account, conversation, "task_result") ||
                            route.string("session_id") != session || route.string("native_job_id") != job) { noRetry = true; return@withTimeout }
                        ran = dev.hermes.android.tasks.NativeSchedules(client).run(job, { replyAuthorized(app, source, account, admission) }, { sent = true }) ==
                            dev.hermes.android.tasks.ScheduleRun.STARTED
                        noRetry = !ran
                    }
                } finally { client.closeNative() }
            } catch (e: Exception) {
                // The 20 s ended with the request out: the job may run, so another tap is not offered. A refusal is not that.
                noRetry = noRetry || sent && e !is ApiFailure
            } finally {
                try {
                    val manager = context.getSystemService(NotificationManager::class.java)
                    val tag = pushNoticeTag(source, event, conversation, "task_result")
                    val posted = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }
                    if (posted?.notification?.extras?.getString(NOTICE_EVENT_EXTRA) == event) {
                        val notice = posted.notification
                        val authorized = runCatching { replyAuthorized(app, source, account, admission) }.getOrDefault(false)
                        val builder = NotificationCompat.Builder(context, notice).clearActions().setOnlyAlertOnce(true).quietly(group = notice.group)
                        notice.publicVersion?.let(builder::setPublicVersion)
                        actionsOf(notice).filterNot { it.extras.getBoolean(SCHEDULE_ACTION) && (ran || !authorized || noRetry) }.forEach(builder::addAction)
                        val statusEvent = "schedule:$event"
                        val line = if (ran) "" else serviceText(context, when {
                            due -> "Unlock to review the request"
                            authorized && !noRetry -> "Couldn't finish. Try again."
                            else -> "Open Beacon"
                        })
                        val style = replyStatusStyle(notice, statusEvent, line)
                        if (ran) style?.messages?.removeAll { it.person == null && it.text.toString().isEmpty() }
                        style?.let(builder::setStyle)
                        builder.addExtras(Bundle().apply { putString(REPLY_STATUS_PREFIX + statusEvent, line) })
                        runCatching { manager.notify(tag, 1, builder.build()) }
                    }
                } finally { pending.finish() }
            }
        }
    }
}
