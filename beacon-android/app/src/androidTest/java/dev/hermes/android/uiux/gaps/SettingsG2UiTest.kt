package dev.hermes.android.uiux.gaps

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.core.json
import dev.hermes.android.ui.HermesHomeInsights
import dev.hermes.android.ui.HermesUsagePage
import dev.hermes.android.ui.NativeAdministration
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test

/** Rows 326, 388, 395, 396 and 423 on a phone, over made-up records and no client. */
class SettingsG2UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** 388: the group's heading stays at the top while its own commands scroll under it. */
    @Test fun aCommandGroupsHeadingStaysWhileItsCommandsScroll() = withClientlessVm(compose) { vm ->
        val names = (1..30).map { "synthetic-$it" }
        compose.showPage { NativeAdministration(vm, "Commands") }
        compose.waitForIdle()
        compose.runOnIdle {
            vm.storeData("slash:catalog", json(
                "commands" to JSONArray(names.map { json("name" to it, "description" to "Made up") }),
                "categories" to JSONArray().put(json("name" to "Session", "pairs" to JSONArray(names.map { JSONArray(listOf("/$it", "Made up")) }))),
                "available" to true,
            ))
        }
        compose.onNodeWithText("Session").assertIsDisplayed()
        compose.onNodeWithTag("commands-page").performTouchInput { swipeUp(); swipeUp() }
        compose.onNodeWithText("/synthetic-1").assertIsNotDisplayed()
        compose.onNodeWithText("Session").assertIsDisplayed()
    }

    /** 395 and 396: a tap on a category selects it for the ring, and each figure card carries its picture. */
    @Test fun aTappedCategoryIsSelectedAndEachFigureHasItsPicture() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.openSyntheticChat("synthetic-chat") }
        compose.showPage { NativeAdministration(vm, "Session usage") }
        compose.waitForIdle()
        compose.runOnIdle {
            vm.storeData("native-usage:${vm.ui.value.profile}:synthetic-chat", json(
                "input_tokens" to 1000, "output_tokens" to 500, "cache_read_tokens" to 3000, "tokens_per_s" to 40, "api_calls" to 3, "compression_count" to 1,
                "context_used" to 8000, "context_max" to 32000,
                "context_breakdown" to json("categories" to JSONArray()
                    .put(json("id" to "system_prompt", "label" to "System prompt", "tokens" to 2000))
                    .put(json("id" to "conversation", "label" to "Conversation", "tokens" to 6000))),
            ))
        }
        for (kind in listOf("InOut", "Cached", "Speed", "Calls", "Compressions")) {
            compose.onNodeWithTag("usage-picture:$kind", useUnmergedTree = true).assertExists()
        }
        val row = compose.onNodeWithTag("usage-breakdown-conversation")
        row.performScrollTo().assertIsNotSelected().performClick()
        row.assertIsSelected().performClick()
        row.assertIsNotSelected()
    }

    /** 423: the month's card counts every skill and note Hermes holds, and says so, so neither reads as this month's. */
    @Test fun theMonthsCardNamesItsSkillsAndNotesAsAllOfThem() = withClientlessVm(compose) { vm ->
        compose.showPage { HermesHomeInsights(vm) }
        compose.waitForIdle()
        compose.runOnIdle {
            vm.storeData("settings:usage:30", json("daily" to JSONArray(), "totals" to json("total_input" to 100, "total_output" to 20, "total_sessions" to 3)))
            vm.storeData("settings:learning:graph", json("nodes" to JSONArray()
                .put(json("id" to "made-up-skill", "kind" to "skill"))
                .put(json("id" to "made-up-note", "kind" to "memory"))))
        }
        for (label in listOf("Learned skills", "All notes")) {
            compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag("hermes-recap"))).assertExists()
        }
    }

    /** 326: the usage page draws the last seven days as a figure with its trend. */
    @Test fun theUsagePageDrawsSevenDaysWithATrend() = withClientlessVm(compose) { vm ->
        compose.showPage { HermesUsagePage(vm) }
        compose.waitForIdle()
        compose.runOnIdle {
            vm.storeData("settings:usage:30", json(
                "daily" to JSONArray().put(json("day" to "2026-12-20", "input_tokens" to 100, "output_tokens" to 20)),
                "totals" to json("total_input" to 100, "total_output" to 20),
            ))
        }
        compose.onNodeWithTag("usage-week").assertIsDisplayed()
        compose.onNodeWithTag("spark", useUnmergedTree = true).assertExists()
    }
}
