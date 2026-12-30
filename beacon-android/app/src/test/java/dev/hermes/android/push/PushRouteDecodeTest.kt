package dev.hermes.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 310: the push decode reads the three opaque refs and the kind, and nothing else. A plugin from this release names no owner and no
 * profile; a 1.2.10 plugin still sends both beside the refs, and the phone must route those pushes exactly the same.
 */
class PushRouteDecodeTest {

    private val source = "6f1d2c3b4a5968778695a4b3c2d1e0f16f1d2c3b4a5968778695a4b3c2d1e0f1"
    private val chat = "aa11bb22cc33dd44ee55ff6600112233445566778899aabbccddeeff00112233"
    private val event = "0123456789abcdef0123456789abcdef"

    /** What this release's plugin sends: refs, kind, expiry, and no name of the owner or the profile. */
    private fun thisRelease() = mapOf(
        "type" to "clarify", "kind" to "clarify", "event_id" to event, "expires_at" to "1797361699",
        "activity_ref" to "", "title" to "Question for you", "body" to "Open Beacon to answer.",
        "source_ref" to source, "conversation_ref" to chat, "created_at" to "1797361399",
    )

    /** What a 1.2.10 plugin sends: the same, plus the owner and the profile in clear. */
    private fun olderPlugin() = thisRelease() + mapOf("owner_id" to "owner", "profile" to "default")

    @Test fun `this release's payload decodes to its refs`() {
        val route = pushRoute(thisRelease())

        assertEquals(PushRoute(source, event, chat, "clarify"), route)
    }

    @Test fun `a 1_2_10 payload decodes to the same route`() {
        assertEquals(pushRoute(thisRelease()), pushRoute(olderPlugin()))
    }

    @Test fun `the owner and the profile are never read`() {
        // A payload naming another owner is not a payload the phone refuses: the ref it registered against is the whole credential.
        val foreign = thisRelease() + mapOf("owner_id" to "someone-else", "profile" to "work")
        assertEquals(pushRoute(thisRelease()), pushRoute(foreign))
    }

    @Test fun `a push that cannot be routed decodes to nothing`() {
        assertNull(pushRoute(thisRelease() - "source_ref"))
        assertNull(pushRoute(thisRelease() - "event_id"))
        assertNull(pushRoute(thisRelease() - "conversation_ref"))
        assertNull(pushRoute(thisRelease() + ("source_ref" to "")))
        // A ref carrying characters an opaque ref may not carry is refused, as before.
        assertNull(pushRoute(thisRelease() + ("conversation_ref" to "not a ref")))
    }

    /**
     * Must 1 (review 16 Dec): the two notices about no chat still route. The plugin names them with a ref of their own
     * (`mobile.notice_ref`: the HMAC of `notice:<id>`), so the push and its detail read agree even though no chat exists.
     * Before the plugin sent that ref the phone dropped both kinds here, and the owner was never told.
     */
    @Test fun `a notice about no chat routes like any other`() {
        val noticeRef = "9f2c1a77b3d84e6c0a5f2e1d3c4b5a69788796a5b4c3d2e1f00112233445566"
        for (kind in listOf("pairing_request", "device_linked")) {
            val payload = thisRelease() + mapOf("kind" to kind, "conversation_ref" to noticeRef)
            assertEquals("$kind", PushRoute(source, event, noticeRef, kind), pushRoute(payload))
        }
        // A chat-less notice that carries no ref is still unroutable: the phone never invents one.
        assertNull(pushRoute(thisRelease() + ("kind" to "pairing_request") - "conversation_ref"))
    }

    @Test fun `the kind travels as the plugin's own word`() {
        assertEquals("incoming_call", pushRoute(thisRelease() + ("kind" to "incoming_call"))?.kind)
        // A payload with no kind still routes: the kind decides what is shown, not whether the push belongs to this phone.
        assertNotNull(pushRoute(thisRelease() - "kind"))
        assertEquals("", pushRoute(thisRelease() - "kind")?.kind)
    }
}
