package dev.hermes.android.ui

import dev.hermes.android.data.AgentPhoneDriverState
import dev.hermes.android.data.AgentPhoneDriverTask
import dev.hermes.android.data.parseAgentPhoneDriverTask
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 245: a running phone task prints its state, steps and elapsed time; terminal tasks keep no elapsed time. */
class AgentTaskProgressTest {
    private val task = AgentPhoneDriverTask("task-1", AgentPhoneDriverState.Running, 12, null, 100L)

    @Test fun runningTaskSummaryPrintsStateStepsThenElapsed() {
        assertEquals("Running · 12 steps · 1:40", agentPhoneTaskSummary(task, 200L) { it })
        assertEquals("Running · 1 step · 1:40", agentPhoneTaskSummary(task.copy(steps = 1), 200L) { it })
        assertEquals("Running · 0 steps · 0:00", agentPhoneTaskSummary(task.copy(steps = 0), 99L) { it })
    }

    @Test fun terminalOrUnstartedTasksNeverShowElapsedTime() {
        for (state in listOf(AgentPhoneDriverState.Completed, AgentPhoneDriverState.Failed, AgentPhoneDriverState.Cancelled))
            assertEquals("${state.label} · 12 steps", agentPhoneTaskSummary(task.copy(state = state), 200L) { it })
        assertEquals("Running · 12 steps", agentPhoneTaskSummary(task.copy(startedAt = null), 200L) { it })
        assertEquals("Running · 12 steps", agentPhoneTaskSummary(task.copy(startedAt = 0L), 200L) { it })
        assertEquals("Running · 12 steps", agentPhoneTaskSummary(task.copy(startedAt = -5L), 200L) { it })
    }

    @Test fun summaryTranslatesTheStateAndStepTemplateSeparately() {
        val translate = mapOf("Running" to "Läuft", "{0} steps" to "{0} Schritte")
        assertEquals("Läuft · 12 Schritte · 2:05", agentPhoneTaskSummary(task, 225L) { translate[it] ?: it })
    }

    @Test fun parserKeepsOnlyAWholePositiveStartedAt() {
        fun body(startedAt: Any? = ABSENT) = JSONObject().put("id", "task-1").put("state", "running").put("steps", 12).apply {
            if (startedAt !== ABSENT) put("started_at", startedAt)
        }

        assertNull(parseAgentPhoneDriverTask(body())?.startedAt)
        assertEquals(1_800_000_000L, parseAgentPhoneDriverTask(body(1_800_000_000))?.startedAt)
        assertEquals(1_800_000_000L, parseAgentPhoneDriverTask(body(1_800_000_000L))?.startedAt)
        for (bad in listOf(0, -1, 1.5, 1e30, "1800000000", JSONObject.NULL, true)) {
            val parsed = parseAgentPhoneDriverTask(body(bad))
            assertNotNull("task still parses: $bad", parsed)
            assertNull("bad started_at: $bad", parsed?.startedAt)
        }
    }

    @Test fun thePageShowsTheSummaryAndReadsStartedAtFromTheServer() {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }
        val page = File(root, "src/main/java/dev/hermes/android/ui/AgentPhoneSettings.kt").readText().replace("\r\n", "\n")
        val api = File(root, "src/main/java/dev/hermes/android/data/AgentPhoneApi.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("val translate = uiTextLookup()"))
        assertTrue(page.contains("agentPhoneTaskSummary(task, now, translate)"))
        assertTrue(page.contains("testTag(\"agent-phone-driver-summary\")"))
        assertTrue(page.contains("task.state == AgentPhoneDriverState.Running && task.startedAt != null"))
        assertTrue(api.contains("body.opt(\"started_at\")"))
    }

    private companion object {
        val ABSENT = Any()
    }
}
