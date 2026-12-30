package dev.hermes.android.push

import android.app.Notification
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BuildConfig
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import dev.hermes.android.R
import dev.hermes.android.Message
import dev.hermes.android.UNCONFIRMED_OUTCOME
import dev.hermes.android.core.*
import dev.hermes.android.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import dev.hermes.android.pendingSendBoundary
import dev.hermes.android.preferences
import dev.hermes.android.notSent
import dev.hermes.android.phone.HermesPhoneRequests
import org.json.JSONArray
import org.json.JSONObject

/** Reply from the notification: a chat's reply notice takes an answer typed in the shade and sends it to that same chat, like typing it in the app. */
internal fun actionsOf(n: Notification): List<NotificationCompat.Action> =
    (0 until NotificationCompat.getActionCount(n)).mapNotNull { NotificationCompat.getAction(n, it) }

internal const val REPLY_ACTION = "dev.hermes.android.push.REPLY"
internal const val REPLY_AGAIN_ACTION = "dev.hermes.android.push.REPLY_AGAIN"
internal const val REPLY_KEY = "beacon_reply"
/** Marks a notice that now shows a sent reply, and which chat it belongs to, so the answer can take its place. */
internal const val REPLY_SENT_EXTRA = "beacon_reply_sent"
internal const val REPLY_CONVERSATION_EXTRA = "beacon_reply_conversation"
internal const val NOTICE_EVENT_EXTRA = "beacon_notice_event"
/** The key of the chat a reply's notice belongs to, once Hermes has named it. */
internal const val NOTICE_CHAT_EXTRA = "beacon_notice_chat"
/** The server and account an arrived notice came from. */
internal const val NOTICE_SOURCE_EXTRA = "beacon_notice_source"
/** The account a notice this phone wrote itself belongs to ("Sent", an agent phone question); no line of it is shown. */
internal const val NOTICE_ACCOUNT_EXTRA = "beacon_notice_account"
/** The server's address stands in front: another account's sign-in there clears by it. */
internal fun noticeAccount(scope: Scope): String = "${scope.origin} ${scope.copy(profile = "", session = "").key}"
internal const val REPLY_STATUS_PREFIX = "beacon_reply_status:"
internal const val RETRY_EVENT_EXTRA = "beacon_retry_event"
internal const val RETRY_ROW_EXTRA = "beacon_retry_row"
/** The app's own draft limit: what fits the composer fits the shade. */
internal const val REPLY_TEXT_LIMIT = 50_000
/** Long enough to resume the chat and hand it the message; the app waits as long for the same start. */
internal const val REPLY_TIMEOUT_MILLIS = 30_000L
/** A "Sent" notice that no answer replaced goes away on its own. */
internal const val SENT_NOTICE_MILLIS = 30 * 60_000L

/** The notification lines, in English; each goes through [serviceText] so the phone's language is used. */
internal object ReplyStrings {
    const val REPLY = "Reply"
    const val SENDING = "Sending…"
    const val SENT = "Sent"
    const val NOT_SENT = "Couldn't send. Open Beacon to try again."
    const val UNSURE = "Couldn't confirm it was sent. Open Beacon to check."
    const val SEND_AGAIN = "Send again"
    val all = listOf(REPLY, SENDING, SENT, NOT_SENT, UNSURE, SEND_AGAIN)
}

internal enum class ReplyState { Sending, Sent, NotSent, Unsure }

/** Notices that answer in a chat: a finished reply, and a scheduled post or alert that landed in one. */
internal fun replyKind(kind: String): Boolean = kind == "completion" || kind == "task_result"

/** A notice offers Reply once Hermes names the chat it belongs to; the fetch that fills in its text is where this is known. */
internal fun noticeAcceptsReply(route: JSONObject): Boolean =
    replyKind(route.string("kind")) && validOpaque(route.string("session_id")) && validOpaque(route.string("conversation_ref"))

/** What is typed in the shade, ready to send: trimmed, never empty, never longer than the app's own draft limit. */
internal fun cleanReply(typed: CharSequence?): String? =
    typed?.toString()?.filter { !it.isISOControl() || it == '\n' || it == '\t' }?.trim()?.takeIf { it.isNotEmpty() && it.length <= REPLY_TEXT_LIMIT }

/** The chat a reply goes to: only the one Hermes names for this very notice, of this owner and profile; null when anything differs. */
internal fun replySession(route: JSONObject, source: String, event: String, scope: Scope): String? {
    val kind = route.string("kind")
    val conversation = route.string("conversation_ref")
    if (!replyKind(kind) || !validOpaque(conversation)) return null
    if (!matchesNotificationRoute(route, source, event, scope, conversation, kind)) return null
    return route.string("session_id").takeIf(::validOpaque)
}

/** The same start the composer sends (`/api/chat/start`), without a model pick: the chat keeps its own. */
internal fun replyStartBody(session: String, text: String, profile: String, requestId: String): JSONObject =
    json("session_id" to session, "message" to text, "attachments" to JSONArray(), "profile" to profile, "client_request_id" to requestId)

/** Hermes took the message (started, queued or already answered); anything else is not a claim of success. */
internal fun replyOutcome(result: JSONObject): ReplyState = if (result.optBoolean("accepted")) ReplyState.Sent else ReplyState.Unsure

/**
 * A failure before the message was handed over, or one that cannot have left the phone, is "not sent" and can be retried safely.
 * Anything after the hand-over is uncertain: a retry could send it twice, so the notice asks the owner to check the chat.
 */
internal fun replyOutcomeFor(error: Throwable, attempted: Boolean): ReplyState =
    if (!attempted || error is NativeTurnNotSent || requestNeverSent(error)) ReplyState.NotSent else ReplyState.Unsure

/** True when a notification already carries the inline Reply action (a second preview refresh must not add another). */
internal fun carriesReply(actionInputKeys: List<String?>): Boolean = REPLY_KEY in actionInputKeys

/** A notice currently shown, reduced to what superseding needs. */
internal data class ShownNotice(val tag: String?, val id: Int, val conversation: String, val replySent: Boolean, val chat: String = "", val bubble: Boolean = false)

/** The "Sent" notices of [conversation] that the arriving [newTag] answers; they are replaced rather than left beside it. */
internal fun supersededByAnswer(shown: List<ShownNotice>, conversation: String, newTag: String): List<ShownNotice> =
    if (!validOpaque(conversation)) emptyList() else shown.filter { it.id == 1 && it.replySent && it.conversation == conversation && it.tag != newTag }

/** The notices of [chat] that its open chat has read. A bubble stays, as Android would close it over what is typed in it; only its notice leaves the shade. */
internal fun readInChat(shown: List<ShownNotice>, chat: String): List<ShownNotice> = shown.filter { it.id != 2 && it.chat == chat && !it.bubble }

private fun noticeTag(source: String, event: String) = "$source\u0000$event".digest()
internal fun pushNoticeTag(source: String, event: String, conversation: String, kind: String): String =
    if (replyKind(kind) && validOpaque(conversation)) "conversation:${"$source\u0000$conversation".digest()}" else noticeTag(source, event)

private fun replyText(context: Context, line: String) = serviceText(context, line)

/** The inline reply: Android's own field in the shade. Mutable because the system fills the typed text into it; it names the receiver, which is not exported. */
internal fun replyAction(context: Context, source: String, event: String, conversation: String, session: String, scope: Scope, admission: String): NotificationCompat.Action {
    val label = replyText(context, ReplyStrings.REPLY)
    val intent = Intent(context, NotificationReplyReceiver::class.java).setAction(REPLY_ACTION)
        .setData(android.net.Uri.parse("hermes://reply/${noticeTag(source, event)}")).putExtra("source", source).putExtra("event", event).putExtra("conversation", conversation)
        .replyScope(session, scope, admission)
    val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    return NotificationCompat.Action.Builder(R.drawable.ic_beacon_logo, label, pending)
        .addRemoteInput(RemoteInput.Builder(REPLY_KEY).setLabel(label).build())
        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY).setShowsUserInterface(false).setAllowGeneratedReplies(false)
        // The reply is private text sent in the owner's name: on a locked phone Android asks for the unlock first.
        .setAuthenticationRequired(true).build()
}

/** Retry points to the protected outbox row; the message never goes into the pending intent. */
internal fun sendAgainAction(context: Context, source: String, event: String, conversation: String, row: String, session: String, scope: Scope, admission: String): NotificationCompat.Action {
    val intent = Intent(context, NotificationReplyReceiver::class.java).setAction(REPLY_AGAIN_ACTION)
        .setData(android.net.Uri.parse("hermes://reply-again/${noticeTag(source, "$event\u0000$row")}")).putExtra("source", source).putExtra("event", event).putExtra("conversation", conversation).putExtra("row", row)
        .replyScope(session, scope, admission)
    val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Action.Builder(R.drawable.ic_beacon_logo, replyText(context, ReplyStrings.SEND_AGAIN), pending)
        .addExtras(Bundle().apply { putString(RETRY_EVENT_EXTRA, event); putString(RETRY_ROW_EXTRA, row) })
        .setShowsUserInterface(false).setAuthenticationRequired(true).build()
}

/** A reply state replaces its own previous state, rather than becoming another chat message. */
internal fun replyStatusStyle(notification: android.app.Notification, event: String, body: String): NotificationCompat.MessagingStyle? {
    val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification) ?: return null
    val previous = notification.extras.getString(REPLY_STATUS_PREFIX + event).orEmpty()
    if (previous.isNotEmpty()) {
        val index = style.messages.indexOfLast { it.person == null && it.text.toString() == previous }
        if (index >= 0) style.messages.removeAt(index)
    }
    return style.addMessage(body, System.currentTimeMillis(), null as androidx.core.app.Person?)
}

private fun shownNotices(manager: NotificationManager): List<ShownNotice> = manager.activeNotifications.map {
    ShownNotice(it.tag, it.id, it.notification.extras.getString(REPLY_CONVERSATION_EXTRA).orEmpty(), it.notification.extras.getBoolean(REPLY_SENT_EXTRA),
        it.notification.extras.getString(NOTICE_CHAT_EXTRA).orEmpty(), it.notification.flags and android.app.Notification.FLAG_BUBBLE != 0)
}

/** The owner is reading [chat], so its replies and its finished jobs leave the shade and the next one starts anew. */
internal fun cancelReadReplies(context: Context, chat: Scope) {
    cancelReadJobEnds(context, chat.key)
    val manager = context.getSystemService(NotificationManager::class.java)
    val read = readInChat(shownNotices(manager), chat.key).onEach { manager.cancel(it.tag, it.id) }
    if (read.isNotEmpty()) postQuietSummary(context, manager, read.mapTo(HashSet()) { it.tag }, false)
    manager.activeNotifications.filter { it.notification.extras.getString(NOTICE_CHAT_EXTRA) == chat.key && it.notification.flags and android.app.Notification.FLAG_BUBBLE != 0 }.forEach { posted ->
        val builder = NotificationCompat.Builder(context, posted.notification)
        val bubble = builder.bubbleMetadata?.takeUnless { bubble -> bubble.isNotificationSuppressed } ?: return@forEach
        posted.notification.publicVersion?.let(builder::setPublicVersion)
        try { manager.notify(posted.tag, posted.id, builder.setOnlyAlertOnce(true).setBubbleMetadata(bubble.read(true)).build()) } catch (_: SecurityException) { }
    }
}

/** The chats' notices of [sources] leave the shade; what was typed in one is in its chat's box already. */
internal fun cancelReplyNotices(manager: NotificationManager, sources: Set<String>) {
    shownNotices(manager).filter { it.id == 1 && sources.any { source -> it.tag == pushNoticeTag(source, "", it.conversation, "completion") } }.forEach { manager.cancel(it.tag, it.id) }
}

/** What [sources] sent, and what this phone wrote itself for an [account] ([noticeAccount]) that leaves, goes from the shade; another server's notices stay. Returns the tags taken away. */
internal fun cancelAccountNotices(context: Context, sources: Set<String>, account: (String) -> Boolean): MutableSet<String?> {
    val manager = context.getSystemService(NotificationManager::class.java)
    val gone = manager.activeNotifications.filter { posted ->
        val extras = posted.notification.extras
        // A reply posted before this version, or built anew for an answer's state, is known by its tag alone.
        extras.getString(NOTICE_SOURCE_EXTRA) in sources || extras.getString(NOTICE_ACCOUNT_EXTRA)?.let(account) == true || posted.id == 1 && sources.any { source ->
            posted.tag == pushNoticeTag(source, extras.getString(NOTICE_EVENT_EXTRA).orEmpty(), extras.getString(REPLY_CONVERSATION_EXTRA).orEmpty(), "completion")
        }
    }.onEach { manager.cancel(it.tag, it.id) }.mapTo(HashSet<String?>()) { it.tag }
    if (gone.isNotEmpty()) postQuietSummary(context, manager, gone, false)
    return gone
}

/** "Show message text" went off: what already stands in the shade says no more than its public copy. */
internal fun hideChatWords(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    (context.applicationContext as BeaconApplication).calls.service?.refreshToolNotification()
    untilShown {
        if (promptTextAllowed != false) return@untilShown false
        val standing = manager.activeNotifications
        val cards = LockDueNotices.repostCards(context, standing)
        standing.count { (it.id == 1 || it.id == TICK_NOTICE_ID || it.saysPrivateWords()) && postPlain(context, manager, it) } > 0 || cards
    }
}

/** The agent phone's "Done" may name a shop and an amount, "Sent" says the message, and a phone request may have outlived the app process that held its card. */
internal fun android.service.notification.StatusBarNotification.saysPrivateWords() = tag?.let {
    it.startsWith("agent-phone-done:") || it.startsWith("sent:") ||
        it.startsWith("phone:") && HermesPhoneRequests.cards.value.none { card -> HermesPhoneRequests.tag(card.request.id) == it }
} == true

/** Gives a standing notice the words of its public copy; its way into Beacon, its bubble and "Send again" stay. False when it says no more than that already. */
internal fun postPlain(context: Context, manager: NotificationManager, shown: android.service.notification.StatusBarNotification): Boolean {
    fun Bundle.said(key: String) = getCharSequence(key)?.toString().orEmpty()
    val public = shown.notification.publicVersion ?: return false
    val title = public.extras.said(android.app.Notification.EXTRA_TITLE)
    val line = public.extras.said(android.app.Notification.EXTRA_TEXT)
    val text = shown.notification.extras.said(android.app.Notification.EXTRA_TEXT)
    // A reply without words already has the public title, and its line may be a state ("Not sent"). "Sent" shows the message under it.
    if (shown.notification.extras.said(android.app.Notification.EXTRA_TITLE) == title && (text == line || text.isEmpty() || shown.id == 1 && line.isNotEmpty())) return false
    return try { manager.notify(shown.tag, shown.id, previewUpdate(context, shown.notification, title, line).setPublicVersion(public).build()); true }
    catch (_: SecurityException) { false }
}

/** The answer arrived: the "Sent" notice of its chat gives way to it. */
internal fun retireSentReplies(manager: NotificationManager, conversation: String, newTag: String) {
    supersededByAnswer(shownNotices(manager), conversation, newTag).forEach { manager.cancel(it.tag, it.id) }
}

/**
 * Shows [state] on the notice, in place: Android keeps a spinner on a replied-to notification until it is updated.
 * A notice the owner already swept away is posted again for a failure, so the unsent text is not silently lost.
 */
internal fun showReplyState(context: Context, source: String, event: String, conversation: String, state: ReplyState, row: String? = null, session: String = "", scope: Scope? = null, admission: String = "") {
    val manager = context.getSystemService(NotificationManager::class.java)
    val tag = pushNoticeTag(source, event, conversation, "completion")
    val showText = runBlocking { runCatching { context.applicationContext.preferences.data.first().let(AppPreferences::read).alertMessageText }.getOrDefault(false) }
    if (!showText) {
        manager.cancel(tag, 1)
        if (state != ReplyState.NotSent && state != ReplyState.Unsure) return
    }
    val body = replyText(context, when (state) {
        ReplyState.Sending -> ReplyStrings.SENDING
        ReplyState.Sent -> ReplyStrings.SENT
        ReplyState.NotSent -> ReplyStrings.NOT_SENT
        ReplyState.Unsure -> ReplyStrings.UNSURE
    })
    val posted = if (showText) manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 } else null
    if (posted != null && posted.notification.extras.getString(NOTICE_EVENT_EXTRA).orEmpty().let { it.isNotBlank() && it != event }) {
        if (scope != null && posted.notification.extras.containsKey(SCHEDULE_SOURCE)) {
            val builder = NotificationCompat.Builder(context, posted.notification).setOnlyAlertOnce(true).quietly(group = posted.notification.group)
            posted.notification.publicVersion?.let(builder::setPublicVersion)
            val retry = if (state in setOf(ReplyState.Sending, ReplyState.NotSent) && row != null)
                sendAgainAction(context, source, event, conversation, row, session, scope, admission) else null
            restoreScheduleActions(builder, posted.notification, context, source,
                posted.notification.extras.getString(NOTICE_EVENT_EXTRA).orEmpty(), conversation, session, scope, admission, retry)
            replyStatusStyle(posted.notification, event, body)?.let(builder::setStyle)
            builder.addExtras(Bundle().apply { putString(REPLY_STATUS_PREFIX + event, body); putBoolean(REPLY_SENT_EXTRA, state == ReplyState.Sent) })
            try { manager.notify(tag, 1, builder.build()) } catch (_: SecurityException) { }
            return
        }
        val builder = NotificationCompat.Builder(context, posted.notification).clearActions().setOnlyAlertOnce(true).quietly(group = posted.notification.group)
        posted.notification.publicVersion?.let(builder::setPublicVersion)
        val actions = actionsOf(posted.notification)
        if (state == ReplyState.NotSent && row != null && scope != null)
            builder.addAction(sendAgainAction(context, source, event, conversation, row, session, scope, admission))
        else if (state == ReplyState.Sent && scope != null)
            builder.addAction(replyAction(context, source, posted.notification.extras.getString(NOTICE_EVENT_EXTRA).orEmpty(), conversation, session, scope, admission))
        actions.firstOrNull { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }?.let(builder::addAction)
        replyStatusStyle(posted.notification, event, body)?.let(builder::setStyle)
            ?: builder.setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
        builder.addExtras(Bundle().apply { putString(REPLY_STATUS_PREFIX + event, body); putBoolean(REPLY_SENT_EXTRA, state == ReplyState.Sent) })
        val updated = builder.build().apply { extras.putCharSequence(android.app.Notification.EXTRA_TEXT, body) }
        try { manager.notify(tag, 1, updated) } catch (_: SecurityException) { }
        return
    }
    val builder = if (posted != null) NotificationCompat.Builder(context, posted.notification).clearActions().also { builder ->
        // The compat copy does not carry the lock-screen version over; the shade text may be private, the lock screen's never is.
        posted.notification.publicVersion?.let(builder::setPublicVersion)
    } else {
        if (state != ReplyState.NotSent && state != ReplyState.Unsure) return
        ensureActivityChannels(manager, context)
        val open = PendingIntent.getActivity(context, 0, Intent(context, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        NotificationCompat.Builder(context, alertingChannel(manager, "hermes-messages", context)).setSmallIcon(noticeBadgeIcon("message")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(currentAssistantName).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setAutoCancel(true).setContentIntent(open)
            .setPublicVersion(NotificationCompat.Builder(context, alertingChannel(manager, "hermes-messages", context)).setSmallIcon(noticeBadgeIcon("message")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle(currentAssistantName).setContentText(replyText(context, "Open Beacon to view private activity.")).build())
    }
    builder.setContentText(body).setOnlyAlertOnce(true).quietly(group = posted?.notification?.group).setProgress(0, 0, state == ReplyState.Sending)
    val messaging = posted?.notification?.let { replyStatusStyle(it, event, body) }
    if (messaging != null) builder.setStyle(messaging)
    else builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
    if (state == ReplyState.Sent) builder.setTimeoutAfter(SENT_NOTICE_MILLIS)
    val retry = if (state == ReplyState.NotSent && row != null && scope != null) sendAgainAction(context, source, event, conversation, row, session, scope, admission) else null
    val scheduled = posted != null && scope != null && restoreScheduleActions(builder, posted.notification, context, source, event, conversation, session, scope, admission, retry)
    if (!scheduled && (retry != null || state == ReplyState.Sending || state == ReplyState.Unsure)) {
        retry?.let(builder::addAction)
        posted?.notification?.let { notice ->
            actionsOf(notice)
                .firstOrNull { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }?.let(builder::addAction)
        }
    }
    builder.addExtras(Bundle().apply { putBoolean(REPLY_SENT_EXTRA, state == ReplyState.Sent || state == ReplyState.Sending); putString(REPLY_STATUS_PREFIX + event, body) })
    val updated = builder.build().apply { extras.putCharSequence(android.app.Notification.EXTRA_TEXT, body) }
    try { manager.notify(tag, 1, updated) } catch (_: SecurityException) { /* Notification permission was revoked. */ }
}

/** 210: a message with a file reached Hermes after the owner left Beacon. Quiet, once for each message; nothing while Beacon is in front. */
internal suspend fun showSentNotice(context: Context, send: PendingSend, inFront: Boolean = dev.hermes.android.ui.LockLeaveStore.foregroundActivities > 0) {
    if (inFront) return
    val app = context.applicationContext as BeaconApplication
    val manager = app.getSystemService(NotificationManager::class.java)
    val private = app.privateChats.isPrivate(send.scope)
    val words = if (private || dev.hermes.android.ui.LockLeaveStore.dueNow(app) || !runCatching { app.preferences.data.first().let(AppPreferences::read).alertMessageText }.getOrDefault(false)) ""
        else send.draft.text.ifBlank { send.draft.attachments.joinToString { it.string("name") } }
    val channel = workingChannel(app, manager)
    val title = serviceText(app, ReplyStrings.SENT)
    // A private chat stands in no list the phone keeps: its receipt names none and only brings Beacon back.
    val chat = (if (private) Intent(app, BeaconActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        else dev.hermes.android.shortcuts.openChatIntent(app, send.scope.session)).setIdentifier("sent:${send.submissionId}")
    // Another profile may be open by the time he taps: the hand-off's way checks the account and goes to the message's own profile.
    if (!private) dev.hermes.android.handoffFields(send.scope.origin, send.scope.profile, send.scope.session).forEach { (name, value) -> chat.putExtra(name, value) }
    val open = PendingIntent.getActivity(app, 0, chat, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun titled() = NotificationCompat.Builder(app, channel).setSmallIcon(noticeBadgeIcon("sent")).setColor(BEACON_NOTICE_GOLD).setContentTitle(title)
    val notice = titled().setContentIntent(open).setAutoCancel(true).quietly().setTimeoutAfter(SENT_NOTICE_MILLIS)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(titled().build())
        .addExtras(Bundle().apply { putString(NOTICE_ACCOUNT_EXTRA, noticeAccount(send.scope)) })
    if (words.isNotBlank()) notice.setContentText(boundedNotificationText(words, 160))
    try { manager.notify("sent:${send.submissionId}", 1, notice.build()) } catch (_: SecurityException) { /* Notification permission was revoked. */ }
}

internal fun restoreMissingReply(context: Context, source: String, event: String, conversation: String, session: String, scope: Scope, admission: String) {
    val manager = context.getSystemService(NotificationManager::class.java)
    val tag = pushNoticeTag(source, event, conversation, "completion")
    val notice = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }?.notification ?: return
    val currentEvent = notice.extras.getString(NOTICE_EVENT_EXTRA).orEmpty().ifBlank { event }
    val builder = NotificationCompat.Builder(context, notice).clearActions().setOnlyAlertOnce(true).quietly(group = notice.group).setProgress(0, 0, false)
    notice.publicVersion?.let(builder::setPublicVersion)
    val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notice)
    if (style == null && notice.extras.getString(NOTICE_EVENT_EXTRA).isNullOrBlank()) {
        manager.cancel(tag, 1)
        return
    }
    val old = notice.extras.getString(REPLY_STATUS_PREFIX + event).orEmpty()
    if (old.isNotEmpty()) style?.messages?.removeAll { it.person == null && it.text.toString() == old }
    if (style != null) builder.setStyle(style).setContentText(style.messages.lastOrNull()?.text ?: "")
    else notificationFallback("completion") { serviceText(context, it) }.second.let { builder.setContentText(it).setStyle(NotificationCompat.BigTextStyle().bigText(it)) }
    if (!restoreScheduleActions(builder, notice, context, source, currentEvent, conversation, session, scope, admission, null)) {
        builder.addAction(replyAction(context, source, currentEvent, conversation, session, scope, admission))
        actionsOf(notice).firstOrNull { it.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ }?.let(builder::addAction)
    }
    builder.addExtras(Bundle().apply { putString(REPLY_STATUS_PREFIX + event, null); putBoolean(REPLY_SENT_EXTRA, false) })
    runCatching { manager.notify(tag, 1, builder.build()) }
}

/**
 * Sends [text] to the chat this notice belongs to. The route is fetched again with the notice's own bound account and profile, so the
 * chat comes from Hermes and not from the notification; the outcome says what the notice may claim.
 */
internal suspend fun sendNotificationReply(context: Context, source: String, event: String, text: String, expectedSession: String, requestId: String, locked: () -> Boolean): ReplyState {
    val app = context.applicationContext as BeaconApplication
    val message = cleanReply(text)
    if (!validOpaque(source) || !validOpaque(event) || message == null || !app.push.permitsIncoming(source)) return ReplyState.NotSent
    val binding = app.push.binding(source) ?: return ReplyState.NotSent
    val scope = runCatching { Scope(trustedOrigin(binding.getString("origin")), binding.getString("owner"), binding.getString("profile"), nativeProvider = binding.string("native_provider")) }.getOrNull() ?: return ReplyState.NotSent
    fun authorized() = app.push.binding(source)?.toString() == binding.toString() && app.auth.read(scope.origin).authorizesPushSource(scope)
    if (!authorized()) return ReplyState.NotSent
    val client = try { app.push.clientFor(binding) } catch (_: Exception) { return ReplyState.NotSent }
    var attempted = false
    try {
        return withTimeout(REPLY_TIMEOUT_MILLIS) {
            client.bootstrap()
            if (client.scope != scope || !authorized()) return@withTimeout ReplyState.NotSent
            val session = replySession(client.nativeRequest("/api/plugins/beacon/mobile/notifications/events/$event"), source, event, scope)?.takeIf { it == expectedSession } ?: return@withTimeout ReplyState.NotSent
            if (!authorized() || locked()) return@withTimeout ReplyState.NotSent
            attempted = true
            replyOutcome(client.post("/api/chat/start", replyStartBody(session, message, scope.profile, requestId))).also {
                // 255: the same mark the phone's other sends leave, so this reply gets its clock.
                if (it == ReplyState.Sent) runCatching { app.cache.write(scope.session(session), RUNNING_TURN_KIND, requestId) }
            }
        }
    } catch (e: TimeoutCancellationException) {
        return replyOutcomeFor(e, attempted)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return replyOutcomeFor(e, attempted)
    } finally { client.closeNative() }
}

internal fun Intent.replyScope(session: String, scope: Scope, admission: String): Intent =
    putExtra("session", session).putExtra("origin", scope.origin).putExtra("owner", scope.owner)
        .putExtra("profile", scope.profile).putExtra("provider", scope.nativeProvider).putExtra("admission", admission)

internal fun Intent.replyScope(): Scope = Scope(getStringExtra("origin").orEmpty(), getStringExtra("owner").orEmpty(),
    getStringExtra("profile").orEmpty(), nativeProvider = getStringExtra("provider").orEmpty())

internal data class NoticeExtras(val source: String, val event: String, val conversation: String, val session: String, val admission: String, val scope: Scope)

internal fun Intent.noticeExtras(): NoticeExtras? {
    val source = getStringExtra("source").orEmpty()
    val event = getStringExtra("event").orEmpty()
    val conversation = getStringExtra("conversation").orEmpty()
    val session = getStringExtra("session").orEmpty()
    if (!validOpaque(source) || !validOpaque(event) || !validOpaque(conversation) || !validOpaque(session)) return null
    return NoticeExtras(source, event, conversation, session, getStringExtra("admission").orEmpty(), replyScope())
}

internal fun noticeAdmission(app: BeaconApplication, scope: Scope): String? {
    val current = app.auth.read(scope.origin)
    return current.takeIf { it.cachedScopeFor(scope.origin, replacingAccount = false)?.sameAccount(scope) == true }?.signInAdmission?.id
}

internal fun replyAuthorized(app: BeaconApplication, source: String, scope: Scope, admission: String): Boolean {
    val binding = app.push.binding(source) ?: return false
    val current = runBlocking { app.preferences.data.first() }
    return (current[stringPreferencesKey("origin")] ?: BuildConfig.DEFAULT_ORIGIN) == scope.origin &&
        current[booleanPreferencesKey("setup_complete")] == true && app.auth.read(scope.origin).cachedScopeFor(scope.origin, replacingAccount = false)?.sameAccount(scope) == true &&
        app.push.permitsIncoming(source) && binding.optString("origin") == scope.origin && binding.optString("owner") == scope.owner &&
        binding.optString("profile") == scope.profile && binding.optString("native_provider") == scope.nativeProvider &&
        app.auth.read(scope.origin).authorizesPushSource(scope) && admission.isNotBlank() && noticeAdmission(app, scope) == admission
}

/** The existing protected chat outbox keeps a refused reply and its in-app Retry without changing the composer's draft. */
internal fun addNotificationReply(box: Draft?, text: String, id: String): Draft = (box ?: Draft()).let {
    it.copy(queued = it.queued + QueuedMessage(text, id = id, state = "settled", outcome = "cancelled"))
}

class NotificationReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != REPLY_ACTION && intent.action != REPLY_AGAIN_ACTION) return
        val (source, event, conversation, session, admission, account) = intent.noticeExtras() ?: return
        val typed = if (intent.action == REPLY_ACTION) cleanReply(RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY_KEY)) else null
        val row = if (intent.action == REPLY_ACTION) java.util.UUID.randomUUID().toString() else intent.getStringExtra("row").orEmpty()
        if (intent.action == REPLY_ACTION && typed == null) {
            showReplyState(context, source, event, conversation, ReplyState.NotSent)
            return
        }
        if (!validOpaque(row)) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures).launch {
            val app = context.applicationContext as BeaconApplication
            try {
                val chat = account.session(session)
                if (typed != null) app.cache.changeBox(chat) { box -> addNotificationReply(box, typed, row) }
                // 270 M2: Beacon's own lock refuses a reply too; the words stay in the outbox and the notice offers Send again.
                val authorized = replyAuthorized(app, source, account, admission) && !context.shadeTapRefused()
                if (authorized) showReplyState(context, source, event, conversation, ReplyState.Sending, row, session, account, admission)
                val sent = authorized && NotificationReplyJob.enqueue(context, source, event, conversation, row, session, account, admission)
                if (!sent) showReplyState(context, source, event, conversation, ReplyState.NotSent, row, session, account, admission)
            } catch (_: Exception) {
                showReplyState(context, source, event, conversation, ReplyState.NotSent)
            } finally { pending.finish() }
        }
    }
}

internal fun notificationReplyBoundary(raw: String?, scope: Scope): String? {
    if (raw == null) return null
    val rows = runCatching { queueProofRows(scope, JSONObject(raw)) }.getOrNull() ?: return null
    return pendingSendBoundary(rows.mapIndexed { index, row -> Message.from(row, index, scope.session) })
}

internal fun finishNotificationReply(box: Draft?, row: String, state: ReplyState, afterRowId: String? = null): Draft? =
    box?.copy(queued = box.queued.mapNotNull {
        if (it.id != row || it.state != "unknown") it
        else when (state) {
            ReplyState.Sent -> null
            ReplyState.NotSent -> it.copy(state = "settled", outcome = "cancelled")
            ReplyState.Unsure -> it.copy(state = "settled", outcome = UNCONFIRMED_OUTCOME, afterRowId = it.afterRowId ?: afterRowId)
            ReplyState.Sending -> it
        }
    })

class NotificationReplyJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures)
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        dev.hermes.android.data.PhoneMetrics.jobRan()
        running?.cancel()
        running = scope.launch {
            try {
                while (isActive) {
                    val work = params.dequeueWork() ?: break
                    val intent = work.intent
                    val extras = intent.noticeExtras()
                    if (extras == null) { params.completeWork(work); continue }
                    val (source, event, conversation, session, admission, account) = extras
                    val row = intent.getStringExtra("row").orEmpty()
                    val app = applicationContext as BeaconApplication
                    val chat = account.session(session)
                    var text: String? = null
                    var state = ReplyState.Unsure
                    var cutOff = false
                    var afterRowId: String? = null
                    try {
                        afterRowId = runCatching { notificationReplyBoundary(app.cache.read(chat, "session"), chat) }.getOrNull()
                        val claimed = app.cache.changeBox(chat, commitIf = { replyAuthorized(app, source, account, admission) }) { box ->
                            val item = box?.queued?.firstOrNull { it.id == row }
                            cutOff = item?.state == "unknown"
                            if (item?.notSent() != true) return@changeBox null
                            text = item.text
                            box.copy(queued = box.queued.map {
                                if (it.id == row) it.copy(state = "unknown", outcome = "", afterRowId = it.afterRowId ?: afterRowId) else it
                            })
                        }
                        if (claimed == null) {
                            // An earlier run ended while it posted this reply: Hermes may have it.
                            if (cutOff) {
                                runCatching {
                                    app.cache.changeBox(chat) { box ->
                                        finishNotificationReply(box, row, ReplyState.Unsure, afterRowId)
                                    }
                                }
                                showReplyState(this@NotificationReplyJob, source, event, conversation, ReplyState.Unsure, session = session, scope = account, admission = admission)
                            } else if (!replyAuthorized(app, source, account, admission))
                                showReplyState(this@NotificationReplyJob, source, event, conversation, ReplyState.NotSent, row, session, account, admission)
                            else restoreMissingReply(this@NotificationReplyJob, source, event, conversation, session, account, admission)
                            params.completeWork(work); continue
                        }
                        state = sendNotificationReply(this@NotificationReplyJob, source, event, requireNotNull(text), session, row) {
                            shadeTapRefused() || !replyAuthorized(app, source, account, admission)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { state = ReplyState.Unsure }
                    finally {
                        if (text != null) withContext(NonCancellable) {
                            runCatching {
                                app.cache.changeBox(chat) { box ->
                                    finishNotificationReply(box, row, state, afterRowId)
                                }
                            }
                            runCatching { showReplyState(this@NotificationReplyJob, source, event, conversation, state, row.takeIf { state == ReplyState.NotSent }, session, account, admission) }
                        }
                    }
                    params.completeWork(work)
                }
            } finally { if (isActive) jobFinished(params, false) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { running?.cancel(); return false }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
    companion object {
        internal const val JOB_ID = 7246
        fun enqueue(context: Context, source: String, event: String, conversation: String, row: String, session: String, scope: Scope, admission: String): Boolean {
            if (!validOpaque(source) || !validOpaque(event) || !validOpaque(row) || !validOpaque(session) || !(context.applicationContext as BeaconApplication).push.permitsIncoming(source)) return false
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
            val work = Intent().putExtra("source", source).putExtra("event", event).putExtra("conversation", conversation).putExtra("row", row).replyScope(session, scope, admission)
            return scheduler.enqueueNow(context, JOB_ID, NotificationReplyJob::class.java, work, expedited = true) ||
                scheduler.enqueueNow(context, JOB_ID, NotificationReplyJob::class.java, work)
        }
    }
}
