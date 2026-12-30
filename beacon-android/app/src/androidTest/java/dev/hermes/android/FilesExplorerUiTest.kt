package dev.hermes.android

import dev.hermes.android.uiux.gaps.withClientlessVm
import dev.hermes.android.uiux.gaps.showPage
import dev.hermes.android.uiux.gaps.openSyntheticScreens
import dev.hermes.android.uiux.gaps.GapsOwner
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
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
import dev.hermes.android.voice.hapticsEnabled
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Row 477 P2/P3: shared browser, scene navigation, haptics, picker and states on synthetic data. */
class FilesExplorerUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private var reapplyContent: (() -> Unit)? = null

    @Test fun pdfInFilesShowsItsLabelAndGlyph() {
        val root = "/root"
        val path = "$root/synthetic.pdf"
        withFixture(startPath = root, prepare = { fixture ->
            fixture.fileListings[root] = listing(root, null, listOf(json("name" to "synthetic.pdf", "path" to path, "is_directory" to false)), root)
        }, content = { vm ->
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) { SpacesScreen(vm) }
                SettingsIconTile(Icons.Rounded.PictureAsPdf, Modifier.testTag("expected-pdf-glyph"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }) { vm, _, _ ->
            await { at(vm, root) }
            compose.runOnIdle { vm.updateFilesExplorer(FilesExplorerHost.Files, vm.pcScope()) { it.setPresentation(FileViewMode.List) } }
            await { compose.onAllNodesWithTag("file-list:$path").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("file-list:$path").assertTextContains("PDF", substring = true)
            val row = compose.onNodeWithTag("file-list:$path").captureToImage().asAndroidBitmap()
            val expected = compose.onNodeWithTag("expected-pdf-glyph").captureToImage().asAndroidBitmap()
            val x0 = (12 * compose.density.density).toInt()
            val y0 = (row.height - expected.height) / 2
            fun distance(a: Int, b: Int) = kotlin.math.abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)) +
                kotlin.math.abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)) + kotlin.math.abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b))
            val low = expected.width / 4; val high = expected.width * 3 / 4
            val rowBase = row.getPixel(x0, y0 + expected.height / 2)
            val expectedBase = expected.getPixel(0, expected.height / 2)
            val rowMax = (low until high).maxOf { y -> (low until high).maxOf { x -> distance(row.getPixel(x0 + x, y0 + y), rowBase) } }
            val expectedMax = (low until high).maxOf { y -> (low until high).maxOf { x -> distance(expected.getPixel(x, y), expectedBase) } }
            var mismatch = 0
            for (y in low until high) for (x in low until high) if ((distance(row.getPixel(x0 + x, y0 + y), rowBase) > rowMax / 2) !=
                (distance(expected.getPixel(x, y), expectedBase) > expectedMax / 2)) mismatch++
            assertTrue("The PDF row draws the PDF glyph", rowMax > 10 && mismatch < (high - low) * (high - low) / 5)
        }
    }

    private class RecordingHaptic : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { types += hapticFeedbackType }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun shellRun(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
            FileInputStream(it.fileDescriptor).bufferedReader().use { reader -> reader.readText().trim() }
        }

    private fun folder(name: String, path: String) = json("name" to name, "path" to path, "is_directory" to true, "mtime" to 1_798_012_800.5)

    private fun listing(path: String, parent: String?, entries: List<JSONObject>, root: String = "/root", canChange: Boolean = true): Pair<Int, JSONObject> =
        200 to json("path" to path, "parent" to (parent ?: JSONObject.NULL), "root" to root, "locked_root" to root,
            "can_change_path" to canChange, "entries" to JSONArray(entries))

    private fun withFixture(
        startPath: String? = null,
        motion: String = "still",
        prepare: (NativeExperienceFixture) -> Unit = {},
        content: @Composable (BeaconViewModel) -> Unit,
        block: (BeaconViewModel, NativeExperienceFixture, RecordingHaptic) -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        val priorAnimatorScale = shellRun("settings get global animator_duration_scale")
        val store = ViewModelStore()
        val fixture = NativeExperienceFixture("synthetic-files-${System.nanoTime()}")
        runBlocking { dev.hermes.android.data.HermesReach.answered(fixture.scope.origin) }
        val haptic = RecordingHaptic()
        val observedTier = AtomicReference<MotionTier?>()
        val expectedTier = when (motion) { "full" -> MotionTier.Full; "calm" -> MotionTier.Calm; else -> MotionTier.Still }
        prepare(fixture)
        runBlocking { app.auth.persist(fixture.client.auth) }
        fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
        lateinit var vm: BeaconViewModel
        try {
            shellRun("settings put global animator_duration_scale ${if (motion == "still") 0 else 1}")
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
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
            val rendered: @Composable () -> Unit = {
                NativeLocalization("en") {
                    val settings = remember(motion) { JSONObject().put("animate_background", motion == "full") }
                    CompositionLocalProvider(LocalBeaconSettings provides settings) {
                        BeaconTheme(dark = true) {
                            MotionTierProvider(motionEnabled = motion != "still") {
                                BeaconScene(Modifier.fillMaxSize()) {
                                    val tier = rememberMotionTier()
                                    SideEffect { observedTier.set(tier) }
                                    CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content(vm) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            reapplyContent = { compose.setContent(rendered) }
            compose.setContent(rendered)
            compose.waitUntil(5_000) { observedTier.get() != null }
            assertEquals("$motion runs the tier its test names", expectedTier, observedTier.get())
            block(vm, fixture, haptic)
        } finally {
            reapplyContent = null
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
            shellRun(if (priorAnimatorScale == "null" || priorAnimatorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $priorAnimatorScale")
        }
    }

    private fun await(timeout: Long = 20_000, condition: () -> Boolean) = compose.waitUntil(timeout, condition)

    /** A keyboard still on its way moves the row a tap aims at, and takes the first Back for itself. A dialog's keyboard belongs to the dialog's own window. */
    private fun keyboardAway() {
        val window = compose.runOnUiThread { android.view.inspector.WindowInspector.getGlobalWindowViews().first { it.hasWindowFocus() } }
        compose.runOnUiThread { window.windowInsetsController?.hide(android.view.WindowInsets.Type.ime()) }
        await { compose.runOnUiThread { ViewCompat.getRootWindowInsets(window)?.isVisible(WindowInsetsCompat.Type.ime()) != true } }
        compose.waitForIdle()
    }

    private fun at(vm: BeaconViewModel, path: String, host: FilesExplorerHost = FilesExplorerHost.Files): Boolean {
        val state = vm.filesExplorer(host, vm.pcScope()).value
        return state.pending == null && state.current?.resolvedPath == path
    }

    /** One entry, in the list or as a tile: folders open as tiles, and the app before round 3 opened them as a list. */
    private fun file(path: String) = hasTestTag("file-list:$path") or hasTestTag("file-grid:$path")
    private val entryRows = hasTestTag("files-list") or hasTestTag("files-grid")

    private fun reads(fixture: NativeExperienceFixture, path: String) = fixture.requests.toList().count {
        it.string("path") == "/api/files" && java.net.URLDecoder.decode(it.string("query"), "UTF-8") == "path=$path"
    }

    private fun threeNestedVisits(motion: String) {
        assumeTrue("Device touch feedback is on", hapticsEnabled(app))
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
        ) { vm, _, haptic ->
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(a)).performClick()
            await { at(vm, a) && vm.data.value["files"]?.string("path") == a && compose.onAllNodes(file(b)).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.onNodeWithTag("files-heading").assertIsDisplayed()
            val header = compose.onNodeWithTag("files-heading").getUnclippedBoundsInRoot().top - compose.onNodeWithTag("files-content").getUnclippedBoundsInRoot().top
            assertTrue("The folder's name stands at the top, beside a small icon ($header)", header < 80.dp)
            compose.onNode(file(b)).performClick()
            await { at(vm, b) && vm.data.value["files"]?.string("path") == b && compose.onAllNodes(file(c)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(c)).performClick()
            await { at(vm, c) && vm.data.value["files"]?.string("path") == c && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("files-heading").assertCountEquals(1)

            Espresso.pressBack()
            await { at(vm, b) && vm.data.value["files"]?.string("path") == b }
            Espresso.pressBack()
            await { at(vm, a) && vm.data.value["files"]?.string("path") == a }
            Espresso.pressBack()
            await { at(vm, root) && vm.data.value["files"]?.string("path") == root }

            assertEquals(6, haptic.types.count { it == HapticFeedbackType.SegmentTick })
        }
    }

    @Test(timeout = 120_000) fun threeNestedVisitsBackRestoreFocusAndTickOncePerCommitInFull() = threeNestedVisits("full")

    @Test(timeout = 120_000) fun threeNestedVisitsBackRestoreFocusAndTickOncePerCommitInStill() = threeNestedVisits("still")

    @Test(timeout = 120_000) fun coldSlowShowsStillOpeningWithoutDuplicateReadAndBackCancels() {
        val root = "/root"
        val a = "$root/A"
        withFixture(
            startPath = root,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, haptic ->
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            fixture.holdNextFileList.set(true)
            compose.onNode(file(a)).performClick()
            await(5_000) { fixture.fileListCaptured.count == 0L }
            compose.mainClock.advanceTimeBy(2_100)
            compose.onNodeWithTag("files-still-opening").assertExists()
            await { vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.pending?.requestedPath == a }
            assertEquals("The held first read still owns this destination", 1, vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.stack.size)
            val rootReads = reads(fixture, root)
            Espresso.pressBack()
            await { at(vm, root) && vm.data.value["files"]?.string("path") == root && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            assertTrue("Cancelled Back must not tick", haptic.types.none { it == HapticFeedbackType.SegmentTick })
            assertNull(vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.pending)
            await { reads(fixture, root) > rootReads && "files" !in vm.refreshing.value }
            compose.waitForIdle()
            assertEquals("Back reads the parent once", rootReads + 1, reads(fixture, root))
        }
    }

    @Test(timeout = 120_000) fun aFolderOpenedAgainKeepsItsRowsWhileHermesIsAskedOnce() {
        val root = "/root"
        val a = "$root/A"
        val one = "$a/one.txt"
        val two = "$a/two.txt"
        fun text(name: String, path: String) = json("name" to name, "path" to path, "is_directory" to false, "size" to 28)
        withFixture(
            startPath = root,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, listOf(text("one.txt", one)), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            fun shows(path: String) = compose.onAllNodes(file(path)).fetchSemanticsNodes().isNotEmpty()
            fun settled(path: String) = at(vm, path) && vm.data.value["files"]?.string("path") == path && "files" !in vm.refreshing.value
            await { settled(root) && shows(a) }
            compose.onNode(file(a)).performClick()
            await { settled(a) && shows(one) }
            val rootReads = reads(fixture, root)
            Espresso.pressBack()
            await { reads(fixture, root) > rootReads && settled(root) && shows(a) }
            compose.waitForIdle()
            assertEquals("Going up reads the parent once", rootReads + 1, reads(fixture, root))

            val aReads = reads(fixture, a)
            fixture.fileListings[a] = listing(a, root, listOf(text("one.txt", one), text("two.txt", two)), root)
            fixture.holdNextFileList.set(true)
            compose.onNode(file(a)).performClick()
            await(5_000) { fixture.fileListCaptured.count == 0L }
            await { at(vm, a) && shows(one) }
            assertEquals("The new file is still on its way", false, shows(two))
            fixture.releaseFileList.countDown()
            await {
                assertTrue("The rows stay until the fresh ones are here", shows(one))
                shows(two)
            }
            compose.waitForIdle()
            assertEquals("Opening it again asks Hermes once", aReads + 1, reads(fixture, a))
        }
    }

    @Test(timeout = 120_000) fun pickerFailedGoKeepsTypedFieldAndLastGoodFolder() {
        assumeTrue("Device touch feedback is on", hapticsEnabled(app))
        val root = "C:/synthetic-workspace"
        val research = "$root/research"
        val bad = "$root/notes.md"
        val chosen = java.util.concurrent.atomic.AtomicReference<String?>()
        withFixture(
            prepare = { fixture ->
                fixture.fileListings[""] = listing(root, null, listOf(folder("research", research)), root, canChange = true)
                fixture.fileListings[research] = listing(research, root, emptyList(), root, canChange = true)
                fixture.fileListings[bad] = 404 to json("detail" to "Folder unavailable")
            },
            content = { vm -> PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = { chosen.set(it) }) },
        ) { vm, _, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("files-menu").onLast().performClick()
            compose.onNodeWithTag("files-go-to-path").performClick()
            compose.onNodeWithTag("pc-folder-address").performTextReplacement(bad)
            compose.onNodeWithText("Use this folder").assertIsNotEnabled()
            keyboardAway()
            compose.onNodeWithTag("files-go-submit").performClick()
            await { vm.data.value["project-folder"]?.optInt("_status") == 404 }
            compose.onNodeWithTag("pc-folder-address").assertIsEnabled().assertTextContains(bad)
            compose.onNodeWithTag("files-go-error").assertTextContains("This folder is no longer available.")
            compose.onNodeWithText("Cancel").performClick()
            await {
                at(vm, root, FilesExplorerHost.Picker) && vm.data.value["project-folder"]?.string("path") == root &&
                    compose.onAllNodes(hasTestTag("project-folders-confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(file(research)).performClick()
            await { at(vm, research, FilesExplorerHost.Picker) && vm.data.value["project-folder"]?.string("path") == research }
            await { compose.onAllNodesWithText("Use this folder").fetchSemanticsNodes().isNotEmpty() }
            keyboardAway()
            Espresso.pressBack()
            await { at(vm, root, FilesExplorerHost.Picker) && vm.data.value["project-folder"]?.string("path") == root && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            assertNull(chosen.get())
            compose.onNode(file(research)).performClick()
            await {
                at(vm, research, FilesExplorerHost.Picker) && vm.data.value["project-folder"]?.string("path") == research &&
                    compose.onAllNodes(hasText("Use this folder") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Use this folder").performClick()
            compose.waitForIdle()
            assertEquals(research, chosen.get())
        }
    }

    /** Offline, before any listing: the head says "Files" once and no lone Home chip stands under Places. */
    @Test(timeout = 120_000) fun topFolderSaysFilesOnceAndShowsNoOneStepTrail() = withClientlessVm(compose) { vm ->
        vm.openSyntheticScreens()
        compose.runOnIdle { field(vm, "cachedOwnerScope", GapsOwner) }
        compose.showPage { SpacesScreen(vm) }
        compose.waitForIdle()
        compose.onNodeWithTag("files-heading").assertExists()
        picture("s3-files-top")
        compose.onAllNodesWithText("Files", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("files-crumb-home").assertDoesNotExist()
    }

    @Test(timeout = 120_000) fun oneFolderDownKeepsTheSmallLineAndTheTrail() {
        val research = "C:/synthetic-workspace/research"
        withFixture(content = { vm -> SpacesScreen(vm) }) { vm, _, _ ->
            await { compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            fun marked(node: androidx.compose.ui.semantics.SemanticsNode): Boolean =
                node.config.getOrNull(SemanticsProperties.Selected) != null || node.children.any(::marked)
            assertTrue("an ordinary file row carries no Selected", !marked(compose.onAllNodes(file(research)).fetchSemanticsNodes().first()))
            // The fixture lists a shortcut under the same path.
            compose.onAllNodes(file(research)).onFirst().performClick()
            await { at(vm, research) }
            compose.waitForIdle()
            picture("s3-files-one-down")
            compose.onAllNodesWithText("Files", useUnmergedTree = true).assertCountEquals(1)
            // The row, not its Home chip: a narrow phone folds Home into the chip that opens the full path.
            compose.onNodeWithTag("files-path", useUnmergedTree = true).assertExists()
            // Breadcrumb and sort chips are buttons, not choices: neither is announced as selected.
            assertTrue("no trail chip carries Selected", !marked(compose.onNodeWithTag("files-path", useUnmergedTree = true).fetchSemanticsNode()))
            assertTrue("the Sort by chip carries no Selected", !marked(compose.onAllNodesWithTag("files-sort").fetchSemanticsNodes().first()))
        }
    }

    /** Kept under the app's own files; shot twice, since the first can still be the frame before. */
    private fun picture(name: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.takeScreenshot()
        android.os.SystemClock.sleep(300)
        java.io.File(app.getExternalFilesDir(null), "$name.png").outputStream().use { requireNotNull(automation.takeScreenshot()).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test(timeout = 120_000) fun offlineSavedCopyIsReadOnlyAndHasNoUploadAction() {
        val root = "/root"
        val research = "$root/research"
        withFixture(
            startPath = root,
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, listOf(folder("research", research)), root) },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            await { at(vm, root) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
            }
            await { compose.onAllNodesWithText("Showing a saved copy", substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("files-upload").assertDoesNotExist()
            compose.onAllNodesWithText("research").onFirst().assertExists()
        }
    }

    @Test(timeout = 120_000) fun hiddenOnlyRevealsHiddenFolderAndEmptyFolderOffersCreate() {
        val root = "/root"
        val hidden = "$root/.cache"
        withFixture(
            startPath = root,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder(".cache", hidden)), root)
                fixture.fileListings[hidden] = listing(hidden, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodesWithText("Only hidden items here").fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(hidden)).assertDoesNotExist()
            compose.onNodeWithText("Show hidden files").performClick()
            await { compose.onAllNodes(file(hidden)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(hidden)).performClick()
            await {
                at(vm, hidden) && vm.data.value["files"]?.string("path") == hidden &&
                    compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Create file").assertExists()
        }
    }

    @Test(timeout = 120_000) fun missingAndDeniedFoldersExplainThemselvesWithoutRetryAndKeepTheParent() {
        val root = "/root"
        val missing = "$root/gone"
        val denied = "$root/private"
        withFixture(
            startPath = root,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("gone", missing), folder("private", denied)), root)
                fixture.fileListings[missing] = 404 to json("detail" to "Path not found")
                fixture.fileListings[denied] = 403 to json("detail" to "Forbidden")
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, haptic ->
            await { at(vm, root) && compose.onAllNodes(file(missing)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(missing)).performClick()
            await {
                at(vm, root) &&
                    compose.onAllNodesWithText("That folder is no longer available. Showing the nearest folder.").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(file(missing)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("files-error-retry").assertDoesNotExist()
            compose.onNode(file(denied)).performClick()
            await {
                at(vm, root) &&
                    compose.onAllNodesWithText("You don't have access to this folder.").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("files-error-home").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("files-error-retry").assertDoesNotExist()
            compose.onNodeWithTag("files-error-home").assertIsEnabled()
            assertTrue("Failed opens and cancelled pending visits do not tick", haptic.types.none { it == HapticFeedbackType.SegmentTick })
        }
    }

    @Test(timeout = 120_000) fun savedMissingFolderWalksToNearestAncestorAndKeepsTheNotice() {
        val root = "/root"
        val broken = "$root/missing"
        val gone = "$broken/child"
        val kept = "$root/kept"
        withFixture(
            startPath = gone,
            prepare = { fixture ->
                fixture.fileListings[gone] = 404 to json("detail" to "Path not found")
                fixture.fileListings[broken] = 404 to json("detail" to "Path not found")
                fixture.fileListings[root] = listing(root, null, listOf(folder("kept", kept)), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, haptic ->
            await {
                at(vm, root) && compose.onAllNodes(file(kept)).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("That folder is no longer available. Showing the nearest folder.").fetchSemanticsNodes().isNotEmpty()
            }
            val state = vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value
            assertEquals(1, state.stack.size)
            assertNull(state.pending)
            val queries = fixture.requests.filter { it.string("path") == "/api/files" }.map { java.net.URLDecoder.decode(it.string("query"), "UTF-8") }
            assertEquals(queries.joinToString(), 1, queries.count { it == "path=$gone" })
            assertEquals(queries.joinToString(), 1, queries.count { it == "path=$broken" })
            assertTrue("Walking missing ancestors does not tick", haptic.types.none { it == HapticFeedbackType.SegmentTick })
        }
    }

    @Test(timeout = 120_000) fun badRequestAndNonPathNotFound404StayOnTheConfirmedFolder() {
        val root = "C:/root"
        val badPath = "$root/bad"
        val other = "$root/other"
        withFixture(
            startPath = root,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("bad", badPath), folder("other", other)), root)
                fixture.fileListings[badPath] = 400 to json("detail" to "Invalid path")
                fixture.fileListings[other] = 404 to json("detail" to "Not Found")
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, haptic ->
            await { at(vm, root) && compose.onAllNodes(file(badPath)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(badPath)).performClick()
            await {
                at(vm, root) && compose.onAllNodesWithText("That path isn't a folder.").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("files-error-home").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.stack.size)
            assertEquals(root, vm.pcFolder())
            compose.onNode(file(other)).performClick()
            await {
                at(vm, root) && compose.onAllNodesWithText("This folder is no longer available.").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("files-error-home").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.stack.size)
            assertEquals(root, vm.pcFolder())
            assertTrue("Refused opens never tick", haptic.types.none { it == HapticFeedbackType.SegmentTick })
        }
    }

    @Test(timeout = 120_000) fun refreshFailureKeepsRowsAndRetryShowsTheNewListing() {
        val root = "/root"
        val old = "$root/old"
        val fresh = "$root/fresh"
        val bar = androidx.compose.runtime.mutableStateOf(false)
        withFixture(
            startPath = root,
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, listOf(folder("old", old)), root) },
            content = { vm -> CompositionLocalProvider(LocalOfflineBannerShown provides bar.value) { SpacesScreen(vm) } },
        ) { vm, fixture, _ ->
            await { at(vm, root) && compose.onAllNodes(file(old)).fetchSemanticsNodes().isNotEmpty() }
            fixture.fileListings[root] = 503 to json("detail" to "Unavailable")
            compose.onNodeWithContentDescription("Refresh files").performClick()
            await {
                vm.data.value["files"]?.optInt("_status") == 503 &&
                    compose.onAllNodesWithTag("files-error-retry").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(file(old)).assertExists()
            compose.onNodeWithTag("files-upload").assertDoesNotExist()
            // Row 295, S5: the app's bar has the only button while it stands.
            compose.runOnIdle { bar.value = true }
            compose.onNodeWithTag("files-error-retry").assertDoesNotExist()
            compose.onNode(file(old)).assertExists()
            compose.runOnIdle { bar.value = false }
            fixture.fileListings[root] = listing(root, null, listOf(folder("fresh", fresh)), root)
            compose.onNodeWithTag("files-error-retry").performClick()
            await {
                at(vm, root) && vm.data.value["files"]?.string("path") == root && vm.data.value["files"]?.has("_error") == false &&
                    compose.onAllNodes(file(fresh)).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test(timeout = 120_000) fun calmTierCommitsOneMoveAndDoesNotLoopOrStagger() {
        assumeTrue("Device touch feedback is on", hapticsEnabled(app))
        val root = "/root"
        val child = "$root/calm"
        withFixture(
            startPath = root,
            motion = "calm",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("calm", child)), root)
                fixture.fileListings[child] = listing(child, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, haptic ->
            await { at(vm, root) && compose.onAllNodes(file(child)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(child)).performClick()
            await {
                at(vm, child) && vm.data.value["files"]?.string("path") == child &&
                    compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, haptic.types.count { it == HapticFeedbackType.SegmentTick })
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
            assertEquals("Calm plays one move and never loops or ticks again", 1, haptic.types.count { it == HapticFeedbackType.SegmentTick })
        }
    }

    @Test(timeout = 120_000) fun pickerWithNoSubfoldersStillConfirmsTheCurrentFolder() {
        val root = "C:/synthetic-workspace"
        val chosen = java.util.concurrent.atomic.AtomicReference<String?>()
        withFixture(
            prepare = { fixture -> fixture.fileListings[""] = listing(root, null, emptyList(), root, canChange = true) },
            content = { vm -> PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = { chosen.set(it) }) },
        ) { vm, _, _ ->
            await {
                at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodesWithText("No subfolders").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasTestTag("project-folders-confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("project-folders-confirm").assertIsEnabled().assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertEquals(root, chosen.get())
        }
    }

    @Test(timeout = 120_000) fun listAndGridToggleKeepOneSceneAndNoNewVisit() {
        val root = "/root"
        val entries = (0 until 60).map { index -> folder("Folder ${index.toString().padStart(2, '0')}", "$root/F$index") }
        val target = "$root/F50"
        withFixture(
            startPath = root,
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, entries, root) },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodesWithTag("files-grid").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("files-grid").performScrollToIndex(50)
            compose.onNodeWithTag("file-grid:$target").assertIsDisplayed()
            compose.onNodeWithTag("files-heading").assertExists()
            compose.onNodeWithTag("files-view-toggle").performClick()
            await { compose.onAllNodesWithTag("files-list").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("file-list:$target").assertIsDisplayed()
            compose.onNodeWithTag("files-heading").assertExists()
            val afterList = vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value
            assertEquals(1, afterList.stack.size)
            assertNull(afterList.pending)
            compose.onNodeWithTag("files-view-toggle").performClick()
            await { compose.onAllNodesWithTag("files-grid").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("file-grid:$target").assertIsDisplayed()
            assertEquals(1, vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.stack.size)
        }
    }

    /** Row 114: the menu asks the assistant by the name the owner gave it. */
    @Test(timeout = 120_000) fun askInAFilesMenuUsesTheAssistantsOwnName() {
        val root = "/root"
        val notes = "$root/notes.md"
        withFixture(
            startPath = root,
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, listOf(json("name" to "notes.md", "path" to notes, "is_directory" to false, "size" to 28)), root) },
            content = { vm -> CompositionLocalProvider(LocalAssistantName provides "Ada") { SpacesScreen(vm) } },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodesWithTag("file-actions:$notes").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("file-actions:$notes").performClick()
            compose.onNodeWithTag("file-ask:$notes").assertTextEquals("Ask Ada about this")
        }
    }

    @Test(timeout = 120_000) fun splitStartsAt660DpOfReceivedWidth() {
        val root = "/root"
        val width = mutableStateOf(659f)
        withFixture(
            startPath = root,
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, emptyList(), root) },
            content = { vm -> Box(Modifier.requiredWidth(width.value.dp).fillMaxHeight()) { SpacesScreen(vm) } },
        ) { vm, _, _ ->
            await { compose.onAllNodesWithTag("files-content").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText("Open a file").assertCountEquals(0)
            compose.runOnIdle { width.value = 660f }
            await { compose.onAllNodesWithText("Open a file").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("files-content").assertIsDisplayed()
        }
    }

    private fun pickerOpensFirstFolder(motion: String) {
        val root = "C:/synthetic-workspace"
        val research = "$root/research"
        withFixture(
            motion = motion,
            prepare = { fixture ->
                fixture.fileListings[""] = listing(root, null, listOf(folder("research", research)), root)
                fixture.fileListings[research] = listing(research, root, emptyList(), root)
            },
            content = { vm -> PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = {}) },
        ) { vm, _, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(research)).performClick()
            await {
                at(vm, research, FilesExplorerHost.Picker) && vm.data.value["project-folder"]?.string("path") == research &&
                    compose.onAllNodesWithText("No subfolders").fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    @Test(timeout = 120_000) fun pickerOpensTheFirstFolderInFull() = pickerOpensFirstFolder("full")

    @Test(timeout = 120_000) fun pickerOpensTheFirstFolderInCalm() = pickerOpensFirstFolder("calm")

    @Test(timeout = 120_000) fun pickerOpensTheFirstFolderInStill() = pickerOpensFirstFolder("still")

    @Test(timeout = 120_000) fun pickerKeepsItsConfirmAboveTheKeyboardAt360DpAndTwiceTheText() {
        val window = files477ReadWindow()
        val fontScale = shellRun("settings get system font_scale")
        try {
            // Before any content, so the page is drawn once, at this size.
            shellRun("wm density 480")
            shellRun("settings put system font_scale 2.0")
            await { compose.activity.resources.configuration.let { it.screenWidthDp <= 360 && it.fontScale >= 2f } }
            pickerKeepsItsConfirmAboveTheKeyboard()
        } finally {
            shellRun(if (fontScale == "null" || fontScale.isBlank()) "settings delete system font_scale" else "settings put system font_scale $fontScale")
            files477RestoreWindow(window)
        }
    }

    private fun pickerKeepsItsConfirmAboveTheKeyboard() {
        val root = "C:/synthetic-workspace"
        withFixture(
            motion = "calm",
            prepare = { fixture -> fixture.fileListings[""] = listing(root, null, emptyList(), root) },
            content = { vm -> PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = {}) },
        ) { vm, _, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodesWithTag("project-folders-confirm").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("project-folders-confirm").assertIsDisplayed()
            compose.onNodeWithContentDescription("Refresh files").assertDoesNotExist()
            compose.onNodeWithTag("files-view-toggle").assertDoesNotExist()
            compose.onAllNodesWithTag("files-menu").onLast().performClick()
            compose.onNodeWithTag("files-refresh").assertExists()
            compose.onNodeWithTag("files-view-toggle").assertExists()
            compose.onNodeWithTag("files-go-to-path").performClick()
            compose.onNodeWithTag("pc-folder-address").performClick()
            var sheetDecor: View? = null
            Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.isRoot())
                .inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).check { view, missing ->
                    if (missing != null) throw missing
                    sheetDecor = view
                }
            await(10_000) {
                sheetDecor?.let { decor ->
                    ViewCompat.getRootWindowInsets(decor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                } == true
            }
            fun keyboardTop(): Int {
                val decor = requireNotNull(sheetDecor)
                val bottom = ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                return decor.height - bottom
            }
            await(5_000) {
                compose.onAllNodesWithTag("project-folders-confirm").fetchSemanticsNodes().firstOrNull()?.boundsInWindow?.bottom
                    ?.let { it <= keyboardTop() + 2 } == true
            }
            compose.onNodeWithTag("pc-folder-address").assertIsDisplayed()
            compose.onNodeWithText("Cancel").assertIsDisplayed()
            compose.onNodeWithTag("files-go-submit").assertIsDisplayed()
            compose.onNodeWithTag("project-folders-confirm").assertIsDisplayed()
            compose.onNodeWithTag("files-places").assertDoesNotExist()
            compose.onNodeWithTag("files-sort").assertDoesNotExist()
        }
    }

    @Test(timeout = 120_000) fun systemBackReturnsToTheFolderScrolledFarDownSixtyEntries() {
        val root = "/root"
        val entries = (0 until 60).map { index -> folder("Folder ${index.toString().padStart(2, '0')}", "$root/F$index") }
        val target = "$root/F50"
        withFixture(
            startPath = root,
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, entries, root)
                fixture.fileListings[target] = listing(target, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodes(entryRows).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(entryRows).performScrollToIndex(50)
            compose.onNode(file(target)).assertIsDisplayed()
            compose.onNode(file(target)).performClick()
            await { at(vm, target) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
            Espresso.pressBack()
            await { at(vm, root) && compose.onAllNodes(file(target)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(target)).assertIsDisplayed()
        }
    }

    @Test(timeout = 120_000) fun noErrorCardWhileTheFolderAnswerIsStillBeingParsed() {
        val root = "/root"
        val a = "$root/A"
        withFixture(
            startPath = root,
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            fixture.holdNextFileList.set(true)
            compose.onNode(file(a)).performClick()
            await(5_000) { fixture.fileListCaptured.count == 0L }
            await { vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.pending?.requestedPath == a }
            compose.mainClock.autoAdvance = false
            try {
                fixture.releaseFileList.countDown()
                val until = System.currentTimeMillis() + 5_000
                while (vm.data.value["files"]?.string("path") != a && System.currentTimeMillis() < until) Thread.sleep(10)
                assertEquals("The answer is published before its rows are parsed", a, vm.data.value["files"]?.string("path"))
                repeat(10) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                    compose.onAllNodesWithTag("files-error-state").assertCountEquals(0)
                    compose.onAllNodesWithText("Couldn't load this folder. Try again.").assertCountEquals(0)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
            await { at(vm, a) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test(timeout = 120_000) fun noGoPathErrorWhileTheTypedFolderAnswerIsStillBeingParsed() {
        val root = "/root"
        val target = "$root/Target"
        withFixture(
            startPath = root,
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, emptyList(), root)
                fixture.fileListings[target] = listing(target, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            await { at(vm, root) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("files-menu").performClick()
            compose.onNodeWithTag("files-go-to-path").performClick()
            compose.onNodeWithTag("files-go-path-input").performTextReplacement(target)
            fixture.holdNextFileList.set(true)
            compose.onNodeWithTag("files-go-submit").performClick()
            await(5_000) { fixture.fileListCaptured.count == 0L }
            await { vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.current?.requestedPath == root }
            compose.mainClock.autoAdvance = false
            try {
                fixture.releaseFileList.countDown()
                val until = System.currentTimeMillis() + 5_000
                while (vm.data.value["files"]?.string("path") != target && System.currentTimeMillis() < until) Thread.sleep(10)
                assertEquals("The typed answer is published before its rows are parsed", target, vm.data.value["files"]?.string("path"))
                repeat(10) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                    compose.onAllNodesWithTag("files-go-error").assertCountEquals(0)
                    compose.onAllNodesWithTag("files-error-state").assertCountEquals(0)
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
            await { at(vm, target) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    /** A new connection while Go waits reads the page's slot again: it asks for the typed folder, so Go ends there and never waits for good. */
    @Test(timeout = 120_000) fun goStillArrivesWhenBeaconReconnectsWhileItWaits() {
        val root = "/root"
        val target = "$root/Target"
        withFixture(
            startPath = root,
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, emptyList(), root)
                fixture.fileListings[target] = listing(target, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            await { at(vm, root) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("files-menu").performClick()
            compose.onNodeWithTag("files-go-to-path").performClick()
            compose.onNodeWithTag("files-go-path-input").performTextReplacement(target)
            fixture.holdNextFileList.set(true)
            compose.onNodeWithTag("files-go-submit").performClick()
            await(5_000) { fixture.fileListCaptured.count == 0L }
            val next = fixture.freshClientFor(fixture.client.auth)
            try {
                compose.runOnIdle {
                    // Every new connection counts its generation up before its client stands.
                    field(vm, "originGeneration", 101); field(vm, "client", next)
                    flow<AppState>(vm, "_ui").value = vm.ui.value.copy(bootstrap = json("voice" to json("available" to true)))
                }
                await { at(vm, target) && compose.onAllNodesWithTag("files-go-panel").fetchSemanticsNodes().isEmpty() }
            } finally {
                fixture.releaseFileList.countDown()
                compose.runOnUiThread { next.closeNative() }
            }
        }
    }

    @Test(timeout = 120_000) fun headingAnnouncesTheItemCountOnceItIsKnown() {
        val root = "/root"
        val a = "$root/A"
        val b = "$a/B"
        withFixture(
            startPath = root,
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, listOf(folder("B", b)), root)
                fixture.fileListings[b] = listing(b, a, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(a)).performClick()
            await { at(vm, a) && compose.onAllNodesWithTag("files-heading").fetchSemanticsNodes().isNotEmpty() }
            await(5_000) {
                compose.onAllNodes(hasTestTag("files-heading") and hasContentDescription("A, folder, 1 item"), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("files-heading").assertContentDescriptionEquals("A, folder, 1 item")
            compose.onAllNodesWithTag("files-heading").assertCountEquals(1)
            compose.mainClock.advanceTimeBy(500)
            compose.waitForIdle()
            compose.onNodeWithTag("files-heading").assertContentDescriptionEquals("A, folder, 1 item")

            compose.onNode(file(b)).performClick()
            await { at(vm, b) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
            Espresso.pressBack()
            await { at(vm, a) && compose.onAllNodes(file(b)).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.onNodeWithTag("files-heading").assertContentDescriptionEquals("A, folder, 1 item")
        }
    }

    @Test(timeout = 120_000) fun lockedRootPickerOffersHiddenButNoGoToPath() {
        val root = "C:/synthetic-workspace"
        val research = "$root/research"
        withFixture(
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[""] = listing(root, null, listOf(folder("research", research)), root, canChange = false)
                fixture.fileListings[research] = listing(research, root, emptyList(), root, canChange = false)
            },
            content = { vm -> PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = {}) },
        ) { vm, _, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("files-menu").onLast().performClick()
            compose.onNodeWithTag("files-go-to-path").assertDoesNotExist()
            compose.onNodeWithTag("files-show-hidden").assertExists()
            compose.onNodeWithTag("files-show-hidden").performClick()
            compose.onNode(file(research)).performClick()
            await { at(vm, research, FilesExplorerHost.Picker) && compose.onAllNodesWithText("No subfolders").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test(timeout = 120_000) fun narrowPaneMovesRefreshViewAndHiddenIntoTheMenu() {
        val root = "/root"
        withFixture(
            startPath = root,
            motion = "still",
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, listOf(folder("A", "$root/A")), root) },
            content = { vm -> Box(Modifier.requiredWidth(300.dp).fillMaxHeight()) { SpacesScreen(vm) } },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodes(file("$root/A")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Refresh files").assertDoesNotExist()
            compose.onNodeWithTag("files-view-toggle").assertDoesNotExist()
            compose.onNodeWithTag("files-menu").performClick()
            compose.onNodeWithTag("files-refresh").assertExists()
            compose.onNodeWithTag("files-view-toggle").assertExists()
            compose.onNodeWithTag("files-show-hidden").assertExists()
        }
    }

    @Test(timeout = 120_000) fun profileSwitchDropsTheOldProfilesRowsBeforeTheNewAnswer() {
        val root = "C:/synthetic-workspace"
        val alpha = "$root/alpha"
        val beta = "$root/beta"
        withFixture(
            startPath = root,
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("alpha", alpha)), root)
                fixture.fileListings[alpha] = listing(alpha, root, emptyList(), root)
                fixture.fileListings[beta] = listing(beta, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            await { at(vm, root) && compose.onAllNodes(file(alpha)).fetchSemanticsNodes().isNotEmpty() }
            val coder = fixture.freshClientFor(fixture.client.auth.copy(profile = "coder"))
            try {
                fixture.fileListings[root] = listing(root, null, listOf(folder("beta", beta)), root)
                fixture.holdNextFileList.set(true)
                compose.runOnIdle {
                    // The other profile already has a Files page at the same folder and visit, the case that kept the first one's rows.
                    vm.updateFilesExplorer(FilesExplorerHost.Files, coder.scope) { it.ensureInitial(root) }
                    field(vm, "client", coder)
                    field(vm, "sourceScope", coder.scope.session("chat-a"))
                    flow<AppState>(vm, "_ui").value = vm.ui.value.copy(profile = "coder", connected = true, authenticated = true)
                    // As switchProfile does: the page data is the other profile's own, and it has none yet.
                    flow<Map<String, JSONObject>>(vm, "_data").value = emptyMap()
                    vm.rememberPcFolder(root, coder.scope)
                }
                await(5_000) { fixture.fileListCaptured.count == 0L }
                compose.waitForIdle()
                compose.onNode(file(alpha)).assertDoesNotExist()
                compose.onAllNodesWithText("alpha").assertCountEquals(0)
                fixture.releaseFileList.countDown()
                await { at(vm, root) && vm.data.value["files"]?.string("path") == root && compose.onAllNodes(file(beta)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNode(file(beta)).assertIsDisplayed()
            } finally {
                fixture.releaseFileList.countDown()
                compose.runOnUiThread { coder.closeNative() }
            }
        }
    }

    @Test(timeout = 120_000) fun pickerReopensAtTheLastFolderWithoutTheOldNotice() {
        val root = "C:/synthetic-workspace"
        val research = "$root/research"
        val open = mutableStateOf(true)
        withFixture(
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[""] = listing(root, null, listOf(folder("research", research)), root)
                fixture.fileListings[research] = listing(research, root, emptyList(), root)
            },
            content = { vm -> if (open.value) PcFolderPicker(vm, "Link computer folder", onDismiss = { open.value = false }, onChoose = {}) },
        ) { vm, _, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(research)).performClick()
            await { at(vm, research, FilesExplorerHost.Picker) && compose.onAllNodesWithText("No subfolders").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle {
                vm.updateFilesExplorer(FilesExplorerHost.Picker, vm.pcScope()) {
                    it.copy(notice = FilesNotice.MissingShown, noticePath = "$research/gone")
                }
                open.value = false
            }
            await { compose.onAllNodesWithTag("project-folders-confirm").fetchSemanticsNodes().isEmpty() }
            compose.runOnIdle { open.value = true }
            await {
                at(vm, research, FilesExplorerHost.Picker) &&
                    compose.onAllNodesWithTag("project-folders-confirm").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithText("No subfolders").fetchSemanticsNodes().isNotEmpty() &&
                    vm.filesExplorer(FilesExplorerHost.Picker, vm.pcScope()).value.notice == null
            }
            compose.onNodeWithTag("files-notice").assertDoesNotExist()
            compose.onAllNodesWithText("That folder is no longer available. Showing the nearest folder.").assertCountEquals(0)
        }
    }

    @Test(timeout = 120_000) fun typedPathSurvivesTurningThePhone() {
        val root = "C:/synthetic-workspace"
        val typed = "$root/typed"
        withFixture(
            motion = "still",
            prepare = { fixture -> fixture.fileListings[""] = listing(root, null, emptyList(), root) },
            content = { vm -> PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = {}) },
        ) { vm, _, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodesWithTag("project-folders-confirm").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("files-menu").onLast().performClick()
            compose.onNodeWithTag("files-go-to-path").performClick()
            compose.onNodeWithTag("pc-folder-address").performTextReplacement(typed)
            compose.onNodeWithTag("files-go-panel").assertExists()
            val before = compose.activity
            val orientation = before.resources.configuration.orientation
            val target = if (orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            try {
                compose.runOnUiThread { before.requestedOrientation = target }
                await(20_000) { compose.activity !== before && compose.activity.resources.configuration.orientation != orientation }
                requireNotNull(reapplyContent)()
                await(20_000) { compose.onAllNodesWithTag("pc-folder-address").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("pc-folder-address").assertTextContains(typed)
                compose.onNodeWithTag("files-go-panel").assertExists()
                compose.onNodeWithTag("files-go-submit").assertIsEnabled()
            } finally {
                compose.runOnUiThread { compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            }
        }
    }

    @Test(timeout = 120_000) fun escapeInThePickerGoesBackOneFolderBeforeClosing() {
        val root = "C:/synthetic-workspace"
        val research = "$root/research"
        val open = mutableStateOf(true)
        val dismissed = AtomicReference(false)
        withFixture(
            motion = "still",
            prepare = { fixture ->
                fixture.fileListings[""] = listing(root, null, listOf(folder("research", research)), root)
                fixture.fileListings[research] = listing(research, root, emptyList(), root)
            },
            content = { vm ->
                if (open.value) PcFolderPicker(vm, "Link computer folder", onDismiss = { dismissed.set(true); open.value = false }, onChoose = {})
            },
        ) { vm, _, _ ->
            await { at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(research)).performClick()
            await { at(vm, research, FilesExplorerHost.Picker) && compose.onAllNodesWithText("No subfolders").fetchSemanticsNodes().isNotEmpty() }
            sendKey(KeyEvent.KEYCODE_ESCAPE)
            await {
                at(vm, root, FilesExplorerHost.Picker) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() &&
                    !dismissed.get()
            }
            compose.onNodeWithTag("project-folders-confirm").assertExists()
            sendKey(KeyEvent.KEYCODE_ESCAPE)
            await(5_000) { dismissed.get() && compose.onAllNodesWithTag("project-folders-confirm").fetchSemanticsNodes().isEmpty() }
        }
    }

    /** Round 3: the parent page looks the same while it is not the active one, so Back closes over the folder that was opened. */
    @Test(timeout = 120_000) fun theTappedFolderStandsStillWhileBackIsHeldAndTakesNoTouches() {
        val root = "/root"
        val entries = (0 until 60).map { index -> folder("Folder ${index.toString().padStart(2, '0')}", "$root/F$index") }
        withFixture(
            startPath = root,
            motion = "full",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, entries, root)
                listOf(0, 50).forEach { fixture.fileListings["$root/F$it"] = listing("$root/F$it", root, emptyList(), root) }
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodes(entryRows).fetchSemanticsNodes().isNotEmpty() }
            val dispatcher = compose.activity.onBackPressedDispatcher
            // With Places open at the top of the list, and far down it with Places folded.
            for (index in listOf(0, 50)) {
                val target = "$root/F$index"
                compose.onNode(entryRows).performScrollToIndex(index)
                compose.waitForIdle()
                fun top() = compose.onNode(file(target)).getUnclippedBoundsInRoot().top.value
                val before = top()
                compose.onNode(file(target)).performClick()
                await { at(vm, target) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                compose.runOnIdle { dispatcher.dispatchOnBackStarted(backEvent(0f)) }
                compose.waitForIdle()
                compose.runOnIdle { dispatcher.dispatchOnBackProgressed(backEvent(.5f)) }
                compose.waitForIdle()
                assertEquals("Folder $index stands where it was tapped while Back is held", before, top(), 12f)
                compose.onNode(file("$root/F${index + 1}")).performClick()
                compose.waitForIdle()
                val held = vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value
                assertNull("The page behind takes no touches", held.pending)
                assertEquals(target, held.current?.resolvedPath)
                compose.runOnIdle { dispatcher.onBackPressed() }
                await { at(vm, root) && compose.onAllNodesWithTag("files-heading").fetchSemanticsNodes().size == 1 }
                compose.waitForIdle()
                assertEquals("Folder $index stands there after Back", before, top(), 1f)
            }
        }
    }

    /** One frame of the stopped clock, with the work that is already waiting on the main thread. */
    private fun frame() { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }

    private fun framesUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) { assertTrue(what, System.nanoTime() < deadline); frame() }
    }

    private fun frameByFrame(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try { block() } finally { compose.mainClock.autoAdvance = true }
    }

    @Test(timeout = 120_000) fun switchingTheViewNeverLaysOneNameOverAnother() {
        val root = "/root"
        withFixture(
            startPath = root,
            motion = "full",
            prepare = { fixture -> fixture.fileListings[root] = listing(root, null, (10 until 70).map { folder("Folder $it", "$root/F$it") }, root) },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodesWithTag("files-grid").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val entry = SemanticsMatcher("an entry") { node -> node.config.getOrNull(SemanticsProperties.TestTag).orEmpty().let { it.startsWith("file-list:") || it.startsWith("file-grid:") } }
            frameByFrame {
                for (next in listOf("files-list", "files-grid")) {
                    compose.onNodeWithTag("files-view-toggle").performSemanticsAction(SemanticsActions.OnClick)
                    val piled = (1..40).mapNotNull { number ->
                        frame()
                        // The grid also keeps entries ready that it has not placed; those are never drawn.
                        val boxes = compose.onAllNodes(entry).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }
                            .map { it.config[SemanticsProperties.TestTag] to Rect(it.positionInRoot, it.size.toSize()) }
                        assertTrue("Frame $number shows the entries", boxes.size > 5)
                        boxes.indices.firstNotNullOfOrNull { i ->
                            boxes.take(i).firstOrNull { boxes[i].second.intersect(it.second).let { both -> both.width > 1f && both.height > 1f } }?.let { "$number: $it, ${boxes[i]}" }
                        }
                    }
                    compose.onNodeWithTag(next).assertExists()
                    assertEquals("Frames with entries over each other on the way to $next", emptyList<String>(), piled)
                }
            }
        }
    }

    /** Back shows a folder Beacon already knows: its button works in every frame, also while an old copy is all there is and Hermes has not answered. */
    private fun usableThroughBack(host: FilesExplorerHost, refused: Boolean = false) {
        val picker = host == FilesExplorerHost.Picker
        val key = if (picker) "project-folder" else "files"
        val button = if (picker) hasTestTag("project-folders-confirm") and isEnabled() else hasTestTag("files-upload")
        val root = "C:/synthetic-workspace"
        val asked = if (picker) "" else root
        val research = "$root/research"
        withFixture(
            startPath = if (picker) null else root,
            motion = "full",
            prepare = { fixture ->
                fixture.fileListings[asked] = listing(root, null, listOf(folder("research", research)), root)
                fixture.fileListings[research] = listing(research, root, emptyList(), root)
            },
            content = { vm -> if (picker) PcFolderPicker(vm, "Link computer folder", onDismiss = {}, onChoose = {}) else SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            fun usable() = compose.onAllNodes(button).fetchSemanticsNodes().isNotEmpty()
            fun settled(path: String) = at(vm, path, host) && vm.data.value[key]?.string("path") == path && key !in vm.refreshing.value && usable()
            await { settled(root) && compose.onAllNodes(file(research)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(research)).performClick()
            await { settled(research) }
            compose.runOnIdle {
                @Suppress("UNCHECKED_CAST")
                (BeaconViewModel::class.java.getDeclaredField("readInvalidations").apply { isAccessible = true }.get(vm) as MutableMap<String, Long>)[fixture.scope.key] = System.currentTimeMillis()
            }
            if (refused) fixture.fileListings[asked] = 503 to json("detail" to "Unavailable")
            fixture.holdNextFileList.set(true)
            frameByFrame {
                compose.onAllNodesWithTag("files-back").onLast().performSemanticsAction(SemanticsActions.OnClick)
                val gone = mutableListOf<Int>()
                fun watch(frames: IntRange) = frames.forEach { frame(); if (!usable()) gone += it }
                watch(1..30)
                await { fixture.fileListCaptured.count == 0L }
                watch(31..40)
                assertTrue("Back went to the folder above", at(vm, root, host))
                assertEquals("Frames without the button before Hermes answers", emptyList<Int>(), gone)
                fixture.releaseFileList.countDown()
                if (refused) framesUntil("A refusal says so and takes the button away") { !usable() && compose.onAllNodesWithTag("files-error-retry").fetchSemanticsNodes().isNotEmpty() }
                else {
                    framesUntil("Hermes' answer lands") { assertTrue("The button stays while the answer lands", usable()); key !in vm.refreshing.value }
                    watch(41..60)
                    assertEquals("Frames without the button after the answer", emptyList<Int>(), gone)
                }
            }
        }
    }

    @Test(timeout = 120_000) fun uploadStaysThroughBack() = usableThroughBack(FilesExplorerHost.Files)

    @Test(timeout = 120_000) fun uploadGoesWhenHermesRefusesTheFolderAfterBack() = usableThroughBack(FilesExplorerHost.Files, refused = true)

    @Test(timeout = 120_000) fun useThisFolderStaysThroughBack() = usableThroughBack(FilesExplorerHost.Picker)

    /** Right after Back the last answer can still be the folder that was left; an upload refreshes the one on screen. */
    @Test(timeout = 120_000) fun anUploadAfterBackRefreshesTheFolderOnScreen() {
        val root = "/root"
        val a = "$root/A"
        val picked = java.io.File(app.cacheDir, "files477-upload.txt").apply { writeText("synthetic") }
        withFixture(
            startPath = root,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            fun settled(path: String) = at(vm, path) && vm.data.value["files"]?.string("path") == path && "files" !in vm.refreshing.value
            await { settled(root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(a)).performClick()
            await { settled(a) }
            val left = requireNotNull(vm.data.value["files"])
            val rootReads = reads(fixture, root)
            Espresso.pressBack()
            await { reads(fixture, root) > rootReads && settled(root) }
            val aReads = reads(fixture, a)
            val upload = compose.runOnIdle {
                flow<Map<String, JSONObject>>(vm, "_data").value = vm.data.value + ("files" to left)
                vm.upload(android.net.Uri.fromFile(picked), true, root)
            }
            await { upload.isCompleted }
            assertTrue("The file was sent", fixture.requests.toList().any { it.string("path") == "/api/files/upload-stream" })
            await { reads(fixture, root) > rootReads + 1 }
            assertEquals("The folder that was left is not read", aReads, reads(fixture, a))
        }
        picked.delete()
    }

    @Test(timeout = 120_000) fun closingAFileShowsTheListAsItWasLeft() {
        val root = "/root"
        val target = "$root/note 40.txt"
        withFixture(
            startPath = root,
            motion = "full",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, (10 until 70).map { json("name" to "note $it.txt", "path" to "$root/note $it.txt", "is_directory" to false, "size" to 28) }, root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodes(entryRows).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(entryRows).performScrollToIndex(30)
            compose.waitForIdle()
            fun top() = compose.onNode(file(target)).getUnclippedBoundsInRoot().top.value
            val before = top()
            fun listShown() = compose.onAllNodesWithTag("files-content").fetchSemanticsNodes().isNotEmpty()
            compose.onNode(file(target)).performClick()
            await { vm.editor.value.path == target && !listShown() }
            compose.waitForIdle()
            frameByFrame {
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                framesUntil("The file closes") { listShown() }
                val seen = (1..40).map {
                    val state = if (compose.onAllNodes(file(target)).fetchSemanticsNodes().isEmpty()) "not there" else "${Math.round(top() - before)} dp away"
                    frame()
                    state
                }
                assertEquals("The file's row in every frame: $seen", setOf("0 dp away"), seen.toSet())
            }
        }
    }

    @Test(timeout = 120_000) fun aProjectFolderShowsAtOnceAfterBrowsingElsewhere() {
        val root = "/root"
        val a = "$root/A"
        val project = "/work/Atelier"
        withFixture(
            startPath = root,
            motion = "full",
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, emptyList(), root)
                fixture.fileListings[project] = listing(project, null, emptyList(), project)
            },
            content = { vm -> if (vm.ui.collectAsState().value.tab == "Spaces") SpacesScreen(vm) },
        ) { vm, fixture, _ ->
            fun headings() = compose.onAllNodesWithTag("files-heading").fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.Text)?.joinToString("") }
            compose.runOnIdle { vm.tab("Spaces") }
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(a)).performClick()
            await { at(vm, a) && "files" !in vm.refreshing.value }
            compose.runOnIdle { vm.tab("Chat") }
            await { headings().isEmpty() }
            val aReads = reads(fixture, a)
            frameByFrame {
                compose.runOnIdle { vm.browsePcFolder(project) }
                framesUntil("Files opens") { headings().isNotEmpty() }
                val seen = (1..40).map { headings().also { frame() } }
                assertEquals("The folder names in every frame", setOf(listOf("Atelier")), seen.toSet())
                framesUntil("The project's folder opens") { at(vm, project) }
            }
            assertEquals("The folder browsed before is not read", aReads, reads(fixture, a))
        }
    }

    @Test(timeout = 120_000) fun filesPageReadsInItsTopToBottomOrder() {
        val root = "/root"
        val a = "$root/A"
        withFixture(
            startPath = a,
            prepare = { fixture ->
                fixture.fileListings[a] = listing(a, root, listOf(json("name" to "note.txt", "path" to "$a/note.txt", "is_directory" to false, "size" to 28)), root)
            },
            content = { vm -> SpacesScreen(vm, onBack = {}) },
        ) { vm, _, _ ->
            await {
                at(vm, a) && compose.onAllNodesWithTag("files-sort").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("files-upload").fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            val spoken = compose.spokenFrom("files-content", "Back")
            val page = listOf("Back", "Files", "A, folder, 1 item", "Refresh files", "File actions", "Places", "Home", "root", "Sort by: Name", "note.txt", "Upload")
            val places = page.map { words -> spoken.indexOfFirst { it.startsWith(words) } }
            assertTrue("Screen reader order follows the page from top to bottom: $spoken", -1 !in places && places == places.sorted())
            compose.assertReadingStops("Files page")
        }
    }

    private fun sendKey(keyCode: Int) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, keyCode, 0))
        instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, keyCode, 0))
    }

    private fun backEvent(progress: Float) = BackEventCompat(0f, 400f, progress, BackEventCompat.EDGE_LEFT)

    private fun pixels(): IntArray {
        val bitmap = compose.onNodeWithTag("files-content").captureToImage().asAndroidBitmap()
        return IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
    }

    private fun changedPixels(before: IntArray, after: IntArray) = before.indices.count { before[it] != after[it] }

    private fun backGesture(motion: String, expectScrub: Boolean) {
        val root = "/root"
        val a = "$root/A"
        withFixture(
            startPath = root,
            motion = motion,
            prepare = { fixture ->
                fixture.fileListings[root] = listing(root, null, listOf(folder("A", a)), root)
                fixture.fileListings[a] = listing(a, root, emptyList(), root)
            },
            content = { vm -> SpacesScreen(vm) },
        ) { vm, _, _ ->
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(file(a)).performClick()
            await { at(vm, a) && compose.onAllNodesWithText("This folder is empty").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val before = pixels()
            val dispatcher = compose.activity.onBackPressedDispatcher
            compose.runOnIdle { dispatcher.dispatchOnBackStarted(backEvent(0f)) }
            compose.waitForIdle()
            compose.runOnIdle { dispatcher.dispatchOnBackProgressed(backEvent(.5f)) }
            compose.waitForIdle()
            assertEquals("The pending Back gesture keeps the child", a, vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.current?.resolvedPath)
            val during = pixels()
            val changed = changedPixels(before, during)
            if (expectScrub) assertTrue("Halfway Back scrubs the page ($changed changed pixels)", changed > 100)
            else assertEquals("Still Back does not scrub", 0, changed)
            compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            compose.waitForIdle()
            assertEquals("Cancelling Back keeps the child", a, vm.filesExplorer(FilesExplorerHost.Files, vm.pcScope()).value.current?.resolvedPath)
            if (expectScrub) {
                val cancelled = pixels()
                assertTrue("Cancelling restores the child", changedPixels(before, cancelled) < changed / 3 + 20)
            }
            compose.runOnIdle { dispatcher.dispatchOnBackStarted(backEvent(0f)) }
            compose.waitForIdle()
            compose.runOnIdle { dispatcher.dispatchOnBackProgressed(backEvent(.5f)) }
            compose.waitForIdle()
            compose.runOnIdle { dispatcher.onBackPressed() }
            await { at(vm, root) && compose.onAllNodes(file(a)).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test(timeout = 120_000) fun backGestureCancelsAndCommitsWithAScrubInFull() = backGesture("full", expectScrub = true)

    @Test(timeout = 120_000) fun backGestureCancelsAndCommitsWithoutScrubInStill() = backGesture("still", expectScrub = false)
}
