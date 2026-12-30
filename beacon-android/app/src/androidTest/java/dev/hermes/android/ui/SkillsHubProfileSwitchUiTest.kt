package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.AppState
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.SkillHubEntry
import dev.hermes.android.data.skillHubUpdatesKey
import dev.hermes.android.uiux.gaps.withClientlessVm
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The Skills hub belongs to one Settings client: switching profile must not show the previous profile's query or preview. */
class SkillsHubProfileSwitchUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    /** Its own account for every case: a list another case saved seconds ago is fresh to the app, so it is shown and not asked for again. */
    private val owner = "owner-${System.nanoTime()}"

    @Test fun backWhileAPreviewIsOnTheWireKeepsTheCatalogueClosed() = withClientlessVm(compose) { vm ->
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val release = java.util.concurrent.CountDownLatch(1)
        val client = hubClient("work", requests) { path -> when (path) {
            "/api/skills/hub/sources" -> 200 to json("featured" to JSONArray().put(
                json("name" to "git-open", "identifier" to "official/git-open", "source" to "official")))
            "/api/skills/hub/preview" -> {
                check(release.await(20, java.util.concurrent.TimeUnit.SECONDS))
                200 to json("name" to "git-open", "identifier" to "official/git-open", "skill_md" to "# Fixture")
            }
            else -> 200 to json("updates" to JSONArray())
        } }
        try {
            compose.runOnIdle {
                field(vm, "client", client)
                flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(authenticated = true, connected = true)
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = true) { NativeSkillsHub(vm, "work", renderInstructions = { Text(it) }) } }
            }
            compose.waitUntil(10_000) { vm.skillHub.state.value.featured.isNotEmpty() }
            compose.onNodeWithTag("skills-hub-open").performClick()
            compose.onNodeWithTag("skills-hub-item:official/git-open").performClick()
            compose.waitUntil(10_000) { requests.any { it.startsWith("GET /api/skills/hub/preview") } }
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithTag("skills-hub-open").assertExists()
            release.countDown()
            compose.waitUntil(10_000) { vm.skillHub.busy.value.isBlank() }
            compose.onNodeWithTag("skills-hub-open").assertExists()
            compose.onAllNodesWithTag("skills-hub-preview").assertCountEquals(0)
        } finally {
            release.countDown()
            client.closeNative()
        }
    }

    @Test fun emptyIndexBrowsesOfficialSkillsUnderTheirSourceName() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.storeData("skills-hub:sources:default", json("featured" to JSONArray(), "sources" to JSONArray().put(json("id" to "official", "label" to "Official catalog"))))
            vm.storeData("skills-hub:official:default", json("skills" to JSONArray().put(json("name" to "git-open", "source" to "official", "identifier" to "official/git-open"))))
        }
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) { NativeSkillsHub(vm, "default", renderInstructions = { Text(it) }) } }
        }
        compose.onNodeWithTag("skills-hub-open").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("git-open").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Browse").assertExists()
        compose.onNodeWithText("git-open").assertExists()
        compose.onNodeWithText("Official catalog").assertExists()
    }

    /**
     * 132: The preview is the app's to explain, so a revoked skill's 409 shows Hermes' own sentence without its heading; an install
     * Hermes fails, and an install action that ends badly, show the app's own short line instead and keep the row.
     */
    @Test fun aPreviewInstallsAndUpdatesThroughHermesAndARefusalSaysWhy() {
        // Out of touch mode (a key an earlier case typed) Android gives the searched box its focus and keyboard back, and that keyboard takes the Back below.
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        var installFailure: Pair<Int, JSONObject>? = null
        var previewRefusal: String? = null
        var actionExit = 0
        val client = hubClient("work", requests) { path ->
            when {
                path == "/api/skills/hub/sources" -> 200 to json("featured" to JSONArray(), "sources" to JSONArray().put(json("id" to "official", "label" to "Official catalog")))
                path == "/api/skills/hub/updates" -> 200 to json("updates" to JSONArray().put(json("name" to "git-open", "source" to "official", "identifier" to "official/git-open")))
                path == "/api/skills/hub/official" -> 200 to json("skills" to JSONArray().put(json("name" to "git-open", "source" to "official", "identifier" to "official/git-open")))
                // As hermes_cli/web_routers/skills.py:307: a listed skill is refused at the preview, with 409 and its own sentence.
                path == "/api/skills/hub/preview" -> previewRefusal?.let { 409 to json("detail" to it) } ?: (200 to json(
                    "name" to "git-open", "identifier" to "official/git-open", "source" to "official",
                    "description" to "Opens a repository",
                    "skill_md" to "# Git open\nRuns a command in the chat's folder.",
                    "files" to JSONArray().put("SKILL.md"),
                ))
                // As skills.py:95-104: an install that fails answers 500 with "Failed to install skill: <exception>".
                path == "/api/skills/hub/install" -> installFailure ?: (200 to json("ok" to true, "name" to "skills-install-git-open-1a2b3c4d", "pid" to 7))
                path == "/api/skills/hub/update" -> 200 to json("ok" to true, "name" to "skills-update", "pid" to 8)
                path.startsWith("/api/actions/") -> 200 to json(
                    "name" to path.removePrefix("/api/actions/").removeSuffix("/status"),
                    "pid" to if (path.contains("update")) 8 else 7, "running" to false, "exit_code" to actionExit,
                )
                else -> 200 to JSONObject()
            }
        }
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            lateinit var vm: BeaconViewModel
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.waitUntil(5_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            compose.runOnIdle {
                field(vm, "client", client)
                flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(authenticated = true, connected = true)
                vm.storeData(skillHubUpdatesKey("work"), json("updates" to JSONArray().put(json("name" to "git-open", "source" to "official", "identifier" to "official/git-open"))))
            }
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            NativeSkillsHub(vm, "work", renderInstructions = { Text(it) })
                        }
                    }
                }
            }
            compose.waitUntil(20_000) { vm.skillHub.binding.value.profile == "work" && vm.skillHub.binding.value.client === client }
            // The page is about the skills already here: the catalogue is one row until it is asked for, a waiting update is not.
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-update").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("skills-hub-list").assertCountEquals(0)
            compose.onNodeWithTag("skills-hub-open").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-item:official/git-open").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("skills-hub-item:official/git-open").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-preview-body", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("# Git open\nRuns a command in the chat's folder.").assertExists()
            // Back closes the preview first, then the catalogue with what was typed there.
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-preview-body", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("skills-hub-search").performTextInput("git")
            // Typed words nobody searched for yet say nothing about the catalogue; the keyboard's own key searches.
            compose.onNodeWithText("No matching skills").assertDoesNotExist()
            compose.onNodeWithTag("skills-hub-item:official/git-open").assertExists()
            compose.onNodeWithTag("skills-hub-search").performImeAction()
            compose.waitUntil(20_000) { compose.onAllNodesWithText("No matching skills").fetchSemanticsNodes().isNotEmpty() }
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            compose.waitForIdle()
            androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-open").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("", vm.skillHub.state.value.query)
            compose.onNodeWithTag("skills-hub-open").performClick()
            compose.onNodeWithTag("skills-hub-item:official/git-open").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-preview-body", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-update").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("skills-hub-update").performClick()
            compose.waitUntil(20_000) { requests.any { it.startsWith("POST /api/skills/hub/update") } }
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-error").fetchSemanticsNodes().isEmpty() }

            // Hermes' own sentence about an exception is not the owner's line: the app says its own, short one.
            installFailure = 500 to json("detail" to "Failed to install skill: PermissionError: [Errno 13] Permission denied: '/synthetic/skills'")
            compose.onNodeWithTag("skills-hub-install").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Couldn't install skill").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("skills-hub-error").assertCountEquals(1)
            compose.onAllNodes(hasText("Failed to install skill", substring = true)).assertCountEquals(0)
            compose.onNodeWithText("Install").assertExists()

            // An install action that ends with a failing exit is the same line, not a silence.
            compose.waitUntil(20_000) { vm.skillHub.busy.value.isBlank() }
            installFailure = null
            actionExit = 1
            val installs = { requests.count { it.startsWith("POST /api/skills/hub/install") } }
            val before = installs()
            compose.onNodeWithTag("skills-hub-install").performClick()
            compose.waitUntil(20_000) { installs() == before + 1 && requests.any { it.startsWith("GET /api/actions/skills-install-git-open-1a2b3c4d/status") } }
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Couldn't install skill").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("skills-hub-error").assertCountEquals(1)
            compose.onNodeWithText("Install").assertExists()

            // A listed skill is refused at the preview, and there Hermes' reason is the answer: its heading is the app's to drop, not its words.
            compose.waitUntil(20_000) { vm.skillHub.busy.value.isBlank() }
            previewRefusal = "'official/git-open' is on the revoked skills list: the publisher withdrew it (listed 2024-05-01). --force and --yes do not override this."
            compose.onNodeWithTag("skills-hub-item:official/git-open").performClick()
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText("the publisher withdrew it (listed 2024-05-01). --force and --yes do not override this.")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onAllNodes(hasText("is on the revoked skills list", substring = true)).assertCountEquals(0)
            previewRefusal = null

            compose.waitUntil(20_000) { vm.skillHub.busy.value.isBlank() }
            actionExit = 0
            compose.onNodeWithTag("skills-hub-install").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Installed").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(
                "Install must send the skill's own identifier",
                requests.any { it.startsWith("POST /api/skills/hub/install") && it.replace("\\/", "/").contains("\"identifier\":\"official/git-open\"") },
            )
        } finally {
            compose.runOnUiThread { store.clear(); client.closeNative() }
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    /** Row 549: an installed hub skill has Remove in its sheet, asks first, sends {name, profile} and turns back to Install once Hermes says so. */
    @Test fun removingAnInstalledHubSkillAsksThenShowsInstall() {
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val action = "skills-uninstall-git-open-1a2b3c4d"
        val refusal = "'git-open' is not a hub-installed skill (may be a builtin)"
        val refuse = java.util.concurrent.atomic.AtomicBoolean(true)
        var removed = false
        val statusGate = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
        val client = hubClient("work", requests) { path ->
            when {
                path == "/api/skills/hub/sources" -> 200 to json(
                    "featured" to JSONArray().put(json("name" to "Git Open", "source" to "official", "identifier" to "official/git-open")),
                    "installed" to (if (removed) json() else json("official/git-open" to json("name" to "git-open"))),
                    "sources" to JSONArray().put(json("id" to "official", "label" to "Official catalog")),
                )
                path == "/api/skills/hub/updates" -> 200 to json("updates" to JSONArray())
                path == "/api/skills/hub/official" -> 200 to json("skills" to JSONArray())
                path == "/api/skills/hub/preview" -> 200 to json(
                    "name" to "Git Open", "identifier" to "official/git-open", "source" to "official",
                    "description" to "Opens a repository", "skill_md" to "# Git open\nRuns a command in the chat's folder.",
                    "files" to JSONArray().put("SKILL.md"),
                )
                path == "/api/skills/hub/uninstall" -> if (refuse.get()) 409 to json("detail" to refusal) else {
                    200 to json("ok" to true, "name" to action, "pid" to 9)
                }
                path.startsWith("/api/actions/") -> {
                    statusGate.get()?.let { check(it.await(20, java.util.concurrent.TimeUnit.SECONDS)) }
                    removed = true
                    200 to json("name" to path.removePrefix("/api/actions/").removeSuffix("/status"), "pid" to 9, "running" to false, "exit_code" to 0)
                }
                else -> 200 to JSONObject()
            }
        }
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            lateinit var vm: BeaconViewModel
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.waitUntil(5_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            compose.runOnIdle {
                field(vm, "client", client)
                flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(authenticated = true, connected = true)
            }
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            NativeSkillsHub(vm, "work", renderInstructions = { Text(it) })
                        }
                    }
                }
            }
            compose.waitUntil(20_000) { vm.skillHub.binding.value.profile == "work" && vm.skillHub.binding.value.client === client }
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-open").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("skills-hub-open").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-item:official/git-open").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("skills-hub-item:official/git-open").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("skills-hub-remove").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("skills-hub-install").assertTextContains("Installed")
            compose.onNodeWithTag("skills-hub-remove").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Remove this skill?").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Words added to this skill by hand are lost.").assertExists()
            compose.onNodeWithTag("skills-hub-remove-confirm").performClick()
            compose.waitUntil(20_000) { requests.count { it.startsWith("POST /api/skills/hub/uninstall") } == 1 }
            compose.waitUntil(20_000) { vm.skillHub.busy.value.isBlank() }
            compose.waitUntil(20_000) { compose.onAllNodesWithText(refusal).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("skills-hub-remove").assertExists()
            // B5: the catalogue refusal stands under its Remove row and is announced there, not at the top panel.
            compose.onNodeWithTag("skills-hub-remove-error").assertExists()
            compose.onAllNodesWithTag("skills-hub-error").assertCountEquals(0)
            assertTrue(
                "Remove must send the skill's name and profile",
                requests.any {
                    it.startsWith("POST /api/skills/hub/uninstall") && it.replace("\\/", "/").contains("\"name\":\"git-open\"") &&
                        it.contains("\"profile\":\"work\"")
                },
            )

            refuse.set(false)
            val gate = java.util.concurrent.CountDownLatch(1)
            statusGate.set(gate)
            compose.onNodeWithTag("skills-hub-remove").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Remove this skill?").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("skills-hub-remove-confirm").performClick()
            compose.waitUntil(20_000) { requests.count { it.startsWith("POST /api/skills/hub/uninstall") } == 2 }
            compose.waitUntil(20_000) { requests.any { it.startsWith("GET /api/actions/$action/status") } }
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Removing").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("skills-hub-remove").assertIsNotEnabled().assertTextContains("Removing")
            compose.onNodeWithTag("skills-hub-remove").performClick()
            compose.onAllNodesWithText("Remove this skill?").assertCountEquals(0)
            assertEquals(2, requests.count { it.startsWith("POST /api/skills/hub/uninstall") })
            gate.countDown()
            statusGate.set(null)
            compose.waitUntil(20_000) { vm.skillHub.busy.value.isBlank() }
            compose.waitUntil(20_000) { compose.onAllNodesWithText("Install").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Install").assertExists()
            compose.onAllNodesWithTag("skills-hub-remove").assertCountEquals(0)
        } finally {
            statusGate.get()?.countDown()
            compose.runOnUiThread { store.clear(); client.closeNative() }
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    /** One hub client whose answer is picked per path, so one test can refuse an install and then accept it. */
    private fun hubClient(profile: String, requests: MutableList<String>, answer: (String) -> Pair<Int, JSONObject>): BeaconClient = BeaconClient(
        AuthContext("https://skills-hub-fixture.example", emptyList(), owner = owner, profile = profile, nativeProvider = "basic"),
        null,
    ) { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val body = request.body?.let { okio.Buffer().also(it::writeTo).readUtf8() }.orEmpty()
            requests += "${request.method} $path $body".trim()
            val (code, payload) = answer(path)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                .body(payload.toString().toResponseBody("application/json".toMediaType())).build()
        }
    }

    private fun fixtureClient(profile: String, answer: (String) -> JSONObject): BeaconClient = BeaconClient(
        AuthContext("https://skills-hub-fixture.example", emptyList(), owner = owner, profile = profile, nativeProvider = "basic"),
        null,
    ) { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val payload = answer(request.url.encodedPath)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(payload.toString().toResponseBody("application/json".toMediaType())).build()
        }
    }

    @Test fun anotherProfilesPreviewAndQueryAreAbsentOnTheFirstComposition() {
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        val work = fixtureClient("work") { path ->
            when (path) {
                "/api/skills/hub/preview" -> json(
                    "name" to "work-only-skill",
                    "identifier" to "work/only",
                    "source" to "official",
                    "skill_md" to "# Work only",
                    "files" to JSONArray().put("SKILL.md"),
                )
                else -> error("Unexpected request $path")
            }
        }
        val home = fixtureClient("home") { path -> error("Unexpected request $path") }
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            lateinit var vm: BeaconViewModel
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.waitUntil(5_000) { vm.ui.value.origin.isBlank() && !vm.ui.value.restoringSession }
            val profile = mutableStateOf("work")
            compose.runOnIdle {
                field(vm, "client", work)
                vm.skillHub.open("work")
                vm.skillHub.query("work-only-query")
                vm.skillHub.preview(SkillHubEntry("work-only-skill", "", "official", "work/only", false))
            }
            compose.waitUntil(5_000) { vm.skillHub.state.value.preview?.name == "work-only-skill" }
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                            NativeSkillsHub(vm, profile.value, renderInstructions = { Text(it) })
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { vm.skillHub.binding.value.profile == "work" && vm.skillHub.binding.value.client === work }
            compose.onNodeWithTag("skills-hub-preview").assertExists()
            compose.onNodeWithText("work-only-skill").assertExists()
            compose.onNodeWithTag("skills-hub-search").assertTextContains("work-only-query")

            val priorAuto = compose.mainClock.autoAdvance
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnUiThread {
                    field(vm, "client", home)
                    profile.value = "home"
                }
                compose.mainClock.advanceTimeByFrame()
                compose.onNodeWithTag("skills-hub-preview").assertDoesNotExist()
                compose.onNodeWithText("work-only-skill").assertDoesNotExist()
                compose.onNodeWithText("work-only-query").assertDoesNotExist()
            } finally {
                compose.mainClock.autoAdvance = priorAuto
            }
            compose.waitUntil(5_000) { vm.skillHub.binding.value.profile == "home" }
            compose.onNodeWithTag("skills-hub-preview").assertDoesNotExist()
            compose.onNodeWithText("work-only-skill").assertDoesNotExist()
            assertEquals("", vm.skillHub.state.value.query)
            assertEquals(null, vm.skillHub.state.value.preview)
        } finally {
            compose.runOnUiThread { store.clear(); work.closeNative(); home.closeNative() }
            runBlocking { app.preferences.updateData { prior } }
        }
    }
}
