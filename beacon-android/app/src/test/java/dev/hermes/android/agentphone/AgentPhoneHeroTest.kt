package dev.hermes.android.agentphone

import dev.hermes.android.data.AgentPhonePower
import dev.hermes.android.data.parseAgentPhoneGlimpse
import dev.hermes.android.data.parseAgentPhoneStatus
import dev.hermes.android.ui.AgentPhoneHero
import dev.hermes.android.ui.AgentPhoneHeroAction
import dev.hermes.android.ui.AgentPhoneHeroVisual
import dev.hermes.android.ui.agentPhoneHero
import dev.hermes.android.ui.agentPhoneHeroActions
import dev.hermes.android.ui.agentPhoneHeroTitle
import dev.hermes.android.ui.agentPhoneHeroVisual
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AgentPhoneHeroTest {
    @Test fun pausedStatusIsSleepingAndStartingAndTaskStatesUseTheirOwnVisuals() {
        val paused = parseAgentPhoneStatus(JSONObject().put("installed", true).put("yours", true).put("phone", "paused"))
        assertEquals(AgentPhonePower.Paused, paused.power)
        assertEquals(AgentPhoneHero.Sleeping, agentPhoneHero(paused, 0))
        assertEquals("Sleeping", agentPhoneHeroTitle(AgentPhoneHero.Sleeping))
        assertEquals(AgentPhoneHeroVisual.SleepingMark, agentPhoneHeroVisual(AgentPhoneHero.Sleeping))
        assertEquals(AgentPhoneHeroVisual.Core, agentPhoneHeroVisual(AgentPhoneHero.Starting))
        assertEquals(AgentPhoneHeroVisual.Glimpse, agentPhoneHeroVisual(AgentPhoneHero.InUse))
        assertEquals(AgentPhoneHeroVisual.Static, agentPhoneHeroVisual(AgentPhoneHero.On))
        assertTrue(AgentPhoneHeroAction.Open in agentPhoneHeroActions(AgentPhoneHero.Sleeping, false, true))
        assertTrue(AgentPhoneHeroAction.TurnOff in agentPhoneHeroActions(AgentPhoneHero.Sleeping, false, true))
        val inUse = parseAgentPhoneStatus(JSONObject().put("installed", true).put("yours", true).put("phone", "on").put("in_use", true))
        assertEquals(AgentPhoneHero.InUse, agentPhoneHero(inUse, 0))
        assertEquals(AgentPhoneHero.NeedsYou, agentPhoneHero(inUse, 1))
    }

    @Test fun glimpseAcceptsOnlyASmallBase64Jpeg() {
        val bytes = byteArrayOf(-1, -40, -1, -32, 1, 2, 3)
        val body = JSONObject().put("glimpse", Base64.getEncoder().encodeToString(bytes))
        assertArrayEquals(bytes, parseAgentPhoneGlimpse(body))
        assertNull(parseAgentPhoneGlimpse(JSONObject()))
        assertNull(parseAgentPhoneGlimpse(JSONObject().put("glimpse", "not-base64")))
        assertNull(parseAgentPhoneGlimpse(JSONObject().put("glimpse", Base64.getEncoder().encodeToString(ByteArray(70_000)))))
    }
}
