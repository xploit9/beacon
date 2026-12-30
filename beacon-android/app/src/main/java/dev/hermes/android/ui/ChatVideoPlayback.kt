package dev.hermes.android.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.compose.runtime.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.Scope
import dev.hermes.android.core.NativeReference
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.RECEIVED_FILE_LIMIT
import dev.hermes.android.data.ReceivedFiles
import dev.hermes.android.data.copyExternalMediaTo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.io.File
import java.lang.ref.WeakReference

internal fun pauseVideoOnFocusChange(change: Int): Boolean =
    change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT

internal class ChatVideoPlayback(
    val app: BeaconApplication,
    val key: String,
    val origin: Scope,
    val name: String,
    val mime: String,
    private val reference: NativeReference,
    private val client: BeaconClient?,
    private val cacheVersion: Long,
    val poster: VideoPoster,
    val dark: Boolean,
    val skin: String,
) {
    private val positions = VideoPositions(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audio = app.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener(::focusChanged).build()
    private val player = MediaPlayer()
    private var source: VideoStream? = null
    private var setup: Job? = null
    private var texture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var host: FrameLayout? = null
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }
    private var ready = false
    private var wantsPlay = true
    private var focused = false
    private var interrupted = false
    private var rebuilding = false
    var released by mutableStateOf(false)
        private set
    private var pendingSeek: Long? = null
    var full by mutableStateOf(false)
        private set
    private var inlineLifecycle: Lifecycle? = null
    private var fullScreenSource: WeakReference<BeaconActivity>? = null
    private var fullScreenActivity: WeakReference<ChatVideoActivity>? = null
    var playing by mutableStateOf(false)
        private set
    var preparing by mutableStateOf(true)
        private set
    var rendered by mutableStateOf(false)
        private set
    var downloaded by mutableLongStateOf(0L)
        private set
    var failure by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(positions.read(key))
        private set
    var duration by mutableLongStateOf(poster.duration)
        private set
    var muted by mutableStateOf(false)
        private set
    var speed by mutableFloatStateOf(1f)
        private set
    var looping by mutableStateOf(false)
        private set
    var ratio by mutableFloatStateOf(poster.aspect ?: 16f / 9)
        private set
    var callActive by mutableStateOf(app.calls.state.value.active)
        private set
    private var soundHeldTimeout: Job? = null
    var soundHeld by mutableStateOf(false)
        private set

    init {
        current?.close()
        current = this
        ContextCompat.registerReceiver(app, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
        player.setOnPreparedListener {
            ready = true
            preparing = false
            duration = it.duration.toLong().coerceAtLeast(0L)
            if (position in 1 until duration) seek(position) else position = 0L
            if (wantsPlay) play()
        }
        player.setOnVideoSizeChangedListener { _, width, height ->
            if (poster.aspect == null && width > 0 && height > 0) ratio = width.toFloat() / height
        }
        player.setOnInfoListener { _, type, _ ->
            when (type) {
                MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> rendered = true
                MediaPlayer.MEDIA_INFO_BUFFERING_START -> preparing = true
                MediaPlayer.MEDIA_INFO_BUFFERING_END -> preparing = false
            }
            false
        }
        player.setOnSeekCompleteListener {
            seeking = false
            val target = pendingSeek
            pendingSeek = null
            if (target != null) seek(target) else tick()
        }
        player.setOnCompletionListener {
            // A lost connection can end a video as if it were over: it was not watched to its end.
            if (source?.broken == true) { fail(); return@setOnCompletionListener }
            playing = false
            wantsPlay = false
            position = duration
            positions.save(key, duration, duration)
            abandonFocus()
        }
        player.setOnErrorListener { _, _, _ -> fail(); true }
        player.setAudioAttributes(attributes)
        setup = scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { ChatVideoCache.received(app, origin, reference) }
                val media = if (file == null) ChatVideoCache.stream(app, origin, reference, client, cacheVersion) { bytes ->
                    if (bytes - downloaded >= (32L shl 10)) downloaded = bytes
                } else null
                source = media
                withContext(Dispatchers.IO) {
                    if (file != null) file.inputStream().use { player.setDataSource(it.fd) }
                    else player.setDataSource(requireNotNull(media))
                }
                player.prepareAsync()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { fail() }
        }
        scope.launch {
            app.calls.state.collect {
                callActive = it.active
                if (callActive) pause()
            }
        }
        scope.launch {
            snapshotFlow { playing }.collectLatest { running ->
                if (!running) return@collectLatest
                var ticks = 0
                while (playing) {
                    delay(250)
                    if (!playing) break
                    tick()
                    // Android reports no end while it repeats, so a video cut short would go round for ever.
                    if (looping && source?.broken == true) try { player.isLooping = false }
                    catch (_: IllegalStateException) { fail() }
                    if (++ticks % 8 == 0) positions.save(key, position, duration)
                }
            }
        }
    }

    fun attach(target: FrameLayout, fullscreen: Boolean) {
        if (released || fullscreen != full || host === target) return
        host?.removeAllViews()
        host = target
        val view = TextureView(target.context)
        texture?.let(view::setSurfaceTexture)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(value: SurfaceTexture, width: Int, height: Int) {
                if (released || texture === value) return
                texture = value
                surface = Surface(value).also { player.setSurface(it) }
                if (ready && wantsPlay && !playing) play()
            }
            override fun onSurfaceTextureSizeChanged(value: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureDestroyed(value: SurfaceTexture): Boolean = released || value !== texture
            override fun onSurfaceTextureUpdated(value: SurfaceTexture) { rendered = true }
        }
        target.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    fun detach(target: FrameLayout) {
        if (host !== target) return
        target.removeAllViews()
        host = null
    }

    fun openFull(activity: ComponentActivity) {
        if (full || released || failure || callActive) return
        // Left open, the keyboard would follow into the video's window and take its first Back.
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
        full = true
        fullScreenSource = (activity as? BeaconActivity)?.let { WeakReference(it) }
        try { activity.startActivity(Intent(activity, ChatVideoActivity::class.java)) }
        catch (_: RuntimeException) { fullScreenSource = null; full = false }
    }

    fun isFullScreenFrom(activity: BeaconActivity): Boolean = full && fullScreenSource?.get() === activity

    fun fullScreenArrived(activity: ChatVideoActivity) { fullScreenActivity = WeakReference(activity) }

    fun fullScreenLeftForeground() {
        val source = fullScreenSource ?: return
        val activity = source.get()
        when {
            activity == null || activity.isDestroyed -> LockLeaveStore.recordLeave(app)
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) -> activity.leaveForeground()
        }
    }

    fun inlineArrived(lifecycle: Lifecycle) { inlineLifecycle = lifecycle }

    fun inlineGone(recreating: Boolean) {
        inlineLifecycle = null
        rebuilding = recreating
        if (!full) {
            if (recreating) waitForInline() else close()
        }
    }

    fun returnInline() {
        // Turning the screen back rebuilds the chat, and its page may arrive only after the full screen has gone.
        val late = inlineLifecycle == null && rebuilding
        if (!late && inlineLifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != true) {
            close()
            return
        }
        fullScreenActivity = null
        fullScreenSource = null
        full = false
        if (late) waitForInline()
    }

    private var inlineWait: Job? = null
    private fun waitForInline() {
        inlineWait?.cancel()  // a second turn of the phone has its own time to arrive
        inlineWait = scope.launch {
            delay(1500)
            if (!full && inlineLifecycle == null) close()
        }
    }

    fun toggle() { if (playing || wantsPlay && (preparing || interrupted)) pause() else play() }

    fun play() {
        if (released || failure || callActive) return
        wantsPlay = true
        if (!ready || surface == null || interrupted) return
        if (!focused) {
            focused = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!focused) {
                wantsPlay = false
                soundHeld = true
                soundHeldTimeout?.cancel()
                soundHeldTimeout = scope.launch { delay(3_000); soundHeld = false }
                return
            }
        }
        runCatching {
            if (position >= duration && duration > 0) seek(0)
            player.start()
            soundHeldTimeout?.cancel()
            soundHeld = false
            if (speed != 1f) player.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f)
            playing = true
        }.onFailure { fail() }
    }

    fun pause() {
        wantsPlay = false
        interrupted = false
        pauseDecoder()
        abandonFocus()
    }

    private fun pauseDecoder() {
        if (released) return
        if (playing) {
            tick()
            runCatching { player.pause() }
            positions.save(key, position, duration)
        }
        playing = false
    }

    private fun focusChanged(change: Int) {
        if (released) return
        when {
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (wantsPlay) {
                interrupted = true
                pauseDecoder()
            }
            change == AudioManager.AUDIOFOCUS_GAIN -> if (interrupted) {
                interrupted = false
                if (wantsPlay) play()
            }
            pauseVideoOnFocusChange(change) -> pause()
        }
    }

    private fun abandonFocus() {
        if (focused) audio.abandonAudioFocusRequest(focus)
        focused = false
    }

    private var seeking = false
    fun seek(target: Long) {
        if (!ready || released || duration <= 0L || failure) return
        val desired = target.coerceIn(0, duration)
        position = desired
        if (seeking) { pendingSeek = desired; return }
        seeking = true
        runCatching { player.seekTo(desired, MediaPlayer.SEEK_CLOSEST) }.onFailure { seeking = false }
    }

    private fun tick() {
        if (seeking) return
        runCatching { position = player.currentPosition.toLong() }
    }

    private fun fail() {
        failure = true
        preparing = false
        playing = false
        wantsPlay = false
        source?.cancel()
        abandonFocus()
    }

    suspend fun export(): File = withContext(Dispatchers.IO) {
        ChatVideoCache.received(app, origin, reference)?.let { file ->
            (reference as? NativeReference.LocalMedia)?.let { ReceivedFiles.store(app).touch(origin, it.path) }
            return@withContext file
        }
        check(cacheVersion == ChatVideoCache.version(origin, key))
        val destination = attachmentExportFile(app.cacheDir, name, mediaOwner(origin))
        try {
            when (reference) {
                is NativeReference.LocalMedia -> {
                    val reader = requireNotNull(client?.takeIf { it.scope == origin.copy(session = "") }).detached()
                    try { reader.copyAttachmentTo(reference, destination) } finally { reader.closeNative() }
                }
                is NativeReference.ExternalMedia -> copyExternalMediaTo(reference, destination, RECEIVED_FILE_LIMIT)
                else -> error("Unsupported video source")
            }
            check(cacheVersion == ChatVideoCache.version(origin, key))
            destination
        } catch (e: Exception) {
            destination.delete()
            destination.parentFile?.delete()
            throw e
        }
    }

    fun toggleMute() {
        if (released || failure) return
        val volume = if (muted) 1f else 0f
        try { player.setVolume(volume, volume); muted = !muted }
        catch (_: IllegalStateException) { fail() }
    }

    fun changeSpeed(value: Float) {
        if (released || failure) return
        if (!playing || runCatching { player.playbackParams = PlaybackParams().setSpeed(value).setPitch(1f) }.isSuccess) speed = value
    }

    fun toggleLoop() {
        if (released || failure) return
        try { player.isLooping = !looping; looping = !looping }
        catch (_: IllegalStateException) { fail() }
    }

    fun close() {
        if (released) return
        pause()
        host?.removeAllViews()
        host = null
        released = true
        full = false
        source?.cancel()
        scope.cancel()
        runCatching { app.unregisterReceiver(noisy) }
        val releaseDecoder = {
            runCatching { player.release() }
            runCatching { source?.close() }
            runCatching { surface?.release() }
            runCatching { texture?.release() }
            Unit
        }
        setup?.invokeOnCompletion { releaseDecoder() } ?: releaseDecoder()
        fullScreenActivity?.get()?.finish()
        if (current === this) current = null
    }

    companion object { @Volatile var current: ChatVideoPlayback? = null; private set }
}
