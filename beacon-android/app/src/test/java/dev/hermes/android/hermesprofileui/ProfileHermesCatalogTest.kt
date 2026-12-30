package dev.hermes.android.hermesprofileui

import dev.hermes.android.ui.ProfileHermesHelperEffortSpec
import dev.hermes.android.ui.ProfileHermesHumanDelayChoices
import dev.hermes.android.ui.ProfileHermesLearningModelSpec
import dev.hermes.android.ui.ProfileHermesAllSpecs
import dev.hermes.android.ui.ProfileHermesMoaModelTasks
import dev.hermes.android.ui.ProfileHermesMoreGroups
import dev.hermes.android.ui.PROFILE_HERMES_MORE_ROUTE
import dev.hermes.android.ui.ProfileHermesNewChatKeys
import dev.hermes.android.ui.ProfileHermesRareSpecs
import dev.hermes.android.ui.ProfileHermesStrings
import dev.hermes.android.ui.ProfileHermesUsefulSpecs
import dev.hermes.android.ui.ProfileHermesVitalSpecs
import dev.hermes.android.ui.canonicalNativeHermesHome
import dev.hermes.android.ui.normalized
import dev.hermes.android.ui.modelSearchMatches
import dev.hermes.android.ui.profileHermesAppliesToNewChats
import dev.hermes.android.ui.profileHermesIsMoreSetting
import dev.hermes.android.ui.profileHermesMoreGroup
import dev.hermes.android.ui.profileSettingRoute
import dev.hermes.android.ui.profileRouteSelectsActiveProfile
import dev.hermes.android.ui.profileSettingSearchEntries
import dev.hermes.android.ui.profileHermesIsManagedConfig
import dev.hermes.android.ui.profileHermesSpec
import dev.hermes.android.ui.profileHelperTaskLabel
import dev.hermes.android.ui.profileHelperTasks
import dev.hermes.android.ui.profileHermesModelBinding
import dev.hermes.android.ui.profileSameAsMainModel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProfileHermesCatalogTest {
    private val immediateSettingIds = setOf(
        "fallback_providers", "agent.image_input_mode", "compression.idle_compact_after_seconds", "compression.enabled",
        "compression.threshold", "compression.target_ratio", "compression.protect_last_n", "compression.tail_mode",
        "memory.provider", "checkpoints.enabled", "terminal.backend",
    )

    @Test fun delegationInReasoningByTaskUsesTheMainModelsLadderWhenInherited() {
        assertEquals("delegation", profileHelperTasks().first().task)
        assertEquals("delegation.reasoning_effort", profileHelperTasks().first().effortKey)
        val editor = listOf(".", "app", "beacon-android/app").map {
            File(it, "src/main/java/dev/hermes/android/ui/NativeProfileHermesModels.kt")
        }.first { it.isFile }.readText().substringAfter("fun ProfileHermesHelperEffortSheet(")
        assertTrue(editor.contains("profileHermesReasoningStops(groups, model, main)"))
    }

    @Test fun profileHoldsTheExactElevenVitalSettings() {
        assertEquals(listOf(2, 3, 4, 5, 6, 8, 32, 33, 35, 43, 44), ProfileHermesVitalSpecs.map { it.row })
        assertEquals(11, ProfileHermesVitalSpecs.map { it.id }.distinct().size)
        assertFalse(ProfileHermesVitalSpecs.any { it.row == 7 || it.row == 14 })
    }

    @Test fun moreHoldsTheExactThirtyTwoUsefulRowsWithRowSevenAndFourteenInTheirSheets() {
        assertEquals(listOf("Replies", "Helper models", "Chat titles", "Memory", "Long chats", "Approvals", "Tools and files", "Voice", "Schedules", "Privacy", "Chats"), ProfileHermesMoreGroups.keys.toList())
        assertEquals(
            mapOf(
                "Replies" to listOf(18, 9, 36),
                "Helper models" to listOf(10, 11, 12, 13, 15),
                "Chat titles" to listOf(16, 17),
                "Memory" to listOf(45, 46, 47, 48),
                "Long chats" to listOf(50, 51),
                "Approvals" to listOf(64, 65, 66, 67),
                "Tools and files" to listOf(57, 19, 58, 59),
                "Voice" to listOf(77, 78),
                "Schedules" to listOf(80),
                "Privacy" to listOf(83, 84, 85),
                "Chats" to listOf(88, 89),
            ),
            ProfileHermesMoreGroups.mapValues { (_, rows) -> rows.map { it.row } },
        )
        assertEquals(32, ProfileHermesUsefulSpecs.size)
        assertEquals(7, ProfileHermesLearningModelSpec.row)
        assertEquals(14, ProfileHermesHelperEffortSpec.row)
        assertFalse(ProfileHermesUsefulSpecs.any { it.row == 7 || it.row == 14 })
        assertEquals(
            listOf(7, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 36, 45, 46, 47, 48, 50, 51, 57, 58, 59, 64, 65, 66, 67, 77, 78, 80, 83, 84, 85, 88, 89),
            (ProfileHermesUsefulSpecs + ProfileHermesLearningModelSpec + ProfileHermesHelperEffortSpec).map { it.row }.sorted(),
        )
    }

    @Test fun advancedHoldsTheExactFortyOneRareRows() {
        assertEquals(
            listOf(20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 37, 38, 39, 40, 41, 42, 49, 52, 53, 54, 60, 61, 62, 68, 69, 70, 71, 72, 91, 73, 74, 75, 76, 79, 81, 82, 86, 87, 90),
            ProfileHermesRareSpecs.map { it.row },
        )
        assertEquals(41, ProfileHermesRareSpecs.map { it.id }.distinct().size)
    }

    @Test fun everySettingHasADirectSearchRouteAndTheFollowupRowsStayFindable() {
        val entries = profileSettingSearchEntries()
        val allSettings = ProfileHermesVitalSpecs + ProfileHermesUsefulSpecs + ProfileHermesLearningModelSpec + ProfileHermesHelperEffortSpec + ProfileHermesRareSpecs
        allSettings.forEach { spec ->
            val route = canonicalNativeHermesHome(profileSettingRoute(spec.id))?.first ?: profileSettingRoute(spec.id)
            assertTrue("Missing search ${spec.id}", entries.any { it.label == spec.label && it.route == route })
        }
        assertEquals((457..469).toSet(), entries.filter { it.row in 457..469 }.mapNotNull { it.row }.toSet())
        assertTrue(entries.filter { it.row in 457..469 }.all { it.route.startsWith("profile-setting:") || it.route in setOf("Profiles", "Providers & models", "Memory", "Settings", "Session checkpoints", "Schedules", "Pairing") })
        assertEquals(11, immediateSettingIds.size)
    }

    @Test fun sourceCorrectedCopyKeepsHonestLimits() {
        assertEquals(listOf("off", "natural", "custom"), ProfileHermesHumanDelayChoices)
        assertEquals("After a reconnect", profileHermesSpec("auto-speech")!!.detail)
        assertEquals("On your computer", profileHermesSpec("show-cost")!!.detail)
        assertTrue(immediateSettingIds.containsAll(setOf("fallback_providers", "agent.image_input_mode", "compression.idle_compact_after_seconds", "terminal.backend")))
        assertFalse(immediateSettingIds.any { it in ProfileHermesNewChatKeys })
        assertTrue("New chats" in ProfileHermesStrings)
        assertTrue("On your computer" in ProfileHermesStrings)
        assertTrue("After a reconnect" in ProfileHermesStrings)
        assertFalse(profileHermesIsManagedConfig(409, "auxiliary.title_generation.provider"))
        assertFalse(profileHermesIsManagedConfig(409, "__reset__"))
        assertTrue(profileHermesIsManagedConfig(409, "memory.memory_enabled"))
        assertFalse(profileHermesIsManagedConfig(400, "memory.memory_enabled"))
        assertEquals("Typing", profileHermesSpec("human-delay-mode")!!.choiceLabels["typing"])
        assertEquals("Fixed", profileHermesSpec("human-delay-mode")!!.choiceLabels["fixed"])
    }

    @Test fun everyUsefulRowLivesInItsOwnedSheetOrGroupWithoutDuplicatingRowsSevenAndFourteen() {
        val useful = ProfileHermesUsefulSpecs + ProfileHermesLearningModelSpec + ProfileHermesHelperEffortSpec
        assertEquals(34, useful.size)
        assertEquals(34, useful.map { it.id }.distinct().size)
        assertEquals(32, ProfileHermesUsefulSpecs.size)
        assertTrue(ProfileHermesUsefulSpecs.all { profileHermesIsMoreSetting(it.id) && profileHermesMoreGroup(it.id) != null })
        assertFalse(profileHermesIsMoreSetting(ProfileHermesLearningModelSpec.id))
        assertFalse(profileHermesIsMoreSetting(ProfileHermesHelperEffortSpec.id))
        assertTrue(ProfileHermesUsefulSpecs.none { it.id == "learning-model" || it.id == "helper-effort" })
        assertTrue(ProfileHermesMoreGroups.getValue("Helper models").none { it.row == 34 })
    }

    @Test fun deepLinkedProfileSettingsUseTheActiveProfileWhileMoreKeepsTheViewedProfile() {
        assertTrue(profileRouteSelectsActiveProfile(profileSettingRoute("personality"), null, "default", false))
        assertTrue(profileRouteSelectsActiveProfile(profileSettingRoute("personality"), "work", "default", false))
        assertFalse(profileRouteSelectsActiveProfile(PROFILE_HERMES_MORE_ROUTE, "work", "default", false))
        assertFalse(profileRouteSelectsActiveProfile(profileSettingRoute("personality"), "default", "default", false))
        assertFalse(profileRouteSelectsActiveProfile(profileSettingRoute("personality"), null, "default", true))
    }

    @Test fun searchFindsEverySpecAndEachFollowupRowByItsUserWords() {
        val entries = profileSettingSearchEntries()
        ProfileHermesAllSpecs.forEach { spec ->
            val route = canonicalNativeHermesHome(profileSettingRoute(spec.id))?.first ?: profileSettingRoute(spec.id)
            val entry = entries.firstOrNull { it.label == spec.label && it.route == route }
            assertTrue("Missing ${spec.id}", entry != null)
            assertTrue("Label ${spec.id}", modelSearchMatches(entry!!.label, entry.detail, entry.keywords, spec.label))
            val word = spec.keywords.split(" ").first { it.isNotBlank() }
            assertTrue("Keyword ${spec.id}", modelSearchMatches(entry.label, entry.detail, entry.keywords, word))
        }
        val followups = entries.filter { it.row in 457..469 }
        assertEquals((457..469).toSet(), followups.mapNotNull { it.row }.toSet())
        assertTrue(followups.any { "pairing" in it.keywords })
        assertTrue(followups.any { "provider" in it.keywords && "add" in it.keywords })
        assertTrue(followups.all { modelSearchMatches(it.label, it.detail, it.keywords, it.label) })
    }

    @Test fun canonicalHomesRemoveDuplicateProfileDestinationsAndKeepEverySpec() {
        val expected = mapOf(
            "remember-notes" to ("Memory" to "Memory"),
            "remember-about-you" to ("Memory" to "Memory"),
            "notes-approval" to ("Memory" to "Memory"),
            "skills-approval" to ("Memory" to "Memory"),
            "save-file-versions" to ("Session checkpoints" to "Earlier versions"),
        )
        val entries = profileSettingSearchEntries()
        for ((id, home) in expected) {
            assertTrue("$id still opens a profile setting route", entries.none { it.route == profileSettingRoute(id) })
            assertTrue("$id lost its canonical destination",
                entries.any { it.label == profileHermesSpec(id)!!.label && it.route == home.first && it.detail == home.second && it.localized })
        }
        assertEquals(86, ProfileHermesAllSpecs.size)
        assertTrue("Every profile entry localizes its copy", entries.filter { it.row in 0..100 }.all { it.localized })
        assertEquals(3, entries.count { it.row == 461 })
        assertTrue(entries.filter { it.row == 461 }.all { it.route == "Memory" && it.detail == "Memory" })
        assertEquals(listOf("Session checkpoints" to "Earlier versions"), entries.filter { it.row == 465 }.map { it.route to it.detail })
        assertEquals("Show reasoning", profileHermesSpec("show-reasoning")!!.label)
        assertEquals("In the terminal and messaging apps", profileHermesSpec("show-reasoning")!!.detail)
        assertTrue("thinking" in profileHermesSpec("show-reasoning")!!.keywords)
    }

    @Test fun newChatCopyAppearsOnlyOnSettingsThatReallyWaitForANewChat() {
        assertTrue(immediateSettingIds.none { it in ProfileHermesNewChatKeys })
        val immediateSpecs = immediateSettingIds.map { key -> ProfileHermesAllSpecs.first { spec -> key in spec.keys } }
        immediateSpecs.forEach { assertFalse(it.id, profileHermesAppliesToNewChats(it)) }
        listOf(
            "reasoning-effort", "personality", "service-tier", "memory-size", "memory-review-interval",
            "context-length", "max-turns", "text-verbosity", "custom-personalities", "remember-notes", "remember-about-you",
        ).forEach { id -> assertTrue(id, profileHermesAppliesToNewChats(profileHermesSpec(id)!!)) }
        assertEquals("On your computer", profileHermesSpec("show-cost")!!.detail)
        assertEquals("After a reconnect", profileHermesSpec("auto-speech")!!.detail)
        assertEquals(listOf("off", "natural", "custom"), profileHermesSpec("human-delay-mode")!!.choices)
    }

    @Test fun helperLabelsCoverEveryEffortPickerAndMoaSlotsStayInTheMoaSheet() {
        val tasks = profileHelperTasks()
        assertEquals(17, tasks.size)
        assertTrue(tasks.none { it.task in ProfileHermesMoaModelTasks })
        tasks.forEach { assertTrue(it.task, profileHelperTaskLabel(it.task) in ProfileHermesStrings) }
        ProfileHermesMoaModelTasks.forEach { assertTrue(it, profileHelperTaskLabel(it) in ProfileHermesStrings) }
    }

    @Test fun sameAsMainUsesTheHermesProviderForEachHelperKind() {
        listOf("vision", "goal_judge", "background_review", "moa_reference", "moa_aggregator").forEach { task ->
            assertEquals(task, "auto" to "", profileSameAsMainModel(profileHermesModelBinding(task)!!))
        }
        listOf("delegation", "cron").forEach { task ->
            assertEquals(task, "" to "", profileSameAsMainModel(profileHermesModelBinding(task)!!))
        }
    }

    @Test fun everyProfileStringExistsInAllFifteenOtherLanguages() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        val languages = catalog.keys().asSequence().filter { it != "en" }.toList()
        assertEquals(15, languages.size)
        val missing = languages.flatMap { language ->
            ProfileHermesStrings.distinct().filter { catalog.getJSONObject(language).optString(normalized(it)).isBlank() }.map { "$language \"$it\"" }
        }
        assertEquals("Untranslated: $missing", emptyList<String>(), missing)
        val placeholders = ProfileHermesStrings.filter { "{0}" in it }
        languages.forEach { language ->
            placeholders.forEach { string -> assertTrue("$language $string", catalog.getJSONObject(language).getString(normalized(string)).contains("{0}")) }
        }
    }
}
