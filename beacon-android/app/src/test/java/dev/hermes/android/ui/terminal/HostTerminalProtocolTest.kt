package dev.hermes.android.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostTerminalProtocolTest {
    private val id = "A".repeat(43)

    private fun meta(raw: String) = HERMES_TERMINAL_META_PREFIX + raw

    @Test fun metadataParsesHostTerminalStartAndRejectsInvalidShapes() {
        val raw = meta("""{"shell":"pwsh","terminalId":"$id","cwd":"C:\\work","reconnected":false,"retentionSeconds":900,"truncated":true}""")
        assertEquals(HostTerminalStart(id, reconnected = false, truncated = true, shell = "pwsh"), parseHostTerminalStart(raw))
        assertNull("no prefix", parseHostTerminalStart("""{"shell":"pwsh","terminalId":"$id"}"""))
        assertNull("broken JSON", parseHostTerminalStart(meta("{not json")))
        assertNull("empty shell", parseHostTerminalStart(meta("""{"shell":"  ","terminalId":"$id"}""")))
        assertNull("missing shell", parseHostTerminalStart(meta("""{"terminalId":"$id"}""")))
        assertNull("bad token", parseHostTerminalStart(meta("""{"shell":"pwsh","terminalId":"short"}""")))
        assertNull("closed frame is not a start", parseHostTerminalStart(meta("""{"terminalId":"$id","closed":true}""")))
    }

    @Test fun closeMetadataIsAcceptedOnlyForClosedFrames() {
        assertEquals(HostTerminalClosed(id), parseHostTerminalClosed(meta("""{"terminalId":"$id","closed":true}""")))
        assertNull(parseHostTerminalClosed(meta("""{"terminalId":"$id"}""")))
        assertNull(parseHostTerminalClosed(meta("""{"terminalId":"bad","closed":true}""")))
        assertNull(parseHostTerminalClosed(meta("""{"shell":"pwsh","terminalId":"$id"}""")))
        assertNull(parseHostTerminalClosed("""{"terminalId":"$id","closed":true}"""))
    }

    @Test fun ticketAndDialQueriesFollowHermesHostTerminalContract() {
        assertEquals(mapOf("beacon_profile" to "work"), hostTerminalTicketQuery("work"))
        assertEquals(mapOf("cols" to "100", "rows" to "30", "profile" to "work"), hostTerminalDialQuery("work", 100, 30))
        assertEquals(mapOf("cols" to "2", "rows" to "2", "profile" to "default", "attach" to id), hostTerminalDialQuery("default", 1, 1, id))
        assertEquals(mapOf("cols" to "2000", "rows" to "1000", "profile" to "work"), hostTerminalDialQuery("work", 5000, 5000))
        assertEquals(mapOf("cols" to "80", "rows" to "24"), hostTerminalDialQuery("", 80, 24))
    }

    @Test fun ticketBodyCarriesBoundedDimensionsAndOptionalAttach() {
        val plain = hostTerminalTicketBody(hostTerminalDialQuery("work", 100, 30))
        assertEquals(100, plain.optInt("cols"))
        assertEquals(30, plain.optInt("rows"))
        assertFalse(plain.has("attach"))
        assertFalse(plain.has("action"))

        val resumed = hostTerminalTicketBody(hostTerminalDialQuery("work", 1, 9999, id) + ("action" to "close"))
        assertEquals(2, resumed.optInt("cols"))
        assertEquals(1000, resumed.optInt("rows"))
        assertEquals(id, resumed.optString("attach"))
        assertEquals("close", resumed.optString("action"))
        assertFalse("Invalid attach is never sent", hostTerminalTicketBody(mapOf("attach" to "short")).has("attach"))
    }

    @Test fun resizesUseHermesEscapeFrameAndResumeStepsWhenTruncated() {
        assertEquals("\u001b[RESIZE:120;40]", hostTerminalResizeFrame(120, 40))
        assertEquals("\u001b[RESIZE:2;1000]", hostTerminalResizeFrame(0, 9999))
        assertEquals(listOf("\u001b[RESIZE:80;24]"), hostTerminalResumeFrames(80, 24, truncated = false))
        assertEquals(listOf("\u001b[RESIZE:80;23]", "\u001b[RESIZE:80;24]"), hostTerminalResumeFrames(80, 24, truncated = true))
        assertEquals(listOf("\u001b[RESIZE:80;1]", "\u001b[RESIZE:80;2]"), hostTerminalResumeFrames(80, 1, truncated = true))
        assertEquals(listOf("\u001b[RESIZE:2;999]", "\u001b[RESIZE:2;1000]"), hostTerminalResumeFrames(-5, 5000, truncated = true))
    }

    @Test fun keyRowHasRequiredKeysAndSequences() {
        assertEquals(
            listOf(HostTerminalKey.Ctrl, HostTerminalKey.Esc, HostTerminalKey.Tab, HostTerminalKey.Left, HostTerminalKey.Up, HostTerminalKey.Down, HostTerminalKey.Right, HostTerminalKey.Copy, HostTerminalKey.Paste),
            hostTerminalKeyOrder,
        )
        assertEquals("\u001b", hostTerminalKeySequence(HostTerminalKey.Esc))
        assertEquals("\t", hostTerminalKeySequence(HostTerminalKey.Tab))
        assertEquals("\u001b[A", hostTerminalKeySequence(HostTerminalKey.Up))
        assertEquals("\u001b[B", hostTerminalKeySequence(HostTerminalKey.Down))
        assertEquals("\u001b[C", hostTerminalKeySequence(HostTerminalKey.Right))
        assertEquals("\u001b[D", hostTerminalKeySequence(HostTerminalKey.Left))
        assertNull(hostTerminalKeySequence(HostTerminalKey.Ctrl))
        assertNull(hostTerminalKeySequence(HostTerminalKey.Copy))
        assertNull(hostTerminalKeySequence(HostTerminalKey.Paste))
        assertEquals(5, hostTerminalKeyColumns(360f))
        assertEquals(2, hostTerminalKeyColumns(360f, 150f))
        assertEquals(1, hostTerminalKeyColumns(360f, 230f))
        assertEquals(5, hostTerminalKeyColumns(519f))
        assertEquals(9, hostTerminalKeyColumns(520f))
        assertEquals(9, hostTerminalKeyColumns(724f))
        assertEquals(9, hostTerminalKeyColumns(784f))
    }

    @Test fun ctrlAppliesToTheNextSingleLetterOnly() {
        assertEquals("\u0003", hostTerminalCtrlInput("c", ctrlArmed = true))
        assertEquals("\u0003", hostTerminalCtrlInput("C", ctrlArmed = true))
        assertEquals("\u001f", hostTerminalCtrlInput("_", ctrlArmed = true))
        assertEquals("\u0000", hostTerminalCtrlInput("@", ctrlArmed = true))
        assertEquals("c", hostTerminalCtrlInput("c", ctrlArmed = false))
        assertEquals("1", hostTerminalCtrlInput("1", ctrlArmed = true))
        assertEquals("abc", hostTerminalCtrlInput("abc", ctrlArmed = true))
        assertEquals("\r", hostTerminalCtrlInput("\r", ctrlArmed = true))
    }

    @Test fun closeCodesMapToUserOutcomesAndOnlyTransientLossKeepsTheShellId() {
        assertEquals(HostTerminalOutcome.Unavailable, hostTerminalCloseOutcome(1000, ""))
        assertEquals(HostTerminalOutcome.SignedOut, hostTerminalCloseOutcome(4401, "Signed out"))
        assertEquals(HostTerminalOutcome.Unavailable, hostTerminalCloseOutcome(4403, "denied"))
        assertEquals(HostTerminalOutcome.TakenOver, hostTerminalCloseOutcome(4409, "superseded"))
        assertEquals(HostTerminalOutcome.Ended, hostTerminalCloseOutcome(4410, "Process exited"))
        assertEquals(HostTerminalOutcome.Expired, hostTerminalCloseOutcome(4410, "expired"))
        assertEquals(HostTerminalOutcome.Capacity, hostTerminalCloseOutcome(1013, "capacity"))
    }
}
