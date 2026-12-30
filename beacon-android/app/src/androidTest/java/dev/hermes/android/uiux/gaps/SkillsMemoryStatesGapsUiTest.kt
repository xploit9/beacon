package dev.hermes.android.uiux.gaps

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.dp
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativeSkillContent
import dev.hermes.android.ui.NativeMemoryScreen
import dev.hermes.android.ui.NativeSkillsScreen
import dev.hermes.android.ui.NativeSkillsState
import dev.hermes.android.ui.SignInsBlock
import dev.hermes.android.ui.SettingsIconTile
import dev.hermes.android.ui.HostPlatformMismatch
import dev.hermes.android.ui.BeaconState
import dev.hermes.android.ui.rememberBeaconHues
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Skills and Memory in their less common states, driven by plain state: loading, failed, empty, saving, notices, Cancel and the draft. */
class SkillsMemoryStatesGapsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun skill(name: String, enabled: Boolean = false, needs: List<String> = emptyList()) = NativeSkill(name, "A $name skill", "general", enabled, "agent", needs)
    private class Calls { var retry = 0; var save = 0; val edits = mutableListOf<Boolean>(); val searches = mutableListOf<String>(); val drafts = mutableListOf<String>() }

    private fun skills(initial: NativeSkillsState, calls: Calls = Calls()): () -> NativeSkillsState {
        var state by mutableStateOf(initial)
        compose.showPage {
            NativeSkillsScreen(state, { calls.searches += it; state = state.copy(search = it) }, { state = state.copy(selected = it) }, {}, { _, _ -> },
                { calls.edits += it; state = state.copy(editing = it) }, { calls.drafts += it; state = state.copy(draft = it) }, { calls.save++ }, { calls.retry++ })
        }
        return { state }
    }
    private val work = NativeSkillsState(profile = "work", skills = listOf(skill("apple-notes", enabled = true), skill("work-inbox")))

    @Test fun skillCategoriesDrawTheirOwnGlyphsIncludingAnUnavailableSkill() {
        val cases = listOf(
            "code" to Icons.Rounded.Terminal, "mail" to Icons.Rounded.Mail, "research" to Icons.Rounded.TravelExplore,
            "media" to Icons.Rounded.Image, "home" to Icons.Rounded.Home, "data" to Icons.Rounded.Hub,
            "writing" to Icons.Rounded.Description, "support" to Icons.Rounded.TouchApp, "apple" to Icons.Rounded.LaptopMac,
            "autonomous-ai-agents" to Icons.Rounded.AccountTree, "creative" to Icons.Rounded.Palette, "devops" to Icons.Rounded.Dns,
            "productivity" to Icons.Rounded.TaskAlt, "social-media" to Icons.Rounded.Forum, "web" to Icons.Rounded.Language,
            "security" to Icons.Rounded.VerifiedUser, "other" to Icons.Rounded.AutoAwesome,
        )
        val rows = cases.mapIndexed { index, (category, _) -> NativeSkill("sample-$index", "Synthetic", category, true, "bundled") } +
            NativeSkill("unavailable", "Synthetic", "code", false, "bundled", requirements = listOf("$HostPlatformMismatch: darwin"))
        var reference by mutableStateOf(Icons.Rounded.Terminal)
        var unavailableRef by mutableStateOf(false)
        compose.showPage {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) { NativeSkillsScreen(NativeSkillsState(profile = "work", skills = rows), {}, {}, {}, { _, _ -> }, {}, {}, {}, {}) }
                SettingsIconTile(reference, Modifier.testTag("expected-skill-icon"), tint = if (unavailableRef) rememberBeaconHues().ink(BeaconState.Off) else null)
            }
        }
        for ((index, expected) in (cases.map { it.second } + Icons.Rounded.Terminal).withIndex()) {
            val name = if (index == cases.size) "unavailable" else "sample-$index"
            compose.runOnIdle { reference = expected; unavailableRef = index == cases.size }
            compose.onNodeWithTag("skills-page").performScrollToNode(hasTestTag("skill-row-$name"))
            val row = compose.onNodeWithTag("skill-row-$name").performScrollTo().captureToImage().asAndroidBitmap()
            val icon = compose.onNodeWithTag("expected-skill-icon").captureToImage().asAndroidBitmap()
            val x0 = with(compose.density) { 16.dp.roundToPx() } // The row is tappable to its edge; its icon stands inside.
            val y0 = (row.height - icon.height) / 2
            fun distance(a: Int, b: Int): Int = kotlin.math.abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)) +
                kotlin.math.abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)) + kotlin.math.abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b))
            val lo = icon.width / 4; val hi = icon.width * 3 / 4
            val rowBase = row.getPixel(x0, y0 + icon.height / 2)
            val iconBase = icon.getPixel(0, icon.height / 2)
            val rowMax = (lo until hi).maxOf { y -> (lo until hi).maxOf { x -> distance(row.getPixel(x0 + x, y0 + y), rowBase) } }
            val iconMax = (lo until hi).maxOf { y -> (lo until hi).maxOf { x -> distance(icon.getPixel(x, y), iconBase) } }
            var mismatch = 0
            for (y in lo until hi) for (x in lo until hi) if ((distance(row.getPixel(x0 + x, y0 + y), rowBase) > rowMax / 2) !=
                (distance(icon.getPixel(x, y), iconBase) > iconMax / 2)) mismatch++
            assertTrue("$name shows its category glyph: ink $rowMax of $iconMax, $mismatch of ${(hi - lo) * (hi - lo)} dots differ, row ${row.width}x${row.height}, icon ${icon.width}", rowMax > 10 && mismatch < (hi - lo) * (hi - lo) / 5)
            // Each picture's own strongest ink. The row's tile and the reference's are laid out by different parents, so one pixel
            // compared across both reads a tile drawn a pixel away as another colour; a faded or off-tinted row still reads different.
            fun ink(bitmap: android.graphics.Bitmap, ox: Int, oy: Int, base: Int): Int {
                val (x, y) = (lo until hi).flatMap { yy -> (lo until hi).map { xx -> xx to yy } }.maxBy { (xx, yy) -> distance(bitmap.getPixel(ox + xx, oy + yy), base) }
                return bitmap.getPixel(ox + x, oy + y)
            }
            val rowInk = ink(row, x0, y0, rowBase); val iconInk = ink(icon, 0, 0, iconBase); val apart = distance(rowInk, iconInk)
            assertTrue("$name uses the right glyph ink: row #${Integer.toHexString(rowInk)} against #${Integer.toHexString(iconInk)}, " +
                "$apart apart, tile at $x0,$y0 of ${row.width}x${row.height}, icon ${icon.width}x${icon.height}", apart < 50)
        }
    }

    // Skills: loading, failed, empty, saving

    @Test fun aFailedReadSaysWhyAndRetryReadsAgainButOnlyWhenNothingRuns() {
        val calls = Calls()
        skills(work.copy(error = "Synthetic skills failure"), calls)
        compose.onNodeWithText("Synthetic skills failure").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, calls.retry) }
        compose.onNodeWithTag("skill-row-apple-notes").assertIsDisplayed()
    }

    @Test fun whileAReadRunsThereIsNoRetryAndTheRowsStayUnderAThinBar() {
        skills(work.copy(error = "Synthetic skills failure", loading = true))
        compose.onNodeWithText("Synthetic skills failure").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithTag("settings-refreshing").assertExists()
        compose.onNodeWithTag("skill-row-apple-notes").assertIsDisplayed()
    }

    @Test fun theFirstLoadShowsPlaceholderRowsNotAnEmptyList() {
        skills(NativeSkillsState(profile = "work", loading = true))
        compose.onNodeWithTag("settings-skeleton").assertIsDisplayed()
        compose.onNodeWithText("No skills yet").assertDoesNotExist()
        compose.onNodeWithText("No matching skills").assertDoesNotExist()
        compose.onNodeWithTag("skills-counts").assertDoesNotExist()
    }

    @Test fun noSkillsAtAllSaysNoSkillsYetWithoutAClearAction() {
        skills(NativeSkillsState(profile = "work"))
        compose.onNodeWithText("No skills yet").assertIsDisplayed()
        compose.onNodeWithText("Clear search").assertDoesNotExist()
        compose.onNodeWithTag("skills-counts").assertIsDisplayed()
    }

    /** Row 295: a failed read with an empty list saved doesn't know that there is nothing. */
    @Test fun aFailedReadNeverCallsAnEmptySavedListEmpty() {
        var page by mutableStateOf("skills")
        compose.showPage {
            when (page) {
                "skills" -> NativeSkillsScreen(NativeSkillsState(profile = "work", error = "Synthetic failure"), {}, {}, {}, { _, _ -> }, {}, {}, {}, {})
                "memory" -> NativeMemoryScreen(NativeMemoryState("s", documents = listOf(doc(content = "")), error = "Synthetic failure"), {}, {}, {}, {})
                else -> SignInsBlock(emptyList(), "Synthetic failure") {}
            }
        }
        for ((name, claim) in listOf("skills" to "No skills yet", "memory" to "No notes yet", "sign-ins" to "No sign-ins yet")) {
            compose.runOnIdle { page = name }
            compose.onNodeWithText("Synthetic failure").assertIsDisplayed()
            compose.onNodeWithText(claim).assertDoesNotExist()
        }
    }

    @Test fun aSearchWithNoMatchOffersClearSearchWhichAlsoResetsTheFilter() {
        val calls = Calls()
        val read = skills(work, calls)
        compose.onNodeWithTag("skills-filter-needs-setup").performScrollTo().performClick()
        compose.onNodeWithText("No matching skills").assertIsDisplayed()
        compose.onNodeWithTag("skills-filter-needs-setup").assertIsSelected()
        compose.onNodeWithText("Clear search").performClick()
        compose.onNodeWithText("No matching skills").assertDoesNotExist()
        compose.onNodeWithTag("skills-filter-all").assertIsSelected()
        compose.onNodeWithTag("skill-row-work-inbox").assertIsDisplayed()
        compose.runOnIdle { assertEquals("Clear search also clears the typed search", "", read().search); assertEquals("", calls.searches.last()) }
    }

    @Test fun savingKeepsTheRowsAndTurnsTheSwitchesOffWithoutAPill() {
        skills(work.copy(saving = true))
        compose.onNodeWithText("Saving skill…").assertDoesNotExist()
        compose.onNodeWithTag("settings-refreshing").assertExists()
        compose.onNodeWithTag("skill-row-apple-notes").assertIsDisplayed()
        compose.onNodeWithContentDescription("Enable apple-notes").assertIsNotEnabled()
    }

    @Test fun everyNoticeReadsAsAWarningRowNotASuccessPill() {
        // 433 removed the success-pill branch: no notice reads as success, even one that sounds like it.
        var state by mutableStateOf(work.copy(notice = "Saved. New chats use this change."))
        compose.showPage { NativeSkillsScreen(state, {}, {}, {}, { _, _ -> }, {}, {}, {}, {}) }
        compose.onNode(hasText("Saved. New chats use this change.") and hasAnyAncestor(hasTestTag("settings-section:"))).assertExists()
        compose.runOnIdle { state = work.copy(notice = "The skill name already exists") }
        compose.onNode(hasText("The skill name already exists") and hasAnyAncestor(hasTestTag("settings-section:"))).assertExists()
        compose.runOnIdle { state = work.copy(notice = "") }
        compose.onNodeWithText("The skill name already exists").assertDoesNotExist()
    }

    @Test fun aWarningThatMentionsSavedStillReadsAsAWarning() {
        skills(work.copy(notice = "This skill could not be saved"))
        compose.onNode(hasText("This skill could not be saved") and hasAnyAncestor(hasTestTag("settings-section:"))).assertExists()
    }

    // 433 made every save quiet: the instructions editor shows the saved text, so nothing above the list says it. The notice this
    // suite used to feed here is a pill no save can produce any more, and DefectsTest keeps that wording out of androidTest.

    // Skills: editing the instructions

    private val editing = NativeSkillsState(
        profile = "work", skills = listOf(skill("work-inbox")), selected = skill("work-inbox"), content = NativeSkillContent("work-inbox", "Steps"), editing = true, draft = "Steps",
    )

    @Test fun saveNeedsARealChangeAndCancelLeavesTheEditor() {
        val calls = Calls()
        val read = skills(editing, calls)
        compose.onNodeWithText("Save instructions").performScrollTo().assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasText("Steps")).performTextReplacement("Steps, then verify")
        // A synthetic touch can land on the sliding keyboard; the enabled check proves the button, then its onClick runs directly.
        compose.onNodeWithText("Save instructions").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(1, calls.save); assertEquals("Steps, then verify", read().draft) }
        compose.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(listOf(false), calls.edits); assertFalse(read().editing) }
        compose.onNodeWithTag("skill-edit").performScrollTo().assertIsDisplayed()
    }

    @Test fun anEmptyDraftCannotBeSaved() {
        skills(editing.copy(draft = ""))
        compose.onNodeWithText("Save instructions").performScrollTo().assertIsNotEnabled()
    }

    @Test fun whileSavingNeitherSaveNorCancelCanBeUsed() {
        skills(editing.copy(draft = "Steps, then verify", saving = true))
        compose.onNodeWithText("Save instructions").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
        compose.onNodeWithText("Saving skill…").assertDoesNotExist()
    }

    @Test fun aFailedSaveShowsBesideSaveOnceWithNoRetryAndNotAtThePageTop() {
        skills(editing.copy(draft = "Steps, then verify", error = "Synthetic save failure"))
        compose.onAllNodesWithText("Synthetic save failure").assertCountEquals(1)
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Save instructions").performScrollTo().assertIsEnabled()
    }

    @Test fun whenNotEditingAFailedReadShowsAtTheTopWithRetry() {
        val calls = Calls()
        skills(editing.copy(editing = false, error = "Synthetic read failure"), calls)
        compose.onNodeWithText("Synthetic read failure").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        compose.runOnIdle { assertEquals(1, calls.retry) }
    }

    // Memory

    private fun memory(initial: NativeMemoryState): () -> NativeMemoryState {
        var state by mutableStateOf(initial)
        compose.showPage { NativeMemoryScreen(state, {}, { state = state.copy(draft = it) }, {}, {}) }
        return { state }
    }
    private fun doc(target: String = "memory", content: String = "Prefers quiet places") = NativeMemoryDocument(target, content, "r1", true, 2000)

    @Test fun theFirstLoadShowsPlaceholderRowsNotAnEmptyDocument() {
        memory(NativeMemoryState("s", loading = true))
        compose.onNodeWithTag("settings-skeleton").assertIsDisplayed()
        compose.onNodeWithText("No notes yet").assertDoesNotExist()
        compose.onNodeWithTag("memory-document").assertDoesNotExist()
    }

    /** The notes and their Edit action stay usable while the refresh lands; only a save or an open draft blocks them. */
    @Test fun aLaterReadKeepsTheNotesUnderAThinBarAndKeepsEditingAvailable() {
        memory(NativeMemoryState("s", loading = true, documents = listOf(doc())))
        compose.onNodeWithText("Prefers quiet places").assertIsDisplayed()
        compose.onNodeWithTag("settings-refreshing").assertExists()
        compose.onNodeWithTag("settings-skeleton").assertDoesNotExist()
        compose.onNodeWithTag("memory-edit").assertIsEnabled()
    }

    /** A background read is not a save: the switches and rows it refreshes stay usable under the thin bar. */
    @Test fun aRefreshKeepsSkillSwitchesUsableUnderAThinBar() {
        skills(work.copy(loading = true))
        compose.onNodeWithTag("settings-refreshing").assertExists()
        compose.onNodeWithContentDescription("Enable apple-notes").assertIsEnabled()
        compose.onNodeWithTag("skill-row-apple-notes").assertIsEnabled()
    }

    @Test fun aFailedReadIsARowWithoutRetry() {
        memory(NativeMemoryState("s", documents = listOf(doc()), error = "Synthetic memory failure"))
        compose.onNodeWithText("Synthetic memory failure").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Prefers quiet places").assertIsDisplayed()
    }

    @Test fun aFailedSaveWhileEditingSaysWhyAndCanSaveAgain() {
        memory(NativeMemoryState("s", documents = listOf(doc()), editing = "memory", draft = "Prefers quiet places, near water", error = "Synthetic memory failure"))
        compose.onNodeWithText("Synthetic memory failure").assertIsDisplayed()
        compose.onNodeWithText("Save notes").assertIsEnabled()
    }

    @Test fun whileSavingTheButtonsSayAndStayOff() {
        memory(NativeMemoryState("s", documents = listOf(doc()), editing = "memory", draft = "Prefers quiet places, near water", saving = true))
        compose.onNodeWithText("Saving…").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Cancel edit").assertIsNotEnabled()
        compose.onNodeWithTag("settings-refreshing").assertExists()
    }
}
