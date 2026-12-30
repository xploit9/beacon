package dev.hermes.android.agentphone

import dev.hermes.android.data.AgentPhoneActivity
import dev.hermes.android.data.AgentPhoneRecentTask
import dev.hermes.android.data.parseAgentPhoneActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentActivityGroupTest {
    private fun row(seq: Int, session: String = "", task: String = "") =
        AgentPhoneActivity(seq * 1_000L, "Clock", "tap", "Open", false, "done", seq.toLong(), session = session, task = task)

    @Test fun rowsFoldByTaskAndChatWithoutReorderingNewestFirst() {
        val rows = listOf(row(7, "chat-a", "task-1"), row(6, "chat-a", "task-1"), row(5, "chat-a", "task-2"),
            row(4, "chat-a", "task-1"), row(3, "chat-b", ""), row(2), row(1))
        val folds = foldAgentActivity(rows)
        assertEquals(listOf(7L, 6L, 4L), folds[0].rows.map { it.seq })
        assertEquals("task-1", folds[0].task)
        assertEquals("chat-a", folds[0].session)
        assertEquals(listOf(5L), folds[1].rows.map { it.seq })
        assertEquals(listOf(3L), folds[2].rows.map { it.seq })
        assertEquals("chat-b", folds[2].session)
        assertEquals(listOf(2L), folds[3].rows.map { it.seq })
        assertEquals(listOf(1L), folds[4].rows.map { it.seq })
        assertNotSame(folds[3], folds[4])
    }

    private fun fold(session: String = "", task: String = "") = foldAgentActivity(listOf(row(1, session, task))).single()

    @Test fun aGroupIsCalledByItsTaskOrItsChatAndOpensOnlyAChatBeaconHas() {
        val index = JSONObject().put("sessions", JSONArray(listOf(
            JSONObject().put("session_id", "chat-a").put("title", " Book dinner "),
            JSONObject().put("session_id", "chat-new").put("title", ""),
            JSONObject().put("session_id", "chat-old").put("title", "Last year").put("archived", true),
            JSONObject().put("session_id", "chat-own").put("title", "Auto title"),
        )))
        val names = ActivityNames(index, listOf(AgentPhoneRecentTask("Open the timetable", listOf("run-2", "run-1"))), "chat-own", "Beacon")
        assertEquals("the chat's title, for a task the assistant started there", "Book dinner", names.of(fold("chat-a", "turn-9")))
        assertEquals("both runs of a task given here", listOf("Open the timetable", "Open the timetable"), listOf("run-1", "run-2").map { names.of(fold(task = "mobile-phone-$it")) })
        assertEquals("the assistant's own chat goes by its name", "Beacon", names.of(fold("chat-own")))
        for (unknown in listOf(fold("chat-new"), fold("chat-gone", "t"), fold(task = "mobile-phone-elsewhere"), fold(task = "run-1"))) assertNull(names.of(unknown))

        for (chat in listOf("chat-a", "chat-new", "chat-own")) assertTrue(chat, names.opens(fold(chat)))
        assertFalse("an archived chat's tap would do nothing", names.opens(fold("chat-old")))
        for (none in listOf(fold("chat-gone"), fold(task = "mobile-phone-run-1"))) assertFalse(names.opens(none))
        assertNull("nothing saved yet", ActivityNames().of(fold("chat-a")))
        assertFalse(ActivityNames().opens(fold("chat-a")))
    }

    @Test fun aDifferentChatWithTheSameTaskStaysSeparate() {
        val folds = foldAgentActivity(listOf(row(9, "chat-a", "task-1"), row(8, "chat-b", "task-1")))
        assertEquals(listOf(listOf(9L), listOf(8L)), folds.map { fold -> fold.rows.map { it.seq } })
    }

    @Test fun oldRowsWithEmptyIdsStaySingleAndParserDefaultsDefensively() {
        val parsed = parseAgentPhoneActivity(JSONObject().put("activity", JSONArray(listOf(
            JSONObject().put("seq", 3).put("at", 10).put("session", 42).put("task", "task-x"),
            JSONObject().put("seq", 2).put("at", 10),
        ))))
        assertEquals("", parsed[0].session)
        assertEquals("task-x", parsed[0].task)
        assertEquals("", parsed[1].session)
        assertEquals("", parsed[1].task)
        assertEquals(2, foldAgentActivity(parsed).size)
    }
}
