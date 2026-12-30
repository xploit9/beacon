package dev.hermes.android.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativePhoneSettings
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.NativeSkillContent
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.parseNativeSkills
import dev.hermes.android.data.parseServerStatus
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.dataFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Settings batch S3, rows 372 onwards: the Skills and Memory pages as the owner sees them. */
class SettingsS3RowsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun render(content: @Composable () -> Unit) = compose.setContent {
        NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { content() } } }
    }

    private val refusalLine = "Hermes did not apply that change"
    private val waiting = json("rows" to JSONArray().put(json("id" to "w1", "subsystem" to "memory", "action" to "add",
        "summary" to "Synthetic change", "target" to "memory", "changes" to JSONArray().put(json("op" to "add", "old" to "", "new" to "Synthetic note")))))

    @Test fun aRefusedChangeKeepsItsCardWithoutHermesTechnicalReason() = withClientlessVm(compose) { vm ->
        val technical = "File 'references/old.md' not found in skill 'weekly'."
        val client = syntheticClient { path ->
            if (path.endsWith("/pending-changes/decision")) 200 to json("ok" to false, "message" to technical, "rows" to waiting.getJSONArray("rows")).toString()
            else NotFound
        }
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("settings-s3", scoped = true)
                vm.useClient(client)
                vm.dataFlow.value = mapOf("native-pending:${vm.ui.value.profile}" to waiting)
            }
            render { NativePhonePreferences(vm, "Memory") }
            compose.onNodeWithTag("waiting-apply:w1").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("waiting-refusal:w1").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(refusalLine).assertIsDisplayed()
            compose.onNodeWithText(technical).assertDoesNotExist()
            compose.onNodeWithTag("waiting-apply:w1").assertIsEnabled()
        } finally { compose.runOnIdle { vm.useClient(null) } }
    }

    @Test fun aChangeDecidedElsewhereLeavesOnlyItsReceipt() = withClientlessVm(compose) { vm ->
        val client = syntheticClient { path ->
            if (path.endsWith("/pending-changes/decision")) 404 to """{"detail":"That change is no longer waiting"}""" else NotFound
        }
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("settings-s3", scoped = true)
                vm.useClient(client)
                vm.dataFlow.value = mapOf("native-pending:${vm.ui.value.profile}" to waiting)
            }
            render { NativePhonePreferences(vm, "Memory") }
            compose.onNodeWithTag("waiting-apply:w1").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("waiting-refusal:w1").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("That change is no longer waiting").assertIsDisplayed()
            compose.onNodeWithTag("waiting-apply:w1").assertDoesNotExist()
            compose.onNodeWithTag("waiting-discard:w1").assertDoesNotExist()
        } finally { compose.runOnIdle { vm.useClient(null) } }
    }

    @Test fun aRefusalIsReallyShownAfterTheProfileChanges() = withClientlessVm(compose) { vm ->
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = syntheticClient { path ->
            if (path.endsWith("/pending-changes/decision")) {
                asked.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                200 to """{"ok":false,"message":"File 'references/old.md' not found in skill 'weekly'."}"""
            } else NotFound
        }
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("settings-s3", scoped = true)
                vm.useClient(client)
                vm.appFlow.update { it.copy(tab = "More", morePage = "Memory", setupComplete = true, setupWizard = false) }
                vm.dataFlow.value = mapOf("native-pending:${vm.ui.value.profile}" to waiting)
            }
            render { dev.hermes.android.BeaconRoot(vm) }
            compose.onNodeWithTag("waiting-apply:w1").performClick()
            assertTrue("Hermes is deciding the change", asked.await(8, TimeUnit.SECONDS))
            compose.runOnIdle {
                val newClient = syntheticClient(profile = "coder") { NotFound }
                vm.useClient(newClient)
                vm.appFlow.update { it.copy(profile = "coder", tab = "More", morePage = "Settings") }
            }
            release.countDown()
            val feedback = hasText(refusalLine) and hasAnyAncestor(hasTestTag("native-feedback"))
            compose.waitUntil(10_000) { compose.onAllNodes(feedback).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(feedback).assertIsDisplayed()
        } finally { release.countDown(); compose.runOnIdle { vm.useClient(null) } }
    }

    @Test fun aDialogKeepsAnUnseenWaitingRefusalForThePageThatReturns() = withClientlessVm(compose) { vm ->
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val dialog = androidx.compose.runtime.mutableStateOf(false)
        val client = syntheticClient { path ->
            if (!path.endsWith("/pending-changes/decision")) NotFound else {
                asked.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                200 to """{"ok":false,"message":"Synthetic refusal"}"""
            }
        }
        try {
            compose.runOnIdle {
                vm.openSyntheticChat("settings-s3", scoped = true)
                vm.useClient(client)
                vm.appFlow.update { it.copy(tab = "More", morePage = "Memory", setupComplete = true, setupWizard = false) }
                vm.dataFlow.value = mapOf("native-pending:${vm.ui.value.profile}" to waiting)
            }
            render {
                dev.hermes.android.BeaconRoot(vm)
                if (dialog.value) androidx.compose.ui.window.Dialog(onDismissRequest = { dialog.value = false }) {
                    androidx.compose.material3.Text("Separate window")
                }
            }
            compose.onNodeWithTag("waiting-apply:w1").performClick()
            assertTrue(asked.await(8, TimeUnit.SECONDS))
            compose.runOnIdle { vm.backFromSettings(); dialog.value = true }
            compose.onNodeWithText("Separate window").assertIsDisplayed()
            release.countDown()
            compose.waitUntil(10_000) { vm.waitingDecisions.value.values.any { it["w1"]?.refusal == refusalLine } }
            val feedback = hasText(refusalLine) and hasAnyAncestor(hasTestTag("native-feedback"))
            compose.onNode(feedback).assertDoesNotExist()
            compose.runOnIdle { dialog.value = false }
            compose.waitUntil(10_000) { compose.onAllNodes(feedback).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(feedback).assertIsDisplayed()
        } finally { release.countDown(); compose.runOnIdle { vm.useClient(null) } }
    }

    @Test fun theWaitingSkillCardNamesTheRemovedFileInSingleAndMixedBatches() {
        val changes = dev.hermes.android.data.parseWaitingChanges(org.json.JSONObject("""{"rows":[
            {"id":"one","subsystem":"skills","action":"batch","skill_review":{"count":1,"files":true,
                "names":["weekly/references/old.md"],"removals":["weekly/references/old.md"]}},
            {"id":"mixed","subsystem":"skills","action":"batch","skill_review":{"count":2,"files":true,
                "names":["weekly/references/new.md","weekly/references/older.md"],"removals":["weekly/references/older.md"]}}
        ]}"""))
        render { WaitingForYou(changes, emptyMap(), false, { _, _ -> }) }
        compose.onNodeWithText("To remove\nweekly/references/old.md").assertExists()
        compose.onNodeWithText("To remove\nweekly/references/older.md").assertExists()
        compose.onNodeWithText("weekly/references/new.md", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("To remove\nweekly/references/new.md").assertDoesNotExist()
    }

    @Test fun anIncompleteSkillPreviewExplainsWhyOnlyDiscardIsAvailable() {
        val changes = dev.hermes.android.data.parseWaitingChanges(org.json.JSONObject("""{"rows":[
            {"id":"7ab9c140","subsystem":"skills","action":"remove_file","name":"weekly","changes_incomplete":true,
                "skill_review":{"count":1,"files":true,"names":["weekly"],"removals":[]}}
        ]}"""))
        render { WaitingForYou(changes, emptyMap(), false, { _, _ -> }) }
        compose.onNodeWithText("Can't show this change. Review it on your computer.").assertExists()
        compose.onNodeWithTag("waiting-apply:7ab9c140").assertIsNotEnabled()
        compose.onNodeWithTag("waiting-discard:7ab9c140").assertIsEnabled()
    }

    private val notes = NativeMemoryDocument("memory", "Prefers quiet places", "r1", true, 2000)

    private val NotFound = 404 to """{"detail":"Not Found"}"""

    /** A signed-in client of the synthetic owner; [answer] gets each request's path. */
    private fun syntheticClient(profile: String = GapsOwner.profile, answer: (String) -> Pair<Int, String>) = BeaconClient(
        AuthContext(GapsOwner.origin, emptyList(), GapsOwner.owner, profile, backend = "hermes-dashboard", nativeProvider = "fixture"),
        null, persistContext = false, configureHttp = { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "gaps.example.com")
                val (code, body) = answer(request.url.encodedPath)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Synthetic").body(body.toResponseBody("application/json".toMediaType())).build()
            }
        },
    )

    // The page draws only once its editor is bound to an account. This Hermes does not answer until the case is over, so no read
    // of its own lands on the state the case seeds.
    private val over = CountDownLatch(1)
    @After fun releaseReads() = over.countDown()

    // These seed the editor and drive the real pages, whose signatures the older app shares, so each test also runs on it.
    @Suppress("UNCHECKED_CAST")
    private fun <T> BeaconViewModel.phoneState(field: String) =
        NativePhoneSettings::class.java.getDeclaredField(field).apply { isAccessible = true }.get(phoneSettings) as MutableStateFlow<T>

    private fun <T> page(vm: BeaconViewModel, name: String, field: String, state: T, language: String = "en"): MutableStateFlow<T> {
        compose.runOnIdle {
            vm.openSyntheticChat("settings-s3-page", scoped = true)
            vm.useClient(syntheticClient { over.await(30, TimeUnit.SECONDS); NotFound })
        }
        compose.setContent { NativeLocalization(language) { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { NativePhonePreferences(vm, name) } } } }
        compose.waitForIdle()
        val flow = vm.phoneState<T>(field)
        compose.runOnIdle { flow.value = state }
        compose.waitForIdle()
        return flow
    }

    /** One skill Hermes wrote two hours ago, as the plugin sends it. */
    private fun skillRow(name: String, provenance: String) = json(
        "name" to name, "description" to "Reads mail", "category" to "email", "enabled" to true, "essential" to false,
        "provenance" to provenance, "requirements" to JSONArray(), "changed" to "Check the label",
        "usage" to json("uses" to 12, "last_used_at" to Instant.now().minusSeconds(7200).toString(), "last_patched_at" to Instant.now().minusSeconds(7200).toString(),
            "created_by" to "agent", "locked" to true),
    )
    private fun skills(vararg names: String = arrayOf("mail"), provenance: String = "agent") =
        parseNativeSkills(json("items" to JSONArray().apply { names.forEach { put(skillRow(it, provenance)) } }))

    private fun toRow(name: String = "mail") = compose.onNodeWithTag("skills-page").performScrollToNode(hasTestTag("skill-row-$name"))
    private fun inRow(description: String) = compose.onNode(hasContentDescription(description) and hasAnyAncestor(hasTestTag("skill-row-mail")), useUnmergedTree = true)

    @Test fun aSkillRowSaysHowOftenAndHowLatelyAndThatItIsLocked() = withClientlessVm(compose) { vm ->
        page(vm, "Skills", "_skills", NativeSkillsState(profile = vm.ui.value.profile, skills = skills()))
        toRow()
        compose.onNodeWithText("Used 12× · ", substring = true, useUnmergedTree = true).assertExists()
        inRow("Locked").assertExists()
    }

    @Test fun aHubSkillWearsTheInstalledMark() = withClientlessVm(compose) { vm ->
        page(vm, "Skills", "_skills", NativeSkillsState(profile = vm.ui.value.profile, skills = skills(provenance = "hub")))
        toRow()
        inRow("Installed").assertExists()
    }

    @Test fun pinAndLockAreReadInThePhonesLanguage() = withClientlessVm(compose) { vm ->
        val skill = skills().single()
        page(vm, "Skills", "_skills", NativeSkillsState(profile = vm.ui.value.profile, skills = listOf(skill), selected = skill), language = "es")
        compose.onNodeWithTag("skills-page").performScrollToNode(hasTestTag("skill-keep"))
        compose.onNodeWithContentDescription("Fijar mail").assertExists()
        compose.onNodeWithContentDescription("Bloquear mail").assertExists()
    }

    @Test fun aSkillHermesJustChangedOpensAtTheChange() = withClientlessVm(compose) { vm ->
        val skill = skills().single()
        val text = "# Mail\n\nSign in first.\n\nCheck the label before filing."
        page(vm, "Skills", "_skills", NativeSkillsState(profile = vm.ui.value.profile, skills = listOf(skill), selected = skill, content = NativeSkillContent("mail", text)))
        compose.onNodeWithTag("skill-changed").assertIsDisplayed()
        compose.onNode(hasText("Check the label before filing.") and hasAnyAncestor(hasTestTag("skill-changed"))).assertExists()
    }

    /** 328: a skill Hermes writes while the page is up gets the learned moment; one already there does not. */
    @Test fun aSkillThatArrivesLiveGetsTheLearnedMoment() = withClientlessVm(compose) { vm ->
        val profile = vm.ui.value.profile
        val flow = page(vm, "Skills", "_skills", NativeSkillsState(profile = profile, skills = skills()))
        toRow()
        compose.onNodeWithTag("learned-moment").assertDoesNotExist()
        compose.runOnIdle { flow.value = NativeSkillsState(profile = profile, skills = skills("mail", "notes")) }
        toRow("notes")
        compose.onNodeWithTag("learned-moment").assertExists()
    }

    /** 328: the same for a note, and a note the page opened with stays quiet. */
    @Test fun aNoteThatArrivesLiveGetsTheLearnedMoment() = withClientlessVm(compose) { vm ->
        val flow = page(vm, "Memory", "_memory", NativeMemoryState("s", documents = listOf(notes)))
        compose.onNodeWithTag("memory-page").performScrollToNode(hasTestTag("memory-document"))
        compose.onNodeWithTag("learned-moment").assertDoesNotExist()
        compose.runOnIdle { flow.value = NativeMemoryState("s", documents = listOf(notes.copy(content = "Prefers quiet places\n§\nWorks from home"))) }
        compose.onNodeWithTag("learned-moment").assertExists()
    }

    /** 379: the other file is nearly full while its tab is closed; the page says so with the amount, and a tap opens it. */
    @Test fun aNearlyFullFileBehindItsTabSaysItsAmountAndOpens() = withClientlessVm(compose) { vm ->
        page(vm, "Memory", "_memory", NativeMemoryState("s", documents = listOf(notes, NativeMemoryDocument("user", "x".repeat(90), "r1", true, 100))))
        compose.onNodeWithText("90 / 100", substring = true).assertExists()
        compose.onNodeWithText("Almost full", substring = true).performClick()
        compose.onNodeWithTag("memory-tab-user").assertIsSelected()
    }

    /** 223: Hermes says how far its search index is while it rebuilds it. */
    @Test fun aSearchRebuildShowsHowFarItIs() {
        val status = json("version" to "1", "overall" to "ok", "fts_rebuild" to json("pending" to true, "total" to 10, "indexed" to 4, "percent" to 40))
        render { NativeServerSettings("Health", parseServerStatus(status), {}, {}, {}, {}) }
        compose.onNodeWithTag("server-settings").performScrollToNode(hasText("Search is catching up · 40%"))
        compose.onNodeWithText("Search is catching up · 40%").assertExists()
    }

    /** 223: a nearly full disk is marked in Settings, where the Server group is still folded. */
    @Test fun aNearlyFullDiskPutsADotInSettings() = withClientlessVm(compose) { vm ->
        render { MoreScreen(vm) }
        compose.waitForIdle()
        compose.runOnIdle { vm.phoneState<NativeServerState>("_server").value = parseServerStatus(json("overall" to "ok", "disk" to json("pressure" to "critical"))) }
        compose.onNodeWithTag("settings-overview").performScrollToNode(hasTestTag("settings-server-toggle"))
        compose.onNodeWithContentDescription("Disk · Very low", useUnmergedTree = true).assertExists()
    }

    /** A phone with no voice key: the row that asks for one is there on the first frame, so nothing below it moves. */
    @Test fun theMissingVoiceKeyRowIsThereOnTheFirstFrame() = withClientlessVm(compose) { vm ->
        VoiceKeyStore(ApplicationProvider.getApplicationContext<Context>()).let { store -> assumeFalse(store.hasKey(store.settings(vm.ui.value.profile).provider)) }
        compose.mainClock.autoAdvance = false
        try {
            render { MoreScreen(vm) }
            assertTrue("\"Add key\" arrives after the page", compose.onAllNodesWithText("Add key", substring = true).fetchSemanticsNodes().isNotEmpty())
        } finally { compose.mainClock.autoAdvance = true }
    }

    /** 390: while Hermes is being asked, the line carries its three dots. */
    @Test fun theConnectionLineRunsItsDotsOnACheck() = withClientlessVm(compose) { vm ->
        val answer = CountDownLatch(1)
        val client = syntheticClient { path -> if (path.endsWith("/api/status")) { answer.await(30, TimeUnit.SECONDS); 200 to "{}" } else NotFound }
        try {
            // The page measures only under a saved sign-in, as every real one is.
            runBlocking { vm.app.auth.persist(client.auth); client.markAuthPersisted(vm.app.auth.read(GapsOwner.origin).signInAdmission) }
            compose.runOnIdle {
                vm.openSyntheticChat("settings-s3-link", scoped = true)
                vm.useClient(client)
                vm.appFlow.update { it.copy(connected = true, morePage = "Connection") }
            }
            compose.mainClock.autoAdvance = false
            render { MoreScreen(vm) }
            repeat(5) { compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithTag("connection-link-dots", useUnmergedTree = true).assertExists()
        } finally {
            answer.countDown()
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { vm.useClient(null) }
            runBlocking { vm.app.auth.remove(GapsOwner.origin) }
        }
    }
}
