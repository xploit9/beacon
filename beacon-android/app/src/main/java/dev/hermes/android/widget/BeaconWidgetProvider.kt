package dev.hermes.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BuildConfig
import dev.hermes.android.R
import dev.hermes.android.beaconProfileScope
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.data.cachedScopeFor
import dev.hermes.android.preferences
import dev.hermes.android.push.keepConnectedTalkPending
import dev.hermes.android.push.serviceText
import dev.hermes.android.shortcuts.NEW_CHAT_ACTION
import dev.hermes.android.ui.ChatGlance
import dev.hermes.android.ui.GLANCE_PROFILES_KIND
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.assistantName
import dev.hermes.android.ui.decodeGlanceProfiles
import dev.hermes.android.ui.decodeGlances
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** A lock-screen widget host hides the answer line, while blank storage shows the empty invitation. */
internal fun widgetAnswerText(answer: String, locked: Boolean, empty: String, hidden: String): String = when {
    answer.isBlank() -> empty
    locked -> hidden
    else -> answer
}

/** One whitespace-normalized widget line. */
internal fun widgetAnswerLine(answer: String): String = answer.trim().replace(Regex("\\s+"), " ")

class BeaconWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pending = goAsync()
        launchWidgetUpdate(context.applicationContext, appWidgetManager, appWidgetIds, pending)
    }

    companion object {
        /** Refreshes every placed widget from the encrypted glance cache. */
        fun refresh(context: Context) {
            val app = context.applicationContext
            launchWidgetUpdate(app, AppWidgetManager.getInstance(app))
        }
    }
}

internal fun widgetLocked(hostCategory: Int): Boolean = hostCategory == AppWidgetProviderInfo.WIDGET_CATEGORY_KEYGUARD

private fun launchWidgetUpdate(context: Context, manager: AppWidgetManager, ids: IntArray? = null, pending: android.content.BroadcastReceiver.PendingResult? = null) {
    CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures).launch {
        try {
            val widgets = ids ?: manager.getAppWidgetIds(ComponentName(context, BeaconWidgetProvider::class.java))
            if (widgets.isEmpty()) return@launch
            val beaconLocks = LockLeaveStore.choice(context) != "off"
            val content = runCatching { latestWidgetContent(context) }.getOrElse { WidgetContent("", "") }
            widgets.forEach { id ->
                val host = manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_HOST_CATEGORY, 0)
                manager.updateAppWidget(id, widgetViews(context, content.answer, beaconLocks || widgetLocked(host), content.assistant))
            }
        } catch (error: RuntimeException) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            dev.hermes.android.reportLocalFailure(error, announce = false)
        } finally {
            pending?.finish()
        }
    }
}

private data class WidgetContent(val answer: String, val assistant: String)

private suspend fun latestWidgetContent(context: Context): WidgetContent {
    val app = context.applicationContext as? BeaconApplication ?: return WidgetContent("", "")
    val prefs = app.preferences.data.first()
    val assistant = AppPreferences.read(prefs).assistantName
    val origin = prefs[stringPreferencesKey("origin")] ?: BuildConfig.DEFAULT_ORIGIN
    if (origin.isBlank() || prefs[booleanPreferencesKey("setup_complete")] != true) return WidgetContent("", assistant)
    val account = runCatching { app.auth.read(origin).cachedScopeFor(origin, replacingAccount = false) }.getOrNull() ?: return WidgetContent("", assistant)
    val accountScope = account.copy(profile = "", session = "")
    val profiles = linkedSetOf(beaconProfileScope(account, AppPreferences.read(prefs).assistantProfile).profile)
    if (account.profile.isNotBlank()) profiles += account.profile
    profiles += decodeGlanceProfiles(app.cache.read(accountScope, GLANCE_PROFILES_KIND)).take(16)
    val glances = mutableListOf<ChatGlance>()
    for (profile in profiles) {
        val stored = app.cache.read(account.copy(profile = profile, session = ""), "chat-glances") ?: continue
        glances += decodeGlances(profile, stored)?.rows?.values.orEmpty()
    }
    val answer = glances.filter { it.role == "assistant" && it.preview.isNotBlank() }
        .maxWithOrNull(compareBy<ChatGlance> { it.at }.thenBy { it.seen })?.preview.orEmpty()
    return WidgetContent(answer, assistant)
}

internal fun widgetViews(context: Context, answer: String, locked: Boolean, assistant: String = ""): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.beacon_widget)
    val empty = assistantName(serviceText(context, "Ask Beacon"), assistant.ifBlank { dev.hermes.android.data.DEFAULT_ASSISTANT_NAME })
    val text = widgetAnswerLine(widgetAnswerText(answer, locked, empty, serviceText(context, "Unlock to see the last answer")))
    views.setTextViewText(R.id.beacon_widget_answer, text)
    views.setContentDescription(R.id.beacon_widget_answer, text)
    views.setTextViewText(R.id.beacon_widget_talk, serviceText(context, "Talk"))
    views.setTextViewText(R.id.beacon_widget_type, serviceText(context, "Type"))
    val (talk, type) = widgetPendingIntents(context)
    views.setOnClickPendingIntent(R.id.beacon_widget_talk, talk)
    views.setOnClickPendingIntent(R.id.beacon_widget_type, type)
    return views
}

internal fun widgetPendingIntents(context: Context): Pair<PendingIntent, PendingIntent> {
    val talk = keepConnectedTalkPending(context)
    val typeIntent = widgetTypeLaunchIntent(context)
    val type = PendingIntent.getActivity(context, 0x4255, typeIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    return talk to type
}

internal fun widgetTypeLaunchIntent(context: Context): Intent =
    Intent(context, BeaconActivity::class.java).setAction(NEW_CHAT_ACTION)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
