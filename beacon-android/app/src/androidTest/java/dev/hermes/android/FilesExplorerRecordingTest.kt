package dev.hermes.android

import android.os.Bundle
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.ui.*
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

internal data class Files477WindowOverride(val size: String?, val density: String?)

private fun files477Shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
    .executeShellCommand(command).use { FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

internal fun files477ReadWindow(): Files477WindowOverride {
    val size = Regex("""Override size:\s*(\d+x\d+)""").find(files477Shell("wm size"))?.groupValues?.get(1)
    val density = Regex("""Override density:\s*(\d+)""").find(files477Shell("wm density"))?.groupValues?.get(1)
    return Files477WindowOverride(size, density)
}

internal fun files477RestoreWindow(prior: Files477WindowOverride) {
    files477Shell(if (prior.size != null) "wm size ${prior.size}" else "wm size reset")
    files477Shell(if (prior.density != null) "wm density ${prior.density}" else "wm density reset")
    Thread.sleep(500)
}

/** The unfolded recordings run on the same emulator at the unfolded window size used by CallSceneRecordingTest. */
private class Files477WideWindowRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            if (InstrumentationRegistry.getArguments().getString("files477Wide") != "1") {
                base.evaluate()
                return
            }
            val prior = files477ReadWindow()
            files477Shell("wm size 2172x2352")
            files477Shell("wm density 480")
            Thread.sleep(900)
            try {
                base.evaluate()
            } finally {
                files477RestoreWindow(prior)
            }
        }
    }
}

/** Row 477 round 2 recordings and frame measurements over synthetic fixtures. Opt in with -e files477Record 1. */
class FilesExplorerRecordingTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(Files477WideWindowRule()).around(compose)

    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val args get() = InstrumentationRegistry.getArguments()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    private fun report(kind: String, value: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("files477", "$kind $value") })
    }

    private fun optIn(): Boolean {
        val wide = args.getString("files477Wide") == "1"
        val ok = args.getString("files477Record") == "1"
        assumeTrue("opt-in: -e files477Record 1", ok)
        return wide
    }

    /** For a recording made at both window sizes: the start of its name. */
    private fun anySize() = if (optIn()) "unfolded-" else ""

    private fun phoneOnly() {
        assumeTrue("phone recording: run without -e files477Wide 1", !optIn())
    }

    private fun wideOnly() {
        assumeTrue("unfolded recording: run with -e files477Wide 1", optIn())
    }

    private fun folder(name: String, path: String) = json("name" to name, "path" to path, "is_directory" to true, "mtime" to 1_798_012_800.5)

    private fun listing(path: String, parent: String?, entries: List<JSONObject>, root: String = "/root", canChange: Boolean = true): Pair<Int, JSONObject> =
        200 to json("path" to path, "parent" to (parent ?: JSONObject.NULL), "root" to root, "locked_root" to root,
            "can_change_path" to canChange, "entries" to JSONArray(entries))

    private fun at(vm: BeaconViewModel, path: String, host: FilesExplorerHost = FilesExplorerHost.Files): Boolean {
        val state = vm.filesExplorer(host, vm.pcScope()).value
        return state.pending == null && state.current?.resolvedPath == path
    }

    private fun await(timeout: Long = 20_000, condition: () -> Boolean) = compose.waitUntil(timeout, condition)

    private fun withFixture(
        startPath: String? = null,
        motion: String = "full",
        language: String = "en",
        rtl: Boolean = false,
        prepare: (NativeExperienceFixture) -> Unit = {},
        content: @Composable (BeaconViewModel) -> Unit,
        block: (BeaconViewModel, NativeExperienceFixture) -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        val priorAnimatorScale = shell("settings get global animator_duration_scale")
        val store = ViewModelStore()
        val fixture = NativeExperienceFixture("settings477-recording-${System.nanoTime()}")
        runBlocking { dev.hermes.android.data.HermesReach.answered(fixture.scope.origin) }
        val observedTier = AtomicReference<MotionTier?>()
        val expectedTier = when (motion) { "full" -> MotionTier.Full; "calm" -> MotionTier.Calm; else -> MotionTier.Still }
        prepare(fixture)
        runBlocking { app.auth.persist(fixture.client.auth) }
        fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
        lateinit var vm: BeaconViewModel
        try {
            shell("settings put global animator_duration_scale ${if (motion == "still") 0 else 1}")
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = fixture.scope.origin, profile = fixture.scope.profile, authenticated = true, owner = fixture.scope.owner,
                    connected = true, restoringSession = false, setupComplete = true, initialChatReady = true,
                    bootstrap = json("voice" to json("available" to false)),
                    sessions = fixture.sessions.keys.sorted().map { id -> fixture.snapshot(id).put("profile", fixture.scope.profile) },
                )
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Synthetic", raw = json("model" to "synthetic-model"))
                flow<Map<String, JSONObject>>(vm, "_data").value = emptyMap()
                if (startPath != null) vm.rememberPcFolder(startPath, fixture.scope)
            }
            compose.setContent {
                NativeLocalization(language) {
                    CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                        val settings = remember(motion) { JSONObject().put("animate_background", motion == "full") }
                        CompositionLocalProvider(LocalBeaconSettings provides settings) {
                            BeaconTheme(dark = true) {
                                MotionTierProvider(motionEnabled = motion != "still") {
                                    BeaconScene(Modifier.fillMaxSize()) {
                                        val tier = rememberMotionTier()
                                        SideEffect { observedTier.set(tier) }
                                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content(vm) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { observedTier.get() != null }
            assertEquals("$motion runs the tier its recording names", expectedTier, observedTier.get())
            compose.waitForIdle()
            block(vm, fixture)
        } finally {
            fixture.releaseFileList.countDown()
            fixture.releaseHistoryList.countDown()
            fixture.releaseReasoningOptions.countDown()
            fixture.releaseProjectDetail.countDown()
            fixture.releaseCreateAcknowledgement()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking {
                app.preferences.edit { prior[originKey]?.let { value -> it[originKey] = value } ?: it.remove(originKey) }
                app.auth.remove(fixture.scope.origin)
                dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
            }
            shell(if (priorAnimatorScale == "null" || priorAnimatorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $priorAnimatorScale")
        }
    }

    /** Real time: the Compose clock advances with the wall clock while the screen runs at the emulator's own frame rate. */
    private fun play(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000L
        var last = System.nanoTime()
        while (System.nanoTime() < end) {
            Thread.sleep(16)
            val now = System.nanoTime()
            compose.mainClock.advanceTimeBy(((now - last) / 1_000_000L).coerceAtLeast(1L))
            last = now
        }
    }

    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 25_000_000_000L
        while (!condition()) {
            assertTrue("recording scene did not settle within 25s", System.nanoTime() < deadline)
            play(16)
        }
    }

    private fun recording(name: String, block: () -> Unit) {
        val path = "/data/local/tmp/files477-$name.mp4"
        shell("rm -f $path")
        val recorder = Thread { runCatching { shell("screenrecord --bit-rate 4000000 --time-limit 30 $path") } }.apply {
            isDaemon = true
            start()
        }
        Thread.sleep(800)
        try {
            block()
        } finally {
            Thread.sleep(300)
            shell("pkill -2 screenrecord")
            recorder.join(5_000)
            val bytes = shell("stat -c %s $path").toLongOrNull() ?: 0L
            assertTrue("screenrecord saved $path ($bytes bytes)", bytes > 50_000)
            report("video=$path", "bytes=$bytes")
        }
    }

    /** One entry, in the list or as a tile. */
    private fun file(path: String) = hasTestTag("file-list:$path") or hasTestTag("file-grid:$path")
    private val entryRows = hasTestTag("files-list") or hasTestTag("files-grid")

    private fun tap(node: SemanticsMatcher) {
        until { compose.onAllNodes(node).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(node).onLast().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun backEvent(progress: Float) = BackEventCompat(0f, 400f, progress, BackEventCompat.EDGE_LEFT)

    private fun startBack() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.dispatchOnBackStarted(backEvent(0f)) }
    }

    private fun progressBack(progress: Float) {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.dispatchOnBackProgressed(backEvent(progress)) }
    }

    private fun commitBack() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    }

    private fun gestureBackTo(vm: BeaconViewModel, path: String, host: FilesExplorerHost = FilesExplorerHost.Files) {
        startBack()
        listOf(0.06f, 0.14f, 0.24f, 0.36f, 0.48f, 0.60f, 0.72f, 0.82f, 0.90f).forEach { progress ->
            progressBack(progress)
            play(24)
        }
        commitBack()
        until { at(vm, path, host) }
        play(650)
    }

    private fun threeFolders(motion: String, name: String) {
        val root = "/root"
        val a = "$root/A"
        val b = "$a/B"
        val c = "$b/C"
        withFixture(
            startPath = root,
            motion = motion,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, listOf(folder("B", b)), root)
                fixture.fileListings[b] = listing(b, a, listOf(folder("C", c)), root)
                fixture.fileListings[c] = listing(c, b, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _ ->
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            try {
                recording(name) {
                    play(600)
                    tap(file(a))
                    until { at(vm, a) && compose.onAllNodes(file(b)).fetchSemanticsNodes().isNotEmpty() }
                    play(950)
                    tap(file(b))
                    until { at(vm, b) && compose.onAllNodes(file(c)).fetchSemanticsNodes().isNotEmpty() }
                    play(950)
                    tap(file(c))
                    until { at(vm, c) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
                    play(950)
                    gestureBackTo(vm, b)
                    until { compose.onAllNodes(file(c)).fetchSemanticsNodes().isNotEmpty() }
                    play(550)
                    gestureBackTo(vm, a)
                    until { compose.onAllNodes(file(b)).fetchSemanticsNodes().isNotEmpty() }
                    play(550)
                    gestureBackTo(vm, root)
                    until { compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
                    play(750)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test(timeout = 180_000) fun phoneFullThreeFoldersAndBackRecords() {
        phoneOnly()
        threeFolders("full", "phone-full-folders")
    }

    @Test(timeout = 180_000) fun phoneStillThreeFoldersAndBackRecords() {
        phoneOnly()
        threeFolders("still", "phone-still-folders")
    }

    @Test(timeout = 180_000) fun unfoldedFullThreeFoldersAndBackRecords() {
        wideOnly()
        threeFolders("full", "unfolded-full-folders")
    }

    @Test(timeout = 180_000) fun unfoldedStillThreeFoldersAndBackRecords() {
        wideOnly()
        threeFolders("still", "unfolded-still-folders")
    }

    private val sixty = (0 until 60).map { index -> folder("Folder ${index.toString().padStart(2, '0')}", "/root/F$index") }

    private fun farDownBack(name: String, view: FileViewMode) {
        phoneOnly()
        val root = "/root"
        val target = "$root/F50"
        withFixture(
            startPath = root,
            motion = "full",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, sixty, root)
                fixture.fileListings[target] = listing(target, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _ ->
            await { at(vm, root) && compose.onAllNodes(entryRows).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { vm.updateFilesExplorer(FilesExplorerHost.Files, vm.pcScope()) { it.setPresentation(view) } }
            compose.waitForIdle()
            compose.onNode(entryRows).performScrollToIndex(50)
            compose.waitForIdle()
            compose.onNode(file(target)).assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            try {
                recording(name) {
                    play(800)
                    tap(file(target))
                    until { at(vm, target) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
                    play(1_000)
                    gestureBackTo(vm, root)
                    until { compose.onAllNodes(file(target)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onNode(file(target)).assertIsDisplayed()
                    play(1_200)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test(timeout = 180_000) fun farDownTileBackRecords() = farDownBack("far-down-back", FileViewMode.Grid)

    @Test(timeout = 180_000) fun farDownListRowBackRecords() = farDownBack("far-down-back-list", FileViewMode.List)

    @Test(timeout = 180_000) fun listToTilesAndBackRecords() {
        val size = anySize()
        val root = "/root"
        withFixture(
            startPath = root,
            motion = "full",
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, sixty, root) },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _ ->
            await { at(vm, root) && compose.onAllNodesWithTag("files-grid").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            try {
                recording("${size}list-to-tiles") {
                    play(700)
                    listOf("files-list", "files-grid", "files-list", "files-grid").forEach { next ->
                        // The narrow pane beside a file keeps this button in its menu.
                        if (size.isNotEmpty()) tap(hasTestTag("files-menu"))
                        tap(hasTestTag("files-view-toggle"))
                        until { compose.onAllNodesWithTag(next).fetchSemanticsNodes().isNotEmpty() }
                        play(1_100)
                    }
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    private val workspace = "C:/synthetic-workspace"

    @Test(timeout = 180_000) fun closingAFileRecords() {
        val size = anySize()
        val target = "$workspace/plan 30.txt"
        withFixture(
            startPath = workspace,
            prepare = { fixture -> (10 until 50).forEach { fixture.workspaceFiles["plan $it.txt"] = "Synthetic plan $it" } },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _ ->
            await { at(vm, workspace) && compose.onAllNodes(entryRows).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(entryRows).performScrollToNode(file(target))
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            try {
                recording("${size}close-file") {
                    repeat(2) {
                        play(800)
                        tap(file(target))
                        until { vm.editor.value.let { it.path == target && it.opened } }
                        play(900)
                        commitBack()
                        until { vm.editor.value.path.isBlank() && compose.onAllNodes(file(target)).fetchSemanticsNodes().isNotEmpty() }
                    }
                    play(1_000)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test(timeout = 180_000) fun openInFilesFromAProjectRecords() {
        val size = anySize()
        withFixture(
            startPath = workspace,
            content = { vm -> if (vm.ui.collectAsState().value.tab == "Spaces") SpacesScreen(vm) else NativeProjectsScreen(vm) },
        ) { vm, _ ->
            compose.runOnIdle { vm.tab("Spaces") }
            await { at(vm, workspace) && compose.onAllNodes(file("$workspace/research")).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(file("$workspace/research")).onFirst().performClick()
            await { at(vm, "$workspace/research") }
            compose.runOnIdle { vm.tab("Projects") }
            await { compose.onAllNodes(hasText("Travel") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(hasText("Travel") and hasClickAction()).onFirst().performClick()
            await { compose.onAllNodes(hasText("synthetic-workspace") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(hasText("synthetic-workspace") and hasClickAction()).onFirst().performSemanticsAction(SemanticsActions.OnClick)
            await { compose.onAllNodesWithText("Open in Files").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            try {
                recording("${size}project-folder") {
                    play(900)
                    tap(hasText("Open in Files") and hasClickAction())
                    until { vm.ui.value.tab == "Spaces" && at(vm, workspace) && compose.onAllNodes(file("$workspace/research")).fetchSemanticsNodes().isNotEmpty() }
                    play(1_200)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test(timeout = 180_000) fun tilesAtTwiceTheTextRecords() {
        val size = anySize()
        val root = "/root"
        val a = "$root/A"
        withFixture(
            startPath = root,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("Quarterly reports and drafts", a), folder("Travel", "$root/T"), folder("Work", "$root/W")), root)
                fixture.fileListings[a] = listing(a, root, listOf(folder("Inside", "$a/I")), root)
            },
            content = { vm -> CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) { SpacesScreen(vm) } },
        ) { vm, _ ->
            await { at(vm, root) && compose.onAllNodesWithTag("files-grid").fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            try {
                recording("${size}tiles-large-text") {
                    play(900)
                    tap(file(a))
                    until { at(vm, a) && compose.onAllNodes(file("$a/I")).fetchSemanticsNodes().isNotEmpty() }
                    play(900)
                    gestureBackTo(vm, root)
                    play(700)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test(timeout = 180_000) fun pickerOpensAFolderRecords() {
        phoneOnly()
        val root = "C:/synthetic-workspace"
        val research = "$root/research"
        withFixture(
            motion = "full",
            prepare = { fixture ->
                fixture.fileListings[""] = listing(root, null, listOf(folder("drafts", "$root/drafts"), folder("research", research), folder("travel", "$root/travel")), root)
                fixture.fileListings[research] = listing(research, root, listOf(folder("papers", "$research/papers")), root)
            },
            content = { vm -> PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = {}) },
        ) { vm, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            try {
                recording("picker-folder") {
                    play(700)
                    tap(file(research))
                    until { at(vm, research, FilesExplorerHost.Picker) && compose.onAllNodes(file("$research/papers")).fetchSemanticsNodes().isNotEmpty() }
                    play(1_000)
                    tap(hasTestTag("files-back"))
                    until { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
                    play(1_000)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test(timeout = 180_000) fun halfBackGestureRecords() {
        phoneOnly()
        val root = "/root"
        val a = "$root/A"
        withFixture(
            startPath = root,
            motion = "full",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _ ->
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            compose.mainClock.autoAdvance = false
            try {
                recording("half-back") {
                    play(700)
                    tap(file(a))
                    until { at(vm, a) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
                    play(900)
                    startBack()
                    listOf(0.10f, 0.25f, 0.40f, 0.50f).forEach { progress ->
                        progressBack(progress)
                        play(70)
                    }
                    play(1_200)
                    listOf(0.66f, 0.80f, 0.92f).forEach { progress ->
                        progressBack(progress)
                        play(50)
                    }
                    commitBack()
                    until { at(vm, root) }
                    until { compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
                    play(1_000)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test(timeout = 180_000) fun pickerWithKeyboardRecords() {
        phoneOnly()
        val root = "C:/synthetic-workspace"
        val research = "$root/research"
        withFixture(
            motion = "full",
            prepare = { fixture ->
                fixture.fileListings[""] = listing(root, null, listOf(folder("research", research)), root)
                fixture.fileListings[research] = listing(research, root, emptyList(), root)
            },
            content = { vm -> PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = {}) },
        ) { vm, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("files-menu").onLast().performClick()
            compose.onNodeWithTag("files-go-to-path").performClick()
            await { compose.onAllNodesWithTag("pc-folder-address").fetchSemanticsNodes().isNotEmpty() }
            var sheetDecor: View? = null
            Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.isRoot())
                .inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).check { view, missing ->
                    if (missing != null) throw missing
                    sheetDecor = view
                }
            compose.mainClock.autoAdvance = false
            try {
                recording("picker-keyboard") {
                    play(500)
                    compose.onNodeWithTag("pc-folder-address").performClick()
                    val decor = requireNotNull(sheetDecor)
                    val deadline = System.nanoTime() + 15_000_000_000L
                    var ime = false
                    while (!ime && System.nanoTime() < deadline) {
                        play(120)
                        ime = ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    }
                    assertTrue("the picker sheet shows the software keyboard", ime)
                    compose.onNodeWithTag("pc-folder-address").performTextReplacement("$root/research")
                    play(1_000)
                    val bottom = ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                    val keyboardTop = decor.height - bottom
                    assertTrue("Use this folder is above the keyboard",
                        compose.onNodeWithTag("project-folders-confirm").fetchSemanticsNode().boundsInWindow.bottom <= keyboardTop + 2)
                    compose.onNodeWithTag("pc-folder-address").assertIsDisplayed()
                    compose.onNodeWithTag("files-go-submit").assertIsDisplayed()
                    compose.onNodeWithText("Cancel").assertIsDisplayed()
                    compose.onNodeWithTag("project-folders-confirm").assertIsDisplayed()
                    compose.onNodeWithTag("files-places").assertDoesNotExist()
                    compose.onNodeWithTag("files-sort").assertDoesNotExist()
                    play(1_500)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test(timeout = 180_000) fun arabicRecords() {
        phoneOnly()
        val root = "/root"
        val a = "$root/A"
        val b = "$a/B"
        withFixture(
            startPath = root,
            motion = "full",
            language = "ar",
            rtl = true,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, listOf(folder("B", b)), root)
                fixture.fileListings[b] = listing(b, a, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _ ->
            await(15_000) {
                at(vm, root) && compose.onAllNodesWithText("الملفات").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.autoAdvance = false
            try {
                recording("arabic") {
                    play(700)
                    tap(file(a))
                    until { at(vm, a) && compose.onAllNodes(file(b)).fetchSemanticsNodes().isNotEmpty() }
                    play(950)
                    tap(file(b))
                    until { at(vm, b) && compose.onAllNodesWithText("هذا المجلد فارغ").fetchSemanticsNodes().isNotEmpty() }
                    play(950)
                    gestureBackTo(vm, a)
                    until { compose.onAllNodes(file(b)).fetchSemanticsNodes().isNotEmpty() }
                    play(650)
                    gestureBackTo(vm, root)
                    until { compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
                    play(1_000)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    private fun gfxSummary(raw: String): String {
        fun value(pattern: String) = Regex(pattern).find(raw)?.groupValues?.getOrNull(1)
        return json(
            "janky" to value("Janky frames: (\\d+)")?.toIntOrNull(),
            "janky_pct" to value("Janky frames: \\d+ \\(([\\d.]+)%\\)")?.toDoubleOrNull(),
            "total" to value("Total frames rendered: (\\d+)")?.toIntOrNull(),
            "p50" to value("50th percentile: (\\d+)ms")?.toIntOrNull(),
            "p90" to value("90th percentile: (\\d+)ms")?.toIntOrNull(),
            "p95" to value("95th percentile: (\\d+)ms")?.toIntOrNull(),
            "p99" to value("99th percentile: (\\d+)ms")?.toIntOrNull(),
            "missed_vsync" to value("Number Missed Vsync: (\\d+)")?.toIntOrNull(),
            "slow_ui" to value("Number Slow UI thread: (\\d+)")?.toIntOrNull(),
            "slow_draw" to value("Number Slow issue draw commands: (\\d+)")?.toIntOrNull(),
        ).toString()
    }

    @Test(timeout = 240_000) fun fiveThousandEntryFolderGfx() {
        phoneOnly()
        val root = "/root"
        val entries = (0 until 5_000).map { index ->
            folder("Folder ${index.toString().padStart(4, '0')}", "$root/F$index")
        }
        withFixture(
            startPath = root,
            motion = "full",
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, entries, root) },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _ ->
            await(30_000) { at(vm, root) && compose.onAllNodesWithText("Folder 0000").fetchSemanticsNodes().isNotEmpty() }
            for (view in listOf(FileViewMode.List, FileViewMode.Grid)) {
                compose.runOnIdle { vm.updateFilesExplorer(FilesExplorerHost.Files, vm.pcScope()) { it.setPresentation(view) } }
                compose.waitForIdle()
                Thread.sleep(1_000)
                shell("dumpsys gfxinfo ${app.packageName} reset")
                repeat(12) { step ->
                    compose.onNode(entryRows).performTouchInput {
                        if (step % 2 == 0) swipeUp(durationMillis = 260) else swipeDown(durationMillis = 260)
                    }
                    compose.waitForIdle()
                }
                val summary = gfxSummary(shell("dumpsys gfxinfo ${app.packageName}"))
                report("gfx", "5000 $view $summary")
                assertTrue("gfxinfo measured frames: $summary", summary.contains("\"total\":") && !summary.contains("\"total\":null"))
            }
        }
    }

}
