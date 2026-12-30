package dev.hermes.android.share

import dev.hermes.android.AppState
import dev.hermes.android.core.Draft
import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Item 170: a share is placed with the files that exist, the missing ones are named, and only the same account takes it. */
class ShareNeverLostTest {
    private val chat = Scope("https://native.example", "owner", "default", "s-a")

    private fun file(id: String, name: String) = JSONObject().put("id", id).put("name", name).put("staged_file", true).put("scope_key", "account-key")

    @Test fun aShareLandsUnderWhatTheChatAlreadyHoldsAndClaimsItsFilesForThatChat() {
        val mine = file("0b5e0c6a-1e6a-4c56-9a2e-1a2b3c4d5e6f", "mine.pdf")
        val base = Draft("Keep this", 4, 9, listOf(mine))
        val placed = requireNotNull(placeShared(base, Draft("Share this", attachments = listOf(mine)), chat) { true }.draft)
        assertEquals("the owner's words stay above the share", "Keep this\n\nShare this", placed.text)
        assertEquals("the box keeps one of each file", 1, placed.attachments.size)
        assertEquals("a file claimed for this chat is the chat's own", chat.key, placed.attachments.single().string("scope_key"))
    }

    @Test fun aMissingFileNeverHoldsBackTheTextOrTheOtherFiles() {
        val good = file("0b5e0c6a-1e6a-4c56-9a2e-1a2b3c4d5e6f", "good.pdf")
        val bad = file("1b5e0c6a-1e6a-4c56-9a2e-1a2b3c4d5e6f", "bad.pdf")
        val placement = placeShared(Draft(), Draft("Share this", attachments = listOf(good, bad)), chat) { it.string("name") == "good.pdf" }
        assertEquals("the text is placed", "Share this", placement.draft!!.text)
        assertEquals("only the file that exists is attached", listOf("good.pdf"), placement.draft!!.attachments.map { it.string("name") })
        assertEquals("the file that could not be copied is shown as Attach again", listOf("bad.pdf"), placement.missing.map { it.string("name") })
    }

    @Test fun aShareIsKeptWhenTheTwoTextsTogetherPass() {
        assertNull("a 10,000 character draft and a 45,000 character share do not fit together",
            placeShared(Draft("x".repeat(10_000)), Draft("y".repeat(45_000)), chat) { true }.draft)
        assertNotNull("shortened, the same share fits", placeShared(Draft("x".repeat(1_000)), Draft("y".repeat(45_000)), chat) { true }.draft)
        assertEquals("a box that grew while the share was being saved keeps both", 55_002,
            placeShared(Draft("x".repeat(10_000)), Draft("y".repeat(45_000)), chat, Int.MAX_VALUE) { true }.draft?.text?.length)
        assertNotNull("and the share alone fits", placeShared(Draft(), Draft("y".repeat(SHARE_TEXT_LIMIT)), chat) { true }.draft)
    }

    @Test fun theWholeAccountMustMatchRightBeforePlacing() {
        val account = Scope("https://native.example", "owner", "", nativeProvider = "fixture")
        assertTrue(shareAccountMatches(Scope("https://native.example", "owner", "default", nativeProvider = "fixture"), account, "default"))
        assertFalse("another server", shareAccountMatches(Scope("https://other.example", "owner", "default", nativeProvider = "fixture"), account, "default"))
        assertFalse("another owner", shareAccountMatches(Scope("https://native.example", "other", "default", nativeProvider = "fixture"), account, "default"))
        assertFalse("another profile", shareAccountMatches(Scope("https://native.example", "owner", "other", nativeProvider = "fixture"), account, "default"))
        assertFalse("another provider", shareAccountMatches(Scope("https://native.example", "owner", "default", nativeProvider = "other"), account, "default"))
    }

    @Test fun beaconsChatTakesAShareMeantForAnotherChatOnlyAfterThirtySeconds() {
        val now = 1_700_000_000_000
        fun waited(at: Long) = SharedDraft("s", ShareTarget.Chat("s-a"), "", Draft("words"), at).waited(now)
        assertFalse("shared just now", waited(now))
        assertFalse("29 seconds", waited(now - 29_000))
        assertFalse("30 seconds", waited(now - 30_000))
        assertTrue("31 seconds", waited(now - 31_000))
        assertTrue("a time still to come: the clock was set back", waited(now + 1))
        val untimed = JSONObject(SharedDraft("s", ShareTarget.Chat("s-a"), "", Draft("words"), now).encode()).apply { remove("at") }
        assertTrue("a row with no time", requireNotNull(SharedDraft.decode(untimed.toString())).waited(now))
    }

    @Test fun aShareWaitsForTheSignedInRestoredApp() {
        assertTrue(appReadyForShare(AppState(authenticated = true, restoringSession = false)))
        assertFalse(appReadyForShare(AppState(authenticated = false, restoringSession = false)))
        assertFalse(appReadyForShare(AppState(authenticated = true, restoringSession = true)))
        assertFalse(appReadyForShare(AppState(authenticated = true, restoringSession = false, setupWizard = true)))
    }
}
