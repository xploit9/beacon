package dev.hermes.android.data

import android.content.SharedPreferences
import dev.hermes.android.core.Scope
import dev.hermes.android.ui.AgentPhoneController
import dev.hermes.android.ui.agentPhoneTaskToRepeat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

/** Row 248: the give-a-task field remembers the last five local tasks; a chip only fills the field, and a finished one runs again. */
@OptIn(ExperimentalCoroutinesApi::class)
class RecentTaskChipsTest {
    private class MemoryPrefs {
        val values = mutableMapOf<String, String>()
        private fun editor(): SharedPreferences.Editor {
            val pending = mutableMapOf<String, String?>()
            var editor: SharedPreferences.Editor? = null
            fun current(): SharedPreferences.Editor = checkNotNull(editor)
            fun applyPending() {
                pending.forEach { (key, value) -> if (value == null) values.remove(key) else values[key] = value }
                pending.clear()
            }
            editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
                when (method.name) {
                    "putString" -> { pending[args!![0] as String] = args[1] as String?; current() }
                    "remove" -> { pending[args!![0] as String] = null; current() }
                    "clear" -> { values.clear(); current() }
                    "apply" -> { applyPending(); null }
                    "commit" -> { applyPending(); true }
                    "toString" -> "MemoryEditor"
                    else -> error("Unexpected editor call ${method.name}")
                }
            } as SharedPreferences.Editor
            return current()
        }
        val prefs: SharedPreferences = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args!![0] as String] ?: args[1] as String?
                "contains" -> values.containsKey(args!![0] as String)
                "edit" -> editor()
                "toString" -> "MemoryPrefs"
                else -> error("Unexpected preference call ${method.name}")
            }
        } as SharedPreferences
    }

    @Test fun validationAllowsBoundedNonBlankTasksOnly() {
        assertFalse(validAgentPhoneTask(""))
        assertFalse(validAgentPhoneTask("   \n"))
        assertTrue(validAgentPhoneTask("open settings"))
        assertTrue(validAgentPhoneTask("x".repeat(2_000)))
        assertFalse(validAgentPhoneTask("x".repeat(2_001)))
    }

    @Test fun chipsAreNewestFirstMoveDuplicatesToTheFrontAndDropTheOldest() {
        val memory = MemoryPrefs()
        val key = "tasks:test:default"
        val store = AgentPhoneRecentTasks(memory.prefs, key)
        fun add(task: String, id: String = "run") = store.add(task, id).map { it.text }
        assertTrue(store.read().isEmpty())
        for (i in 1..5) assertEquals(i, add("  task $i  ", "run-$i").size)
        assertEquals(listOf("task 5", "task 4", "task 3", "task 2", "task 1"), store.read().map { it.text })
        assertEquals(listOf("task 6", "task 5", "task 4", "task 3", "task 2"), add("task 6"))
        assertEquals(listOf("task 3", "task 6", "task 5", "task 4", "task 2"), add("  task 3 ", "run-7"))
        val kept = AgentPhoneRecentTasks(memory.prefs, key).read()
        assertEquals(listOf("task 3", "task 6", "task 5", "task 4", "task 2"), kept.map { it.text })
        assertEquals("a task keeps its earlier run too", listOf("run-7", "run-3"), kept.first().ids)
        assertEquals(kept, store.add("   ", "run"))
        assertEquals(kept, store.add("x".repeat(2_001), "run"))
        val api = File(listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile },
            "src/main/java/dev/hermes/android/data/AgentPhoneApi.kt").readText()
        val recent = api.substringAfter("internal class AgentPhoneRecentTasks").substringBefore("internal const val AGENT_PHONE_RECENT_TASKS")
        assertFalse("the test-only clear method is gone", recent.contains("fun clear()"))
    }

    @Test fun theStoredListSkipsCorruptEntriesDuplicatesAndTasksPastFive() {
        for (raw in listOf(null, "", "{not json", "{}", "[]")) assertTrue("raw: $raw", parseRecentAgentPhoneTasks(raw).isEmpty())
        val raw = JSONArray().put(" one ").put("two").put(7).put("").put("x".repeat(2_001)).put(" one")
            .put(JSONObject().put("task", " three ").put("ids", JSONArray(listOf("run-3", 7)))).put(JSONObject().put("ids", JSONArray())).put("four").put("five").put("six").toString()
        val read = parseRecentAgentPhoneTasks(raw)
        assertEquals("tasks an earlier Beacon kept as bare words stay", listOf("one", "two", "three", "four", "five"), read.map { it.text })
        assertEquals(listOf(emptyList(), emptyList(), listOf("run-3"), emptyList(), emptyList()), read.map { it.ids })
        val one = addRecentAgentPhoneTask(emptyList(), "  one  ", "a")
        assertEquals(listOf(AgentPhoneRecentTask("one", listOf("a"))), one)
        assertEquals(listOf("two", "one"), addRecentAgentPhoneTask(one, "two", "b").map { it.text })
        assertEquals(one, addRecentAgentPhoneTask(one, "", "c"))
    }

    @Test fun runAgainIsOnlyForAnEndedTaskThisPhoneSent() {
        val recent = listOf(AgentPhoneRecentTask("Open the clock", listOf("run-2", "run-1")), AgentPhoneRecentTask("Open maps"))
        fun words(id: String, state: AgentPhoneDriverState) = agentPhoneTaskToRepeat(AgentPhoneDriverTask(id, state, 3, null), recent)
        for (ended in listOf(AgentPhoneDriverState.Completed, AgentPhoneDriverState.Failed, AgentPhoneDriverState.Cancelled)) assertEquals("Open the clock", words("run-1", ended))
        assertNull(words("run-2", AgentPhoneDriverState.Running))
        assertNull("sent from another phone: its words aren't here", words("run-9", AgentPhoneDriverState.Completed))
        assertNull(agentPhoneTaskToRepeat(null, recent))
    }

    @Test fun runAgainSendsTheSameWordsOnceAndRemembersTheNewRun() = runTest {
        val sent = mutableListOf<JSONObject>()
        val answer = CompletableDeferred<AgentPhoneAnswer>()
        val endpoint = AgentPhoneEndpoint { method, route, body, _ ->
            when (method to route) {
                "GET" to "" -> AgentPhoneAnswer(200, JSONObject("""{"installed":true,"yours":true,"control_driver":"phonedriver","phone":"off","driver_task":{"id":"run-1","state":"completed","steps":3}}"""))
                "GET" to "/policy" -> AgentPhoneAnswer(200, JSONObject("""{"enabled":true}"""))
                "POST" to "/task" -> { sent += body!!; answer.await() }
                else -> AgentPhoneAnswer(200, JSONObject())
            }
        }
        val controller = AgentPhoneController(AgentPhoneApi(endpoint), this, ticks = null, cached = null)
        controller.refresh()
        val remembered = mutableListOf<Pair<String, String>>()
        repeat(2) { controller.runTaskAgain("Open the clock") { task, id -> remembered += task to id } }
        runCurrent()
        assertFalse("the button waits while the new task starts", controller.state.value.canGiveTask)
        answer.complete(AgentPhoneAnswer(202, JSONObject("""{"id":"run-2","state":"running","steps":0}""")))
        advanceUntilIdle()
        assertEquals("two taps, one task", listOf("Open the clock"), sent.map { it.getString("task") })
        assertEquals(listOf("Open the clock" to "run-2"), remembered)
        assertTrue(controller.state.value.driverTaskRunning)
        assertNull(controller.state.value.driverTaskLine)
    }

    @Test fun aRefusedRunAgainSaysWhyAndKeepsNothing() = runTest {
        val endpoint = AgentPhoneEndpoint { method, route, _, _ ->
            when (method to route) {
                "GET" to "" -> AgentPhoneAnswer(200, JSONObject("""{"installed":true,"yours":true,"control_driver":"phonedriver","phone":"off"}"""))
                "GET" to "/policy" -> AgentPhoneAnswer(200, JSONObject("""{"enabled":true}"""))
                "POST" to "/task" -> AgentPhoneAnswer(409, JSONObject("""{"detail":"The phone is busy."}"""))
                else -> AgentPhoneAnswer(200, JSONObject())
            }
        }
        val controller = AgentPhoneController(AgentPhoneApi(endpoint), this, ticks = null, cached = null)
        controller.refresh()
        controller.runTaskAgain("Open the clock") { _, _ -> error("nothing was sent") }
        advanceUntilIdle()
        assertNotNull(controller.state.value.driverTaskLine)
        assertTrue(controller.state.value.canGiveTask)
    }

    @Test fun keysAreLocalToTheAccountAndProfile() {
        val scope = Scope("https://example.com", "owner", "default")
        val key = AgentPhoneRecentTasks.key(scope, "default")
        assertTrue(key.startsWith("tasks:device:"))
        assertEquals(key, AgentPhoneRecentTasks.key(scope, "default"))
        assertNotEquals(key, AgentPhoneRecentTasks.key(scope, "work"))
        assertNotEquals(key, AgentPhoneRecentTasks.key(scope.copy(owner = "other"), "default"))
        assertNotEquals(key, AgentPhoneRecentTasks.key(scope.copy(origin = "https://other.example"), "default"))
    }

    @Test fun aChipOnlyFillsTheFieldAndOnlyASuccessfulSendIsRemembered() {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }
        val file = File(root, "src/main/java/dev/hermes/android/ui/AgentPhoneSettings.kt").readText().replace("\r\n", "\n")
        val dialog = file.substringAfter("private fun AgentPhoneTaskDialog").substringBefore("@Composable private fun PhoneHero")
        assertTrue(dialog.contains("onClick = { text = saved; error = null }"))
        assertTrue(dialog.contains("is AgentPhoneResult.Done -> { taskSent(task, result.value.id); close() }"))
        assertTrue(dialog.contains("is AgentPhoneResult.Refused -> error = result.line"))
        assertEquals(1, Regex("taskSent\\(").findAll(dialog).count())
        assertTrue(dialog.indexOf("taskSent(") > dialog.indexOf("when (val result = giveTask"))
        val chip = dialog.substringAfter("AssistChip(").substringBefore("label = {")
        assertFalse(chip.contains("giveTask"))
        assertTrue(file.contains("AgentPhoneRecentTasks("))
        assertTrue(file.contains("AgentPhoneRecentTasks.key(scoped.scope, profile)"))
        assertTrue(file.contains("val taskSent = { task: String, id: String -> recentTasks = recentStore?.add(task, id) ?: recentTasks }"))
        assertTrue(file.contains("AgentPhoneTaskDialog(state.canGiveTask, giveTask, actions.recentTasks.map { it.text }, actions.taskSent)"))
        assertTrue("Run again waits while a task can't be given", file.contains("TextButton(onClick = { actions.runTaskAgain(words) }, enabled = state.canGiveTask,"))
    }
}
