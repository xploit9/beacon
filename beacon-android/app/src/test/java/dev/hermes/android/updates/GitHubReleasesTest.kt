package dev.hermes.android.updates

import dev.hermes.android.core.Release
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** The GitHub side of updates, against a local server: release selection, trust limits and the host rules. */
class GitHubReleasesTest {
    private val server = MockWebServer()
    private val routes = ConcurrentHashMap<String, () -> MockResponse>()
    private val apk = ByteArray(2048) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
    private val latestPath = "/repos/xploit9/beacon/releases/latest"
    private lateinit var dir: File
    // 279: tests override the pinned stable key with a fixture key; one clears the override to exercise the pin.
    private val keys = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private fun signed(bytes: ByteArray) = java.security.Signature.getInstance("SHA256withRSA").run {
        initSign(keys.private); update(bytes); sign()
    }

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = routes[request.path?.substringBefore('?')]?.invoke() ?: MockResponse().setResponseCode(404)
        }
        server.start()
        dir = Files.createTempDirectory("beacon-github-test").toFile()
        ReleaseSigner.key = keys.public
    }

    @After fun stop() { ReleaseSigner.key = null; server.shutdown(); dir.deleteRecursively() }

    private fun source(secure: Boolean = false, hosts: Set<String> = setOf(server.hostName)) =
        GitHubReleases(OkHttpClient(), server.url("/").toString().trimEnd('/'), "xploit9/beacon", "Beacon-Test", hosts, secure)

    private fun metadata(version: String = "1.1.3", code: Int = 113, size: Int = apk.size, digest: String = sha, plugin: String = "1.1.3", pluginCommit: String? = commitSha) = JSONObject()
        .put("package_name", "dev.hermes.android.stable").put("version_name", version).put("version_code", code).put("artifact_filename", "Beacon-$version.apk")
        .put("size_bytes", size).put("sha256", digest).put("certificate_sha256", "a".repeat(64)).put("plugin_version", plugin)
        .apply { pluginCommit?.let { put("plugin_commit", it) } }

    private fun asset(name: String, size: Int = 10, state: String = "uploaded") =
        JSONObject().put("name", name).put("browser_download_url", server.url("/dl/$name").toString()).put("size", size).put("state", state)

    private fun announcement(assets: List<JSONObject>, draft: Boolean = false, prerelease: Boolean = false, body: String = "## What's new\n- Faster updates") = JSONObject()
        .put("tag_name", "v1.1.3").put("draft", draft).put("prerelease", prerelease).put("body", body).put("published_at", "2026-10-24T09:00:00Z").put("assets", JSONArray(assets))

    private val complete get() = listOf(asset("Beacon-1.1.3.json"), asset("Beacon-1.1.3.apk", apk.size), asset("SHA256SUMS.txt"), asset("notes.pdf"), asset("Beacon-1.1.3.json.sig"))

    /** [signature] is what GitHub serves as `Beacon-1.1.3.json.sig`; it is made over exactly the metadata bytes above unless a test says otherwise. */
    private fun serve(answer: JSONObject = announcement(complete), meta: JSONObject = metadata(), etag: String? = "\"v1\"", signature: ByteArray? = null) {
        routes[latestPath] = { MockResponse().setBody(answer.toString()).apply { if (etag != null) setHeader("ETag", etag) } }
        routes["/dl/Beacon-1.1.3.json"] = { MockResponse().setBody(meta.toString()) }
        routes["/dl/Beacon-1.1.3.json.sig"] = { MockResponse().setBody(Buffer().write(signature ?: this@GitHubReleasesTest.signed(meta.toString().toByteArray()))) }
        routes["/dl/Beacon-1.1.3.apk"] = { MockResponse().setBody(Buffer().write(apk)) }
        // The check that finds the release also asks which commit its tag names (a test that needs another answer calls serveCommit again).
        serveCommit()
    }

    private fun found(from: GitHubReleases = source(), etag: String? = null) = (runBlocking { from.latest(etag) } as LatestRelease.Found)
    private fun refuses(kind: UpdateException.Kind, block: suspend () -> Unit) {
        try { runBlocking { block() }; fail("Accepted") } catch (error: UpdateException) { assertEquals(error.message, kind, error.kind) }
    }
    private fun announced(url: String = server.url("/dl/Beacon-1.1.3.apk").toString(), size: Long = apk.size.toLong(), digest: String = sha) =
        Release(113, "1.1.3", "dev.hermes.android.stable", url, digest, size, "a".repeat(64), "1.1.3")

    private val commitSha = "0123456789abcdef0123456789abcdef01234567"
    /** The requests the server has received for [prefix], drained so a later look sees only newer ones. */
    private fun MockWebServer.takeRequestsMatching(prefix: String): List<String> {
        val seen = mutableListOf<String>()
        while (true) { val request = takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break; request.path?.takeIf { it.startsWith(prefix) }?.let(seen::add) }
        return seen
    }
    private fun serveCommit(tag: String = "v1.1.3", code: Int = 200, body: String = commitSha) {
        routes["/repos/xploit9/beacon/commits/$tag"] = { MockResponse().setResponseCode(code).setBody(body) }
    }

    private fun recordingClient(posts: MutableList<String>) = dev.hermes.android.data.BeaconClient(
        dev.hermes.android.data.AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"),
        null, persistContext = false,
    ) { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer(); request.body?.writeTo(body)
            posts += body.readUtf8()
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("Fixture")
                .body("{\"ok\":true}".toResponseBody()).build()
        }
    }

    // 304: Go back reads GitHub's release list, and then the signed metadata of the one release it would install.
    private val releasesPath = "/repos/xploit9/beacon/releases"
    private val listed = mutableListOf<JSONObject>()
    private fun releaseRow(version: String, draft: Boolean = false, prerelease: Boolean = false, withApk: Boolean = true, withSignature: Boolean = true) = JSONObject()
        .put("tag_name", "v$version").put("draft", draft).put("prerelease", prerelease).put("body", "Changes in $version").put("published_at", "2026-10-24T09:00:00Z")
        .put("assets", JSONArray(buildList {
            add(asset("Beacon-$version.json"))
            if (withApk) add(asset("Beacon-$version.apk", apk.size))
            if (withSignature) add(asset("Beacon-$version.json.sig"))
        }))

    /** One published release [version] with its own tag commit, so a test can tell one ref from another; [list] adds its release-list row. */
    private fun serveRelease(version: String, commit: String = commitSha, list: Boolean = true, signature: ByteArray? = null,
                             draft: Boolean = false, prerelease: Boolean = false, withApk: Boolean = true, withSignature: Boolean = true) {
        val meta = metadata(version = version, code = 1000, plugin = version, pluginCommit = commit).toString().toByteArray()
        routes["/dl/Beacon-$version.json"] = { MockResponse().setBody(Buffer().write(meta)) }
        routes["/dl/Beacon-$version.json.sig"] = { MockResponse().setBody(Buffer().write(signature ?: signed(meta))) }
        routes["/dl/Beacon-$version.apk"] = { MockResponse().setBody(Buffer().write(apk)) }
        serveCommit("v$version", body = commit)
        if (list) listed += releaseRow(version, draft, prerelease, withApk, withSignature)
    }
    private fun serveList(code: Int = 200, rows: List<JSONObject> = listed) { routes[releasesPath] = { MockResponse().setResponseCode(code).setBody(JSONArray(rows).toString()) } }

    @Test fun goBackTakesTheNewestStableReleaseOlderThanTheInstalledPlugin() {
        serveRelease("1.2.11", commit = "e".repeat(40))
        serveRelease("1.2.10", commit = "d".repeat(40))
        serveRelease("1.2.9", commit = "9".repeat(40))
        // GitHub's own order is newest first, and the answer must not depend on it.
        serveList()
        assertEquals(PublishedCommit("1.2.10", "d".repeat(40)), runBlocking { source().previousCommit("1.2.11") })
        listed.reverse(); serveList()
        assertEquals(PublishedCommit("1.2.10", "d".repeat(40)), runBlocking { source().previousCommit("1.2.11") })
    }

    @Test fun goBackSkipsDraftsPrereleasesAndAnythingTheSignedChannelDoesNotVouchFor() {
        serveRelease("1.2.10", commit = "d".repeat(40), draft = true)
        serveRelease("1.2.9", commit = "9".repeat(40), prerelease = true)
        serveRelease("1.2.8", commit = "8".repeat(40), withSignature = false)
        serveRelease("1.2.7", commit = "7".repeat(40), withApk = false)
        val stranger = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val foreign = java.security.Signature.getInstance("SHA256withRSA").run {
            initSign(stranger.private)
            update(metadata(version = "1.2.6", code = 1000, plugin = "1.2.6", pluginCommit = "6".repeat(40)).toString().toByteArray()); sign()
        }
        serveRelease("1.2.6", commit = "6".repeat(40), signature = foreign)
        // A row that names its files while the metadata behind it does not answer is no release at all.
        listed += releaseRow("1.2.5")
        serveRelease("1.2.3", commit = "3".repeat(40))
        listed += JSONObject().put("tag_name", "release-1.2.1").put("assets", JSONArray(listOf(asset("Beacon-1.2.1.json"))))
        serveList()
        // Everything above the one release Beacon's key signed is passed over, whatever kind of wrong it is.
        assertEquals(PublishedCommit("1.2.3", "3".repeat(40)), runBlocking { source().previousCommit("1.2.11") })
        val asked = server.takeRequestsMatching("/dl/")
        assertTrue("only signed metadata is read, never an APK", asked.none { it.endsWith(".apk") })
    }

    @Test fun thereIsNoGoBackWithoutAnOlderStableRelease() {
        serveRelease("1.2.11", commit = "e".repeat(40))
        serveRelease("1.2.12", commit = "f".repeat(40))
        serveList()
        assertNull(runBlocking { source().previousCommit("1.2.11") })
        assertNull(runBlocking { source().previousCommit("1.2.0") })
        serveList(rows = emptyList())
        assertNull(runBlocking { source().previousCommit("1.2.11") })
        // Nothing is asked of GitHub for a version that is not one: there is no plugin to go back from.
        server.takeRequestsMatching("/")
        assertNull(runBlocking { source().previousCommit("main") })
        assertNull(runBlocking { source().previousCommit("") })
        assertNull("no request was made", server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test fun aReleaseListGitHubRefusesIsNotANoGoBackAnswer() {
        serveRelease("1.2.10", commit = "d".repeat(40))
        serveList(code = 403)
        refuses(UpdateException.Kind.Busy) { source().previousCommit("1.2.11") }
        serveList(code = 502)
        refuses(UpdateException.Kind.Network) { source().previousCommit("1.2.11") }
        routes[releasesPath] = { MockResponse().setBody("not json") }
        refuses(UpdateException.Kind.Verification) { source().previousCommit("1.2.11") }
    }

    @Test fun latestCommitRejectsSignedCommitDifferentFromTag() {
        serve(meta = metadata(pluginCommit = "f".repeat(40)))
        refuses(UpdateException.Kind.Signature) { source().latestCommit() }
    }

    @Test fun latestCommitRejectsIncompleteRelease() {
        serve(announcement(complete.filterNot { it.get("name") == "Beacon-1.1.3.apk" }))
        refuses(UpdateException.Kind.Verification) { source().latestCommit() }
    }

    @Test fun freshInstallAndUpdateUseOnlyTheSignedCommit() {
        val posts = mutableListOf<String>()
        val client = recordingClient(posts)
        try {
            serve()
            runBlocking { HermesPluginInstaller(client, source()).install() }
            runBlocking { HermesPluginUpdater(client, commitFor = { source().latestCommit().commit }).update() }
            assertEquals(2, posts.size)
            posts.forEach { assertEquals(commitSha, JSONObject(it).getString("ref")) }
            posts.clear()
            serve(announcement(complete.filterNot { it.get("name") == "Beacon-1.1.3.json.sig" }))
            refuses(UpdateException.Kind.Signature) { HermesPluginInstaller(client, source()).install() }
            refuses(UpdateException.Kind.Signature) { HermesPluginUpdater(client, commitFor = { source().latestCommit().commit }).update() }
            assertTrue(posts.isEmpty())
        } finally { client.closeNative() }
    }

    @Test fun aLegacyCachedCommitIsNeverPinnedForInstallRepairOrUpdate() {
        val legacy = Release.decode(JSONObject(announced().copy(commit = commitSha).encode()).apply {
            remove("signed_commit"); put("commit", "f".repeat(40))
        }.toString())!!
        assertEquals("a pre-279 cached commit is ignored", "", legacy.commit)
        val posts = mutableListOf<String>()
        val client = recordingClient(posts)
        try {
            serve()
            assertEquals(PublishedCommit("1.1.3", commitSha), runBlocking { HermesPluginInstaller(client, source(), known = { legacy }).published() })
            runBlocking { HermesPluginInstaller(client, source(), known = { legacy }).install() }
            val known = legacy.takeIf { COMMIT_SHA.matches(it.commit) }?.commit
            runBlocking { HermesPluginUpdater(client, commitFor = { known ?: source().latestCommit().commit }).update() }
            assertEquals(2, posts.size)
            posts.forEach { assertEquals(commitSha, JSONObject(it).getString("ref")) }
            posts.clear()
            serve(announcement(complete.filterNot { it.get("name") == "Beacon-1.1.3.json.sig" }))
            refuses(UpdateException.Kind.Signature) { HermesPluginInstaller(client, source(), known = { legacy }).published() }
            refuses(UpdateException.Kind.Signature) { HermesPluginInstaller(client, source(), known = { legacy }).install() }
            refuses(UpdateException.Kind.Signature) { HermesPluginUpdater(client, commitFor = { known ?: source().latestCommit().commit }).update() }
            assertTrue(posts.isEmpty())
        } finally { client.closeNative() }
    }

    @Test fun theCommitOfTheLatestReleaseIsItsTagsCommitAskedAsABareSha() {
        serve(); serveCommit()
        assertEquals(PublishedCommit("1.1.3", commitSha), runBlocking { source().latestCommit() })
        assertEquals(latestPath, server.takeRequest().path)
        assertEquals("/dl/Beacon-1.1.3.json", server.takeRequest().path)
        assertEquals("/dl/Beacon-1.1.3.json.sig", server.takeRequest().path)
        val second = server.takeRequest()
        assertEquals("/repos/xploit9/beacon/commits/v1.1.3", second.path)
        assertEquals("application/vnd.github.sha", second.getHeader("Accept"))
        assertEquals("Beacon-Test", second.getHeader("User-Agent"))
        assertEquals(4, server.requestCount)
    }

    @Test fun anUpdateTakesOnlyTheCommitOfTheReleaseItIsFor() {
        serve(); serveCommit()
        assertEquals(commitSha, runBlocking { source().latestCommit("1.1.3") }.commit)
        refuses(UpdateException.Kind.Verification) { source().latestCommit("1.1.2") }
        refuses(UpdateException.Kind.Verification) { source().latestCommit("") }
    }

    @Test fun anythingThatIsNotAFullLowercaseCommitFailsClosed() {
        serve()
        for (bad in listOf("", "main", commitSha.uppercase(), commitSha + "0", commitSha.take(39), "{\"sha\":\"$commitSha\"}", "$commitSha\n$commitSha")) {
            serveCommit(body = bad)
            refuses(UpdateException.Kind.Verification) { source().latestCommit() }
        }
        serveCommit(body = commitSha + "\n")
        assertEquals("a trailing newline is not part of the answer", commitSha, runBlocking { source().latestCommit() }.commit)
    }

    @Test fun noReleaseADraftAPrereleaseOrAnOddTagInstallsNothing() {
        serveCommit()
        routes[latestPath] = { MockResponse().setResponseCode(404) }
        refuses(UpdateException.Kind.Verification) { source().latestCommit() }
        for (answer in listOf(announcement(complete, draft = true), announcement(complete, prerelease = true), announcement(complete).put("tag_name", ""),
                announcement(complete).put("tag_name", "latest"), announcement(complete).put("tag_name", "../evil"), announcement(complete).put("tag_name", "v1.1.3/../x"),
                announcement(complete).put("tag_name", "v1.1"), announcement(complete).put("tag_name", JSONObject.NULL))) {
            serve(answer = answer)
            refuses(UpdateException.Kind.Verification) { source().latestCommit() }
        }
        routes[latestPath] = { MockResponse().setBody("not json") }
        refuses(UpdateException.Kind.Verification) { source().latestCommit() }
    }

    @Test fun aTagWithNoCommitIsRefusedAndAGitHubOutageIsANetworkFailure() {
        serve()
        for (code in listOf(404, 422)) { serveCommit(code = code, body = "{}"); refuses(UpdateException.Kind.Verification) { source().latestCommit() } }
        serveCommit(code = 500, body = "{}")
        refuses(UpdateException.Kind.Network) { source().latestCommit() }
        routes[latestPath] = { MockResponse().setResponseCode(503) }
        refuses(UpdateException.Kind.Network) { source().latestCommit() }
    }

    @Test fun theCommitIsAskedOnlyOverHttps() {
        serve(); serveCommit()
        // The real defaults refuse plain HTTP.
        refuses(UpdateException.Kind.Verification) { source(secure = true).latestCommit() }
    }

    @Test fun theLatestReleaseBecomesOneUpdateAndOtherAssetsAreIgnored() {
        serve()
        val result = found()
        val release = result.release!!
        assertEquals(Release(113, "1.1.3", "dev.hermes.android.stable", server.url("/dl/Beacon-1.1.3.apk").toString(), sha, apk.size.toLong(), "a".repeat(64), "1.1.3", "## What's new\n- Faster updates", "2026-10-24T09:00:00Z", commitSha), release)
        assertEquals("\"v1\"", result.etag)
        val request = server.takeRequest()
        assertEquals(latestPath, request.path)
        assertEquals("application/vnd.github+json", request.getHeader("Accept"))
        assertEquals("2022-11-28", request.getHeader("X-GitHub-Api-Version"))
        assertEquals("Beacon-Test", request.getHeader("User-Agent"))
        assertNull(request.getHeader("If-None-Match"))
        assertNull(request.getHeader("Authorization"))
    }

    @Test fun aStoredEtagMakesAnUnchangedReleaseFree() {
        routes[latestPath] = { MockResponse().setResponseCode(304) }
        assertEquals(LatestRelease.NotModified, runBlocking { source().latest("\"v1\"") })
        assertEquals("\"v1\"", server.takeRequest().getHeader("If-None-Match"))
        // A blank stored tag is never sent.
        runBlocking { source().latest("  ") }
        assertNull(server.takeRequest().getHeader("If-None-Match"))
    }

    @Test fun noReleaseDraftPrereleaseOrIncompleteReleaseOffersNothing() {
        assertNull(found().release) // 404: nothing published yet
        serve(announcement(complete, draft = true)); assertNull(found().release)
        serve(announcement(complete, prerelease = true)); assertNull(found().release)
        serve(announcement(listOf(asset("source.zip"), asset("SHA256SUMS.txt")))); assertNull(found().release)
        serve(announcement(listOf(asset("Beacon-1.1.3.json")))); assertNull(found().release) // metadata without its APK
        serve(announcement(listOf(asset("Beacon-1.1.3.json"), asset("Beacon-1.1.3.apk", apk.size, state = "starter")))); assertNull(found().release)
        serve(announcement(complete)); assertNotNull(found().release)
    }

    @Test fun twoMetadataFilesAreAmbiguousAndRefused() {
        serve(announcement(complete + asset("Beacon-1.1.4.json")))
        refuses(UpdateException.Kind.Verification) { source().latest(null) }
    }

    @Test fun answersBeyondTheirLimitsAreRefused() {
        serve(announcement(complete, body = "x".repeat(300_000)))
        refuses(UpdateException.Kind.Verification) { source().latest(null) }
        serve(meta = metadata().put("padding", "x".repeat(17_000)))
        refuses(UpdateException.Kind.Verification) { source().latest(null) }
        serve(meta = metadata(size = 256 * 1024 * 1024 + 1))
        refuses(UpdateException.Kind.Verification) { source().latest(null) }
        // A long release body is kept, but only its first 8 KiB.
        serve(announcement(complete, body = "word ".repeat(5_000)))
        assertTrue(found().release!!.notes.length <= 8 * 1024)
    }

    @Test fun metadataThatContradictsTheReleaseIsRefused() {
        val bad = listOf(
            metadata().put("artifact_filename", "Beacon-other.apk"),
            metadata(version = "1.1.4"),
            metadata(digest = sha.uppercase()),
            metadata(digest = "abc"),
            metadata(plugin = "1.1"),
            // One release is one version: a plugin that differs from the app is refused, older or newer.
            metadata(plugin = "1.1.2"),
            metadata(plugin = "1.1.4"),
            metadata(code = 20),
            metadata(size = 0),
            metadata(size = apk.size + 1), // the API lists a different size for the APK
            metadata().put("package_name", ""),
            metadata().put("certificate_sha256", "xyz"),
            metadata().put("version_code", "113"),
        )
        bad.forEach { serve(meta = it); refuses(UpdateException.Kind.Verification) { source().latest(null) } }
        serve(); assertNotNull(found().release)
    }

    @Test fun anUnreadableAnswerIsRefusedAndGitHubSayingNotNowIsBusyNotNoRelease() {
        routes[latestPath] = { MockResponse().setBody("not json") }
        refuses(UpdateException.Kind.Verification) { source().latest(null) }
        // The unauthenticated rate limit is a 403 (a secondary limit a 429): GitHub is busy, which is not "no release" and not "no connection".
        for (code in listOf(403, 429)) {
            routes[latestPath] = { MockResponse().setResponseCode(code) }
            refuses(UpdateException.Kind.Busy) { source().latest(null) }
            refuses(UpdateException.Kind.Busy) { source().latestCommit() }
        }
        routes[latestPath] = { MockResponse().setResponseCode(500) }
        refuses(UpdateException.Kind.Network) { source().latest(null) }
    }

    @Test fun theCheckThatFindsTheReleaseAlsoFindsItsCommitSoATapAsksGitHubForNothing() {
        serve()
        val release = found().release!!
        assertEquals(commitSha, release.commit)
        // Latest release, its metadata, the signature over it, then the commit its tag names asked as a bare SHA: four calls, all in the check.
        assertEquals(latestPath, server.takeRequest().path)
        assertEquals("/dl/Beacon-1.1.3.json", server.takeRequest().path)
        assertEquals("/dl/Beacon-1.1.3.json.sig", server.takeRequest().path)
        val ask = server.takeRequest()
        assertEquals("/repos/xploit9/beacon/commits/v1.1.3", ask.path)
        assertEquals("application/vnd.github.sha", ask.getHeader("Accept"))
        assertEquals("Beacon-Test", ask.getHeader("User-Agent"))
        assertNull(ask.getHeader("Authorization"))
        assertEquals(4, server.requestCount)
        // Kept with the release on the phone, so the next launch and the tap after it need no GitHub call either.
        assertEquals(release, Release.decode(release.encode()))
        assertEquals(commitSha, Release.decode(release.encode())!!.commit)
    }

    @Test fun aCommitThatIsNotAFullLowercaseShaFailsTheWholeCheckAndNothingIsKept() {
        for (bad in listOf("", "main", commitSha.uppercase(), commitSha + "0", commitSha.take(39), "{\"sha\":\"$commitSha\"}")) {
            serve(); serveCommit(body = bad)
            refuses(UpdateException.Kind.Verification) { source().latest(null) }
        }
        serve(); serveCommit(body = commitSha + "\n")
        assertEquals("a trailing newline is not part of the answer", commitSha, found().release!!.commit)
    }

    @Test fun aTagGitHubWillNotNameOrAnswerForFailsTheCheckForTheRightReason() {
        serve()
        for (code in listOf(404, 422)) { serveCommit(code = code, body = "{}"); refuses(UpdateException.Kind.Verification) { source().latest(null) } }
        for (code in listOf(403, 429)) { serveCommit(code = code, body = "{}"); refuses(UpdateException.Kind.Busy) { source().latest(null) } }
        serveCommit(code = 500, body = "{}"); refuses(UpdateException.Kind.Network) { source().latest(null) }
    }

    @Test fun aReleaseWhoseTagDoesNotNameItsVersionIsRefusedBeforeAnyCommitIsTaken() {
        // One release is one version: a tag for another version names the wrong plugin.
        for (tag in listOf("v1.1.4", "1.1.4", "v1.1.2", "latest", "v1.1.3/../x", "")) {
            serve(announcement(complete).put("tag_name", tag))
            refuses(UpdateException.Kind.Verification) { source().latest(null) }
            assertTrue(tag, server.takeRequestsMatching("/repos/xploit9/beacon/commits/").isEmpty())
        }
        // The same version with or without the "v" is the same release.
        serve(announcement(complete).put("tag_name", "1.1.3")); routes["/repos/xploit9/beacon/commits/1.1.3"] = { MockResponse().setBody(commitSha) }
        assertEquals(commitSha, found().release!!.commit)
    }

    @Test fun aStoredReleaseKeepsItsCommitAndOneFromAnEarlierBuildOrAMangledOneHasNone() {
        val kept = announced().copy(commit = commitSha)
        val encoded = JSONObject(kept.encode())
        assertTrue(encoded.has("signed_commit"))
        assertFalse(encoded.has("commit"))
        assertEquals(commitSha, Release.decode(kept.encode())!!.commit)
        assertEquals("legacy key cannot override signed_commit", commitSha, Release.decode(encoded.put("commit", "f".repeat(40)).toString())!!.commit)
        val legacy = JSONObject(kept.encode()).apply { remove("signed_commit"); put("commit", commitSha) }.toString()
        assertEquals("a release stored before signed commits has none", "", Release.decode(legacy)!!.commit)
        assertEquals("a release stored before signed commits were kept", "", Release.decode(announced().encode().let { JSONObject(it).apply { remove("signed_commit") }.toString() })!!.commit)
        for (bad in listOf("main", commitSha.uppercase(), commitSha.take(39), commitSha + "0", "")) {
            assertEquals(bad, "", Release.decode(JSONObject(kept.encode()).put("signed_commit", bad).toString())!!.commit)
        }
    }

    @Test fun addressesOutsideTheAllowedHostsOrWithoutHttpsAreNeverUsed() {
        serve()
        // Only HTTPS: a plain-HTTP API address is refused before any request leaves the phone.
        refuses(UpdateException.Kind.Verification) { source(secure = true).latest(null) }
        assertEquals(0, server.requestCount)
        // An asset address on another host is refused, whatever it looks like.
        listOf("http://github.com.evil.invalid/dl/Beacon-1.1.3.apk", "http://${server.hostName}@evil.invalid/Beacon-1.1.3.apk", "http://evil.invalid/Beacon-1.1.3.apk").forEach { address ->
            serve(announcement(listOf(asset("Beacon-1.1.3.json"), asset("Beacon-1.1.3.json.sig"),
                asset("Beacon-1.1.3.apk", apk.size).put("browser_download_url", address))))
            refuses(UpdateException.Kind.Verification) { source().latest(null) }
        }
    }

    @Test fun theApkIsDownloadedChecked_AndRedirectsStayOnAllowedHosts() {
        serve()
        val part = File(dir, "a.part")
        var last = 0L
        runBlocking { source().download(announced(), part) { last = it } }
        assertArrayEquals(apk, part.readBytes())
        assertEquals(apk.size.toLong(), last)
        // A redirect to the same allowed host is followed (GitHub hands the file to its asset CDN this way).
        routes["/dl/Beacon-1.1.3.apk"] = { MockResponse().setResponseCode(302).setHeader("Location", "/cdn/Beacon-1.1.3.apk") }
        routes["/cdn/Beacon-1.1.3.apk"] = { MockResponse().setBody(Buffer().write(apk)) }
        val moved = File(dir, "b.part")
        runBlocking { source().download(announced(), moved) {} }
        assertArrayEquals(apk, moved.readBytes())
        // A redirect to any other host is refused without a request.
        routes["/dl/Beacon-1.1.3.apk"] = { MockResponse().setResponseCode(302).setHeader("Location", "http://evil.invalid/Beacon-1.1.3.apk") }
        refuses(UpdateException.Kind.Verification) { source().download(announced(), File(dir, "c.part")) {} }
        // So is a loop of redirects.
        routes["/dl/Beacon-1.1.3.apk"] = { MockResponse().setResponseCode(302).setHeader("Location", "/dl/Beacon-1.1.3.apk") }
        refuses(UpdateException.Kind.Network) { source().download(announced(), File(dir, "d.part")) {} }
    }

    @Test fun theDownloadMustBeExactlyTheAnnouncedBytes() {
        serve()
        val longer = apk + 1.toByte()
        routes["/dl/Beacon-1.1.3.apk"] = { MockResponse().setBody(Buffer().write(longer)) }
        refuses(UpdateException.Kind.Verification) { source().download(announced(), File(dir, "long.part")) {} }
        routes["/dl/Beacon-1.1.3.apk"] = { MockResponse().setBody(Buffer().write(apk.copyOf(apk.size - 1))) }
        refuses(UpdateException.Kind.Verification) { source().download(announced(), File(dir, "short.part")) {} }
        routes["/dl/Beacon-1.1.3.apk"] = { MockResponse().setBody(Buffer().write(apk.copyOf().also { it[0] = (it[0] + 1).toByte() })) }
        refuses(UpdateException.Kind.Verification) { source().download(announced(), File(dir, "swapped.part")) {} }
        routes["/dl/Beacon-1.1.3.apk"] = { MockResponse().setResponseCode(404) }
        refuses(UpdateException.Kind.Network) { source().download(announced(), File(dir, "missing.part")) {} }
        refuses(UpdateException.Kind.Verification) { source().download(announced(url = "http://evil.invalid/Beacon-1.1.3.apk"), File(dir, "elsewhere.part")) {} }
    }

    @Test fun aMetadataThatNamesAnotherCommitThanItsTagDoesIsRefusedAndNothingIsInstalled() {
        // The signature covers the commit the metadata names; a tag that names another one means the release was edited after signing.
        serve(meta = metadata(pluginCommit = "f".repeat(40)))
        refuses(UpdateException.Kind.Signature) { source().latest(null) }
        // A commit the metadata does not name at all is not a commit and is caught before the signature is even asked for.
        serve(meta = metadata(pluginCommit = "main"))
        refuses(UpdateException.Kind.Verification) { source().latest(null) }
        serve(meta = metadata(pluginCommit = null))
        refuses(UpdateException.Kind.Verification) { source().latest(null) }
        serve(); assertNotNull(found().release)
    }

    @Test fun aReleaseWithNoSignatureAssetIsRefusedBeforeItsMetadataIsDownloaded() {
        // The `.sig` is read from the release's own asset list, so a release that carries none costs no file download at all.
        serve(announcement(complete.filterNot { it.get("name") == "Beacon-1.1.3.json.sig" }))
        refuses(UpdateException.Kind.Signature) { source().latest(null) }
        assertTrue("an unsigned release downloads no metadata", server.takeRequestsMatching("/dl/").isEmpty())
        // Go back passes over an older unsigned release the same way, without reading its metadata.
        serveRelease("1.2.10", commit = "d".repeat(40), withSignature = false)
        serveList()
        assertNull(runBlocking { source().previousCommit("1.2.11") })
        assertTrue(server.takeRequestsMatching("/dl/").isEmpty())
    }

    @Test fun aReleaseWithoutASignatureOrWithOneBeaconsKeyDidNotMakeIsRefused() {
        // No `.sig` asset at all: nothing proves which commit the key named.
        serve(announcement(complete.filterNot { it.get("name") == "Beacon-1.1.3.json.sig" }))
        refuses(UpdateException.Kind.Signature) { source().latest(null) }
        // Two signatures are as ambiguous as two metadata files.
        serve(announcement(complete + asset("Beacon-1.1.3.json.sig")))
        refuses(UpdateException.Kind.Signature) { source().latest(null) }
        // The right length and shape, made by a key that is not Beacon's.
        val stranger = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val foreign = java.security.Signature.getInstance("SHA256withRSA").run { initSign(stranger.private); update(metadata().toString().toByteArray()); sign() }
        serve(signature = foreign)
        refuses(UpdateException.Kind.Signature) { source().latest(null) }
        // Garbage, and a signature over other bytes.
        serve(signature = ByteArray(256) { 7 })
        refuses(UpdateException.Kind.Signature) { source().latest(null) }
        serve(signature = signed(metadata().toString().replace("1.1.3", "1.1.4").toByteArray()))
        refuses(UpdateException.Kind.Signature) { source().latest(null) }
        // Clearing the test override falls back to the pinned stable key, which a test-key signature is not.
        ReleaseSigner.key = null
        assertNotNull(ReleaseSigner.releaseKey())
        serve()
        refuses(UpdateException.Kind.Signature) { source().latest(null) }
        // With the test key back, the same release and the same bytes verify.
        ReleaseSigner.key = keys.public
        serve(); assertNotNull(found().release)
    }
}
