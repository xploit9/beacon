package dev.hermes.android.ui

import android.Manifest
import android.content.pm.ActivityInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.view.KeyEvent
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import java.io.FileOutputStream
import org.junit.Assert.*
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import dev.hermes.android.CallToolApprovalDialog
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.CallTranscript
import dev.hermes.android.BeaconApplication
import dev.hermes.android.preferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.rules.ExternalResource

@RunWith(AndroidJUnit4::class)
class LiveCallInterfaceTest {
    /** The call screen names whoever the saved profile and name say; here nobody chose any, whatever ran before. */
    @get:Rule(order = 0) val names = object : ExternalResource() {
        private val saved get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<BeaconApplication>().preferences
        private lateinit var before: Preferences
        override fun before() = runBlocking<Unit> {
            before = saved.data.first()
            saved.edit { it.remove(stringPreferencesKey("assistant_profile")); it.remove(stringPreferencesKey("assistant_name")) }
        }
        override fun after() { runBlocking { saved.updateData { before } } }
    }
    @get:Rule(order = 1) val rule=createAndroidComposeRule<LiveCallShowcaseActivity>()
    private val device=object {
        private val instrumentation get()=InstrumentationRegistry.getInstrumentation()
        fun executeShellCommand(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use{it.readText()}
        fun takeScreenshot(file: File): Boolean { val bitmap=instrumentation.uiAutomation.takeScreenshot()?:return false;return FileOutputStream(file).use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}.also{bitmap.recycle()} }
        fun waitForIdle() { Thread.sleep(300) }
        fun pressBack() { instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) }
        fun sleep() { executeShellCommand("input keyevent 223") }
        fun wakeUp() { executeShellCommand("input keyevent 224") }
    }
    private fun shell(command: String) { device.executeShellCommand(command) }
    @After fun restoreDeviceDisplay() {
        rule.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        shell("wm size reset")
        shell("wm density reset")
        shell("settings put system font_scale 1.0")
        // The privacy journey puts the screen to sleep and wakes it again; under load that wake did not take effect (fl6-t6-load-1: asleep after it, and every later class failed with "No compose hierarchies found").
        // However a test ends, the next one needs the display on, as KeepConnectedUiTest.leaveTheDisplayOn guarantees after its idle checks.
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val power = context.getSystemService(android.os.PowerManager::class.java)
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
        val deadline = System.currentTimeMillis() + 15_000
        while ((!power.isInteractive || keyguard.isKeyguardLocked) && System.currentTimeMillis() < deadline) { shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard"); Thread.sleep(500) }
    }
    private fun capture(name: String) {
        val dir=File(rule.activity.getExternalFilesDir(null),"ui-evidence").apply{mkdirs()}
        assertTrue(device.takeScreenshot(File(dir,"$name.png")))
    }
    @Test fun scopedMockCallSurvivesFoldMotionCameraBubbleAndPrivacyJourneys() {
        shell("appops set ${rule.activity.packageName} SYSTEM_ALERT_WINDOW allow")
        rule.waitForIdle()
        rule.onNodeWithTag("beacon-live-call-surface").assertExists()
        capture("initial")
        rule.activityRule.scenario.onActivity {
            val call=LiveCallShowcaseActivity.source.value
            LiveCallShowcaseActivity.source.value=call.copy(transcripts=call.transcripts.dropLast(1)+call.transcripts.last().copy(text="A fresh partial reply",final=false))
        }
        rule.onNodeWithTag("beacon-assistant-caption").assertTextEquals("A fresh partial reply")
        rule.activityRule.scenario.onActivity {
            val call=LiveCallShowcaseActivity.source.value
            LiveCallShowcaseActivity.source.value=call.copy(transcripts=call.transcripts.dropLast(1)+call.transcripts.last().copy(text="A fresh partial reply completes in the same chat.",final=true))
        }
        rule.onNodeWithTag("beacon-assistant-caption").assertTextEquals("A fresh partial reply completes in the same chat.")
        capture("streaming-caption")
        val scope=LiveCallShowcaseActivity.source.value.conversationScope
        val id=LiveCallShowcaseActivity.source.value.callId
        shell("wm size 1080x2200");shell("wm density 440")
        device.waitForIdle();Thread.sleep(800);capture("compact")
        rule.onNodeWithTag("mock-open-menu").performClick();rule.waitForIdle();capture("compact-menu")
        device.pressBack();rule.waitForIdle()
        shell("wm size 1920x1600");shell("wm density 320")
        device.waitForIdle();Thread.sleep(800)
        rule.onNodeWithTag("beacon-persistent-navigation").assertExists();capture("expanded")
        assertEquals(id,LiveCallShowcaseActivity.source.value.callId);assertEquals(scope,LiveCallShowcaseActivity.source.value.conversationScope)
        assertEquals(1,LiveCallShowcaseActivity.mediaStarts)
        rule.onNodeWithTag("beacon-camera").performClick();rule.waitForIdle();capture("camera-front")
        rule.onNodeWithTag("beacon-camera-sharing-status").assertIsDisplayed()
        rule.onNodeWithText("Front camera shared with Beacon").assertIsDisplayed()
        rule.onNodeWithTag("beacon-camera-flip").performClick();rule.waitForIdle()
        assertTrue(LiveCallShowcaseActivity.source.value.cameraRear);capture("camera-back")
        rule.onNodeWithTag("beacon-camera-sharing-status").assertIsDisplayed()
        rule.onNodeWithText("Back camera shared with Beacon").assertIsDisplayed()
        rule.onNodeWithTag("beacon-camera").performClick();rule.waitForIdle()
        shell("settings put system font_scale 1.5");device.waitForIdle();Thread.sleep(800);capture("large-text")
        rule.activityRule.scenario.onActivity{it.motion(true)};rule.waitForIdle();capture("reduced-motion")
        rule.activityRule.scenario.onActivity{it.motion(false)}
        shell("settings put system font_scale 1.0");shell("wm size 1080x2200");shell("wm density 440")
        device.waitForIdle();Thread.sleep(800)
        rule.onNodeWithTag("beacon-minimize-call").assertDoesNotExist();device.executeShellCommand("input keyevent 3");Thread.sleep(900)
        // Home hands the call to its bubble once Android has stopped the activity; on a loaded emulator that took 7 s (fl6-base-1: paused 16:42:47.6, stopped 16:42:54.7),
        // and the fixed 900 ms above then found no compose hierarchy at all. Wait for the bubble itself; the check below is the same one.
        val bubbleBy = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < bubbleBy && !runCatching { rule.onAllNodesWithTag("beacon-call-bubble").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)) Thread.sleep(100)
        rule.onNodeWithTag("beacon-call-bubble").assertExists();capture("bubble-right")
        rule.runOnUiThread {
            val overlay=checkNotNull(LiveCallShowcaseActivity::class.java.getDeclaredField("overlay").apply{isAccessible=true}.get(null))
            (overlay.javaClass.getDeclaredField("view").apply{isAccessible=true}.get(overlay) as android.view.View).layoutDirection=android.view.View.LAYOUT_DIRECTION_RTL
        }
        rule.waitForIdle()
        assertFalse(LiveCallShowcaseActivity.source.value.cameraSharing)
        fun overlayBounds(tag:String="beacon-call-bubble",field:String="view"): android.graphics.Rect {
            rule.waitUntil(5000) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            val node=rule.onNodeWithTag(tag).fetchSemanticsNode()
            val position=node.positionInRoot
            val location=IntArray(2)
            rule.runOnUiThread {
                val overlay=checkNotNull(LiveCallShowcaseActivity::class.java.getDeclaredField("overlay").apply{isAccessible=true}.get(null))
                val view=overlay.javaClass.getDeclaredField(field).apply{isAccessible=true}.get(overlay) as android.view.View
                if(field=="view") {
                    val params=overlay.javaClass.getDeclaredField("params").apply{isAccessible=true}.get(overlay) as android.view.WindowManager.LayoutParams
                    location[0]=params.x;location[1]=params.y
                } else view.getLocationOnScreen(location)
            }
            // Compose/ViewRoot cache moved-window origins; use the actual WindowManager layout request.
            val x=location[0]+position.x.toInt();val y=location[1]+position.y.toInt()
            return android.graphics.Rect(x,y,x+node.size.width,y+node.size.height)
        }
        val density=rule.activity.resources.displayMetrics.density
        fun assertCompactOverlay(menu:Boolean=false) {
            val bubbleBounds=overlayBounds()
            assertEquals("Bubble keeps a 48dp touch target",48f,bubbleBounds.width()/density,1f)
            assertEquals(48f,bubbleBounds.height()/density,1f)
            val captions=overlayBounds("beacon-live-captions")
            assertTrue("Caption card stays compact: $captions",captions.width()/density<=233f)
            rule.onNodeWithTag("beacon-assistant-caption").assertTextEquals("A fresh partial reply completes in the same chat.")
            rule.onNodeWithTag("beacon-user-caption").assertTextEquals("Could you explain that while I keep working?")
            for(tag in listOf("beacon-user-caption","beacon-assistant-caption")) {
                val layouts=mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                rule.onNodeWithTag(tag).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
                assertTrue("$tag is bounded to two lines",layouts.single().lineCount<=2)
            }
            if(menu) {
                val bounds=overlayBounds("beacon-bubble-menu")
                assertTrue("Menu is one compact control row: $bounds",bounds.width()/density<=233f&&bounds.height()/density<=49f)
                for(tag in listOf("mute","return","hide","end")) {
                    val control=overlayBounds("beacon-bubble-$tag")
                    assertTrue("$tag retains its touch target",control.width()/density>=47f&&control.height()/density>=47f)
                    assertTrue("$tag fits the menu",bounds.contains(control))
                }
            }
        }
        assertCompactOverlay()
        val before=overlayBounds()
        shell("input swipe ${before.centerX()} ${before.centerY()} 40 ${before.centerY()} 700")
        Thread.sleep(500);rule.waitForIdle()
        capture("bubble-post-drag")
        assertTrue("Bubble must dock at the left edge: before=$before after=${overlayBounds()}",overlayBounds().left<100)
        capture("bubble-left")
        rule.onNodeWithTag("beacon-call-bubble").performClick();rule.waitForIdle();capture("bubble-expanded")
        assertCompactOverlay(menu=true)
        shell("settings put system font_scale 1.5");device.waitForIdle();Thread.sleep(800)
        assertCompactOverlay(menu=true);capture("bubble-large-text-rtl")
        shell("settings put system font_scale 1.0");device.waitForIdle();Thread.sleep(800)
        rule.onNodeWithTag("beacon-bubble-mute").performClick();assertTrue(LiveCallShowcaseActivity.source.value.muted)
        rule.onNodeWithTag("beacon-bubble-return").performClick();Thread.sleep(600)
        rule.onNodeWithTag("beacon-live-call-surface").assertExists();capture("returned")
        assertEquals(id,LiveCallShowcaseActivity.source.value.callId);assertEquals(scope,LiveCallShowcaseActivity.source.value.conversationScope)
        rule.onNodeWithTag("beacon-minimize-call").assertDoesNotExist();device.executeShellCommand("input keyevent 3");Thread.sleep(500)
        val start=overlayBounds()
        fun gestureState(label:String) {
            rule.runOnUiThread {
                val overlay=LiveCallShowcaseActivity::class.java.getDeclaredField("overlay").apply{isAccessible=true}.get(null) ?: return@runOnUiThread
                val json=org.json.JSONObject().put("start",start.toString())
                for(name in listOf("attached","dragging","dismissAttached","dragRawX","dragRawY","bubbleX","bubbleY","dismissed")) json.put(name,overlay.javaClass.getDeclaredField(name).apply{isAccessible=true}.get(overlay))
                val view=overlay.javaClass.getDeclaredField("view").apply{isAccessible=true}.get(overlay) as android.view.View
                val location=IntArray(2);view.getLocationOnScreen(location)
                json.put("window_x",location[0]).put("window_y",location[1]).put("window_width",view.width).put("window_height",view.height)
                File(rule.activity.getExternalFilesDir(null),"ui-evidence/gesture-$label.json").writeText(json.toString())
            }
        }
        gestureState("before");capture("bubble-before-dismiss-drag")
        val downAt=android.os.SystemClock.uptimeMillis()
        fun pointer(action:Int,x:Int,y:Int) {
            val event=android.view.MotionEvent.obtain(downAt,android.os.SystemClock.uptimeMillis(),action,x.toFloat(),y.toFloat(),0)
            event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event,true));event.recycle()
        }
        pointer(android.view.MotionEvent.ACTION_DOWN,start.centerX(),start.centerY())
        Thread.sleep(80);gestureState("down")
        for(step in 1..5) { pointer(android.view.MotionEvent.ACTION_MOVE,start.centerX()-step*16,start.centerY()+step*16);Thread.sleep(30) }
        Thread.sleep(300)
        gestureState("move");capture("bubble-dismiss-drag-state")
        rule.waitUntil(3000) { rule.onAllNodesWithTag("beacon-bubble-dismiss-target").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("beacon-bubble-dismiss-target").assertExists();capture("bubble-drag-trash")
        val trash=overlayBounds("beacon-bubble-dismiss-target","dismissView")
        val trashX=trash.centerX();val trashY=trash.centerY()
        pointer(android.view.MotionEvent.ACTION_MOVE,trashX,trashY);Thread.sleep(150)
        rule.onNodeWithText("Release to hide · call stays on").assertExists()
        pointer(android.view.MotionEvent.ACTION_UP,trashX,trashY);Thread.sleep(400)
        rule.onNodeWithTag("beacon-call-bubble").assertDoesNotExist()
        rule.onNodeWithTag("beacon-bubble-dismiss-target").assertDoesNotExist()
        assertTrue("Trash only hides the bubble",LiveCallShowcaseActivity.source.value.active)
        assertEquals(id,LiveCallShowcaseActivity.source.value.callId)
        Thread.sleep(600);rule.onNodeWithTag("beacon-call-bubble").assertDoesNotExist()
        rule.activityRule.scenario.onActivity{it.startActivity(android.content.Intent(it,LiveCallShowcaseActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))}
        Thread.sleep(400);device.executeShellCommand("input keyevent 3");Thread.sleep(500)
        rule.activityRule.scenario.onActivity{it.changeOwner(false)};Thread.sleep(200)
        rule.onNodeWithTag("beacon-call-bubble").assertDoesNotExist();capture("owner-hidden")
        rule.activityRule.scenario.onActivity{it.changeOwner(true)};Thread.sleep(200)
        rule.onNodeWithTag("beacon-call-bubble").assertExists()
        // Hiding is a separate presentation action; the mock call/media identity stays alive.
        rule.onNodeWithTag("beacon-call-bubble").performClick();rule.waitForIdle()
        rule.onNodeWithTag("beacon-bubble-hide").performClick();Thread.sleep(400)
        rule.onNodeWithTag("beacon-call-bubble").assertDoesNotExist()
        assertTrue(LiveCallShowcaseActivity.source.value.active)
        assertEquals(id,LiveCallShowcaseActivity.source.value.callId)
        rule.activityRule.scenario.onActivity{it.changeOwner(false);it.changeOwner(true)}
        Thread.sleep(400);rule.onNodeWithTag("beacon-call-bubble").assertDoesNotExist()
        rule.activityRule.scenario.onActivity{it.startActivity(android.content.Intent(it,LiveCallShowcaseActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))}
        Thread.sleep(400);device.executeShellCommand("input keyevent 3");Thread.sleep(500)
        rule.onNodeWithTag("beacon-call-bubble").assertExists()
        // The bubble hides once Android reports the device non-interactive; a busy emulator can take longer than a fixed 300 ms.
        device.sleep();rule.waitUntil(3000) { rule.onAllNodesWithTag("beacon-call-bubble").fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }
        assertTrue("Lock only hides presentation",LiveCallShowcaseActivity.source.value.active)
        device.wakeUp();device.executeShellCommand("wm dismiss-keyguard");Thread.sleep(500)
        rule.onNodeWithTag("beacon-call-bubble").performClick();rule.waitForIdle()
        rule.onNodeWithTag("beacon-bubble-end").performClick();Thread.sleep(200)
        rule.onNodeWithTag("beacon-call-bubble").assertDoesNotExist()
        assertFalse(LiveCallShowcaseActivity.source.value.active)
        capture("ended")
    }

    @Test fun approvalDialogShowsReadableFileDetailsAndSendsAllThreeChoices() {
        val decisions = mutableListOf<String>()
        val args = org.json.JSONObject().put("path", "C:\\Users\\Owner\\Documents\\Notes\\plan.md")
            .put("content", "Use the current branch and keep the rollback note.").put("encoding", "utf-8")
        val approval = CallToolApproval("request-1", "p".repeat(32), "write_file", args.toString(2))
        rule.runOnUiThread { rule.activity.setContent { MaterialTheme { CallToolApprovalDialog(approval) { decisions += it } } } }

        rule.onNodeWithText("Write a file").assertIsDisplayed()
        // The whole path is the file line, isolated so a right-to-left phone cannot reorder it.
        rule.onNodeWithText("\u2068C:\\Users\\Owner\\Documents\\Notes\\plan.md\u2069").assertIsDisplayed()
        rule.onNodeWithText("\u2068Use the current branch and keep the rollback note.\u2069").assertIsDisplayed()
        rule.onNodeWithText(args.toString(2)).assertIsDisplayed()
        awaitCallCardStill()
        rule.onNodeWithTag("beacon-tool-deny").performClick()
        rule.onNodeWithTag("beacon-tool-allow").performClick()
        rule.onNodeWithTag("beacon-tool-allow-call").performClick()

        assertEquals(listOf("deny", "approve", "approve_call"), decisions)
    }

    @Test fun approvalDialogHidesTheCallLongChoiceWhenTheProposalForbidsIt() {
        val decisions = mutableListOf<String>()
        val approval = CallToolApproval("request-1", "p".repeat(32), "terminal", org.json.JSONObject().put("command", "git status").toString(2), allowCall = false)
        rule.runOnUiThread { rule.activity.setContent { MaterialTheme { CallToolApprovalDialog(approval) { decisions += it } } } }

        rule.onNodeWithTag("beacon-tool-allow-call").assertDoesNotExist()
        awaitCallCardStill()
        rule.onNodeWithTag("beacon-tool-deny").performClick()
        rule.onNodeWithTag("beacon-tool-allow").performClick()
        assertEquals(listOf("deny", "approve"), decisions)
    }

    @Test fun automaticToolReceiptShowsOnlyTheToolNameWithoutACaptionOrAnApprovalDialog() {
        val receipt = requireNotNull(CallToolReceipt.from(org.json.JSONObject()
            .put("request_id", "request-1").put("tool_name", "mcp__gmail__search_messages")
            .put("status", "running").put("approved_by", "chat_yolo")))
        rule.runOnUiThread { rule.activity.setContent { MaterialTheme { CallToolChip(receipt) } } }

        rule.onNodeWithText("Search messages · Gmail").assertIsDisplayed()
        rule.onNodeWithText("Approvals skipped in this chat").assertDoesNotExist()
        rule.onNodeWithTag("beacon-tool-approval-caption").assertDoesNotExist()
        rule.onNodeWithText("Allow this action?").assertDoesNotExist()
    }

    @Test fun callSurfaceFitsUnfoldedAndLandscapeAt130PercentText() {
        shell("wm size 2172x2352")
        shell("wm density 440")
        shell("settings put system font_scale 1.3")
        rule.waitForIdle()
        for (label in listOf("Camera", "Mute", "Speaker", "Share screen", "End call")) rule.onNodeWithContentDescription(label).assertExists()
        rule.onNodeWithTag("beacon-call-status").assertExists()
        capture("call-unfolded-large-text")

        shell("wm size 2352x1080")
        rule.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        rule.waitForIdle()
        for (label in listOf("Camera", "Mute", "Speaker", "Share screen", "End call")) rule.onNodeWithContentDescription(label).assertExists()
        rule.onNodeWithTag("beacon-call-status").assertExists()
        capture("call-landscape-large-text")
    }
}
