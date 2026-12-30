package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.core.copy
import org.junit.Assert.*
import org.junit.Test

class AuditR8aDraftTest {
    @Test fun aMissingBoardsDraftStaysInItsOriginalProtectedRow() = kotlinx.coroutines.runBlocking {
        val scope = dev.hermes.android.core.Scope("https://example.com", "owner", "work")
        val first = dev.hermes.android.data.InMemoryProjectionCache()
        val edited = draft().put("title", "Keep the original words")
        first.write(scope, "kanban-draft:gone", edited.toString(), protected = true)
        first.write(scope, "kanban-draft:default", edited.toString(), protected = true)
        first.write(scope.copy(profile = "default"), "kanban-draft:gone", edited.toString(), protected = true)
        first.write(scope, "other-kind", json("name" to "Not a task").toString(), protected = true)
        first.write(scope, "phone-editors", json("name" to "Not a task").toString(), protected = true)
        val reopened = dev.hermes.android.data.InMemoryProjectionCache(initialSaved = first.savedSnapshot)
        var candidates = 0
        val kept = reopened.cache.missingBoardDrafts(scope, listOf("default")) { candidates++; recoverableBoardDraft(it) }
        assertEquals("only the unknown kinds reach the draft parser", 2, candidates)
        val (id, raw) = kept.entries.single()
        val slot = kanbanDraftKey(edited.getString("id"))
        assertEquals("Keep the original words", kanbanDraftRecords(raw).getJSONObject(slot).getString("title"))
        reopened.cache.edit { updateProtectedRow(scope, id) { "" } }
        assertNull(reopened.read(scope, "kanban-draft:gone"))
        assertNotNull(reopened.read(scope, "kanban-draft:default"))
        assertNotNull(reopened.read(scope.copy(profile = "default"), "kanban-draft:gone"))
    }

    @Test fun listedBoardSelectionKeepsTheSameRecoveryInputs() {
        val listed = setOf("default", "work")
        assertEquals(kanbanDraftExclusions(listed, "default"), kanbanDraftExclusions(listed, "work"))
        assertEquals(setOf("default", "work", "opening"), kanbanDraftExclusions(listed, "opening"))
    }

    @Test fun twoTaskEditsUseTheLiveRecordBeforeEitherHasDrawn() {
        var raw = draft().toString()
        val slot = kanbanDraftKey("task-a")
        fun change(field: String, value: String) { raw = updateKanbanDraft(raw, slot) { it?.put(field, value) } }
        change("title", "New title")
        change("assignee", "another")
        val kept = kanbanDraftRecords(raw).getJSONObject(slot)
        assertEquals("New title", kept.getString("title"))
        assertEquals("another", kept.getString("assignee"))
        assertEquals("Notes", kept.getString("body"))
        assertEquals("", updateKanbanDraft(raw, slot) { null })
    }

    private fun draft(id: String = "task-a") = json("id" to id, "key" to "draft-key", "title" to "First", "body" to "Notes", "assignee" to "default",
        "base" to json("title" to "First", "body" to "Notes", "assignee" to "default"))

    @Test fun unchangedEditAndEmptyNewDraftCanBeDiscardedOnCancel() {
        assertFalse(kanbanDraftChanged(draft()))
        assertFalse(kanbanDraftChanged(json("id" to "", "key" to "new-draft", "title" to "", "body" to "", "assignee" to "")))
        for (field in listOf("title", "body", "assignee")) assertTrue(kanbanDraftChanged(draft().copy().put(field, "edited")))
    }

    @Test fun taskDraftsAndNewTaskDraftHaveSeparateIdentities() {
        val first = draft()
        val second = draft("task-b").put("title", "Second")
        val records = kanbanDraftRecords(first.toString())
        records.put(kanbanDraftKey("task-b"), second)
        records.put(kanbanDraftKey(""), json("id" to "", "title" to "New task"))
        val restored = kanbanDraftRecords(records.toString())
        assertEquals("First", restored.getJSONObject(kanbanDraftKey("task-a")).getString("title"))
        assertEquals("Second", restored.getJSONObject(kanbanDraftKey("task-b")).getString("title"))
        assertEquals("New task", restored.getJSONObject(kanbanDraftKey("")).getString("title"))
        restored.remove(kanbanDraftKey("task-a"))
        assertFalse(restored.has(kanbanDraftKey("task-a")))
        assertTrue(restored.has(kanbanDraftKey("task-b")))
        assertNotEquals(kanbanDraftKey(""), kanbanDraftKey("new"))
    }
}
