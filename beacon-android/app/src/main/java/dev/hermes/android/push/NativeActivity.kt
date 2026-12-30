package dev.hermes.android.push

import android.app.*
import android.app.job.*
import android.content.*
import android.os.Build
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import dev.hermes.android.BeaconActivity
import dev.hermes.android.storageFailures
import dev.hermes.android.BeaconApplication
import dev.hermes.android.CLARIFICATION_ANSWER_LIMIT
import dev.hermes.android.PROMPT_ENDED_NOTICE
import dev.hermes.android.R
import dev.hermes.android.agentphone.AGENT_PHONE_DEEP_LINK
import dev.hermes.android.agentphone.AgentPhoneLogActivity
import dev.hermes.android.agentphone.PaymentConfirmStore
import dev.hermes.android.agentphone.agentPhoneTaskDoneTitle
import dev.hermes.android.agentphone.parseAgentPhoneTaskDone
import dev.hermes.android.core.*
import dev.hermes.android.data.ServerClock
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.Locale

internal fun ongoingNativeKind(kind: String) = kind in setOf("working", "approval", "clarify")
internal fun completeNativePreview(route:JSONObject)=route.optJSONObject("preview")?.optBoolean("complete")==true
internal fun noticePromptId(route: JSONObject?): String? = (route?.opt("request_id") as? String)?.takeIf(String::isNotBlank)
internal fun noticeReviewId(route: JSONObject): String? =
    noticePromptId(route)?.let { (route.opt("review_request_id") as? String)?.takeIf(String::isNotBlank) ?: it }
internal fun noticeReviewEnded(route: JSONObject, pinned: String?): Boolean =
    (pinned != null && pinned != noticePromptId(route)) ||
        route.string("state") in setOf("settled", "answered") || noticePromptId(route) != null && route.string("state") == "expired"
internal fun validNativeAnswer(route: JSONObject, answer: String, confirmPayments: Boolean): Boolean = noticePromptId(route) != null && answer.length in 1..CLARIFICATION_ANSWER_LIMIT &&
    ((route.string("kind") == "clarify" && completeNativePreview(route)&&route.optBoolean("text_reply")) || nativeVisibleActions(route,route.string("kind"),confirmPayments).any { it.string("value") == answer })
/** An alert lasts until its request's own expiry; working notices keep the 4 h cap while job results may live one day. */
internal fun nativeActivityTimeout(expires:Long,now:Long,maxSeconds:Long=14400L):Long {
    if(expires<=now/1000) return 0
    return ((expires-now/1000).coerceAtMost(maxSeconds)*1000-now%1000).coerceAtLeast(1)
}
/**
 * A question or approval is grouped apart from the replies that pile up in the shade: Android silences a child of its own "Aggregate_AlertingSection"
 * once one app has many active notifications, which muted the one alert that can still be answered (R3-F6). The group is never a summary, so the
 * prompt keeps its own alert: `GROUP_ALERT_CHILDREN` means the child owns the sound and the heads-up.
 */
internal const val PROMPT_GROUP = "beacon-prompts"
/** Whether a request's notice makes no sound and drops nothing over the chat on screen: it asks in that chat, or, with [session] not known yet, may. */
internal fun promptStaysQuiet(shown: Scope?, account: Scope?, session: String): Boolean =
    shown != null && account != null && shownChatNotice(shown, account, session.ifBlank { shown.session })
/** During Beacon's own call a question or approval still pops up, without sound or vibration (the call has the audio). */
internal const val IN_CALL_PROMPT_CHANNEL = "hermes-prompts-in-call"
internal const val IN_CALL_PROMPT_CHANNEL_NAME = "Questions during calls"
/** The quiet in-call channel while the call is live, unless the owner changed the prompt channel's importance or sound: their choice stands. */
internal fun promptChannelFor(prompt: String, ownerChanged: Boolean, inCall: Boolean): String = if (inCall && !ownerChanged) IN_CALL_PROMPT_CHANNEL else prompt
private fun promptChannel(context: Context, manager: NotificationManager, inCall: Boolean): String {
    val prompt = promptNotificationChannel(manager, context)
    val current = manager.getNotificationChannel(prompt)
    val id = promptChannelFor(prompt, current != null && (current.hasUserSetImportance() || Build.VERSION.SDK_INT >= 30 && current.hasUserSetSound()), inCall)
    if (id == IN_CALL_PROMPT_CHANNEL && manager.getNotificationChannel(id) == null) manager.createNotificationChannel(
        NotificationChannel(IN_CALL_PROMPT_CHANNEL, serviceText(context, IN_CALL_PROMPT_CHANNEL_NAME), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null); enableVibration(false) })
    return id
}
/** The plugin's fixed notification words, said the way the app says them and in the phone's language; any other title is the request's own text. */
internal fun activityTitleWords(context: Context, title: String): String = when (title) {
    "Beacon needs approval" -> serviceText(context, "Approval needed")
    "Beacon asks" -> serviceText(context, "Question for you")
    in ActivityNotificationStrings -> serviceText(context, title)
    else -> hermesPromptLine(title) { serviceText(context, it) }
}
private fun activityBodyWords(context: Context, body: String): String = when (body) {
    "Open Beacon to answer.", "Open Beacon to review the request." -> serviceText(context, body)
    else -> body
}
/** An approval's buttons carry the plugin's fixed English labels; a question's buttons are its own choices and stay as written. */
internal fun activityLabelWords(context: Context, kind: String, label: String): String = if (kind != "approval") label else when (label) {
    "Allow session" -> serviceText(context, "Allow for this chat")
    // PLUGIN-S3: on a schedule card "always" grants every new job from then on, and its label says so.
    "Allow once", "Deny", "Always allow", "Always allow new jobs" -> serviceText(context, label)
    else -> label
}
/** 272: this alert is Hermes' card consent and the owner asked for their phone's unlock before a payment, which the shade cannot ask. */
internal fun paymentHeldInShade(route: JSONObject?, kind: String, confirmPayments: Boolean): Boolean =
    confirmPayments && kind == "approval" && route?.optBoolean("payment") == true
/** PLUGIN-S3: a schedule card's notice is titled by its kind, as the chat card is. */
internal val ActivityNotificationStrings = listOf("Approval needed", "Question for you", "Allow for this chat", "Allow once", "Deny", "Always allow",
    "Always allow new jobs", "Schedule this job?", "Change this job?")
internal fun nativeVisibleActions(route: JSONObject, kind: String, confirmPayments: Boolean): List<JSONObject> {
    if (noticePromptId(route) == null) return emptyList()
    val actions = route.rows("actions")
    // 272: with the payment switch on, a card Hermes marked offers no one-tap yes in the shade, where no unlock can be asked for;
    // Deny and Review stay, and Review answers in the app, which asks for the phone's own lock. An event from an older plugin
    // carries no mark and keeps the behaviour it had.
    if (paymentHeldInShade(route, kind, confirmPayments)) return actions.filter { it.string("value") == "deny" }.take(1)
    if(!completeNativePreview(route)) return if(kind=="approval") actions.filter { it.string("value")=="deny" }.take(1) else emptyList()
    return if (kind == "approval") actions.filter { it.string("value") != "always" }.take(3) else actions.take(if(route.optBoolean("text_reply")) 2 else 3)
}

/**
 * 270 M2, audit 22 Dec 2026: a shade tap runs only when the phone is unlocked AND Beacon's own lock is not due. The two were
 * separate checks, so "Allow once" on a command ran while the cover refused the same request one tap later.
 */
internal fun Context.shadeTapRefused(): Boolean =
    getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false || dev.hermes.android.ui.LockLeaveStore.dueNow(this)

internal fun activityTag(source: String, activity: String) = "native:${"$source\u0000$activity".digest()}"
internal fun jobEndTag(workingTag: String) = "$workingTag:end"
/** Hermes' job notice keys begin with bg-, never a phone-turn notice. */
internal fun backgroundWorkNotice(activity: String) = activity.startsWith("bg-")
internal fun waitForJobEndChat(inFront: Boolean, session: String) = inFront && session.isBlank()
internal fun jobEndSession(route: JSONObject?, previous: String?) =
    route?.string("session_id")?.takeIf(::validOpaque) ?: previous.orEmpty()
/** "3 h 5 min" with the app's existing short units; under a minute has no duration line. */
internal fun activityDuration(elapsedMillis: Long, hours: (Long) -> String, minutes: (Long) -> String): String {
    val total = elapsedMillis.coerceAtLeast(0) / 60_000
    if (total < 1) return ""
    val h = total / 60
    val m = total % 60
    return when {
        h > 0 && m > 0 -> hours(h) + " " + minutes(m)
        h > 0 -> hours(h)
        else -> minutes(m)
    }
}
internal fun endedTitle(label: String, elapsedMillis: Long, hours: (Long) -> String, minutes: (Long) -> String): String {
    val duration = activityDuration(elapsedMillis, hours, minutes)
    return if (duration.isBlank()) label else "$label \u00b7 $duration"
}
private fun endedTitle(context: Context, label: String, elapsedMillis: Long): String = endedTitle(label, elapsedMillis,
    { count -> serviceText(context, "{0} h").replace("{0}", count.toString()) },
    { count -> serviceText(context, "{0} min").replace("{0}", count.toString()) })
internal fun activityOutcomeLabel(context: Context, outcome: String): String {
    val word = when (outcome) {
        "done" -> serviceText(context, "Done")
        "failed" -> serviceText(context, "Failed")
        "stopped" -> serviceText(context, "Stopped")
        else -> serviceText(context, "Ended", "job ended")
    }
    return word.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
}
private const val JOB_END_SECONDS = 86_400L
private val postedJobEnds = android.util.LruCache<String, Pair<Long, Notification>>(64)
private fun endSeenAt(context: Context, tag: String, event: String): Long =
    context.getSharedPreferences("activity-dismissals", Context.MODE_PRIVATE).getLong("end:$tag:$event", 0)
private fun markEndSeen(context: Context, tag: String, event: String) {
    val prefs = context.getSharedPreferences("activity-dismissals", Context.MODE_PRIVATE)
    prefs.recordActivityDismissal { putLong("end:$tag:$event", System.currentTimeMillis()) }
}
@Synchronized
fun cancelNativeActivities(context: Context, source: String) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.activeNotifications.filter { it.id == 3 && it.notification.extras.getString("native_source") == source }.forEach { manager.cancel(it.tag, it.id) }
}
private fun dismissed(context: Context, tag: String) = context.getSharedPreferences("activity-dismissals", Context.MODE_PRIVATE).contains(tag)
@Synchronized
private fun finishNativeActivity(context:Context,tag:String) {
    postedJobEnds.remove(tag)
    val prefs=context.getSharedPreferences("activity-dismissals",Context.MODE_PRIVATE)
    prefs.recordActivityDismissal { putLong(tag, System.currentTimeMillis()) }
    context.getSystemService(NotificationManager::class.java).cancel(tag,3)
}

/** Above five posts a second Android drops updates, never new notices: the card that stands is gone before the next one takes its place. */
private fun NotificationManager.clearForNew(tag: String?) {
    cancel(tag, 3)
    for (i in 1..25) { if (activeNotifications.none { it.tag == tag && it.id == 3 }) return; Thread.sleep(20) }
}

internal fun workingChannel(context: Context, manager: NotificationManager): String {
    val id = "hermes-working"
    if (manager.getNotificationChannel(id) == null) manager.createNotificationChannel(NotificationChannel(id, serviceText(context, "Working"), NotificationManager.IMPORTANCE_LOW))
    return id
}

private fun activityTap(context: Context, source: String, event: String, requestId: String? = null, kind: String = "", session: String = ""): Intent =
    noticeIntent(context, source, event, kind, session).putExtra("push_request_id", requestId)

private const val ANSWER_IDENTITY = "native_answer_identity"
private const val RETRY_IDENTITY = "native_retry_identity"
private const val PROMPT_DEADLINE = "native_prompt_deadline"
private const val PROMPT_REQUEST = "native_prompt_request"
private const val PROMPT_ALERTED = "native_prompt_alerted"
private val alertedPrompts = android.util.LruCache<Pair<String, String>, Boolean>(512)

@Volatile internal var promptTextAllowed: Boolean? = null
internal val promptMessageTextKey = androidx.datastore.preferences.core.stringPreferencesKey(dev.hermes.android.data.ALERT_MESSAGE_TEXT)
private val promptTextReady = kotlinx.coroutines.CompletableDeferred<Unit>()

internal fun initializePromptText(allowed: Boolean) {
    if (promptTextAllowed == null) promptTextAllowed = allowed
    promptTextReady.complete(Unit)
}

internal suspend fun promptMessageText(app: BeaconApplication): Boolean {
    if (promptTextAllowed == false) return false
    return try { app.preferences.data.first()[promptMessageTextKey] != "off" && promptTextAllowed != false }
    catch (e: CancellationException) { throw e } catch (_: Exception) { false }
}
private fun shadeButtonRefused(typed: Boolean): Boolean = !typed && promptTextAllowed == false
private const val RETRY_WINDOW = dev.hermes.android.data.ProjectionCache.MAX_AGE / 2

private fun activityDeleteIntent(context: Context, tag: String, source: String, event: String, clarify: Boolean,
                                 deadline: Long, identity: String? = null): PendingIntent {
    val delete = Intent(context, NativeActivityReceiver::class.java).setAction("dismiss")
        .setData(android.net.Uri.parse("hermes://dismiss/$tag/$event/${identity.orEmpty()}/$deadline"))
        .putExtra("tag", tag).putExtra("source", source).putExtra("event", event).putExtra(ANSWER_IDENTITY, identity)
        .putExtra("clarification", clarify)
        .putExtra("deadline", if (clarify) deadline else 0L)
    return PendingIntent.getBroadcast(context, 0, delete, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

private fun activityNotice(context: Context, channel: String, kind: String, tag: String, source: String, event: String,
                           title: String, text: String, tap: Intent? = null, contentIntent: PendingIntent? = null,
                           deadline: Long = 0L, identity: String? = null): Notification.Builder {
    val public = Notification.Builder(context, channel).setSmallIcon(noticeBadgeIcon(kind)).setColor(BEACON_NOTICE_GOLD)
        .setContentTitle(serviceText(context, "Beacon activity")).setContentText(serviceText(context, "Open Beacon to review.")).build()
    val content = contentIntent ?: PendingIntent.getActivity(context, 0, requireNotNull(tap), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    return Notification.Builder(context, channel).setSmallIcon(noticeBadgeIcon(kind)).setColor(BEACON_NOTICE_GOLD)
        .setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
        .setCategory(Notification.CATEGORY_PROGRESS).setOnlyAlertOnce(true)
        .setVisibility(alertVisibility(title, text)).setPublicVersion(public)
        .setContentIntent(content)
        .setDeleteIntent(activityDeleteIntent(context, tag, source, event, kind == "clarify", deadline, identity))
        .setExtras(android.os.Bundle().apply {
            putString("native_source", source); putString("native_event", event)
            if (identity != null) putString(ANSWER_IDENTITY, identity)
        })
}

internal fun createdAtMillis(value: String?): Long = runCatching {
    Math.multiplyExact(requireNotNull(value?.toLongOrNull()?.takeIf { it in 1..9_999_999_999L }), 1_000L)
}.getOrDefault(0L)
internal fun routeEndedAtMillis(route: JSONObject?): Long {
    val value = route?.opt("ended_at")
    return createdAtMillis(when (value) { is Number -> value.toLong().toString(); is String -> value; else -> null })
}

/** Hermes' [createdAt] on this phone's clock, which Android's own timer counts with; [now] when it is missing or not in the past. */
internal fun phoneTime(createdAt: Long, offset: Long, now: Long): Long = (createdAt - offset).takeIf { createdAt > 0 && it in 1..now } ?: now

internal fun activityChatTitle(context: Context, route: JSONObject): String = hermesSessionTitle(
    route.string("chat_title"), dev.hermes.android.ui.historyRowSource(route.string("chat_source"), route.string("created_source")),
) { serviceText(context, it) }

/** FCM carries no command/question content. Buttons appear only after an authenticated fetch. */
fun presentNativeActivity(context: Context, source: String, event: String, activity: String, kind: String, expires: Long, route: JSONObject? = null, ownTurn: Boolean = false, createdAt: Long = 0L, outcome: String = "unknown", messageText: Boolean = false, formattedChatTitle: String? = null) {
    presentNativeActivityDetail(context, source, event, activity, kind, expires, route, ownTurn, createdAt, outcome,
        endedAt = routeEndedAtMillis(route), messageText = messageText, formattedChatTitle = formattedChatTitle)
}

@Synchronized
internal fun presentNativeActivityDetail(context: Context, source: String, event: String, activity: String, kind: String, expires: Long,
    route: JSONObject? = null, ownTurn: Boolean = false, createdAt: Long = 0L, outcome: String = "unknown",
    endedAt: Long = 0L, messageText: Boolean = false, formattedChatTitle: String? = null, firstArrival: Boolean = false) {
    if (!validOpaque(source) || !validOpaque(event) || !validOpaque(activity)) return
    val app = context.applicationContext as BeaconApplication
    if (!app.push.permitsIncoming(source)) return
    // 483: `expires_at` is the sending Hermes' seconds, so the card's deadline and its timeout are counted on that Hermes' clock.
    val origin = app.push.sourceScope(source)?.origin.orEmpty()
    val hermesNow = ServerClock.nowMillis(origin)
    val offset = ServerClock.offsetMillis(origin)
    val manager = context.getSystemService(NotificationManager::class.java)
    if (kind == "agent_phone_task_done") {
        val task = parseAgentPhoneTaskDone(route) ?: return
        if (expires <= hermesNow / 1000) return
        ensureActivityChannels(manager, context)
        val title = boundedNotificationText(agentPhoneTaskDoneTitle(task, dev.hermes.android.data.currentAssistantName) { serviceText(context, it) }, 120)
        val ready = task.state == "ready"
        val body = if (ready) "" else serviceText(context, task.reason ?: "Open Beacon to see it.")
        val open = if (ready) Intent(Intent.ACTION_VIEW, android.net.Uri.parse(AGENT_PHONE_DEEP_LINK), context, BeaconActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP) else AgentPhoneLogActivity.intent(context, null)
        val notice = activityNotice(context, alertingChannel(manager, notificationChannel(kind), context), if (task.state == "failed") "failed" else kind, activityTag(source, activity), source, event,
            title, body, contentIntent = PendingIntent.getActivity(context, activityTag(source, activity).hashCode(),
                open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(false).setAutoCancel(true).setCategory(Notification.CATEGORY_STATUS)
            .setTimeoutAfter(nativeActivityTimeout(expires, hermesNow).coerceAtLeast(1))
            .quietly(false).build()
        if (app.push.postArrival(source, event) { manager.notify(activityTag(source, activity), 3, notice); true })
            noticeAttempt { DeliveryLog.recordArrival(context, kind, event) }
        return
    }
    val ownTag = activityTag(source, activity)
    val background = backgroundWorkNotice(activity)
    val folded = manager.activeNotifications.firstOrNull { posted ->
        val extras = posted.notification.extras
        posted.id == 3 && extras.getString("native_source") == source && extras.getString("native_kind") == "working" &&
            extras.getBoolean("native_own_turn") &&
            (extras.getString("native_prompt_activity") == activity || kind in setOf("approval", "clarify") &&
                extras.getString("native_prompt_activity").isNullOrBlank() &&
                (extras.getString("native_activity")?.let { activity.startsWith("$it-") } == true ||
                    route?.string("session_id")?.takeIf(String::isNotBlank) == extras.getString("native_session") && !extras.getString("native_session").isNullOrBlank()))
    }
    val endTag = jobEndTag(ownTag)
    val ending = if (kind == "activity_end") folded?.notification
        ?: manager.activeNotifications.firstOrNull { it.id == 3 && it.tag == ownTag }?.notification else null
    if (kind == "activity_end" && !background) {
        val question = ending?.extras?.takeIf {
            !it.getBoolean("native_approval") && !it.getString("native_prompt_activity").isNullOrBlank()
        }
        val visibleEvent = question?.getString("native_event")
        val endingPrompt = question?.getString("native_prompt_activity")
        val promptEvent = if (endingPrompt != null && endingPrompt != activity) visibleEvent ?: event
            else event.removePrefix("settled-")
        if (visibleEvent == promptEvent || hasKeptClarification(context, source, promptEvent))
            changeClarificationAnswer(context, source, promptEvent, ClarificationChange.Ended)
        if (event.startsWith("settled-") && endingPrompt == activity && visibleEvent != promptEvent) return
    }
    if (kind == "activity_end" && folded != null && folded.notification.extras.getString("native_prompt_activity") == activity) {
        finishNativeActivity(context, ownTag)
        val previous = folded.notification
        val workEvent = previous.extras.getString("native_work_event").orEmpty()
        val workExpires = previous.extras.getLong("native_work_expires")
        val resumed = activityNotice(context, workingChannel(context, manager), "working", folded.tag, source, workEvent,
            serviceText(context, "Working"), serviceText(context, "Open Beacon to review."), activityTap(context, source, workEvent,
                kind = "working", session = previous.extras.getString("native_session").orEmpty()))
            .setOngoing(true).setWhen(previous.`when`).setShowWhen(true).setUsesChronometer(true)
            .setTimeoutAfter(nativeActivityTimeout(workExpires, hermesNow).coerceAtLeast(1))
            .addExtras(workExtras("working", previous.extras.getString("native_activity"), workEvent, previous.extras.getString("native_session"), workExpires))
        applyLiveProgress(resumed, previous, null)
        if (Build.VERSION.SDK_INT >= 36) resumed.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) }).setShortCriticalText(serviceText(context, "Working"))
        manager.clearForNew(folded.tag)
        try { manager.notify(folded.tag, 3, resumed.build()) } catch (_: SecurityException) { }
        if (Build.VERSION.SDK_INT >= 36) LiveUpdateRefreshJob.ensure(context)
        return
    }
    val tag = if (kind in setOf("approval", "clarify")) folded?.tag ?: ownTag else ownTag
    val chatTitle = if (route != null && messageText && !dev.hermes.android.ui.LockLeaveStore.dueNow(context)) {
        (formattedChatTitle ?: activityChatTitle(context, route)).takeIf(String::isNotBlank)?.let { boundedNotificationText(it, 120) }
    } else null
    if (kind == "activity_end") {
        val postedEnd = if (background) manager.activeNotifications.firstOrNull { it.id == 3 && it.tag == endTag }?.notification else null
        val pendingEnd = if (background && postedEnd == null) postedJobEnds.get(endTag)
            ?.takeIf { System.currentTimeMillis() - it.first in 0L..500L }?.second else null
        val previous = postedEnd ?: pendingEnd ?: ending
        if (!background) keepRunningReply(tag, null)
        // A real end carries its outcome. Without one this is the clock's own late read: it never replaces a result, brings a swiped one
        // back or shows a job's end by itself. The finished mark is read because Android lists a posted notice only a moment later.
        // A request's own end never carries one and always clears its card.
        val prompt = !previous?.extras?.getString("native_prompt_activity").isNullOrBlank()
        if (outcome == "unknown" && !prompt && (dismissed(context, tag) || background && previous == null)) return
        if (!background) {
            finishNativeActivity(context, tag)
            // 255: a reply that ended well is told by its own notice, so its clock just goes.
            if (app.calls.uiVisible || outcome == "done" || previous == null || previous.extras.getString("native_kind") !in setOf("working", "ended")) return
            val now = System.currentTimeMillis()
            val finishedAt = phoneTime(createdAt, offset, now)
            val title = endedTitle(context, activityOutcomeLabel(context, outcome), finishedAt - previous.`when`)
            val ended = activityNotice(context, workingChannel(context, manager), "working", tag, source, event, title,
                serviceText(context, "Open Beacon to review."), activityTap(context, source, event,
                    kind = "activity_end", session = previous.extras.getString("native_session").orEmpty()))
                .setWhen(previous.`when`).setShowWhen(false)
                .setAutoCancel(true)
                .setTimeoutAfter(nativeActivityTimeout(previous.extras.getLong("native_work_expires"), hermesNow).coerceAtLeast(1))
                .addExtras(workExtras("ended", previous.extras.getString("native_activity"), previous.extras.getString("native_work_event"), previous.extras.getString("native_session"), previous.extras.getLong("native_work_expires"), ownTurn = false)
                    .apply { putBoolean("android.requestPromotedOngoing", false) }).build()
            manager.clearForNew(tag)
            try { manager.notify(tag, 3, ended) } catch (_: SecurityException) { }
            return
        }
        val updating = previous?.extras?.getString("native_end_event") == event
        if (dismissed(context, endTag)) return
        if (postedEnd?.extras?.getString("native_end_event") == event && endSeenAt(context, tag, event) == 0L)
            markEndSeen(context, tag, event)
        if (endSeenAt(context, tag, event) > 0 && !updating || updating && route == null) return
        val session = jobEndSession(route, previous?.extras?.getString("native_session"))
        if (firstArrival && waitForJobEndChat(app.calls.uiVisible || ShownChat.scope != null, session)) return
        val chat = app.push.sourceScope(source)?.takeIf { session.isNotBlank() }?.session(session)
        // The chat on the screen says itself that its job ended.
        if (chat != null && shownChatNotice(ShownChat.scope, chat, session) && !dev.hermes.android.ui.LockLeaveStore.locked) {
            finishNativeActivity(context, tag)
            finishNativeActivity(context, endTag)
            markEndSeen(context, tag, event)
            return
        }
        if (!updating) finishNativeActivity(context, tag)
        else if (session == previous?.extras?.getString("native_session").orEmpty() &&
            (chatTitle == null || chatTitle == previous?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString())) return
        val now = System.currentTimeMillis()
        val start = createdAt.takeIf { it > 0 }?.coerceAtMost(now) ?: previous?.`when`?.takeIf { it in 1..now } ?: now
        val elapsed = if (createdAt > 0 && endedAt > 0) endedAt - createdAt else now - start
        val title = endedTitle(context, activityOutcomeLabel(context, outcome), elapsed)
        val body = chatTitle ?: serviceText(context, "Open Beacon to review.")
        val builder = activityNotice(context, workingChannel(context, manager), "working", endTag, source, event, title, body,
            activityTap(context, source, event, kind = "activity_end", session = session))
            .setWhen(start).setShowWhen(false).setAutoCancel(true)
            .setTimeoutAfter(nativeActivityTimeout(expires, hermesNow, JOB_END_SECONDS).coerceAtLeast(1))
            .addExtras(workExtras("ended", previous?.extras?.getString("native_activity") ?: activity, event, session.ifBlank { null }, expires, ownTurn = false)
                .apply { putBoolean("android.requestPromotedOngoing", false); putBoolean("native_background_job", true); putString("native_end_event", event); putString(NOTICE_CHAT_EXTRA, chat?.key) })
        try {
            val notice = builder.build()
            manager.notify(endTag, 3, notice)
            postedJobEnds.put(endTag, now to notice)
            if (manager.activeNotifications.any { it.id == 3 && it.tag == endTag && it.notification.extras.getString("native_end_event") == event })
                markEndSeen(context, tag, event)
        } catch (_: SecurityException) { }
        return
    }
    if (kind == "working" && app.calls.uiVisible && !background) {
        val current = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 3 }?.notification
        if (current?.extras?.getString("native_prompt_activity").isNullOrBlank()) manager.cancel(tag, 3)
        return
    }
    if (!ongoingNativeKind(kind) || expires <= hermesNow / 1000 || dismissed(context, ownTag)) return
    ensureActivityChannels(manager, context)
    val channel = if (kind == "working") workingChannel(context, manager)
        else if(kind in setOf("approval","clarify")) promptChannel(context, manager, app.calls.state.value.active) else alertingChannel(manager, notificationChannel(kind), context)
    val fallback = notificationFallback(kind) { serviceText(context, it) }
    val prompt = kind in setOf("approval", "clarify")
    val showPromptText = messageText && promptTextAllowed != false
    val requestId = noticePromptId(route)
    val active = manager.activeNotifications
    val previous = active.firstOrNull { it.tag == tag && it.id == 3 }?.notification
    val same = if (prompt) active.firstOrNull {
        it.id == 3 && it.notification.extras.getString("native_source") == source &&
            it.notification.extras.getString("native_event") == event &&
            it.notification.extras.getString("native_prompt_activity") == activity
    }?.notification?.extras else previous?.extras?.takeIf { it.getString("native_event") == event }
    if (prompt && same?.getString(RETRY_IDENTITY) != null) return
    if (prompt && requestId == null && same != null &&
        (!same.getString(PROMPT_REQUEST).isNullOrBlank() || !same.getString("native_session").isNullOrBlank() ||
            route?.string("session_id").isNullOrBlank())) return
    val preview = route?.optJSONObject("preview").takeIf { showPromptText || kind == "working" }
    val tap = activityTap(context, source, event, requestId, kind = kind, session = route?.string("session_id").orEmpty())
    val openChatOnly = kind in setOf("approval", "clarify") && requestId == null
    // 270 M2: while Beacon's own lock is due the shade shows the public words and one Review action, as the phone notice does.
    val locked = kind in setOf("approval", "clarify") && dev.hermes.android.ui.LockLeaveStore.dueNow(context)
    val contentBody = when {
        openChatOnly -> serviceText(context, if (kind == "approval") "Open Beacon to review the request." else "Open Beacon to answer.")
        background && chatTitle != null -> chatTitle
        else -> preview?.string("body")?.let { boundedNotificationText(dev.hermes.android.ui.withSessionNames(activityBodyWords(context, it), serviceText(context, "Earlier chat"), inCode = true), 640, preserveWhitespace = true) }?.takeIf { it.isNotBlank() } ?: fallback.second
    }
    val content = if (locked) fallback
    else (preview?.string("title")?.let { boundedNotificationText(activityTitleWords(context, it), 120) }?.takeIf { it.isNotBlank() } ?: fallback.first) to contentBody
    val verifiedOwn = ownTurn || previous?.extras?.getBoolean("native_own_turn") == true
    if (kind == "working" && !verifiedOwn && !background) return
    val promoted = kind != "working" || verifiedOwn
    val timeout = nativeActivityTimeout(expires, hermesNow).coerceAtLeast(1)
    val promptDeadline = if (kind == "clarify" || kind == "approval") same?.getLong(PROMPT_DEADLINE)?.takeIf { it > 0 }
        ?: (SystemClock.elapsedRealtime() + timeout) else 0L
    val identity = if (kind == "clarify") same?.getString(ANSWER_IDENTITY) ?: java.util.UUID.randomUUID().toString() else null
    val builder = activityNotice(context, channel, kind, tag, source, event, content.first, content.second, tap,
        deadline = promptDeadline, identity = identity)
        .setOngoing(true)
        .setCategory(if (kind == "working") Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS)
        .setTimeoutAfter(timeout)
    if (!locked && showPromptText && chatTitle != null && prompt) builder.setSubText(chatTitle)
    // Only a waiting request folds into the reply's clock: a job's clock or result in the same chat is a notice of its own, and a job folds nothing.
    if (kind == "working" && !background && (previous == null || previous.extras.getString("native_prompt_activity").isNullOrBlank())) {
        val prompt = manager.activeNotifications.firstOrNull { posted ->
            posted.id == 3 && posted.tag != tag && posted.notification.extras.getString("native_source") == source &&
                !posted.notification.extras.getString("native_prompt_activity").isNullOrBlank() &&
                (posted.notification.extras.getString("native_prompt_activity")?.startsWith("$activity-") == true ||
                    route?.string("session_id")?.takeIf(String::isNotBlank) == posted.notification.extras.getString("native_session") && !posted.notification.extras.getString("native_session").isNullOrBlank())
        }
        if (prompt != null) {
            val now = System.currentTimeMillis()
            val start = previous?.`when`?.takeIf { it > 0 } ?: phoneTime(createdAt, offset, now)
            val promptExtras = prompt.notification.extras
            val deadline = promptExtras.getLong(PROMPT_DEADLINE)
            val promptIdentity = promptExtras.getString(ANSWER_IDENTITY) ?: prompt.tag
            val joined = Notification.Builder.recoverBuilder(context, prompt.notification).setWhen(start).setShowWhen(true).setUsesChronometer(true).setOnlyAlertOnce(true)
                .quietly()
                .setDeleteIntent(activityDeleteIntent(context, tag, source, promptExtras.getString("native_event").orEmpty(),
                    !promptExtras.getBoolean("native_approval"), deadline, promptIdentity))
                .addExtras(workExtras("working", activity, event, route?.string("session_id"), expires, keepPrompt = true)
                    .apply { putString(ANSWER_IDENTITY, promptIdentity) })
            applyLiveProgress(joined, previous, route, waiting = true, approval = prompt.notification.extras.getBoolean("native_approval"))
            if (Build.VERSION.SDK_INT >= 36) joined.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) }).setShortCriticalText(serviceText(context, "Your turn"))
            manager.clearForNew(tag)
            try { manager.notify(tag, 3, joined.buildForPrompt(deadline)); manager.cancel(prompt.tag, 3) } catch (_: SecurityException) { }
            if (Build.VERSION.SDK_INT >= 36) LiveUpdateRefreshJob.ensure(context)
            return
        }
    }
    if (kind == "working" && previous?.extras?.getString("native_prompt_activity")?.isNotBlank() == true) {
        val kept = previous.rebuildPrompt(context, tag).addExtras(android.os.Bundle().apply { putBoolean("native_own_turn", true) })
        if (Build.VERSION.SDK_INT >= 36) kept.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) }).setShortCriticalText(serviceText(context, "Your turn"))
        try { manager.notify(tag, 3, kept.buildForPrompt(previous.extras.getLong(PROMPT_DEADLINE))) } catch (_: SecurityException) { }
        return
    }
    if (prompt) builder.addExtras(android.os.Bundle().apply {
        putString("native_prompt_activity", activity)
        putString(PROMPT_REQUEST, requestId)
        putLong("native_prompt_expires", expires)
        putLong(PROMPT_DEADLINE, promptDeadline)
        putString("native_session", route?.string("session_id"))
        putBoolean("native_approval", kind == "approval")
    })
    if (kind in setOf("approval", "clarify") && folded != null) {
        builder.setWhen(folded.notification.`when`).setShowWhen(true).setUsesChronometer(true)
            .addExtras(workExtras("working", folded.notification.extras.getString("native_activity"), folded.notification.extras.getString("native_work_event"), folded.notification.extras.getString("native_session"), folded.notification.extras.getLong("native_work_expires"), prompt = activity))
        applyLiveProgress(builder, folded.notification, route, waiting = true, approval = kind == "approval")
    }
    if (kind == "working") {
        val now = System.currentTimeMillis()
        val start = previous?.`when`?.takeIf { it > 0 } ?: phoneTime(createdAt, offset, now)
        builder.setWhen(start).setShowWhen(true).setUsesChronometer(true)
            .addExtras(workExtras("working", activity, event, route?.string("session_id") ?: previous?.extras?.getString("native_session"), expires, ownTurn = verifiedOwn))
        if (background) builder.addExtras(android.os.Bundle().apply { putBoolean("native_background_job", true) })
        applyLiveProgress(builder, previous, route)
    }
    val alreadyAlerted = prompt && (same?.getBoolean(PROMPT_ALERTED) == true || alertedPrompts.get(source to event) == true)
    val ring = prompt && !alreadyAlerted &&
        (!promptStaysQuiet(ShownChat.scope, app.push.sourceScope(source), route?.string("session_id").orEmpty()) || dev.hermes.android.ui.LockLeaveStore.locked)
    // Its words reach a request that was heard under this tag: it changes in place, and its banner stays up to be read.
    val changesHeard = previous?.extras?.getString("native_prompt_activity") == activity && !previous.isQuiet
    if (prompt) (if (ring || changesHeard) builder.setGroup(PROMPT_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN) else builder.quietly())
        .setOnlyAlertOnce(!ring)
        .addExtras(android.os.Bundle().apply { putBoolean(PROMPT_ALERTED, ring || alreadyAlerted) })
    if (Build.VERSION.SDK_INT >= 36 && promoted) {
        builder.addExtras(android.os.Bundle().apply { putBoolean("android.requestPromotedOngoing", true) }).setShortCriticalText(serviceText(context, if (kind == "working") "Working" else "Your turn"))
    }
    fun action(value: String?, label: String, text: Boolean = false) {
        val intent = Intent(context, NativeActivityReceiver::class.java).setAction("answer")
            .setData(android.net.Uri.parse("hermes://answer/${"$source\u0000$event\u0000$requestId\u0000$value".digest()}"))
            .putExtra("request_id", requestId)
            .putExtra("source", source).putExtra("event", event).putExtra("activity", activity).putExtra("answer", value)
            .putExtra(ANSWER_IDENTITY, identity).putExtra("answer_session", route?.string("session_id"))
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or if (text) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)
        val button = Notification.Action.Builder(null, label, pending)
        if (text) button.addRemoteInput(RemoteInput.Builder("answer").setLabel(serviceText(context, "Your answer")).build())
        if (Build.VERSION.SDK_INT >= 31) button.setAuthenticationRequired(true)
        builder.addAction(button.build())
    }
    val confirmPayments = PaymentConfirmStore.enabled(context)
    if (!locked && showPromptText) route?.let { nativeVisibleActions(it, kind, confirmPayments) }?.forEach { action(it.string("value"), boundedNotificationText(activityLabelWords(context, kind, it.string("label")), 80)) }
    if (prompt && (locked || !showPromptText || openChatOnly || route != null && (paymentHeldInShade(route, kind, confirmPayments) || !completeNativePreview(route)))) {
        val label = if (openChatOnly) serviceText(context, "Open chat") else serviceText(context, "Review", "Review notification action")
        val review=Notification.Action.Builder(null,label,PendingIntent.getActivity(context,0,tap,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        if(Build.VERSION.SDK_INT>=31) review.setAuthenticationRequired(true)
        builder.addAction(review.build())
    }
    if (!locked && showPromptText && kind == "clarify" && requestId != null && route?.optBoolean("text_reply") == true&&completeNativePreview(route)) action(null, serviceText(context, "Answer"), true)
    if (prompt && folded != null && folded.notification.extras.getString("native_prompt_activity") != activity) manager.clearForNew(tag)
    try {
        manager.notify(tag, 3, builder.buildForPrompt(promptDeadline))
        if (ring) alertedPrompts.put(source to event, true)
        if (tag != ownTag) manager.cancel(ownTag, 3)
        previous?.extras?.takeIf { !it.getBoolean("native_approval") && !it.getString("native_prompt_activity").isNullOrBlank() }
            ?.getString("native_event")?.takeIf { it != event }
            ?.let { changeClarificationAnswer(context, source, it, ClarificationChange.Ended) }
    } catch (_: SecurityException) { /* Notification permission may be revoked between fetch and post. */ }
    if (kind == "working" && verifiedOwn && Build.VERSION.SDK_INT >= 36) LiveUpdateRefreshJob.ensure(context)
}

/** Whose chat asks could not be read: a request kept quiet for the chat on the screen is heard after all. */
@Synchronized
internal fun ringUnreadRequest(context: Context, source: String, event: String) {
    val app = context.applicationContext as BeaconApplication
    if (!app.push.permitsIncoming(source) || alertedPrompts.get(source to event) == true) return
    val now = ServerClock.nowMillis(app.push.sourceScope(source)?.origin.orEmpty()) / 1000
    val manager = context.getSystemService(NotificationManager::class.java)
    val quiet = manager.activeNotifications.firstOrNull { posted ->
        val notice = posted.notification
        posted.id == 3 && notice.isQuiet && !notice.extras.getBoolean(PROMPT_ALERTED) &&
            notice.extras.getString("native_source") == source && notice.extras.getString("native_event") == event && notice.extras.getString("native_session").isNullOrBlank() &&
            notice.extras.getString("native_prompt_activity")?.let { !dismissed(context, activityTag(source, it)) } == true &&
            !dismissed(context, posted.tag) && notice.extras.getLong("native_prompt_expires") > now
    } ?: return
    try {
        manager.notify(quiet.tag, 3, quiet.notification.heard().rebuildPrompt(context, quiet.tag)
            .setGroup(PROMPT_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN).setOnlyAlertOnce(false)
            .addExtras(android.os.Bundle().apply { putBoolean(PROMPT_ALERTED, true) })
            .buildForPrompt(quiet.notification.extras.getLong(PROMPT_DEADLINE)))
        alertedPrompts.put(source to event, true)
    } catch (_: SecurityException) { }
}

/**
 * Keeps one progress bar's segments monotonic and advances them no faster than every fifteen seconds. An [approval] leaves a mark at its
 * place. While a request is [waiting] its full words stay: Android's bar would cut a command that Allow is offered for.
 */
private fun applyLiveProgress(builder: Notification.Builder, previous: Notification?, route: JSONObject?, waiting: Boolean = false, approval: Boolean = false) {
    val oldSegments = previous?.extras?.getInt("native_live_segments", 0)?.coerceIn(0, LIVE_UPDATE_MAX_SEGMENTS) ?: 0
    val oldAt = previous?.extras?.getLong("native_live_update_at", 0L) ?: 0L
    val wanted = nextLiveUpdateSegments(oldSegments, route)
    val now = SystemClock.elapsedRealtime()
    // The mark stands where the turn asked: the request is posted anyway, so it takes the count it came with at once.
    val advance = wanted > oldSegments && (approval || liveUpdateAllowed(oldAt, now))
    val segments = if (advance) wanted else oldSegments
    val updatedAt = if (advance) now else oldAt
    // An approval is posted twice, first without its detail: the second post starts from the marks as they were before this request.
    val again = approval && !previous?.extras?.getString("native_prompt_activity").isNullOrBlank()
    val oldMarks = previous?.extras?.getIntArray(if (again) "native_live_marks_before" else "native_live_marks")?.toList().orEmpty()
    val marks = if (approval) liveUpdateMarks(oldMarks, segments) else oldMarks
    builder.addExtras(android.os.Bundle().apply {
        putInt("native_live_segments", segments)
        putLong("native_live_update_at", updatedAt)
        putIntArray("native_live_marks", marks.toIntArray())
        if (approval) putIntArray("native_live_marks_before", oldMarks.toIntArray())
    })
    if (Build.VERSION.SDK_INT >= 36 && segments > 0 && !waiting) LiveUpdateSdk36.apply(builder, segments, marks)
}

/** Ends, a cancel included, record when they happened: a notice finished since [since] is not posted again. */
private fun finishedSince(context: Context, tag: String, since: Long) =
    context.getSharedPreferences("activity-dismissals", Context.MODE_PRIVATE).getLong(tag, 0) >= since

internal const val RECOVER_CLARIFICATION = "dev.hermes.android.RECOVER_CLARIFICATION"

internal fun keptClarificationKind(source: String, event: String, legacy: Boolean = false): String =
    "clarification-answer-${"$source\u0000$event".digest()}" + if (legacy) "" else "-card"

internal suspend fun keptClarificationText(cache: dev.hermes.android.data.ProjectionCache, scope: Scope,
                                          source: String, event: String): String? =
    cache.read(scope, keptClarificationKind(source, event))?.substringAfter('\n')
        ?: cache.read(scope, keptClarificationKind(source, event, legacy = true))

private enum class ClarificationChange { Retry, Recover, Ended, Swiped, Confirmed }
private const val CLARIFICATION_STORE_FAILED = Long.MIN_VALUE
private val clarificationWrites = Mutex()
private val clarificationJobs = CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures)

// A wall timestamp from a previous build exceeds even the longest retry. Treat it as expired.
internal fun promptRemaining(deadline: Long, elapsed: Long): Long =
    (deadline - elapsed).takeIf { it in 1L..RETRY_WINDOW } ?: 0L
internal fun clarificationTimedOut(deadline: Long, elapsed: Long): Boolean = deadline > 0L && promptRemaining(deadline, elapsed) == 0L

private fun Notification.rebuildPrompt(context: Context, tag: String) = Notification.Builder.recoverBuilder(context, this).also { builder ->
    val deadline = extras.getLong(PROMPT_DEADLINE)
    // An older delete intent may still consider the immediate timeout a swipe.
    if (!extras.getBoolean("native_approval") && deadline > RETRY_WINDOW + SystemClock.elapsedRealtime()) builder.setDeleteIntent(activityDeleteIntent(context, tag,
        extras.getString("native_source").orEmpty(), extras.getString("native_event").orEmpty(), true, deadline, extras.getString(ANSWER_IDENTITY)))
}

private fun Notification.Builder.buildForPrompt(deadline: Long): Notification {
    if (deadline > 0) setTimeoutAfter(promptRemaining(deadline, SystemClock.elapsedRealtime()).coerceAtLeast(1))
    return build()
}

private fun activityDismissals(context: Context) = context.getSharedPreferences("activity-dismissals", Context.MODE_PRIVATE)
private fun android.content.SharedPreferences.recordActivityDismissal(action: android.content.SharedPreferences.Editor.() -> Unit) {
    synchronized(this) {
        val now = System.currentTimeMillis()
        val editor = edit().apply(action)
        if (now - getLong("pruned_at", 0L) >= 3_600_000L) {
            all.forEach { (key, value) ->
                val written = (value as? Long) ?: (value as? String)?.substringBefore('|')?.toLongOrNull()
                if (written != null && now - written > dev.hermes.android.data.ProjectionCache.MAX_AGE) editor.remove(key)
            }
            editor.putLong("pruned_at", now)
        }
        editor.apply()
    }
}

private fun hasKeptClarification(context: Context, source: String, event: String): Boolean =
    activityDismissals(context).contains("kept:${keptClarificationKind(source, event)}")

private fun NotificationManager.clarificationRow(source: String, event: String): StatusBarNotification? =
    activeNotifications.firstOrNull {
        val extras = it.notification.extras
        it.id == 3 && extras.getString("native_source") == source && extras.getString("native_event") == event &&
            !extras.getString("native_prompt_activity").isNullOrBlank()
    }

private fun changeClarificationAnswer(context: Context, source: String, event: String, change: ClarificationChange, identity: String = ""): Job {
    if (change == ClarificationChange.Swiped && validOpaque(source) && validOpaque(event)) {
        val key = keptClarificationKind(source, event)
        activityDismissals(context).recordActivityDismissal { putLong("swiped:$identity:$key", System.currentTimeMillis()) }
    }
    return clarificationJobs.launch { keepClarificationAnswer(context, source, event, change, identity) }
}

internal suspend fun confirmClarificationAnswer(context: Context, source: String, event: String) = withContext(Dispatchers.IO) {
    keepClarificationAnswer(context, source, event, ClarificationChange.Confirmed)
}

internal suspend fun confirmClarificationAnswer(context: Context, scope: Scope, request: String) = withContext(Dispatchers.IO) {
    val wanted = "${scope.key}\u0000$request".digest()
    for ((key, value) in activityDismissals(context).all) {
        if (!key.startsWith("kept:")) continue
        val parts = (value as? String)?.split('|', limit = 4) ?: continue
        if (parts.size == 4 && parts[1] == wanted)
            keepClarificationAnswer(context, parts[2], parts[3], ClarificationChange.Confirmed)
    }
}

internal fun answeredClarificationEvent(route: JSONObject, scope: Scope, source: String, event: String): Boolean =
    route.string("state") == "answered" && route.string("kind") == "clarify" && route.string("source_ref") == source &&
        route.string("event_id") == event && route.string("owner_id") == scope.owner && route.string("profile") == scope.profile

private suspend fun clarificationWasAnswered(app: BeaconApplication, scope: Scope, source: String, event: String): Boolean =
    withTimeoutOrNull(2_500L) {
        try {
            val client = app.push.clientForSource(source)?.takeIf { it.scope == scope } ?: return@withTimeoutOrNull false
            try { answeredClarificationEvent(client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event"), scope, source, event) }
            finally { client.closeNative() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    } == true

/** The first line records the card's identity, followed by the person's exact words. */
private suspend fun keepClarificationAnswer(context: Context, source: String, event: String, change: ClarificationChange,
                                            identity: String = "", answer: String? = null, requestId: String? = null,
                                            session: String = ""): Long? {
    val app = context.applicationContext as BeaconApplication
    if (!validOpaque(event) || !app.push.permitsIncoming(source)) return null
    val scope = app.push.sourceScope(source) ?: return null
    val key = keptClarificationKind(source, event)
    val recoveryTag = "native:$key"
    val prefs = activityDismissals(context)
    val ended = "ended:$key"
    val confirmed = "confirmed:$key"
    val index = "kept:$key"
    val manager = context.getSystemService(NotificationManager::class.java)
    fun swiped(owner: String) = "swiped:$owner:$key"
    var recovery: Pair<String, Long>? = null
    try {
        val retryDeadline = clarificationWrites.withLock {
            val now = System.currentTimeMillis()
            when (change) {
                ClarificationChange.Confirmed -> {
                    prefs.recordActivityDismissal { putLong(confirmed, now); remove(index) }
                    val legacy = keptClarificationKind(source, event, legacy = true)
                    app.cache.delete(scope, key)
                    app.cache.delete(scope, legacy)
                    manager.cancel(recoveryTag, 3)
                    manager.cancel("native:$legacy", 3)
                    return@withLock null
                }
                ClarificationChange.Swiped -> {
                    val saved = app.cache.read(scope, key)
                    if (saved != null && (saved.substringBefore('\n') == identity || identity == recoveryTag)) {
                        app.cache.delete(scope, key)
                        prefs.recordActivityDismissal { remove(index) }
                        manager.cancel(recoveryTag, 3)
                    }
                    return@withLock null
                }
                ClarificationChange.Ended -> prefs.recordActivityDismissal { putLong(ended, now) }
                ClarificationChange.Retry, ClarificationChange.Recover -> Unit
            }
            if (prefs.contains(confirmed) || prefs.contains(swiped(identity))) return@withLock null
            var saved = app.cache.read(scope, key)
            val offered = answer?.let { "$identity\n$it" }
            if (offered != null && saved != offered) {
                app.cache.write(scope, key, offered)
                saved = app.cache.read(scope, key)
                if (saved != offered) return@withLock null
            }
            if (saved == null || prefs.contains(swiped(saved.substringBefore('\n'))) || !app.push.permitsIncoming(source)) return@withLock null
            val savedAt = app.cache.updatedAt(scope, key) ?: return@withLock null
            val owner = if (session.isNotBlank() && !requestId.isNullOrBlank()) "${scope.session(session).key}\u0000$requestId".digest() else ""
            if (offered != null && (owner.isNotEmpty() || !prefs.contains(index)))
                prefs.recordActivityDismissal { putString(index, "$savedAt|$owner|$source|$event") }
            val maxAge = dev.hermes.android.data.ProjectionCache.MAX_AGE
            if (change == ClarificationChange.Retry && !prefs.contains(ended) && savedAt + RETRY_WINDOW > now) {
                manager.cancel(recoveryTag, 3)
                return@withLock savedAt + RETRY_WINDOW
            }
            recovery = saved to (savedAt + maxAge)
            null
        }
        val (saved, deadline) = recovery ?: return retryDeadline
        if (clarificationWasAnswered(app, scope, source, event)) {
            confirmClarificationAnswer(context, source, event)
            return null
        }
        clarificationWrites.withLock {
            val owner = saved.substringBefore('\n')
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0 || prefs.contains(confirmed) || prefs.contains(swiped(owner)) ||
                !app.push.permitsIncoming(source) || app.push.sourceScope(source) != scope || app.cache.read(scope, key) != saved) return@withLock
            val tap = activityTap(context, source, event).setAction(RECOVER_CLARIFICATION)
            val notice = activityNotice(context, workingChannel(context, manager), "clarify", recoveryTag, source, event,
                serviceText(context, "Answer not sent"), serviceText(context, "Open Beacon to review."), tap, identity = owner)
            manager.notify(recoveryTag, 3, notice.setTimeoutAfter(remaining).build())
        }
    } catch (e: CancellationException) { throw e }
    catch (error: Exception) {
        if (dev.hermes.android.handleStorageFailure(error)) return CLARIFICATION_STORE_FAILED
    }
    return null
}

private fun showAnswerFailure(context: Context, source: String, event: String, activity: String, allowRetry: Boolean = true,
                              answer: String? = null, requestId: String? = null, typed: Boolean = false, answerIdentity: String? = null,
                              answerSession: String = ""): Job =
    clarificationJobs.launch {
        val app = context.applicationContext as BeaconApplication
        if (shadeButtonRefused(typed) || !app.push.permitsIncoming(source)) return@launch
        val since = System.currentTimeMillis()
        val manager = context.getSystemService(NotificationManager::class.java)
        val ownTag = activityTag(source, activity)
        val initial = notificationStorage { manager.clarificationRow(source, event) }
        val cardIdentity = answerIdentity ?: notificationStorage { initial?.notification?.extras?.getString(ANSWER_IDENTITY) } ?: initial?.tag ?: ownTag
        val session = answerSession.ifBlank { notificationStorage { initial?.notification?.extras?.getString("native_session") }.orEmpty() }
        val keeps = allowRetry && answer != null && !requestId.isNullOrBlank()
        var ended = !allowRetry || initial == null
        val retryDeadline = if (typed && answer != null) {
            val change = when {
                !allowRetry -> ClarificationChange.Ended
                initial == null -> ClarificationChange.Recover
                else -> ClarificationChange.Retry
            }
            val saved = notificationStorage { keepClarificationAnswer(context, source, event, change, cardIdentity, answer, requestId, session) }
            val deadline = saved?.takeUnless { it == CLARIFICATION_STORE_FAILED }
            if (allowRetry && deadline == null && (saved != CLARIFICATION_STORE_FAILED || initial == null)) return@launch
            deadline?.let { SystemClock.elapsedRealtime() + (it - System.currentTimeMillis()).coerceIn(1L, RETRY_WINDOW) }
        } else null
        val retryIdentity = if (keeps) "$source\u0000$event\u0000$requestId\u0000$cardIdentity\u0000$answer".digest() else ""
        var offered: Long? = null
        withContext(Dispatchers.Main) { notificationStorage {
            untilShown {
                if (shadeButtonRefused(typed)) return@untilShown false
                val active = manager.clarificationRow(source, event)?.takeIf {
                    (it.tag == ownTag || it.notification.extras.getString("native_prompt_activity") == activity) &&
                        (!typed || (it.notification.extras.getString(ANSWER_IDENTITY) ?: it.tag) == cardIdentity)
                }
                if (active == null) {
                    if (typed && !ended) {
                        ended = true
                        changeClarificationAnswer(context, source, event, ClarificationChange.Recover, cardIdentity)
                    }
                    return@untilShown false
                }
                val tag = active.tag
                val posted = active.notification
                if (!allowRetry && posted.`when` != (offered ?: posted.`when`.also { offered = it })) return@untilShown false
                val title = serviceText(context, if (allowRetry) "Answer not sent" else PROMPT_ENDED_NOTICE)
                val told = if (keeps) posted.extras.getString(RETRY_IDENTITY) == retryIdentity
                    else posted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title
                val publicWords = if (promptTextAllowed != true || notificationStorage { dev.hermes.android.ui.LockLeaveStore.dueNow(context) } != false)
                    serviceText(context, "Open Beacon to review.") else null
                if (told && (publicWords == null || posted.extras.hasPublicPromptText(publicWords))) return@untilShown false
                val retry = posted.rebuildPrompt(context, tag).setContentTitle(title).setOnlyAlertOnce(true)
                val deadline = if (told || retryDeadline == null) posted.extras.getLong(PROMPT_DEADLINE) else retryDeadline
                if (!allowRetry) {
                    val open = posted.contentIntent ?: return@untilShown false
                    val review = Notification.Action.Builder(null, serviceText(context, "Open Beacon"), open)
                    if (Build.VERSION.SDK_INT >= 31) review.setAuthenticationRequired(true)
                    retry.setActions(review.build()).addExtras(android.os.Bundle().apply { putBoolean(ANSWER_KEPT, true); putString(RETRY_IDENTITY, null) })
                } else if (keeps) {
                    val again = Intent(context, NativeActivityReceiver::class.java).setAction("answer")
                        .setData(android.net.Uri.parse("hermes://answer/$retryIdentity"))
                        .putExtra("request_id", requestId)
                        .putExtra("source", source).putExtra("event", event).putExtra("activity", activity)
                        .putExtra(ANSWER_IDENTITY, cardIdentity).putExtra("answer_session", session)
                        .putExtra(if (typed) "typed" else "answer", answer)
                    val send = Notification.Action.Builder(null, serviceText(context, "Send again"),
                        PendingIntent.getBroadcast(context, 1, again, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                    if (Build.VERSION.SDK_INT >= 31) send.setAuthenticationRequired(true)
                    if (retryDeadline != null) retry.setDeleteIntent(activityDeleteIntent(context, tag, source, event, true, deadline, cardIdentity))
                    retry.setActions(send.build()).addExtras(android.os.Bundle().apply {
                        putBoolean(ANSWER_KEPT, true)
                        putString(RETRY_IDENTITY, retryIdentity)
                        if (retryDeadline != null) putLong(PROMPT_DEADLINE, deadline)
                    })
                }
                if (publicWords != null) retry.setSubText(null).setContentText(publicWords).setStyle(Notification.BigTextStyle().bigText(publicWords))
                if (finishedSince(context, tag.orEmpty(), since) || finishedSince(context, ownTag, since)) return@untilShown false
                manager.postBeaconNotice(tag, 3, retry.buildForPrompt(deadline))
            }?.join()
        } }
    }

/** A notice whose title and one button say what became of an answer. Those two hold no private words, so a repost keeps them;
 *  the body may still hold the request's, and a typed answer lives only in the button. */
private const val ANSWER_KEPT = "native_answer_kept"

internal fun android.os.Bundle.hasPublicPromptText(words: String): Boolean =
    getCharSequence(Notification.EXTRA_TEXT)?.toString() == words &&
        getCharSequence(Notification.EXTRA_SUB_TEXT).isNullOrEmpty()

/**
 * 270 Should 1: Hermes' own approvals and questions keep their private words when they were posted while Beacon was open. Once
 * the lock is due they are said again in the words the cover allows, and only once, so nothing rings a second time. A request joined to the Working notice carries the prompt too.
 * One look of [untilShown]: true when a notice in [shown] did not say the public words yet and was posted.
 */
internal fun repostPromptsWithoutText(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val since = System.currentTimeMillis()
    untilShown { promptTextAllowed == false && repostNativeNoticesPublic(context, manager, manager.activeNotifications, since, textOff = true) }
}

@Synchronized
internal fun repostNativeNoticesPublic(context: Context, manager: NotificationManager, shown: Array<StatusBarNotification>, since: Long, textOff: Boolean = false): Boolean {
    val words = serviceText(context, "Open Beacon to review.")
    var posted = false
    shown.filter { it.id == 3 && (!it.notification.extras.getString("native_prompt_activity").isNullOrBlank() ||
        it.notification.extras.getBoolean("native_background_job")) }
        // 501: a typed answer's notice goes first, ahead of the burst that makes Android drop updates.
        .sortedByDescending { it.notification.extras.getBoolean(ANSWER_KEPT) }
        .forEach { current ->
            val extras = current.notification.extras
            // Already covered: a post that changes nothing still fills Android's limit.
            val title = serviceText(context, "Beacon activity")
            val reviewText = serviceText(context, "Review", "Review notification action")
            val alreadyGeneric = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title &&
                current.notification.actions?.singleOrNull()?.title?.toString() == reviewText
            val keepActions = extras.getBoolean(ANSWER_KEPT) || extras.getBoolean("native_background_job")
            if (extras.hasPublicPromptText(words) && (!textOff || keepActions || alreadyGeneric)) return@forEach
            val builder = current.notification.rebuildPrompt(context, current.tag).setContentText(words).setSubText(null)
                .setStyle(Notification.BigTextStyle().bigText(words)).setOnlyAlertOnce(true)
            if (!keepActions) current.notification.contentIntent?.let { open ->
                builder.setContentTitle(title)
                val review = Notification.Action.Builder(null, reviewText, open)
                if (Build.VERSION.SDK_INT >= 31) review.setAuthenticationRequired(true)
                builder.setActions(review.build())
            }
            if (textOff) builder.quietly()
            val public = builder.buildForPrompt(extras.getLong(PROMPT_DEADLINE))
            val prompt = extras.getString("native_prompt_activity")
            val source = extras.getString("native_source").orEmpty()
            // A notice finished since the lock fell due is not painted back.
            if (finishedSince(context, current.tag.orEmpty(), since) || !prompt.isNullOrBlank() && finishedSince(context, activityTag(source, prompt), since)) return@forEach
            try { manager.notify(current.tag, current.id, public); posted = true } catch (_: SecurityException) { }
        }
    // A missed call keeps its title and buttons and loses only its reason; one opened or swiped away since [shown] stays away.
    shown.filter { it.id == 2 && it.notification.group == MISSED_CALL_GROUP && !it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).isNullOrEmpty() }.forEach { call ->
        val bare = Notification.Builder.recoverBuilder(context, call.notification).setContentText("").setStyle(Notification.BigTextStyle().bigText("")).setOnlyAlertOnce(true).build()
        if (manager.activeNotifications.any { it.id == 2 && it.tag == call.tag }) try { manager.notify(call.tag, 2, bare); posted = true } catch (_: SecurityException) { }
    }
    return posted
}

private fun workExtras(
    kind: String, activity: String?, event: String?, session: String?, expires: Long,
    ownTurn: Boolean = true, prompt: String? = null, keepPrompt: Boolean = false,
): android.os.Bundle = android.os.Bundle().apply {
    putString("native_kind", kind); putString("native_activity", activity)
    putString("native_work_event", event); putString("native_session", session)
    putLong("native_work_expires", expires); putBoolean("native_own_turn", ownTurn)
    if (!keepPrompt) putString("native_prompt_activity", prompt)
}

@Synchronized
internal fun cancelReadJobEnds(context: Context, chat: String) {
    val manager = context.getSystemService(NotificationManager::class.java)
    val tags = manager.activeNotifications.filter {
        it.id == 3 && it.notification.extras.getString("native_end_event") != null && it.notification.extras.getString(NOTICE_CHAT_EXTRA) == chat
    }.map { it.tag }.toSet() + postedJobEnds.snapshot().filterValues { it.second.extras.getString(NOTICE_CHAT_EXTRA) == chat }.keys
    for (tag in tags) finishNativeActivity(context, tag)
}

internal fun JobScheduler.enqueueNow(context: Context, id: Int, service: Class<out JobService>, work: Intent, expedited: Boolean = false): Boolean = runCatching {
    val builder = JobInfo.Builder(id, ComponentName(context, service))
    val job = if (expedited && Build.VERSION.SDK_INT >= 31) builder.setExpedited(true).build() else builder.setOverrideDeadline(0).build()
    enqueue(job, JobWorkItem(work)) == JobScheduler.RESULT_SUCCESS
}.getOrDefault(false)

class NativeActivityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "dismiss") {
            val tag = intent.getStringExtra("tag")?.takeIf { it.startsWith("native:") } ?: return
            postedJobEnds.remove(tag)
            val source = intent.getStringExtra("source").orEmpty()
            val event = intent.getStringExtra("event").orEmpty()
            val expired = clarificationTimedOut(intent.getLongExtra("deadline", 0L), SystemClock.elapsedRealtime())
            if (intent.getBooleanExtra("clarification", false)) {
                hold(changeClarificationAnswer(context, source, event,
                    if (expired) ClarificationChange.Ended else ClarificationChange.Swiped, intent.getStringExtra(ANSWER_IDENTITY) ?: tag))
            }
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!expired && manager.activeNotifications.none {
                    it.id == 3 && it.tag == tag && event.isNotBlank() && (it.notification.extras.getString("native_event") != event ||
                        intent.getStringExtra(ANSWER_IDENTITY)?.let { identity -> it.notification.extras.getString(ANSWER_IDENTITY) != identity } == true)
                }) finishNativeActivity(context, tag)
            return
        }
        if (intent.action == LOCK_DUE_REPOST) { hold(LockDueNotices.due(context)); return }
        if (intent.action != "answer") return
        hold(clarificationJobs.launch { answer(context, intent) })
    }

    private suspend fun answer(context: Context, intent: Intent) {
        // 501: only typed words are kept behind Send again; after a failed button tap both buttons stay.
        val typed = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("answer")?.toString()
            ?: intent.getStringExtra("typed")
        val answer = typed ?: intent.getStringExtra("answer") ?: return
        if (typed == null && promptTextAllowed == null) promptTextReady.await()
        if (shadeButtonRefused(typed != null)) return
        val source=intent.getStringExtra("source").orEmpty();val event=intent.getStringExtra("event").orEmpty();val activity=intent.getStringExtra("activity").orEmpty()
        val requestId = intent.getStringExtra("request_id")
        val answerIdentity = if (typed != null) intent.getStringExtra(ANSWER_IDENTITY) ?: intent.getStringExtra("answer_tag")
            ?: context.getSystemService(NotificationManager::class.java).clarificationRow(source, event)?.let {
                it.notification.extras.getString(ANSWER_IDENTITY) ?: it.tag
            } ?: activityTag(source, activity) else null
        val answerSession = intent.getStringExtra("answer_session").orEmpty()
        if (typed != null && (typed.length > CLARIFICATION_ANSWER_LIMIT || requestId.isNullOrBlank())) {
            keepClarificationAnswer(context, source, event, ClarificationChange.Recover, answerIdentity.orEmpty(), typed, requestId, answerSession)
            return
        }
        // The tap is never silent: the notice comes back saying the answer was not sent, and works again after the unlock.
        if (context.shadeTapRefused()) {
            if (!requestId.isNullOrBlank()) showAnswerFailure(context, source, event, activity, answer = answer, requestId = requestId, typed = typed != null, answerIdentity = answerIdentity, answerSession = answerSession).join()
            return
        }
        if (requestId.isNullOrBlank()) showAnswerFailure(context, source, event, activity, allowRetry = false).join()
        else if (!NativeActivityActionJob.enqueue(context, source, event, answer, activity, requestId, typed, answerIdentity, answerSession))
            showAnswerFailure(context, source, event, activity, answer = typed, requestId = requestId, typed = typed != null, answerIdentity = answerIdentity, answerSession = answerSession).join()
    }

    /** 501: the looks outlast [onReceive], so the broadcast is held open for them, 4 s at most; Android's own limit is 10. */
    private fun hold(job: Job?) {
        if (job == null) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main + storageFailures).launch {
            try { withTimeoutOrNull(4_000) { job.join() } }
            finally { pending?.finish() }
        }
    }

}

class NativeActivityActionJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures)
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        dev.hermes.android.data.PhoneMetrics.jobRan()
        running?.cancel()
        running = scope.launch {
            try {
                while (isActive) {
                    val work = params.dequeueWork() ?: break
                    val source = work.intent.getStringExtra("source").orEmpty()
                    val event = work.intent.getStringExtra("event").orEmpty()
                    val activity = work.intent.getStringExtra("activity").orEmpty()
                    val key = Triple(source, event, activity)
                    val answerIdentity = work.intent.getStringExtra(ANSWER_IDENTITY) ?: work.intent.getStringExtra("answer_tag")
                    val answerSession = work.intent.getStringExtra("answer_session").orEmpty()
                    val typed = work.intent.getStringExtra("typed")
                    var sent = false
                    var allowRetry = true
                    var refusedLength = false
                    try {
                        withTimeout(20000) {
                            val app = application as BeaconApplication
                            if (typed == null && promptTextAllowed == null) promptTextReady.await()
                            if (shadeButtonRefused(typed != null)) return@withTimeout
                            val answer = work.intent.getStringExtra("answer").orEmpty()
                            val binding = app.push.binding(source) ?: return@withTimeout
                            val client = app.push.clientFor(binding)
                            client.bootstrap()
                            val route = client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event")
                            if (route.string("source_ref") != source || route.string("owner_id") != client.scope.owner || route.string("profile") != client.scope.profile || route.string("event_id") != event || route.string("activity_ref") != activity || route.string("kind") !in setOf("approval","clarify")) {
                                allowRetry = false
                                return@withTimeout
                            }
                            val clarification = route.string("kind") == "clarify"
                            suspend fun settle() {
                                sent = true
                                if (clarification) withContext(NonCancellable) { notificationStorage { confirmClarificationAnswer(this@NativeActivityActionJob, source, event) } }
                                presentNativeActivity(this@NativeActivityActionJob, source, event, activity, "activity_end", 0)
                            }
                            if (route.string("state") == "answered") { settle(); return@withTimeout }
                            val requestId = noticePromptId(route)
                            allowRetry = requestId != null && requestId == work.intent.getStringExtra("request_id") &&
                                route.string("state") == "pending" && route.optLong("expires_at") > ServerClock.nowSeconds(client.scope.origin) &&
                                validNativeAnswer(route, answer, PaymentConfirmStore.enabled(this@NativeActivityActionJob))
                            if (!allowRetry) return@withTimeout
                            if (shadeButtonRefused(typed != null) || shadeTapRefused() || !app.push.permitsIncoming(source)) return@withTimeout
                            val receipt = client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event/answer", "POST", json("answer" to answer, "request_id" to requestId))
                            check(receipt.string("status") == "answered" && receipt.string("event_id") == event)
                            settle()
                        }
                    } catch (e: CancellationException) { if (e !is TimeoutCancellationException) throw e }
                    catch (e: dev.hermes.android.data.ApiFailure) {
                        if (e.status == 404 || e.status == 410) allowRetry = false
                        refusedLength = e.status == 413 || e.message == "Bounded answer required"
                    }
                    catch (_: Exception) { /* User retries after a fresh event read. */ }
                    finally {
                        pending.remove(key)
                        // 501: a typed answer that failed here keeps its words too. NonCancellable: a stopped job still says so.
                        // Once the lock is due a tapped choice is kept the same way, so no choice stays readable.
                        if (!sent) withContext(NonCancellable + Dispatchers.Main) {
                            val answer = typed ?: work.intent.getStringExtra("answer")
                                ?.takeIf { notificationStorage { dev.hermes.android.ui.LockLeaveStore.dueNow(this@NativeActivityActionJob) } != false }
                            showAnswerFailure(this@NativeActivityActionJob, source, event, activity, allowRetry && !refusedLength,
                                answer, work.intent.getStringExtra("request_id"), typed = typed != null, answerIdentity = answerIdentity, answerSession = answerSession)
                                .join()
                        }
                    }
                    params.completeWork(work)
                }
            } finally { if (isActive) jobFinished(params, false) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        for (key in pending.keys.toList()) {
            val (typed, requestId, answerIdentity, answerSession) = pending.remove(key) ?: continue
            showAnswerFailure(this, key.first, key.second, key.third, answer = typed, requestId = requestId, typed = typed != null, answerIdentity = answerIdentity, answerSession = answerSession)
        }
        return false
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    companion object {
        /** The answers on their way: the typed words, if they were typed, and the request they answer. */
        private data class PendingAnswer(val words: String?, val request: String, val identity: String?, val session: String)
        private val pending = java.util.concurrent.ConcurrentHashMap<Triple<String, String, String>, PendingAnswer>()
        fun enqueue(context: Context, source: String, event: String, answer: String, activity: String, requestId: String,
                    typed: String? = null, answerIdentity: String? = null, answerSession: String = ""): Boolean {
            if (!validOpaque(source) || !validOpaque(event) || !validOpaque(activity) || answer.length !in 1..CLARIFICATION_ANSWER_LIMIT || !(context.applicationContext as BeaconApplication).push.permitsIncoming(source)) return false
            val scheduler=context.getSystemService(JobScheduler::class.java) ?: return false
            val key = Triple(source, event, activity)
            if (pending.putIfAbsent(key, PendingAnswer(typed, requestId, answerIdentity, answerSession)) != null) return true
            val work=Intent().putExtra("source", source).putExtra("event", event).putExtra("answer", answer).putExtra("activity", activity).putExtra("request_id", requestId).putExtra("typed", typed)
                .putExtra(ANSWER_IDENTITY, answerIdentity).putExtra("answer_session", answerSession)
            return (scheduler.enqueueNow(context, 7242, NativeActivityActionJob::class.java, work, expedited = true) ||
                scheduler.enqueueNow(context, 7242, NativeActivityActionJob::class.java, work)).also { if (!it) pending.remove(key) }
        }
    }
}
