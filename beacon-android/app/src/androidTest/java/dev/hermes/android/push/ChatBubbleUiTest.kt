package dev.hermes.android.push

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.LocusIdCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.R
import dev.hermes.android.shortcuts.conversationShortcutId
import dev.hermes.android.shortcuts.ensure
import dev.hermes.android.ui.LockLeaveStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatBubbleUiTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun aChatReplyBubbleCarriesTheConversationShortcutHeightAndOpenIntent() {
        val metadata = chatBubbleMetadata(context, "session_1", "source_1", "event_1")
        assertEquals(CHAT_BUBBLE_HEIGHT_DP, metadata.desiredHeight)
        assertFalse(metadata.autoExpandBubble)
        assertNotNull("the bubble opens the matching chat", metadata.intent)
        assertNotNull("the bubble carries Beacon's icon", metadata.icon)
        val info = context.packageManager.getActivityInfo(ComponentName(context, ChatBubbleActivity::class.java), 0)
        assertFalse("the bubble activity is reachable only through Beacon's pending intent", info.exported)
        assertEquals(ActivityInfo.DOCUMENT_LAUNCH_ALWAYS, info.documentLaunchMode)
    }

    @Test fun theBubblePendingIntentOpensItsEmbeddableActivity() {
        val pending = requireNotNull(chatBubbleMetadata(context, "session_1", "source_1", "event_1").intent)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val previousBlock = LockLeaveStore.blockScreenshots(context)
        LockLeaveStore.writeBlockScreenshots(context, true)
        var bubble: ChatBubbleActivity? = null
        try {
            instrumentation.runOnMainSync { pending.send() }
            instrumentation.waitForIdleSync()
            val deadline = System.currentTimeMillis() + 5_000
            while (bubble == null && System.currentTimeMillis() < deadline) {
                instrumentation.runOnMainSync {
                    bubble = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<ChatBubbleActivity>().firstOrNull()
                }
                if (bubble == null) Thread.sleep(50)
            }
            val opened = requireNotNull(bubble) { "the bubble PendingIntent did not open ChatBubbleActivity" }
            var secure = false
            instrumentation.runOnMainSync {
                secure = opened.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                opened.finish()
            }
            assertTrue("the bubble window blocks screenshots when the owner asked", secure)
        } finally {
            bubble?.let { opened -> instrumentation.runOnMainSync { if (!opened.isFinishing) opened.finish() } }
            LockLeaveStore.writeBlockScreenshots(context, previousBlock)
        }
    }

    @Test fun aPostedPreviewShapedReplyReallyCarriesBubbleMetadata() {
        if (Build.VERSION.SDK_INT >= 33) InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        val channelId = "beacon-bubble-device-check"
        manager.createNotificationChannel(NotificationChannel(channelId, "Beacon bubble check", NotificationManager.IMPORTANCE_HIGH).apply { setAllowBubbles(true) })
        val session = "session_1"
        val tag = "beacon-bubble-device-check"
        val chat = dev.hermes.android.core.Scope("https://hermes.example.com", "owner", "default", session)
        val previousBubble = if (Build.VERSION.SDK_INT >= 30) manager.bubblePreference else NotificationManager.BUBBLE_PREFERENCE_NONE
        if (Build.VERSION.SDK_INT >= 30 && previousBubble != NotificationManager.BUBBLE_PREFERENCE_ALL)
            shell("cmd notification set_bubbles ${context.packageName} 1")
        try {
            ensure(context, session, "Synthetic chat")
            val style = NotificationCompat.MessagingStyle(Person.Builder().setName("You").build())
                .setConversationTitle("Synthetic chat").setGroupConversation(false)
                .addMessage("Synthetic body.", System.currentTimeMillis(), Person.Builder().setName("Beacon").build())
            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.ic_beacon_notification)
                .setContentTitle("Synthetic reply")
                .setContentText("Synthetic body.")
                .setStyle(style)
                .setShortcutId(conversationShortcutId(session))
                .setLocusId(LocusIdCompat(session))
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setBubbleMetadata(chatBubbleMetadata(context, session, "source_1", "event_1"))
                .addExtras(android.os.Bundle().apply { putString(NOTICE_CHAT_EXTRA, chat.key) })
                .build()
            manager.notify(tag, 1, notification)
            var posted: Notification? = null
            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline) {
                posted = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }?.notification
                if (posted != null && posted.flags and Notification.FLAG_BUBBLE != 0) break
                Thread.sleep(50)
            }
            posted = requireNotNull(posted) { "the preview-shaped notification was not posted" }
            if (Build.VERSION.SDK_INT >= 30) assertTrue("notification bubbles are enabled on the emulator", manager.areBubblesEnabled())
            if (Build.VERSION.SDK_INT >= 30) assertTrue("Beacon is allowed to bubble on the emulator",
                manager.bubblePreference != NotificationManager.BUBBLE_PREFERENCE_NONE)
            val dump = shell("dumpsys notification --noredact")
            val at = dump.indexOf("channel=$channelId")
            assertTrue("dumpsys lists the posted reply", at >= 0)
            val start = dump.lastIndexOf("NotificationRecord(", at).coerceAtLeast(0)
            val end = listOf(dump.indexOf("\n    NotificationRecord(", at), dump.indexOf("\n  Snoozed notifications:", at))
                .filter { it > at }.minOrNull() ?: dump.length
            val record = dump.substring(start, end)
            assertTrue("Android marks the posted reply as a bubble; dumpsys:\n$record", posted.flags and Notification.FLAG_BUBBLE != 0)
            val bubble = requireNotNull(posted.bubbleMetadata) { "the posted reply carries bubble metadata" }
            if (Build.VERSION.SDK_INT >= 31) assertFalse("the bubble PendingIntent is mutable", requireNotNull(bubble.intent).isImmutable())
            assertEquals(conversationShortcutId(session), posted.shortcutId)
            assertEquals(session, posted.locusId?.id)
            assertEquals(Notification.CATEGORY_MESSAGE, posted.category)
            assertTrue("dumpsys keeps the bubble metadata", record.contains("mAllowBubble=true"))
            assertTrue("dumpsys marks the posted reply as a bubble", record.contains("isBubble=true"))
            assertTrue("dumpsys resolves the conversation shortcut",
                record.contains("shortcut=${conversationShortcutId(session)} found valid? true"))
            cancelReadReplies(context, chat)
            fun shown() = manager.activeNotifications.firstOrNull { it.tag == tag && it.id == 1 }?.notification
            val quiet = System.currentTimeMillis() + 5_000
            while (shown()?.bubbleMetadata?.isNotificationSuppressed != true && System.currentTimeMillis() < quiet) Thread.sleep(50)
            val read = requireNotNull(shown()) { "reading the chat in Beacon keeps its bubble" }
            assertTrue("the read notice leaves the shade", requireNotNull(read.bubbleMetadata).isNotificationSuppressed)
            assertEquals("the bubble stays the same chat's", conversationShortcutId(session), read.shortcutId)
        } finally {
            manager.cancel(tag, 1)
            if (Build.VERSION.SDK_INT >= 30 && previousBubble != NotificationManager.BUBBLE_PREFERENCE_ALL)
                shell("cmd notification set_bubbles ${context.packageName} $previousBubble")
        }
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
        }
}
