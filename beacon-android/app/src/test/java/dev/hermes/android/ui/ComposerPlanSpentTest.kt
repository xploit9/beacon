package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 233: the model chip speaks only when the plan behind the chat's provider is running out. */
class ComposerPlanSpentTest {
    private fun group(id: String, used: Int) = json("provider_id" to id,
        "usage" to json("windows" to JSONArray().put(json("label" to "Weekly", "used_percent" to used, "resets_at" to ""))))

    private val catalog = json("provider" to "full", "groups" to JSONArray().put(group("full", 91)).put(group("roomy", 40)))

    @Test fun aPlanRunningOutIsNamedAndARoomyOneIsNot() {
        assertEquals(91, composerPlanSpent(catalog, "full"))
        assertNull(composerPlanSpent(catalog, "roomy"))
        assertEquals("a chat with no provider of its own uses Hermes' default", 91, composerPlanSpent(catalog, ""))
        assertNull(composerPlanSpent(catalog, "unknown"))
        assertNull(composerPlanSpent(null, "full"))
    }

    /** A chat on "copilot" whose plan is listed as "github-copilot" is found by the model they share. */
    @Test fun aProviderUnderAnotherNameIsStillFoundByItsModel() {
        val listed = group("github-copilot", 90).put("models", JSONArray().put(json("id" to "synthetic-model")))
        assertEquals(90, composerPlanSpent(json("groups" to JSONArray().put(listed)), "copilot", "synthetic-model"))
    }
}
