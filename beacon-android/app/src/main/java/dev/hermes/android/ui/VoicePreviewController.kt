package dev.hermes.android.ui

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.hermes.android.voice.VoicePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** The player operations the preview lifecycle needs; the Compose side wraps MediaPlayer. */
internal interface VoicePreviewPlayer {
    fun setDataSource(path: String)
    fun setOnPreparedListener(listener: () -> Unit)
    fun setOnCompletionListener(listener: () -> Unit)
    fun setOnErrorListener(listener: () -> Unit)
    fun setOnFocusLossListener(listener: () -> Unit)
    fun prepareAsync()
    /** False when Android gave it no audio focus: nothing plays. */
    fun start(): Boolean
    fun stop()
    fun release()
}

internal class MediaPreviewPlayer(private val player: MediaPlayer, private val audio: AudioManager) : VoicePreviewPlayer {
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change ->
            if (change != AudioManager.AUDIOFOCUS_GAIN) focusLoss?.invoke()
        }
        .build()
    private var focusLoss: (() -> Unit)? = null

    override fun setDataSource(path: String) = player.setDataSource(path)
    override fun setOnPreparedListener(listener: () -> Unit) { player.setOnPreparedListener { listener() } }
    override fun setOnCompletionListener(listener: () -> Unit) { player.setOnCompletionListener { listener() } }
    override fun setOnErrorListener(listener: () -> Unit) { player.setOnErrorListener { _, _, _ -> listener(); true } }
    override fun setOnFocusLossListener(listener: () -> Unit) { focusLoss = listener }
    override fun prepareAsync() = player.prepareAsync()
    override fun start(): Boolean {
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        player.start()
        return true
    }
    override fun stop() { try { audio.abandonAudioFocusRequest(focus) } finally { player.stop() } }
    override fun release() { try { audio.abandonAudioFocusRequest(focus) } finally { player.release() } }
}

/**
 * The preview button's state and lifecycle: one cancellable job per tap, clips cached per provider, voice, language and sample line,
 * generation-fenced writes, and a stop/switch/dispose that cancels the HTTP call and player while keeping the cache.
 */
internal class VoicePreviewController(
    private val provider: String,
    private val scope: CoroutineScope,
    cacheDir: File,
    private val key: () -> String?,
    private val newCall: (Request) -> Call,
    private val newPlayer: () -> VoicePreviewPlayer,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val main: CoroutineDispatcher = Dispatchers.Main,
    private val keyRevision: () -> Long = { 0L },
    private val pluginPreview: (suspend (String, String, String) -> VoicePreview.Audio?)? = null,
    private val refreshSpeech: (suspend (String) -> Unit)? = null,
) {
    private val folder = File(cacheDir, "voice-preview")
    private val lock = Any()
    private val generation = AtomicLong(0)
    private var job: Job? = null
    private var activeCall: Call? = null
    private var activePlayer: VoicePreviewPlayer? = null

    var playing by mutableStateOf<String?>(null)
        private set
    var canPlay by mutableStateOf(true)
        private set
    var failed by mutableStateOf(false)
        private set

    fun preview(voice: String, language: String = "en", text: String = VoicePreview.TEXT) {
        if (!canPlay) return
        if (playing == voice) { stop(); return }
        val mine = release()
        failed = false
        playing = voice
        val next = scope.launch(start = CoroutineStart.LAZY) { runPreview(voice, language, text, mine) }
        synchronized(lock) { job = next }
        next.start()
    }

    fun stop() = release()

    fun setPreviewEnabled(enabled: Boolean) {
        if (canPlay == enabled) return
        canPlay = enabled
        if (!enabled) stop()
    }

    fun dispose() = release()

    private fun safeName(value: String) = value.map { ch -> if (ch.isLetterOrDigit() || ch in "._-") ch else '_' }
        .joinToString("").trim('.').take(48).ifBlank { "voice" }

    /** The line is in the name, so a clip saved before its translation never plays for the translated one. */
    private fun clipName(voice: String, language: String, text: String) =
        "preview-$provider-${safeName(voice)}-${safeName(language)}-${voiceCatalogIdentity(voice + '\u0000' + text)}"

    /** A changed provider key invalidates the clips minted with the old one. */
    private fun clearForRevision() {
        val revision = keyRevision()
        val marker = File(folder, ".revision-$provider")
        val previous = runCatching { marker.readText().trim().toLongOrNull() }.getOrNull()
        if (previous == revision) return
        folder.mkdirs()
        folder.listFiles()?.filter { it.isFile && it.name.startsWith("preview-$provider-") }?.forEach { runCatching { it.delete() } }
        runCatching { marker.writeText(revision.toString()) }
    }

    private fun prune(keep: File) {
        val files = folder.listFiles()?.filter { it.isFile && it.name.startsWith("preview-") }
            ?.sortedByDescending { it.lastModified() } ?: return
        var count = 0
        var bytes = 0L
        for (file in files) {
            val size = file.length()
            if (file != keep && (count >= MAX_PREVIEW_FILES || bytes + size > MAX_PREVIEW_BYTES)) {
                runCatching { file.delete() }
            } else {
                count += 1
                bytes += size
            }
        }
    }

    private suspend fun runPreview(voice: String, language: String, text: String, mine: Long) {
        val base = clipName(voice, language, text)
        try {
            val ready = withContext(io) {
                if (generation.get() != mine) return@withContext null
                clearForRevision()
                listOf("wav", "mp3").map { File(folder, "$base.$it") }.firstOrNull { it.isFile && it.length() > 0 }?.let { return@withContext it }
                val secret = key()?.takeIf { it.isNotBlank() }
                val audio = when {
                    secret != null -> {
                        if (generation.get() != mine) return@withContext null
                        fun read(retryMissingModel: Boolean): ByteArray? {
                            val request = VoicePreview.request(provider, secret, voice, language, text)
                            val call = synchronized(lock) {
                                if (generation.get() != mine) return null
                                newCall(request).also { activeCall = it }
                            }
                            return try { call.execute().use { response ->
                                if (retryMissingModel && response.code == 404) null else VoicePreview.readResponse(response)
                            } }
                            finally { synchronized(lock) { if (activeCall === call) activeCall = null } }
                        }
                        val bytes = read(retryMissingModel = provider == "gemini" && refreshSpeech != null) ?: run {
                            if (generation.get() != mine) return@withContext null
                            refreshSpeech?.invoke(secret)
                            read(retryMissingModel = false) ?: return@withContext null
                        }
                        if (generation.get() != mine) return@withContext null
                        withContext(Dispatchers.Default) { VoicePreview.decode(provider, bytes) }
                    }
                    pluginPreview != null -> {
                        if (generation.get() != mine) return@withContext null
                        pluginPreview(voice, language, text) ?: throw IllegalStateException("No preview audio")
                    }
                    else -> throw IllegalArgumentException("No phone key")
                }
                if (generation.get() != mine) return@withContext null
                folder.mkdirs()
                val audioFile = File(folder, "$base.${audio.extension}")
                val temp = File(folder, "$base.${mine}.tmp")
                temp.writeBytes(audio.bytes)
                if (generation.get() != mine) { temp.delete(); return@withContext null }
                if (audioFile.exists()) audioFile.delete()
                if (!temp.renameTo(audioFile)) { temp.delete(); throw IllegalStateException("Preview cache write failed") }
                prune(audioFile)
                audioFile
            } ?: return
            if (generation.get() != mine) return
            withContext(main) {
                val player = synchronized(lock) {
                    if (generation.get() != mine) return@withContext
                    newPlayer().also { activePlayer = it }
                }
                player.setDataSource(ready.absolutePath)
                player.setOnFocusLossListener { if (generation.get() == mine) stop() }
                player.setOnPreparedListener {
                    if (generation.get() == mine) try { if (!player.start()) fail(mine) }
                    catch (_: Exception) { fail(mine) }
                }
                player.setOnCompletionListener { if (generation.get() == mine) release() }
                player.setOnErrorListener { if (generation.get() == mine) fail(mine) }
                player.prepareAsync()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (generation.get() == mine) fail(mine)
        }
    }

    private fun fail(mine: Long) {
        if (generation.get() != mine) return
        release()
        failed = true
    }

    private fun release(): Long {
        val call: Call?
        val player: VoicePreviewPlayer?
        val next: Long
        synchronized(lock) {
            next = generation.incrementAndGet()
            job?.cancel()
            job = null
            call = activeCall; activeCall = null
            player = activePlayer; activePlayer = null
            playing = null
        }
        call?.cancel()
        if (player != null) {
            runCatching { player.stop() }
            runCatching { player.release() }
        }
        return next
    }

    private companion object {
        const val MAX_PREVIEW_FILES = 24
        const val MAX_PREVIEW_BYTES = 24L * 1024 * 1024
    }
}
