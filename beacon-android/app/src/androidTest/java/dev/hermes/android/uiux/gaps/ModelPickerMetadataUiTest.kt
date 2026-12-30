package dev.hermes.android.uiux.gaps

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.ui.NativeCatalog
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Rows 360 and 361 on the real model picker and reasoning sheet. */
class ModelPickerMetadataUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val reasoning = json(
        "options" to JSONArray(listOf("low", "medium", "high")), "value" to "medium", "known" to true,
        "reasoning_efforts_declared" to true, "can_disable_reasoning" to false,
    )

    private fun openSheet(vm: BeaconViewModel, kind: String) {
        vm.openSyntheticScreens()
        vm.openSyntheticChat("chat-1", raw = json("model" to "model-a", "model_provider" to "fixture"), scoped = true)
        vm.forgetSyntheticReasoning()
        vm.catalogFlow.value = kind
        compose.showPage { NativeCatalog(vm) }
        compose.waitForIdle()
    }

    private fun model(id: String) = json("id" to id)

    @Test fun planUsageAndCooledModelAreDrawn() = withClientlessVm(compose) { vm ->
        openSheet(vm, "Model & provider")
        val models = JSONArray(listOf(json("id" to "cool", "label" to "Same"), json("id" to "normal", "label" to "Same")))
        val group = json("provider_id" to "fixture", "provider" to "Fixture Provider", "models" to models,
            "usage" to json("windows" to JSONArray().put(json("label" to "5 h", "used_percent" to 43))),
            "limit" to json("scope" to "models", "models" to json("cool" to "2099-01-01T00:00:00Z")))
        vm.storeData("picker:models", json("groups" to JSONArray().put(group)))
        compose.onNodeWithTag("models-list").performScrollToNode(hasTestTag("model-usage:fixture"))
        compose.onNodeWithText("43% used").assertIsDisplayed()
        val gauge = compose.onNodeWithTag("model-usage:fixture").captureToImage().toPixelMap()
        val barY = (gauge.height - 2f * compose.density.density).toInt().coerceIn(0, gauge.height - 1)
        val filled = gauge[gauge.width / 5, barY]
        val track = gauge[gauge.width * 4 / 5, barY]
        assertTrue("The usage gauge has a filled and an unfilled part", kotlin.math.abs(filled.red - track.red) + kotlin.math.abs(filled.green - track.green) + kotlin.math.abs(filled.blue - track.blue) > .05f)
        fun brightest(id: String): Float {
            compose.onNodeWithTag("models-list").performScrollToNode(hasTestTag("model:fixture:$id"))
            val pixels = compose.onNode(hasText("Same") and hasAnyAncestor(hasTestTag("model:fixture:$id")), useUnmergedTree = true).captureToImage().toPixelMap()
            return (0 until pixels.height).maxOf { y -> (0 until pixels.width).maxOf { x -> pixels[x, y].let { it.red + it.green + it.blue } } }
        }
        assertTrue("A cooled model's label is dimmer", brightest("cool") + 0.03f < brightest("normal"))
    }

    private fun showEffort(vm: BeaconViewModel, effort: String) = compose.runOnIdle {
        val chat = vm.chatFlow.value
        vm.chatFlow.value = chat.copy(
            sessionReasoningEffort = effort,
            raw = chat.raw.copy().put("reasoning_effort", effort),
        )
    }

    @Test fun modelRowsDrawSentMetadataAndDrawNothingForAPlainModel() = withClientlessVm(compose) { vm ->
        val group = json(
            "provider_id" to "fixture",
            "provider" to "Fixture Provider",
            "models" to JSONArray(listOf(model("model-a"), model("model-b"), model("model-plain"))),
            "capabilities" to json("model-a" to json("fast" to true, "reasoning" to true)),
            "pricing" to json(
                "model-a" to json("input" to "${'$'}3.00", "output" to "${'$'}15.00", "discount_percent" to 20),
                "model-b" to json("free" to true),
            ),
            "featured_models" to JSONArray(listOf("model-a")),
            "usage_multipliers" to json("model-a" to 3),
        )
        openSheet(vm, "Model & provider")
        vm.storeSyntheticReasoning(reasoning)
        vm.storeData("picker:models", json("groups" to JSONArray().put(group)))
        compose.waitForIdle()
        compose.onNodeWithTag("model:fixture:model-a:meta:fast", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("model:fixture:model-a:meta:thinks", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("model:fixture:model-a:meta:price", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("model:fixture:model-a:meta:usage", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("model:fixture:model-a:meta:featured", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("model:fixture:model-a:meta:sale", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("model:fixture:model-b:meta:free", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Fast", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Free", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("3×", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("−20%", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Featured model", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("model:fixture:model-plain:meta:fast", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("model:fixture:model-plain:meta:price", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("model:fixture:model-plain:meta:featured", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("model:fixture:model-plain:meta:sale", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun reasoningOfferedLevelsEachStandAndSelect() = withClientlessVm(compose) { vm ->
        val full = json(
            "options" to JSONArray(listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")),
            "value" to "low", "known" to true, "reasoning_efforts_declared" to true, "can_disable_reasoning" to true,
        )
        openSheet(vm, "Reasoning")
        vm.storeSyntheticReasoning(full)
        compose.waitForIdle()
        // 545: every offered level has its own card and Hermes' own name.
        compose.onNodeWithTag("reasoning-level:low").assertIsDisplayed().assertIsSelected()
        for (level in listOf("none", "minimal", "medium", "high", "xhigh", "max", "ultra"))
            compose.onNodeWithTag("reasoning-level:$level").assertIsDisplayed()
        compose.onNodeWithText("None").assertIsDisplayed()
        compose.onNodeWithText("Minimal").assertIsDisplayed()
        compose.onNodeWithText("Max").assertIsDisplayed()
        compose.onNodeWithText("Ultra").assertIsDisplayed()
        showEffort(vm, "ultra")
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:ultra").assertIsSelected()
        compose.runOnIdle { vm.notice("") }
        compose.onNodeWithTag("reasoning-level:high").performClick()
        compose.waitForIdle()
        assertTrue("The chosen level reaches setReasoning", vm.ui.value.notice.isNotBlank())
    }

    @Test fun reasoningCurrentMeterFillsFromSelectedEffort() = withClientlessVm(compose) { vm ->
        val models = json("groups" to JSONArray().put(json(
            "provider_id" to "fixture", "provider" to "Fixture Provider", "models" to JSONArray(listOf(model("model-a"))),
        )))
        openSheet(vm, "Model & provider")
        vm.storeSyntheticReasoning(reasoning)
        vm.storeData("picker:models", models)
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-current-meter:3").assertIsDisplayed()
        showEffort(vm, "high")
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:high").assertIsSelected()
        compose.onNodeWithTag("reasoning-current-meter:4").assertIsDisplayed()
    }

    @Test fun pickerShowsEveryOfferedLevelAndItsMeter() = withClientlessVm(compose) { vm ->
        val models = json("groups" to JSONArray().put(json(
            "provider_id" to "fixture", "provider" to "Fixture Provider", "models" to JSONArray(listOf(model("model-a"))),
        )))
        openSheet(vm, "Model & provider")
        vm.storeSyntheticReasoning(json(
            "options" to JSONArray(listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")),
            "value" to "low", "known" to true, "reasoning_efforts_declared" to true, "can_disable_reasoning" to true,
        ))
        vm.storeData("picker:models", models)
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:low").assertIsDisplayed().assertIsSelected()
        for (level in listOf("none", "minimal", "medium", "high", "xhigh", "max", "ultra"))
            compose.onNodeWithTag("reasoning-level:$level").assertIsDisplayed()
        compose.onNodeWithText("Low").assertIsDisplayed()
        compose.onNodeWithText("Max").assertIsDisplayed()
        compose.onNodeWithTag("reasoning-current-meter:2").assertIsDisplayed()
        showEffort(vm, "ultra")
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:ultra").assertIsSelected()
        compose.onNodeWithTag("reasoning-current-meter:7").assertIsDisplayed()
    }

    @Test fun pickerHidesOffWhenDisableIsFalse() = withClientlessVm(compose) { vm ->
        val models = json("groups" to JSONArray().put(json(
            "provider_id" to "fixture", "provider" to "Fixture Provider", "models" to JSONArray(listOf(model("model-a"))),
        )))
        openSheet(vm, "Model & provider")
        vm.storeSyntheticReasoning(json(
            "options" to JSONArray(listOf("none", "low", "medium", "high")), "value" to "low", "known" to true,
            "reasoning_efforts_declared" to true, "can_disable_reasoning" to false,
        ))
        vm.storeData("picker:models", models)
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:none").assertDoesNotExist()
        compose.onNodeWithTag("reasoning-level:low").assertIsDisplayed()
        compose.onNodeWithText("Low").assertIsDisplayed()
    }

    @Test fun pickerHidesUndeclaredEffortsAndSaysTheModelIsAutomatic() = withClientlessVm(compose) { vm ->
        val models = json("groups" to JSONArray().put(json(
            "provider_id" to "fixture", "provider" to "Fixture Provider", "models" to JSONArray(listOf(model("model-a"))),
        )))
        openSheet(vm, "Model & provider")
        vm.storeSyntheticReasoning(json(
            "options" to JSONArray(listOf("low", "medium", "high")), "value" to "low", "known" to true,
            "reasoning_efforts_declared" to false, "can_disable_reasoning" to false,
        ))
        vm.storeData("picker:models", models)
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:low").assertDoesNotExist()
        compose.onNodeWithTag("reasoning-level:medium").assertDoesNotExist()
        compose.onNodeWithTag("reasoning-level:high").assertDoesNotExist()
        compose.onNodeWithTag("reasoning-level:none").assertDoesNotExist()
        compose.onNodeWithText("This model manages reasoning automatically.").assertIsDisplayed()
    }

    @Test fun pickerFailOpensOnAnOlderPlugin() = withClientlessVm(compose) { vm ->
        val models = json("groups" to JSONArray().put(json(
            "provider_id" to "fixture", "provider" to "Fixture Provider", "models" to JSONArray(listOf(model("model-a"))),
        )))
        openSheet(vm, "Model & provider")
        vm.storeSyntheticReasoning(json(
            "options" to JSONArray(listOf("none", "low", "high")), "value" to "low", "known" to true,
        ))
        vm.storeData("picker:models", models)
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:none").assertIsDisplayed()
        compose.onNodeWithTag("reasoning-level:low").assertIsDisplayed()
        compose.onNodeWithTag("reasoning-level:high").assertIsDisplayed()
        compose.onNodeWithText("Low").assertIsDisplayed()
    }

    @Test fun offFollowsDisableFactAndOlderPluginPresence() = withClientlessVm(compose) { vm ->
        openSheet(vm, "Reasoning")
        vm.storeSyntheticReasoning(json(
            "options" to JSONArray(listOf("none", "low")), "value" to "low", "known" to true,
            "reasoning_efforts_declared" to true, "can_disable_reasoning" to false,
        ))
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:none").assertDoesNotExist()

        vm.storeSyntheticReasoning(json(
            "options" to JSONArray(listOf("low")), "value" to "low", "known" to true,
            "reasoning_efforts_declared" to true, "can_disable_reasoning" to true,
        ))
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:none").assertIsDisplayed()

        vm.storeSyntheticReasoning(json("options" to JSONArray(listOf("low")), "value" to "low", "known" to true))
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:none").assertDoesNotExist()

        vm.storeSyntheticReasoning(json("options" to JSONArray(listOf("none", "low")), "value" to "low", "known" to true))
        compose.waitForIdle()
        compose.onNodeWithTag("reasoning-level:none").assertIsDisplayed()
    }

    /** Hermes puts no limit on a provider's list: the sheet builds a card of it at a time and still reaches the last model. */
    @Test fun aProviderWithHundredsOfModelsOpensOnItsFirstCardAndScrollsToItsLast() = withClientlessVm(compose) { vm ->
        val models = JSONArray((0 until 300).map { model("m-$it") })
        openSheet(vm, "Model & provider")
        vm.storeData("picker:models", json("groups" to JSONArray().put(json("provider_id" to "fixture", "provider" to "Fixture Provider", "models" to models))))
        compose.waitForIdle()
        compose.onNodeWithTag("model:fixture:m-299").assertDoesNotExist()
        compose.onNodeWithTag("models-list").performScrollToNode(hasTestTag("model:fixture:m-299"))
        compose.onNodeWithTag("model:fixture:m-299").assertExists()
    }
}
