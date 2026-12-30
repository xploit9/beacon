package dev.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A1 and A2 (AUDIT 50, 25 Dec): the page's own ask for the first chat. One loop, kept or replaced by its owner; and on a wire that drops `request_id` never
 * a kept attempt's create, where asking again could make a second chat. The view model needs Android to run, so its wiring is read from source; the rule
 * itself is checked by value.
 */
class FirstChatRecheckTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run from the Beacon app, Android project or repository root."
    }
    private val vm by lazy { File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n") }

    private fun body(from: String, to: String): String {
        val start = vm.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = vm.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return vm.substring(start, end)
    }

    /** A2: profile A's loop asleep must not hold off profile B's first refusal. */
    @Test fun anotherOwnersLoopIsReplacedAndTheSameOwnersStays() {
        assertTrue("the same owner's live loop stays the only one", recheckKeepsLoop("owner|a", true, "owner|a"))
        assertFalse("another owner's first refusal starts its own loop", recheckKeepsLoop("owner|a", true, "owner|b"))
        assertFalse("a loop that ended is no loop", recheckKeepsLoop("owner|a", false, "owner|a"))
        assertFalse("none ran yet", recheckKeepsLoop(null, false, "owner|b"))

        val recheck = body("private fun recheckInitialChat(owner: Scope) {", "fun retryInitialChat(): Job =")
        assertTrue("the running loop is kept or replaced by its owner", recheck.contains(
            "if (recheckKeepsLoop(initialChatRecheckOwner, initialChatRecheck?.isActive == true, owner.key)) return"))
        assertTrue("and the loop it starts names its owner", recheck.contains("initialChatRecheckOwner = owner.key"))
    }

    /** A1: a kept attempt is never sent on a wire that drops its id, and the app's own ask stops asking there instead of once more every ten seconds. */
    @Test fun aKeptAttemptIsNeverSentOnAWireThatDropsItsId() {
        val create = body("private fun createNewChat(", "val response = if (attempt == null && again == null)")
        assertTrue("the page's own ask is held to the guard the replay already had", create.contains(
            "if ((replayKeptCreate || quiet && keptAttempt) && (!c.nativeSessionAuthority() || !current())) {"))
        assertTrue("and there it stops asking by itself, leaving the card and Retry standing", create.contains("if (quiet && keptAttempt && current()) initialChatGatewayDown = false"))
        val guard = create.indexOf("if (quiet && keptAttempt && current()) initialChatGatewayDown = false")
        assertTrue("and it stands before the ask may reach Hermes, so nothing is sent", guard in 1 until create.indexOf("run.sent = true"))
    }

    /** AUDIT 55: an ask that failed after he went to another profile says nothing about the page that stands now. */
    @Test fun aLateFailureTouchesOnlyItsOwnOwnersAsking() = assertTrue(vm.contains(
        "&& e !is CancellationException && current()) { initialChatGatewayDown = atTheDoor; if (atTheDoor) recheckInitialChat(owner) }"))
}
