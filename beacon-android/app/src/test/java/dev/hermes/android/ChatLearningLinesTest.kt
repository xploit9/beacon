package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLearningLinesTest {
    @Test fun aPluginNoteKeepsItsServerTimeInMilliseconds() {
        val note = learningNote(json("id" to "call-1:0", "text" to "Memory updated", "at" to 1_700_000_000.5, "kind" to "learning"))
        assertEquals(1_700_000_000_500L, note?.at)
        assertEquals("Memory updated", note?.text)
        assertNull(learningNote(json("id" to "bad id", "text" to "Memory updated", "at" to 1_700_000_000)))
        assertNull(learningNote(json("id" to "call-2:0", "text" to " ", "at" to 1_700_000_000)))
    }

    @Test fun aRepeatedNoteStaysOnceAndTheListIsBounded() {
        val first = LearningNote("a", "Memory updated", 10)
        val second = LearningNote("b", "Skill 'x' created", 20)
        val merged = mergeLearningNotes(listOf(first), listOf(LearningNote("a", "Memory updated", 15), second))
        assertEquals(listOf("a", "b"), merged.map { it.id })
        assertEquals(15L, merged.first().at)
        val many = (0 until LEARNING_NOTES_MAX + 5).map { LearningNote("n$it", "line $it", it.toLong() + 1) }
        assertEquals(LEARNING_NOTES_MAX, mergeLearningNotes(emptyList(), many).size)
        assertEquals("n${LEARNING_NOTES_MAX + 4}", mergeLearningNotes(emptyList(), many).last().id)
    }

    @Test fun notesDrawUnderTheReplyTheyFollowed() {
        val messages = listOf(
            0 to Message("u1", "user", "hi", recordedAt = 1_000),
            1 to Message("a1", "assistant", "reply", recordedAt = 2_000),
            2 to Message("u2", "user", "next", recordedAt = 4_000),
        )
        val notes = listOf(LearningNote("n1", "Memory updated", 2_500), LearningNote("n2", "Skill 'x' created", 3_500), LearningNote("n3", "late", 5_000))
        val out = interleaveLearningNotes(messages, notes)
        assertEquals(listOf("u1", "a1", "learning:n1", "learning:n2", "u2", "learning:n3"), out.map { it.second.id })
        assertEquals("learning", out.first { it.second.id == "learning:n1" }.second.displayKind)
    }

    @Test fun aSavedNoteListRoundTripsWithItsKind() {
        val notes = listOf(LearningNote("a", "Memory updated", 1_700_000_000_010), LearningNote("b", "Skill 'x' created", 1_700_000_000_020, "learning"))
        assertEquals(notes, decodeLearningNotes(encodeLearningNotes(notes)))
        assertTrue(decodeLearningNotes("not json").isEmpty())
    }

    @Test fun aNoteEarnedDuringTheTurnDrawsUnderItsStoredReply() {
        val stored = listOf(
            0 to Message("u1", "user", "hi", recordedAt = 1_000),
            1 to Message("a1", "assistant", "reply", recordedAt = 3_000),
        )
        val note = LearningNote("n1", "Memory updated", 2_000)
        // Hermes records the review before the finished row is stored: the line still draws under the answer.
        assertEquals(listOf("u1", "a1", "learning:n1"), interleaveLearningNotes(stored, listOf(note)).map { it.second.id })
        // While the turn is still running there is no reply row yet, so the line follows the message it has.
        assertEquals(listOf("u1", "learning:n1"), interleaveLearningNotes(stored.take(1), listOf(note)).map { it.second.id })
    }

    @Test fun hermesEventLinesKeepTheirOwnWording() {
        val fallback = eventNote("fallback_switch", json("message" to "Switched to fallback model: x"), 10)
        assertEquals("fallback", fallback?.kind)
        assertEquals("Switched to fallback model: x", fallback?.text)
        assertEquals("[btw \"why\" (t1)]\nsynthetic answer", eventNote("btw_complete", json("message" to "synthetic answer", "question" to "why", "task_id" to "t1"), 20)?.text)
        assertEquals("[bg t2]\nsynthetic result", eventNote("background_complete", json("message" to "synthetic result", "task_id" to "t2"), 30)?.text)
        assertEquals("plugin", eventNote("plugin_card", json("message" to "card words", "card_id" to "card-1"), 40)?.kind)
        assertNull(eventNote("fallback_switch", json("message" to " "), 50))
        assertNull(eventNote("warning", json("message" to "ordinary warning"), 60))
    }

    @Test fun thePlanBlockReadsGoalTodosAndTheirRevisions() {
        val route = json(
            "goal" to json("title" to "Ship 1.2.10", "status" to "active", "turns_used" to 2, "max_turns" to 10),
            "todos" to json("revision" to 3, "todos" to JSONArray()
                .put(json("id" to "1", "content" to "write the line", "status" to "completed"))
                .put(json("id" to "2", "content" to "run the gates", "status" to "in_progress"))),
        )
        val plan = chatPlan(route)
        assertTrue(plan.shown)
        assertEquals("Ship 1.2.10", plan.goal?.string("title"))
        assertEquals(listOf("write the line", "run the gates"), planTodos(plan).map { it.content })
        assertEquals("[x]", planTodoMarker(planTodos(plan).first().status))
        assertEquals("[>]", planTodoMarker(planTodos(plan).last().status))

        val older = plan.withTodos(json("revision" to 2, "todos" to JSONArray().put(json("id" to "1", "content" to "stale", "status" to "pending"))))
        assertEquals(plan.todos.toString(), older.todos.toString())
        val newer = plan.withTodos(json("revision" to 4, "todos" to JSONArray().put(json("id" to "3", "content" to "newer", "status" to "pending"))))
        assertEquals(listOf("newer"), planTodos(newer).map { it.content })
        assertEquals(4L, newer.todoRevision)

        val control = plan.withControl(json("goal" to json("title" to "Ship 1.2.10", "status" to "paused"), "revision" to "r1"))
        assertEquals("paused", control.goal?.string("status"))
        assertEquals(control, control.withControl(json("goal" to json("title" to "ignored", "status" to "active"), "revision" to "r1")))
        assertEquals(null, plan.withControl(json("goal" to json("title" to "old", "status" to "cleared"), "revision" to "r2")).goal)

        val restored = decodeChatPlan(encodeChatPlan(control))
        assertEquals("Ship 1.2.10", restored.goal?.string("title"))
        assertEquals(3L, restored.todoRevision)
        assertEquals("r1", restored.controlRevision)
        assertFalse(chatPlan(json("goal" to JSONObject.NULL)).shown)
    }
}
