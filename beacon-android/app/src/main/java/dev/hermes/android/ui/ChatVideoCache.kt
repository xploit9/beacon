package dev.hermes.android.ui

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.DeviceRemovalAuthority
import dev.hermes.android.data.PRIVATE_MEDIA
import dev.hermes.android.data.ReceivedFiles
import dev.hermes.android.data.WarmConditions
import dev.hermes.android.data.readWarmConditions
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal const val VideoPosterLimit = 512L shl 10
internal const val VideoWarmLimit = 2L shl 20
private const val PRIVATE_STREAMS = "chat-video-private"

internal data class VideoPoster(val image: Bitmap?, val duration: Long, val aspect: Float?)

@OptIn(UnstableApi::class)
internal object ChatVideoCache {
    private val posters = ByteBudgetLru<String, VideoPoster>(mediaCacheBudget(Runtime.getRuntime().maxMemory()) / 4)
    private val versions = ConcurrentHashMap<String, Long>()
    private val revision = AtomicLong()
    private val streams = ConcurrentHashMap.newKeySet<VideoStream>()
    @Volatile private var cache: SimpleCache? = null
    @Volatile private var privateCache: SimpleCache? = null
    private var database: StandaloneDatabaseProvider? = null

    private fun open(app: BeaconApplication, folder: String) = SimpleCache(File(app.cacheDir, folder), LeastRecentlyUsedCacheEvictor(512L shl 20), database(app))
    private fun database(app: BeaconApplication) = database ?: StandaloneDatabaseProvider(app).also { database = it }
    @Synchronized private fun disk(app: BeaconApplication, key: String = ""): SimpleCache =
        if (PRIVATE_MEDIA in key) privateCache ?: run { forgetPrivate(app); open(app, PRIVATE_STREAMS).also { privateCache = it } }
        else cache ?: open(app, "chat-video-streams").also { cache = it }

    /** What an earlier run kept of videos in private chats. */
    @Synchronized fun forgetPrivate(app: BeaconApplication) { if (privateCache == null) SimpleCache.delete(File(app.cacheDir, PRIVATE_STREAMS), database(app)) }

    fun poster(key: String): VideoPoster? = posters.get(key)
    fun version(scope: Scope, key: String? = null): Long = maxOf(
        versions[videoAccountPrefix(scope)] ?: 0L, versions[videoProfilePrefix(scope)] ?: 0L,
        maxOf(versions[videoChatPrefix(scope)] ?: 0L, if (key.isNullOrEmpty()) 0L else versions[key] ?: 0L),
    )
    /** Whether anything of [scope]'s chat is kept here. */
    fun holds(app: BeaconApplication, scope: Scope): Boolean = videoChatPrefix(scope).let { chat ->
        (posters.keys() + disk(app).keys + privateCache?.keys.orEmpty()).any { it.startsWith(chat) }
    }

    fun received(app: BeaconApplication, scope: Scope, reference: NativeReference): File? =
        (reference as? NativeReference.LocalMedia)?.takeIf { it.snapshot == null }
            ?.let { ReceivedFiles.store(app).localCopy(scope, it.path) }?.takeIf { it.isFile }

    fun stream(
        app: BeaconApplication, scope: Scope, reference: NativeReference, client: BeaconClient?, version: Long,
        budget: Long = Long.MAX_VALUE, progress: ((Long) -> Unit)? = null,
    ): VideoStream = synchronized(streams) {
        val key = videoKey(scope, reference)
        check(version == version(scope, key))
        if (reference is NativeReference.LocalMedia) {
            require(client?.scope == scope.copy(session = ""))
            require(reference.sessionId == scope.session)
        }
        val reader = client?.takeIf { reference is NativeReference.LocalMedia }?.detached()
        VideoStream(key, { disk(app, key) }, reference, reader, budget, progress) {
            streams.remove(it)
        }.also { streams.add(it) }
    }

    suspend fun prefetch(
        app: BeaconApplication, scope: Scope, reference: NativeReference.LocalMedia,
        client: BeaconClient?, version: Long, show: (VideoPoster) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        val key = videoKey(scope, reference)
        suspend fun publish(result: VideoPoster?) {
            ensureActive()
            if (result == null) return
            val current = synchronized(streams) {
                (version == version(scope, key)).also {
                    if (it) posters.put(key, result, (result.image?.allocationByteCount ?: 0) + 128L)
                }
            }
            if (current) withContext(Dispatchers.Main.immediate) { if (version == version(scope, key)) show(result) }
        }
        poster(key)?.let { publish(it); return@withContext }
        val file = received(app, scope, reference)
        if (file != null) publish(readPoster { setDataSource(file.absolutePath) })
        else if (client != null) stream(app, scope, reference, client, version, VideoPosterLimit).use { source ->
            val cancel = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { source.cancel() }
            }
            try {
                publish(readPoster { setDataSource(source.posterInput()) })
                ensureActive()
                if (mayWarmVideo(app)) source.warmPrefix()
            } finally { cancel.cancel() }
        }
    }

    suspend fun invalidate(app: BeaconApplication, key: String) = withContext(Dispatchers.IO) {
        posters.remove(key)
        disk(app, key).removeResource(key)
    }

    /** Retires this video's poster and streams before its changed file is published; the old generation cannot show again. */
    fun retire(app: BeaconApplication?, scope: Scope, reference: NativeReference) {
        val key = videoKey(scope, reference)
        val stopped = synchronized(streams) {
            versions[key] = revision.incrementAndGet()
            posters.remove(key)
            streams.filter { it.key == key }.toList()
        }
        stopped.forEach { it.cancel() }
        if (app != null) runCatching { disk(app, key).removeResource(key) }
    }

    fun cachedBytes(app: BeaconApplication, key: String): Long =
        disk(app, key).getCachedBytes(key, 0, Long.MAX_VALUE)

    suspend fun clear(app: BeaconApplication, scope: Scope, removal: DeviceRemovalAuthority? = null, profileOnly: Boolean = false, chatOnly: Boolean = false) =
        withContext(NonCancellable) {
            val prefix = if (chatOnly) videoChatPrefix(scope) else if (profileOnly) videoProfilePrefix(scope) else videoAccountPrefix(scope)
            val stopped = withContext(Dispatchers.Main.immediate) stop@{
                if (removal?.ifCurrent {} == false) return@stop null
                val active = synchronized(streams) {
                    versions[prefix] = revision.incrementAndGet()
                    streams.filter { it.key.startsWith(prefix) }.onEach { it.cancel() }
                }
                ChatVideoPlayback.current?.takeIf { it.key.startsWith(prefix) }?.close()
                active
            } ?: return@withContext
            withContext(Dispatchers.IO) {
                stopped.forEach { it.close() }
                val wipe = {
                    posters.keys().filter { it.startsWith(prefix) }.forEach(posters::remove)
                    for (cache in listOfNotNull(disk(app), privateCache)) cache.keys.filter { it.startsWith(prefix) }.forEach(cache::removeResource)
                    File(app.cacheDir, "chat-video").listFiles().orEmpty().filter { it.name.startsWith(prefix) }.forEach { it.delete() }
                    clearAttachmentExports(app.cacheDir, prefix)
                    VideoPositions(app).clear(prefix)
                }
                if (removal == null) wipe() else removal.ifCurrent(wipe)
            }
        }

    private fun readPoster(setSource: MediaMetadataRetriever.() -> Unit): VideoPoster? = runCatching {
        MediaMetadataRetriever().use { reader ->
            reader.setSource()
            val width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotated = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() in listOf(90, 270)
            val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val ratio = if (rotated) knownAspect(height, width) else knownAspect(width, height)
            val scale = 640f / maxOf(width, height, 640)
            val image = if (width > 0 && height > 0) runCatching {
                reader.getScaledFrameAtTime(minOf(duration * 1000 / 8, 1_000_000), MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
            }.getOrNull() else null
            VideoPoster(image, duration, ratio)
        }
    }.getOrNull()

    private fun mayWarmVideo(context: Context): Boolean {
        val network = context.getSystemService(ConnectivityManager::class.java)
        val wifi = network?.getNetworkCapabilities(network.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        return videoWarmAllowed(wifi, readWarmConditions(context))
    }
}

// The 2 MB video warm-up runs only on unmetered Wi-Fi with Data Saver and Battery Saver off.
internal fun videoWarmAllowed(wifi: Boolean, conditions: WarmConditions): Boolean =
    wifi && !conditions.metered && !conditions.dataSaver && !conditions.powerSave

internal class VideoPositions(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("chat-video-position", Context.MODE_PRIVATE))
    fun read(key: String): Long = preferences.getLong(key, 0L)
    fun save(key: String, position: Long, duration: Long) {
        if (duration <= 0 || PRIVATE_MEDIA in key) return
        val editor = preferences.edit()
        if (position < 1000 || position >= duration - minOf(1500L, duration / 20)) editor.remove(key).remove("$key-time")
        else {
            val entries = preferences.all
            if (entries.size >= 1024 && key !in entries) {
                entries.keys.filterNot { it.endsWith("-time") }.minByOrNull { entries["$it-time"] as? Long ?: 0L }?.let {
                    editor.remove(it).remove("$it-time")
                }
            }
            editor.putLong(key, position).putLong("$key-time", System.currentTimeMillis())
        }
        editor.apply()
    }

    fun clear(prefix: String) {
        val editor = preferences.edit()
        preferences.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        editor.commit()
    }
}
