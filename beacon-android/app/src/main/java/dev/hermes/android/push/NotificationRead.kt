package dev.hermes.android.push

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.hermes.android.BeaconApplication
import dev.hermes.android.R
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.ui.ChatGlances
import dev.hermes.android.ui.writeNotificationGlance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.lang.ref.WeakReference

private const val MARK_READ_ACTION = "dev.hermes.android.push.MARK_READ"

/** The read write's own budget inside the receiver's one broadcast (the local mark and the cleared notice never wait for it). */
private const val NOTICE_READ_WRITE_MILLIS = 8_000L

internal object GlanceReadStore {
    @Volatile private var observer = WeakReference<MutableStateFlow<ChatGlances>>(null)
    fun bind(glances: MutableStateFlow<ChatGlances>) { observer = WeakReference(glances) }
    fun changed(scope: Scope, session: String, seen: Long) {
        observer.get()?.update { glances ->
            if (glances.account == scope.copy(profile = "", session = "").key) glances.viewed(scope.profile, session, "", "", 0L, seen) else glances
        }
    }
}

internal fun markReadAction(context: Context, source: String, event: String, conversation: String, session: String,
                            scope: Scope, admission: String, whenMillis: Long): NotificationCompat.Action {
    val intent = Intent(context, NotificationReadReceiver::class.java).setAction(MARK_READ_ACTION)
        .setData(android.net.Uri.parse("hermes://mark-read/${"$source\u0000$event".digest()}"))
        .putExtra("source", source).putExtra("event", event).putExtra("conversation", conversation)
        .replyScope(session, scope, admission).putExtra("when", whenMillis)
    val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Action.Builder(R.drawable.ic_beacon_logo, serviceText(context, "Mark read"), pending)
        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ).setShowsUserInterface(false).build()
}

class NotificationReadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MARK_READ_ACTION) return
        val (source, event, conversation, session, admission, expected) = intent.noticeExtras() ?: return
        val seen = intent.getLongExtra("when", 0L).coerceAtMost(System.currentTimeMillis())
        if (seen <= 0L) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as BeaconApplication
                fun current(): Boolean = replyAuthorized(app, source, expected, admission)
                if (!current()) return@launch
                val manager = context.getSystemService(NotificationManager::class.java)
                val tag = pushNoticeTag(source, event, conversation, "completion")
                val posted = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }
                if (posted?.notification?.extras?.getString(NOTICE_EVENT_EXTRA) != event) return@launch
                app.cache.edit { writeNotificationGlance(expected, session, "", "", 0L, seen = seen, current = { current() }) }
                if (current()) {
                    GlanceReadStore.changed(expected, session, seen)
                    if (manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }?.notification?.extras?.getString(NOTICE_EVENT_EXTRA) == event) manager.cancel(tag, 1)
                }
                // Row 115 (Root, 22 Dec): the same read write the in-app Mark read sends, once, on the notice's own account and profile.
                if (!current()) return@launch
                val binding = app.push.binding(source) ?: return@launch
                try {
                    withTimeout(NOTICE_READ_WRITE_MILLIS) {
                        val client = app.push.clientFor(binding)
                        try {
                            client.bootstrap()
                            if (!current()) return@withTimeout
                            client.call("/api/session/unread", method = "POST",
                                data = json("session_id" to session, "unread" to false, "scope_key" to client.scope.session(session).key))
                        } finally { client.closeNative() }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Silent on failure: the local mark stands and nothing is queued for a retry.
                }
            } catch (_: Exception) { } finally { pending.finish() }
        }
    }
}
