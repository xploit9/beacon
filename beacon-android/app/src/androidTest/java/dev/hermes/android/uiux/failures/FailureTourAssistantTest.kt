package dev.hermes.android.uiux.failures

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.hermes.android.agentphone.AGENT_PHONE_LOG_KIND
import dev.hermes.android.agentphone.AgentApprovals
import dev.hermes.android.agentphone.forgetAgentPhoneAccount
import dev.hermes.android.core.*
import dev.hermes.android.data.AGENT_PHONE_PATH
import dev.hermes.android.data.AGENT_PHONE_WENT_WRONG
import dev.hermes.android.data.VOICE_SETTINGS_PATH
import dev.hermes.android.ui.AGENT_PHONE_ROUTE
import dev.hermes.android.ui.modelCatalogLoaded
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Row 295, part 2 of 3: the Settings pages of the Assistant, Knowledge and Abilities sections. A case named with F<n> is red for that finding of
 * the row's report until the app is fixed.
 */
class FailureTourAssistantTest : FailureTour() {

    @Test fun profilesServerError() = tour { vm, fixture ->
        open(vm, "Profiles")
        val before = shown(vm, "Synthetic assistant")
        fixture.failOn(500, "/api/plugins/beacon/admin/bots")
        compose.runOnIdle { vm.phoneSettings.loadBots() }
        expect("profiles-500", before, "Hermes couldn't do that. Try again.", "Retry", kept = listOf("Synthetic assistant"))
    }

    @Test fun providersServerError() = tour { vm, fixture ->
        open(vm, "Providers & models")
        val before = shown(vm, "Configured provider")
        fixture.failOn(500, "/api/model/options")
        reopen(vm, "Providers & models")
        expect("providers-500", before, "Couldn't load providers", "Retry", kept = listOf("Configured provider"))
    }

    /** A refresh he taps says that it failed, on the page and in every picker over that list; the list stays, and Retry takes the line away. */
    @Test fun aModelRefreshHeAskedForSaysWhenItFails() = tour { vm, fixture ->
        open(vm, "Providers & models")
        shown(vm, "Configured provider")
        val key = "picker:models"
        assertEquals(true, compose.runOnIdle { modelCatalogLoaded(vm.data.value[key]) })
        fixture.failOn(500, "/api/model/options")
        compose.onNodeWithTag("providers-refresh-models").performClick()
        compose.waitUntil(15_000) { modelCatalogLoaded(vm.data.value[key]) == false }
        compose.onNodeWithText("Couldn't load providers").assertIsDisplayed()
        compose.onNodeWithText("Configured provider").assertExists()
        fixture.cue = null
        compose.onNodeWithText("Retry").performClick()
        compose.waitUntil(15_000) { modelCatalogLoaded(vm.data.value[key]) == true }
        compose.onNodeWithText("Couldn't load providers").assertDoesNotExist()
    }

    @Test fun aTappedRefreshAdoptsTheLiveReadAlreadyInFlight() = tour { vm, fixture ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val rejected = 500 to json("detail" to "Failed to list model options")
        fixture.liveModelCue = { entered.countDown(); check(release.await(20, TimeUnit.SECONDS)); rejected }
        try {
            open(vm, "Providers & models")
            shown(vm, "Configured provider")
            check(entered.await(10, TimeUnit.SECONDS))
            compose.onNodeWithTag("providers-refresh-models").performClick()
            release.countDown()
            compose.waitUntil(10_000) { modelCatalogLoaded(vm.data.value["picker:models"]) == false }
            compose.onNodeWithText("Couldn't load providers").assertIsDisplayed()
            assertEquals(1, liveModelReads(fixture))
        } finally { release.countDown() }
    }

    @Test fun assistantRetryGoesLiveAndAQuickRepaintDoesNotHideItsFailure() = tour { vm, fixture ->
        open(vm, "Providers & models")
        shown(vm, "Configured provider")
        fixture.liveModelCue = { 500 to json("detail" to "Failed to list model options") }
        compose.onNodeWithTag("providers-refresh-models").performClick()
        compose.waitUntil(15_000) { modelCatalogLoaded(vm.data.value["picker:models"]) == false }
        val before = liveModelReads(fixture)
        open(vm, "Assistant")
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("assistant-model").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("assistant-model").performScrollTo().performClick()
        compose.onNodeWithTag("assistant-model:retry").assertIsDisplayed()
        fixture.liveModelCue = null
        compose.onNodeWithTag("assistant-model:retry").performClick()
        compose.waitUntil(15_000) { modelCatalogLoaded(vm.data.value["picker:models"]) == true }
        assertEquals(before + 1, liveModelReads(fixture))
    }

    @Test fun refreshingSchedulesDoesNotAskForModelsButTheFormCanRetryThem() = tour { vm, fixture ->
        compose.runOnIdle { vm.tab("Tasks") }
        compose.waitUntil(15_000) { vm.data.value["crons"]?.has("jobs") == true }
        val models = fixture.requests.count { it.string("path") == "/api/model/options" }
        val schedules = fixture.requests.count { it.string("path") == "/api/cron/jobs" }
        compose.onNodeWithContentDescription("Refresh schedules").performClick()
        compose.waitUntil(15_000) { fixture.requests.count { it.string("path") == "/api/cron/jobs" } > schedules && "crons" !in vm.refreshing.value }
        assertEquals(models, fixture.requests.count { it.string("path") == "/api/model/options" })
        fixture.failOn(500, "/api/model/options")
        compose.runOnIdle { dev.hermes.android.ui.cronForm(vm, null, emptyList(), "UTC", {}, format = dev.hermes.android.tasks.ScheduleFormat(locale = java.util.Locale.US)) }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("schedule-model-retry").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("schedule-model-retry").performScrollTo().assertIsDisplayed()
        fixture.cue = null
        compose.onNodeWithTag("schedule-model-retry").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("schedule-model-retry").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun aFailedChatModelSearchDoesNotClaimNoMatches() = tour { vm, fixture ->
        compose.runOnIdle { vm.openCatalog("Model & provider") }
        compose.waitUntil(15_000) { modelCatalogLoaded(vm.data.value["picker:models"]) == true }
        fixture.failOn(500, "/api/model/options")
        compose.runOnIdle { vm.loadModelCatalog(refresh = true) }
        compose.waitUntil(15_000) { modelCatalogLoaded(vm.data.value["picker:models"]) == false }
        compose.onNodeWithTag("models-search").performTextInput("missing-synthetic-model")
        compose.onNodeWithText("Couldn't load models").assertIsDisplayed()
        compose.onNodeWithText("No matching models").assertDoesNotExist()
    }

    private fun liveModelReads(fixture: dev.hermes.android.NativeExperienceFixture): Int = fixture.requests.count {
        it.string("path") == "/api/model/options" && "refresh=true" in it.string("query").split('&')
    }

    /** An older plugin without the route. */
    @Test fun assistantWithAnOlderPlugin() = tour { vm, fixture ->
        open(vm, "Assistant")
        val before = shown(vm, "What needs you")
        fixture.failOn(404, "/api/plugins/beacon/mobile/proactive", detail = "Not Found")
        reopen(vm, "Assistant")
        expect("assistant-older-plugin", before, "Update Beacon on Hermes", "Update Beacon", kept = listOf("What needs you"))
    }

    /** F11. */
    @Test fun assistantServerError() = tour { vm, fixture ->
        open(vm, "Assistant")
        val before = shown(vm, "Sources")
        fixture.failOn(500, "/api/plugins/beacon/mobile/proactive")
        reopen(vm, "Assistant")
        expect("assistant-500", before, "Couldn't load What needs you. Try again.", "Retry", kept = listOf("Sources"))
    }

    /** The page's one read says which keys Hermes holds. Nothing was saved yet. F12. */
    @Test fun voiceAndCallsServerError() = tour { vm, fixture ->
        val before = seen(vm)
        fixture.failOn(500, VOICE_SETTINGS_PATH)
        open(vm, "Voice & calls")
        expect("voice-500", before, "Hermes couldn't do that. Try again.", "Retry", unclaimed = listOf("Add a key to call"))
    }

    /** With the last answer on the phone a failed read is silent. F12. */
    @Test fun voiceAndCallsServerErrorWithASavedAnswer() = tour { vm, fixture ->
        open(vm, "Voice & calls")
        compose.waitUntil(15_000) { vm.data.value["voice-settings"]?.has("providers") == true }
        val before = seen(vm)
        fixture.failOn(500, VOICE_SETTINGS_PATH)
        compose.runOnIdle { vm.load("voice-settings", VOICE_SETTINGS_PATH, quiet = true) }
        compose.waitUntil(15_000) { vm.data.value["voice-settings"]?.has("_error") == true }
        expect("voice-500-saved", before, null, null)
    }

    /** The agent phone's rows in the activity list are the one thing read from Hermes, and they were read before: silent. F13. */
    @Test fun phoneAccessServerError() = phoneAccess("phone-access-500",
        200 to json("activity" to JSONArray().put(json("at" to System.currentTimeMillis() / 1000.0, "app" to "Maps", "action" to "open", "seq" to 1))), null, null)

    /** The same with nothing read before, as with a plugin that had no such list yet. F13. */
    @Test fun phoneAccessServerErrorWithNothingSaved() =
        phoneAccess("phone-access-500-first", 404 to json("detail" to "Not Found"), "Hermes couldn't do that. Try again.", "Retry")

    private fun phoneAccess(name: String, first: Pair<Int, JSONObject>, line: String?, action: String?) = tour { vm, fixture ->
        // That read goes through the approvals link, which builds its own client unless a test gives it one.
        AgentApprovals.testLink = AgentApprovals.linkFor(fixture.client)
        try {
            val path = "$AGENT_PHONE_PATH/activity"
            fixture.cue = { asked -> first.takeIf { asked == path } }
            // The rows are kept for the process and in the cache, so a case before this one may have left some.
            val link = checkNotNull(AgentApprovals.testLink)
            runBlocking { forgetAgentPhoneAccount(vm.app, fixture.client.scope); link.scope?.let { vm.app.cache.delete(it, AGENT_PHONE_LOG_KIND) } }
            open(vm, "Phone access")
            val before = shownTag(vm, "phone-access")
            fixture.failOn(500, path)
            reopen(vm, "Phone access")
            expect(name, before, line, action, keptTags = listOf("phone-access"))
        } finally { AgentApprovals.testLink = null }
    }

    /** The first read fails: nothing was saved yet. */
    @Test fun agentPhoneServerError() = tour { vm, fixture ->
        val before = seen(vm)
        fixture.failOn(500, AGENT_PHONE_PATH)
        open(vm, AGENT_PHONE_ROUTE)
        expect("agent-phone-500", before, AGENT_PHONE_WENT_WRONG, "Try again")
    }

    /** An older plugin without the route. F7. */
    @Test fun skillsWithAnOlderPlugin() = tour { vm, fixture ->
        open(vm, "Skills")
        val before = shown(vm, "travel")
        fixture.failOn(404, "/api/plugins/beacon/mobile/skills", detail = "Not Found")
        tap("Refresh skills")
        expect("skills-older-plugin", before, "Update the Beacon plugin for this.", "Update", kept = listOf("travel"), unclaimed = listOf("No hub skills"))
    }

    /** F8. */
    @Test fun memoryServerError() = tour { vm, fixture ->
        open(vm, "Memory")
        val before = shown(vm, "Prefers quiet places")
        fixture.failOn(500, "/api/memory")
        tap("Refresh memory")
        expect("memory-500", before, "Hermes couldn't do that. Try again.", "Retry", kept = listOf("Prefers quiet places"))
    }

    /** The first read fails: nothing was saved yet. */
    @Test fun learningServerError() = tour { vm, fixture ->
        val before = seen(vm)
        fixture.failOn(500, "/api/learning/graph")
        open(vm, "Learning")
        expect("learning-500", before, "Hermes couldn't do that. Try again.", "Retry")
    }

    @Test fun toolsGatewayError() = tour { vm, fixture ->
        open(vm, "Tools & commands")
        val before = shown(vm, "Web research")
        fixture.failOn(502, "/api/tools/toolsets")
        tap("Refresh tools")
        expect("tools-502", before, "Couldn't refresh", "Retry", kept = listOf("Web research"))
    }

    @Test fun mcpServersGatewayError() = tour { vm, fixture ->
        open(vm, "MCP servers")
        val before = shown(vm, "fixture_mcp")
        fixture.failOn(503, "/api/mcp/servers")
        tap("Refresh MCP servers")
        expect("mcp-503", before, "Couldn't refresh", "Retry", kept = listOf("fixture_mcp"))
    }

    @Test fun approvalsGatewayError() = tour { vm, fixture ->
        open(vm, "Approvals")
        val before = shownTag(vm, "profile-approval-manual")
        fixture.failOn(504, "config.get")
        reopen(vm, "Approvals")
        expect("approvals-504", before, "Couldn't load approvals", "Retry", keptTags = listOf("profile-approval-manual"), unclaimed = listOf("No profiles"))
    }
}
