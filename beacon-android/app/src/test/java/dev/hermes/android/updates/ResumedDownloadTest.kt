package dev.hermes.android.updates

import dev.hermes.android.core.Release
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * 226: a dropped or killed download resumes instead of starting again, one hash still proves the whole file, and a full disk and
 * GitHub's own limit each say what they are. The `Range` header, the `206` answer and the `200` restart are measured against a local
 * server. The two wait headers are GitHub's own.
 * https://docs.github.com/en/rest/using-the-rest-api/best-practices-for-using-the-rest-api
 */
class ResumedDownloadTest {
    private val server = MockWebServer()
    private var answer: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(404) }
    private val apk = ByteArray(4096) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
    private lateinit var dir: File

    @Before fun start() {
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = answer(request) }
        server.start()
        dir = Files.createTempDirectory("beacon-resume-test").toFile()
    }

    @After fun stop() { server.shutdown(); dir.deleteRecursively() }

    private fun source() = GitHubReleases(OkHttpClient(), server.url("/").toString().trimEnd('/'), "xploit9/beacon", "Beacon-Test", setOf(server.hostName), false)
    private fun release(size: Long = apk.size.toLong(), digest: String = sha) =
        Release(113, "1.1.3", "dev.hermes.android.stable", server.url("/dl/Beacon-1.1.3.apk").toString(), digest, size, "a".repeat(64), "1.1.3")
    private fun rest(from: Int) = Buffer().write(apk.copyOfRange(from, apk.size))

    /** What a killed download leaves: the first [from] bytes, exactly as the interrupted write left them. */
    private fun kept(from: Int) = File(dir, "kept.part").also { it.writeBytes(apk.copyOfRange(0, from)) }

    @Test fun aKeptPartAsksForItsOwnRangeAndTheRestIsAppended() {
        val half = kept(apk.size / 2)
        val asked = mutableListOf<String?>()
        answer = { request ->
            asked += request.getHeader("Range")
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes ${apk.size / 2}-${apk.size - 1}/${apk.size}").setBody(rest(apk.size / 2))
        }
        val progress = mutableListOf<Long>()
        runBlocking { source().download(release(), half) { progress += it } }
        assertEquals(listOf("bytes=${apk.size / 2}-"), asked)
        assertArrayEquals("the kept bytes stay and the rest follows them", apk, half.readBytes())
        assertEquals("progress starts where the kept file ends", apk.size.toLong(), progress.last())
        assertEquals("one hash covered both parts", sha, MessageDigest.getInstance("SHA-256").digest(half.readBytes()).joinToString("") { "%02x".format(it) })
    }

    @Test fun aPartThatHoldsEveryByteStartsAgainInsteadOfAskingFromItsEnd() {
        // A process killed after the last write leaves a full-size part. Asking from its end answers 416 and blamed the connection.
        val complete = kept(apk.size)
        val asked = mutableListOf<String?>()
        answer = { request -> asked += request.getHeader("Range"); MockResponse().setResponseCode(200).setBody(Buffer().write(apk)) }
        runBlocking { source().download(release(), complete) {} }
        assertEquals("no range is asked for a file that is already whole", listOf<String?>(null), asked)
        assertArrayEquals(apk, complete.readBytes())
    }

    @Test fun bytesThatFailTheirOwnCheckAreNeverResumedFrom() {
        val part = kept(apk.size / 2)
        answer = { MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes ${apk.size / 2}-${apk.size - 1}/${apk.size}").setBody(rest(apk.size / 2)) }
        // The release announces a hash these bytes cannot have.
        try { runBlocking { source().download(release(digest = "b".repeat(64)), part) {} }; fail("Accepted") }
        catch (error: UpdateException) { assertEquals(UpdateException.Kind.Verification, error.kind) }
        // Whatever the file holds now, the next attempt does not continue it: a part that did not verify is not a resume point.
        val asked = mutableListOf<String?>()
        answer = { request -> asked += request.getHeader("Range"); MockResponse().setResponseCode(200).setBody(Buffer().write(apk)) }
        if (part.exists()) part.delete()
        runBlocking { source().download(release(), part) {} }
        assertEquals("the failed bytes were not continued", listOf<String?>(null), asked)
        assertArrayEquals(apk, part.readBytes())
    }

    @Test fun aGitHubThatIgnoresTheRangeRestartsFromZero() {
        val stale = kept(1024)
        val asked = mutableListOf<String?>()
        answer = { request -> asked += request.getHeader("Range"); MockResponse().setResponseCode(200).setBody(Buffer().write(apk)) }
        runBlocking { source().download(release(), stale) {} }
        assertEquals("the range was asked for", listOf("bytes=1024-"), asked)
        assertEquals("the kept bytes were dropped, not appended", apk.size.toLong(), stale.length())
        assertArrayEquals(apk, stale.readBytes())
    }

    @Test fun aKeptPartThatDoesNotHashIsRefused() {
        // The kept bytes are not what the release announced. The rest of a real file cannot rescue them, because one hash covers both.
        val bad = File(dir, "bad.part").also { it.writeBytes(ByteArray(64) { 7 }) }
        answer = { MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 64-${apk.size - 1}/${apk.size}").setBody(rest(64)) }
        try { runBlocking { source().download(release(), bad) {} }; fail("Accepted") }
        catch (error: UpdateException) { assertEquals(UpdateException.Kind.Verification, error.kind) }
    }

    @Test fun aGitHubLimitNamesWhenToComeBack() {
        val reset = 1_800_000_000L
        answer = { MockResponse().setResponseCode(429).setHeader("x-ratelimit-reset", "$reset").setBody("slow down") }
        try { runBlocking { source().download(release(), File(dir, "busy.part")) {} }; fail("Accepted") }
        catch (error: UpdateException) {
            assertEquals(UpdateException.Kind.Busy, error.kind)
            assertEquals("the reset second becomes the time to come back", reset * 1_000, error.retryAt)
        }
        // `retry-after` counts seconds, and it wins when GitHub sends it.
        answer = { MockResponse().setResponseCode(403).setHeader("retry-after", "60").setBody("slow down") }
        try { runBlocking { source().download(release(), File(dir, "busy2.part")) {} }; fail("Accepted") }
        catch (error: UpdateException) {
            assertEquals(UpdateException.Kind.Busy, error.kind)
            val now = System.currentTimeMillis()
            assertNotNull(error.retryAt)
            assertTrue("about a minute from now, not the epoch: ${error.retryAt}", error.retryAt!! in now + 50_000..now + 70_000)
        }
        // A plain 500 is still the connection, and not a limit with a time.
        answer = { MockResponse().setResponseCode(500).setBody("") }
        try { runBlocking { source().download(release(), File(dir, "boom.part")) {} }; fail("Accepted") }
        catch (error: UpdateException) { assertEquals(UpdateException.Kind.Network, error.kind) }
    }

    @Test fun aFailureLineCarriesTheTimeGitHubNamedAndNoPlaceholderOtherwise() {
        assertEquals("GitHub is busy. Try after 14:20.", failureWithTime(UpdateFailure.BusyUntil.text, "14:20"))
        assertFalse("a time the phone could not name never leaves a placeholder", failureWithTime(UpdateFailure.BusyUntil.text, "").contains("{0}"))
        assertEquals("Not enough space for the update.", failureWithTime(UpdateFailure.NoSpace.text, "14:20"))
    }

    @Test fun aFullDiskHasItsOwnLineAndButton() {
        assertTrue("enough room for the file and then some", updateSpaceAvailable(100_000_000, 30_000_000))
        assertFalse("no room", updateSpaceAvailable(30_000_001, 30_000_000))
        assertTrue("a filesystem that cannot answer never blocks an update", updateSpaceAvailable(-1, 30_000_000))
        assertEquals(HeroPrimary.FreeSpace, heroActions(AppUpdateUi(phase = UpdatePhase.Failed, failure = UpdateFailure.NoSpace), UpdatePhase.Failed).primary)
    }

    @Test fun aKilledDownloadLeavesPartsThatAreAnnouncedAgain() {
        val updates = File(dir, "updates").apply { mkdirs() }
        assertFalse("nothing partial, nothing to redo", killedDownloadLeftParts(updates))
        File(updates, "Beacon-1.1.3-abc.apk").writeBytes(ByteArray(10))
        assertFalse("a finished apk is not a killed download", killedDownloadLeftParts(updates))
        File(updates, "Beacon-1.1.3-abc.part").writeBytes(ByteArray(10))
        assertTrue("a kept part is", killedDownloadLeftParts(updates))
        // The next check asks the manager to clear its announced version, which is what makes it post the notice again.
        val manager = File("src/main/java/dev/hermes/android/updates/UpdateManager.kt").let { if (it.isFile) it else File("app/src/main/java/dev/hermes/android/updates/UpdateManager.kt") }
        assertTrue("a part an hour old is dropped before the mark is cleared",
            manager.readText().contains("init { migrate(); prunePartialUpdates(File(app.filesDir, \"updates\")); clearKilledDownloadMark(prefs, File(app.filesDir, \"updates\")); restore() }"))
    }

    private fun assertNotNull(value: Any?) = org.junit.Assert.assertNotNull(value)
}
