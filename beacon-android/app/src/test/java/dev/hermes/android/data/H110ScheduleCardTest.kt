package dev.hermes.android.data

import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Hermes 1.1.0 batches several proposed jobs into one card; the installed version has neither jobs nor include. */
class H110ScheduleCardTest {
    private val promptId = "0123456789abcdef0123456789abcdef"

    private fun jobs() = JSONArray()
        .put(json("index" to 1, "name" to "Morning brief", "summary" to "Send the morning brief"))
        .put(json("index" to 2, "name" to "Evening report", "summary" to "Send the evening report"))

    private fun prompt(withJobs: Boolean) = json(
        "kind" to "approval",
        "prompt_id" to promptId,
        "execution_generation" to 7,
        "command" to "Schedule the two jobs",
        "description" to "Schedule these 2 jobs",
        "choices" to JSONArray().put("once").put("deny"),
    ).apply { if (withJobs) put("jobs", jobs()) }

    private suspend fun answer(
        newHermes: Boolean,
        choice: String,
        direct: Boolean,
        bodyHasJobs: Boolean = true,
    ): JSONObject = runBlocking {
        val fixture = NativeOperationsTest.Fixture(canonical = true)
        fixture.prompts = JSONArray().put(prompt(newHermes))
        val seen = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        fixture.onRpc = { method, params ->
            if (method != "approval.respond") null else {
                seen += params.copy()
                val keys = params.keys().asSequence().toSet()
                val base = setOf("session_id", "profile", "execution_generation", "prompt_id", "choice")
                val include = params.optJSONArray("include")?.let { array ->
                    (0 until array.length()).map { array.optInt(it) }
                }
                val valid = if (newHermes && choice != "deny") {
                    keys == base + "include" && include == listOf(1, 2)
                } else {
                    keys == base && include == null
                }
                if (valid) json("status" to "resolved", "prompt_id" to promptId)
                else json("error" to json("code" to 4001, "message" to "invalid_params"))
            }
        }
        val body = json(
            "session_id" to "stored-a",
            "scope_key" to fixture.client.scope.session("stored-a").key,
            "approval_id" to promptId,
            "choice" to choice,
            "choices" to JSONArray().put("once").put("deny"),
        ).apply {
            if (newHermes && bodyHasJobs) put("jobs", jobs())
            if (direct) put("prompt_id", promptId).put("execution_generation", 7)
        }
        try {
            val result = fixture.client.post("/api/approval/respond", body)
            assertTrue(
                if (newHermes && choice != "deny") "v1.1.0 accepted the complete job selection" else "the response used only the installed schema",
                seen.single().optJSONArray("include")?.let { array ->
                    (0 until array.length()).map { array.optInt(it) }
                } == if (newHermes && choice != "deny") listOf(1, 2) else null,
            )
            result
        } finally {
            fixture.client.closeNative()
        }
    }

    @Test fun aSnapshotScheduleAllowNamesEveryJobForNewHermes() = runBlocking {
        val result = answer(newHermes = true, choice = "once", direct = false, bodyHasJobs = false)
        assertEquals("resolved", result.string("status"))
    }

    @Test fun aDirectScheduleAllowNamesEveryJobForNewHermes() = runBlocking {
        val result = answer(newHermes = true, choice = "once", direct = true, bodyHasJobs = true)
        assertEquals("resolved", result.string("status"))
    }

    @Test fun aScheduleDenyOmitsInclude() = runBlocking {
        val result = answer(newHermes = true, choice = "deny", direct = false, bodyHasJobs = false)
        assertEquals("resolved", result.string("status"))
    }

    @Test fun anInstalledHermesNeverReceivesInclude() = runBlocking {
        val result = answer(newHermes = false, choice = "once", direct = false, bodyHasJobs = false)
        assertEquals("resolved", result.string("status"))
    }

    @Test fun theDirectAnswerBodyCarriesJobsAndTheNotificationDoesNot() {
        val source = listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "src/main/assets/native-locales.json").isFile }
        val vm = File(source, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val notice = vm.indexOf("/api/plugins/beacon/mobile/notifications/events/\$notice/answer")
        assertTrue("the notification answer still exists", notice >= 0)
        assertTrue("the direct answer body carries Hermes' jobs", "shown.optJSONArray(\"jobs\")?.let { body.put(\"jobs\", it) }" in vm)
        assertFalse("the notification answer carries no jobs", "answer.put(\"jobs\"" in vm)
        assertTrue("the notification answer sends only the choice and request",
            "json(\"answer\" to body.string(\"choice\"), \"request_id\" to body.string(\"approval_id\"))" in vm.substring(notice, (notice + 200).coerceAtMost(vm.length)))
    }
}
