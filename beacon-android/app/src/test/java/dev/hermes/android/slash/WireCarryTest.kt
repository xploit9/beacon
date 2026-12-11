package dev.hermes.android.slash

import dev.hermes.android.askAgainBody
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * A command's turn is two texts: the bubble shows the command as typed (or Hermes' `display`), the model is sent the expanded body. The
 * pair has to survive everything a message survives — the composer draft, the queue box, the send receipt, and the offline outbox — or a
 * `/plan` goes out as the words "`/plan check these`" after a reconnect.
 */
class WireCarryTest {
    private val scope = Scope("https://demo.hermes.test", "owner", "default", "session-1")

    @Test fun aQueuedRowKeepsItsWireThroughTheBox() {
        val row = QueuedMessage("/plan check these", listOf(json("name" to "a.pdf")), state = "queued", wire = "expanded plan prompt")
        val back = QueuedMessage.decode(row.encode())
        assertEquals("the bubble keeps the command as typed", "/plan check these", back.text)
        assertEquals("the turn keeps Hermes' message", "expanded plan prompt", back.wire)
        assertEquals("expanded plan prompt", Draft.decode(Draft("/plan check these", wire = "expanded plan prompt").encode()).wire)
    }

    @Test fun aRowWithoutAWireStillSendsItsOwnWords() {
        val plain = QueuedMessage.decode(QueuedMessage("Book the cheapest flight.").encode())
        assertEquals("", plain.wire)
        assertFalse(plain.encode().has("wire"))
    }

    @Test fun aSendReceiptKeepsTheWireItWasAskedAgainWith() {
        val send = PendingSend.create(scope, Draft("escalate the invoice", wire = "Read the invoice attachments and escalate"))
        val back = PendingSend.decode(scope, send.encode())
        assertEquals("escalate the invoice", back.draft.text)
        assertEquals("Read the invoice attachments and escalate", back.draft.wire)
        assertEquals("Read the invoice attachments and escalate", askAgainBody(scope, back).string("message"))
    }

    @Test fun askingAgainSendsTheTextItsOwnBubbleShowsWhenThereIsNoWire() {
        val send = PendingSend.create(scope, Draft("Book the cheapest flight."))
        assertEquals("Book the cheapest flight.", askAgainBody(scope, send).string("message"))
    }

    /** A composer cleared of the command must not carry its scaffolding into the next message typed. */
    @Test fun clearingTheComposerDropsTheWireWithTheWords() {
        val sent = Draft("/plan ship it", wire = "expanded")
        val cleared = sent.afterAccepted(sent)
        assertEquals("", cleared.text)
        assertEquals("", cleared.wire)
        assertEquals("words it did not send stay as they are", Draft("something else", wire = "kept"), Draft("something else", wire = "kept").afterAccepted(sent))
    }
}
