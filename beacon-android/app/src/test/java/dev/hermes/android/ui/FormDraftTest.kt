package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is typed into a form outlives Android ending Beacon; a secret is never written down. */
class FormDraftTest {
    private fun project() = ActionForm("New project", "/api/projects/create", listOf(Field("name"), Field("description", type = FieldType.MULTILINE)))
    private fun rename(chat: String) = ActionForm("Rename", "/api/session/rename", listOf(Field("title")), json("session_id" to chat, "title" to "Old name"))

    @Test fun everyFormWithFieldsAndNoSecretKeepsItsWords() {
        assertTrue(keepsFormDraft(project()))
        assertTrue(keepsFormDraft(rename("a")))
        assertFalse("nothing to type", keepsFormDraft(ActionForm("Delete?", "/api/x", emptyList())))
        assertFalse("one secret field and nothing of the form is saved",
            keepsFormDraft(ActionForm("Server", "/api/x", listOf(Field("name"), Field("token", type = FieldType.SECRET)))))
    }

    @Test fun eachFormHasItsOwnCopyAndSavedSchedulesKeepTheirs() {
        assertEquals("schedule-form:/api/crons/update:task-a",
            formDraftKey(ActionForm("Edit", "/api/crons/update", listOf(Field("name")), json("job_id" to "task-a"))))
        assertNotEquals("two forms that call no address", formDraftKey(ActionForm("Add a rule", "", listOf(Field("text")))),
            formDraftKey(ActionForm("Custom model", "", listOf(Field("text")))))
    }

    @Test fun onlyWhatHeChangedIsSaved() {
        val opened = rename("a").let { it.copy(values = formValues(it)) }
        assertEquals("{}", formDraft(opened).toString())
        assertEquals("""{"title":"New name"}""", formDraft(opened.copy(values = mapOf("title" to "New name"))).toString())
    }

    private fun opened(form: ActionForm) = form.copy(values = formValues(form))
    /** What Android ending Beacon does: the draft of [typed] laid over the form as it opens the next time. */
    private fun reopened(typed: ActionForm, next: ActionForm) = restoreFormDraft(opened(next), formDraft(typed))
    private fun schedule(prompt: String) = ActionForm("Edit schedule", "/api/crons/update", listOf(Field("prompt")), json("job_id" to "task-a", "prompt" to prompt))

    @Test fun aPickedDateAndABranchCountSurviveWhatMovedSince() {
        fun once(tomorrow: String) = ActionForm("Create schedule", "/api/crons/create", listOf(Field("_once_date")), json("_once_date" to tomorrow))
        val picked = opened(once("2026-12-25")).copy(values = mapOf("_once_date" to "2026-12-30"))
        assertEquals("2026-12-30", reopened(picked, once("2026-12-26")).values["_once_date"])
        fun branch(messages: Int) = ActionForm("Branch", "/api/session/branch", listOf(Field("keep_count")), json("session_id" to "a", "keep_count" to messages))
        val five = opened(branch(8)).copy(values = mapOf("keep_count" to "5"))
        assertEquals("5", reopened(five, branch(9)).values["keep_count"])
    }

    @Test fun aScheduleChangedOnThePcSaysSoOverHisDraft() {
        val typed = opened(schedule("old")).copy(values = mapOf("prompt" to "mine"))
        assertEquals("", reopened(typed, schedule("old")).error)
        val changed = reopened(typed, schedule("from the PC"))
        assertEquals(SCHEDULE_CHANGED, changed.error)
        assertEquals("his words stand", "mine", changed.values["prompt"])
        // Still so after another letter and another end of Beacon: the draft keeps what his edit began on.
        assertEquals(SCHEDULE_CHANGED, reopened(changed.copy(values = mapOf("prompt" to "mine more"), error = ""), schedule("from the PC")).error)
    }

    @Test fun aRetryAfterARestartIsTheSameRequest() {
        fun create(request: String) = ActionForm("New project", "/api/projects/create", listOf(Field("name")), json("request_id" to request))
        val typed = opened(create("first")).copy(values = mapOf("name" to "Travel"))
        assertEquals("first", reopened(typed, create("second")).seed.getString("request_id"))
    }

    @Test fun twoCardsDoNotShareAnHourAndAListRenameKeepsNothing() {
        fun card(of: String) = ActionForm("Create schedule", "/api/crons/create", listOf(Field("_hour")), json("_for" to of))
        assertNotEquals(formDraftKey(card("brief:local")), formDraftKey(card("review:local")))
        assertFalse("no chat id, so nothing says whether the chat is private",
            keepsFormDraft(ActionForm("Rename", "", listOf(Field("title")))))
    }
}
