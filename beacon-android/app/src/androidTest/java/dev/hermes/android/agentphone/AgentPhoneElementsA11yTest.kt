package dev.hermes.android.agentphone

import android.graphics.Bitmap
import android.graphics.Color
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.IntSize
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.hermes.android.BeaconTheme
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.NativeLocalization
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * R2 #298 on a device: the live view's picture is one image no longer. With the plugin's elements in hand, an accessibility service —
 * UiAutomation here, which is the same thing TalkBack is — reads a node per labelled element, named by its label and its role, and its
 * click action sends the tap a control-mode tap sends. The view is the real screen over synthetic state, as the lane's shots tests do.
 *
 * A screen with no elements still reads as the one picture it was: the nodes come from the plugin, never from the app's guesses.
 */
@RunWith(AndroidJUnit4::class)
class AgentPhoneElementsA11yTest {
    companion object {
        // The first UiAutomation call in the process, with services left running: TalkBack stays usable beside the harness
        // (review, the TalkBack try). Anything that connects before this cannot be given the flag.
        init { DeviceAccessibility.automation() }
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val picture: ShownFrame by lazy {
        val bitmap = Bitmap.createBitmap(720, 1600, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.DKGRAY)
        ShownFrame(bitmap.asImageBitmap(), 720, 1600, 0, 1L)
    }

    private val elements = listOf(
        PhoneElement("Place order", "button", listOf(100, 1000, 500, 1100)),
        PhoneElement("Remember me", "checkbox", listOf(100, 1200, 300, 1280)),
    )
    @Test fun accessibleTapFlushesTheHeldLetterBeforeMovingFocus() {
        val events = mutableListOf<String>()
        val row = TextRowState().apply { value = androidx.compose.ui.text.input.TextFieldValue("\u00e9") }
        compose.setContent {
            BeaconTheme {
                AgentPhoneViewScreen(ViewUi(phase = ViewPhase.Live, hasFrame = true, elements = elements,
                    elementSize = IntSize(1080, 2400), helper = "ready"), picture, "Maya",
                    ViewActions(text = { events.add(it) }, touch = { events.add("tap") }), row = row)
            }
        }
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeByFrame()
        assertTrue(node("Place order")!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        compose.runOnIdle {
            assertEquals(listOf("\u00e9", "tap"), events)
            assertEquals("", row.value.text)
        }
        compose.mainClock.autoAdvance = true
    }

    private val taps = ArrayList<List<TouchPoint>>()

    private fun show(elements: List<PhoneElement>) {
        compose.setContent {
            CompositionLocalProvider(LocalAssistantName provides "Maya") {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        AgentPhoneViewScreen(
                            ui = ViewUi(phase = ViewPhase.Live, hasFrame = true, elements = elements, elementSize = IntSize(1080, 2400)),
                            frame = picture,
                            name = "Maya",
                            actions = ViewActions(touch = { taps.add(it) }),
                            modifier = Modifier.fillMaxSize(),
                            rowKeyboard = false,
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    /** Every node the device's accessibility services can see, from the windows that answer (a fresh window can take a moment). */
    private fun everyNode(): List<AccessibilityNodeInfo> {
        val automation = DeviceAccessibility.automation()
        val until = System.currentTimeMillis() + 5_000
        while (true) {
            val roots = ArrayList<AccessibilityNodeInfo>()
            automation.windows.forEach { window -> window.root?.let { roots.add(it) } }
            automation.rootInActiveWindow?.let { if (roots.none { r -> r == it }) roots.add(it) }
            val seen = ArrayList<AccessibilityNodeInfo>()
            for (root in roots) {
                val queue = ArrayDeque<AccessibilityNodeInfo>()
                queue.add(root)
                while (queue.isNotEmpty()) {
                    val current = queue.removeFirst()
                    seen.add(current)
                    for (i in 0 until current.childCount) current.getChild(i)?.let { queue.add(it) }
                }
            }
            if (seen.isNotEmpty() || System.currentTimeMillis() > until) return seen
            compose.waitForIdle()
            Thread.sleep(150)
        }
    }

    /** The one node whose content description is [description], as an accessibility service reads it. */
    private fun node(description: String): AccessibilityNodeInfo? =
        everyNode().firstOrNull { it.contentDescription?.toString() == description }

    /** How many nodes' descriptions hold [part]. */
    private fun described(part: String): Int =
        everyNode().count { it.contentDescription?.toString()?.contains(part) == true }

    @Test
    fun thePicturesElementsAreNodesAnAccessibilityServiceReadsAndTaps() {
        show(elements)
        val button = node("Place order")
        assertNotNull("the service sees a node for the element", button)
        // Compose names the platform class from the role, which is the "button" TalkBack reads out.
        assertEquals("Place order", button!!.contentDescription?.toString())
        assertEquals("android.widget.Button", button.className?.toString())
        val box = node("Remember me")
        assertNotNull(box)
        assertEquals("android.widget.CheckBox", box!!.className?.toString())

        taps.clear()
        assertTrue("an accessibility service can click it", button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        compose.waitForIdle()
        assertEquals(1, taps.size)
        val tap = taps.single()
        assertEquals("a control-mode tap: down and up", listOf("down", "up"), tap.map { it.phase })
        assertEquals("on the element's centre of the phone", .2778, tap[0].x, .0001)
        assertEquals(.4375, tap[0].y, .0001)
        assertEquals(tap[0].x, tap[1].x, 0.0)
    }

    @Test
    fun aScreenWithNoElementsStillReadsAsItsOnePicture() {
        show(emptyList())
        assertNull(node("Place order"))
        // The picture's own description is what an accessibility service is left with, as before this item.
        assertEquals("one description for the whole picture", 1, described("phone screen"))
    }
}
