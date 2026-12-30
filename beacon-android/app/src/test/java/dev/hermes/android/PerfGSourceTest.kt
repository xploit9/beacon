package dev.hermes.android

import dev.hermes.android.ui.historyRowsLoading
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
    private val preload by lazy { source("src/main/java/dev/hermes/android/data/StartupPreload.kt") }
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
        val sharedWarm = body(preload, "internal suspend fun warmTranscriptData(", "/** A saved transcript older")
        assertTrue("the saved copy is snapshotted before the read", sharedWarm.contains("val before = app.cache.snapshot(scope, \"session\")"))
        assertTrue("the check and the write are one cache transaction", sharedWarm.contains("app.cache.edit { unchanged(before).also { if (it) write(scope, \"session\", value, updated = savedAt()) } }"))
        assertFalse("the warm never saves through writeSession, which puts every warmed chat in RecentTranscripts", sharedWarm.contains("writeSession("))
        assertTrue("only the warmed chat's own stale memory copy goes, so the chats just opened stay", sharedWarm.contains("app.cache.forgetRecentSession(scope)"))
        val batch = body(vm, "private fun warmListedTranscripts(", "internal fun pressChat(")
        assertTrue("four reads at once", batch.contains("WARM_CHAT_PARALLELISM"))
        assertTrue("its reads keep clients of their own", batch.contains("warmTranscript(active, owner, row.id, row.activityMs"))
        assertTrue("a press warms the chat under the finger", vm.contains("internal fun pressChat(row: JSONObject)"))
        assertTrue("not on Data Saver, where a scroll would pay for it", body(vm, "internal fun pressChat(", "private suspend fun paintSavedList(").contains("readWarmConditions(app).dataSaver"))
        val tap = body(vm, "internal fun selectSession(", "// A new chat takes these very words along")
        assertTrue("the tap waits for the press's read of the same chat", tap.contains("pressed?.await()"))
        assertTrue("and stops the press's read of another one", tap.contains("if (pressed == null) pressedWarm?.cancel()"))
        assertTrue("the History row reports the press", chat.contains("Modifier.pressReport { vm.pressChat(row) }"))
    }

    @Test fun theReturnPaintsTheSavedListThenReadsTheListAndTheChatAtOnce() {
        val back = body(vm, "if (active && _ui.value.authenticated) {", "private var backgroundKeep: Job? = null")
        val painted = back.indexOf("paintSavedList(generation)")
        assertTrue("the list the phone saved while away paints on the return", painted >= 0)
        assertTrue("before the chat's own saved copy", painted < back.indexOf("paintSavedChat(generation)"))
        assertTrue("and before any network read", painted < back.indexOf("recoverForeground()"))
        assertTrue("the list is read beside the open chat, not behind it", back.contains("recoverForeground(); drainOfflineOutbox(openQueue = false); prepareStartup()"))
        val start = body(vm, "private fun prepareStartup() {", "private fun prefetchPreviews(")
        assertTrue("the normal list is read at once and Archived keeps its two-minute rule",
            start.contains("refreshSessions(force = !sessionIndexArchived).also { startupIndex = it }"))
        val ends = body(vm, "private fun cancelStartup() {", "private fun prepareStartup() {")
        assertTrue("and never answered by a read it has just ended", ends.contains("++sessionIndexRequest") && ends.contains("indexFetchKey = \"\""))
    }

    @Test fun theBeaconTabPaintsBeforeItsHandleIsLookedUp() {
        val open = body(vm, "private fun openBeacon(beaconOpen: BeaconOpen?): Job {", "/** [whileOpening]: the chat on screen is already this profile's Beacon chat")
        val known = open.indexOf("val known = runCatching { readBeaconSession(owner) }")
        assertTrue("the saved handle is read first", known >= 0)
        assertTrue("and the composer flag is set from it", known < open.indexOf("beaconComposer = known.isNullOrBlank()"))
        assertTrue("the look-up runs behind the paint", known < open.indexOf("resolveBeacon(c, fixed)"))
        assertTrue("a resolved handle is saved as soon as it is known", open.contains("resolveBeacon(c, fixed)"))
        assertTrue("the composer gives way to the chat", open.contains("it.copy(beaconComposer = false)"))
        assertTrue("the tab draws the composer", chat.contains("val beaconComposerOnly = beacon && !ready && ui.beaconComposer"))
        assertTrue("and keeps the composer while the chat is looked up",
            chat.contains("if ((ready || beaconOpeningShown || keptBeaconChat || beaconComposerOnly) && !finding)"))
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

    @Test fun homeWaitsForAnAdmittedNormalAccountButNotItsDraft() {
        val page = AppState(launchRestore = true, restoringSession = true, showSessions = true,
            setupComplete = true, connected = true, owner = "synthetic-owner")
        assertTrue(page.restoringHome)
        assertTrue(page.copy(authenticated = true).restoringHome)
        listOf(page.copy(connected = false), page.copy(owner = ""), page.copy(setupComplete = false),
            page.copy(setupWizard = true), page.copy(signInLapsed = true), page.copy(botModeEnabled = true),
            page.copy(showSessions = false), page.copy(tab = "More"), page.copy(launchRestore = false),
            page.copy(restoringSession = false)).forEach { assertFalse(it.restoringHome) }
    }

    @Test fun iconHomePaintsBeforeTheTranscriptWithoutOpeningOtherRestoreGuards() {
        assertTrue("only the icon can bypass the restore logo", "iconHome && homeShown && ui.restoringHome" in activity)
        assertTrue("a covered chat still waits for the restore", "homeDrawn || openingVisible || ui.restoringSession" in activity)
        val restore = body(vm, "private suspend fun restoreCachedOwner(", "private suspend fun restoreCachedSelection(")
        val rows = restore.indexOf("sessions = savedRows")
        assertTrue("the Beacon card is identified with the first rows", "sessions = savedRows, assistantSessionId = card.orEmpty()" in restore)
        assertTrue("rows before screens", rows in 0 until restore.indexOf("cachedScreens(scope,"))
        assertTrue("rows before saved lists", rows < restore.indexOf("phoneSettings.prepareSavedLists("))
        val connect = body(vm, "private suspend fun connectOnScreen(", "fun reopenSetupWizard(")
        val mode = connect.indexOf("async { readBotMode(")
        assertTrue("mode lookup overlaps the second auth read", mode in 0 until connect.indexOf("app.auth.read(origin)"))
        assertTrue("a profile switch or sign-in replacement invalidates the speculative read",
            "startup.scope() == trustedCache" in connect && "startup.signInAdmission === auth.signInAdmission" in connect)
    }

    private val activity by lazy { source("src/main/java/dev/hermes/android/BeaconActivity.kt") }
    private val sidebar by lazy { source("src/main/java/dev/hermes/android/ui/SidebarNavigation.kt") }

    @Test fun modeFailureIsOptionalAndAnObsoleteReadIsNotAwaited() {
        val mode = body(vm, "private suspend fun readBotMode(", "private suspend fun restoreBotMode(")
        assertTrue("only cancellation escapes", "catch (e: CancellationException)" in mode && "catch (_: Exception) { null }" in mode)
        val connect = body(vm, "private suspend fun connectOnScreen(", "fun reopenSetupWizard(")
        assertTrue("check admission before awaiting the speculative result",
            connect.indexOf("startup.signInAdmission === auth.signInAdmission") in 0 until connect.indexOf("startupMode?.await()"))
    }

    @Test fun theOwedLaunchUsesTheRegularResumePath() {
        assertTrue("leaving before connect records the generation", "launchOwed = originGeneration" in body(vm, "fun stillStarting()", "fun clearMessage()"))
        assertTrue("only this launch can resume", "launchOwed == originGeneration" in body(vm, "fun foreground(active: Boolean)", "private var backgroundKeep"))
    }

    @Test fun aNewDestinationRevokesBothHomeAndItsSplashHold() {
        assertFalse("icon eligibility follows the current destination", "val iconHome = remember" in activity)
        assertTrue("an incoming destination cancels the preview", "if (asked()) vm?.takeLaunchDestination()" in activity)
    }

    @Test fun onlyTheLastHomeActionSurvivesAndBackCancelsIt() {
        val wait = body(vm, "internal fun afterHomeRestore(", "fun chooseProfile(")
        assertTrue("supersede before waiting", wait.indexOf("cancelHomeTap()") in 0 until wait.indexOf("ui.first"))
        assertTrue("Back can revoke the tap", "vm::cancelHomeTap" in activity)
    }

    @Test fun aLateDraftCannotRestoreOldRowsOrRaceThreadAndClear() {
        val restore = body(vm, "private suspend fun restoreCachedOwner(", "private suspend fun restoreCachedSelection(")
        assertTrue("the final update preserves edits", "sessions = restoredRows ?: it.sessions" in restore)
        assertTrue("new thread waits", "vm.afterHomeRestore" in body(chat, "fun NewThreadDialog(", "fun buildChatFindResult("))
        assertTrue("clear waits", "vm.afterHomeRestore" in body(chat, "uiText(\"Clear empty chats\")", "vm.clearEmptyChats("))
    }

    @Test fun aGoneProfileStaysInRestoreUntilItsReplacementPaints() {
        val change = body(vm, "if (next.scope.profile != gone)", "val beacon = readBeaconCache(next.scope)")
        assertTrue("hold the wizard", change.indexOf("restoringSession = true") in 0 until change.indexOf("clearRestoreProjection()"))
        assertTrue("release after paint", change.indexOf("restoringSession = false") > change.indexOf("restoreCachedOwner("))
    }

    @Test fun homeWaitsForAnAnsweredListBeforeSayingEmpty() {
        val waiting = AppState(connected = true, setupComplete = true, owner = "owner", showSessions = true)
        assertTrue(historyRowsLoading(waiting, answered = false))
        assertFalse(historyRowsLoading(waiting, answered = true))
        val reading = waiting.copy(restoringSession = false, historyLoading = true)
        assertTrue(historyRowsLoading(reading, answered = false))
        assertFalse(historyRowsLoading(reading, answered = true))
        assertTrue("Hermes has not confirmed the sign-in yet", historyRowsLoading(reading.copy(historyLoading = false), answered = false))
        val confirmed = reading.copy(historyLoading = false, bootstrap = org.json.JSONObject().put("owner", "owner"))
        assertFalse(historyRowsLoading(confirmed, answered = false))
        assertTrue(historyRowsLoading(confirmed.copy(historyLoading = true), answered = false))
    }

    @Test fun profileLoadingUsesAnExistingTranslation() {
        val catalog = org.json.JSONObject(source("src/main/assets/native-locales.json"))
        val languages = catalog.keys().asSequence().toList()
        assertTrue(languages.size == 16)
        languages.forEach { language ->
            val strings = catalog.getJSONObject(language)
            val word = strings.getString("loading...")
            assertTrue(language, word.isNotBlank() && dev.hermes.android.ui.translateUi(strings, "Loading\u2026", language) == word)
        }
        assertTrue("the pill uses the translated loading word", "if (profilesLoading) uiText(\"Loading" in sidebar)
    }

    @Test fun aSingleProfileReadAndNoIdleChildrenAtStartup() {
        assertFalse("the sidebar owns the read", "vm.ensureLoaded(\"navigation-profiles\"" in chat)
        val restore = body(vm, "private suspend fun restoreCachedOwner(", "private suspend fun restoreCachedSelection(")
        assertFalse("no jobs to return the card or null", "async { if (early)" in restore || "async { if (paintMode)" in restore)
    }

    @Test fun aFoldAlsoRestartsAnUnfinishedSetup() {
        val leaving = body(vm, "if (connectIsCold && connectJob?.isActive", "connectJob?.cancel()")
        val resume = body(vm, "if (active && launchOwed == originGeneration", "connect(_ui.value.origin)")
        assertTrue("a cancelled connect can resume from setup", "launchOwed = originGeneration" in leaving && "setupWizard" !in resume)
    }

    @Test fun onlyTheCurrentJobCanSettleItsRestore() {
        val connect = body(vm, "private inner class ScreenConnection(", "private suspend fun restoreScreen(")
        assertTrue("the prior start can finish before the next generation", "connectJob === currentCoroutineContext()[Job]" in connect.substringAfterLast("} finally {"))
    }

    @Test fun aFailedNoticeCanResumeTheInterruptedLaunch() {
        val push = body(vm, "fun handlePush(source:", "override fun onCleared()")
        assertTrue("capture before taking ownership", push.indexOf("val interrupted =") in 0 until push.indexOf("generation = ++originGeneration") &&
            "deferConnect(interrupted, null)" in push && "connectAfterPush = resume" in push)
        assertTrue("the old job can still be unwinding", "replace = connectIsCold" in body(vm, "private fun resumeLaunch(", "private var backgroundKeep"))
    }

    @Test fun anOffscreenFailureKeepsTheOwedLaunch() {
        val push = body(vm, "fun handlePush(source:", "override fun onCleared()")
        assertTrue("a refused offscreen connect stays owed", "launchOwed = originGeneration" in push)
        assertTrue("return consumes the same deferred admission", "connectAfterPush" in body(vm, "fun foreground(active: Boolean)", "private var backgroundKeep"))
    }

    @Test fun anotherNoticeInheritsTheCaptureBeforeEitherCanSuspend() {
        val push = body(vm, "fun handlePush(source:", "override fun onCleared()")
        assertTrue("the initial sign-in read can inherit a notice generation",
            "connectJob == null && launchOwed == originGeneration" in vm && "connectJob == null || connectIsCold && connectJob?.isActive == true" in push)
        assertTrue("reserve the interrupted start before yielding", push.indexOf("launchOwed = generation") in 0 until push.indexOf("deferConnect(interrupted, null)") &&
            "launchOwed == originGeneration" in push.substringBefore("generation = ++originGeneration"))
    }

    @Test fun signOutAndInstalledNoticesRetireTheInterruptedStart() {
        assertTrue("sign-out forgets the owed admission", "connectAfterPush = null" in body(vm, "fun logout(erase:", "fun toggleSessions("))
        val push = body(vm, "fun handlePush(source:", "override fun onCleared()")
        assertTrue("an installed client never resumes the other account", "launchOwed = null" in push)
    }

    @Test fun aMissingOfflineListStopsLoading() {
        assertFalse(historyRowsLoading(AppState(connected = false, restoringSession = false, historyLoading = true), answered = false))
    }

    @Test fun onlyTheRequestedListCanAnswerHome() {
        assertTrue("the drawer checks its own scope, view and filters", "vm.historyListKey(" in chat && "vm.shownListKey == listKey" in chat && "loading || answered" in chat)
    }

    @Test fun aDamagedIndexAndMissingCardLeaveStartupUsable() {
        val restore = body(vm, "private suspend fun restoreCachedOwner(", "private suspend fun restoreCachedSelection(")
        assertTrue("ignore an unreadable optional card", "app.cache.beaconChat(assistantScope(scope))" in vm)
        assertTrue("bad JSON cannot abandon the owner", "decodeSavedList(cached)" in restore &&
            "runCatching { JSONObject(it) }.getOrNull()" in body(vm, "private suspend fun decodeSavedList(", "private fun savedListRows("))
    }

    @Test fun allProfilesBadgesTranslateTheirLoadingWord() {
        assertTrue("a translated badge", "if (profileLoading) uiText(\"Loading" in chat)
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
