package dev.hermes.android

import dev.hermes.android.core.Scope
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 218: a sign-in that expired leaves the shell and the same account's chats on screen behind a "Signed out · Sign in" bar, instead of
 * throwing them away and asking the owner to sign in to an empty app. The chats belong to the account that was signed out, so they stay
 * only while nothing says another account is here: [keepsLapsedScreen] is the one decision both the expiry and the next sign-in read.
 */
class LapsedSignInTest {
    private fun scope(origin: String = "https://hermes.example", owner: String = "owner", profile: String = "work", provider: String = "") =
        Scope(origin, owner, profile, "", provider)

    @Test fun theSameAccountComingBackKeepsTheChatsThatWereOnScreen() {
        assertTrue(keepsLapsedScreen(scope(), scope()))
        // A new sign-in session is the same account: the session id is not part of who the chats belong to.
        assertTrue(keepsLapsedScreen(scope(), scope().session("new-session")))
        // The profile is a filter inside one account, not another account.
        assertTrue(keepsLapsedScreen(scope(), scope(profile = "personal")))
    }

    @Test fun anotherOwnerOnTheSameHermesClearsThem() {
        assertFalse(keepsLapsedScreen(scope(), scope(owner = "someone-else")))
    }

    @Test fun anotherHermesClearsThem() {
        assertFalse(keepsLapsedScreen(scope(), scope(origin = "https://other.example")))
    }

    @Test fun theSameHermesReachedThroughAnotherProviderIsAnotherAccount() {
        assertFalse(keepsLapsedScreen(scope(provider = "codex"), scope(provider = "claude")))
        assertFalse(keepsLapsedScreen(scope(), scope(provider = "codex")))
    }

    @Test fun withNoAccountOnEitherSideNothingIsKept() {
        assertFalse("a sign-out before any account was ever known keeps nothing", keepsLapsedScreen(null, scope()))
        assertFalse("an expiry that does not know whose chats are on screen clears them", keepsLapsedScreen(scope(), null))
        assertFalse(keepsLapsedScreen(null, null))
    }
}
