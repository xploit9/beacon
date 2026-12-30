package dev.hermes.android.push

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.hermes.android.BeaconActivity
import dev.hermes.android.ui.StrictMaker
import dev.hermes.android.ui.thisPhoneStrictMaker
import java.util.Date

internal const val KILL_FIX_NOTICE = "Your phone stopped Beacon at {0} · Fix"
internal const val KILL_FIX_DEEP_LINK = "beacon://keep-running"
private const val KILL_FIX_ID = 7347
private const val KILL_FIX_PREFS = "background-kill-fix"
private const val KILL_FIX_SHOWN = "shown"

/** The real stop time in the Fix line; the template is translated by the caller. */
internal fun killFixText(template: String, time: String): String = template.replace("{0}", time)

/** A background system kill of the previous process, shown only on Honor while Keep connected was on and within 12 hours, before Fix is taken once. */
internal fun killFixDue(
    maker: StrictMaker?, stop: Pair<String, Long>?, shown: Boolean,
    keepConnectedEnabled: Boolean, now: Long,
): Boolean = !shown && maker == StrictMaker.HONOR &&
    recentStop(stop, keepConnectedEnabled, now) == "Stopped by Android"

internal object KillDetector {
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(KILL_FIX_PREFS, Context.MODE_PRIVATE)

    /** Posts the one Fix notification when the previous process was stopped by MagicOS; returns whether it was shown now. */
    fun showIfNeeded(context: Context): Boolean {
        val app = context.applicationContext
        val maker = thisPhoneStrictMaker()
        val shown = prefs(app).getBoolean(KILL_FIX_SHOWN, false)
        val stop = DeliveryLog.lastStop(app) ?: return false
        if (!killFixDue(maker, stop, shown, KeepConnectedService.isEnabled(app), System.currentTimeMillis())) return false
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        val time = android.text.format.DateFormat.getTimeFormat(app).format(Date(stop.second))
        val text = killFixText(serviceText(app, KILL_FIX_NOTICE), time)
        val open = PendingIntent.getActivity(app, KILL_FIX_ID,
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(KILL_FIX_DEEP_LINK), app, BeaconActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(app, alertingChannel(manager, "hermes-tasks", app))
            .setSmallIcon(noticeBadgeIcon("service")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true).quietly(false).build()
        val posted = runCatching { manager.notify(KILL_FIX_ID, notification) }.isSuccess
        if (posted) prefs(app).edit().putBoolean(KILL_FIX_SHOWN, true).apply()
        return posted
    }
}
