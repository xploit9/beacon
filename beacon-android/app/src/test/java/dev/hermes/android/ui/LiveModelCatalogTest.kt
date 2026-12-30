package dev.hermes.android.ui

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.isNewCatalogModel
import dev.hermes.android.data.modelCatalogUpdate
import dev.hermes.android.data.modelOptionsProjection
import dev.hermes.android.data.modelRefreshDue
import dev.hermes.android.data.withLiveModelFailure
import dev.hermes.android.tasks.scheduleModelOptions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LiveModelCatalogTest {
    private val future = linkedMapOf(
        "gemini-5-flash" to "Gemini 5 Flash", "gemini-xenon" to "Gemini Xenon", "gpt-7-nova" to "GPT 7 Nova",
        "claude-lyric-6" to "Claude Lyric 6", "grok-voice-next" to "Grok Voice Next", "models/gemini-aurora-live" to "Gemini Aurora Live",
    )

    private fun options(ids: Collection<String>): JSONObject = modelOptionsProjection(JSONObject().put("providers", JSONArray().put(
        JSONObject().put("slug", "fixture-provider").put("name", "Fixture provider").put("models", JSONArray(ids)),
    )))

    @Test fun futureIdsKeepTheirWireValueAndGetReadablePickerTitles() {
        val catalog = options(future.keys)
        val groups = catalog.rows("groups")
        val menu = modelPickerMenu(groups, ModelPickerMemory(), "", "fixture-provider", "")
        val listed = menu.groups.single().models
        assertEquals(future.keys, listed.map { it.string("id") }.toSet())
        assertEquals(future, listed.associate { it.string("id") to modelTitle(it.string("label"), it.string("id")) })
        assertEquals(future.keys, scheduleModelOptions(catalog, "Same as chat").drop(1).map { it.model }.toSet())
        assertNull(typedModelId("gemini-5-flash", groups))
        assertEquals("gemini-5", typedModelId("gemini-5", groups))
        assertEquals("custom/future:id", typedModelId("  custom/future:id  ", groups))
        assertNull(modelReasoningInventory(JSONObject("""{"capabilities":{"gemini-5-flash":{"reasoning_supported":true}}}"""), "gemini-5-flash-900k"))
    }

    @Test fun laterReadsPersistNewRowsWithoutResettingTheRefreshClock() {
        val ordinary = modelCatalogUpdate(null, options(listOf("old")), 1_000L, live = false)
        assertFalse(isNewCatalogModel(ordinary.rows("groups").single().rows("models").single(), 1_000L))
        val live = modelCatalogUpdate(ordinary, options(listOf("old", "new")), 2_000L, live = true)
        val next = modelCatalogUpdate(live, options(listOf("old", "new")), 3_000L, live = false)
        val item = next.rows("groups").single().rows("models").last()
        assertTrue(isNewCatalogModel(item, 2_000L + 14 * 86_400_000L - 1))
        assertFalse(isNewCatalogModel(item, 2_000L + 14 * 86_400_000L))
        assertEquals(2_000L, next.optLong("_live_at"))
        assertFalse(modelRefreshDue(601_999L, 2_000L, null, startup = false))
        assertTrue(modelRefreshDue(602_000L, 2_000L, null, startup = false))
        assertFalse(modelRefreshDue(602_000L, 2_000L, 601_999L, startup = false))
        assertFalse(modelRefreshDue(602_000L, 2_000L, null, startup = true))
        assertTrue(modelRefreshDue(2_000L + 6 * 3_600_000L, 2_000L, null, startup = true))
    }

    @Test fun scheduleRetryRequiresAConnectedClientForTheFormsProfile() {
        assertTrue(scheduleModelRetryAvailable(true, "work", "work"))
        assertFalse(scheduleModelRetryAvailable(false, "work", "work"))
        assertFalse(scheduleModelRetryAvailable(true, "work", "default"))
        assertFalse(scheduleModelRetryAvailable(true, "work", null))
    }

    @Test fun keepingALiveFailureOnAQuickPaintDoesNotChangeTheSavedCatalogue() {
        val quick = modelCatalogUpdate(null, options(listOf("old")), 1_000L, live = false)
        val kept = quick.withLiveModelFailure(true)
        assertEquals(false, modelCatalogLoaded(kept))
        assertEquals(true, modelCatalogLoaded(quick))
        assertEquals("old", kept.rows("groups").single().rows("models").single().string("id"))
        val refreshedElsewhere = dev.hermes.android.data.modelCatalogueAfterLiveRead(kept)
        assertEquals(true, modelCatalogLoaded(refreshedElsewhere))
        assertEquals(kept.rows("groups"), refreshedElsewhere.rows("groups"))
        assertEquals(false, modelCatalogLoaded(kept))
        assertEquals(true, modelCatalogLoaded(modelCatalogUpdate(quick, options(listOf("new")), 2_000L, live = true)))
    }

    @Test fun catalogueFiltersDoNotNameProviderModelsOrPrefixes() {
        val app = listOf(File("."), File("app"), File("beacon-android/app")).first { File(it, "src/main/assets/native-locales.json").isFile }
        val source = File(app, "src/main/java/dev/hermes/android")
        val fixed = Regex("""(?:startsWith|endsWith|contains)\(\s*"(?:models/)?(?:gemini-|grok-|gpt-|claude-)""", RegexOption.IGNORE_CASE)
        assertTrue(fixed.containsMatchIn("""model.startsWith("gpt-realtime")"""))
        val files = source.resolve("voice").listFiles().orEmpty().filter { it.extension == "kt" } +
            listOf("VoiceSetupPages.kt", "VoiceCatalog.kt", "VoiceModels.kt").map { source.resolve("ui/$it") }
        assertTrue(files.filter { fixed.containsMatchIn(it.readText()) }.joinToString { it.name }, files.none { fixed.containsMatchIn(it.readText()) })
    }
}
