package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelPickerMemoryTest {
    private fun choice(provider: String, model: String) = ModelChoice(provider, model)

    private fun group(id: String, vararg models: String): JSONObject = json(
        "provider_id" to id,
        "provider" to id,
        "models" to JSONArray(models.map { json("id" to it, "label" to it) }),
    )

    @Test fun memoryStoreRoundTripsRecentAndPinnedOrder() {
        val values = mutableMapOf<String, String>()
        val store = ModelPickerMemoryStore("scope/work", { values[it] }, { key, value -> values[key] = value })
        val memory = ModelPickerMemory(
            recent = listOf(choice("beta", "b2"), choice("alpha", "a1"), choice("beta", "b1")),
            pinned = listOf(choice("beta", "b1"), choice("alpha", "a1")),
        )

        store.save(memory)

        assertEquals(memory, store.load())
        assertEquals(listOf("beta/b2", "alpha/a1", "beta/b1"), store.load().recent.map { "${it.providerId}/${it.modelId}" })
        assertEquals(listOf("beta/b1", "alpha/a1"), store.load().pinned.map { "${it.providerId}/${it.modelId}" })
    }

    @Test fun recentAndPinnedOrderingKeepOlderEntriesAndDeduplicateTheNewChoice() {
        var memory = ModelPickerMemory()
        memory = memory.remembering(choice("alpha", "a1"))
        memory = memory.remembering(choice("beta", "b1"))
        memory = memory.withPinned(choice("alpha", "a1"), true)
        memory = memory.withPinned(choice("beta", "b1"), true)
        memory = memory.remembering(choice("alpha", "a1"))

        assertEquals(listOf("alpha/a1", "beta/b1"), memory.recent.map { "${it.providerId}/${it.modelId}" })
        assertEquals(listOf("alpha/a1", "beta/b1"), memory.pinned.map { "${it.providerId}/${it.modelId}" })
        memory = memory.withPinned(choice("alpha", "a1"), false)
        assertEquals(listOf("beta/b1"), memory.pinned.map { "${it.providerId}/${it.modelId}" })
        assertTrue(memory.remembering(choice("gamma", "g1")).recent.first() == choice("gamma", "g1"))
    }

    @Test fun pickerSectionsLeadWithPinnedAndRecentWithoutChangingProviderGrouping() {
        val groups = listOf(group("alpha", "a1"), group("beta", "b2", "b1"))
        val memory = ModelPickerMemory(
            recent = listOf(choice("beta", "b2"), choice("alpha", "a1")),
            pinned = listOf(choice("beta", "b1"), choice("alpha", "a1")),
        )

        val menu = modelPickerMenu(groups, memory, query = "", currentProvider = "beta", selectedId = "b1")

        assertEquals(listOf("beta/b1", "alpha/a1"), menu.pinned.map { "${it.providerId}/${it.modelId}" })
        assertEquals(listOf("beta/b2", "alpha/a1"), menu.recent.map { "${it.providerId}/${it.modelId}" })
        assertEquals(listOf("beta", "alpha"), menu.groups.map { it.providerId })
        assertEquals(listOf("b1", "b2"), menu.groups.first().models.map { it.getString("id") })
        assertEquals(listOf("a1"), menu.groups.last().models.map { it.getString("id") })
    }

    @Test fun openingWithNoSearchOrMemoryOnlyReadsModelIdsForDeduplication() {
        var reads = 0
        fun row(id: String) = object : JSONObject() {
            init { put("id", id); put("label", "Friendly") }
            override fun optString(key: String?, defaultValue: String?): String {
                if (key == "id" || key == "label") reads++
                return super.optString(key, defaultValue)
            }
        }
        val first = row("one")
        val group = group("alpha").put("models", JSONArray().put(first))
            .put("extra_models", JSONArray().put(row("one")).put(row("two")))
        val menu = modelPickerMenu(listOf(group), ModelPickerMemory(), "", "", "")
        assertEquals(2, menu.groups.single().models.size)
        assertTrue(menu.groups.single().models.first() === first)
        assertEquals(3, reads)
        val search = modelPickerMenu(listOf(group), ModelPickerMemory(), "ALPHA\u00a0friendly\tONE", "", "")
        assertTrue(search.groups.single().models.single() === first)
    }

    @Test fun pickerSearchRemovesMissingMemoryChoicesWithoutReorderingSections() {
        val groups = listOf(group("alpha", "a1"), group("beta", "b1"))
        val memory = ModelPickerMemory(
            recent = listOf(choice("beta", "b1"), choice("alpha", "missing")),
            pinned = listOf(choice("alpha", "missing"), choice("alpha", "a1")),
        )

        val menu = modelPickerMenu(groups, memory, query = "a1", currentProvider = "alpha", selectedId = "a1")

        assertEquals(listOf("alpha/a1"), menu.pinned.map { "${it.providerId}/${it.modelId}" })
        assertEquals(emptyList<String>(), menu.recent.map { "${it.providerId}/${it.modelId}" })
        assertEquals(listOf("alpha"), menu.groups.map { it.providerId })
    }
}
