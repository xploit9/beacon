package dev.hermes.android.push

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat

/** A private, content-free notice for a question whose read did not reach Hermes. */
internal fun postQuestionReadNotice(context: Context, tag: String, id: Int, icon: String, title: String, text: String, open: PendingIntent, source: String? = null) {
    if (!alertsPresentable(context)) return
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    ensureActivityChannels(manager, context)
    val channel = promptNotificationChannel(manager, context)
    val heading = serviceText(context, title)
    val line = serviceText(context, text)
    val public = NotificationCompat.Builder(context, channel).setSmallIcon(noticeBadgeIcon(icon)).setColor(BEACON_NOTICE_GOLD)
        .setContentTitle(heading).setContentText(line).build()
    val notice = NotificationCompat.Builder(context, channel).setSmallIcon(noticeBadgeIcon(icon)).setColor(BEACON_NOTICE_GOLD)
        .setContentTitle(heading).setContentText(line).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
        .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).setTimeoutAfter(120_000).quietly(false)
        .apply { source?.let { addExtras((context.applicationContext as dev.hermes.android.BeaconApplication).push.noticeMarks(it)) } }.build()
    try { manager.notify(tag, id, notice) } catch (_: SecurityException) { /* Notification permission was revoked. */ }
}
