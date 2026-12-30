package dev.hermes.android.voice

import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.defaultVoiceModel
import dev.hermes.android.ui.voiceModelChoices
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 453: after a key is saved every live model in the provider catalog is a pickable card, newest first, and the pick calls. */
class VoiceModelCatalogTest {
    private val liveModels = listOf(
        "models/gemini-3.1-flash-live-preview",
        "models/gemini-3.8-live",
        "models/gemini-4-live",
        "models/gemini-live-1",
    )

    @Test fun everyLiveModelIsACardNewestFirst() {
        val cards = voiceModelChoices(liveModels)
        assertEquals(liveModels.toSet(), cards.toSet())
        assertEquals("models/gemini-4-live", cards.first())
        assertEquals("models/gemini-3.8-live", cards[1])
        assertEquals("models/gemini-3.1-flash-live-preview", cards[2])
        assertTrue("models/gemini-live-1" in cards)

        assertEquals(listOf("grok-voice-3.0", "grok-voice-2.0", "grok-voice-latest"),
            voiceModelChoices(listOf("grok-voice-2.0", "grok-voice-3.0", "grok-voice-latest")))
        assertEquals(listOf("gpt-realtime-2.1", "gpt-realtime-2.1-mini", "gpt-realtime-2"),
            voiceModelChoices(listOf("gpt-realtime-2", "gpt-realtime-2.1", "gpt-realtime-2.1-mini")))
    }

    @Test fun datesAndNewUnnumberedModelOrderMatchesThePluginFixture() {
        val fixture = listOf(java.io.File("hermes-plugin"), java.io.File("../../hermes-plugin"))
            .map { it.resolve("beacon/tests/fixtures/voice-model-order.tsv") }.first { it.isFile }
        val rows = fixture.readLines().map { it.split('\t') }
        val ids = rows.map { it[0] }
        assertEquals(ids, voiceModelChoices(ids.reversed(), rows.filter { it[1] == "1" }.map { it[0] }.toSet(),
            rows.filter { it[2] == "1" }.map { it[0] }.toSet()))
    }

    @Test fun versionBeatsLatestAndSpecialModelsStaySelectableAtTheEnd() {
        val models = listOf("gemini-3.5-transcribe-live", "gemini-2.5-flash-native-audio-latest",
            "gemini-2.5-flash-native-audio-preview-09-2025", "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-3.1-flash-live-preview", "gemini-3.8-live", "gemini-3.8-live-extended-thinking", "gemini-4-live",
            "gemini-robotics-er-2-streaming-preview", "gemini-3.5-live-translate-preview", "gemini-4-live-translate", "gemini-transcribe-live-1")
        val result = voiceModelChoices(models)
        assertEquals(models.toSet(), result.toSet())
        assertEquals("gemini-4-live", result.first())
        assertEquals("gemini-3.8-live", result[1])
        assertEquals(models.filter { "transcri" in it || "translat" in it || "robotics" in it }.toSet(), result.takeLast(5).toSet())
    }

    @Test fun thePickSavedAfterAddingTheKeyIsUsedByTheNextCall() {
        val storage = linkedMapOf<String, String>()
        val store = VoiceKeyStore(storage, { bytes, _ -> bytes }, { bytes, _ -> bytes })
        store.saveKey("grok", "fixture-grok-key")
        store.setSelection("default", store.settings("default", "grok").copy(model = "grok-voice-3.0"))
        val grok = checkNotNull(store.session("default", "grok"))
        assertEquals("grok-voice-3.0", grok.model)
        assertEquals("grok-voice-3.0", liveProviderRequest(grok).rawRequest().url.queryParameter("model"))

        store.saveKey("gemini", "fixture-gemini-key")
        store.setSelection("default", store.settings("default", "gemini").copy(model = "models/gemini-4-live"))
        val gemini = checkNotNull(store.session("default", "gemini"))
        assertEquals("models/gemini-4-live", liveSetup(gemini, JSONObject()).getJSONObject("setup").getString("model"))
    }

    @Test fun refusalsSurviveAnIdenticalCatalogAndExpireOrClear() = kotlinx.coroutines.runBlocking {
        val provider = "gemini"
        val identity = "fixture-model-catalog-scope"
        val store = VoiceKeyStore(java.util.concurrent.ConcurrentHashMap(), { value, _ -> value }, { value, _ -> value })
        val cache = dev.hermes.android.ui.VoiceCatalogCache
        val oldClock = cache.clock
        var now = 100_000L
        val catalog = dev.hermes.android.ui.VoiceCatalog(liveModels, listOf("voice-next"))
        val refused = "models/gemini-4-live"
        val next = "models/gemini-3.8-live"
        cache.clock = { now }
        try {
            suspend fun refresh(value: dev.hermes.android.ui.VoiceCatalog = catalog) =
                cache.refresh(provider, "", store, identity, force = true) { _, _ -> value }
            refresh()
            assertEquals(next, cache.automatic(provider, identity, cache.get(provider, identity), rejected = refused, store = store))
            kotlinx.coroutines.withTimeout(5_000) {
                while (store.readCatalog(provider, identity)?.modelRefusedAt.orEmpty().isEmpty()) kotlinx.coroutines.delay(10)
            }
            cache.clear(provider)
            assertEquals(next, cache.automatic(provider, identity, cache.saved(provider, identity, store)))
            now += 60_001
            val reread = refresh(catalog.copy(models = liveModels.reversed()))
            assertEquals(next, cache.automatic(provider, identity, reread))
            cache.clear(provider)
            val restored = cache.saved(provider, identity, store)
            assertEquals(next, cache.automatic(provider, identity, restored))
            now = 100_000L + 86_400_000L - 1
            assertEquals(next, cache.automatic(provider, identity, restored))
            now++
            assertEquals(refused, cache.automatic(provider, identity, restored))
            cache.automatic(provider, identity, restored, rejected = refused)
            cache.forgetModelRefusals(provider, identity, store)
            assertEquals(refused, cache.automatic(provider, identity, restored))
            cache.automatic(provider, identity, restored, rejected = refused)
            val changed = refresh(catalog.copy(models = liveModels - "models/gemini-live-1"))
            assertEquals(refused, cache.automatic(provider, identity, changed))
        } finally {
            cache.clock = oldClock
            cache.clear(provider)
        }
    }

    @Test fun legacyDefaultAndAFormerExplicitModelResolveToNewestWithOneAvailableFallback() {
        val provider = "gemini"
        val key = "fixture-live-key"
        val identity = dev.hermes.android.ui.voiceCatalogIdentity(key)
        val store = VoiceKeyStore(linkedMapOf("model.gemini" to defaultVoiceModel(provider)), { value, _ -> value }, { value, _ -> value })
        store.saveKey(provider, key)
        val catalog = dev.hermes.android.ui.VoiceCatalog(liveModels, listOf("voice-next"), readAt = 1L)
        val cache = dev.hermes.android.ui.VoiceCatalogCache
        try {
            store.writeCatalog(provider, identity, catalog)
            assertEquals("models/gemini-4-live", store.session("default")?.model)
            assertEquals("voice-next", store.session("default")?.voice)
            assertEquals(null, store.session("default")?.fallbackVoice)
            store.setSelection("default", store.settings("default").copy(model = "models/gemini-gone"))
            assertEquals("models/gemini-4-live", store.session("default")?.model)
            assertTrue(providerModelRefused("models/gemini-4-live is not supported for bidiGenerateContent"))
            assertEquals("models/gemini-3.8-live", cache.automatic(provider, identity, catalog, rejected = "models/gemini-4-live"))
            assertEquals("models/gemini-3.8-live", store.session("default")?.model)
            assertEquals("models/gemini-3.8-live", cache.automatic(provider, identity, catalog.copy(readAt = 2L)))
        } finally { cache.clear(provider) }
    }
}
