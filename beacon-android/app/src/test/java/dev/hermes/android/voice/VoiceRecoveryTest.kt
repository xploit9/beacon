package dev.hermes.android.voice

import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.defaultVoiceModel
import dev.hermes.android.ui.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class VoiceRecoveryTest {
    private val key = "fixture-recovery-key"
    private val identity = voiceCatalogIdentity(key)
    private val store = VoiceKeyStore(linkedMapOf(), { value, _ -> value }, { value, _ -> value })

    private inline fun checkCatalog(provider: String, catalog: VoiceCatalog, check: () -> Unit) {
        VoiceCatalogCache.clear(provider)
        try {
            store.saveKey(provider, key)
            store.writeCatalog(provider, identity, catalog)
            check()
        } finally { VoiceCatalogCache.clear(provider) }
    }

    @Test fun textOnlyGrokStillHasADefaultForNewest() {
        checkCatalog("grok", VoiceCatalog(listOf("grok-text"), listOf("eve"), otherModels = setOf("grok-text"))) {
            assertEquals(defaultVoiceModel("grok"), store.callSession("default", "grok").model)
        }
    }

    @Test fun exhaustingTheDefaultRefreshesAndAFreshTapRetriesTheFirstModel() = runBlocking {
        val seed = defaultVoiceModel("grok")
        val catalog = VoiceCatalog(listOf(seed), listOf("eve"))
        val oldLoader = VoiceCatalogCache.loader
        val requested = CompletableDeferred<Unit>()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        VoiceCatalogCache.loader = { _, _ -> reads.incrementAndGet(); requested.complete(Unit); VoiceCatalog() }
        try {
            checkCatalog("grok", catalog) {
                assertEquals(seed, store.callSession("default", "grok").model)
                repeat(2) {
                    assertNull(VoiceCatalogCache.automatic("grok", identity, catalog, rejected = seed))
                    assertEquals(seed, store.callSession("default", "grok").model)
                    withTimeout(4_000) { requested.await() }
                    VoiceCatalogCache.refresh("grok", key, store, minAge = 0)
                }
                assertEquals("Both taps used the same one-minute small refresh", 1, reads.get())
            }
        } finally { VoiceCatalogCache.loader = oldLoader }
    }

    @Test fun aLateRefusalDoesNotCreateAMissingCatalog() {
        VoiceCatalogCache.clear("grok")
        try {
            val model = defaultVoiceModel("grok")
            assertNull(VoiceCatalogCache.automatic("grok", identity, null, rejected = model))
            assertNull(VoiceCatalogCache.get("grok", identity))
            store.saveKey("grok", key)
            store.writeCatalog("grok", identity, VoiceCatalog(listOf(model), listOf("eve")))
            val stale = requireNotNull(VoiceCatalogCache.saved("grok", identity, store))
            store.removeKey("grok")
            VoiceCatalogCache.clear("grok")
            assertNull(VoiceCatalogCache.automatic("grok", identity, stale, rejected = model, store = store))
            assertNull(VoiceCatalogCache.get("grok", identity))
            assertTrue(store.readCatalog("grok", identity)?.modelRefusedAt.orEmpty().isEmpty())
        } finally { VoiceCatalogCache.clear("grok") }
    }

    @Test fun exhaustingTheOnlyPhoneModelStillBuildsCredentialsForAnotherTap() {
        val seed = defaultVoiceModel("grok")
        val catalog = VoiceCatalog(listOf(seed), listOf("eve"))
        checkCatalog("grok", catalog) {
            store.callSession("default", "grok")
            assertNull(VoiceCatalogCache.automatic("grok", identity, catalog, rejected = seed))
            assertEquals(seed, store.session("default", "grok")?.model)
        }
    }

    @Test fun theReserveVoiceSkipsThePick() {
        checkCatalog("gemini", VoiceCatalog(listOf("models/gemini-4-live"), listOf("Puck", "Kore"))) {
            store.setSelection("default", store.settings("default").copy(voice = "Puck"))
            assertEquals("Kore", store.callSession("default").fallbackVoice)
        }
    }

    @Test fun refusedVoicesAdvanceTheReserveAndAllRefusedRestartsTheFirstAlternate() {
        checkCatalog("gemini", VoiceCatalog(listOf("models/gemini-4-live"), listOf("Puck", "Kore", "Charon"))) {
            store.setSelection("default", store.settings("default").copy(voice = "Puck"))
            val first = store.callSession("default")
            assertEquals("Puck", first.voice)
            assertEquals("Kore", first.fallbackVoice)

            VoiceCatalogCache.voiceRefused("gemini", identity, first.model, first.voice)
            VoiceCatalogCache.voiceRefused("gemini", identity, first.model, requireNotNull(first.fallbackVoice))
            val second = store.callSession("default")
            assertEquals("Puck", second.voice)
            assertEquals("Charon", second.fallbackVoice)

            VoiceCatalogCache.voiceRefused("gemini", identity, second.model, requireNotNull(second.fallbackVoice))
            val third = store.callSession("default")
            assertEquals("Puck", third.voice)
            assertEquals("Kore", third.fallbackVoice)
        }
    }

    @Test fun aVoiceRefusalDoesNotCarryToADifferentModel() {
        checkCatalog("gemini", VoiceCatalog(listOf("models/gemini-4-live", "models/gemini-3.8-live"), listOf("Puck"))) {
            store.setSelection("default", store.settings("default").copy(voice = "Puck", model = "models/gemini-4-live"))
            val first = store.callSession("default")
            VoiceCatalogCache.voiceRefused("gemini", identity, first.model, first.voice)
            store.setSelection("default", store.settings("default").copy(model = "models/gemini-3.8-live"))
            val second = store.callSession("default")
            VoiceCatalogCache.voiceWorked("gemini", identity, second.model, second.voice)
            assertEquals(setOf(VoiceCatalogCache.VoiceRefusal("gemini", identity, "gemini-4-live", "Puck")),
                VoiceCatalogCache.refusedVoices.value)
            VoiceCatalogCache.voiceWorked("gemini", identity, first.model, first.voice)
            assertTrue(VoiceCatalogCache.refusedVoices.value.isEmpty())
        }
    }

    @Test fun onlyFourFullCatalogFilesRemain() {
        val root = Files.createTempDirectory("voice-retention-fixture-").toFile()
        val folder = root.resolve("voice-catalogues")
        val files = (1..5).map { folder.resolve("voices-$it.json") }
        try {
            files.forEachIndexed { index, file ->
                writeFullVoices(file, listOf(CatalogVoice("Puck", "Puck")))
                file.setLastModified((index + 1) * 1000L)
            }
            assertFalse(files.first().exists())
            assertTrue(files.drop(1).all { it.isFile })
        } finally {
            files.forEach { it.delete() }
            folder.delete()
            root.delete()
        }
    }

    @Test fun onlyAnUntouchedVoiceFollowsTheFirstOfferedVoice() {
        checkCatalog("gemini", VoiceCatalog(listOf("models/gemini-4-live", "models/gemini-3.8-live"), listOf("Puck", "Kore"))) {
            assertEquals("Puck", store.callSession("default").voice)
            store.setSelection("default", store.settings("default").copy(personality = "warm"))
            assertEquals("Puck", store.callSession("default").voice)
            store.setSelection("default", store.settings("default").copy(voicePicked = true))
            assertEquals("Aoede", store.callSession("default").voice)
            store.setSelection("default", store.settings("default").copy(voice = "Missing fixture voice"))
            assertEquals("Missing fixture voice", store.callSession("default").voice)
        }
    }

    /** Google's list as measured on 26 December 2026: lower-case ids, achernar first. */
    @Test fun aVoiceIsFoundWhateverItsCapitals() {
        checkCatalog("gemini", VoiceCatalog(listOf("models/gemini-4-live"), listOf("achernar", "aoede", "puck"))) {
            assertEquals("The default keeps its own voice", "aoede", store.callSession("default").voice)
            store.setSelection("default", store.settings("default").copy(voice = "Puck", voicePicked = true))
            assertEquals("puck", store.callSession("default").voice)
            assertEquals("achernar", store.callSession("default").fallbackVoice)
        }
    }

    @Test fun equivalentGeminiIdsPreserveTheExplicitPickAndFourRemainsNewest() {
        checkCatalog("gemini", VoiceCatalog(listOf("models/gemini-3.8-live", "models/gemini-4-live"), listOf("Puck"))) {
            assertEquals("models/gemini-4-live", store.callSession("default").model)
            store.setSelection("default", store.settings("default").copy(model = "gemini-3.8-live"))
            assertFalse(store.callSession("default").automaticModel)
            val setup = liveSetup(store.callSession("default"), JSONObject()).getJSONObject("setup")
            assertEquals("models/gemini-3.8-live", setup.getString("model"))
        }
    }

    @Test fun aRefusedVoiceWithoutAReserveGetsTheVoiceRepairLine() {
        assertEquals("Gemini couldn't start the call. Choose another voice in Settings › Voice & calls.",
            providerRejectionMessage("gemini", "No matching speaker voice found for name: missing"))
    }
}
