package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.copy
import dev.hermes.android.ui.HermesHomeInsights
import dev.hermes.android.ui.HermesLearningPage
import dev.hermes.android.ui.LearningGraphKey
import dev.hermes.android.ui.LearningGraphPath
import dev.hermes.android.ui.MoreScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.noteDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalTestApi::class)
class SettingsLearningUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = StandardTestDispatcher())
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val memoryId = "memory:memory:0:abcdef"

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    private fun install(fixture: NativeExperienceFixture, handle: SavedStateHandle = SavedStateHandle()): Pair<ViewModelStore, BeaconViewModel> {
        runBlocking { app.cache.delete(fixture.scope, "screens") }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        compose.runOnUiThread {
            vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, handle) } })[BeaconViewModel::class.java]
            field(vm, "originGeneration", 100)
            field(vm, "client", fixture.client)
            field(vm, "sourceScope", fixture.scope)
            flow<AppState>(vm, "_ui").value = AppState(
                origin = fixture.scope.origin, authenticated = true, owner = fixture.scope.owner,
                profile = "default", chatProfile = "default", tab = "More", morePage = handle["more"] ?: "", connected = true, restoringSession = false,
            )
        }
        return store to vm
    }

    private fun show(vm: BeaconViewModel) {
        compose.setContent { NativeLocalization("en") { BeaconTheme { HermesLearningPage(vm) } } }
    }

    private fun finish(store: ViewModelStore, fixture: NativeExperienceFixture) {
        compose.runOnUiThread { store.clear(); app.calls.ownerScope = null; fixture.client.closeNative() }
        runBlocking { app.cache.delete(fixture.scope, "screens") }
    }

    private fun awaitRow(id: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-timeline-row-$id", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun requests(fixture: NativeExperienceFixture, method: String, path: String): List<JSONObject> =
        fixture.requests.filter { it.optString("method") == method && it.optString("path") == path }

    @Test fun effectResumesOutsideItsIoWorker() {
        val ioThread = AtomicReference<Thread?>()
        val resumedThread = AtomicReference<Thread?>()
        compose.setContent {
            LaunchedEffect(Unit) {
                withContext(Dispatchers.IO) { ioThread.set(Thread.currentThread()) }
                resumedThread.set(Thread.currentThread())
            }
        }
        compose.waitUntil(5_000) { resumedThread.get() != null }
        val io = ioThread.get()
        val resumed = resumedThread.get()
        assertTrue("the synthetic read ran", io != null)
        assertTrue("the effect resumed inline on its IO worker", resumed != null && resumed !== io)
    }

    @Test fun timelineDefaultsToNewestFirstAndMissingTimestampLast() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            show(vm)
            awaitRow("deploy")
            compose.onNodeWithTag("learning-view-timeline").assertIsSelected()
            assertEquals(1, compose.onAllNodesWithTag("learning-timeline").fetchSemanticsNodes().size)
            val tops = listOf("deploy", memoryId, "untimed").map {
                compose.onNodeWithTag("learning-timeline-row-$it", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
            }
            assertTrue("newest, older memory, then missing timestamp", tops.zipWithNext().all { (first, second) -> first < second })
            assertTrue(compose.onAllNodesWithText("Untimed skill", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            assertTrue(compose.onAllNodesWithText("Date unknown", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        } finally {
            finish(store, fixture)
        }
    }

    /** 270, audit 22 Dec 2026: the lock takes the page away and the unlock gives it back, the way BeaconActivity does both. */
    /** Hermes puts a note's position in its id: a new memory saved while the owner types must not close the note. */
    @Test fun aHalfTypedNoteStaysOpenWhenHermesNumbersItsNotesAgain() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            show(vm)
            awaitRow(memoryId)
            compose.onNodeWithTag("learning-timeline-row-$memoryId", useUnmergedTree = true).performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-edit-content").performTextClearance()
            compose.onNodeWithTag("learning-edit-content").performTextInput("Half typed words")
            val at = fixture.learningNodes.indexOfFirst { it.optString("id") == memoryId }
            fixture.learningNodes[at] = fixture.learningNodes[at].copy().put("id", "memory:memory:1:abcdef")
            compose.runOnIdle { vm.load(LearningGraphKey, LearningGraphPath, mapOf("profile" to fixture.scope.profile), force = true, quiet = true) }
            awaitRow("memory:memory:1:abcdef")
            compose.onNodeWithTag("learning-edit-content").assertTextContains("Half typed words", substring = true)
        } finally {
            finish(store, fixture)
        }
    }

    @Test fun aHalfTypedNoteIsOpenAgainWithItsWordsAfterTheLock() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        var covered by mutableStateOf(false)
        try {
            compose.setContent {
                val held = rememberSaveableStateHolder()
                if (!covered) held.SaveableStateProvider("beacon") { NativeLocalization("en") { BeaconTheme { HermesLearningPage(vm) } } }
            }
            awaitRow("deploy")
            compose.onNodeWithTag("learning-timeline-row-deploy", useUnmergedTree = true).performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-edit-content").performTextClearance()
            compose.onNodeWithTag("learning-edit-content").performTextInput("Half typed words")
            compose.runOnIdle { covered = true }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isEmpty() }
            compose.runOnIdle { covered = false }
            compose.waitForIdle()
            assertEquals("the note is open again", 1, compose.onAllNodesWithTag("learning-edit-save").fetchSemanticsNodes().size)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-edit-content").assertTextContains("Half typed words", substring = true)
            compose.onNodeWithTag("learning-edit-save").performScrollTo().performClick()
            compose.waitUntil(5_000) { fixture.learningContent["deploy"] == "Half typed words" }
        } finally {
            finish(store, fixture)
        }
    }

    @Test fun tapOpensEditCancelWritesNothingAndSaveSendsPut() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            show(vm)
            awaitRow("deploy")
            val original = fixture.learningContent.getValue("deploy")
            compose.onNodeWithTag("learning-timeline-row-deploy", useUnmergedTree = true).performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-edit-content").assertTextContains("Review the synthetic inbox.", substring = true)
            compose.onNodeWithTag("learning-edit-content").performTextClearance()
            compose.onNodeWithTag("learning-edit-content").performTextInput("Discarded draft")
            compose.onNodeWithTag("learning-edit-cancel").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isEmpty() }
            compose.runOnIdle {
                assertEquals(original, fixture.learningContent["deploy"])
                assertTrue(requests(fixture, "PUT", "/api/learning/node").isEmpty())
            }

            compose.onNodeWithTag("learning-timeline-row-deploy", useUnmergedTree = true).performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-edit-content").performTextClearance()
            compose.onNodeWithTag("learning-edit-content").performTextInput("Updated synthetic instructions")
            compose.onNodeWithTag("learning-edit-save").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isEmpty() }
            compose.waitUntil(5_000) { fixture.learningContent["deploy"] == "Updated synthetic instructions" }
            val put = requests(fixture, "PUT", "/api/learning/node").last()
            val body = put.getJSONObject("body")
            assertEquals(setOf("id", "content", "profile"), body.keys().asSequence().toSet())
            assertEquals("deploy", body.getString("id"))
            assertEquals("Updated synthetic instructions", body.getString("content"))
            assertEquals("default", body.getString("profile"))
        } finally {
            finish(store, fixture)
        }
    }

    @Test fun aSkillIsDeletedAtOnceAndUndoRestoresTheRow() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            show(vm)
            awaitRow("deploy")
            val delete = compose.onNodeWithTag("learning-timeline-delete-deploy", useUnmergedTree = true)
            delete.assertHasClickAction()
            compose.onNodeWithContentDescription("Delete Deploy", useUnmergedTree = true).assertHasClickAction()
            delete.performClick()
            // 240: Hermes archives a skill and Undo restores it, so no question stands in front of it.
            compose.waitForIdle()
            assertEquals("no question stands in front of a skill's delete", 0, compose.onAllNodesWithTag("learning-delete-confirm").fetchSemanticsNodes().size)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-timeline-row-deploy", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("learning-delete-banner").assertIsDisplayed()
            val deleteBody = requests(fixture, "DELETE", "/api/learning/node").last().getJSONObject("body")
            assertEquals(setOf("id", "profile"), deleteBody.keys().asSequence().toSet())
            assertEquals("deploy", deleteBody.getString("id"))
            assertEquals("default", deleteBody.getString("profile"))
            compose.onNodeWithTag("learning-undo").assertHasClickAction().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-delete-banner").fetchSemanticsNodes().isEmpty() }
            awaitRow("deploy")
            val restore = requests(fixture, "POST", "/api/plugins/beacon/mobile/learning/restore").last()
            assertEquals("beacon_profile=default", restore.getString("query"))
            val restoreBody = restore.getJSONObject("body")
            assertEquals(setOf("name"), restoreBody.keys().asSequence().toSet())
            assertEquals("deploy", restoreBody.getString("name"))
        } finally {
            finish(store, fixture)
        }
    }

    /** The app before row 240 asked first; answering it there lets these two cases reach the same state on both. */
    private fun deleteSkill(id: String) {
        compose.onNodeWithTag("learning-timeline-delete-$id", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitForIdle()
        if (compose.onAllNodesWithTag("learning-delete-confirm").fetchSemanticsNodes().isNotEmpty()) compose.onNodeWithTag("learning-delete-confirm").performClick()
    }

    @Test fun theUndoOfADeletedSkillOutlivesARebuiltWindow() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            val window = StateRestorationTester(compose)
            window.setContent { NativeLocalization("en") { BeaconTheme { HermesLearningPage(vm) } } }
            awaitRow("deploy")
            deleteSkill("deploy")
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-delete-banner").fetchSemanticsNodes().isNotEmpty() }
            // What a turn or an unfold does to the page.
            window.emulateSavedInstanceStateRestore()
            compose.waitForIdle()
            // A delete Hermes refuses must leave that Undo where it is.
            fixture.rejectLearningDelete = true
            awaitRow(memoryId)
            deleteSkill(memoryId)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-action-banner").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-undo").assertIsDisplayed().performClick()
            awaitRow("deploy")
            assertEquals("deploy", requests(fixture, "POST", "/api/plugins/beacon/mobile/learning/restore").last().getJSONObject("body").getString("name"))
        } finally {
            finish(store, fixture)
        }
    }

    @Test fun aRefusedDeleteSaysHermesReason() {
        val fixture = NativeExperienceFixture().apply { rejectLearningDelete = true }
        val (store, vm) = install(fixture)
        try {
            show(vm)
            awaitRow("deploy")
            deleteSkill("deploy")
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-action-banner").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(compose.onAllNodesWithText("Synthetic delete refused", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        } finally {
            finish(store, fixture)
        }
    }

    @Test fun swipeMemoryDeleteConfirmsPermanentRemovalAndShowsNoUndo() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            show(vm)
            awaitRow(memoryId)
            compose.onNodeWithTag("learning-timeline-row-$memoryId", useUnmergedTree = true).performScrollTo().performTouchInput { swipeLeft() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-delete-confirm").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(compose.onAllNodesWithText("Delete this memory?", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            assertTrue(compose.onAllNodesWithText("This cannot be undone.", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("learning-delete-confirm").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-timeline-row-$memoryId", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-action-banner").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(compose.onAllNodesWithText("Memory deleted", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            assertEquals(0, compose.onAllNodesWithTag("learning-undo").fetchSemanticsNodes().size)
            assertEquals(0, compose.onAllNodesWithTag("learning-delete-banner").fetchSemanticsNodes().size)
            compose.runOnIdle {
                assertFalse(fixture.learningNodes.any { it.optString("id") == memoryId })
                assertFalse(fixture.archivedLearningNodes.containsKey(memoryId))
            }
        } finally {
            finish(store, fixture)
        }
    }

    @Test fun constellationSwitchKeepsTheGraphAndTimelineReturn() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            show(vm)
            awaitRow("deploy")
            compose.onNodeWithTag("learning-view-constellation").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-graph").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-view-constellation").assertIsSelected()
            compose.onNodeWithTag("learning-page-constellation").assertIsDisplayed()
            assertEquals(0, compose.onAllNodesWithTag("learning-timeline").fetchSemanticsNodes().size)
            compose.onNodeWithTag("learning-view-timeline").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-timeline").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-view-timeline").assertIsSelected()
        } finally {
            finish(store, fixture)
        }
    }

    private fun awaitTag(tag: String) = compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    /**
     * The page brings the note up some frames after it opens, so its place is waited for; returns its top. Measured by the note's own place and size:
     * boundsInRoot is cut to what shows, so it lies in the page before anything has scrolled.
     */
    private fun awaitNoteWhole(index: Int, how: String): Float {
        awaitTag("memory-note-$index")
        val page = compose.onNodeWithTag("memory-page").fetchSemanticsNode().boundsInRoot
        fun note() = compose.onNodeWithTag("memory-note-$index").fetchSemanticsNode().let { it.positionInRoot.y to it.positionInRoot.y + it.size.height }
        fun whole() = note().let { (top, bottom) -> top >= page.top && bottom <= page.bottom && bottom > top }
        runCatching { compose.waitUntil(5_000) { whole() } }
        assertTrue("the note stands whole in the page $how: ${note()} in $page", whole())
        compose.onNodeWithText("Last line of $index", substring = true).assertIsDisplayed()
        return note().first
    }


    /** Row 422: one Back from whatever a star opened, also when the window was rebuilt or Android ended Beacon meanwhile. */
    @Test fun oneBackFromAStarReturnsToTheConstellation() {
        dev.hermes.android.ui.MediaCache.clear() // as after a start of Beacon: the notes' words come in after the page
        val fixture = NativeExperienceFixture()
        fixture.listedLearnedSkill = "deploy"
        val notes = List(14) { "Synthetic note $it\nFirst line\nSecond line\nThird line\nLast line of $it" }
        fixture.memoryNotes["memory"] = notes.joinToString("\n\u00a7\n")
        val memoryStar = "memory:memory:13:" + noteDigest(notes[13]).take(12)
        fixture.learningNodes += JSONObject().put("id", memoryStar).put("label", "Synthetic note 13").put("kind", "memory").put("category", "memory").put("memorySource", "memory")
        var handle = SavedStateHandle()
        var (store, vm) = install(fixture, handle)
        var shown by mutableStateOf(vm)
        var up by mutableStateOf(true)
        // The page answers Back a moment after the press.
        fun backToLearning(how: String) {
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            runCatching { compose.waitUntil(3_000) { vm.ui.value.morePage == "Learning" } }
            assertEquals("one Back $how", "Learning", vm.ui.value.morePage)
        }
        fun awaitOpened(page: String, how: String) {
            assertEquals("the $page page is open $how", page, vm.ui.value.morePage)
            if (page == "Skills") {
                runCatching { awaitTag("skill-edit") }
                val skills = vm.phoneSettings.skills.value
                assertTrue("the skill's instructions are read $how: selected=${skills.selected?.name} words=${skills.content != null} loading=${skills.loading} error=${skills.error}",
                    compose.onAllNodesWithTag("skill-edit").fetchSemanticsNodes().isNotEmpty())
                assertEquals("the star's skill document is open $how", "deploy", vm.phoneSettings.skills.value.selected?.name)
                assertTrue("it was opened from the star, not the list $how", vm.phoneSettings.skills.value.alone)
            } else {
                awaitNoteWhole(13, how) // the last note stops where the page ends, not at the top
            }
        }
        try {
            compose.setContent { if (up) NativeLocalization("en") { BeaconTheme { MoreScreen(shown) } } }
            compose.runOnIdle { vm.more("Learning") }
            awaitTag("learning-view-constellation")
            compose.onNodeWithTag("learning-view-constellation").performClick()
            for (rebuilt in listOf(false, true)) for ((star, page) in listOf("deploy" to "Skills", memoryStar to "Memory")) {
                awaitTag("learning-node:$star")
                compose.onNodeWithTag("learning-node:$star").performScrollTo().performClick()
                compose.waitUntil(5_000) { vm.ui.value.morePage == page }
                awaitOpened(page, "before window rebuilt $rebuilt")
                if (rebuilt) { compose.runOnIdle { up = false }; compose.waitForIdle(); compose.runOnIdle { up = true }; compose.waitForIdle() }
                awaitOpened(page, "after window rebuilt $rebuilt")
                backToLearning("from $page, window rebuilt $rebuilt")
                awaitTag("learning-page-constellation")
                compose.onNodeWithTag("learning-view-constellation").assertIsSelected()
            }
            for ((star, page) in listOf("deploy" to "Skills", memoryStar to "Memory")) {
                awaitTag("learning-node:$star")
                compose.onNodeWithTag("learning-node:$star").performScrollTo().performClick()
                compose.waitUntil(5_000) { vm.ui.value.morePage == page }
                awaitOpened(page, "before Android ended Beacon")
                val kept = SavedStateHandle(handle.keys().associateWith { handle.get<Any?>(it) })
                val left = store
                compose.runOnIdle { up = false } // Android ends the window with the process: the page is drawn anew, so its own first reads run again.
                compose.waitForIdle()
                compose.runOnUiThread { left.clear() }
                install(fixture, kept).let { store = it.first; vm = it.second }
                handle = kept
                compose.runOnIdle { shown = vm; up = true }
                compose.waitForIdle()
                awaitOpened(page, "after Android ended Beacon")
                backToLearning("after Android ended Beacon from $page")
                awaitTag("learning-page-constellation")
                compose.onNodeWithTag("learning-view-constellation").assertIsSelected()
            }
        } finally {
            finish(store, fixture)
        }
    }

    /** Row 422: a memory's star opens the page at that note, in the tab that holds it, with all its lines. */
    @Test fun aMemoryStarOpensAtItsNote() {
        dev.hermes.android.ui.MediaCache.clear() // as after a start of Beacon: the notes' words come in after the page
        val fixture = NativeExperienceFixture()
        val notes = List(14) { "Synthetic note $it\nFirst line\nSecond line\nThird line\nLast line of $it" }
        fixture.memoryNotes["user"] = notes.joinToString("\n§\n")
        val star = "memory:profile:12:" + noteDigest(notes[11]).take(12)
        fixture.learningNodes += JSONObject().put("id", star).put("label", "Synthetic note 11").put("kind", "memory").put("category", "memory").put("memorySource", "profile")
        val (store, vm) = install(fixture)
        try {
            compose.setContent { NativeLocalization("en") { BeaconTheme { MoreScreen(vm) } } }
            compose.runOnIdle { vm.more("Learning") }
            awaitTag("learning-view-constellation")
            compose.onNodeWithTag("learning-view-constellation").performClick()
            awaitTag("learning-node:$star")
            compose.onNodeWithTag("learning-node:$star").performScrollTo().performClick()
            val top = awaitNoteWhole(11, "from its star")
            assertTrue("it is the first thing there", top < compose.onNodeWithTag("memory-page").fetchSemanticsNode().boundsInRoot.center.y)
        } finally {
            finish(store, fixture)
        }
    }

    /** Row 422: after the owner touches a star's Memory page, deleting another note never pulls the page back to the starred one. */
    @Test fun deletingANoteAboveAStarredNoteLeavesTheMemoryPageWhereItIs() {
        val fixture = NativeExperienceFixture()
        val notes = List(14) { "Synthetic note $it\nFirst line\nSecond line\nThird line\nLast line of $it" }
        fixture.memoryNotes["memory"] = notes.joinToString("\n\u00a7\n")
        val star = "memory:memory:13:" + noteDigest(notes[13]).take(12)
        fixture.learningNodes += JSONObject().put("id", star).put("label", "Synthetic note 13").put("kind", "memory").put("category", "memory").put("memorySource", "memory")
        val (store, vm) = install(fixture)
        var up by mutableStateOf(true)
        fun topStays(how: String) {
            val page = compose.onNodeWithTag("memory-page").fetchSemanticsNode().boundsInRoot
            // Their own places: boundsInRoot is empty for a note the page does not show.
            fun note(index: Int) = compose.onNodeWithTag("memory-note-$index").fetchSemanticsNode().let { Rect(it.positionInRoot, it.size.toSize()) }
            val first = note(0)
            val starred = note(12)
            assertTrue("the top note stays on screen $how: $first in $page", first.bottom > page.top && first.top < page.bottom)
            assertTrue("the starred note stays below the page $how: $starred in $page", starred.top >= page.bottom)
        }
        try {
            compose.setContent { if (up) NativeLocalization("en") { BeaconTheme { MoreScreen(vm) } } }
            compose.runOnIdle { vm.more("Learning") }
            awaitTag("learning-view-constellation")
            compose.onNodeWithTag("learning-view-constellation").performClick()
            awaitTag("learning-node:$star")
            compose.onNodeWithTag("learning-node:$star").performScrollTo().performClick()
            awaitNoteWhole(13, "from its star")
            // The scroll TalkBack asks for, and then time for it: performScrollTo asks again without letting any pass, so here the list never started to move.
            compose.onNodeWithTag("memory-page").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -20_000f) }
            compose.waitUntil("the page scrolls to its first note", 5_000) { compose.onNodeWithTag("memory-note-delete-0").isDisplayed() }
            compose.waitForIdle()
            compose.onNodeWithTag("memory-note-delete-0").performClick()
            compose.waitUntil(5_000) { fixture.memoryNotes["memory"]?.startsWith("Synthetic note 1\n") == true && !vm.phoneSettings.memory.value.saving }
            compose.waitForIdle()
            topStays("after deleting a note above it")
            compose.runOnIdle { up = false }
            compose.waitForIdle()
            compose.runOnIdle { up = true }
            compose.waitForIdle()
            topStays("after a rebuilt window")
        } finally {
            finish(store, fixture)
        }
    }

    /** Row 422: the card in Settings is a picture of the stars, and a tap on it opens the page. */
    @Test fun theSettingsCardShowsStarsOnlyAndOpensThePage() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            compose.setContent { NativeLocalization("en") { BeaconTheme { HermesHomeInsights(vm) } } }
            awaitTag("learning-settings-constellation")
            compose.waitForIdle()
            assertEquals("no star answers there", 0, compose.onAllNodesWithTag("learning-node:deploy", useUnmergedTree = true).fetchSemanticsNodes().size)
            compose.onNodeWithTag("learning-settings-constellation").performClick()
            compose.runOnIdle { assertEquals("Learning", vm.ui.value.morePage) }
        } finally {
            finish(store, fixture)
        }
    }

    /** Row 422, Arabic: the tap areas stood mirrored to the stars that were drawn. */
    @Test fun aStarAnswersWhereItIsDrawnInArabic() {
        val fixture = NativeExperienceFixture()
        val (store, vm) = install(fixture)
        try {
            var rtl by mutableStateOf(false)
            compose.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) { NativeLocalization("en") { BeaconTheme { HermesLearningPage(vm) } } }
            }
            awaitTag("learning-view-constellation")
            compose.onNodeWithTag("learning-view-constellation").performClick()
            awaitTag("learning-node:deploy")
            fun places() = listOf("deploy", memoryId, "untimed").map { compose.onNodeWithTag("learning-node:$it").fetchSemanticsNode().boundsInRoot }
            compose.waitForIdle()
            val drawn = places()
            compose.runOnIdle { rtl = true }
            compose.waitForIdle()
            assertEquals("the sky is drawn the same way round in every language", drawn, places())
        } finally {
            finish(store, fixture)
        }
    }

    @Test fun refusedSaveKeepsDraftAndRefusedUndoShowsNoFalseSuccess() {
        val fixture = NativeExperienceFixture().apply { rejectLearningSave = true }
        val (store, vm) = install(fixture)
        try {
            show(vm)
            awaitRow("deploy")
            val original = fixture.learningContent.getValue("deploy")
            compose.onNodeWithTag("learning-timeline-row-deploy", useUnmergedTree = true).performScrollTo().performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-edit-content").performTextClearance()
            compose.onNodeWithTag("learning-edit-content").performTextInput("Draft that must remain")
            compose.onNodeWithTag("learning-edit-save").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-error").fetchSemanticsNodes().isNotEmpty() }
            assertTrue("Hermes' own reason", compose.onAllNodesWithText("Synthetic save conflict", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("learning-edit-content").assertTextContains("Draft that must remain", substring = true)
            compose.onNodeWithTag("learning-edit-cancel").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-edit-content").fetchSemanticsNodes().isEmpty() }
            compose.runOnIdle { assertEquals(original, fixture.learningContent["deploy"]) }

            compose.onNodeWithTag("learning-timeline-delete-deploy", useUnmergedTree = true).performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-delete-banner").fetchSemanticsNodes().isNotEmpty() }
            fixture.rejectLearningRestore = true
            compose.onNodeWithTag("learning-undo").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-delete-banner").fetchSemanticsNodes().isEmpty() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-action-banner").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(compose.onAllNodesWithText("Couldn't undo. Refresh and try again.", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            assertEquals(0, compose.onAllNodesWithTag("learning-undo").fetchSemanticsNodes().size)
            compose.runOnIdle { assertFalse(fixture.learningNodes.any { it.optString("id") == "deploy" }) }
        } finally {
            finish(store, fixture)
        }
    }
}
