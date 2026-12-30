package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativeSkillContent
import dev.hermes.android.ui.NativeSkillsScreen
import dev.hermes.android.ui.NativeSkillsState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SkillsPhoneUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** A tap or a key while the keyboard is still rising lands elsewhere than a person's would. */
    private fun keyboardStands() {
        var last = -1
        compose.waitUntil(10_000) {
            val now = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
            val still = now > 0 && now == last; last = now; android.os.SystemClock.sleep(100); still
        }
        compose.waitForIdle()
    }

    @Test fun setupFilterShowsOnlyBlockedSkillsAndLongEditorHasBoundedHeight() {
        val ready = NativeSkill("ready-skill", "Ready description", "general", true, "agent")
        val needs = NativeSkill("needs-skill", "Setup description", "general", false, "agent", listOf("Set WORK_API_KEY on the host"))
        var state by mutableStateOf(NativeSkillsState(profile = "work", skills = listOf(needs, ready)))
        var density = 1f
        compose.setContent {
            density = LocalDensity.current.density
            MaterialTheme {
                NativeSkillsScreen(state, { state = state.copy(search = it) }, {}, {}, { _, _ -> }, {}, {}, {}, {})
            }
        }
        // The counts are figures with labels, not a sentence.
        compose.onNode(hasText("Installed") and hasText("2")).assertExists()
        compose.onNode(hasText("Enabled") and hasText("1") and !isSelectable()).assertExists()
        compose.onNode(hasText("Needs setup") and hasText("1")).assertExists()
        compose.onNodeWithTag("skills-filter-needs-setup").performScrollTo().performClick()
        compose.onNodeWithTag("skills-filter-needs-setup").assertIsSelected()
        compose.onNodeWithTag("skill-row-needs-skill").assertExists()
        compose.onNodeWithTag("skill-row-ready-skill").assertDoesNotExist()
        // Rows read as names; the slug stays the test tag and the switch's description.
        compose.onNodeWithText("Needs Skill").assertExists()
        compose.onNode(hasText("Needs setup") and hasAnyAncestor(hasTestTag("skill-row-needs-skill")), useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Enabled · Setup ready").assertDoesNotExist()
        compose.runOnIdle {
            state = state.copy(selected = needs, content = NativeSkillContent(needs.name, "Original"), editing = true, draft = (1..1000).joinToString("\n") { "Instruction $it" })
        }
        val field = compose.onNodeWithText("Skill instructions").performScrollTo().fetchSemanticsNode()
        assertTrue("Long instructions must scroll inside the bounded editor", field.layoutInfo.coordinates.size.height < 800 * density)
    }

    @Test fun theSearchRisesWithTheFirstLetterSoItsHitsStandAboveTheKeyboard() {
        var state by mutableStateOf(NativeSkillsState(profile = "work", skills = (10..39).map { NativeSkill("tide-$it", "Skill $it", "general", true, "agent") }))
        var density = 1f
        compose.setContent {
            density = LocalDensity.current.density
            MaterialTheme { NativeSkillsScreen(state, { state = state.copy(search = it) }, {}, {}, { _, _ -> }, {}, {}, {}, {}, hub = { Box(Modifier.fillMaxWidth().height(500.dp)) }) }
        }
        val page = compose.onNodeWithTag("skills-page").performScrollToNode(hasTestTag("skills-search"))
        val field = compose.onNodeWithTag("skills-search")
        fun depth() = field.fetchSemanticsNode().boundsInRoot.top - page.fetchSemanticsNode().boundsInRoot.top
        assertTrue("The field stands down its page", depth() > 200 * density)
        field.performClick().performTextInput("tide")
        compose.waitUntil(10_000) { depth() < 32 * density }
        compose.onNodeWithTag("skill-row-tide-10").assertIsDisplayed()
    }

    @Test fun aSkillFromFarDownTheListOpensAtItsTopAndTheListKeepsItsPlace() {
        val skills = (10..69).map { NativeSkill("tide-$it", "Skill $it", "general", true, "agent") }
        var state by mutableStateOf(NativeSkillsState(profile = "work", skills = skills))
        compose.setContent {
            MaterialTheme { NativeSkillsScreen(state, {}, { state = state.copy(selected = it, content = NativeSkillContent(it.name, (1..80).joinToString("\n\n") { line -> "Line $line" })) },
                { state = state.copy(selected = null, content = null) }, { _, _ -> }, {}, {}, {}, {}) }
        }
        compose.onNodeWithTag("skills-page").performScrollToNode(hasTestTag("skill-row-tide-60"))
        compose.onNodeWithTag("skill-row-tide-60").performClick()
        compose.onNodeWithContentDescription("Enable tide-60").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(selected = null, content = null) }
        compose.onNodeWithTag("skill-row-tide-60").assertIsDisplayed()
    }

    @Test fun hubSkillDetailRemoveIsBusyInItsRowAndShowsARefusalUnderIt() {
        val skill = NativeSkill("git-open", "Opens a repository", "code", true, "hub")
        var state by mutableStateOf(NativeSkillsState(profile = "work", skills = listOf(skill), selected = skill, content = NativeSkillContent(skill.name, "# Git open")))
        var removes = 0
        compose.setContent {
            MaterialTheme {
                NativeSkillsScreen(state, { state = state.copy(search = it) }, {}, {}, { _, _ -> }, {}, {}, {}, {}, onRemove = { removes++ })
            }
        }
        compose.onNodeWithTag("skills-page").performScrollToNode(hasTestTag("skill-remove"))
        compose.onNodeWithTag("skill-remove").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Remove this skill?").assertExists()
        compose.onNodeWithTag("skill-remove-confirm").performClick()
        compose.runOnIdle { assertEquals(1, removes) }
        compose.runOnIdle { state = state.copy(removing = "git-open") }
        compose.onNodeWithTag("skill-remove").assertIsNotEnabled().assertTextContains("Removing")
        compose.onNodeWithTag("skill-remove").performClick()
        compose.onAllNodesWithText("Remove this skill?").assertCountEquals(0)
        compose.runOnIdle { state = state.copy(removing = null, removeError = "git-open" to "'git-open' is not a hub-installed skill (may be a builtin)") }
        compose.onNodeWithText("'git-open' is not a hub-installed skill (may be a builtin)").assertExists()
        compose.onNodeWithTag("skill-remove").assertIsEnabled()
        compose.onNodeWithTag("skill-remove").performClick()
        compose.onNodeWithTag("skill-remove-confirm").performClick()
        compose.runOnIdle { assertEquals(2, removes) }
    }

    @Test fun readToggleAndEditAreRealCallbacksAndFailedSaveRetainsDraft() {
        val skill = NativeSkill("inbox", "Read the work inbox", "productivity", false, "agent")
        var toggled = false
        var saved = ""
        compose.setContent {
            var state by remember { mutableStateOf(NativeSkillsState(profile = "work", skills = listOf(skill))) }
            MaterialTheme {
                NativeSkillsScreen(state, { state = state.copy(search = it) },
                    { state = state.copy(selected = it, content = NativeSkillContent(it.name, "Sign in to the work inbox first.")) },
                    { state = state.copy(selected = null, content = null, editing = false) },
                    { selected, enabled -> toggled = enabled; val updated = selected.copy(enabled = enabled); state = state.copy(skills = listOf(updated), selected = state.selected?.let { updated }) },
                    { state = state.copy(editing = it, draft = state.content?.content.orEmpty()) },
                    { state = state.copy(draft = it) },
                    { saved = state.draft; state = state.copy(error = "Host rejected the instructions. Review the skill and retry.") }, {})
            }
        }
        compose.onNodeWithContentDescription("Enable inbox").performClick()
        compose.runOnIdle { assertTrue(toggled) }
        compose.onNodeWithTag("skill-row-inbox").assertExists()
        compose.onNodeWithText("Enabled · Setup ready").assertDoesNotExist()
        compose.onNodeWithText("Read & adjust").assertDoesNotExist()
        compose.onNodeWithTag("skill-row-inbox").performClick()
        compose.onNodeWithText("Sign in to the work inbox first.").assertExists()
        compose.onNodeWithText("Edit instructions").performScrollTo().performClick()
        compose.onNodeWithText("Skill instructions").performScrollTo().performTextReplacement("Use the shared work inbox.")
        keyboardStands()
        compose.onNodeWithText("Save instructions").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("Use the shared work inbox.", saved) }
        compose.onNodeWithText("Use the shared work inbox.").assertExists()
        compose.onNodeWithText("Host rejected the instructions. Review the skill and retry.").assertExists()
    }
}
