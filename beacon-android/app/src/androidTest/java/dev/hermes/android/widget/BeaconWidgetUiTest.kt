package dev.hermes.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.R
import dev.hermes.android.assist.AssistPurpose
import dev.hermes.android.assist.AssistTarget
import dev.hermes.android.assist.AssistUnlockActivity
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.preferences
import dev.hermes.android.push.keepConnectedTalkPending
import dev.hermes.android.push.serviceText
import dev.hermes.android.shortcuts.NEW_CHAT_ACTION
import dev.hermes.android.ui.ChatGlance
import dev.hermes.android.ui.ChatGlances
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.encodeFor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class BeaconWidgetUiTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun theDeclaredMinimumSizeKeepsPresenceAnswerAnd48dpButtonsVisible() {
        val widthDp = declaredDp("minWidth")
        val heightDp = declaredDp("minHeight")
        assertTrue("the declared height fits a two-line answer and 48dp buttons: $heightDp", heightDp >= 120f)
        val density = context.resources.displayMetrics.density
        val width = (widthDp * density).roundToInt()
        val height = (heightDp * density).roundToInt()
        val root = LayoutInflater.from(context).inflate(R.layout.beacon_widget, null) as LinearLayout
        root.findViewById<TextView>(R.id.beacon_widget_answer).text = "First synthetic line\nSecond synthetic line"
        root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, width, height)
        val presence = root.findViewById<View>(R.id.beacon_widget_presence)
        val answer = root.findViewById<TextView>(R.id.beacon_widget_answer)
        val talk = root.findViewById<TextView>(R.id.beacon_widget_talk)
        val type = root.findViewById<TextView>(R.id.beacon_widget_type)
        assertTrue("presence is not collapsed", presence.width > 0 && presence.height > 0)
        assertTrue("answer is not collapsed", answer.width > 0 && answer.height > 0)
        assertTrue("Talk is a 48dp target", talk.height >= (48f * density).roundToInt())
        assertTrue("Type is a 48dp target", type.height >= (48f * density).roundToInt())
        val talkTop = topInRoot(root, talk)
        assertTrue("answer stays above the button row", topInRoot(root, answer) + answer.height <= talkTop)
        assertTrue("presence stays above the button row", topInRoot(root, presence) + presence.height <= talkTop)
        assertTrue("the button row stays inside the widget", talkTop + talk.height <= height)
    }

    @Test fun theWidgetTalkAndTypeActionsHaveRealTargetsAndPurposes() {
        val (talk, type) = widgetPendingIntents(context)
        assertEquals("Talk uses the shared direct call pending intent", keepConnectedTalkPending(context), talk)
        val talkLaunch = AssistUnlockActivity.intent(context, AssistTarget(AssistPurpose.Call))
        assertEquals(AssistUnlockActivity::class.java.name, talkLaunch.component?.className)
        assertEquals(AssistPurpose.Call.name, talkLaunch.getStringExtra("dev.hermes.android.extra.ASSIST_THEN"))
        val typeLaunch = widgetTypeLaunchIntent(context)
        assertEquals(BeaconActivity::class.java.name, typeLaunch.component?.className)
        assertEquals(NEW_CHAT_ACTION, typeLaunch.action)
        val expectedType = PendingIntent.getActivity(context, 0x4255, typeLaunch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        assertEquals("Type keeps its new-chat pending intent", expectedType, type)
    }

    @Test fun theProviderReplacesAnOldAnswerWithTheEmptyStateWhenTheAccountIsGone() {
        val oldRow = widgetViews(context, "Private synthetic answer", locked = false)
            .apply(context, FrameLayout(context)).findViewById<TextView>(R.id.beacon_widget_answer)
        assertEquals("Private synthetic answer", oldRow.text.toString())
        val emptyRow = widgetViews(context, "", locked = false)
            .apply(context, FrameLayout(context)).findViewById<TextView>(R.id.beacon_widget_answer)
        val shown = emptyRow.text.toString()
        assertEquals(serviceText(context, "Ask Beacon"), shown)
        assertFalse("the signed-out widget keeps no old answer", shown.contains("Private synthetic answer"))
        val custom = widgetViews(context, "", locked = false, assistant = "Cypher")
            .apply(context, FrameLayout(context)).findViewById<TextView>(R.id.beacon_widget_answer).text.toString()
        assertEquals("Ask Cypher", custom)
    }

    /** Lock Beacon hides the chats: the last answer on the home screen goes the moment he turns it on, and is back when he turns it off. */
    @Test(timeout = 90_000) fun turningLockBeaconOnHidesTheLastAnswerOfAPlacedWidget() {
        val app = context as BeaconApplication
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val manager = AppWidgetManager.getInstance(app)
        val origin = "https://placed-widget.invalid"
        val auth = AuthContext(origin, emptyList(), "synthetic-owner", "default", backend = "hermes-dashboard", nativeProvider = "fixture",
            bearer = NativeBearerRecord("synthetic-access", "synthetic-refresh", 4_000_000_000L, origin, "synthetic-owner", "default", "fixture"))
        val preferences = runBlocking { app.preferences.data.first() }
        val choice = LockLeaveStore.choice(app)
        val store = ViewModelStore()
        val host = AppWidgetHost(app, 1211)
        val id = host.allocateAppWidgetId()
        fun <T> main(block: () -> T): T { var result: Result<T>? = null; instrumentation.runOnMainSync { result = runCatching(block) }; return result!!.getOrThrow() }
        try {
            instrumentation.uiAutomation.executeShellCommand("appwidget grantbind --package ${app.packageName} --user 0").use { ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }
            assertTrue("Android places the widget", manager.bindAppWidgetIdIfAllowed(id, ComponentName(app, BeaconWidgetProvider::class.java)))
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            val vm = main { ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            main { vm.setLockAfter("off") }
            runBlocking {
                app.auth.persist(auth)
                app.cache.write(auth.scope(), "chat-glances", ChatGlances(rows = mapOf("default:synthetic" to ChatGlance(1, "Private synthetic answer", "assistant", 1))).encodeFor("default"), protected = true)
                app.preferences.edit { it[stringPreferencesKey("origin")] = origin; it[booleanPreferencesKey("setup_complete")] = true }
            }
            val placed: AppWidgetHostView = main { host.startListening(); host.createView(app, id, manager.getAppWidgetInfo(id)) }
            fun waitForAnswer(words: String) {
                var shown = ""
                val end = SystemClock.uptimeMillis() + 15_000
                while (shown != words && SystemClock.uptimeMillis() < end) { Thread.sleep(100); shown = main { placed.findViewById<TextView>(R.id.beacon_widget_answer)?.text?.toString().orEmpty() } }
                assertEquals(words, shown)
            }
            BeaconWidgetProvider.refresh(app)
            waitForAnswer("Private synthetic answer")
            main { vm.setLockAfter("1h") }
            waitForAnswer(serviceText(app, "Unlock to see the last answer"))
            main { vm.setLockAfter("off") }
            waitForAnswer("Private synthetic answer")
        } finally {
            main { host.stopListening(); host.deleteAppWidgetId(id); store.clear() }
            LockLeaveStore.writeChoice(app, choice)
            runBlocking { app.preferences.updateData { preferences }; app.cache.delete(auth.scope(), "chat-glances"); app.auth.remove(origin) }
        }
    }

    private fun declaredDp(attr: String): Float {
        val parser = context.resources.getXml(R.xml.beacon_widget_info)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "appwidget-provider") {
                val value = parser.getAttributeValue("http://schemas.android.com/apk/res/android", attr)
                return value!!.removeSuffix("dp").removeSuffix("dip").toFloat()
            }
            event = parser.next()
        }
        error("beacon_widget_info.xml has no appwidget-provider")
    }

    private fun topInRoot(root: View, view: View): Int {
        var top = 0
        var current: View? = view
        while (current != null && current !== root) {
            top += current.top
            current = current.parent as? View
        }
        return top
    }
}
