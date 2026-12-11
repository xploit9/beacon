package dev.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * perf-g (Beacon 1.2.10): where each of the lane's five rules sits in the code the taps run through. These pin the wiring the device
 * numbers cannot show on their own: that the warm hangs off the list the drawer already reads, that a return reads the list beside the
 * open chat instead of behind the 120 s skip, that the Beacon tab paints before its handle is looked up, and that a token refresh no longer
 * holds a request open by itself.
 */
class PerfGSourceTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private fun source(path: String) = File(module(), path).readText().replace("\r\n", "\n")
    private val vm by lazy { source("src/main/java/dev/hermes/android/BeaconViewModel.kt") }
    private val client by lazy { source("src/main/java/dev/hermes/android/data/BeaconClient.kt") }
    private val chat by lazy { source("src/main/java/dev/hermes/android/ui/ChatScreen.kt") }

    private fun body(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = text.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return text.substring(start, end)
    }

    @Test fun theWarmHangsOffBothListTicksAndNeverReadsTheOpenChat() {
        val listed = body(vm, "fun refreshSessions(", "private fun watchSessions(")
        assertTrue("the drawer's own list read warms behind it", listed.contains("warmListedTranscripts(active, rows)"))
        val quiet = body(vm, "private suspend fun refreshSessionsQuietly(", "private fun forgetUnarchivedElsewhere(")
        assertTrue("the quiet tick warms too", quiet.contains("warmListedTranscripts(active, rows)"))
        val warm = body(vm, "private suspend fun warmTranscript(", "private fun warmListedTranscripts(")
        assertTrue("never the chat on screen", warm.contains("sourceScope == scope"))
        assertTrue("only in the foreground, online and off a call", warm.contains("warmAllowed(foreground, _ui.value.connected, app.calls.state.value.active)"))
        assertTrue("a current copy is skipped", warm.contains("transcriptFresh("))
        assertTrue("the saved copy is snapshotted before the read", warm.contains("val before = app.cache.snapshot(scope, \"session\")"))
        assertTrue("the check and the write are one cache transaction", warm.contains("app.cache.edit { unchanged(before).also { if (it) write(scope, \"session\", value) } }"))
        assertFalse("the warm never saves through writeSession, which puts every warmed chat in RecentTranscripts", warm.contains("writeSession("))
        assertTrue("only the warmed chat's own stale memory copy goes, so the chats just opened stay", warm.contains("app.cache.forgetRecentSession(scope)"))
        val batch = body(vm, "private fun warmListedTranscripts(", "internal fun pressChat(")
        assertTrue("four reads at once", batch.contains("WARM_CHAT_PARALLELISM"))
        assertTrue("its reads keep clients of their own", batch.contains("warmTranscript(active, owner, row.id, row.activityMs"))
        assertTrue("a press warms the chat under the finger", vm.contains("internal fun pressChat(row: JSONObject)"))
        assertTrue("the History row reports the press", chat.contains("Modifier.pressReport { vm.pressChat(row) }"))
    }

    @Test fun theReturnPaintsTheSavedListThenReadsTheListAndTheChatAtOnce() {
        val back = body(vm, "if (active && _ui.value.authenticated) {", "private var backgroundKeep: Job? = null")
        val painted = back.indexOf("paintSavedList(generation)")
        assertTrue("the list the phone saved while away paints on the return", painted >= 0)
        assertTrue("before the chat's own saved copy", painted < back.indexOf("paintSavedChat(generation)"))
        assertTrue("and before any network read", painted < back.indexOf("recoverForeground()"))
        val reads = back.indexOf("refreshSessions(force = true)")
        assertTrue("the return re-reads the list itself, past the 120 s skip", reads >= 0)
        assertTrue("beside the open chat, not behind it", reads < back.indexOf("recoverForeground()"))
        assertTrue("the quiet tick is not made to wait on it", back.contains("prepareStartup()"))
    }

    @Test fun theBeaconTabPaintsBeforeItsHandleIsLookedUp() {
        val open = body(vm, "fun openBeacon(): Job {", "/** [whileOpening]: the chat on screen is already this profile's Beacon chat")
        val known = open.indexOf("val known = runCatching { readBeaconSession(owner) }")
        assertTrue("the saved handle is read first", known >= 0)
        assertTrue("and the composer flag is set from it", known < open.indexOf("beaconComposer = known.isNullOrBlank()"))
        assertTrue("the look-up runs behind the paint", known < open.indexOf("resolveBeacon(c, fixed)"))
        assertTrue("a resolved handle is saved as soon as it is known", open.contains("resolveBeacon(c, fixed)"))
        assertTrue("the composer gives way to the chat", open.contains("it.copy(beaconComposer = false)"))
        assertTrue("the tab draws the composer", chat.contains("val beaconComposerOnly = beacon && !ready && ui.beaconComposer"))
        assertTrue("and keeps the composer while the chat is looked up",
            chat.contains("if ((ready || beaconOpeningShown || keptWhileOpening || beaconComposerOnly) && !finding)"))
    }

    @Test fun aRequestRefreshesTheTokenAheadOfExpiryAndWaitsNoMoreThanItMust() {
        val request = body(client, "internal fun request(path: String", "internal suspend fun readLoopbackSessionToken(")
        assertTrue("the request path starts the ahead refresh", request.contains("refreshBearerAhead(bearer)"))
        val ahead = body(client, "private fun refreshBearerAhead(", "private fun persistRefreshedBearer(")
        assertFalse("the request itself never blocks on it", ahead.contains("runBlocking"))
        assertTrue("it only runs near the expiry", ahead.contains("bearerRefreshDue(bearer.expiresAt, System.currentTimeMillis())"))
        assertTrue("one at a time", ahead.contains("refreshingAhead.compareAndSet(false, true)"))
        val loopback = body(client, "val replacement = try {", "val retried = chain.proceed(")
        assertTrue("a waiting loopback request gives up to a retry", loopback.contains("withTimeoutOrNull(REFRESH_WAIT_MS)") && loopback.contains("throw SignInRefreshSlow()"))
        val bearer = body(client, "val refreshed = try {", "auth = auth.copy(bearer = refreshed.copy(profile = auth.profile)")
        assertTrue("a waiting bearer request gives up to a retry", bearer.contains("withTimeoutOrNull(REFRESH_WAIT_MS)") && bearer.contains("throw SignInRefreshSlow()"))
    }

    @Test fun aRetryKeepsTheSavedScreenAndACallTapDrawsItsOwnScreenFirst() {
        val connect = body(vm, "private fun connect(input: String, initialAuth: AuthContext?", "private suspend fun connectOnScreen(")
        assertTrue("a retry does not cover the saved screen with the launch logo",
            connect.contains("launchRestore = it.launchRestore && it.restoringSession && !it.authenticated"))
        val call = body(vm, "fun callBeacon() {", "fun retryCall(expectedId: String): Job")
        val early = call.indexOf("showAssistant(earlyProfile)")
        assertTrue("the call's screen draws at the tap", early >= 0)
        assertTrue("before the connection it waits for", early < call.indexOf("awaitCallConnection(_ui,"))
        assertTrue("and the later open does not start it twice", call.contains("!beaconDrawnEarly && !isBeaconConversation()"))
    }
}
