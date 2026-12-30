package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.NativeCurator
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativeSkillUsage
import dev.hermes.android.data.WaitingChange
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * Slice 2 on a device: the waiting cards Hermes' own records become (372), the strip of what Hermes just learned (375), the
 * titled notes with their one new dot (378), and the tidy-up card (377). Every screen is the real page with the real kit.
 */
class AliveSettingsS3RowsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun showsTag(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private val waiting = listOf(
        WaitingChange("mem_1", "memory", "replace", "Memory batch: 2 changes", gist = "Prefers short replies. Keeps calls before 18:00."),
        WaitingChange("skl_2", "skills", "patch", "Skill patched: inbox-triage", name = "inbox-triage", gist = "inbox-triage · SKILL.md"),
    )

    private fun skills(list: List<NativeSkill> = emptyList()) = NativeSkillsState(profile = "me", skills = list)

    private fun skill(name: String, patchedAt: String, uses: Int = 0, state: String = "active") =
        NativeSkill(name, "Does one thing.", "code", true, "learned", usage = NativeSkillUsage(uses = uses, lastPatchedAt = patchedAt, createdAt = patchedAt, createdBy = "agent", state = state))

    private val now = java.time.Instant.now().toString()
    private val earlier = java.time.Instant.now().minusSeconds(3_600).toString()

    /** 372: two cards with their two buttons; the tap folds that one card to the row that says what happened. */
    @Test
    fun aWaitingChangeIsTwoButtonsAndOneFoldedRow() = withClientlessVm(compose) { _ ->
        val decided = mutableStateMapOf<String, Boolean>()
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                NativeLocalization("en") {
                    Surface(Modifier.fillMaxSize()) {
                        NativeSkillsScreen(
                            state = skills(listOf(skill("inbox-triage", earlier))),
                            onSearch = {}, onOpen = {}, onBack = {}, onToggle = { _, _ -> },
                            onEdit = {}, onDraft = {}, onSave = {}, onRetry = {},
                            waiting = waiting, decided = decided, onDecide = { change, approve -> decided[change.id] = approve },
                        )
                    }
                }
            }
        }
        awaitTag("waiting-for-you")
        assertTrue("the memory batch asks for its OK", showsTag("waiting-apply:mem_1"))
        assertTrue("and offers Discard beside it", showsTag("waiting-discard:mem_1"))
        assertTrue("the skill change is its own card", showsTag("waiting-apply:skl_2"))
        compose.onNodeWithTag("waiting-apply:mem_1").performClick()
        compose.waitUntil(5_000) { shows("Applied") }
        assertTrue("the decided card keeps no second button", !showsTag("waiting-apply:mem_1"))
        assertTrue("the one still waiting keeps its own", showsTag("waiting-apply:skl_2"))
    }

    /** 375: the strip sits above the list, and its dot is gone 1.5 s after it appeared. */
    @Test
    fun theJustLearnedDotClearsWhileYouLook() = withClientlessVm(compose) { _ ->
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                NativeLocalization("en") {
                    Surface(Modifier.fillMaxSize()) {
                        NativeSkillsScreen(
                            state = skills(listOf(skill("deploy-watch", now), skill("old-skill", "2025-01-01T00:00:00+00:00"))),
                            onSearch = {}, onOpen = {}, onBack = {}, onToggle = { _, _ -> },
                            onEdit = {}, onDraft = {}, onSave = {}, onRetry = {},
                        )
                    }
                }
            }
        }
        awaitTag("skills-just-learned")
        assertTrue("the skill Hermes just changed is in the strip", showsTag("just-learned:deploy-watch"))
        assertTrue("its dot says it is new here", showsTag("just-learned-dot:deploy-watch"))
        assertTrue("the year-old skill is not", !showsTag("just-learned:old-skill"))
        compose.waitUntil(6_000) { !showsTag("just-learned-dot:deploy-watch") }
    }

    /** 375: nothing new means no strip at all. */
    @Test
    fun theStripIsGoneWhenNothingIsNew() = withClientlessVm(compose) { _ ->
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                NativeLocalization("en") {
                    Surface(Modifier.fillMaxSize()) {
                        NativeSkillsScreen(
                            state = skills(listOf(skill("old-skill", "2025-01-01T00:00:00+00:00"))),
                            onSearch = {}, onOpen = {}, onBack = {}, onToggle = { _, _ -> },
                            onEdit = {}, onDraft = {}, onSave = {}, onRetry = {},
                        )
                    }
                }
            }
        }
        awaitTag("skills-counts")
        assertTrue(!showsTag("skills-just-learned"))
    }

    /** 377: the tidy-up card carries Hermes' own last and next run, its stale count and its two controls. */
    @Test
    fun theTidyUpCardReadsHermesReport() = withClientlessVm(compose) { _ ->
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                NativeLocalization("en") {
                    Surface(Modifier.fillMaxSize()) {
                        NativeSkillsScreen(
                            // The stale figure is the skills' own lifecycle word (tools/skill_usage.py), not a field of the curator route.
                            state = skills(listOf(skill("old-skill", "2025-01-01T00:00:00+00:00", state = "stale"),
                                skill("older-skill", "2025-01-02T00:00:00+00:00", state = "stale"), skill("fresh-skill", now))),
                            onSearch = {}, onOpen = {}, onBack = {}, onToggle = { _, _ -> },
                            onEdit = {}, onDraft = {}, onSave = {}, onRetry = {},
                            curator = NativeCurator(paused = false, intervalHours = 24, lastRunAt = earlier),
                            onCuratorRun = {}, onCuratorPause = {},
                        )
                    }
                }
            }
        }
        awaitTag("skills-tidy-up")
        assertTrue("the card names what it marked stale", showsTag("tidy-up-stale") && shows("2"))
        assertTrue("and offers its two controls", shows("Run now") && shows("Pause"))
        assertTrue("with the last run Hermes recorded", showsTag("tidy-up-last") && showsTag("tidy-up-next"))
    }

    /** 378: the note's first line is its title without the heading mark, and only the uncached note wears the dot. */
    @Test
    fun aNoteIsTitledAndOnlyTheNewOneIsDotted() = withClientlessVm(compose) { _ ->
        val known = "# Work hours\nCalls before 18:00."
        val fresh = "About me: Dubai on weekdays."
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                NativeLocalization("en") {
                    Surface(Modifier.fillMaxSize()) {
                        NativeMemoryScreen(
                            state = NativeMemoryState(scope = "me", documents = listOf(NativeMemoryDocument("memory", "$known\n§\n$fresh", "r1", true, 4_000)),
                                seen = mapOf("memory" to setOf(noteDigest(known)))),
                            onEdit = {}, onDraft = {}, onSave = {}, onCancel = {},
                        )
                    }
                }
            }
        }
        awaitTag("memory-document")
        assertTrue("the first line is the title, without the #", shows("Work hours"))
        assertTrue("the note added since the last visit wears the dot", showsTag("memory-new"))
        assertTrue("and the note it already knew does not", compose.onAllNodesWithTag("memory-new", useUnmergedTree = true).fetchSemanticsNodes().size == 1)
    }
}
