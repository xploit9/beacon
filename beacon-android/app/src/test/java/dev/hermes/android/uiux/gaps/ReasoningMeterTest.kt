package dev.hermes.android.uiux.gaps

import dev.hermes.android.core.HermesReasoningLevels
import dev.hermes.android.core.json
import dev.hermes.android.supportedReasoningEffort
import dev.hermes.android.ui.composerReasoningFacts
import dev.hermes.android.ui.profileHermesReasoningStops
import dev.hermes.android.ui.reasoningFacts
import dev.hermes.android.ui.reasoningLevelLabel
import dev.hermes.android.ui.reasoningLevelStops
import dev.hermes.android.ui.reasoningMeterLevel
import dev.hermes.android.ui.reasoningShowsOff
import dev.hermes.android.ui.reasoningStopIndex
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 545: Hermes' own reasoning names, one stop per offered level, and the bars each level fills. */
class ReasoningMeterTest {
    @Test fun theHermesCatalogAddsPersistentOnlyOnTheRouteThatOffersIt() {
        val oldAnswer = json("options" to JSONArray(listOf("none", "high", "ultra")), "known" to true)
        val astra = json("fast" to true, "reasoning" to true, "persistent_reasoning" to true)
        val sol = json("fast" to true, "reasoning" to true)
        val offered = composerReasoningFacts(oldAnswer, astra)
        val ordinary = composerReasoningFacts(oldAnswer, sol)
        assertEquals(listOf("none", "high", "ultra", "persistent"), offered.options)
        assertEquals(listOf("none", "high", "ultra"), ordinary.options)
        assertTrue("the cached catalog is enough", "persistent" in composerReasoningFacts(null, astra).options)
        assertTrue("no level inferred for Sol", composerReasoningFacts(null, sol).options.isEmpty())
    }

    @Test fun aProfileOffersPersistentOnlyWhenItsOwnModelDoes() {
        val capable = json("reasoning" to true, "persistent_reasoning" to true)
        val constrained = json("reasoning" to true, "persistent_reasoning" to true,
            "reasoning_efforts" to JSONArray(listOf("high", "ultra")))
        val groups = listOf(json("provider_id" to "openai-codex", "capabilities" to json(
            "astra" to capable, "sol" to json("reasoning" to true), "astra-pinned" to constrained)))
        assertEquals("persistent", profileHermesReasoningStops(groups, "openai-codex" to "astra").last())
        assertFalse("persistent" in profileHermesReasoningStops(groups, "openai-codex" to "astra-900k"))
        assertFalse("persistent" in profileHermesReasoningStops(groups, "openai-codex" to "sol"))
        assertFalse("persistent" in profileHermesReasoningStops(groups, "relay" to "astra"))
        for (helper in listOf("" to "", "auto" to "")) {
            assertEquals(listOf("none", "low", "medium", "high", "xhigh", "max", "persistent"),
                profileHermesReasoningStops(groups, helper, "openai-codex" to "astra"))
        }
        assertEquals(listOf("high", "ultra"), profileHermesReasoningStops(groups, "openai-codex" to "astra-pinned"))
    }

    @Test fun persistentHasItsOwnLastStopAndNeedlePosition() {
        val answer = json("value" to "persistent", "options" to JSONArray(listOf("none", "high", "ultra", "persistent")), "known" to true)
        val facts = composerReasoningFacts(answer, null)
        val stops = reasoningLevelStops(facts.options, facts.declared, facts.canDisable)
        assertEquals(listOf("none", "high", "ultra", "persistent"), stops)
        assertEquals(3, reasoningStopIndex(stops, facts.value))
        assertEquals("Persistent", reasoningLevelLabel(facts.value))
        assertEquals(reasoningMeterLevel("ultra") + 1, reasoningMeterLevel(facts.value))
        val otherModel = reasoningLevelStops(listOf("high", "ultra"), true, false)
        assertEquals(-1, reasoningStopIndex(otherModel, facts.value))
    }

    @Test fun lateProviderAndCapabilityFactsCannotReplaceAnActiveDrag() {
        val menu = listOf(".", "app", "beacon-android/app").map {
            java.io.File(it, "src/main/java/dev/hermes/android/ui/ComposerModelMenu.kt")
        }.first { it.isFile }.readText()
        assertTrue(menu.contains("var drag by remember(client, scope, sessionId, modelId)"))
        assertTrue(menu.contains("held?.stops ?: offered"))
        assertTrue(menu.contains("loadFailed && stops.isEmpty()") && menu.contains("unknown && stops.isEmpty()"))
    }

    @Test fun anAnsweredChatUsesItsRouteLevelsOverTheKeptList() {
        val answer = json("known" to true, "options" to JSONArray(listOf("none", "low", "max", "persistent")),
            "reasoning_efforts_declared" to true, "can_disable_reasoning" to true)
        val stale = json("persistent_reasoning" to false, "reasoning_efforts" to JSONArray(listOf("minimal", "ultra")))
        assertEquals(listOf("none", "low", "max", "persistent"), composerReasoningFacts(answer, stale).options)
        val file = listOf(".", "app", "beacon-android/app").map {
            java.io.File(it, "src/main/java/dev/hermes/android/ui/NativeCatalog.kt")
        }.first { it.isFile }.readText()
        assertTrue(file.substringAfter("val value = vm.savedReasoning(reasoningValue").substringBefore("val chosen").contains("composerReasoningFacts("))
        assertTrue(file.substringAfter("val inventory = modelReasoningInventory(").substringBefore("val effort =").contains("composerReasoningFacts(reasoning, inventory)"))
    }

    @Test fun aSavedLevelTheModelDoesNotOfferKeepsItsNameAndSitsAtTheSupportedStop() {
        val endsAtMax = reasoningLevelStops(listOf("low", "medium", "high", "max"), declared = true, canDisable = true)
        assertEquals(listOf("none", "low", "medium", "high", "max"), endsAtMax)
        assertEquals(-1, reasoningStopIndex(endsAtMax, "ultra"))
        assertEquals("Ultra", reasoningLevelLabel("ultra"))
        assertEquals("max", supportedReasoningEffort("ultra", endsAtMax))
        assertEquals(endsAtMax.lastIndex, reasoningStopIndex(endsAtMax, supportedReasoningEffort("ultra", endsAtMax)))

        val beginsAtLow = reasoningLevelStops(listOf("low", "medium", "high"), declared = true, canDisable = false)
        assertEquals(listOf("low", "medium", "high"), beginsAtLow)
        assertEquals(-1, reasoningStopIndex(beginsAtLow, "minimal"))
        assertEquals("Minimal", reasoningLevelLabel("minimal"))
        assertEquals("low", supportedReasoningEffort("minimal", beginsAtLow))
        assertEquals(0, reasoningStopIndex(beginsAtLow, supportedReasoningEffort("minimal", beginsAtLow)))

        val persistentUnavailable = reasoningLevelStops(listOf("none", "low", "max"), true, false)
        assertEquals(-1, reasoningStopIndex(persistentUnavailable, "persistent"))
        assertEquals("max", supportedReasoningEffort("persistent", persistentUnavailable))
        val file = listOf(".", "app", "beacon-android/app").map {
            java.io.File(it, "src/main/java/dev/hermes/android/ui/ComposerModelMenu.kt")
        }.first { it.isFile }.readText()
        assertFalse("the single-stop label cannot send a selection", file.contains("if (option == PersistentReasoningEffort"))
    }

    @Test fun inventoryEffortsAndDisableFlagOverrideOlderPluginFacts() {
        val old = json("options" to JSONArray(listOf("none")), "value" to "low", "known" to true)
        val inventory = json("reasoning_efforts" to JSONArray(listOf("low", "high")), "can_disable_reasoning" to false)
        val facts = reasoningFacts(old, inventory)
        assertEquals(listOf("low", "high"), facts.options)
        assertEquals(true, facts.declared)
        assertEquals(false, facts.canDisable)
        assertEquals("low", facts.value)
        assertFalse(reasoningShowsOff(facts.options, facts.canDisable))
    }

    @Test fun stopsAreOnePerOfferedLevelInHermesOrderWithOffFirst() {
        val options = listOf("persistent", "max", "ultra", "low", "minimal")
        assertEquals(listOf("minimal", "low", "max", "ultra", "persistent"),
            reasoningLevelStops(options, declared = true, canDisable = false))
        assertEquals(listOf("none", "minimal", "low", "max", "ultra", "persistent"),
            reasoningLevelStops(options, declared = true, canDisable = true))
    }

    @Test fun declaredEffortsMapToTheirOwnLevelsNotBuckets() {
        val choices = reasoningLevelStops(listOf("low", "medium", "high"), declared = true, canDisable = false)
        assertEquals(listOf("low", "medium", "high"), choices)
        assertEquals(listOf(2, 3, 4), choices.map(::reasoningMeterLevel))

        val all = reasoningLevelStops(listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"), declared = true, canDisable = true)
        assertEquals(listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"), all)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7), all.map(::reasoningMeterLevel))
    }

    @Test fun selectedEffortFillsItsOwnPlaceAndUnknownOrOffFillsNone() {
        assertEquals(0, reasoningMeterLevel("none"))
        assertEquals(1, reasoningMeterLevel("minimal"))
        assertEquals(2, reasoningMeterLevel("low"))
        assertEquals(3, reasoningMeterLevel("medium"))
        assertEquals(4, reasoningMeterLevel("high"))
        assertEquals(5, reasoningMeterLevel("xhigh"))
        assertEquals(6, reasoningMeterLevel("max"))
        assertEquals(7, reasoningMeterLevel("ultra"))
        assertEquals(8, reasoningMeterLevel("persistent"))
        assertEquals(4, reasoningMeterLevel(" HIGH "))
        assertEquals(0, reasoningMeterLevel("unknown"))
        assertEquals(0, reasoningMeterLevel(""))
    }

    @Test fun offGatingFollowsExplicitDisableAndOlderPluginFacts() {
        assertFalse(reasoningShowsOff(listOf("none", "low"), canDisable = false))
        assertTrue(reasoningShowsOff(listOf("low"), canDisable = true))
        assertTrue(reasoningShowsOff(listOf("none", "low"), canDisable = null))
        assertFalse(reasoningShowsOff(listOf("low"), canDisable = null))
        assertTrue(reasoningLevelStops(listOf("low"), declared = true, canDisable = null).isNotEmpty())
        assertTrue(reasoningLevelStops(listOf("low"), declared = false, canDisable = null).isEmpty())
        assertTrue(reasoningLevelStops(listOf("low"), declared = null, canDisable = null).isNotEmpty())
    }

    @Test fun olderPluginKeepsItsTwoFieldsAndLeavesNewFactsUnknown() {
        val old = reasoningFacts(json("options" to JSONArray(listOf("none", "low")), "value" to "low", "known" to true))
        assertEquals(listOf("none", "low"), old.options)
        assertTrue(old.known)
        assertNull(old.declared)
        assertNull(old.canDisable)

        val fresh = reasoningFacts(json(
            "options" to JSONArray(listOf("low")), "value" to "low", "known" to true,
            "reasoning_efforts_declared" to true, "can_disable_reasoning" to false,
        ))
        assertEquals(true, fresh.declared)
        assertEquals(false, fresh.canDisable)
    }

    /** Row 545: every offered level has its own stop and its own Hermes name, in Hermes' order with Off first. */
    @Test fun everyLevelStandsOnItsOwnStopWithItsOwnName() {
        val all = listOf("ultra", "max", "xhigh", "high", "medium", "low", "minimal", "none")
        val stops = reasoningLevelStops(all, declared = true, canDisable = true)
        assertEquals(listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra"), stops)
        val names = stops.map(::reasoningLevelLabel)
        assertEquals(names.size, names.toSet().size)
        assertEquals(listOf("None", "Minimal", "Low", "Medium", "High", "XHigh", "Max", "Ultra"), names)
        for ((index, level) in stops.withIndex()) assertEquals("$level stands on its own stop", index, reasoningStopIndex(stops, level))
        assertEquals(-1, reasoningStopIndex(stops, "unknown"))
    }

    @Test fun aModelThatCannotBeSwitchedOffHasNoOffStopAndEveryLevelIsOneStop() {
        assertEquals(listOf("low", "high"), reasoningLevelStops(listOf("none", "low", "high"), declared = true, canDisable = false))
        assertEquals(listOf("low", "high"), reasoningLevelStops(listOf("low", "high"), declared = true, canDisable = null))
        assertEquals(listOf("medium"), reasoningLevelStops(listOf("medium"), declared = true, canDisable = null))
        assertEquals(0, reasoningStopIndex(listOf("medium"), "medium"))
        assertEquals(listOf("minimal", "low", "high", "max", "ultra"),
            reasoningLevelStops(listOf("low", "max", "minimal", "ultra", "high"), declared = true, canDisable = false))
        // A model that declares no levels has no stop at all.
        assertTrue(reasoningLevelStops(listOf("low"), declared = false, canDisable = false).isEmpty())
    }

    /** Row 545: Hermes' own names with a capital, and an unknown level keeps its capitalised form. */
    @Test fun everyLevelHasHermesOwnNameAndAnUnknownOneKeepsItsCapitalisedForm() {
        val names = listOf("none" to "None", "minimal" to "Minimal", "low" to "Low", "medium" to "Medium",
            "high" to "High", "xhigh" to "XHigh", "max" to "Max", "ultra" to "Ultra", "persistent" to "Persistent",
            "custom-depth" to "Custom-depth", " LOW " to "Low", "XHIGH" to "XHigh", "" to "")
        for ((level, word) in names) assertEquals("$level reads as", word, reasoningLevelLabel(level))
        assertEquals(listOf("None", "Minimal", "Low", "Medium", "High", "XHigh", "Max", "Ultra", "Persistent"), HermesReasoningLevels.map(::reasoningLevelLabel))
    }

    /** Row 522: the kept model list stands in for the answer the chat has not named its levels in yet; a later answer wins. */
    @Test fun theChoicesComeFromTheKeptModelListUntilTheChatsAnswerNamesThem() {
        val kept = json("reasoning_efforts" to JSONArray(listOf("minimal", "medium", "high", "xhigh", "ultra")), "can_disable_reasoning" to true)
        val facts = composerReasoningFacts(json("value" to "low"), kept)
        assertEquals(listOf("minimal", "medium", "high", "xhigh", "ultra"), facts.options)
        assertEquals(true, facts.declared)
        assertEquals(true, facts.canDisable)
        assertEquals("low", facts.value)
        assertTrue(facts.known)
        assertEquals(listOf("minimal", "medium", "high", "xhigh", "ultra"), composerReasoningFacts(null, kept).options)

        val answer = json("options" to JSONArray(listOf("none", "low", "high")), "known" to true)
        assertEquals(listOf("none", "low", "high"), composerReasoningFacts(answer, kept).options)
        assertNull(composerReasoningFacts(answer, kept).canDisable)
        // Hermes can say a model may be switched off without naming one level: no slider, and no "None" about a chat that has not answered.
        assertEquals(composerReasoningFacts(null, null), composerReasoningFacts(null, json("fast" to true, "reasoning" to true, "can_disable_reasoning" to true)))
    }
}
