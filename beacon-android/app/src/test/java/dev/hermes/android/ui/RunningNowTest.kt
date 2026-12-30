package dev.hermes.android.ui

import dev.hermes.android.core.objects
import dev.hermes.android.data.NativeBoardCard
import dev.hermes.android.data.kanbanBoardKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunningNowTest {
    private fun chat(id: String, title: String, source: String = "webui", profile: String = "work") =
        JSONObject().put("session_id", id).put("title", title).put("profile", profile).put("source", source)

    private fun job(id: String, thread: String, state: String = "scheduled", nextRunAt: String = "", liveExecution: Boolean = false,
        lastStatus: String = "") =
        JSONObject().put("id", id).put("name", "Synthetic $id").put("deliver", "phone:$thread").put("state", state)
            .put("next_run_at", nextRunAt).apply {
                if (lastStatus.isNotBlank()) put("last_status", lastStatus)
                if (liveExecution) put("live_execution", JSONObject().put("attempt", 1))
            }

    private fun card(id: String, title: String, status: String) =
        NativeBoardCard(id, title, "", status, "", 0)

    private fun boards(vararg rows: Pair<String, Int>) = JSONObject().put("boards", JSONArray().apply {
        rows.forEach { (slug, running) -> put(JSONObject().put("slug", slug).put("counts", JSONObject().put("running", running))) }
    })

    private fun boardDocument(id: String, title: String, status: String = "running") =
        JSONObject().put("columns", JSONArray().put(JSONObject().put("name", status)
            .put("tasks", JSONArray().put(JSONObject().put("id", id).put("title", title)))))

    @Test fun aReplyingChatIsListedWithTheOneThingItRuns() {
        val entries = runningNowEntries(listOf(chat("chat-one", "Synthetic notes")), "work",
            working = mapOf("work" to mapOf("chat-one" to "working")), schedules = emptyMap())
        assertEquals(listOf(RunningNowEntry("chat:work:chat-one", "Synthetic notes", 1)), entries.map { it.copy(chat = null) })
        assertEquals("chat-one", dev.hermes.android.core.sessionRowId(entries.single().chat!!))
    }

    @Test fun aWaitingChatCountsItsReplyAndOnlyLiveSchedules() {
        val rows = listOf(chat("thread-one", "Synthetic thread", source = "thread"))
        val schedules = mapOf("work" to JSONObject().put("jobs", JSONArray()
            .put(job("live-execution", "thread-one", state = "scheduled", liveExecution = true))
            .put(job("live-after-error", "thread-one", state = "scheduled", lastStatus = "error", liveExecution = true))
            .put(job("due", "thread-one", nextRunAt = "2026-12-20T09:59:00Z"))
            .put(job("later", "thread-one", nextRunAt = "2026-12-20T10:30:00Z"))))
        val entries = runningNowEntries(rows, "work", working = mapOf("work" to mapOf("thread-one" to "waiting")), schedules = schedules)
        assertEquals("a waiting reply and the two live Hermes runs make three; a passed due time without a live execution runs nothing", 3, entries.single().work)
    }

    @Test fun aChatWhoseOnlyWorkIsALiveScheduleShowsTheSameDotTheGroupCounts() {
        val rows = listOf(chat("thread-one", "Synthetic thread", source = "thread"))
        val schedules = mapOf("work" to JSONObject().put("jobs", JSONArray().put(job("live", "thread-one", liveExecution = true))))
        // An inventory entry already means the chat is working, so "no reply work" is the chat missing from it.
        val quiet = mapOf("chat-two" to "working")
        val entries = runningNowEntries(rows, "work", working = mapOf("work" to quiet), schedules = schedules)
        val live = liveScheduledRuns(listOf(job("live", "thread-one", liveExecution = true)), "thread-one")
        assertEquals("the group lists the schedule-only chat, so its own row must show a dot too", 1, entries.single().work)
        assertEquals(BeaconPresence.Thinking, historyRowPresence(quiet, "thread-one", "", live))
        assertEquals("a reply that needs the owner stays NeedsYou while its schedule runs", BeaconPresence.NeedsYou,
            historyRowPresence(mapOf("thread-one" to "waiting"), "thread-one", "", live))
        assertEquals(BeaconPresence.Idle, historyRowPresence(mapOf("chat-two" to "working"), "thread-one", "", scheduledRuns = 0))
    }

    @Test fun aLiveExecutionStillCountsWhenTheLastRunFailedOrTheJobWasPausedMidRun() {
        val jobs = listOf(
            job("failed-last", "thread-one", state = "scheduled", lastStatus = "error", liveExecution = true),
            job("delivery-failed", "thread-one", state = "scheduled", lastStatus = "delivery_failed", liveExecution = true),
            job("paused-live", "thread-one", state = "paused", liveExecution = true),
        )
        assertEquals(3, liveScheduledRuns(jobs, "thread-one"))
    }

    @Test fun aPassedDueTimeWithoutALiveExecutionRunsNothing() {
        val jobs = listOf(job("due", "thread-one", nextRunAt = "2026-12-20T09:59:00Z"))
        assertEquals(0, liveScheduledRuns(jobs, "thread-one"))
    }

    @Test fun aPausedEndedOrFailedScheduleRunsNothing() {
        val jobs = JSONArray().put(job("paused", "thread-one", state = "paused", nextRunAt = "2026-12-20T09:00:00Z"))
            .put(job("ended", "thread-one", state = "completed", nextRunAt = "2026-12-20T09:00:00Z"))
            .put(job("failed", "thread-one", state = "error", nextRunAt = "2026-12-20T09:00:00Z", lastStatus = "error"))
        assertEquals(0, liveScheduledRuns(jobs.objects(), "thread-one"))
    }

    @Test fun aBoardPollStoresOnlyChangedBoardsAndCounts() {
        val current = mapOf(
            dev.hermes.android.data.KANBAN_BOARDS_KEY to boards("default" to 1),
            kanbanBoardKey("default") to boardDocument("task-1", "Task").put("latest_event_id", 7),
        )
        val unchanged = mapOf(
            dev.hermes.android.data.KANBAN_BOARDS_KEY to boards("default" to 1),
            kanbanBoardKey("default") to boardDocument("task-1", "Task").put("latest_event_id", 7),
        )
        assertTrue("an unchanged tick writes nothing", changedRunningBoards(current, unchanged).isEmpty())
        val counted = mapOf(
            dev.hermes.android.data.KANBAN_BOARDS_KEY to boards("default" to 0),
            kanbanBoardKey("default") to boardDocument("task-1", "Task").put("latest_event_id", 7),
        )
        assertEquals(setOf(dev.hermes.android.data.KANBAN_BOARDS_KEY), changedRunningBoards(current, counted).keys)
        val moved = mapOf(
            dev.hermes.android.data.KANBAN_BOARDS_KEY to boards("default" to 1),
            kanbanBoardKey("default") to boardDocument("task-1", "Task").put("latest_event_id", 8),
        )
        assertEquals(setOf(kanbanBoardKey("default")), changedRunningBoards(current, moved).keys)
        assertEquals(setOf(kanbanBoardKey("new")), changedRunningBoards(current, mapOf(kanbanBoardKey("new") to boardDocument("t", "New"))).keys)
    }

    @Test fun settingsCountKeepsTheRunningNowHeadingAgreeingWithWorkOutsideTheDrawer() {
        assertEquals(2, runningNowHeadingCount(0, 2))
        assertEquals(0, runningNowOutsideWork(0, 0))
        assertEquals(2, runningNowOutsideWork(0, 2))
        assertEquals(1, runningNowOutsideWork(2, 3))
        assertEquals(0, runningNowOutsideWork(2, 2))
        assertEquals(3, runningNowHeadingCount(3, 2))
    }

    @Test fun runningBoardTasksAreListedAfterTheChatsAndOpenTheBoard() {
        val rows = listOf(chat("chat-one", "Synthetic notes"))
        val entries = runningNowEntries(rows, "work", working = emptyMap(), schedules = emptyMap(),
            boards = listOf("default" to card("task-1", "Synthetic task", "running"), "default" to card("task-2", "Idle task", "todo")))
        assertEquals(listOf("kanban:default:task-1"), entries.map { it.key })
        assertEquals(null, entries.single().chat)
    }

    @Test fun runningBoardSlugsUseLatestCountsAndMissingCountsFailOpen() {
        assertEquals(setOf("default", "ops"), runningBoardSlugs(boards("default" to 2, "idle" to 0, "ops" to 1)))
        assertTrue(runningBoardSlugs(JSONObject().put("boards", JSONArray().put(JSONObject().put("slug", "default")))).isEmpty())
        assertTrue(runningBoardSlugs(null).isEmpty())
    }

    @Test fun staleBoardDocumentsAreDroppedWhenLatestCountsSayZero() {
        val documents = mapOf(
            kanbanBoardKey("default") to boardDocument("task-1", "Finished task"),
            kanbanBoardKey("ops") to boardDocument("task-2", "Live task"),
        )
        assertEquals(listOf("ops" to "task-2"), runningBoardCards(boards("default" to 0, "ops" to 1), documents).map { it.first to it.second.id })
    }

    @Test fun nothingRunningIsAQuietEmptyGroup() {
        val entries = runningNowEntries(listOf(chat("chat-one", "Synthetic notes")), "work",
            working = mapOf("work" to emptyMap()), schedules = emptyMap())
        assertTrue("no group at all when no chat runs anything", entries.isEmpty())
    }

    @Test fun anotherProfilesWorkIsNotThisProfilesRow() {
        val entries = runningNowEntries(listOf(chat("chat-one", "Other profile", profile = "home")), "work",
            working = mapOf("home" to mapOf("chat-one" to "working")), schedules = emptyMap())
        assertEquals(listOf("chat:home:chat-one"), entries.map { it.key })
    }
}
