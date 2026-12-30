package dev.hermes.android.agentphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentInputViewTest {
    @Test fun agentPointsAndTypingAreParsedWithoutAnyContent() {
        val tap = parseServerText("""{"t":"agent_input","kind":"tap","x":0.25,"y":0.75,"text":"PRIVATE"}""")
        assertEquals(ServerText.AgentInput("tap", 0.25, 0.75), tap)
        assertEquals(ServerText.AgentInput("long_press", 0.25, 0.75), parseServerText("""{"t":"agent_input","kind":"long_press","x":0.25,"y":0.75}"""))
        val typing = parseServerText("""{"t":"agent_input","kind":"typing","text":"PRIVATE","key":"x"}""")
        assertEquals(ServerText.AgentInput("typing", 0.0, 0.0), typing)
        assertFalse(typing.toString().contains("PRIVATE"))
    }

    @Test fun aSwipeShowsWhereItWentAndABadOneIsIgnored() {
        val swipe = parseServerText("""{"t":"agent_input","kind":"swipe","x":0.5,"y":0.8,"x2":0.5,"y2":0.2}""")
        assertEquals(ServerText.AgentInput("swipe", 0.5, 0.8, 0.5, 0.2), swipe)
        val shown = agentInputAfter(AgentInputVisual(), swipe as ServerText.AgentInput).touch!!
        assertEquals(0.5 to 0.2, shown.end)
        assertFalse(shown.waiting)
        assertEquals(ServerText.Other, parseServerText("""{"t":"agent_input","kind":"swipe","x":0.5,"y":0.8,"x2":0.5}"""))
        assertEquals(ServerText.Other, parseServerText("""{"t":"agent_input","kind":"swipe","x":0.5,"y":0.8,"x2":0.5,"y2":-0.1}"""))
    }

    @Test fun aTapHeldForTheOwnerStaysUntilItIsAnsweredOrTapped() {
        fun after(before: AgentInputVisual, raw: String) = agentInputAfter(before, parseServerText(raw) as ServerText.AgentInput)
        val held = after(AgentInputVisual(), """{"t":"agent_input","kind":"waiting","x":0.4,"y":0.6}""")
        assertTrue(held.touch!!.waiting)
        assertTrue("typing elsewhere doesn't answer it", after(held, """{"t":"agent_input","kind":"typing"}""").touch!!.waiting)
        assertEquals("Skip: nothing is tapped", null, after(held, """{"t":"agent_input","kind":"answered"}""").touch)
        val tapped = after(held, """{"t":"agent_input","kind":"tap","x":0.4,"y":0.6}""")
        assertFalse("Allow: the tap itself", tapped.touch!!.waiting)
        assertEquals("an answer that comes after the tap leaves the tap", tapped, after(tapped, """{"t":"agent_input","kind":"answered"}"""))
    }

    @Test fun badPointsAreIgnoredAndUpdatesCarryTransientIds() {
        assertEquals(ServerText.Other, parseServerText("""{"t":"agent_input","kind":"tap","x":1.2,"y":0.5}"""))
        assertEquals(ServerText.Other, parseServerText("""{"t":"agent_input","kind":"tap"}"""))
        assertEquals(ServerText.Other, parseServerText("""{"t":"agent_input","kind":"other","x":0.1,"y":0.2}"""))
        val first = agentInputAfter(AgentInputVisual(), ServerText.AgentInput("tap", 0.2, 0.3))
        val second = agentInputAfter(first, ServerText.AgentInput("typing", 0.0, 0.0))
        val third = agentInputAfter(second, ServerText.AgentInput("long_press", 0.8, 0.9))
        assertTrue(first.touch!!.id > 0 && third.touch!!.id > first.touch!!.id)
        assertTrue(second.typingId > first.typingId)
        assertEquals(first.touch, second.touch)
        assertTrue(third.touch!!.longPress)
    }
}
