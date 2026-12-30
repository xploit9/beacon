package dev.hermes.android.tasks

import dev.hermes.android.core.json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleEffortTest {
    private fun models() = json(
        "model" to "claude-main",
        "provider" to "anthropic",
        "groups" to JSONArray(listOf(
            json(
                "provider_id" to "openai",
                "provider" to "OpenAI",
                "capabilities" to json(
                    "gpt-main" to json(
                        "reasoning_efforts" to JSONArray(listOf("minimal", "low", "high")),
                        "can_disable_reasoning" to true,
                    ),
                    "gpt-lite" to json(
                        "reasoning_efforts" to JSONArray(listOf("low", "high")),
                        "can_disable_reasoning" to false,
                    ),
                    "gpt-auto" to json("reasoning" to true),
                ),
            ),
            json(
                "provider_id" to "anthropic",
                "provider" to "Anthropic",
                "capabilities" to json(
                    "claude-main" to json(
                        "reasoning_efforts" to JSONArray(listOf("none", "medium", "max")),
                        "can_disable_reasoning" to JSONObject.NULL,
                    ),
                ),
            ),
        )),
    )

    @Test fun declaredEffortsStayRawAndOffFollowsTheModel() {
        val lite = scheduleEffortOptions(models(), "openai", "gpt-lite", "")
        assertEquals(listOf("", "low", "high"), lite.map { it.id })
        assertTrue(lite.all { it.offered })

        val main = scheduleEffortOptions(models(), "openai", "gpt-main", "")
        // Every offered level stands on its own stop; none comes first when reasoning can be switched off.
        assertEquals(listOf("", "none", "minimal", "low", "high"), main.map { it.id })
        assertTrue(main.all { it.offered })
    }

    @Test fun sameAsChatUsesTheProfileMainModel() {
        val options = scheduleEffortOptions(models(), "", "", "")
        assertEquals(listOf("", "none", "medium", "max"), options.map { it.id })
    }

    @Test fun providerAliasesResolveMainAndPickedModelCapabilities() {
        val aliased = json(
            "model" to "acme-main",
            "provider" to "custom:acme-llm",
            "groups" to JSONArray(listOf(json(
                "provider_id" to "acme-llm",
                "provider" to "Acme",
                "aliases" to JSONArray(listOf("custom:acme-llm")),
                "capabilities" to json(
                    "acme-main" to json(
                        "reasoning_efforts" to JSONArray(listOf("low", "high")),
                        "can_disable_reasoning" to false,
                    ),
                ),
            ))),
        )
        assertEquals(listOf("", "low", "high"), scheduleEffortOptions(aliased, "", "", "").map { it.id })
        assertEquals(listOf("", "low", "high"), scheduleEffortOptions(aliased, "custom:acme-llm", "acme-main", "").map { it.id })

        val legacy = json(
            "provider" to "custom:acme-llm",
            "capabilities" to json(
                "acme-main" to json("reasoning_efforts" to JSONArray(listOf("max"))),
            ),
        )
        val precedence = JSONObject(aliased.toString()).put("groups", JSONArray(listOf(
            legacy,
            aliased.getJSONArray("groups").getJSONObject(0),
        )))
        assertEquals(2, precedence.getJSONArray("groups").length())
        assertEquals(listOf("", "low", "high"), scheduleEffortOptions(precedence, "", "", "").map { it.id })
    }

    @Test fun unknownCapabilitiesOfferNothingButASavedEffortRemainsMarked() {
        assertEquals(listOf(""), scheduleEffortOptions(models(), "openai", "gpt-auto", "").map { it.id })
        assertEquals(listOf(""), scheduleEffortOptions(models(), "openai", "missing", "").map { it.id })
        assertEquals(listOf(""), scheduleEffortOptions(null, "openai", "gpt-lite", "").map { it.id })

        val saved = scheduleEffortOptions(models(), "openai", "gpt-lite", "xhigh")
        assertEquals(listOf("", "xhigh", "low", "high"), saved.map { it.id })
        assertFalse(saved[1].offered)
        assertTrue(saved.drop(2).all { it.offered })
    }

    @Test fun changingModelRecomputesChoicesWithoutDroppingADeclaredSavedEffort() {
        val lite = scheduleEffortOptions(models(), "openai", "gpt-lite", "high")
        val main = scheduleEffortOptions(models(), "openai", "gpt-main", "high")
        assertTrue(lite.single { it.id == "high" }.offered)
        assertTrue(main.single { it.id == "high" }.offered)
        assertEquals(1, lite.count { it.id == "high" })

        val gone = scheduleEffortOptions(models(), "openai", "gpt-lite", "max").single { it.id == "max" }
        val declared = scheduleEffortOptions(models(), "anthropic", "claude-main", "max").single { it.id == "max" }
        assertFalse(gone.offered)
        assertTrue(declared.offered)
    }

    @Test fun changedEffortAloneReachesUpdatesWithoutTheFormKey() {
        val original = json("name" to "Same", "reasoning_effort" to "low", SCHEDULE_EFFORT_FIELD to "low")
        val body = json(
            "name" to "Same",
            "reasoning_effort" to "low",
            "_original" to original,
            SCHEDULE_EFFORT_FIELD to " High ",
        )
        val picked = applyScheduleEffort(body, SCHEDULE_EFFORT_FIELD)
        assertFalse(picked.has(SCHEDULE_EFFORT_FIELD))
        assertFalse(schedulePayload(picked).has(SCHEDULE_EFFORT_FIELD))
        val updates = scheduleUpdates(picked)
        assertEquals(setOf("reasoning_effort"), updates.keys().asSequence().toSet())
        assertEquals("high", updates.getString("reasoning_effort"))
    }

    @Test fun unchangedEffortIsOmittedFromUpdatesAndBlankWithoutAPinFromPayload() {
        val original = json("name" to "Same", "reasoning_effort" to "high", SCHEDULE_EFFORT_FIELD to "high")
        val unchanged = applyScheduleEffort(json(
            "name" to "Same",
            "reasoning_effort" to "high",
            "_original" to original,
            SCHEDULE_EFFORT_FIELD to "high",
        ), SCHEDULE_EFFORT_FIELD)
        assertEquals(0, scheduleUpdates(unchanged).length())

        val blank = applyScheduleEffort(json(
            "reasoning_effort" to "",
            SCHEDULE_EFFORT_FIELD to "",
        ), SCHEDULE_EFFORT_FIELD)
        assertFalse(blank.has("reasoning_effort"))
        assertFalse(schedulePayload(blank).has("reasoning_effort"))
    }

    @Test fun blankEffortClearsAnExistingPinWithHermesEmptyString() {
        val original = json("reasoning_effort" to "high", SCHEDULE_EFFORT_FIELD to "high")
        val cleared = applyScheduleEffort(json(
            "reasoning_effort" to "high",
            "_original" to original,
            SCHEDULE_EFFORT_FIELD to "",
        ), SCHEDULE_EFFORT_FIELD)
        val updates = scheduleUpdates(cleared)
        assertEquals(setOf("reasoning_effort"), updates.keys().asSequence().toSet())
        assertEquals("", updates.getString("reasoning_effort"))
        assertFalse(updates.isNull("reasoning_effort"))
    }

    @Test fun createPayloadDropsThePinAndBlankFields() {
        val payload = scheduleCreatePayload(json(
            "name" to " ",
            "provider" to "",
            "model" to "",
            "deliver" to "local",
            "reasoning_effort" to "high",
            SCHEDULE_EFFORT_FIELD to "high",
            "skills" to JSONArray(),
        ))
        assertFalse(payload.has("reasoning_effort"))
        assertFalse(payload.has(SCHEDULE_EFFORT_FIELD))
        assertFalse(payload.has("name"))
        assertFalse(payload.has("provider"))
        assertFalse(payload.has("model"))
        assertFalse(payload.has("skills"))
        assertEquals("local", payload.getString("deliver"))
    }

    @Test fun createdIdRequiresTheDirectStoredJobIdentity() {
        assertEquals("job-1", scheduleCreatedId(json("id" to "job-1")))
        val malformed = listOf(
            json(),
            json("id" to JSONObject.NULL),
            json("id" to 12),
            json("id" to "../bad"),
            json("job" to json("id" to "job-1")),
        )
        malformed.forEach { response ->
            assertThrows(IllegalArgumentException::class.java) { scheduleCreatedId(response) }
        }
    }
}
