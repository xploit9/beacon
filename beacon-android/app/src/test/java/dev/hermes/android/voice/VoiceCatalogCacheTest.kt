package dev.hermes.android.voice

import dev.hermes.android.ui.VoiceCatalog
import dev.hermes.android.ui.VoiceCatalogCache
import dev.hermes.android.ui.voiceCatalogIdentity
import dev.hermes.android.data.VoiceKeyStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Row 453: a saved key starts one catalog read; the picker page opening right after must not lose it to a duplicate read. */
class VoiceCatalogCacheTest {
    private val liveModels = listOf(
        "models/gemini-3.1-flash-live-preview",
        "models/gemini-3.8-live",
        "models/gemini-4-live",
        "models/gemini-live-1",
    )

    @Test(timeout = 10_000) fun aCompletedKeySavePrefetchIsReusedWhenThePickerOpens() = runBlocking {
        withLoader({ calls, key ->
            assertEquals("fixture-key", key)
            calls.incrementAndGet()
            VoiceCatalog(liveModels, listOf("Aoede", "Puck"))
        }) { calls ->
            // The prefetch finished before the picker opened: refresh still uses that same read and key.
            withTimeout(2_000) { VoiceCatalogCache.prefetch("gemini", "fixture-key").join() }
            val pageCatalog = VoiceCatalogCache.refresh("gemini", "fixture-key")
            assertEquals("one saved key starts one provider catalog read", 1, calls.get())
            assertEquals(liveModels, pageCatalog?.models)
            assertEquals(liveModels, VoiceCatalogCache.get("gemini", voiceCatalogIdentity("fixture-key"))?.models)
            assertEquals(liveModels, VoiceCatalogCache.refresh("gemini", "fixture-key")?.models)
            assertEquals("a second opening reuses the remembered catalog", 1, calls.get())
        }
    }

    @Test(timeout = 10_000) fun anInFlightPrefetchAndPageRefreshShareOneRead() = runBlocking {
        val started = CompletableDeferred<Unit>()
        withLoader({ calls, key ->
            assertEquals("fixture-key", key)
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                delay(80)
                VoiceCatalog(liveModels, listOf("Aoede", "Puck"))
            } else VoiceCatalog()
        }) { calls ->
            VoiceCatalogCache.prefetch("gemini", "fixture-key")
            withTimeout(2_000) { started.await() }
            val pageCatalog = VoiceCatalogCache.refresh("gemini", "fixture-key")
            assertEquals(1, calls.get())
            assertEquals(liveModels, pageCatalog?.models)
            assertEquals(liveModels, VoiceCatalogCache.get("gemini", voiceCatalogIdentity("fixture-key"))?.models)
        }
    }

    @Test(timeout = 10_000) fun aDifferentKeyAfterThePrefetchReadsAgain() = runBlocking {
        withLoader({ calls, key ->
            calls.incrementAndGet()
            VoiceCatalog(listOf("model-$key"), listOf("Puck"))
        }) { calls ->
            withTimeout(2_000) { VoiceCatalogCache.prefetch("gemini", "fixture-key").join() }
            val second = VoiceCatalogCache.refresh("gemini", "fixture-key-2")
            assertEquals(2, calls.get())
            assertEquals(listOf("model-fixture-key-2"), second?.models)
            assertEquals(listOf("model-fixture-key-2"), VoiceCatalogCache.get("gemini", voiceCatalogIdentity("fixture-key-2"))?.models)
        }
    }

    @Test fun aMissingHalfKeepsTheSavedSnapshot() = runBlocking {
        withLoader({ calls, _ ->
            when (calls.incrementAndGet()) {
                1 -> VoiceCatalog(liveModels, listOf("Puck"))
                2 -> VoiceCatalog(listOf("new-model"))
                else -> VoiceCatalog(voices = listOf("new-voice"))
            }
        }) {
            val saved = VoiceCatalogCache.refresh("gemini", "fixture-key")
            assertEquals(saved, VoiceCatalogCache.refresh("gemini", "fixture-key", force = true))
            assertEquals(saved, VoiceCatalogCache.refresh("gemini", "fixture-key", force = true))
        }
    }

    @Test(timeout = 10_000) fun aHermesKeyCatalogUsesItsOwnLoaderAndIsReused() = runBlocking {
        VoiceCatalogCache.clear("gemini")
        val calls = AtomicInteger()
        try {
            val first = VoiceCatalogCache.refresh("gemini", "hermes") { _, _ ->
                calls.incrementAndGet()
                VoiceCatalog(liveModels, listOf("Puck"))
            }
            val second = VoiceCatalogCache.refresh("gemini", "hermes") { _, _ -> VoiceCatalog() }
            assertEquals("the Hermes catalog is read once and then reused", 1, calls.get())
            assertEquals(liveModels, first?.models)
            assertEquals(liveModels, second?.models)
            assertEquals(listOf("Puck"), second?.voices)
        } finally {
            VoiceCatalogCache.clear("gemini")
        }
    }

    @Test(timeout = 10_000) fun nextOpeningReadsLiveButTheLastListAndStylesSurviveRestart() = runBlocking {
        val store = VoiceKeyStore(linkedMapOf(), { value, _ -> value }, { value, _ -> value })
        val key = "fixture-key"
        val identity = voiceCatalogIdentity(key)
        val oldClock = VoiceCatalogCache.clock
        val oldCatalog = VoiceCatalog(liveModels, listOf("puck"), styles = mapOf("puck" to "Upbeat"))
        val newId = "models/gemini-aurora-live"
        val fresh = oldCatalog.copy(models = liveModels + newId, voices = oldCatalog.voices + "voice-next")
        var now = 1_000_000L
        VoiceCatalogCache.clock = { now }
        try {
            withLoader({ calls, _ -> if (calls.incrementAndGet() == 1) oldCatalog else fresh }) { calls ->
                assertEquals(emptyMap<String, Long>(), VoiceCatalogCache.refresh("gemini", key, store)?.added)
                VoiceCatalogCache.clear("gemini")
                val saved = VoiceCatalogCache.saved("gemini", identity, store)
                assertEquals(liveModels, saved?.models)
                assertEquals("Upbeat", saved?.styles?.get("puck"))
                assertEquals(null, VoiceCatalogCache.saved("gemini", voiceCatalogIdentity("another"), store))
                now += 60_001
                val latest = VoiceCatalogCache.refresh("gemini", key, store)
                assertEquals(2, calls.get())
                assertEquals(setOf(newId, "voice-next"), latest?.added?.keys)
                assertEquals(true, latest?.recent(newId, now + 14 * 86_400_000L - 1))
                assertEquals(false, latest?.recent(newId, now + 14 * 86_400_000L))
            }
        } finally { VoiceCatalogCache.clock = oldClock }
    }

    private suspend fun withLoader(
        loader: suspend (AtomicInteger, String) -> VoiceCatalog,
        body: suspend (AtomicInteger) -> Unit,
    ) {
        val previous = VoiceCatalogCache.loader
        VoiceCatalogCache.clear("gemini")
        val calls = AtomicInteger()
        VoiceCatalogCache.loader = { _, key -> loader(calls, key) }
        try {
            body(calls)
        } finally {
            VoiceCatalogCache.loader = previous
            VoiceCatalogCache.clear("gemini")
        }
    }
}
