package dev.hermes.agentphone.helper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Credential Manager's arm, release and deny decision (R2-254): the same decision autofill's entry makes, for the request that
 * names an app instead of a field, plus the one rule the sheet adds — no password, no credential.
 */
class ReleasesTest {
    private var clock = 1_800_000_000_000L
    private var ids = 0
    private val fills = Fills({ clock }, { "req_" + (++ids).toString().padStart(16, '0') })
    private val shop = "dev.beacon.fixture.shop"

    private fun item(id: String, roles: List<String> = listOf("username", "password")) = Item("item_" + id.padEnd(15, id[0]), "Kanto $id", roles)

    private fun arm(items: List<Item> = listOf(item("D")), web: String? = null, pkg: String = shop) =
        Arm("arm_AAAAAAAAAAAAAAAA", "login", pkg, web, items, clock + 20_000)

    /** The context of Credential Manager's request (review 1: its own mark, not the absence of fields): the app, its
     * certificates and where it came from. */
    private fun sheet(pkg: String = shop) =
        fills.context(pkg, emptyList(), "play", emptyList(), null, null, via = Fills.VIA_CREDENTIAL_MANAGER)

    private fun ready(req: String): Offer = (fills.take(req) as Taken.Ready).offer

    @Test
    fun aRequestThatNamesNoFieldOffersOneLoginEntry() {
        fills.arm(arm(listOf(item("D"), item("O", listOf("otp")))))
        val offers = fills.offer(shop, sheet())
        assertEquals("one entry per item that carries a password, never the code-only one", 1, offers.size)
        assertEquals("the item's own credential roles, in its order", listOf("username", "password"), offers[0].roles)
        assertTrue("no field on a sheet request", offers[0].fields.isEmpty())
        assertEquals("the entry is the item's label", "Kanto D", offers[0].item.label)
    }

    @Test
    fun anEntryForAnotherAppOrASiteIsNotOfferedToTheSheet() {
        fills.arm(arm(pkg = shop))
        assertTrue("the arm is another app's", fills.offer("com.example.other", sheet("com.example.other")).isEmpty())
        fills.arm(arm(web = "example.com"))
        assertTrue("the arm is a site's, and a sheet request carries no site", fills.offer(shop, sheet()).isEmpty())
    }

    @Test
    fun theArmIsSpentByTheOneEntryTheOwnerPicks() {
        fills.arm(arm())
        val offer = fills.offer(shop, sheet()).single()
        assertEquals(offer.req, ready(offer.req).req)
        assertTrue("the arm is spent", fills.offer(shop, sheet()).isEmpty())
    }

    @Test
    fun theHostsReleaseIsTheIdentifierAndThePassword() {
        fills.arm(arm())
        val offer = fills.offer(shop, sheet()).single()
        val sent = ArrayList<Map<String, Any?>>()
        fills.take(offer.req)
        fills.answer(offer.req, mapOf("username" to "k${'@'}example.com", "password" to "synthetic-pass"))
        val answer = Releases.ask({ sent.add(it); true }, fills, offer, waitMs = 500)
        assertTrue("one request", sent.size == 1)
        assertEquals(listOf("t", "req", "arm_id", "item_id", "roles", "context"), sent[0].keys.toList())
        assertTrue("the request names no field", ((sent[0]["context"] as Map<*, *>)["fields"] as List<*>).isEmpty())
        assertEquals(listOf("username", "password"), sent[0]["roles"])
        assertTrue(answer is Answer.Release)
        assertEquals("k${'@'}example.com" to "synthetic-pass", Fills.credential(offer, (answer as Answer.Release).values))
    }

    @Test
    fun aDenyATimeoutAndAnUnsentRequestAllFillNothing() {
        fills.arm(arm())
        val offer = fills.offer(shop, sheet()).single()
        fills.take(offer.req)
        fills.answer(offer.req, null)
        assertEquals(Answer.Deny, Releases.ask({ true }, fills, offer, waitMs = 500))
        fills.arm(arm())
        val again = fills.offer(shop, sheet()).single()
        fills.take(again.req)
        assertNull("no answer at all", Releases.ask({ true }, fills, again, waitMs = 50))
        fills.arm(arm())
        val third = fills.offer(shop, sheet()).single()
        assertEquals("the link is gone, so nobody answers", Answer.Cancelled, Releases.ask({ false }, fills, third, waitMs = 50))
    }

    @Test
    fun aReleaseWithoutThePasswordIsNoCredential() {
        fills.arm(arm())
        val offer = fills.offer(shop, sheet()).single()
        assertNull("no password released", Fills.credential(offer, mapOf("username" to "k${'@'}example.com")))
        assertNull("an empty password", Fills.credential(offer, mapOf("username" to "k${'@'}example.com", "password" to "")))
        assertEquals("an identifier is optional", "" to "synthetic-pass", Fills.credential(offer, mapOf("password" to "synthetic-pass")))
    }

    @Test
    fun aFormThatAsksForNoPasswordGetsNoCredential() {
        fills.arm(arm(listOf(item("U", listOf("username")))))
        val form = fills.context(shop, emptyList(), "play", listOf(FormField("af-1", "username", true, null, null)), null, null)
        val offer = fills.offer(shop, form).single()
        assertNull(Fills.credential(offer, mapOf("username" to "k${'@'}example.com", "password" to "synthetic-pass")))
    }

    @Test
    fun aFieldLessAutofillRequestIsNotTheSheet() {
        // Review 1: an ordinary autofill tap on a search box names no field either, so the field count cannot be the sheet's mark.
        fills.arm(arm())
        val tapped = fills.context(shop, emptyList(), "play", emptyList(), null, null)  // unmarked: an autofill request
        assertTrue("an autofill request with no field takes no entry", fills.offer(shop, tapped).isEmpty())
    }

    @Test
    fun theFailedLineOfAPickedEntryNamesOnlyFixedWords() {
        fills.arm(arm())
        val offer = fills.offer(shop, sheet()).single()
        val failed = Releases.failed(offer, "denied")
        assertEquals(linkedMapOf("t" to "fill_failed", "req" to offer.req, "arm_id" to offer.arm.armId, "reason" to "denied"), failed)
    }
}
