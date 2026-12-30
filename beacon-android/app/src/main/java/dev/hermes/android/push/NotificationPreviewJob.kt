package dev.hermes.android.push
import android.app.Notification
import android.app.NotificationManager
import android.app.job.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.hermes.android.BeaconApplication
import dev.hermes.android.assistantProfileOf
import dev.hermes.android.core.*
import dev.hermes.android.data.*
import dev.hermes.android.ui.writeNotificationGlance
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlinx.coroutines.flow.first
import dev.hermes.android.preferences
/** 264's line: Hermes names the page "Phones", and the phone names the phone that joined, so both read the phone's own language. */
internal const val DeviceLinkedLine = "A phone signed in to your Hermes. Open Phones to review it."
/** 264's named line: translated on its own, then filled, the way 177 fills its range template. */
internal const val DeviceLinkedNamed = "{0} signed in to your Hermes. Open Phones to review it."
/** 264: the joined phone's name in the phone's own sentence; the unnamed line when Hermes sent no name with the notice. */
internal fun deviceLinkedBody(name: String, text: (String) -> String = { it }): String {
    val phone = name.trim().take(60)
    return if (phone.isEmpty()) text(DeviceLinkedLine) else text(DeviceLinkedNamed).replace("{0}", phone)
}
internal const val REMOVE_PHONE_EXTRA = "remove_phone"
internal const val REMOVE_PHONE_NOTICE_EXTRA = "remove_phone_notice"
/** 264: Remove opens Phones on the confirm for the phone that joined, behind the same locks. An older plugin names no phone, so no Remove. */
internal fun removePhoneAction(context: Context, noticeTag: String, device: String): NotificationCompat.Action? {
    if (!validOpaque(device)) return null
    val intent = Intent(context, dev.hermes.android.BeaconActivity::class.java).setData(android.net.Uri.parse("hermes://phone/$device/remove"))
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(REMOVE_PHONE_EXTRA, device).putExtra(REMOVE_PHONE_NOTICE_EXTRA, noticeTag)
    val pending = android.app.PendingIntent.getActivity(context, 0, intent, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Action.Builder(dev.hermes.android.R.drawable.ic_beacon_logo, serviceText(context, "Remove"), pending).build()
}
/**
 * 243, 264: the words an alert takes from the phone rather than from Hermes' own line, or null to keep the route's. A phone that
 * joined is named by the phone, in its own translated sentence; a pairing request is not a phone at all — its `reason` is the
 * platform the stranger wrote from — so it keeps Hermes' own pair, which names no phone and says only that Hermes holds the request.
 */
internal fun noticeWords(kind: String, reason: String, translate: Boolean, words: (String) -> String = { it }): Pair<String, String>? = when (kind) {
    "device_linked" -> notificationFallback(kind, words).first to deviceLinkedBody(reason, words)
    "pairing_request" -> notificationFallback(kind, words)
    else -> if (translate) notificationFallback(kind, words) else null
}
fun notificationFallback(kind: String, words: (String) -> String = { it }): Pair<String, String> {
    val (title, body) = when (kind) {
        "working" -> "Working" to "{0} is working on your chat."
        "failure" -> "Work failed" to "Open Beacon to see what went wrong."
        "completion" -> "Reply ready" to "A reply is ready."
        "approval" -> "Approval needed" to "A chat needs your approval before continuing."
        "clarify" -> "Question for you" to "A chat needs your answer before continuing."
        "task_result" -> "Task update" to "A task has an update. Open Beacon to review it."
        "test" -> "Notification test" to "Test notification received."
        // 264: the owner's other phones hear that a phone signed in to their Hermes.
        "device_linked" -> "New phone added" to DeviceLinkedLine
        // 243/469: a stranger asked to talk to Hermes on another platform; the card can approve the request by id or deny it
        // only through the guarded clear-pending path.
        "pairing_request" -> "Someone new wants to talk" to "Approve or deny it in Beacon."
        "incoming_call" -> "Call" to "Open Beacon to see the call."
        else -> "Activity" to "Open Beacon to see it."
    }
    return "Beacon · ${words(title)}" to words(body).replace("{0}", dev.hermes.android.data.currentAssistantName)
}
/** R3-F4: the chat the screen shows right now (Beacon in front on it, nothing over it), or null. The chat screen's owner keeps it. */
object ShownChat { @Volatile var scope: Scope? = null }
/** R3-F4: a reply or thread post of the chat on screen shows there itself, so no alert covers it (Telegram). */
internal fun shownChatNotice(shown: Scope?, account: Scope, session: String): Boolean = shown != null && session.isNotBlank() &&
    shown.sameAccount(account) && shown.profile == account.profile && shown.session == session
/**
 * Whether Hermes' words keep a quiet alert quiet. One that came quietly because Beacon was open stays quiet, except an important one (Root's
 * rule: an "Important from…" alert is never quieted by Beacon being open; the push cannot say so, its route can). One that came quietly
 * because it was old or part of a burst stays quiet.
 */
internal fun updateStaysQuiet(postedQuiet: Boolean, oldOrBurst: Boolean, important: Boolean): Boolean = postedQuiet && (oldOrBurst || !important)
/** The words a single-use code arrives with, in English and Arabic; the code itself is 4–8 digits on the same line (273). */
private val CODE_WORDS = Regex("""(?i)\b(?:code|otp|passcode|one[- ]time|verification|pin)\b""")
private val ARABIC_CODE_WORDS = Regex("رمز|كود|التحقق")
private val CODE_DIGITS = Regex("""(?<!\d)\d{4,8}(?!\d)""")
private const val ARABIC_INDIC_DIGITS = "٠١٢٣٤٥٦٧٨٩"

/**
 * Whether these words hold a sign-in or bank code: 4–8 digits (Arabic-Indic ones count) on a line that names one, in English or Arabic.
 * An alert that does is posted as secret, so nothing of it shows on the lock screen, whatever the phone's own setting.
 */
internal fun holdsSingleUseCode(text: String): Boolean = text.lineSequence().any { line ->
    (CODE_WORDS.containsMatchIn(line) || ARABIC_CODE_WORDS.containsMatchIn(line)) &&
        CODE_DIGITS.containsMatchIn(line.map { digit -> ARABIC_INDIC_DIGITS.indexOf(digit).takeIf { it >= 0 }?.let { '0' + it } ?: digit }.joinToString(""))
}

/** An alert's lock-screen visibility: secret when its words hold a code, private (its public version) otherwise. */
internal fun alertVisibility(title: String, body: String): Int =
    if (holdsSingleUseCode("$title $body")) Notification.VISIBILITY_SECRET else Notification.VISIBILITY_PRIVATE

internal const val CAR_READ_DEFERRED_EXTRA = "beacon_car_read_deferred"

/** Whether the first reply alert sounds at once or waits for the fetched preview (car read-aloud with message text on). */
internal enum class FirstReplyAlert { Alert, Hold }

internal fun firstReplyAlert(reply: Boolean, messageText: Boolean, carReadAloud: Boolean, alreadySilent: Boolean): FirstReplyAlert =
    if (reply && messageText && carReadAloud && !alreadySilent) FirstReplyAlert.Hold else FirstReplyAlert.Alert

/** What a held first alert does when the preview lands: sound the real text, or release the generic alert once and stay silent after it. */
internal enum class HeldAlertRelease { None, PreviewUpdate, ReleaseThenSilent }

internal fun heldAlertRelease(held: Boolean, carActive: Boolean, secret: Boolean): HeldAlertRelease = when {
    !held -> HeldAlertRelease.None
    carActive && !secret -> HeldAlertRelease.PreviewUpdate
    else -> HeldAlertRelease.ReleaseThenSilent
}

/** Whether an active notice is still the held first alert this preview owns (cleared or replaced notices are left alone). */
internal fun heldAlertOwns(noticeEvent: String?, event: String, deferred: Boolean): Boolean = deferred && noticeEvent == event

/**
 * The one way a held first alert is released when its preview cannot sound the real text: re-notify it once with sound and
 * the deferred mark cleared. False when there is nothing left to release (already sounded, replaced, or another event).
 */
private fun releaseDeferredAlert(context: Context, manager: NotificationManager, tag: String, event: String): Boolean {
    val posted = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }?.notification ?: return false
    if (!heldAlertOwns(posted.extras.getString(NOTICE_EVENT_EXTRA), event, posted.extras.getBoolean(CAR_READ_DEFERRED_EXTRA))) return false
    val released = NotificationCompat.Builder(context, posted)
        .setGroup(null).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
        .setOnlyAlertOnce(false).quietly(false)
        .addExtras(android.os.Bundle().apply { putBoolean(CAR_READ_DEFERRED_EXTRA, false) })
        .apply { posted.publicVersion?.let(::setPublicVersion) }
        .build()
    return try { manager.notify(tag, 1, released); true } catch (_: SecurityException) { false }
}

/** A scheduled task preview stores the assistant's result, leaving schedule metadata in the notification only. */
internal fun notificationGlancePreview(kind: String, resultBody: String, body: String): String =
    if (kind == "task_result") resultBody else body

/** The posted alert with Hermes' words. androidx's copy keeps the group but not the quiet alert behavior, so a quiet alert would peek on this update. */
internal fun previewUpdate(context: Context, posted: Notification, title: String, body: String, important: Boolean = false): NotificationCompat.Builder =
    NotificationCompat.Builder(context, posted).setContentTitle(title).setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body)).setOnlyAlertOnce(true)
        .quietly(updateStaysQuiet(posted.isQuiet, posted.extras.getBoolean(QUIET_ALERT_EXTRA) || posted.extras.getBoolean(QUIET_DELIVERY_EXTRA), important), posted.group)
        .setVisibility(alertVisibility(title, body))
fun boundedNotificationText(value: String, limit: Int, preserveWhitespace:Boolean=false): String {
    require(limit >= 2)
    val filtered = value.filter { !it.isISOControl() || it == '\n' || it == '\t' }
    val cleaned=if(preserveWhitespace) filtered else filtered.replace(Regex("\\s+"), " ").trim()
    if (cleaned.length <= limit) return cleaned
    val end = if (Character.isHighSurrogate(cleaned[limit - 2])) limit - 2 else limit - 1
    return cleaned.take(end) + "…"
}
fun matchesNotificationRoute(route: JSONObject, source: String, event: String, scope: Scope, conversation: String, kind: String): Boolean =
    route.string("source_ref") == source && route.string("event_id") == event && route.string("owner_id") == scope.owner &&
        route.string("profile") == scope.profile && route.string("conversation_ref") == conversation && route.string("kind") == kind
fun isEmailAlertNotificationRoute(route: JSONObject, source: String, event: String, scope: Scope, conversation: String): Boolean =
    route.optBoolean("email_alert") && validOpaque(conversation) && matchesNotificationRoute(route, source, event, scope, conversation, "task_result")

internal const val EMAIL_FEEDBACK_PATH = "/api/plugins/beacon/mobile/proactive/feedback"

/** Private text is fetched only from the encrypted registered owner binding. */
internal suspend fun refreshNotificationPreview(context: Context, source: String, event: String, conversation: String, kind: String, carried: JSONObject? = null,
                                       tick: String = "", activity: String = "", jobEnd: JobEndNotice? = null) {
    if (kind == "incoming_call") return // The incoming/missed card owns its actions and fixed deadline.
    if (!validOpaque(source) || !validOpaque(event) || !validOpaque(conversation)) return
    if (kind !in setOf("failure", "completion", "approval", "clarify", "task_result", "test", "device_linked", "pairing_request", "incoming_call", "working", "activity_end", "agent_phone_task_done")) return
    val app = context.applicationContext as BeaconApplication
    // Prompts read their route for identity and navigation, and a notice that writes its chat's copy still reads the route.
    val manager = context.getSystemService(NotificationManager::class.java)
    val quietTick = tickDelivery(kind, tick, activity) == TickDelivery.QUIET
    val tag = if (quietTick) activityTag(source, activity) else pushNoticeTag(source, event, conversation, kind)
    val noticeId = if (quietTick) TICK_NOTICE_ID else 1
    fun active(id: Int) = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == id }
    // Android lists a notice a moment after notify() returns; words that came with the push get here first.
    suspend fun listed() = withTimeoutOrNull(1_000) { while (active(noticeId) == null) delay(50); true } == true
    var presentedEnd = false
    try {
    val messageText = context.applicationContext.preferences.data.first().let(dev.hermes.android.data.AppPreferences::read).alertMessageText
    if (!noticeReadsRoute(kind, messageText, activity)) return
    if ((!ongoingNativeKind(kind) && kind !in setOf("task_result", "activity_end", "agent_phone_task_done") && !listed()) || !app.push.permitsIncoming(source)) return
    val binding = app.push.binding(source) ?: return
    val scope = Scope(trustedOrigin(binding.getString("origin")), binding.getString("owner"), binding.getString("profile"), nativeProvider = binding.string("native_provider"))
    fun authorized() = app.push.binding(source)?.toString() == binding.toString() && app.auth.read(scope.origin).authorizesPushSource(scope)
    if (!authorized()) return
    val client = app.push.clientFor(binding)
    // 435, Root's re-review finding 8: the alert's own words post first, inside the notice's twenty seconds, and the chat's copy is read and written after
    // them under a budget of its own. A whole-chat answer for a big chat on a slow link then cannot take the reply's text or its Reply action with it, and
    // every path that returns early still writes, because the decision is taken here, while the route is in hand.
    var noticeCopy: (suspend () -> Unit)? = null
    noticeTextThenChatCopy(postText = {
        withTimeout(20000) {
            // 182: a poll answer that already carried the reply's words needs no request; the rules below paint it all the same.
            val route = if (carried != null && !carriedNeedsDetail(kind)) carried else run {
                client.bootstrap()
                if (client.scope != scope || !authorized()) return@withTimeout
                client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event")
            }
            if (!matchesNotificationRoute(route, source, event, scope, conversation, kind) || !authorized()) return@withTimeout
            if (quietTick && (route.string("activity_ref") != activity || route.string("tick") != tick)) return@withTimeout
            // A private chat's title, words and questions stay in the app: its notices keep the plain line, so the icon's menu and the
            // share sheet never learn of it either. An approval keeps its request, which Approve needs.
            // It can be a chat of the owner's other phone, which no list here has named yet: the plugin says so with the notice.
            if (route.opt("private") == true) app.privateChats.mark(scope.session(route.string("session_id")))
            val privateChats = app.privateChats.load(scope)
            val named = noticeNamesChat(route, privateChats)
            if (route.string("session_id") in privateChats) {
                route.remove("chat_title")
                if (kind != "approval") route.remove("preview")
            }
            val activityRef = route.string("activity_ref")
            val nativeActivity = ongoingNativeKind(kind) || kind == "activity_end"
            val background = nativeActivity && backgroundWorkNotice(activityRef)
            val jobTitle = if (kind == "activity_end" && background && named)
                activityChatTitle(context, route) else null
            // The Beacon chat's own notices carry the assistant's name, never that chat's auto title (owner, 4 and 17 Nov). Hermes says which chat that is
            // (and keeps saying so after it moved the chat to a new session id); this phone also knows its own, which Hermes may not have been told yet.
            val noticePrefs = context.applicationContext.preferences.data.first().let(AppPreferences::read)
            val assistant = noticeAssistantName(scope.profile, noticePrefs.assistantProfile, noticePrefs.assistantName)
            val beaconChat = if (assistant.isNotBlank()) app.cache.beaconChat(scope) else null
            val noticeChat = route.string("session_id")
            // A reply, a post or a question told for the chat on screen shows there now, not at that chat's next look.
            if (shownChatNotice(ShownChat.scope, scope, noticeChat)) app.push.shownChatNews.tryEmit(scope.session(noticeChat))
            val own = kind == "working" && route.string("state") == "pending" && !app.calls.uiVisible && !background &&
                validOpaque(activityRef) && ownNotificationTurn(app, client, scope, noticeChat, route)
            val nativeMessageText = if (nativeActivity) promptMessageText(app) else messageText
            val assistantTitle = nativeMessageText && route.string("chat_title").isNotBlank() && beaconChatNotice(route, beaconChat) && assistant.isNotBlank()
            if (!nativeMessageText) route.remove("chat_title")
            else if (assistantTitle) {
                route.put("chat_title", assistant)
                route.remove("chat_source")
            }
            val presentedChatTitle = jobTitle.takeUnless { assistantTitle }
            // 435: the app is away and nothing else is holding this account's notices, so this notice writes its chat's copy itself and the chat opens on the
            // reply instead of reading it on the way in. The chat on screen was cancelled below, and the foreground hold and Keep connected write their own.
            // The decision is taken here, while the route is in hand, so the switch below cannot take the copy with it. The write runs
            // after this block, once the alert has posted (Root's re-review, finding 8).
            if (pushWritesChatCopy(kind, noticeChat, ChatCopyHold.account?.sameAccount(scope) == true, KeepConnectedService.isHoldingProcessFor(context, scope)))
                noticeCopy = { writeNoticeChatCopy(app, client, scope, noticeChat, ended = kind in turnEndKinds, first = named) }
            // 274: with message text off the alert has no words of its own to read or paint — and its chat's copy, decided above, is written either way.
            if (kind == "activity_end" && validOpaque(activityRef) && (jobEnd == null || activityRef == activity) && authorized()) {
                presentNativeActivity(context, source, event, activityRef, kind, route.optLong("expires_at"), route,
                    createdAt = routeCreatedAtMillis(route), outcome = route.string("outcome").ifBlank { jobEnd?.outcome.orEmpty() }, messageText = nativeMessageText, formattedChatTitle = presentedChatTitle)
                presentedEnd = true
                if (jobTitle != null) try {
                    dev.hermes.android.ui.BackgroundActivityStore(app.cache).addJob(scope.session(noticeChat), jobTitle,
                        dev.hermes.android.ui.noticedJob(activityRef, route.string("outcome"), routeCreatedAtMillis(route), routeEndedAtMillis(route))) { authorized() }
                } catch (e: CancellationException) { throw e } catch (_: Exception) { /* the notice is on screen; only the list misses it */ }
                return@withTimeout
            }
            if (kind == "agent_phone_task_done" && validOpaque(activityRef)) {
                if (authorized()) presentNativeActivity(context, source, event, activityRef, kind,
                    route.optLong("expires_at"), route, createdAt = routeCreatedAtMillis(route))
                return@withTimeout
            }
            val important = isEmailAlertNotificationRoute(route, source, event, scope, conversation)
            // An email alert lands in its chat; an open chat reads it at once.
            if (important && kind == "task_result" && validOpaque(noticeChat)) app.push.emailAlerts.emit(scope.session(noticeChat))
            if (kind in setOf("completion", "task_result") && !important && shownChatNotice(ShownChat.scope, scope, noticeChat) && !dev.hermes.android.ui.LockLeaveStore.locked) {
                if (active(noticeId)?.notification?.extras?.getString(NOTICE_EVENT_EXTRA) == event) manager.cancel(tag, noticeId)
                return@withTimeout
            }
            if (!noticeShowsWords(kind, nativeMessageText, activity)) {
                // The notice stays generic. It only learns its chat, so opening that chat takes it out of the shade.
                if (replyKind(kind) && !quietTick && validOpaque(noticeChat)) active(1)?.takeIf { it.notification.extras.getString(NOTICE_EVENT_EXTRA) == event && authorized() }?.let { posted ->
                    val builder = NotificationCompat.Builder(context, posted.notification).setOnlyAlertOnce(true).quietly(posted.notification.isQuiet, posted.notification.group)
                        .addExtras(android.os.Bundle().apply { putString(NOTICE_CHAT_EXTRA, scope.session(noticeChat).key) })
                    posted.notification.publicVersion?.let(builder::setPublicVersion)
                    try { manager.notify(tag, 1, builder.build()) } catch (_: SecurityException) { }
                }
                return@withTimeout
            }
            if (validOpaque(activityRef) && ongoingNativeKind(kind)) {
                if (route.string("state") == "pending" && authorized()) presentNativeActivity(context, source, event, activityRef, kind,
                    route.optLong("expires_at"), route, ownTurn = own, createdAt = routeCreatedAtMillis(route), messageText = nativeMessageText)
                else if (route.string("state") in setOf("settled", "expired", "answered", "declined", "ended") && authorized()) {
                    if (kind == "clarify" && route.string("state") == "answered") confirmClarificationAnswer(context, source, event)
                    presentNativeActivity(context, source, event, activityRef, "activity_end", route.optLong("expires_at"),
                        outcome = route.string("outcome").ifBlank { "unknown" })
                }
                return@withTimeout
            }
            val preview = route.optJSONObject("preview") ?: return@withTimeout
            if (quietTick) {
                val title = tickTitle(context, tick)
                val body = boundedNotificationText(dev.hermes.android.ui.withSessionNames(preview.optString("body"), serviceText(context, "Earlier chat"), inCode = true), 640)
                if (body.isBlank() || !authorized()) return@withTimeout
                val posted = active(TICK_NOTICE_ID) ?: return@withTimeout
                if (posted.notification.extras.getString(NOTICE_EVENT_EXTRA) != event) return@withTimeout
                val updated = previewUpdate(context, posted.notification, title, body, important = false)
                    .quietly().setOnlyAlertOnce(true).build()
                if (!authorized() || active(TICK_NOTICE_ID)?.postTime != posted.postTime || promptTextAllowed == false) return@withTimeout
                try { manager.notify(tag, TICK_NOTICE_ID, updated) } catch (_: SecurityException) { return@withTimeout }
                return@withTimeout
            }
            val rawTitle = preview.opt("title") as? String ?: ""
            val rawBody = preview.opt("body") as? String ?: ""
            val fixed = when (kind) {
                "test" -> rawTitle == "Beacon notification test" && rawBody == "Synthetic test. Seeing this notification confirms arrival on this phone."
                "failure" -> rawTitle == "Beacon work failed" && rawBody == "Open Beacon to see what went wrong."
                else -> false
            }
            val translate = fixed && alertLanguageOf(context) != "en"
            val (previewTitle, previewBody) = noticeWords(kind, route.optString("reason"), translate) { serviceText(context, it) }
                ?: (rawTitle to dev.hermes.android.ui.callReasonWords(rawBody) { serviceText(context, it) }.orEmpty())
            val knownName = route.string("job_name").takeIf { kind == "task_result" && it.isNotBlank() }.orEmpty()
            val failure = when (kind) {
                "task_result" -> scheduleFailure(rawBody, knownName)
                "failure" -> scheduleFailure(preview.string("schedule_failure"))
                else -> null
            }
            val scheduleId = route.string("native_job_id").takeIf { kind == "task_result" && scheduleJobId(it) }.orEmpty()
                .ifBlank { failure?.jobId?.takeIf { kind == "task_result" && scheduleJobId(it) }.orEmpty() }
            val schedule = if (scheduleId.isBlank()) null else try {
                withTimeoutOrNull(4_000) {
                    client.bootstrap()
                    if (client.scope != scope || !authorized()) null else scheduleNoticeJob(client, scope.profile, scheduleId)
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            val scheduleTitle = failure?.name ?: route.string("job_name").takeIf { scheduleId.isNotBlank() && it.isNotBlank() }
            val title = boundedNotificationText(scheduleTitle ?: replyNotificationTitle(route, previewTitle, assistant, beaconChat) { text -> serviceText(context, text) }, 120)
            val result = failure?.let { failureWords(it) { line -> serviceText(context, line) } } ?: previewBody
            val resultBody = boundedNotificationText(dev.hermes.android.ui.withSessionNames(result, serviceText(context, "Earlier chat"), inCode = true), 640)
            val next = schedule?.let { dev.hermes.android.tasks.scheduleNextRunAt(it) }.orEmpty()
            val nextLine = if (failure != null || next.isBlank()) "" else serviceText(context, "Next: {0}").replace("{0}",
                dev.hermes.android.tasks.scheduleNextRun(next, "", dev.hermes.android.tasks.ScheduleWhenWords(
                    due = serviceText(context, "Due now"), minutes = serviceText(context, "in {0} min"),
                    today = serviceText(context, "Today {0}"), tomorrow = serviceText(context, "Tomorrow {0}")),
                    is24Hour = android.text.format.DateFormat.is24HourFormat(context), locale = java.util.Locale.forLanguageTag(alertLanguageOf(context))))
            // The job's name is the title, so it is not said again in the lines under it.
            val body = listOfNotNull(resultBody, nextLine.takeIf(String::isNotBlank)).joinToString("\n")
            if (title.isBlank() || resultBody.isBlank() || !authorized()) return@withTimeout
            // 115: a chat's notice names the chat's own shortcut, so the shortcut has to exist before the notice does; it is also
            // what puts the chat among the icon's chats (55).
            if (named) dev.hermes.android.shortcuts.ensureForScope(context, scope, noticeChat, title)
            // Recover the posted notification to retain tap/call actions and never re-ring a preview.
            val posted = active(1) ?: return@withTimeout
            if (replyKind(kind) && posted.notification.extras.getString(NOTICE_EVENT_EXTRA) != event) return@withTimeout
            val builder = previewUpdate(context, posted.notification, title, body, important)
            if (kind == "failure" && failure != null) posted.notification.publicVersion?.let(builder::setPublicVersion)
            if (kind == "pairing_request") {
                builder.clearActions()
                pairingActions(context, source, event, conversation, pairingRequest(route)).forEach(builder::addAction)
            }
            val session = noticeChat
            if (validOpaque(session) && validOpaque(kind)) builder.setContentIntent(android.app.PendingIntent.getActivity(context,
                "$source:$event".hashCode(), noticeIntent(context, source, event, kind, session),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE))
            val admission = noticeAdmission(app, scope)
            val existingActions = actionsOf(posted.notification)
            val firstRetry = existingActions.firstOrNull { !it.extras.getString(RETRY_ROW_EXTRA).isNullOrBlank() }
            val retry = if (firstRetry != null && validOpaque(session)) {
                val saved = app.cache.read(scope.session(session), "draft")?.let(Draft::decodeStored)
                existingActions.firstOrNull { action ->
                    val row = action.extras.getString(RETRY_ROW_EXTRA).orEmpty()
                    row.isNotBlank() && saved?.queued?.any { it.id == row } == true
                }
            } else null
            val staleRetry = firstRetry.takeIf { retry == null }
            if (staleRetry != null) builder.clearActions()
            if (schedule != null && validOpaque(session) && admission != null) {
                val reply = replyAction(context, source, event, conversation, session, scope, admission)
                val mark = markReadAction(context, source, event, conversation, session, scope, admission, posted.notification.`when`)
                val run = existingActions.firstOrNull { it.extras.getBoolean(SCHEDULE_ACTION) }
                    ?: scheduleRunAction(context, source, event, conversation, session, scope, admission, scheduleId)
                val open = posted.notification.contentIntent?.let { openThreadAction(context, it) }
                // The shade's three places are full. A car offers a message only with Reply and Mark read, so Mark read stays, unshown.
                builder.clearActions().clearInvisibleActions().addInvisibleAction(mark)
                scheduledActionOrder(retry != null).forEach { action -> when (action) {
                    ScheduleAction.REPLY -> reply
                    ScheduleAction.RETRY -> requireNotNull(retry)
                    ScheduleAction.OPEN_THREAD -> open
                    ScheduleAction.RUN_AGAIN -> run
                }?.let(builder::addAction) }
                builder.addExtras(android.os.Bundle().apply {
                    putString(SCHEDULE_SOURCE, source)
                    putString(SCHEDULE_CONVERSATION, conversation); putString(REPLY_CONVERSATION_EXTRA, conversation)
                    retry?.let { action ->
                        putString(SCHEDULE_RETRY_ROW, action.extras.getString(RETRY_ROW_EXTRA))
                        putString(SCHEDULE_RETRY_EVENT, action.extras.getString(RETRY_EVENT_EXTRA))
                    }
                })
            } else {
                // A chat's reply can be answered from here; Hermes has just named the chat this notice belongs to.
                if (noticeAcceptsReply(route) && retry == null && !carriesReply((if (staleRetry != null) emptyList() else existingActions).flatMap { action -> action.remoteInputs.orEmpty().map { it.resultKey } })) {
                    admission?.let {
                        builder.addAction(replyAction(context, source, event, conversation, session, scope, it)).addExtras(android.os.Bundle().apply { putString(REPLY_CONVERSATION_EXTRA, conversation) })
                    }
                }
                if (replyKind(kind) && validOpaque(session)) admission?.let {
                    builder.addAction(markReadAction(context, source, event, conversation, session, scope, it, posted.notification.`when`))
                }
            }
            if (replyKind(kind) && validOpaque(session)) {
                builder.addExtras(android.os.Bundle().apply { putString(NOTICE_CHAT_EXTRA, scope.session(session).key) })
                val sender = dev.hermes.android.voice.callerPerson(context, dev.hermes.android.data.currentAssistantName)
                val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted.notification)
                    ?: NotificationCompat.MessagingStyle(androidx.core.app.Person.Builder().setName(serviceText(context, "You")).build())
                staleRetry?.extras?.getString(RETRY_EVENT_EXTRA)?.let { retryEvent ->
                    val key = REPLY_STATUS_PREFIX + retryEvent
                    val old = posted.notification.extras.getString(key).orEmpty()
                    style.messages.removeAll { it.person == null && it.text.toString() == old }
                    builder.addExtras(android.os.Bundle().apply { putString(key, null) })
                }
                val fallback = notificationFallback(kind) { serviceText(context, it) }.second
                val last = style.messages.lastOrNull()
                if (last?.text?.toString() == fallback && last.timestamp == posted.notification.`when`) style.messages.removeAt(style.messages.lastIndex)
                if (style.messages.isNotEmpty() && posted.notification.visibility == Notification.VISIBILITY_SECRET) builder.setVisibility(NotificationCompat.VISIBILITY_SECRET)
                builder.setStyle(style.setConversationTitle(title).setGroupConversation(false).addMessage(body, posted.notification.`when`, sender))
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                if (named) builder.setShortcutId(dev.hermes.android.shortcuts.conversationShortcutId(session)).setLocusId(androidx.core.content.LocusIdCompat(session))
                if (named && authorized()) builder.setBubbleMetadata(chatBubbleMetadata(context, session, source, event, kind))
                builder.setPublicVersion(NotificationCompat.Builder(context, posted.notification.channelId)
                    .setSmallIcon(noticeBadgeIcon(kind)).setColor(BEACON_NOTICE_GOLD)
                    .setContentTitle(serviceText(context, "Reply ready"))
                    .setContentText(serviceText(context, "Open Beacon to view private activity.")).build())
            }
            val heldForCar = posted.notification.extras.getBoolean(CAR_READ_DEFERRED_EXTRA)
            val release = heldAlertRelease(heldForCar,
                dev.hermes.android.voice.carReplyShouldReadAloud(context, app.calls.state.value.active),
                alertVisibility(title, body) == Notification.VISIBILITY_SECRET)
            if (release != HeldAlertRelease.None) {
                if (release == HeldAlertRelease.PreviewUpdate) {
                    builder.setGroup(null).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
                        .setOnlyAlertOnce(false).quietly(false)
                } else builder.quietly(group = posted.notification.group)
                builder.addExtras(android.os.Bundle().apply { putBoolean(CAR_READ_DEFERRED_EXTRA, false) })
            }
            if (!authorized() || active(1)?.postTime != posted.postTime ||
                !ongoingNativeKind(kind) && !context.applicationContext.preferences.data.first().let(dev.hermes.android.data.AppPreferences::read).alertMessageText) return@withTimeout
            val updated = builder.build()
            if (replyKind(kind)) {
                updated.extras.putCharSequence(Notification.EXTRA_TITLE, title)
                updated.extras.putCharSequence(Notification.EXTRA_TEXT, body)
            }
            if (release == HeldAlertRelease.ReleaseThenSilent) releaseDeferredAlert(context, manager, tag, event)
            try { manager.notify(tag, 1, updated) } catch (_: SecurityException) { return@withTimeout }
            if (replyKind(kind) && validOpaque(session)) {
                val glance = notificationGlancePreview(kind, resultBody, body)
                runCatching {
                    app.cache.edit {
                        writeNotificationGlance(scope, session, glance, "assistant", posted.notification.`when`, current = {
                            replyAuthorized(app, source, scope, admission.orEmpty())
                        })
                    }
                }
                dev.hermes.android.widget.BeaconWidgetProvider.refresh(context)
            }
            // Updating the looping call with ONLY_ALERT_ONCE stops its ringtone; hydrate only its context notification.
        }
    }, writeCopy = { noticeCopy?.invoke() })
    } finally {
        // Every exit path (message text off, early return, failed fetch, timeout, cancellation) releases a still-held first alert once.
        if (!quietTick && replyKind(kind)) releaseDeferredAlert(context, manager, tag, event)
        if (!presentedEnd) jobEnd?.present(context, source, event, activity)
    }
}

/**
 * Whether what outlives the notice (the chat's shortcut, its bubble, the jobs list) may name its chat: no private one, and none Hermes' store could not tell
 * of (null). A plugin too old to say a word has no private chats, and a poll answer that carries the reply's words is never of one.
 */
internal fun noticeNamesChat(route: JSONObject, privateChats: Set<String>): Boolean =
    route.string("session_id").let { validOpaque(it) && it !in privateChats } && (route.opt("private") ?: false) == false

/** The chat's copy from the notice that named it, also the [first] one, which its bubble shows; a copy that cannot be written leaves the notice and the chat's own read as they were. */
private suspend fun writeNoticeChatCopy(app: BeaconApplication, client: BeaconClient, scope: Scope, session: String, ended: Boolean, first: Boolean) {
    try { writeNewestChatCopy(chatCopyStore(app.cache), chatCopySource(client, scope.profile, session), scope.session(session), ended, first) }
    catch (e: CancellationException) { throw e } catch (_: Exception) { }
}

/** A newest user row is this phone's only when Hermes stamped a submission the protected outbox holds. */
internal fun isOwnNotificationTurn(rows: List<JSONObject>, submitted: Set<String>, owner: Scope, runtime: String, activity: String): Boolean {
    val user = rows.lastOrNull { it.string("role") == "user" } ?: return false
    val stamps = dev.hermes.android.rowSubmissionIds(user)
    val rowId = user.string("row_id", user.string("_row_id", user.string("id")))
    if (stamps.none { it in submitted } || rowId.toLongOrNull() == null || runtime.isBlank()) return false
    val identity = listOf(owner.owner, owner.profile, runtime, rowId).joinToString("\u0000")
    return dev.hermes.android.core.sha256(identity.toByteArray()) == activity
}

private suspend fun ownNotificationTurn(app: BeaconApplication, client: BeaconClient, owner: Scope, session: String, route: JSONObject): Boolean {
    if (!validOpaque(session) || session in app.privateChats.load(owner)) return false
    val scope = owner.session(session)
    val draft = app.cache.read(scope, "draft")?.let { runCatching { dev.hermes.android.core.Draft.decodeStored(it) }.getOrNull() }
    val pending = app.cache.read(scope, "pending")?.let { runCatching { dev.hermes.android.core.PendingSend.decode(scope, it) }.getOrNull() }
    val submitted = draft?.queued.orEmpty().map { it.submissionId }.toMutableSet()
    if (pending?.submissionSaved == true) submitted.add(pending.submissionId)
    app.cache.read(scope, RUNNING_TURN_KIND)?.takeIf(String::isNotBlank)?.let(submitted::add)
    if (submitted.isEmpty()) return false
    val rows = chatCopySource(client, scope.profile, session).newestRows()?.rows("messages") ?: return false
    return isOwnNotificationTurn(rows, submitted, owner, route.string("runtime"), route.string("activity_ref"))
}

/** Whether a notice is the Beacon chat's own: Hermes says so, or the chat it names is the one this phone keeps for this account and profile ([beaconChat]). */
internal fun beaconChatNotice(route: JSONObject, beaconChat: String?): Boolean =
    route.optBoolean("assistant_chat") || !beaconChat.isNullOrBlank() && route.string("session_id") == beaconChat

/** Whether a notice may carry the assistant's name: only on the assistant's own profile, never on another profile's Beacon chat. */
internal fun noticeAssistantName(scopeProfile: String, assistantProfile: String, assistantName: String): String =
    if (scopeProfile == assistantProfileOf(assistantProfile)) assistantName else ""

/** A notice's title: the assistant's name for the Beacon chat's own, otherwise the chat's title. */
internal fun replyNotificationTitle(route: JSONObject, chatTitle: String, assistantName: String, beaconChat: String? = null, translate: (String) -> String = { it }): String =
    if (beaconChatNotice(route, beaconChat) && assistantName.isNotBlank()) assistantName else hermesPromptLine(chatTitle, translate)

/** How long the FCM thread waits for the real text before the job takes over. */
internal const val INLINE_PREVIEW_MILLIS = 8_000L

internal fun retryablePreviewRead(error: Exception): Boolean =
    error !is dev.hermes.android.data.ApiFailure || error.status != 404 && error.status != 410

/** The real text now, from the thread that received the push; only a retryable failure leaves work for the job. */
internal suspend fun refreshNotificationPreviewInline(context: Context, source: String, event: String, conversation: String, kind: String, carried: JSONObject? = null,
                                                      tick: String = "", activity: String = "", jobEnd: JobEndNotice? = null): Boolean = try {
    withTimeout(INLINE_PREVIEW_MILLIS) { refreshNotificationPreview(context, source, event, conversation, kind, carried, tick, activity, jobEnd) }
    true
} catch (error: TimeoutCancellationException) {
    currentCoroutineContext().ensureActive()
    false
} catch (error: CancellationException) {
    throw error
} catch (error: Exception) {
    !retryablePreviewRead(error)
}

/** Keep connected reads prompt and work identities even when it leaves the notice text generic. */
internal fun previewReadWanted(kind: String, showMessageText: Boolean, phoneSend: Boolean = false, activity: String = ""): Boolean = when (kind) {
    "working" -> phoneSend || showMessageText && backgroundWorkNotice(activity)
    "approval", "clarify", "activity_end", "agent_phone_task_done", "pairing_request" -> true
    else -> showMessageText && !noticePostsNothing(kind)
}

/** Prompt and pairing cards use their verified route even when their displayed words are generic. */
internal fun noticeShowsWords(kind: String, showMessageText: Boolean, activity: String = ""): Boolean =
    if (kind == "working" && backgroundWorkNotice(activity)) showMessageText
    else ongoingNativeKind(kind) || kind == "agent_phone_task_done" || kind == "pairing_request" || showMessageText

/**
 * 274 with 435: whether a notice reads Hermes' route at all. The switch silences the alert's own words, never its chat: a notice that writes its
 * chat's copy (435) or leaves the shade once that chat is read still asks which chat it is; any other asks for nothing (181, 308).
 */
internal fun noticeReadsRoute(kind: String, showMessageText: Boolean, activity: String = ""): Boolean =
    kind in setOf("activity_end", "agent_phone_task_done", "pairing_request") || noticeShowsWords(kind, showMessageText, activity) || kind in turnEndKinds || replyKind(kind)

/**
 * 182: the route an alert paints from when the poll answer already carried the reply's words (Hermes' title and a reply of at most 300
 * characters). Null when the answer carried only the generic line, and then the detail read still happens as before. With message text off a
 * reply needs no words, only its chat.
 */
internal fun pollPreviewRoute(event: JSONObject, owner: String, profile: String, showMessageText: Boolean = true): JSONObject? {
    val preview = event.optJSONObject("preview") ?: JSONObject()
    val title = preview.optString("title").trim()
    val body = preview.optString("body").trim()
    // The wire's top-level pair is the generic line; an equal preview is not carried words.
    if ((showMessageText || !replyKind(event.optString("kind"))) && (title.isEmpty() || body.isEmpty() ||
            preview.string("schedule_failure").isBlank() && title == event.optString("title").trim() && body == event.optString("body").trim())) return null
    val conversation = event.optString("conversation_ref").ifBlank { event.optString("conversation_id") }
    val createdAt = event.optString("created_at").takeIf(String::isNotBlank)
        ?: event.optDouble("created", Double.NaN).takeIf { it.isFinite() && it > 0 }?.toLong()?.toString().orEmpty()
    return JSONObject()
        .put("source_ref", event.optString("source_ref"))
        .put("event_id", event.optString("event_id"))
        .put("owner_id", owner)
        .put("profile", profile)
        .put("conversation_ref", conversation)
        .put("session_id", event.optString("session_id").ifBlank { conversation })
        .put("kind", event.optString("kind"))
        .put("preview", preview)
        .put("assistant_chat", event.optBoolean("assistant_chat"))
        .put("activity_ref", event.optString("activity_ref"))
        .put("tick", event.optString("tick"))
        .put("runtime", event.optString("runtime"))
        .put("outcome", event.optString("outcome"))
        .put("state", event.optString("state"))
        .put("expires_at", event.optLong("expires_at"))
        .put("created_at", createdAt)
}

private fun routeCreatedAtMillis(route: JSONObject): Long {
    val seconds = route.optString("created_at").toLongOrNull()
        ?: route.optDouble("created", Double.NaN).takeIf { it.isFinite() && it > 0 }?.toLong()
    return createdAtMillis(seconds?.toString())
}

/** 182 with 308: only a completion's carried reply words skip the detail read; every other kind still reads its state, outcome or card content. */
private fun carriedNeedsDetail(kind: String): Boolean = kind != "completion"
internal fun previewReadNeeded(kind: String, showMessageText: Boolean, carried: Boolean, phoneSend: Boolean = false, activity: String = ""): Boolean =
    previewReadWanted(kind, showMessageText, phoneSend, activity) && (!carried || carriedNeedsDetail(kind))

internal suspend fun previewOnLink(request: PreviewRequest?, showMessageText: Boolean = true, phoneSend: Boolean = false,
                                   fetch: suspend (PreviewRequest) -> Boolean): PreviewRequest? {
    if (request == null || !previewReadWanted(request.kind, showMessageText, phoneSend, request.activity)) return null
    return request.takeIf { !fetch(it) }
}

class NotificationPreviewJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures)
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        dev.hermes.android.data.PhoneMetrics.jobRan()
        running = scope.launch {
            try {
                while (isActive) {
                    val work = params.dequeueWork() ?: break
                    val i = work.intent
                    val source = i.getStringExtra("source").orEmpty()
                    val event = i.getStringExtra("event").orEmpty()
                    try {
                        refreshNotificationPreview(this@NotificationPreviewJob, source, event, i.getStringExtra("conversation").orEmpty(), i.getStringExtra("kind").orEmpty(),
                            tick = i.getStringExtra("tick").orEmpty(), activity = i.getStringExtra("activity").orEmpty(),
                            jobEnd = i.getStringExtra("outcome")?.let { JobEndNotice(i.getLongExtra("expires", 0), i.getLongExtra("created", 0), i.getLongExtra("ended", 0), it, i.getStringExtra("session").orEmpty()) })
                    } catch (_: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive() // Only the per-fetch timeout may leave a fallback and continue.
                        notificationStorage { ringUnreadRequest(this@NotificationPreviewJob, source, event) }
                    }
                    catch (e: CancellationException) { throw e }
                    catch (error: Exception) {
                        if (retryablePreviewRead(error)) notificationStorage { ringUnreadRequest(this@NotificationPreviewJob, source, event) }
                    }
                    params.completeWork(work)
                }
            } finally { if (isActive) jobFinished(params, false) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { running?.cancel(); return true }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    companion object {
        private const val JOB_ID = 7241
        internal fun enqueue(context: Context, source: String, event: String, conversation: String, kind: String, tick: String = "", activity: String = "", jobEnd: JobEndNotice? = null) {
            if (!validOpaque(source) || !validOpaque(event) || !validOpaque(conversation)) return
            if (!(context.applicationContext as BeaconApplication).push.permitsIncoming(source)) return
            val work = Intent().putExtra("source", source).putExtra("event", event).putExtra("conversation", conversation).putExtra("kind", kind)
                .putExtra("tick", tick).putExtra("activity", activity)
            if (jobEnd != null) work.putExtra("outcome", jobEnd.outcome).putExtra("expires", jobEnd.expires).putExtra("created", jobEnd.created)
                .putExtra("ended", jobEnd.ended).putExtra("session", jobEnd.session)
            val scheduler = context.getSystemService(JobScheduler::class.java)
            fun builder() = JobInfo.Builder(JOB_ID, ComponentName(context, NotificationPreviewJob::class.java))
            // Tailnet reachability does not imply Android's validated public-internet constraint.
            val accepted = runCatching {
                val existing = scheduler.getPendingJob(JOB_ID)?.takeIf { it.requiredNetwork == null }
                val info = existing ?: if (android.os.Build.VERSION.SDK_INT >= 31) builder().setExpedited(true).build() else builder().setOverrideDeadline(0).build()
                scheduler.enqueue(info, JobWorkItem(work)) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            if (!accepted && runCatching { scheduler.enqueue(builder().setOverrideDeadline(0).build(), JobWorkItem(work)) }.getOrNull() != JobScheduler.RESULT_SUCCESS)
                jobEnd?.present(context, source, event, activity)
        }
    }
}
