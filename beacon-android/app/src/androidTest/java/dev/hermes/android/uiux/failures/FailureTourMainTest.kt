package dev.hermes.android.uiux.failures

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.AppState
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.ReachNetwork
import dev.hermes.android.voice.CALL_HERMES_NO_ANSWER
import dev.hermes.android.voice.CallController
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val CANNOT_REACH = "Can't reach Hermes · check your connection"

/**
 * Row 295, part 1 of 3: chat, History, Schedules, Kanban, Files, Projects, Bots, Vault and the call button. A case named with F<n> is red for that
 * finding of the row's report until the app is fixed.
 */
class FailureTourMainTest : FailureTour() {

    /** 404: the open chat was deleted on Hermes while words were waiting in it. F3. */
    @Test fun chatDeletedOnHermes() = tour { vm, fixture ->
        select(vm, "chat-b")
        compose.runOnIdle { vm.composer(TextFieldValue("Keep these words")) }
        val before = shown(vm, "Reading list")
        select(vm, "chat-a")
        fixture.unsavedRows += "chat-b"
        compose.runOnIdle { vm.selectSession("chat-b") }
        expect("chat-deleted-404", before, "Chat unavailable · draft kept", "Move to a new chat")
        assertEquals("Keep these words", vm.composer.value.text)
    }

    /** The phone has no internet and a message is sent. */
    @Test fun chatSendWithNoInternet() = tour { vm, fixture ->
        val before = shown(vm, "Travel planning")
        fixture.refuseConnection = true
        compose.runOnIdle {
            flow<ReachNetwork>(vm, "_reachNetwork").value = ReachNetwork()
            HermesReach.failed(fixture.scope.origin, java.net.UnknownHostException("Synthetic lookup failure"))
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
            vm.composer(TextFieldValue("Keep these words"))
            vm.send()
        }
        // "Offline" under the assistant's name is its status, as "Writing…" is.
        expect("chat-send-no-internet", before, "No internet · showing saved chats", "Reconnect", kept = listOf("Keep these words", "Travel planning"), notSentences = setOf("Offline"))
    }

    /** 401, the refresh refused too. */
    @Test fun chatSignInRefused() = tour(savedSignIn = true) { vm, fixture ->
        compose.runOnIdle { vm.composer(TextFieldValue("Keep these words")) }
        val before = shown(vm, "Travel planning")
        fixture.webappRefusesSignIn = true
        compose.runOnIdle { vm.refreshSessions() }
        expect("chat-sign-in-401", before, "Signed out · showing saved chats", "Sign in", kept = listOf("Travel planning"), waitMs = 30_000, notSentences = setOf("Offline"))
        assertEquals("Keep these words", vm.composer.value.text)
    }

    /** An answer over 20 s: Hermes is only slow, so nothing is said and the saved list stays. */
    @Test fun historySlowerThanTwentySeconds() = tour { vm, fixture ->
        compose.runOnIdle { vm.toggleSessions(true) }
        val before = shown(vm, "Reading list")
        fixture.sessionListDelayMs = 25_000L
        compose.runOnIdle { vm.refreshSessions() }
        Thread.sleep(22_000)
        expect("history-slow", before, null, null, kept = listOf("Reading list"))
    }

    /** 500 on the chat list. F4. */
    @Test fun historyServerError() = tour { vm, fixture ->
        compose.runOnIdle { vm.toggleSessions(true) }
        val before = shown(vm, "Reading list")
        fixture.failOn(500, "/api/sessions")
        compose.runOnIdle { vm.refreshSessions() }
        expect("history-500", before, "Hermes couldn't do that. Try again.", "Retry", kept = listOf("Reading list"))
    }

    /** 429. F1, F5. */
    @Test fun schedulesBusy() = tour { vm, fixture ->
        compose.runOnIdle { vm.tab("Cron") }
        val before = shown(vm, "Morning summary")
        fixture.failOn(429, "/api/cron/jobs")
        tap("Refresh schedules")
        expect("schedules-429", before, "Hermes is busy. Wait a moment and try again.", "Retry", kept = listOf("Morning summary"))
    }

    /** Hermes unreachable with the schedules on screen: the app's bar says it, the page does not say it again. S5. */
    @Test fun schedulesUnreachable() = tour { vm, fixture ->
        compose.runOnIdle { vm.tab("Cron") }
        val before = shown(vm, "Morning summary")
        fixture.refuseConnection = true
        tap("Refresh schedules")
        expect("schedules-unreachable", before, CANNOT_REACH, "Retry", kept = listOf("Morning summary"))
    }

    /** Hermes unreachable and nothing saved: the page says only that it couldn't load, under the bar's one Retry, and reads by itself when the line is back. S5. */
    @Test fun schedulesUnreachableWithNothingSaved() = tour { vm, fixture ->
        fixture.refuseConnection = true
        HermesReach.failed(fixture.scope.origin, java.net.UnknownHostException("Synthetic lookup failure"))
        forget(vm, "crons")
        compose.runOnIdle { vm.tab("Cron") }
        assertTrue(find(hasText(CANNOT_REACH), 15_000))
        compose.waitUntil(15_000) { vm.data.value["crons"]?.has("_error") == true }
        val page = seen(vm)
        shoot("schedules-unreachable-nothing-saved")
        assertEquals("one Retry, the bar's", 1, page.actions.count { it == "Retry" })
        assertTrue("the page still says it has nothing to show", "Couldn't load" in page.texts)
        fixture.refuseConnection = false
        HermesReach.answered(fixture.scope.origin)
        assertTrue("read again without a tap", find(hasText("Morning summary"), 15_000))
    }

    /** Hermes unreachable during a search: it never looked, so nothing says that no chat matches. S4. */
    @Test fun historySearchUnreachable() = tour { vm, fixture ->
        compose.runOnIdle { vm.toggleSessions(true) }
        shown(vm, "Reading list")
        fixture.refuseConnection = true
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.onNodeWithTag("history-search").performTextReplacement("zebra")
        compose.waitUntil(20_000) { vm.ui.value.query == "zebra" && !vm.ui.value.historyLoading }
        val texts = seen(vm).texts
        // A dark keyboard would cover the part of the picture its look is read from.
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        shoot("history-search-unreachable")
        assertTrue("claimed without an answer", "No matching chats" !in texts)
        // Beside the list on a wide screen the bar has the button; over a phone's screen the row has it.
        assertTrue("the list says it was not read", find(hasTestTag("history-retry") or hasText("Couldn't load"), 5_000))
    }

    /** Hermes unreachable. F2. */
    @Test fun kanbanUnreachable() = tour { vm, fixture ->
        compose.runOnIdle { vm.tab("Kanban") }
        val before = shown(vm, "Review travel options")
        fixture.refuseConnection = true
        tap("Refresh board")
        expect("kanban-unreachable", before, CANNOT_REACH, "Retry", kept = listOf("Review travel options"))
    }

    /** 403 on the folder. */
    @Test fun filesForbidden() = tour { vm, fixture ->
        compose.runOnIdle { vm.tab("Spaces") }
        val before = shown(vm, "notes.md")
        fixture.failOn(403, "/api/files")
        // A narrow screen keeps Refresh in the folder's menu.
        if (runCatching { tap("Refresh files") }.isFailure) {
            compose.onNodeWithTag("files-menu").performClick()
            compose.onNodeWithTag("files-refresh").performClick()
        }
        expect("files-403", before, "You don't have access to this folder.", "Home", kept = listOf("notes.md"))
    }

    /** 502. F6. */
    @Test fun projectsGatewayError() = tour { vm, fixture ->
        compose.runOnIdle { vm.tab("Projects") }
        val before = shown(vm, "Travel")
        fixture.failOn(502, "projects.list", "projects.tree")
        compose.runOnIdle { vm.loadNativeProjects(force = true) }
        expect("projects-502", before, "Hermes is reconnecting. Try again in a moment.", "Retry", kept = listOf("Travel"))
    }

    /** 409 on the roster. */
    @Test fun botsConflict() = tour { vm, fixture ->
        open(vm, "Bots")
        val before = shown(vm, "coder")
        fixture.failOn(409, "/api/plugins/beacon/mobile/bot-mode")
        compose.runOnIdle { vm.botMode.refresh() }
        expect("bots-409", before, "This item changed. Refresh and try again.", "Retry", kept = listOf("coder"))
    }

    /** Hermes' own vault refusal (5095). */
    @Test fun vaultRefused() = tour { vm, fixture ->
        fixture.seedVaultLogin("default", "Synthetic mailbox", "https://mail.invalid", "owner${'@'}example.invalid")
        open(vm, "Vault")
        val before = shown(vm, "Synthetic mailbox")
        fixture.failOn(5095, "vault.list")
        tap("Refresh")
        expect("vault-refused", before, "Vault unavailable", "Retry", kept = listOf("Synthetic mailbox"))
    }

    /** The call button's failed start. The call keeps its own connection, so its state is set as the failed start leaves it, not cued on the fixture. */
    @Suppress("UNCHECKED_CAST")
    @Test fun callDidNotStart() = tour { vm, fixture ->
        val calls = CallController::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>
        val prior = calls.value
        val before = shown(vm, "Travel planning")
        try {
            compose.runOnIdle {
                calls.value = CallState(active = false, callId = "row-295", conversationScope = fixture.scope.session("chat-a"), failureReason = CALL_HERMES_NO_ANSWER)
            }
            expect("call-no-answer", before, CALL_HERMES_NO_ANSWER, "Call again")
        } finally { compose.runOnUiThread { calls.value = prior } }
    }
}
