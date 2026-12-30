package dev.hermes.android.push

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.data.validNativeProfile
import dev.hermes.android.shortcuts.openChatIntent
import dev.hermes.android.storageFailures
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** One line per kind of question Hermes can hold open. No site, name or code ever goes on a lock screen. */
internal fun securePromptNoticeTitle(method: String): String = when (method) {
    "vault.unlock_prompt" -> "Unlock your password manager"
    "vault.save_login" -> "Save a login"
    "vault.code" -> "Enter a verification code"
    else -> "Hermes needs you"
}

internal fun <T> secureNoticeSnapshot(started: Long, current: Long, notices: List<T>): List<T>? =
    notices.takeIf { started == current }

internal object SecurePromptNotice {
    private const val TAG = "secure-input"
    private const val ID = 1
    const val EXTRA = "secure_notice"
    private val io = CoroutineScope(Dispatchers.IO + storageFailures)
    private var generation = 0L
    private var inspecting = false
    private var inspected = false
    private var account: String? = null
    private val shown = mutableMapOf<String, Bundle>()
    private val beforeInspection = mutableMapOf<String, (Bundle) -> Boolean>()

    private fun accountKey(scope: Scope) = scope.copy(profile = "", session = "").key
    private fun questionKey(scope: Scope, method: String, id: String) = (scope.key + "|" + method + "|" + id).digest()
    private fun tag(question: String) = "$TAG:$question"

    fun target(context: Context, owner: Scope, tag: String): Scope? {
        if (!tag.startsWith("$TAG:")) return null
        val extras = noticeAttempt { context.getSystemService(NotificationManager::class.java)?.activeNotifications }
            ?.firstOrNull { it.id == ID && it.tag == tag }?.notification?.extras?.getBundle(EXTRA) ?: return null
        if (extras.getString("account") != accountKey(owner) || extras.getLong("deadline") <= System.nanoTime() / 1_000_000) return null
        val profile = extras.getString("profile")?.takeIf(::validNativeProfile) ?: return null
        val chat = extras.getString("session")?.takeIf(::validOpaque) ?: return null
        return owner.copy(profile = profile, session = chat)
    }

    @Synchronized fun post(context: Context, scope: Scope, method: String, id: String, deadline: Long) {
        val owner = accountKey(scope)
        val window = deadline - System.nanoTime() / 1_000_000
        if (window <= 0 || account?.let { it != owner } == true || !validOpaque(scope.session) || !validOpaque(id)) return
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        shown.entries.removeAll { it.value.getLong("deadline") <= System.nanoTime() / 1_000_000 }
        val question = questionKey(scope, method, id)
        val tag = tag(question)
        if (tag in shown) return
        ensureActivityChannels(manager, context)
        val channel = promptNotificationChannel(manager, context)
        val route = Bundle().apply {
            putString("account", owner); putString("profile", scope.profile); putString("session", scope.session)
            putString("chat", scope.key); putString("question", question); putLong("deadline", deadline)
        }
        val open = openChatIntent(context, scope.session).setIdentifier(tag).putExtra(EXTRA, tag)
        val pending = PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val answer = serviceText(context, "Open Beacon to answer.")
        val public = NotificationCompat.Builder(context, channel).setSmallIcon(noticeBadgeIcon("prompt")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(serviceText(context, "Hermes needs you")).setContentText(answer).build()
        val notice = NotificationCompat.Builder(context, channel).setSmallIcon(noticeBadgeIcon("prompt")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(serviceText(context, securePromptNoticeTitle(method))).setContentText(answer)
            .setCategory(NotificationCompat.CATEGORY_REMINDER).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
            .setContentIntent(pending).setOnlyAlertOnce(true).setTimeoutAfter(window).quietly(false)
            .addExtras(Bundle().apply { putBundle(EXTRA, route) }).build()
        if (manager.postBeaconNotice(tag, ID, notice)) { shown[tag] = route; ++generation }
    }

    @Synchronized private fun inspect(context: Context) {
        if (inspected || inspecting) return
        inspecting = true
        val started = generation
        io.launch {
            val manager = context.getSystemService(NotificationManager::class.java)
            val active = noticeAttempt { manager?.activeNotifications }.orEmpty().asList()
            synchronized(this@SecurePromptNotice) {
                inspecting = false
                val snapshot = secureNoticeSnapshot(started, generation, active) ?: run { inspect(context); return@synchronized }
                for (notice in snapshot) {
                    val key = notice.tag ?: continue
                    if (notice.id != ID || key != TAG && !key.startsWith("$TAG:")) continue
                    if (key in shown) continue
                    val extra = notice.notification.extras.getBundle(EXTRA)
                    if (extra == null) { if (account != null || beforeInspection.isNotEmpty()) manager?.cancel(key, ID); continue }
                    if (account?.let { extra.getString("account") != it } == true || beforeInspection.values.any { it(extra) }) manager?.cancel(key, ID)
                    else shown[key] = extra
                }
                beforeInspection.clear()
                inspected = true
            }
        }
    }

    @Synchronized private fun remove(context: Context, key: String, match: (Bundle) -> Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val changed = shown.entries.removeAll { (tag, extra) -> match(extra).also { if (it) manager?.cancel(tag, ID) } }
        if (!inspected) { beforeInspection[key] = match; inspect(context) }
        if (changed) ++generation
    }

    @Synchronized fun reconcile(context: Context, chat: Scope, open: List<dev.hermes.android.data.SecurePrompt>) {
        val key = chat.key
        if (inspected && shown.values.none { it.getString("chat") == key }) return
        val listed = open.mapTo(HashSet()) { questionKey(it.scope, it.method, it.id) }
        remove(context, key) { it.getString("chat") == key && it.getString("question") !in listed }
    }

    @Synchronized fun withdrawn(context: Context, scope: Scope, method: String, id: String) {
        val tag = tag(questionKey(scope, method, id))
        context.getSystemService(NotificationManager::class.java)?.cancel(tag, ID)
        shown.remove(tag)
        ++generation
    }

    @Synchronized fun keepFor(context: Context, owner: Scope) {
        val kept = accountKey(owner)
        if (account == kept) return
        account = kept
        remove(context, "owner") { it.getString("account") != kept }
    }

    @Synchronized fun cancel(context: Context) {
        account = null
        context.getSystemService(NotificationManager::class.java)?.cancel(TAG, ID)
        remove(context, "all") { true }
    }
}
