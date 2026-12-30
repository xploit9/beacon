package dev.hermes.android.push

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import dev.hermes.android.R
import dev.hermes.android.shortcuts.OPEN_CHAT_ACTION

internal const val CHAT_BUBBLE_HEIGHT_DP = 360

/** The bubble's own activity reads the cached transcript and sends through the notification route without a second ViewModel. */
internal fun chatBubbleIntent(context: Context, session: String, source: String, event: String, kind: String = ""): Intent =
    Intent(context, ChatBubbleActivity::class.java).setAction(OPEN_CHAT_ACTION).setData(Uri.parse("beacon://chat/$session"))
        .putExtra("push_source", source).putExtra("push_event", event)
        .apply {
            if (validOpaque(session)) putExtra(NOTICE_SESSION_EXTRA, session)
            if (validOpaque(kind)) putExtra(NOTICE_KIND_EXTRA, kind)
        }

/** The same bubble; once its words are [read], Android keeps its notice out of the shade and takes its dot off. */
internal fun NotificationCompat.BubbleMetadata.read(read: Boolean): NotificationCompat.BubbleMetadata =
    NotificationCompat.BubbleMetadata.Builder(intent ?: return this, icon ?: return this).setDesiredHeight(desiredHeight).setSuppressNotification(read).build()

/** A conversation bubble over any app; the caller has already validated the session and its reply authority. */
internal fun chatBubbleMetadata(context: Context, session: String, source: String, event: String, kind: String = ""): NotificationCompat.BubbleMetadata {
    val open = PendingIntent.getActivity(context, session.hashCode(), chatBubbleIntent(context, session, source, event, kind),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    return NotificationCompat.BubbleMetadata.Builder(open, IconCompat.createWithResource(context, R.mipmap.ic_launcher))
        .setDesiredHeight(CHAT_BUBBLE_HEIGHT_DP)
        .setAutoExpandBubble(false)
        .build()
}
