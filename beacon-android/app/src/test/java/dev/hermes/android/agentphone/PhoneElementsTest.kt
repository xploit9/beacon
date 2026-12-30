package dev.hermes.android.agentphone

import androidx.compose.ui.unit.IntSize
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R2 #298: the screen's labelled elements become nodes an accessibility service can use, placed where the picture draws them, with
 * their tap going out as the same `touch` a control-mode tap sends.
 */
class PhoneElementsTest {
    private val screen = IntSize(1080, 2400)
    private val frame = IntSize(720, 1600)

    /** The letterbox of a 720x1600 frame in a 540x1080 area: the picture fills the height, centred. */
    private val fit = fitFrame(540, 1080, frame.width, frame.height)

    private fun element(label: String = "Place order", bounds: List<Int> = listOf(100, 1000, 500, 1100), role: String = "button") =
        PhoneElement(label, role, bounds)

    @Test
    fun anElementSitsWhereThePictureDrawsIt() {
        // 540x1080 area, 720x1600 frame: 486x1080 at (27, 0) — the height fills, so the sides carry the bars.
        assertEquals(Fit(27, 0, 486, 1080), fit)
        val node = placeElements(listOf(element()), screen, fit).single()
        assertEquals(72, node.left)    // 27 + 100 x 486/1080
        assertEquals(450, node.top)    // 1000 x 1080/2400
        assertEquals(180, node.width)  // 400 x 486/1080
        assertEquals(45, node.height)  // 100 x 1080/2400
        assertEquals("the centre as a fraction of the phone", .2778, node.x, .0001)  // 300 / 1080
        assertEquals("the centre as a fraction of the phone", .4375, node.y, .0001)  // 1050 / 2400
    }

    @Test
    fun aLetterboxedPicturePlacesItsNodesInsideThePicture() {
        val narrow = fitFrame(300, 1080, frame.width, frame.height)  // the width fills: the picture sits below the top bar
        assertEquals(Fit(0, 207, 300, 666), narrow)
        val node = placeElements(listOf(element()), screen, narrow).single()
        assertEquals("no side bar, so 100 of 1080 is its own place", 28, node.left)
        assertEquals("the bar, then 1000 of 2400 down the picture", 485, node.top)
    }

    @Test
    fun anElementNobodyCanFindIsNoNode() {
        assertTrue("no area", placeElements(listOf(element(bounds = listOf(10, 10, 10, 40))), screen, fit).isEmpty())
        assertTrue("a blank label", placeElements(listOf(element(label = "   ")), screen, fit).isEmpty())
        assertTrue("four bounds are required", placeElements(listOf(element(bounds = listOf(1, 2, 3))), screen, fit).isEmpty())
        assertTrue("no screen yet", placeElements(listOf(element()), IntSize.Zero, fit).isEmpty())
        assertTrue("no picture yet", placeElements(listOf(element()), screen, Fit(0, 0, 0, 0)).isEmpty())
    }

    @Test
    fun aMaskedValueStaysMasked() {
        val node = placeElements(listOf(element(label = "••••", role = "edit")), screen, fit).single()
        assertEquals("••••", node.label)
    }

    @Test
    fun eachRoleWordIsTheRoleAnAccessibilityServiceNames() {
        assertEquals(androidx.compose.ui.semantics.Role.Button, elementRole("button"))
        assertEquals(androidx.compose.ui.semantics.Role.Checkbox, elementRole("checkbox"))
        assertEquals(androidx.compose.ui.semantics.Role.Switch, elementRole("switch"))
        assertEquals(androidx.compose.ui.semantics.Role.RadioButton, elementRole("radio"))
        assertEquals(androidx.compose.ui.semantics.Role.DropdownList, elementRole("dropdown"))
        assertNull("a text field is read as itself", elementRole("edit"))
        assertNull("a plain tap target", elementRole(""))
        assertNull("a word from a newer plugin", elementRole("carousel"))
    }

    @Test
    fun aDoubleTapSendsTheTapAControlModeTapSends() {
        val node = placeElements(listOf(element()), screen, fit).single()
        assertEquals(listOf(TouchPoint(0, node.x, node.y, "down"), TouchPoint(0, node.x, node.y, "up")), tapOf(node))
        assertEquals("one pointer, down then up", 2, tapOf(node).size)
    }

    @Test
    fun thePluginMessageIsReadIntoElements() {
        val raw = JSONObject(
            """
            {"t":"elements","w":1080,"h":2400,"items":[
              {"label":"Place order","role":"button","bounds":[100,1000,500,1100]},
              {"label":"","role":"button","bounds":[0,0,10,10]},
              {"label":"Search","role":"edit","bounds":[10,10,10,10]},
              {"label":"Coupon","role":"button","bounds":[0,0,10]},
              {"label":"Accept","role":"button","bounds":[20,20,120,80]}
            ]}
            """.trimIndent(),
        )
        val parsed = parseServerText(raw.toString())
        assertTrue(parsed is ServerText.Elements)
        parsed as ServerText.Elements
        assertEquals(IntSize(1080, 2400), parsed.screen)
        assertEquals(listOf("Place order", "Accept"), parsed.elements.map { it.label })
        assertEquals(listOf("button", "button"), parsed.elements.map { it.role })
        assertEquals(listOf(100, 1000, 500, 1100), parsed.elements[0].bounds)
    }

    @Test
    fun aMessageWithNoItemsIsAnEmptyScreenAndNotAnError() {
        val parsed = parseServerText("""{"t":"elements","w":1080,"h":2400,"items":[]}""")
        assertTrue(parsed is ServerText.Elements)
        assertTrue((parsed as ServerText.Elements).elements.isEmpty())
    }

    @Test
    fun theClientAsksOnlyWhileItNeedsThem() {
        assertEquals("""{"t":"elements","on":true}""", ClientMessage.elements(true))
        assertEquals("""{"t":"elements","on":false}""", ClientMessage.elements(false))
    }
}
