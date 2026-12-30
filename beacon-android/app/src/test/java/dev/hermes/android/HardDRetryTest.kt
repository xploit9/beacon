package dev.hermes.android

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.HermesReach
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * hard-d round 2 (Beacon 1.2.10): the two reds round 1 diagnosed and did not fix run through one window — the reset an attempt makes before it
 * reconnects, and the decision that decides whether that reset clears the screen at all.
 *
 * The JVM unit tests cannot build a `BeaconViewModel` (no Robolectric in this project: `theFirstFrameReadsTheScopeThatSignedIn` in
 * `data/AccountCacheBoundaryTest` says so and pins the sites instead), so these loops pin the calls the attempt makes, in the order it makes
 * them, and assert the rules that are pure. The drawing they cannot see is measured on a device by
 * `ColdStaleChatDeviceTest.aRetryKeepsTheOpenPickerAndTheChatItShows`, which forces the failed attempt and the retry.
 */
class HardDRetryTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run from the Beacon app, Android project or repository root."
    }
    private val vm by lazy { File(module(), "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n") }

    private fun body(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = text.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return text.substring(start, end)
    }

    @Test fun slowSavedSignInWithReachableStatusKeepsTheForegroundRetry() = runBlocking {
        val origin = "https://slow-saved-sign-in.example"
        val authReads = java.util.concurrent.atomic.AtomicInteger()
        val client = BeaconClient(AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val json = when (request.url.encodedPath) {
                    "/api/status" -> """{"overall":"ok"}"""
                    "/api/auth/me" -> {
                        if (authReads.getAndIncrement() == 0) throw java.net.SocketTimeoutException("Saved sign-in timed out")
                        """{"user_id":"owner","provider":"oidc"}"""
                    }
                    else -> error("Unexpected request")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(json.toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            client.get("/api/status")
            val timeout = runCatching { client.bootstrap(catalog = listOf("default")) }.exceptionOrNull()
            assertTrue(timeout is java.net.SocketTimeoutException)
            assertFalse("The real client did not mark the origin out of reach", origin in HermesReach.origins.value)
            assertEquals("ok", client.get("/api/status").getString("overall"))

            // Android's ViewModel cannot be constructed on this JVM. Pin both exits that can drop this retry and
            // the background cancellation at the production sites, alongside the client failure that drives them.
            val attempt = body(vm, "private suspend fun connectOnScreen(", "fun reopenSetupWizard(")
            val retry = body(vm, "fun checkHermesReach(", "    init {")
            val lifecycle = body(vm, "fun foreground(active: Boolean)", "// steer-129 part 6: going away")
            assertTrue("The saved bootstrap timeout arms a retry independent of transport reach", attempt.contains("retryBootstrap ="))
            assertTrue("A pending bootstrap retry is enough when status remains reachable",
                retry.contains("fun retryNeeded() = origin in HermesReach.origins.value || coldBootstrapRetryPending()"))
            assertTrue("The existing delay can be entered with a pending bootstrap retry",
                at(retry, "while (foreground && signingOut?.isActive != true && origin == _ui.value.origin && retryNeeded())") <
                    at(retry, "reachRetryDelayForTest?.invoke() ?: delay(waitMs)"))
            assertTrue("The disconnected branch can connect after the delay only while still on screen",
                at(retry, "if (!current()) return@launch") < at(retry, "if (retryNeeded()") &&
                    retry.contains("fun current() = foreground &&"))
            assertTrue("Going off screen cancels the delay", lifecycle.contains("if (!active)") && lifecycle.contains("reachProbe?.cancel()"))
            assertTrue("Returning to screen re-arms a pending delay", lifecycle.contains("|| coldBootstrapRetryPending())) checkHermesReach(now = true)"))
            assertTrue("The endpoint can verify the saved sign-in at the next attempt", client.bootstrap(catalog = listOf("default")).length() > 0)
            assertEquals(2, authReads.get())
        } finally {
            client.closeNative()
            HermesReach.answered(origin)
        }
    }

    private fun at(text: String, needle: String): Int {
        val index = text.indexOf(needle)
        assertTrue("$needle is gone", index >= 0)
        return index
    }

    /**
     * H4: a retry lands while the person has the picker open (the fresh case's Reasoning step, and the reconnect probe that runs every few seconds
     * while Hermes is out of reach). The sheet belongs to the chat the attempt shows again, so the attempt's own reset keeps it open and keeps its
     * records, and the sheet asks again once the client is back — its data refreshes, the sheet stays.
     */
    @Test fun theAttemptKeepsTheSheetThePersonHasOpen() {
        val details = body(vm, "private fun clearDetails(", "fun loadChatApprovals")
        assertTrue("the reset can be told to keep the sheet", details.contains("private fun clearDetails(keepPicker: Boolean = false, keepForm: Boolean = false, keepUpload: (String) -> Boolean = { false })"))
        assertTrue("a kept sheet keeps the records it draws from", details.contains("if (keepPicker) it - \"profile-defaults\" else it - \"picker:reasoning\" - \"picker:approvals\" - \"profile-defaults\""))
        assertTrue("a reset that drops them closes the sheet", details.contains("if (!keepPicker) { _catalog.value = \"\";"))
        assertEquals("nothing else may close it behind that flag", 1, Regex("_catalog\\.value = \"\"").findAll(details).count())

        // The attempt: the sheet is taken before the reset and put back after it, so nothing between the two can leave it closed.
        val attempt = body(vm, "private suspend fun connectOnScreen(", "fun reopenSetupWizard(")
        val taken = at(attempt, "val openSheet = _catalog.value.takeIf { sheetSurvivesAttempt(it, initialAuth != null, replacedScreen) }")
        val records = at(attempt, "val sheetRecords = if (openSheet == null) emptyMap<String, JSONObject>() else _data.value.filterKeys { it.startsWith(\"picker:\") }")
        val cleared = at(attempt, "clearDetails(keepPicker = openSheet != null, keepForm = keepScreen) { offlineReopen && !replacedScreen }")
        val restored = at(attempt, "if (openSheet != null) { _data.update { it + sheetRecords }; _catalog.value = openSheet }")
        assertTrue("the records are taken before the projection is cleared", taken < records && records < at(attempt, "if (!keepScreen) clearRestoreProjection()"))
        assertTrue("the reset keeps them and takes nothing else", records < cleared && cleared < restored)

        // The refill: the kept sheet reads again after the client is published, and a refusal leaves it as it was with no notice of its own.
        val published = body(vm, "restorePhoneSettings(next)", "val previousSetupStep")
        assertTrue("the kept sheet asks again once the client is back", published.contains("if (openSheet != null && conversationRefusal() == null) openCatalog(openSheet)"))

        // The rule itself, pure: a retry (no new sign-in, no replaced screen) keeps the sheet; the other two close it with the screen.
        assertTrue("the rule the attempt asks", vm.contains("internal fun sheetSurvivesAttempt(openKind: String, newSignIn: Boolean, replacedScreen: Boolean): Boolean =\n    openKind.isNotBlank() && !newSignIn && !replacedScreen"))

        // The second teardown of the same chat's screen: binding the composer back keeps the sheet this chat opened, records and all.
        assertTrue("binding this chat's composer back keeps its sheet",
            vm.contains("sourceScope = scope; clearDetailsBehind(keepPicker = sameChat, keepForm = sameChat) { sameChat && (reopen || it in uploadsWithoutClient) }"))
    }

    /**
     * H6-B: a retry that lands while this sign-in's saved chat is still opening used to clear the projection — `chat=''`, and then a route that ended
     * on Chat prepared a new chat nobody asked for. The attempt now keeps the screen that chat's own selection owns, paints that chat's saved copy
     * under its own id (its selection was just cancelled), and never prepares or creates another.
     */
    @Test fun aRetryNeverDropsTheChatOnScreenOrStartsAnother() {
        assertTrue("a chat that is still opening counts as the screen this attempt keeps",
            vm.contains("val chatOpening = openChat != null && openChat.copy(session = \"\") == trustedCache && _chat.value.sessionId.isBlank()"))
        assertTrue("so the attempt keeps it rather than clearing it",
            vm.contains("else openChat.copy(session = \"\") == trustedCache && (openChat.session == _chat.value.sessionId || chatOpening)"))
        assertTrue("and the screen shows that chat's own saved copy, never the previous chat's rows under it",
            vm.contains("if (chatOpening) _chat.value = ChatState(sessionId = requireNotNull(openChat).session, status = \"Saved copy · reconnecting\", projectionReady = false)"))

        // The other half of the rule is structural and holds already: a new chat is only prepared when nothing is open, nothing is being selected,
        // and the chat was never made ready — the states the wipe used to leave behind.
        assertTrue("openInitialChat only creates with nothing open and nothing selecting",
            vm.contains("initialChatStep(awaitingReconnect, ui.connected, foreground, canComposeInitialChat(), ui.setupWizard && !ignoreSetupWizard, ui.newChatOpening,"))
        assertTrue("the prepare needs no open chat and no selection in flight",
            vm.contains("if (preparingInitialChat || !newChatNeedsPreparing(ui.authenticated, ui.tab, ui.initialChatReady && !restoreDraft, initialDraftOwner() == owner, selectionJob?.isActive == true)) return"))
        assertFalse("a chat on screen is not 'no conversation'", newChatNeedsPreparing(authenticated = true, tab = "Chat", ready = false, noConversation = false, selecting = false))
        assertFalse("a chat being selected is not 'no conversation' going spare", newChatNeedsPreparing(authenticated = true, tab = "Chat", ready = false, noConversation = false, selecting = true))
        assertFalse("a selection in flight is never asked for a second chat", newChatNeedsPreparing(authenticated = true, tab = "Chat", ready = false, noConversation = true, selecting = true))
        assertTrue("only a signed-in Chat route with nothing open prepares one", newChatNeedsPreparing(authenticated = true, tab = "Chat", ready = false, noConversation = true, selecting = false))
        assertEquals("a chat being opened is never created again", InitialChatStep.Wait,
            initialChatStep(unreachable = false, connected = true, foreground = true, composable = true, setupWizard = false, opening = false,
                failed = false, attemptPending = false, shellKept = false, selecting = true))
    }
}
