package dev.hermes.android

import dev.hermes.android.data.PROFILE_PLUGIN_OFF_ERROR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Who may say "Opening chat…" over the first chat's card. The view model needs Android to run, so its wiring is read from source; the rule itself is checked by value. */
class InitialAskQuietTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run from the Beacon app, Android project or repository root."
    }
    private fun source(path: String) = File(module, path).readText().replace("\r\n", "\n")
    private val vm by lazy { source("src/main/java/dev/hermes/android/BeaconViewModel.kt") }

    private fun body(from: String, to: String): String {
        val start = vm.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = vm.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return vm.substring(start, end)
    }

    /**
     * The gateway answered the first chat's create with a page instead of JSON, so the card said the chat
     * could not open - and the app's own next ask said "Opening chat…" over it. The app's ask leaves the card he already read standing; only his tap says
     * what it opens.
     */
    @Test fun thePagesOwnAskOverTheFirstChatsCardSaysNothingAndHisTapSaysItOpens() {
        assertTrue("the app's own ask leaves the card he read standing", initialAskQuiet(own = false, card = INITIAL_CREATE_FAILED))
        assertFalse("his own tap says what it opens", initialAskQuiet(own = true, card = INITIAL_CREATE_FAILED))
        assertFalse("the page's first ask, with no card to keep, says it too", initialAskQuiet(own = false, card = ""))
        assertFalse("a reason that is not the card's is a new one, and is said", initialAskQuiet(own = false, card = PROFILE_PLUGIN_OFF_ERROR))

        val open = body("private fun openInitialChat(ignoreSetupWizard: Boolean, own: Boolean = false): Job? {", "internal fun initialChatOpening()")
        assertTrue("every ask of the first chat reads whether it may say it opens", open.contains("val quiet = initialAskQuiet(own, ui.newChatError)"))
        assertTrue("a resumed chat's ask is as quiet as a created one's", open.contains("resumeInitialChat(quiet = quiet)"))
        assertTrue("the create that opens the chat carries the same quiet", open.contains("replayKeptCreate = kept != null, quiet = quiet)"))
        assertTrue("the ask a wanted chat replays is quiet too", open.contains("retryInitialChat(preserveNotice = true, quiet = quiet)"))
        assertEquals("only his tap opens loudly, so every app trigger stays quiet", 1,
            Regex("openInitialChat\\(ignoreSetupWizard = false, own = true\\)").findAll(vm).count())
        assertTrue("his tap on the page's chat is that one", vm.contains("openInitialChat(ignoreSetupWizard = false, own = true)?.let { return it }"))
        assertTrue("his tap takes a running ask of the app's over, as Retry does",
            body("private fun openingInitialChat(): Job? {", "own = true").contains("return retryInitialChat(preserveNotice = true)"))
        assertTrue("the restored draft's open is the page's own, not a tap", vm.contains("if (open) openInitialChat(ignoreSetupWizard)"))
    }

    /**
     * S3 of audit 53: quiet is only the card's own failure, never an ended sign-in. The catch reads the app's own rule for one, so a link-pasted
     * profile's LoopbackSessionRefreshFailed, a removed device and a changed identity are said like a bare 401 already was.
     */
    @Test fun anEndedSignInIsSaidEvenWhenTheAppsOwnAskIsQuiet() {
        val refused = body("// An ended sign-in is new even to the app's own ask", "} finally {")
        assertTrue("the create's catch asks the app's own rule for an ended sign-in",
            refused.contains("if (current() && (!quietAsk() || e is NativeAuthExpiredException || endsSignIn(e)))"))
        assertFalse("and never a bare 401 of its own", refused.contains("e.status == 401"))
        assertTrue("the card it leaves is the create's own line", refused.contains("it.copy(newChatError = initialCreateError)"))
        // Only a reason of its own is said beside the card: with the two generic lines taken back, the sign-in line these five now reach stays.
        val said = body("private fun cardSaidIt() {", "private fun resumeInitialChat(")
        assertEquals("the card takes back the two generic lines and no other", 2,
            Regex("APP_[A-Z]+_ERROR").findAll(said).map { it.value }.toSet().size)
    }
}
