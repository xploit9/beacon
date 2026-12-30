package dev.hermes.agentphone.helper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Credential Manager's requests (R2-254): the sheet's own mark, the arm that lands after the request, and who may be answered. */
class SheetsTest {
    private var clock = 1_800_000_000_000L
    private var ids = 0
    private val fills = Fills({ clock }, { "req_" + (++ids).toString().padStart(16, '0') })
    private val shop = "dev.beacon.fixture.shop"

    private fun item(id: String, roles: List<String> = listOf("username", "password")) =
        Item("item_" + id.padEnd(15, id[0]), "Kanto $id", roles)

    private fun arm(pkg: String = shop) = Arm("arm_AAAAAAAAAAAAAAAA", "login", pkg, null, listOf(item("D")), clock + 20_000)

    private fun sheet(pkg: String = shop) = fills.context(pkg, emptyList(), "play", emptyList(), null, null,
                                                         via = Fills.VIA_CREDENTIAL_MANAGER)

    @Test
    fun aMarkedRequestIsTheSheetAndAnUnmarkedOneWithNoFieldIsNot() {
        val marked = sheet()
        assertEquals("the mark travels in the context", Fills.VIA_CREDENTIAL_MANAGER, marked.map[Fills.VIA])
        assertEquals(true, Fills.isSheet(marked.map))
        val tapped = fills.context(shop, emptyList(), "play", emptyList(), null, null)
        assertEquals("a plain autofill request carries no mark", null, tapped.map[Fills.VIA])
        assertEquals(false, Fills.isSheet(tapped.map))
        val merged = fills.context(shop, emptyList(), "play", listOf(FormField("af-1", "username", true, null, null)), null, null)
        assertEquals(false, Fills.isSheet(merged.map))
        assertEquals(listOf("id", "role", "focused"), (merged.map["fields"] as List<*>).first().let { (it as Map<*, *>).keys.toList() })
    }

    @Test
    fun theArmThatLandsAfterTheRequestIsTheAnswer() {
        val context = sheet()
        var marks = 0
        val offers = fills.offerWithin(shop, context, wait = 400, step = 100, pause = { _ ->
            marks++
            if (marks == 2) fills.arm(arm())  // the host's arm answers the fill_context this request sent
        })
        assertEquals("one attempt before the arm, one that finds it", 1, offers.size)
        assertEquals("the login's own credential roles", listOf("username", "password"), offers[0].roles)
        assertEquals("two polls", 2, marks)
    }

    @Test
    fun aFormArmTheOwnerJustUsedIsNotTheSheetsAnswer() {
        // The owner focused the app's login field, so a form arm is live for 20 s in this package; the app then opens its sheet.
        // The sheet notes the arm it saw before its fill_context and answers only the arm that lands after it (review, fix 2).
        val form = fills.context(shop, emptyList(), "play", listOf(FormField("af-1", "username", true, null, null),
                                                                  FormField("af-2", "password", false, null, null)), null, null)
        fills.arm(Arm("arm_BBBBBBBBBBBBBBBB", "login", shop, null, listOf(item("D")), clock + 20_000))
        assertEquals("the owner's own form still answers at once", 1, fills.offerWithin(shop, form, wait = 0).size)
        val seen = fills.armId()
        var marks = 0
        val offers = fills.offerWithin(shop, sheet(), wait = 400, step = 100, pause = { _ ->
            marks++
            if (marks == 2) fills.arm(arm())  // the host arms for this sheet, on the fill_context the sheet sent
        }, besides = seen)
        assertEquals("the arm that lands answers", 1, offers.size)
        assertEquals("the sheet's own arm, not the form's", "arm_AAAAAAAAAAAAAAAA", offers[0].arm.armId)
        assertEquals("two waits for the arm this request asked for", 2, marks)
    }

    @Test
    fun noArmWithinTheWaitIsAnEmptySheet() {
        var marks = 0
        assertEquals(emptyList<Offer>(), fills.offerWithin(shop, sheet(), wait = 150, step = 50, pause = { marks++ }))
        assertEquals("a bounded wait: three pauses, then the answer", 3, marks)
    }

    @Test
    fun aCancelledRequestStopsAtOnce() {
        var marks = 0
        assertEquals(emptyList<Offer>(), fills.offerWithin(shop, sheet(), wait = 5_000, step = 50, pause = { marks++ },
                                                           cancelled = { marks > 0 }))
        assertEquals("one poll, then the caller's cancel", 1, marks)
        assertEquals("an arm that arrives after the cancel is not answered", emptyList<Offer>(),
                     fills.offerWithin(shop, sheet(), wait = 5_000, step = 50, pause = { marks++ }, cancelled = { true }))
    }

    @Test
    fun anArmForAnotherAppOrAnotherSiteIsNoAnswer() {
        fills.arm(arm(pkg = "com.example.other"))
        var marks = 0
        assertEquals(emptyList<Offer>(), fills.offerWithin(shop, sheet(), wait = 100, step = 50, pause = { marks++ }))
        assertEquals("the poll gives up as the wait says", 2, marks)
    }

    @Test
    fun aRequestThatNamesASiteIsRefusedAndSoAreTheOthers() {
        assertNull(Sheets.refusal(shop, originPopulated = false, hasPassword = true))
        assertEquals("a browser asking for a website", Sheets.SITE_ORIGIN, Sheets.refusal(shop, originPopulated = true, hasPassword = true))
        assertEquals(Sheets.NO_APP, Sheets.refusal(null, originPopulated = false, hasPassword = true))
        assertEquals(Sheets.NO_APP, Sheets.refusal(" ", originPopulated = false, hasPassword = true))
        assertEquals(Sheets.NO_PASSWORD, Sheets.refusal(shop, originPopulated = false, hasPassword = false))
        assertEquals("the site's own origin wins over the rest: fail closed", Sheets.SITE_ORIGIN,
                     Sheets.refusal(shop, originPopulated = true, hasPassword = false))
    }
}
