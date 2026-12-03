package dev.hermes.android.push

import android.app.*
import android.app.job.*
import android.content.*
import android.os.Build
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.R
import dev.hermes.android.core.*
import kotlinx.coroutines.*
import org.json.JSONObject

internal fun ongoingNativeKind(kind: String) = kind in setOf("working", "approval", "clarify")
internal fun completeNativePreview(route:JSONObject)=route.optJSONObject("preview")?.optBoolean("complete")==true
internal fun noticePromptId(route: JSONObject?): String? = (route?.opt("request_id") as? String)?.takeIf(String::isNotBlank)
internal fun noticeReviewId(route: JSONObject): String? =
    noticePromptId(route)?.let { (route.opt("review_request_id") as? String)?.takeIf(String::isNotBlank) ?: it }
internal fun noticeReviewEnded(route: JSONObject, pinned: String?): Boolean =
    (pinned != null && pinned != noticePromptId(route)) ||
        (noticePromptId(route) != null && route.string("state") in setOf("settled", "answered", "expired"))
internal fun validNativeAnswer(route: JSONObject, answer: String): Boolean = noticePromptId(route) != null && answer.length in 1..1024 &&
    ((route.string("kind") == "clarify" && completeNativePreview(route)&&route.optBoolean("text_reply")) || nativeVisibleActions(route,route.string("kind")).any { it.string("value") == answer })
/** An alert lasts until its request's own expiry (a question or approval as long as Hermes waits); 4 h is the plugin's longest and keeps *1000 in range. */
internal fun nativeActivityTimeout(expires:Long,now:Long):Long {
    if(expires<=now/1000) return 0
    return ((expires-now/1000).coerceAtMost(14400L)*1000-now%1000).coerceAtLeast(1)
}
/**
 * A question or approval is grouped apart from the replies that pile up in the shade: Android silences a child of its own "Aggregate_AlertingSection"
 * once one app has many active notifications, which muted the one alert that can still be answered (R3-F6). The group is never a summary, so the
 * prompt keeps its own alert: `GROUP_ALERT_CHILDREN` means the child owns the sound and the heads-up.
 */
internal const val PROMPT_GROUP = "beacon-prompts"
/** During Beacon's own call a question or approval still pops up, without sound or vibration (the call has the audio). */
internal const val IN_CALL_PROMPT_CHANNEL = "hermes-prompts-in-call"
internal const val IN_CALL_PROMPT_CHANNEL_NAME = "Questions during calls"
/** The quiet in-call channel while the call is live, unless the owner changed the prompt channel's importance or sound: their choice stands. */
internal fun promptChannelFor(prompt: String, ownerChanged: Boolean, inCall: Boolean): String = if (inCall && !ownerChanged) IN_CALL_PROMPT_CHANNEL else prompt
private fun promptChannel(context: Context, manager: NotificationManager, inCall: Boolean): String {
    val prompt = promptNotificationChannel(manager)
    val current = manager.getNotificationChannel(prompt)
    val id = promptChannelFor(prompt, current != null && (current.hasUserSetImportance() || Build.VERSION.SDK_INT >= 30 && current.hasUserSetSound()), inCall)
    if (id == IN_CALL_PROMPT_CHANNEL && manager.getNotificationChannel(id) == null) manager.createNotificationChannel(
        NotificationChannel(id, serviceText(context, IN_CALL_PROMPT_CHANNEL_NAME), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null); enableVibration(false) })
    return id
}
/** The plugin's fixed notification words, said the way the app says them and in the phone's language; any other title is the request's own text. */
internal fun activityTitleWords(context: Context, title: String): String = when (title) {
    "Beacon needs approval" -> serviceText(context, "Approval needed")
    "Beacon asks" -> serviceText(context, "Question for you")
    in ActivityNotificationStrings -> serviceText(context, title)
    else -> title
}
private fun activityBodyWords(context: Context, body: String): String = when (body) {
    "Open Beacon to answer.", "Open Beacon to review the request." -> serviceText(context, body)
    else -> body
}
/** An approval's buttons carry the plugin's fixed English labels; a question's buttons are its own choices and stay as written. */
internal fun activityLabelWords(context: Context, kind: String, label: String): String = if (kind != "approval") label else when (label) {
    "Allow session" -> serviceText(context, "Allow for this chat")
    "Allow once", "Deny", "Always allow" -> serviceText(context, label)
    else -> label
}
internal val ActivityNotificationStrings = listOf("Approval needed", "Question for you", "Allow for this chat", "Allow once", "Deny", "Always allow")
internal fun nativeVisibleActions(route: JSONObject, kind: String): List<JSONObject> {
    if (noticePromptId(route) == null) return emptyList()
    val actions = route.rows("actions")
    if(!completeNativePreview(route)) return if(kind=="approval") actions.filter { it.string("value")=="deny" }.take(1) else emptyList()
    return if (kind == "approval") actions.filter { it.string("value") != "always" }.take(3) else actions.take(if(route.optBoolean("text_reply")) 2 else 3)
}

private fun activityTag(source: String, activity: String) = "native:${"$source\u0000$activity".digest()}"
fun cancelNativeActivities(context: Context, source: String) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.activeNotifications.filter { it.id == 3 && it.notification.extras.getString("native_source") == source }.forEach { manager.cancel(it.tag, it.id) }
}
private fun dismissed(context: Context, tag: String) = context.getSharedPreferences("activity-dismissals", Context.MODE_PRIVATE).contains(tag)
private fun finishNativeActivity(context:Context,tag:String) {
    val prefs=context.getSharedPreferences("activity-dismissals",Context.MODE_PRIVATE)
    val edit=prefs.edit().putLong(tag,System.currentTimeMillis())
    prefs.all.filterValues { value -> (value as? Long ?: 0)<System.currentTimeMillis()-86400000 }.keys.forEach { edit.remove(it) }
    edit.apply()
    context.getSystemService(NotificationManager::class.java).cancel(tag,3)
}

/** FCM carries no command/question content. Buttons appear only after an authenticated fetch. */
fun presentNativeActivity(context: Context, source: String, event: String, activity: String, kind: String, expires: Long, route: JSONObject? = null) {
    if (!validOpaque(source) || !validOpaque(event) || !validOpaque(activity)) return
    val app = context.applicationContext as BeaconApplication
    if (!app.push.permitsIncoming(source)) return
    val manager = context.getSystemService(NotificationManager::class.java)
    val tag = activityTag(source, activity)
    if (kind == "activity_end") { finishNativeActivity(context,tag); return }
    // Ordinary starts are already visible in the chat and required connection service notice.
    if (kind == "working") { manager.cancel(tag, 3); return }
    if (!ongoingNativeKind(kind) || expires <= System.currentTimeMillis() / 1000 || dismissed(context, tag)) return
    ensureActivityChannels(manager)
    val channel = if(kind in setOf("approval","clarify")) promptChannel(context, manager, app.calls.state.value.active) else alertingChannel(manager, notificationChannel(kind))
    val tap = Intent(context, BeaconActivity::class.java).setData(android.net.Uri.parse("hermes://activity/${"$source\u0000$event".digest()}"))
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra("push_source", source).putExtra("push_event", event)
        .putExtra("push_request_id", noticePromptId(route))
    val fallback = notificationFallback(kind) { serviceText(context, it) }
    val preview = route?.optJSONObject("preview")
    val requestId = noticePromptId(route)
    val openChatOnly = kind in setOf("approval", "clarify") && requestId == null
    val content = (preview?.string("title")?.let { boundedNotificationText(activityTitleWords(context, it), 120) }?.takeIf { it.isNotBlank() } ?: fallback.first) to
        (if (openChatOnly) serviceText(context, if (kind == "approval") "Open Beacon to review the request." else "Open Beacon to answer.")
        else preview?.string("body")?.let { boundedNotificationText(activityBodyWords(context, it), 640, preserveWhitespace = true) }?.takeIf { it.isNotBlank() } ?: fallback.second)
    val public = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_beacon_notification)
        .setContentTitle(serviceText(context, "Beacon activity")).setContentText(serviceText(context, "Open Beacon to review.")).build()
    val delete = Intent(context, NativeActivityReceiver::class.java).setAction("dismiss").setData(android.net.Uri.parse("hermes://dismiss/$tag"))
        .putExtra("tag", tag)
    val builder = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_beacon_notification).setContentTitle(content.first).setContentText(content.second)
        .setStyle(Notification.BigTextStyle().bigText(content.second)).setOngoing(true).setOnlyAlertOnce(true)
        .setCategory(if (kind == "working") Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
        .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public).setTimeoutAfter(nativeActivityTimeout(expires,System.currentTimeMillis()).coerceAtLeast(1))
        .setContentIntent(PendingIntent.getActivity(context, 0, tap, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        .setExtras(android.os.Bundle().apply { putString("native_source", source); putString("native_event", event) })
        .setDeleteIntent(PendingIntent.getBroadcast(context, 0, delete, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
    if (kind in setOf("approval", "clarify")) builder.setGroup(PROMPT_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
    if (Build.VERSION.SDK_INT >= 36) {
        builder.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) }).setShortCriticalText(serviceText(context, if (kind == "working") "Working" else "Your turn"))
    }
    fun action(value: String?, label: String, text: Boolean = false) {
        val intent = Intent(context, NativeActivityReceiver::class.java).setAction("answer")
            .setData(android.net.Uri.parse("hermes://answer/${"$source\u0000$event\u0000$requestId\u0000$value".digest()}"))
            .putExtra("request_id", requestId)
            .putExtra("source", source).putExtra("event", event).putExtra("activity", activity).putExtra("answer", value)
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or if (text) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)
        val button = Notification.Action.Builder(null, label, pending)
        if (text) button.addRemoteInput(RemoteInput.Builder("answer").setLabel(serviceText(context, "Your answer")).build())
        if (Build.VERSION.SDK_INT >= 31) button.setAuthenticationRequired(true)
        builder.addAction(button.build())
    }
    route?.let { nativeVisibleActions(it, kind) }?.forEach { action(it.string("value"), boundedNotificationText(activityLabelWords(context, kind, it.string("label")), 80)) }
    if (openChatOnly || route!=null&&!completeNativePreview(route)&&kind in setOf("approval","clarify")) {
        val label = if (openChatOnly) serviceText(context, "Open chat") else serviceText(context, "Review", "Review notification action")
        val review=Notification.Action.Builder(null,label,PendingIntent.getActivity(context,0,tap,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        if(Build.VERSION.SDK_INT>=31) review.setAuthenticationRequired(true)
        builder.addAction(review.build())
    }
    if (kind == "clarify" && requestId != null && route?.optBoolean("text_reply") == true&&completeNativePreview(route)) action(null, serviceText(context, "Answer"), true)
    try { manager.notify(tag, 3, builder.build()) } catch (_: SecurityException) { /* Notification permission may be revoked between fetch and post. */ }
}

private fun showAnswerFailure(context: Context, source: String, event: String, activity: String, allowRetry: Boolean = true) {
    if (!(context.applicationContext as BeaconApplication).push.permitsIncoming(source)) return
    val manager = context.getSystemService(NotificationManager::class.java)
    val tag = activityTag(source, activity)
    val posted = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 3 }?.notification ?: return
    if (posted.extras.getString("native_event")?.let { it != event } == true) return
    // The original full request must remain visible beside any Allow button.
    val retry = Notification.Builder.recoverBuilder(context, posted).setContentTitle(serviceText(context, "Answer not sent")).setOnlyAlertOnce(true)
    if (!allowRetry) {
        val open = posted.contentIntent ?: return
        val review = Notification.Action.Builder(null, serviceText(context, "Open Beacon"), open)
        if (Build.VERSION.SDK_INT >= 31) review.setAuthenticationRequired(true)
        val message = serviceText(context, "Couldn't send your answer. Open Beacon to answer.")
        retry.setActions(review.build()).setContentText(message).setStyle(Notification.BigTextStyle().bigText(message))
    }
    try { manager.notify(tag, 3, retry.build()) } catch (_: SecurityException) { }
}

class NativeActivityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_EMAIL_FEEDBACK) {
            if (context.getSystemService(KeyguardManager::class.java).isDeviceLocked) return
            NotificationPreviewJob.enqueueFeedback(
                context,
                intent.getStringExtra("source").orEmpty(),
                intent.getStringExtra("event").orEmpty(),
                intent.getStringExtra("verdict").orEmpty(),
            )
            return
        }
        if (intent.action == "dismiss") {
            intent.getStringExtra("tag")?.takeIf { it.startsWith("native:") }?.let {
                finishNativeActivity(context,it)
            }
            return
        }
        if (intent.action != "answer" || context.getSystemService(KeyguardManager::class.java).isDeviceLocked) return
        val answer = intent.getStringExtra("answer") ?: RemoteInput.getResultsFromIntent(intent)?.getCharSequence("answer")?.toString() ?: return
        val source=intent.getStringExtra("source").orEmpty();val event=intent.getStringExtra("event").orEmpty();val activity=intent.getStringExtra("activity").orEmpty()
        val requestId = intent.getStringExtra("request_id")
        if (requestId.isNullOrBlank()) showAnswerFailure(context, source, event, activity, allowRetry = false)
        else if (!NativeActivityActionJob.enqueue(context, source, event, answer, activity, requestId)) showAnswerFailure(context, source, event, activity)
    }

    companion object {
        const val ACTION_EMAIL_FEEDBACK = "dev.hermes.android.push.EMAIL_FEEDBACK"
    }
}

class NativeActivityActionJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        running?.cancel()
        running = scope.launch {
            try {
                while (isActive) {
                    val work = params.dequeueWork() ?: break
                    val source = work.intent.getStringExtra("source").orEmpty()
                    val event = work.intent.getStringExtra("event").orEmpty()
                    val activity = work.intent.getStringExtra("activity").orEmpty()
                    val key = Triple(source, event, activity)
                    var sent = false
                    var allowRetry = true
                    try {
                        withTimeout(20000) {
                            val app = application as BeaconApplication
                            val answer = work.intent.getStringExtra("answer").orEmpty()
                            val binding = app.push.binding(source) ?: return@withTimeout
                            val client = app.push.clientFor(binding)
                            client.bootstrap()
                            val route = client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event")
                            if (route.string("source_ref") != source || route.string("owner_id") != client.scope.owner || route.string("profile") != client.scope.profile || route.string("event_id") != event || route.string("activity_ref") != activity || route.string("kind") !in setOf("approval","clarify")) {
                                allowRetry = false
                                return@withTimeout
                            }
                            if (route.string("state") == "answered") {
                                sent = true
                                finishNativeActivity(this@NativeActivityActionJob, activityTag(source, activity))
                                return@withTimeout
                            }
                            val requestId = noticePromptId(route)
                            allowRetry = requestId != null && requestId == work.intent.getStringExtra("request_id") &&
                                route.string("state") == "pending" && route.optLong("expires_at") > System.currentTimeMillis() / 1000 && validNativeAnswer(route, answer)
                            if (!allowRetry) return@withTimeout
                            if (getSystemService(KeyguardManager::class.java).isDeviceLocked || !app.push.permitsIncoming(source)) return@withTimeout
                            val receipt = client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event/answer", "POST", json("answer" to answer, "request_id" to requestId))
                            check(receipt.string("status") == "answered" && receipt.string("event_id") == event)
                            sent = true
                            finishNativeActivity(this@NativeActivityActionJob, activityTag(source, activity))
                        }
                    } catch (e: CancellationException) { if (e !is TimeoutCancellationException) throw e }
                    catch (_: Exception) { /* User retries after a fresh event read. */ }
                    finally {
                        pending.remove(key)
                        if (!sent) showAnswerFailure(this@NativeActivityActionJob, source, event, activity, allowRetry)
                    }
                    params.completeWork(work)
                }
            } finally { if (isActive) jobFinished(params, false) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        for ((source, event, activity) in pending.toList()) {
            if (pending.remove(Triple(source, event, activity))) showAnswerFailure(this, source, event, activity)
        }
        return false
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    companion object {
        private val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<Triple<String, String, String>>()
        fun enqueue(context: Context, source: String, event: String, answer: String, activity: String, requestId: String):Boolean {
            if (!validOpaque(source) || !validOpaque(event) || !validOpaque(activity) || answer.length !in 1..1024 || !(context.applicationContext as BeaconApplication).push.permitsIncoming(source)) return false
            val scheduler=context.getSystemService(JobScheduler::class.java) ?: return false
            val key = Triple(source, event, activity)
            if (!pending.add(key)) return true
            val work=Intent().putExtra("source", source).putExtra("event", event).putExtra("answer", answer).putExtra("activity", activity).putExtra("request_id", requestId)
            fun queue(expedited:Boolean):Boolean = runCatching {
                val builder=JobInfo.Builder(7242,ComponentName(context,NativeActivityActionJob::class.java))
                val job=if(expedited&&android.os.Build.VERSION.SDK_INT>=31) builder.setExpedited(true).build() else builder.setOverrideDeadline(0).build()
                scheduler.enqueue(job,JobWorkItem(work))==JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            return (queue(true) || queue(false)).also { if (!it) pending.remove(key) }
        }
    }
}
