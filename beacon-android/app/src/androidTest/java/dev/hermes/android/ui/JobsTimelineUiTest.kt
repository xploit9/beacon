package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.preferences
import dev.hermes.android.core.Draft
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.changeBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant

/** Row 23: the jobs of all chats and schedules in the real History list, with synthetic work. Pictures land in the app's external files, `jobs`. */
class JobsTimelineUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val now = System.currentTimeMillis() / 1000
    private var language by mutableStateOf("en")
    private var fontScale by mutableStateOf(1f)
    private val build = "chat:default:build-chat"
    private val nightly = "schedule:default:nightly"
    private val request = "Build the release and tell me when it is ready."

    @Before fun prepare() = runBlocking<Unit> { app.readTranslations("ar") }

    private fun job(id: String, title: String, status: String, started: Long, ended: Long?, output: String = "") = json("id" to id, "title" to title, "status" to status,
        "started_at" to started, "ended_at" to ended, "seen_at" to now, "output" to output)

    /** A chat with four jobs, the latest one failed; a schedule with a script's run and an agent's run. */
    private fun seed(fixture: NativeExperienceFixture) {
        fixture.canonicalAuthority = true
        fixture.addListedChat("build-chat", "Release build", now - 600.0)
        fixture.sessions.getValue("build-chat").getJSONArray("messages").getJSONObject(0).put("text", request).put("content", request).put("timestamp", now - 7_205.6)
        fixture.addListedChat("nightly-run", "Morning digest", now - 14_000.0)
        fixture.jobs.clear()
        fixture.jobs["nightly"] = json("id" to "nightly", "name" to "Disk check", "state" to "scheduled", "enabled" to true, "schedule" to json("kind" to "interval", "minutes" to 720, "display" to "every 720m"),
            "schedule_display" to "every 720m", "deliver" to "local", "last_run_at" to Instant.ofEpochSecond(now - 13_900).toString())
        fixture.cronRuns["nightly"] = JSONArray(listOf(
            json("id" to "nightly-run", "title" to "Morning digest", "started_at" to now - 14_000.0, "ended_at" to now - 13_900.0, "end_reason" to "cron_complete"),
            json("id" to "cron_output:nightly:1", "title" to "FAILED \u00b7 disk", "started_at" to now - 57_000.0, "ended_at" to now - 57_000.0, "preview" to "Disk C is 96% full")))
        val chat = fixture.scope.copy(session = "build-chat")
        runBlocking {
            app.cache.delete(fixture.scope.copy(profile = "", session = ""), BACKGROUND_ACTIVITY_KIND)
            val store = BackgroundActivityStore(app.cache)
            for (job in listOf(job("process:p1", "gradlew assembleRelease", "Failed", now - 7_200, now - 5_400, "> Task :app:compile\nBUILD FAILED in 30m"),
                job("process:p2", "gradlew clean", "Completed", now - 20_000, now - 19_900, "BUILD SUCCESSFUL in 1m"),
                job("process:p3", "gradlew test", "Completed", now - 90_000, now - 88_000, "1204 tests, 0 failed"),
                job("process:p4", "gradlew lint", "Completed", now - 180_000, now - 179_000, "No issues found"))) store.addJob(chat, "Release build", job) { true }
            app.cache.changeBox(chat) { Draft(text = "Half a thought") }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun withJobs(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().also(::seed)
        val store = ViewModelStore()
        fun field(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }
        var made: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            compose.runOnUiThread { made = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            val vm = checkNotNull(made)
            compose.runOnIdle {
                field(vm, "originGeneration").set(vm, 100)
                field(vm, "client").set(vm, fixture.client)
                (field(vm, "_ui").get(vm) as MutableStateFlow<AppState>).value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = true, restoringSession = false, showSessions = true)
            }
            compose.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale), LocalPersistentNavigation provides true,
                    LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    NativeLocalization(language) { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
                        SessionList(vm, Modifier.fillMaxSize())
                    } } }
                }
            }
            awaitTag("history-folder:jobs")
            block(vm, fixture)
        } finally {
            runBlocking { app.cache.delete(fixture.scope.copy(profile = "", session = ""), BACKGROUND_ACTIVITY_KIND) }
            compose.runOnUiThread { made?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { shown(tag) }
    private fun picture(name: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // The first frame after a change is not always the drawn one: shoot, wait, shoot again and keep the second.
        repeat(2) { shot ->
            compose.waitForIdle()
            automation.waitForIdle(400, 4000)
            val bitmap = requireNotNull(automation.takeScreenshot()) { "No screenshot" }
            if (shot == 1) {
                val folder = File(requireNotNull(app.getExternalFilesDir(null)), "jobs").apply { mkdirs() }
                val wide = if (app.resources.configuration.smallestScreenWidthDp >= 600) "unfolded-" else ""
                File(folder, "$wide$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } else Thread.sleep(700)
            bitmap.recycle()
        }
    }

    /** Brings [tag] on screen in the one list that holds the drawer's rows. */
    private fun reach(tag: String) = compose.onNodeWithTag(tag).also { compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(tag)) }

    private fun openJobs() {
        compose.onNodeWithTag("history-folder:jobs").performScrollTo().performClick()
        compose.waitUntil(30_000) { shown("job-row:$build:process:p1") }
        compose.onNodeWithTag("history-folder:jobs").assertIsSelected()
    }
    private fun NativeExperienceFixture.prompts() = requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("text") }

    @Test fun theMessageBehindAJobIsSentOnceMoreAndTheDraftStays() = withJobs { vm, fixture ->
        openJobs()
        compose.onNodeWithTag("job-last-line:$build:process:p1", useUnmergedTree = true).assertTextContains("BUILD FAILED in 30m")
        compose.onNodeWithTag("job-row:$build:process:p1").assertTextContains("Failed")
        assertFalse("three rows, then Show all", shown("job-row:$build:process:p4"))
        assertFalse("the chats give way", shown("history-row:build-chat"))
        picture("closed")
        reach("job-lane-all:$build").performClick()
        reach("job-row:$build:process:p4")
        reach("job-row:$build:process:p1").performClick()
        compose.waitUntil(20_000) { shown("job-again:$build:process:p1") }
        compose.onNodeWithTag("job-message:$build:process:p1").assertTextContains(request)
        compose.onNodeWithTag("job-output:$build:process:p1").assertTextContains("BUILD FAILED in 30m", substring = true)
        picture("open")
        assertEquals("nothing goes before the tap", emptyList<String>(), fixture.prompts())
        // Two taps in one frame.
        compose.onNodeWithTag("job-again:$build:process:p1").performScrollTo()
        val tap = compose.onNodeWithTag("job-again:$build:process:p1").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action
        compose.runOnUiThread { tap?.invoke(); tap?.invoke() }
        compose.waitUntil(30_000) { fixture.prompts().isNotEmpty() }
        compose.waitUntil(20_000) { vm.authenticatedScope()?.session == "build-chat" }
        Thread.sleep(1_500)
        assertEquals(listOf(request), fixture.prompts())
        compose.waitUntil(10_000) { vm.composer.value.text == "Half a thought" }
    }

    @Test fun aScheduleRunsAgainOnceFromItsRow() = withJobs { _, fixture ->
        openJobs()
        val row = "$nightly:cron_output:nightly:1"
        compose.waitUntil(30_000) { runCatching { reach("job-row:$nightly:nightly-run") }.isSuccess }
        compose.waitUntil(20_000) { shown("job-last-line:$nightly:nightly-run") }
        reach("job-row:$row").assertTextContains("Disk C is 96% full").performClick()
        compose.waitUntil(10_000) { shown("job-again:$row") }
        assertFalse("a script's run made no chat", shown("job-chat:$row"))
        compose.onNodeWithTag("job-again:$row").performScrollTo()
        val tap = compose.onNodeWithTag("job-again:$row").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action
        compose.runOnUiThread { tap?.invoke(); tap?.invoke() }
        fun triggers() = fixture.requests.count { it.string("path") == "/api/cron/jobs/nightly/trigger" }
        compose.waitUntil(30_000) { triggers() > 0 }
        Thread.sleep(1_500)
        assertEquals(1, triggers())
    }

    private fun BeaconViewModel.askJobs(vararg profiles: String) = runBlocking { withContext(Dispatchers.Main) { readJobs(profiles.toList()) } }

    @Test fun anotherProfilesFailedReadSaysSoUntilHermesAnswers() = withJobs { vm, fixture ->
        fixture.jobs["work-check"] = json("id" to "work-check", "name" to "Work check", "profile" to "work", "state" to "scheduled", "enabled" to true,
            "schedule" to json("kind" to "interval", "minutes" to 720, "display" to "every 720m"), "last_run_at" to Instant.ofEpochSecond(now - 600).toString())
        fun failed() = vm.data.value["cron-history:work-check"]?.has("_error")
        fixture.cronRunsStatus = 503
        vm.askJobs("work")
        assertEquals(true, failed())
        fixture.cronRunsStatus = null
        vm.askJobs("work")
        assertEquals(false, failed())
    }

    @Test fun aSignOutUnderWayKeepsNothingMoreOfTheJobs() = withJobs { vm, fixture ->
        val chat = fixture.scope.copy(session = "build-chat")
        val store = BackgroundActivityStore(app.cache)
        val running = BackgroundActivityItem("process:run", "Background process", "gradlew run", "Running", startedAtSeconds = now - 60)
        runBlocking { store.write(chat, BackgroundActivitySnapshot(chat.key, now * 1000, BackgroundActivitySummary(processes = 1, items = listOf(running)))) { true } }
        fun statusAfterAsking(): String {
            vm.askJobs(fixture.scope.profile)
            return runBlocking { store.chats(fixture.scope) }.single().rows("jobs").single { it.string("id") == "process:run" }.string("status")
        }
        val signingOut = BeaconViewModel::class.java.getDeclaredField("signingOut").apply { isAccessible = true }
        compose.runOnUiThread { signingOut.set(vm, Job()) }
        assertEquals("Running", statusAfterAsking())
        compose.runOnUiThread { signingOut.set(vm, null) }
        assertEquals("No longer listed", statusAfterAsking())
    }

    @Test fun offlineKeepsTheJobsAndOffersNothingToSend() = withJobs { vm, _ ->
        openJobs()
        compose.waitUntil(30_000) { vm.data.value[JOBS_KEY]?.has("_loading") == false }
        @Suppress("UNCHECKED_CAST")
        val ui = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as MutableStateFlow<AppState>
        val client = BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }
        // Without its client too: a Hermes that still answers makes the app connected again.
        compose.runOnUiThread { client.set(vm, null); ui.value = ui.value.copy(connected = false) }
        reach("job-row:$build:process:p1").performClick()
        compose.waitUntil(10_000) { shown("job-output:$build:process:p1") }
        assertFalse(shown("job-again:$build:process:p1"))
    }

    @Test fun theListMirrorsInArabic() { language = "ar"; withJobs { _, _ -> openJobs(); picture("arabic") } }

    @Test fun theListFitsLargeText() { fontScale = 2f; withJobs { _, _ ->
        openJobs()
        reach("job-row:$build:process:p1").performClick()
        compose.waitUntil(20_000) { shown("job-again:$build:process:p1") }
        picture("x20")
    } }

    @Test fun theRunningNowHeadingOpensTheJobs() {
        var opened = 0
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { LazyColumn {
            runningNowItems(listOf(RunningNowEntry("chat:a", "A", 1)), onJobs = { opened++ }) { }
        } } } }
        compose.onNodeWithTag("history-running-now").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, opened)
    }
}
