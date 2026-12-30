package dev.hermes.android.ui

import dev.hermes.android.voice.VoicePreview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Row 122: the preview controller owns the HTTP call, the player, the per-key cache and the generation fence. */
class VoicePreviewControllerTest {
    private val audio = byteArrayOf(0x49, 0x44, 0x33, 4, 0, 0)

    private class FakeCall(
        private val request: Request,
        private val answer: () -> Response,
        private val gate: CountDownLatch? = null,
        private val ignoreCancel: Boolean = false,
    ) : Call {
        val canceled = AtomicBoolean(false)
        val started = CountDownLatch(1)
        override fun request(): Request = request
        override fun execute(): Response {
            started.countDown()
            gate?.await(5, TimeUnit.SECONDS)
            if (canceled.get() && !ignoreCancel) throw IOException("Canceled")
            return answer()
        }
        override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException()
        override fun cancel() { canceled.set(true); gate?.countDown() }
        override fun isCanceled(): Boolean = canceled.get()
        override fun isExecuted(): Boolean = started.count == 0L
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = FakeCall(request, answer, gate, ignoreCancel)
    }

    private class FakePlayer(private val deferPrepare: Boolean = false) : VoicePreviewPlayer {
        var source: String? = null
        val started = AtomicBoolean(false)
        val stopped = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        var focusGranted = true
        var startFailure: RuntimeException? = null
        val focused = AtomicBoolean(false)
        private var prepared: (() -> Unit)? = null
        private var completion: (() -> Unit)? = null
        private var error: (() -> Unit)? = null
        private var focusLoss: (() -> Unit)? = null
        override fun setDataSource(path: String) { source = path }
        override fun setOnPreparedListener(listener: () -> Unit) { prepared = listener }
        override fun setOnCompletionListener(listener: () -> Unit) { completion = listener }
        override fun setOnErrorListener(listener: () -> Unit) { error = listener }
        override fun setOnFocusLossListener(listener: () -> Unit) { focusLoss = listener }
        override fun prepareAsync() { if (!deferPrepare) prepared?.invoke() }
        override fun start(): Boolean {
            started.set(focusGranted)
            focused.set(focusGranted)
            startFailure?.let { throw it }
            return focusGranted
        }
        override fun stop() { focused.set(false); stopped.set(true) }
        override fun release() { focused.set(false); released.set(true) }
        fun complete() { completion?.invoke() }
        fun fail() { error?.invoke() }
        fun loseFocus() { focusLoss?.invoke() }
        fun preparedReady() = prepared != null
        fun prepare() { prepared?.invoke() }
    }

    private fun response(request: Request, code: Int, bytes: ByteArray): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
            .body(bytes.toResponseBody("audio/mpeg".toMediaType())).build()

    private fun newController(
        root: File,
        scope: CoroutineScope,
        key: () -> String?,
        newCall: (Request) -> Call,
        newPlayer: () -> VoicePreviewPlayer,
        keyRevision: () -> Long = { 0L },
        pluginPreview: (suspend (String, String, String) -> VoicePreview.Audio?)? = null,
    ): VoicePreviewController = VoicePreviewController("grok", scope, root, key, newCall, newPlayer,
        io = Dispatchers.IO, main = Dispatchers.Unconfined, keyRevision = keyRevision, pluginPreview = pluginPreview)

    private fun files(root: File): List<File> = File(root, "voice-preview").listFiles().orEmpty()
        .filter { it.isFile && !it.name.startsWith(".") }

    private suspend fun await(what: String, condition: () -> Boolean) {
        try {
            withTimeout(5_000) { while (!condition()) delay(5) }
        } catch (timeout: Exception) {
            throw AssertionError("Timed out waiting for $what", timeout)
        }
    }

    @Test(timeout=15_000) fun aPreviewPlaysSameVoiceStopsAndReusesTheCachedClipOnTheNextPlay() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-play").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val calls = CopyOnWriteArrayList<FakeCall>()
        val players = CopyOnWriteArrayList<FakePlayer>()
        val controller = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) }).also(calls::add)
        }, newPlayer = { FakePlayer().also(players::add) })
        try {
            controller.preview("eve")
            await("the preview starts") { controller.playing == "eve" && players.size == 1 && players[0].started.get() }
            assertEquals(1, calls.size)
            assertEquals("Bearer fixture-key", calls[0].request().header("Authorization"))
            assertEquals("https://api.grok.com/v1/tts", calls[0].request().url.toString())
            val files = files(root)
            assertEquals(1, files.size)
            assertArrayEquals(audio, files[0].readBytes())
            assertEquals(files[0].absolutePath, players[0].source)
            assertFalse(controller.failed)

            // Same-voice tap stops playback and keeps the paid clip cached.
            controller.preview("eve")
            await("the same voice tap stops playback") { controller.playing == null && players[0].released.get() }
            assertTrue(players[0].stopped.get())
            assertFalse("stopping returns audio focus", players[0].focused.get())
            assertEquals(1, files(root).size)

            // Playing the same voice again reads the cached file without another paid request.
            controller.preview("eve")
            await("the cached preview starts") { controller.playing == "eve" && players.size == 2 && players[1].started.get() }
            assertEquals("a cached voice preview makes no second HTTP call", 1, calls.size)
            assertEquals(files(root)[0].absolutePath, players[1].source)
            players[1].complete()
            await("completion clears the card") { controller.playing == null && players[1].released.get() }
            assertFalse("completion returns audio focus", players[1].focused.get())
            assertEquals(1, files(root).size)

            // Another voice and language are separate cache entries.
            controller.preview("ara", "ar")
            await("the other language preview starts") { controller.playing == "ara" && players.size == 3 && players[2].started.get() }
            assertEquals(2, calls.size)
            assertEquals(2, files(root).size)
            val body = okio.Buffer().also { calls[1].request().body!!.writeTo(it) }.readUtf8()
            assertEquals("ar", org.json.JSONObject(body).getString("language"))

            controller.setPreviewEnabled(false)
            await("suspending previews stops the player") { players[2].stopped.get() && players[2].released.get() }
            assertFalse("leaving the page returns audio focus", players[2].focused.get())
            controller.preview("uncached voice")
            assertNull(controller.playing)
            assertEquals(2, calls.size)
            controller.setPreviewEnabled(true)
            controller.preview("ara", "ar")
            await("resuming allows the cached sample") { players.size == 4 && players[3].started.get() }
            assertEquals(2, calls.size)
        } finally { controller.dispose(); scope.cancel(); root.deleteRecursively() }
    }

    @Test(timeout=15_000) fun focusLossStopsTheSampleAndRefusedFocusNeverStarts() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-focus").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val players = CopyOnWriteArrayList<FakePlayer>()
        val controller = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) })
        }, newPlayer = { FakePlayer().also(players::add) })
        try {
            controller.preview("eve")
            await("the first preview holds audio focus") {
                controller.playing == "eve" && players.size == 1 && players[0].started.get() && players[0].focused.get()
            }
            players[0].loseFocus()
            await("any focus loss uses the normal stop") {
                controller.playing == null && players[0].stopped.get() && players[0].released.get() && !players[0].focused.get()
            }
            assertFalse("a focus loss is not a playback error", controller.failed)

            controller.preview("eve")
            await("the cached preview starts again") { players.size == 2 && players[1].started.get() && players[1].focused.get() }
            controller.preview("ara")
            await("switching voices releases the first sample") {
                players.size == 3 && players[2].started.get() && !players[1].focused.get() && players[2].focused.get()
            }
            controller.dispose()
            await("disposing the page releases focus") { !players[2].focused.get() && players[2].released.get() }
        } finally { controller.dispose(); scope.cancel(); root.deleteRecursively() }

        val root2 = Files.createTempDirectory("voice-preview-focus-refused").toFile()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val players2 = CopyOnWriteArrayList<FakePlayer>()
        val refused = newController(root2, scope2, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) })
        }, newPlayer = { FakePlayer().also { it.focusGranted = false; players2.add(it) } })
        try {
            refused.preview("eve")
            await("refused focus stops without starting the player") { players2.size == 1 && players2[0].released.get() && refused.failed }
            assertFalse("refused focus never starts playback", players2[0].started.get())
            assertNull("refused focus clears the active preview", refused.playing)
        } finally { refused.dispose(); scope2.cancel(); root2.deleteRecursively() }
    }

    @Test(timeout=15_000) fun stoppingWhileTheKeyLoadsNeverCreatesOrExecutesARequest() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-key-stop").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val keyStarted = CountDownLatch(1)
        val keyGate = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<FakeCall>()
        val controller = newController(root, scope, key = {
            keyStarted.countDown()
            keyGate.await(5, TimeUnit.SECONDS)
            "fixture-key"
        }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) }).also(calls::add)
        }, newPlayer = { FakePlayer() })
        try {
            controller.preview("eve")
            assertTrue("the key read starts", keyStarted.await(2, TimeUnit.SECONDS))
            controller.preview("eve") // same-voice Stop while only the key read is running
            assertNull(controller.playing)
            keyGate.countDown()
            delay(300)
            assertTrue("a stopped preview creates no request", calls.isEmpty())
            assertNull(controller.playing)
            assertFalse(controller.failed)
            assertTrue(files(root).isEmpty())
        } finally { keyGate.countDown(); controller.dispose(); scope.cancel(); root.deleteRecursively() }
    }

    @Test(timeout=15_000) fun switchingVoicesCancelsTheFirstCallAndKeepsTheNewPreviewsFile() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-switch").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<FakeCall>()
        val players = CopyOnWriteArrayList<FakePlayer>()
        val controller = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
            val first = calls.isEmpty()
            FakeCall(request, { response(request, 200, audio) }, gate = if (first) gate else null, ignoreCancel = first).also(calls::add)
        }, newPlayer = { FakePlayer().also(players::add) })
        try {
            controller.preview("eve")
            await("the first request is in flight") { calls.size == 1 && calls[0].started.count == 0L && controller.playing == "eve" }
            controller.preview("ara")
            await("the new voice plays") { calls.size == 2 && players.size == 1 && players[0].started.get() && controller.playing == "ara" }
            assertTrue("the old call is cancelled", calls[0].canceled.get())
            // The first answer arrives after the switch; its stale generation must not write, delete or fail the new preview.
            await("the new preview file exists") { files(root).isNotEmpty() }
            delay(250)
            assertEquals("ara", controller.playing)
            assertFalse(controller.failed)
            val files = files(root)
            assertEquals(1, files.size)
            assertEquals(files[0].absolutePath, players[0].source)
            assertTrue(files[0].isFile)
        } finally { gate.countDown(); controller.dispose(); scope.cancel(); root.deleteRecursively() }
    }

    @Test(timeout=15_000) fun missingKeyAndProviderErrorFailWithoutStartingAPlayer() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-error").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val players = CopyOnWriteArrayList<FakePlayer>()
        val noKeyCalls = CopyOnWriteArrayList<FakeCall>()
        val missingKey = newController(root, scope, key = { null }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) }).also(noKeyCalls::add)
        }, newPlayer = { FakePlayer().also(players::add) })
        try {
            missingKey.preview("eve")
            await("a missing key reports the failed preview") { missingKey.failed && missingKey.playing == null }
            assertTrue(noKeyCalls.isEmpty())
            assertTrue(players.isEmpty())
        } finally { missingKey.dispose(); scope.cancel(); root.deleteRecursively() }

        val root2 = Files.createTempDirectory("voice-preview-refused").toFile()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val refusedCalls = CopyOnWriteArrayList<FakeCall>()
        val refusedPlayers = CopyOnWriteArrayList<FakePlayer>()
        val refused = newController(root2, scope2, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 403, ByteArray(0)) }).also(refusedCalls::add)
        }, newPlayer = { FakePlayer().also(refusedPlayers::add) })
        try {
            refused.preview("eve")
            await("a provider refusal reports the failed preview") { refused.failed && refused.playing == null }
            assertEquals(1, refusedCalls.size)
            assertTrue(refusedPlayers.isEmpty())
            assertTrue(files(root2).isEmpty())
        } finally { refused.dispose(); scope2.cancel(); root2.deleteRecursively() }
    }

    @Test(timeout=15_000) fun aPlayerErrorReleasesPlaybackAndReportsFailureButKeepsTheCachedClip() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-player-error").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val players = CopyOnWriteArrayList<FakePlayer>()
        val controller = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) })
        }, newPlayer = { FakePlayer().also(players::add) })
        try {
            controller.preview("eve")
            await("the preview starts") { controller.playing == "eve" && players.size == 1 && players[0].started.get() }
            players[0].fail()
            await("the player error reports the failed preview") { controller.failed && controller.playing == null && players[0].released.get() }
            assertTrue(players[0].stopped.get())
            assertFalse("a player error returns audio focus", players[0].focused.get())
            assertEquals("the clip stays cached after a playback error", 1, files(root).size)
        } finally { controller.dispose(); scope.cancel(); root.deleteRecursively() }
    }

    @Test(timeout=15_000) fun aStartFailureInThePreparedListenerReportsFailureAndReleasesPlayback() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-start-error").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val players = CopyOnWriteArrayList<FakePlayer>()
        val controller = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) })
        }, newPlayer = {
            FakePlayer(deferPrepare = true).apply { startFailure = IllegalStateException("Synthetic start failure") }.also(players::add)
        })
        try {
            controller.preview("eve")
            await("the prepared listener is registered") { controller.playing == "eve" && players.size == 1 && players[0].preparedReady() }
            players[0].prepare()
            await("the failed start reports the failed preview") {
                controller.failed && controller.playing == null && players[0].released.get()
            }
            assertTrue(players[0].stopped.get())
            assertFalse("a failed start returns audio focus", players[0].focused.get())
            assertEquals("the clip stays cached after a failed start", 1, files(root).size)
        } finally { controller.dispose(); scope.cancel(); root.deleteRecursively() }
    }

    @Test(timeout=15_000) fun aNewKeyRevisionClearsOnlyThatProvidersCachedClips() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-revision").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val calls = CopyOnWriteArrayList<FakeCall>()
        val firstPlayers = CopyOnWriteArrayList<FakePlayer>()
        val first = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) }).also(calls::add)
        }, newPlayer = { FakePlayer().also(firstPlayers::add) }, keyRevision = { 0L })
        try {
            first.preview("eve")
            await("the first preview starts") { first.playing == "eve" && firstPlayers.size == 1 && firstPlayers[0].started.get() }
            first.dispose()
            assertEquals(1, files(root).size)
            val otherProvider = File(File(root, "voice-preview"), "preview-gemini-eve-en.wav").apply { writeBytes(audio) }
            val players = CopyOnWriteArrayList<FakePlayer>()
            val second = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
                FakeCall(request, { response(request, 200, audio) }).also(calls::add)
            }, newPlayer = { FakePlayer().also(players::add) }, keyRevision = { 1L })
            try {
                second.preview("eve")
                await("the preview re-fetches under the new key") { second.playing == "eve" && players.size == 1 && players[0].started.get() }
                assertEquals("a changed key fetches the clip again", 2, calls.size)
                assertTrue("another provider's cache survives", otherProvider.isFile)
                assertTrue("the old key's clip is replaced", files(root).any { it.name.startsWith("preview-grok-eve-en") })
            } finally { second.dispose() }
        } finally { scope.cancel(); root.deleteRecursively() }
    }

    @Test(timeout=15_000) fun aHermesKeyPreviewUsesThePluginAndCachesItsClip() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-hermes").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val players = CopyOnWriteArrayList<FakePlayer>()
        val pluginCalls = AtomicInteger()
        val spoken = CopyOnWriteArrayList<Pair<String, String>>()
        val controller = newController(root, scope, key = { null }, newCall = { error("no direct HTTP call expected") },
            newPlayer = { FakePlayer().also(players::add) }, pluginPreview = { voice, language, text ->
                assertEquals("eve", voice)
                spoken += language to text
                pluginCalls.incrementAndGet()
                VoicePreview.Audio(audio, "mp3")
            })
        try {
            // A clip an older Beacon saved for this voice and language speaks English: it must not play for the Arabic line.
            File(root, "voice-preview").apply { mkdirs() }.resolve("preview-grok-eve-ar.mp3").writeBytes(audio)
            controller.preview("eve", "ar", "مرحبًا")
            await("the plugin preview plays") { controller.playing == "eve" && players.size == 1 && players[0].started.get() }
            assertEquals(1, pluginCalls.get())
            assertEquals(listOf("ar" to "مرحبًا"), spoken)
            assertFalse("the old clip does not play", players[0].source!!.endsWith("preview-grok-eve-ar.mp3"))
            players[0].complete()
            await("completion clears the card") { controller.playing == null }
            controller.preview("eve", "ar", "مرحبًا")
            await("the cached plugin preview plays") { controller.playing == "eve" && players.size == 2 && players[1].started.get() }
            assertEquals("a cached Hermes-key preview does not call the plugin again", 1, pluginCalls.get())
        } finally { controller.dispose(); scope.cancel(); root.deleteRecursively() }
    }

    @Test(timeout=15_000) fun disposeCancelsTheCallAndPlayerAndKeepsCachedPreviewAudio() = runBlocking {
        val root = Files.createTempDirectory("voice-preview-dispose").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val players = CopyOnWriteArrayList<FakePlayer>()
        val calls = CopyOnWriteArrayList<FakeCall>()
        val controller = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) }).also(calls::add)
        }, newPlayer = { FakePlayer().also(players::add) })
        try {
            controller.preview("eve")
            await("the preview starts") { controller.playing == "eve" && players.size == 1 && players[0].started.get() }
            assertTrue(files(root).isNotEmpty())
            controller.dispose()
            assertNull(controller.playing)
            assertTrue(players[0].released.get() && players[0].stopped.get())
            assertFalse("dispose returns audio focus", players[0].focused.get())
            assertTrue("dispose keeps the cached clip", files(root).isNotEmpty())

            val reopenedPlayers = CopyOnWriteArrayList<FakePlayer>()
            val reopenedCalls = CopyOnWriteArrayList<FakeCall>()
            val reopened = newController(root, scope, key = { "fixture-key" }, newCall = { request ->
                FakeCall(request, { response(request, 200, audio) }).also(reopenedCalls::add)
            }, newPlayer = { FakePlayer().also(reopenedPlayers::add) })
            try {
                reopened.preview("eve")
                await("the reopened page plays from cache") { reopened.playing == "eve" && reopenedPlayers.size == 1 && reopenedPlayers[0].started.get() }
                assertTrue("reopening the page makes no new HTTP request", reopenedCalls.isEmpty())
            } finally { reopened.dispose() }
        } finally { scope.cancel(); root.deleteRecursively() }

        val root2 = Files.createTempDirectory("voice-preview-dispose-inflight").toFile()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = CountDownLatch(1)
        val inflightCalls = CopyOnWriteArrayList<FakeCall>()
        val players2 = CopyOnWriteArrayList<FakePlayer>()
        val inFlight = newController(root2, scope2, key = { "fixture-key" }, newCall = { request ->
            FakeCall(request, { response(request, 200, audio) }, gate = gate, ignoreCancel = true).also(inflightCalls::add)
        }, newPlayer = { FakePlayer().also(players2::add) })
        try {
            inFlight.preview("eve")
            await("the request is in flight") { inflightCalls.size == 1 && inflightCalls[0].started.count == 0L && inFlight.playing == "eve" }
            inFlight.dispose()
            assertTrue("dispose cancels the active HTTP call", inflightCalls[0].canceled.get())
            assertNull(inFlight.playing)
            assertFalse(inFlight.failed)
            delay(200)
            assertTrue("a disposed preview never starts a player", players2.isEmpty())
            assertTrue("a disposed preview writes no clip", files(root2).isEmpty())
        } finally { gate.countDown(); scope2.cancel(); root2.deleteRecursively() }
    }
}

