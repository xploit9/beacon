package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.*
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

/** design-129: the state behind the easy Kanban journey (first-run hint, hand-off to the assistant, live board). */
class KanbanJourneyTest {
    @Test fun onlyTheExactTaskAnswerEndsItsActions() {
        assertTrue(ApiFailure(404, "task a not found").taskGone("a"))
        assertFalse(ApiFailure(404, "task b not found").taskGone("a"))
        assertFalse(ApiFailure(404, "Not Found").taskGone("a"))
        assertFalse(ApiFailure(500, "task a not found").taskGone("a"))
    }

    private fun card(id: String, status: String, assignee: String = "") = NativeBoardCard(id, "Task $id", "", status, assignee, 0)
    private val profiles = listOf(json("name" to "default"), json("name" to "coder"))

    @Test fun theHintIsRememberedPerAccountAndProfileButNotPerChat() {
        val home = Scope("https://hermes.example", "owner", "default", session = "chat-a")
        assertEquals(kanbanHintKey(home), kanbanHintKey(home.copy(session = "chat-b")))
        assertNotEquals(kanbanHintKey(home), kanbanHintKey(home.copy(profile = "work")))
        assertNotEquals(kanbanHintKey(home), kanbanHintKey(home.copy(origin = "https://other.example")))
        assertNotEquals(kanbanHintKey(home), kanbanHintKey(home.copy(owner = "someone")))
    }

    @Test fun theHintShowsOnceThereIsATaskAndNeverAfterItIsRetired() {
        assertFalse(kanbanHintShown(dismissed = false, cards = emptyList()))
        assertFalse(kanbanHintShown(dismissed = false, cards = listOf(card("a", "archived"))))
        assertTrue(kanbanHintShown(dismissed = false, cards = listOf(card("a", "todo"))))
        assertFalse(kanbanHintShown(dismissed = true, cards = listOf(card("a", "todo"))))
    }

    @Test fun beaconIsOfferedOnlyWhenThisHermesListsItsProfile() {
        assertEquals("default", kanbanAssistantAssignee("default", profiles))
        assertEquals("", kanbanAssistantAssignee("work", profiles))
        assertEquals("", kanbanAssistantAssignee("", profiles))
        assertEquals("", kanbanAssistantAssignee("default", emptyList()))
    }

    @Test fun aTaskCanBeGivenWhileNobodyRunsItAndItIsNotFinished() {
        assertTrue(kanbanCanGive(card("a", "todo"), "default"))
        assertTrue(kanbanCanGive(card("a", "ready", "coder"), "default"))
        assertTrue(kanbanCanGive(card("a", "blocked"), "default"))
        assertFalse(kanbanCanGive(card("a", "todo", "default"), "default"))
        for (status in listOf("running", "done", "archived")) assertFalse(status, kanbanCanGive(card("a", status), "default"))
        assertFalse(kanbanCanGive(card("a", "todo"), ""))
    }

    @Test fun theBoardReadsAgainOnlyWhileABotMayMoveATask() {
        assertTrue(kanbanBoardLive(listOf(card("a", "running"))))
        assertTrue(kanbanBoardLive(listOf(card("a", "ready", "default"))))
        assertTrue(kanbanBoardLive(listOf(card("a", "todo", "default"))))
        assertFalse(kanbanBoardLive(listOf(card("a", "ready"), card("b", "todo"), card("c", "done", "default"), card("d", "blocked", "default"))))
        assertFalse(kanbanBoardLive(emptyList()))
    }

    @Test fun thePhoneShowsTheEverydayColumnsAndAnyOtherThatHoldsATask() {
        assertEquals(listOf("todo", "ready", "running", "done"), kanbanShownStatuses(emptyList()))
        assertEquals(listOf("triage", "todo", "ready", "running", "review", "done"), kanbanShownStatuses(listOf(card("a", "review"), card("b", "triage"))))
        assertEquals(listOf("todo", "ready", "running", "done", "archived"), kanbanShownStatuses(listOf(card("a", "archived"))))
        assertTrue(kanbanShownStatuses(emptyList()).all { it in boardStatuses })
    }

    @Test fun onlyATaskThatReachedDoneSinceTheLastReadIsNamed() {
        val before = listOf(card("a", "running", "default"), card("b", "done"), card("c", "ready", "default"))
        val after = listOf(card("a", "done", "default"), card("b", "done"), card("c", "running", "default"), card("d", "done"))
        assertEquals(listOf("a"), kanbanNewlyDone(before, after).map { it.id })
        assertTrue(kanbanNewlyDone(after, after).isEmpty())
    }

    @Test fun theOpenColumnFollowsATaskThatMovedOutOfIt() {
        val watched = listOf(card("a", "ready", "default"))
        assertEquals("done", kanbanFollowColumn("ready", watched, listOf(card("a", "done", "default"))))
        assertEquals("running", kanbanFollowColumn("", watched, listOf(card("a", "running", "default"))))
        // The column still holds a task, the task was deleted, or nothing left the open column: stay.
        assertNull(kanbanFollowColumn("ready", watched + card("b", "ready"), listOf(card("a", "done", "default"), card("b", "ready"))))
        assertNull(kanbanFollowColumn("ready", watched, emptyList()))
        assertNull(kanbanFollowColumn("todo", watched, listOf(card("a", "done", "default"))))
    }

    @Test fun creatingATaskReturnsHermesDispatcherWarning() = runBlocking<Unit> {
        var warning = "No gateway is running"
        val c = BeaconClient(AuthContext("https://native.example", emptyList(), owner = "owner", profile = "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val body = """{"task":{"id":"t_1","title":"New","body":"","assignee":"default","status":"ready","priority":0}${if (warning.isBlank()) "" else ",\"warning\":\"$warning\""}}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody("application/json".toMediaType())).build()
            }
        }
        val requestId = "0b6d3c0e-6d0e-4a6f-9d6c-4a1f6f0b7c11" // a fixed idempotency id for the test
        val (task, note) = NativeBoards(c).create("default", boardTaskFields("New", "", "default"), requestId)
        assertEquals("ready", task.status); assertEquals("No gateway is running", note)
        warning = ""
        assertEquals("", NativeBoards(c).create("default", boardTaskFields("New", "", "default"), requestId).second)
    }
}
