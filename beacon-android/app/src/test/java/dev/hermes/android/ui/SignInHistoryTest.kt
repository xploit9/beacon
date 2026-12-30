package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * 266: the sign-in log's own lines as the Phones page shows them. Hermes names its events (`login_success`, `ws_ticket_minted`, …);
 * the page says four things in the phone's language, marks a failure on the row itself, and never turns an unreadable line into a
 * sign-in that did not happen.
 */
class SignInHistoryTest {
    @Test fun theTimestampFollowsThePhonesLocaleAndClockPreference() {
        val row = SignInRow("2026-12-16T18:05:00Z", "login_success", "example", false)
        val dubai = ZoneId.of("Asia/Dubai")
        val english = java.util.Locale.US
        assertEquals("example · Dec 16, 10:05 PM", signInRowDetail(row, dubai, english, is24Hour = false))
        assertEquals("example · Dec 16, 22:05", signInRowDetail(row, dubai, english, is24Hour = true))
    }

    private fun payload(vararg rows: JSONObject) = JSONObject().put("sign_ins", org.json.JSONArray(rows.toList()))

    private fun row(at: String, event: String, who: String = "", failed: Boolean = false) =
        JSONObject().put("at", at).put("event", event).put("who", who).put("failed", failed)

    @Test fun theNewestLinesFillThePageAndNoMore() {
        val rows = signInRows(payload(*(0 until 12).map { index ->
            row("2026-12-14T09:%02d:00+00:00".format(index), "login_success", "user$index")
        }.toTypedArray()))
        assertEquals("the page shows its own bound", SIGN_INS_SHOWN, rows.size)
        assertEquals("the newest line, last in Hermes' log, stands on top", "user11", rows.first().who)
        assertEquals("nothing older than the page holds", "user4", rows.last().who)
    }

    @Test fun aLineWithoutAnEventIsNotASignIn() {
        val rows = signInRows(payload(row("2026-12-14T09:00:00+00:00", ""), row("2026-12-14T09:01:00+00:00", "logout")))
        assertEquals("only the line that says what happened", listOf("logout"), rows.map { it.event })
    }

    @Test fun hermesEventNamesAreFourThingsTheOwnerReads() {
        assertEquals("a success", "Signed in", signInWords("login_success"))
        assertEquals("a token success is the same", "Signed in", signInWords("token_auth_success"))
        assertEquals("a failure", "Failed sign-in", signInWords("login_failure"))
        assertEquals("a rejected ticket is a failure too", "Failed sign-in", signInWords("ws_ticket_rejected"))
        assertEquals("a sign-out", "Signed out", signInWords("logout"))
        assertEquals("a revoked sign-in is a sign-out", "Signed out", signInWords("revoke"))
        assertEquals("anything else is activity, not a guess", "Sign-in activity", signInWords("ws_ticket_minted"))
    }

    @Test fun theDetailIsWhoAndWhenInThePhonesOwnClock() {
        val zone = ZoneId.of("Asia/Dubai")
        val detail = signInRowDetail(SignInRow("2026-12-14T09:05:00+00:00", "login_success", "ahmed", false), zone, java.util.Locale.US)
        assertEquals("who and the local time", "ahmed · Dec 14, 13:05", detail)
        assertEquals("no name, just the time", "Dec 14, 13:05",
            signInRowDetail(SignInRow("2026-12-14T09:05:00+00:00", "login_success", "", false), zone, java.util.Locale.US))
    }

    @Test fun aTimeHermesWroteSomeOtherWayIsLeftAlone() {
        assertEquals("a line Hermes cannot date still reads as itself", "yesterday",
            signInWhen("yesterday", ZoneId.of("UTC"), java.util.Locale.US))
        assertEquals("no date at all is no line", "", signInWhen("  ", locale = java.util.Locale.US))
        assertTrue("the page never shows a placeholder date", signInWhen("", locale = java.util.Locale.US) == "")
    }
}
