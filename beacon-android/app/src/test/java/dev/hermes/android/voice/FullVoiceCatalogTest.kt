package dev.hermes.android.voice

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.ui.*
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class FullVoiceCatalogTest {
    @Test fun fullPagingKeepsExactIdsAndOldPluginEnvelopesAreUsable() {
        val first = """{"voices":[{"id":"en-us-zuri","display_name":"Zuri","language_code":"en-US","persona":"extra"}],"next_page_token":"next+2"}"""
        val other = """{"voices":[{"id":"Auróra + 2","display_name":"Authoritative Advisor 1","language_code":"ar-EG","gender":"female","description":"Natural and clear"}]}"""
        val seen = mutableListOf<String?>()
        val merged = voiceCatalogPages("voices", "next_page_token") { token ->
            seen += token
            JSONObject(if (token == null) first else other)
        }
        val exact = requireNotNull(merged).let(::catalogVoiceRows)
        assertEquals(listOf(null, "next+2"), seen)
        assertEquals(listOf("en-us-zuri", "Auróra + 2"), exact.map { it.id })
        assertEquals("Authoritative Advisor 1", exact.last().name)
        assertEquals(listOf(exact.first()), fullVoiceReply(JSONObject().put("voices", JSONObject(first))))
        assertNull(voiceCatalogPages("voices", "next_page_token") { if (it == null) JSONObject(first) else null })
        assertNull(voiceCatalogPages("voices", "next_page_token") { JSONObject(first) })
        val url = GeminiWire.voiceRequest("fixture-key", "next+2", all = true).rawRequest().url
        assertNull(url.queryParameter("language_code"))
        assertEquals("next+2", url.queryParameter("page_token"))
    }

    @Test fun fileStoresTrimmedRowsAndRejectsACutOffFile() {
        val file = Files.createTempFile("beacon-voices-fixture-", ".json").toFile()
        try {
            val row = CatalogVoice("ar-eg-zuri", "Zuri", "ar-EG", "female", "Natural and clear", 10L)
            writeFullVoices(file, listOf(row))
            assertEquals(listOf(row), readFullVoices(file))
            assertEquals(setOf("id", "name", "language_code", "gender", "description", "added"),
                JSONObject(file.readText()).getJSONArray("voices").getJSONObject(0).keys().asSequence().toSet())
            file.writeText(file.readText().dropLast(2))
            assertTrue(readFullVoices(file).isEmpty())
        } finally { file.delete() }
    }

    @Test fun languageOrderAndEverySearchWordUseTheAppLocale() {
        val voices = listOf(CatalogVoice("ar-zuri", "Zuri", "ar-EG", "female", "Trusted advisor"),
            CatalogVoice("en-zuri", "Zuri", "en-US", "female", "Bright narration"), CatalogVoice("de-aria", "Aria", "de-DE"))
        assertEquals(listOf("en-US", "ar-EG", "de-DE"), voiceGroups(voices, Locale.US).map { it.code })
        val arabic = Locale.forLanguageTag("ar-EG")
        assertEquals(listOf("ar-EG", "en-US", "de-DE"), voiceGroups(voices, arabic).map { it.code })
        assertEquals(listOf("ar-zuri"), voiceGroups(voices, Locale.US).filterVoices(Locale.US, "advisor arabic", null).flatMap { it.voices }.map { it.id })
        val arabicGroups = voiceGroups(voices, arabic)
        assertEquals(listOf("en-zuri"), arabicGroups.filterVoices(arabic, "bright zuri", "en-US").flatMap { it.voices }.map { it.id })
        assertTrue(arabicGroups.filterVoices(arabic, "bright advisor", null).isEmpty())
    }

    @Test fun searchMatchesAnIdThatDoesNotAppearInTheName() {
        val voices = listOf(CatalogVoice("ar-id-392", "Zuri", "ar-EG"), CatalogVoice("en-id-713", "Aria", "en-US"))
        val matches = voiceGroups(voices, Locale.US).filterVoices(Locale.US, "AR-ID-392", null)
        assertEquals(listOf("ar-id-392"), matches.flatMap { it.voices }.map { it.id })
    }

    @Test fun aUserRetryMakesAReadInsideTheAutomaticWindow() = runBlocking {
        val folder = Files.createTempDirectory("voice-retry-fixture-").toFile()
        val file = folder.resolve("voices.json")
        try {
            assertTrue(FullVoiceCatalog.refresh(file, emptyList()) { emptyList() }.isEmpty())
            assertTrue(FullVoiceCatalog.refresh(file, emptyList()) { error("Automatic refresh should wait") }.isEmpty())
            val voices = listOf(CatalogVoice("Puck", "Puck"))
            assertEquals(voices, FullVoiceCatalog.refresh(file, emptyList(), retry = true) { voices })
        } finally { file.delete(); folder.delete() }
    }

    @Test fun pluginFullCatalogueSeparatesNoServiceFromATransientFailure() = runBlocking {
        val status = AtomicInteger(404)
        val empty = AtomicBoolean(false)
        val client = BeaconClient(AuthContext("https://voice-fixture.invalid", emptyList(), "owner", "default", backend = "hermes-dashboard"),
            null, persistContext = false, configureHttp = { http ->
                http.addInterceptor { chain ->
                    val code = status.get()
                    val body = if (code == 200 && !empty.get()) """{"voices":{"voices":[{"id":"full-voice","display_name":"Full voice"}]}}""" else "{}"
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                        .body(body.toResponseBody("application/json".toMediaType())).build()
                }
            })
        val plugin = PluginVoice { client }
        val identity = requireNotNull(plugin.catalogIdentity())
        try {
            status.set(404)
            assertTrue("a missing route is no full voice service", plugin.allVoices("gemini", identity).isEmpty())
            status.set(400)
            assertTrue("an unsupported provider is no full voice service", plugin.allVoices("gemini", identity).isEmpty())
            status.set(503)
            val transient = runCatching { plugin.allVoices("gemini", identity) }.exceptionOrNull()
            assertTrue("a transient failure reaches the page: $transient", transient is ApiFailure)
            status.set(200)
            assertEquals(listOf(CatalogVoice("full-voice", "Full voice")), plugin.allVoices("gemini", identity))
            empty.set(true)
            val masked = runCatching { plugin.allVoices("gemini", identity) }.exceptionOrNull()
            assertTrue("an empty provider reply is a failed full read: $masked", masked is IOException)
        } finally { client.closeNative() }
    }

    @Test fun aFullListPickSurvivesAStoreRestartAndReachesSetupAndPreviewUnchanged() {
        val storage = linkedMapOf<String, String>()
        fun store() = VoiceKeyStore(storage, { value, _ -> value }, { value, _ -> value })
        val id = "ar-EG Auróra + 2"
        store().saveKey("gemini", "fixture-voice-key")
        store().setSelection("default", store().settings("default").copy(voice = id, voiceLabel = "Authoritative Advisor 1"))
        assertEquals("Authoritative Advisor 1", store().settings("default").voiceLabel)
        val session = requireNotNull(store().session("default"))
        val config = liveSetup(session, JSONObject()).getJSONObject("setup").getJSONObject("generationConfig")
        assertEquals(id, config.getJSONObject("speechConfig").getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
        val payload = okio.Buffer().apply { VoicePreview.request("grok", "fixture-voice-key", id).body!!.writeTo(this) }.readUtf8()
        assertEquals(id, JSONObject(payload).getString("voice_id"))
    }
}
