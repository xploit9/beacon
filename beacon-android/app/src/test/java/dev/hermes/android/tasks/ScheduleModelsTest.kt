package dev.hermes.android.tasks

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 430: a schedule's model is one drop-down of the profile's own models, not two free-text fields. Hermes stores model and
 * provider on the job and follows the main model when the job has none (cron/jobs.py, hermes_cli/web_routers/cron.py).
 */
class ScheduleModelsTest {
    private fun models() = JSONObject().put("groups", JSONArray(listOf(
        JSONObject().put("provider_id", "openai").put("provider", "OpenAI")
            .put("models", JSONArray(listOf(JSONObject().put("id", "gpt-5.2"), JSONObject().put("id", "gpt-5.2-mini")))),
        JSONObject().put("provider_id", "anthropic").put("provider", "Anthropic")
            .put("models", JSONArray(listOf(JSONObject().put("id", "claude-opus-4.6")))),
    )))

    /** One drop-down of the profile's models, "Same as chat" first, grouped provider by provider. */
    @Test fun theModelDropDownIsTheProfilesOwnList() {
        val options = scheduleModelOptions(models(), "Same as chat")
        assertEquals("Same as chat", options.first().label)
        assertEquals("", scheduleModelValue(options.first().provider, options.first().model))
        assertEquals(listOf("GPT 5.2 · OpenAI", "GPT 5.2 Mini · OpenAI", "Claude Opus 4.6 · Anthropic"), options.drop(1).map { it.label })
        assertEquals(listOf("openai", "openai", "anthropic"), options.drop(1).map { it.provider })
    }

    @Test fun unavailableSavedModelIsAStatusAndNotAChoice() {
        val options = scheduleModelOptions(models(), "Same as chat")
        val saved = scheduleModelValue("legacy", "old-model")
        assertTrue(options.none { scheduleModelValue(it.provider, it.model) == saved })
        val noProvider = scheduleModelValue("", "old-model")
        assertEquals("Old Model \u00b7 Not set up", scheduleModelLabels(options, "", "old-model", "Not set up")[noProvider])
        assertEquals("Old Model · Not set up", scheduleModelLabels(options, "legacy", "old-model", "Not set up")[saved])
        val original = JSONObject().put(SCHEDULE_MODEL_FIELD, saved).put("provider", "legacy").put("model", "old-model")
        val unchanged = applyScheduleModel(JSONObject().put(SCHEDULE_MODEL_FIELD, saved).put("_original", original), SCHEDULE_MODEL_FIELD)
        assertTrue(!unchanged.has("provider") && !unchanged.has("model"))
    }

    /** "Same as chat" saves no model and no provider; any other pick saves both together. */
    @Test fun thePickSavesBothFieldsOrNeither() {
        val picked = applyScheduleModel(JSONObject().put(SCHEDULE_MODEL_FIELD, scheduleModelValue("anthropic", "claude-opus-4.6")), SCHEDULE_MODEL_FIELD)
        assertEquals("anthropic", picked.getString("provider"))
        assertEquals("claude-opus-4.6", picked.getString("model"))
        assertTrue("the form's own key never reaches Hermes", !picked.has(SCHEDULE_MODEL_FIELD))
        val same = applyScheduleModel(JSONObject().put(SCHEDULE_MODEL_FIELD, ""), SCHEDULE_MODEL_FIELD)
        assertEquals("", same.getString("provider"))
        assertEquals("", same.getString("model"))
        assertEquals("same as chat saves nothing at all", "" to "", scheduleModelPick(""))
        assertEquals("the editor opens on the job's own pick", "openaigpt-5.2", scheduleModelValue("openai", "gpt-5.2"))
    }

    /** A free-text Provider or Model field is gone from the editor. */
    @Test fun theEditorsFreeTextModelFieldsAreGone() {
        val source = File(appRoot(), "src/main/java/dev/hermes/android/ui/TasksScreen.kt").readText(Charsets.UTF_8)
        assertTrue("the model is one choice", source.contains("Field(SCHEDULE_MODEL_FIELD, \"Model\", FieldType.CHOICE"))
        assertTrue("no Provider field is left", !source.contains("Field(\"provider\", \"Provider\""))
        assertTrue("no Model text field is left", !source.contains("Field(\"model\", \"Model\""))
    }

    /** The app module: the first folder above the working directory that carries the shipped catalog. */
    private fun appRoot(): File {
        var dir = File("").absoluteFile
        while (dir.parentFile != null && !File(dir, "src/main/assets/native-locales.json").isFile) dir = dir.parentFile
        return dir
    }
}
