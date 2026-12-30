package dev.hermes.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.data.ALERT_MESSAGE_TEXT
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.push.persistPushBindings
import dev.hermes.android.push.DeliveryLog
import dev.hermes.android.push.TICK_NOTICE_ID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Installs only a fresh synthetic origin/source and restores the test's permission and visibility changes. */
internal class BackgroundActivityFixture(val app: BeaconApplication, origin: String = "https://activity-notice-fixture.invalid") : AutoCloseable {
    val scope = Scope(origin, "synthetic-owner", "default", nativeProvider = "fixture")
    val chat = scope.session("synthetic-conversation")
    val conversationRef = hmac("synthetic-reference-key", "conversation:${scope.owner}:${scope.profile}:${chat.session}")
    val source = "activity-" + UUID.randomUUID().toString().replace("-", "")
    val manager = app.getSystemService(NotificationManager::class.java)
    val activity = "work-" + UUID.randomUUID().toString().replace("-", "")
    val event = "event-" + UUID.randomUUID().toString().replace("-", "")
    val nativeTag get() = "native:${("$source\u0000$activity").digest()}"
    private val originalAuth = app.auth.read(scope.origin)
    private val originalVisible = app.calls.uiVisible
    private val workingChannelExisted = manager.getNotificationChannel("hermes-working") != null
    private val originalQuietSummary = manager.activeNotifications.firstOrNull { it.tag == "beacon-quiet-summary" && it.id == 5 }?.notification
    private val prefs = app.getSharedPreferences("push-binding", Context.MODE_PRIVATE)
    private val bindingKey = "source:${source.digest()}"
    private val originalBinding = prefs.getString(bindingKey, null)
    private val permission = Build.VERSION.SDK_INT < 33 || app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private val events = mutableMapOf<String, String>()
    private val activityTags = mutableSetOf<String>()
    fun rememberActivity(activity: String) { activityTags += "native:${("$source\u0000$activity").digest()}" }
    private val fixtureChannel = "activity-fixture-" + UUID.randomUUID().toString()
    private val deliveryPrefs = DeliveryLog.accountPreferences(app)
    private val deliveryKeys = setOf("last_alert_at", "heard_at", "test_event", "test_at", "dropped_at", "heard_strip_v1")
    private val originalDelivery = deliveryPrefs.all.filterKeys { it in deliveryKeys }
    private val alertTextKey = stringPreferencesKey(ALERT_MESSAGE_TEXT)
    private val originalAlertMessageText = runBlocking { app.preferences.data.first()[alertTextKey] }

    init {
        if (Build.VERSION.SDK_INT >= 33 && !permission) InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        app.auth.write(AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard",
            bearer = NativeBearerRecord("synthetic-access", "synthetic-refresh", System.currentTimeMillis() + 3_600_000, scope.origin, scope.owner, scope.profile, "fixture")))
        val binding = json("source" to source, "origin" to scope.origin, "owner" to scope.owner, "profile" to scope.profile,
            "native_provider" to scope.nativeProvider, "backend" to "hermes-dashboard", "target" to "synthetic-target")
        persistPushBindings(prefs, mapOf(bindingKey to android.util.Base64.encodeToString(app.cipher.encrypt(binding.toString().toByteArray(), bindingKey), android.util.Base64.NO_WRAP)))
    }

    fun data(kind: String, id: String = event): Map<String, String> {
        events[id] = kind
        return mapOf("source_ref" to source, "event_id" to id, "conversation_ref" to conversationRef, "activity_ref" to activity,
            "kind" to kind, "expires_at" to (System.currentTimeMillis() / 1000 + 300).toString(), "created_at" to (System.currentTimeMillis() / 1000).toString())
    }

    private fun hmac(key: String, value: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
        return mac.doFinal(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun postLegacyWorkingCard() {
        manager.createNotificationChannel(NotificationChannel(fixtureChannel, "Synthetic existing channel", NotificationManager.IMPORTANCE_HIGH).apply { enableVibration(true) })
        val card = NotificationCompat.Builder(app, fixtureChannel).setSmallIcon(R.drawable.ic_beacon_notification).setContentTitle("Synthetic previous work")
            .setSilent(true).setOngoing(true).addExtras(android.os.Bundle().apply { putString("native_source", source) }).build()
        manager.notify(nativeTag, 3, card)
        await { manager.activeNotifications.any { it.tag == nativeTag && it.id == 3 } }
    }

    fun setRunningTurn(submission: String = "synthetic-phone-send") {
        runBlocking { app.cache.write(chat, "running-turn", submission) }
    }

    fun setAlertMessageText(show: Boolean) {
        runBlocking { app.preferences.edit { values ->
            if (show) values.remove(alertTextKey) else values[alertTextKey] = "off"
        } }
    }

    fun channelSettings() = manager.notificationChannels.associate { channel ->
        channel.id to listOf(channel.importance, channel.sound?.toString(), channel.shouldVibrate(), channel.vibrationPattern?.toList(), channel.hasUserSetImportance())
    }

    fun card(id: String) = manager.activeNotifications.firstOrNull { it.tag == dev.hermes.android.push.pushNoticeTag(source, id, conversationRef, events[id].orEmpty()) && it.id == 1 }?.notification

    fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        check(condition()) { "Synthetic notification condition did not settle" }
    }

    override fun close() {
        try {
            runBlocking { app.cache.delete(chat, "running-turn") }
            manager.cancel(nativeTag, TICK_NOTICE_ID)
            val owned = manager.activeNotifications.filter { it.notification.extras.getString("native_source") == source }
            owned.forEach { manager.cancel(it.tag, it.id) }
            events.forEach { (id, kind) -> manager.cancel(dev.hermes.android.push.pushNoticeTag(source, id, conversationRef, kind), 1) }
            if (originalQuietSummary == null) manager.cancel("beacon-quiet-summary", 5)
            else manager.notify("beacon-quiet-summary", 5, NotificationCompat.Builder(app, originalQuietSummary).setOnlyAlertOnce(true).setSilent(true).build())
            manager.deleteNotificationChannel(fixtureChannel)
            if (!workingChannelExisted) manager.deleteNotificationChannel("hermes-working")
            val dismissals = app.getSharedPreferences("activity-dismissals", Context.MODE_PRIVATE)
            val edit = dismissals.edit().remove(nativeTag)
            activityTags.forEach { tag ->
                edit.remove(tag)
                dismissals.all.keys.filter { it.startsWith("end:$tag:") }.forEach { edit.remove(it) }
            }
            edit.commit()
            persistPushBindings(prefs, mapOf(bindingKey to originalBinding))
            if (originalAuth.owner.isBlank() && originalAuth.bearer == null && originalAuth.cookies.isEmpty()) runBlocking { app.auth.remove(scope.origin) } else app.auth.write(originalAuth)
            runBlocking { app.preferences.edit { values ->
                if (originalAlertMessageText == null) values.remove(alertTextKey) else values[alertTextKey] = originalAlertMessageText
            } }
        } finally {
            app.calls.uiVisible = originalVisible
            try {
                val edit = deliveryPrefs.edit()
                deliveryKeys.forEach { edit.remove(it) }
                originalDelivery.forEach { (key, value) -> when (value) {
                    is Long -> edit.putLong(key, value)
                    is Int -> edit.putInt(key, value)
                    is String -> edit.putString(key, value)
                    is Boolean -> edit.putBoolean(key, value)
                    is Float -> edit.putFloat(key, value)
                    is Set<*> -> edit.putStringSet(key, value.map { it as String }.toSet())
                    else -> error("Unsupported saved delivery preference")
                } }
                check(edit.commit()) { "Could not restore synthetic delivery-log changes" }
                check(deliveryPrefs.all.filterKeys { it in deliveryKeys } == originalDelivery) { "Delivery-log restoration was not retained" }
            } finally {
                // The runner grants POST_NOTIFICATIONS before a run and restores the baseline after it. A revoke here kills the
                // app process (ActivityManager: permissions revoked) and the whole instrumentation run with it, so the restore is
                // the runner's, never this fixture's.
            }
        }
    }
}
