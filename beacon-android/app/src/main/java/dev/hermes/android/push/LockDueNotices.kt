package dev.hermes.android.push

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import dev.hermes.android.BeaconApplication
import dev.hermes.android.phone.HermesPhoneRequests
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.lockAfterMillis
import kotlinx.coroutines.Job

/**
 * 270 Should 5, audit 22 Dec 2026: a notice is posted with the words the lock allows *when it is posted*. A request that
 * arrives while Beacon is open carries its full private words, and the cover later refused its buttons while the words stayed
 * in the shade. So the open notices are posted again once no screen of the app is open ([due], from
 * [dev.hermes.android.BeaconApplication]) and, for a choice that is not due yet, when its time is up ([schedule]).
 */
internal object LockDueNotices {
    private const val REPOST_REQUEST = 7251

    /** One alarm for the choice that is not due at this leave; "At once" is posted by [due] the moment the count drops. */
    fun schedule(context: Context) {
        val after = lockAfterMillis(LockLeaveStore.choice(context)) ?: return
        if (after <= 0L) return
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        // Counted from the leave the lock itself counts from: the screen going on in a small call window must not move it later.
        val now = SystemClock.elapsedRealtime()
        val at = minOf(LockLeaveStore.read(context)?.elapsedMillis ?: now, now) + after
        runCatching {
            // Exact alarm access is optional: a later alarm is still right, only less punctual.
            if (Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms())
                manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm(context))
            else manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm(context))
        }
    }

    /** No screen of the app is in front any more: post them again, but only when the lock is already due. */
    fun due(context: Context): Job? {
        if (!LockLeaveStore.dueNow(context)) return null
        cancel(context)
        return repost(context)
    }

    /** A real return or an unlock: the leave it was scheduled for is over. */
    fun cancel(context: Context) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { manager.cancel(alarm(context)) }
    }

    /** Posts the open notices again, so each takes the words and the one action the lock now allows. */
    private fun repost(context: Context): Job? {
        // 501: the call's own approval notice goes first, ahead of the burst that makes Android drop updates.
        runCatching { (context.applicationContext as BeaconApplication).calls.service?.refreshToolNotification() }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        val since = System.currentTimeMillis()
        return untilShown {
            LockLeaveStore.dueNow(context) && manager.activeNotifications.let { shown ->
                val natives = runCatching { repostNativeNoticesPublic(context, manager, shown, since) }.getOrDefault(false)
                val receipts = shown.count { it.saysPrivateWords() && postPlain(context, manager, it) } > 0
                repostCards(context, shown) || natives || receipts
            }
        }
    }

    /** True when a phone request's card did not say the public words yet. Only what is in [shown]: a swiped card stays away. */
    internal fun repostCards(context: Context, shown: Array<StatusBarNotification>): Boolean {
        val public = serviceText(context, "Open Beacon to review this request.")
        var posted = false
        HermesPhoneRequests.cards.value.forEach { card ->
            val current = shown.firstOrNull { it.tag == HermesPhoneRequests.tag(card.request.id) } ?: return@forEach
            if (current.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == public) return@forEach
            runCatching { HermesPhoneRequests.notify(context, card.request, card.card); posted = true }
        }
        return posted
    }

    private fun alarm(context: Context): PendingIntent {
        val intent = Intent(context, NativeActivityReceiver::class.java).setAction(LOCK_DUE_REPOST)
        return PendingIntent.getBroadcast(context, REPOST_REQUEST, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}

/** The alarm's own action: the lock has just fallen due while Beacon was away. */
internal const val LOCK_DUE_REPOST = "dev.hermes.android.push.LOCK_DUE_REPOST"
