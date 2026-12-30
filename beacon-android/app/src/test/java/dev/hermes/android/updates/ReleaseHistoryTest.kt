package dev.hermes.android.updates

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** The notes-only GitHub history: stable skipped versions, newest first, and never an asset download. */
class ReleaseHistoryTest {
    private val server = MockWebServer()
    private val routes = ConcurrentHashMap<String, () -> MockResponse>()
    private val releasesPath = "/repos/xploit9/beacon/releases"

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = routes[request.path?.substringBefore('?')]?.invoke() ?: MockResponse().setResponseCode(404)
        }
        server.start()
    }

    @After fun stop() { server.shutdown() }

    private fun source() = GitHubReleases(OkHttpClient(), server.url("/").toString().trimEnd('/'), "xploit9/beacon", "Beacon-Test",
        setOf(server.hostName), false)

    private fun release(
        version: String,
        body: String = "Changes in $version",
        tag: String = "v$version",
        draft: Boolean = false,
        prerelease: Boolean = false,
        assets: List<String> = listOf("Beacon-$version.json"),
    ) = JSONObject().put("tag_name", tag).put("draft", draft).put("prerelease", prerelease).put("body", body)
        .put("assets", JSONArray(assets.map { JSONObject().put("name", it).put("browser_download_url", server.url("/never/$it")) }))

    private fun array(vararg rows: JSONObject) = JSONArray().apply { rows.forEach(::put) }

    @Test fun skippedStableVersionsAreSemanticAndNewestFirst() {
        val rows = array(
            release("1.2.9"),
            release("1.2.11"),
            release("1.2.7"),
            release("1.2.10"),
        )
        assertEquals(listOf("1.2.10", "1.2.9"), skippedReleaseNotes(rows, "1.2.8", "1.2.11").map { it.version })
        assertEquals(listOf("Changes in 1.2.10", "Changes in 1.2.9"), skippedReleaseNotes(rows, "1.2.8", "1.2.11").map { it.notes })
        assertTrue(skippedReleaseNotes(rows, "1.2.10", "1.2.11").isEmpty())
        assertTrue(skippedReleaseNotes(rows, "1.2.9", "1.2.10").isEmpty())
        assertTrue(skippedReleaseNotes(rows, "not-a-version", "1.2.11").isEmpty())
    }

    @Test fun aFullPageOfLongReleasesIsStillRead() = runBlocking {
        val rows = array(*Array(100) { release("1.2.${100 - it}", body = "x".repeat(6_000)) })
        assertTrue(rows.toString().length > 512 * 1024)
        routes["/repos/xploit9/beacon/releases"] = { MockResponse().setBody(rows.toString()) }
        assertEquals(listOf("1.2.99", "1.2.98"), source().skippedNotes("1.2.97", "1.2.100").map { it.version })
    }

    @Test fun draftsPrereleasesOddTagsAndAssetNamesAreExcluded() {
        val rows = array(
            release("1.2.9", draft = true),
            release("1.2.8", prerelease = true),
            release("1.2.7", tag = "release-1.2.7"),
            release("1.2.6", tag = "v01.2.6"),
            release("1.2.5", tag = "v1.2.5-beta"),
            release("1.2.4", assets = listOf("Beacon-1.2.4.apk")),
            release("1.2.3", assets = listOf("Beacon-other.json")),
            release("1.2.2"),
        )
        assertEquals(listOf("1.2.2"), skippedReleaseNotes(rows, "1.2.0", "1.2.11").map { it.version })
    }

    @Test fun notesAreCrlfNormalizedAndBounded() {
        val long = ("A change\r\n").repeat(2_000)
        val notes = skippedReleaseNotes(array(release("1.2.10", body = long)), "1.2.8", "1.2.11").single().notes
        assertTrue(notes.length <= 8 * 1024)
        assertTrue("Carriage returns normalized", '\r' !in notes)
    }

    @Test fun theHistoryReadIsOnePublicListRequestAndNeverFetchesAssets() {
        routes[releasesPath] = {
            MockResponse().setBody(array(release("1.2.10"), release("1.2.9")).toString())
        }
        val notes = runBlocking { source().skippedNotes("1.2.8", "1.2.11") }
        assertEquals(listOf("1.2.10", "1.2.9"), notes.map { it.version })
        val request = server.takeRequest()
        assertTrue(request.path.orEmpty().startsWith("$releasesPath?"))
        assertTrue(request.path.orEmpty().contains("per_page=100"))
        assertEquals("application/vnd.github+json", request.getHeader("Accept"))
        assertNull(request.getHeader("Authorization"))
        assertEquals(1, server.requestCount)
    }

    @Test fun rateLimitsAreBusyAndHistoryFailuresStayQuiet() {
        routes[releasesPath] = { MockResponse().setResponseCode(403).setHeader("retry-after", "30") }
        val busy = runCatching { runBlocking { source().skippedNotes("1.2.8", "1.2.11") } }.exceptionOrNull()
        assertTrue(busy is UpdateException)
        assertEquals(UpdateException.Kind.Busy, (busy as UpdateException).kind)
        assertNotNull(busy.retryAt)

        assertTrue(runBlocking { releaseHistoryOrEmpty { throw UpdateException(UpdateException.Kind.Network, "offline") } }.isEmpty())
        routes[releasesPath] = { MockResponse().setBody("not json") }
        assertTrue(runBlocking { releaseHistoryOrEmpty { source().skippedNotes("1.2.8", "1.2.11") } }.isEmpty())
    }
}
