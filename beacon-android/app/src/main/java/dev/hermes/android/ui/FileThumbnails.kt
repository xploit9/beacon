package dev.hermes.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.FileCategory
import dev.hermes.android.core.Scope
import dev.hermes.android.core.receivedFileCategory
import dev.hermes.android.core.receivedFileMime
import dev.hermes.android.core.digest
import dev.hermes.android.core.string
import dev.hermes.android.data.AttachmentLimits
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.attachmentLimitBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** How Files lays out the open folder: a list by default, or a grid when the folder is mostly images or mostly folders. */
internal enum class FileViewMode { List, Grid }

/** The server's original image bytes are never downloaded past this cap for a thumbnail. */
internal const val MAX_THUMBNAIL_DOWNLOAD_BYTES = 12L * 1024 * 1024

internal fun isImageFileName(name: String): Boolean = receivedFileCategory(name) == FileCategory.Image

/** Automatic thumbnail downloads need an internet network that is not metered; a cached thumbnail still shows on any network. */
internal fun thumbnailAutoFetchAllowed(internet: Boolean, unmetered: Boolean): Boolean = internet && unmetered

/** A thumbnail's identity across origin, account, profile, path, pixel size and [version], so a changed file never reuses its old image. */
internal fun fileThumbnailKey(scope: Scope, path: String, width: Int, height: Int, version: String = ""): String =
    (listOf(scope.origin, scope.owner, scope.profile, scope.nativeProvider, path, "${width}x$height") +
        if (version.isBlank()) emptyList() else listOf(version)).joinToString("\u0000")

/** The listing facts that make a file's thumbnail stale when they change: byte size and modified time. */
internal fun fileThumbnailVersion(file: JSONObject): String = "${file.optLong("size")}:${fileModifiedMillis(file)}"

/** What Ask Beacon may download for a chat attachment: the connection's own cap when the chat has session authority, else the legacy bound. */
internal fun chatAttachmentDownloadLimit(authority: Boolean, limits: AttachmentLimits, name: String, mime: String): Long =
    if (authority) attachmentLimitBytes(limits, name, mime) else 12L * 1024 * 1024

private fun networkAllowsThumbnails(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    val capabilities = runCatching { manager.getNetworkCapabilities(manager.activeNetwork) }.getOrNull() ?: return false
    return thumbnailAutoFetchAllowed(
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )
}

/** Whether the active network is an unmetered internet connection; updates come from ConnectivityManager, never a poll. */
@Composable internal fun rememberThumbnailAutoFetch(): Boolean {
    val context = LocalContext.current.applicationContext
    var allowed by remember(context) { mutableStateOf(networkAllowsThumbnails(context)) }
    DisposableEffect(context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { allowed = networkAllowsThumbnails(context) }
            override fun onLost(network: android.net.Network) { allowed = networkAllowsThumbnails(context) }
            override fun onCapabilitiesChanged(network: android.net.Network, capabilities: NetworkCapabilities) {
                allowed = thumbnailAutoFetchAllowed(
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                )
            }
        }
        runCatching { manager?.registerDefaultNetworkCallback(callback) }
        onDispose {
            runCatching { manager?.unregisterNetworkCallback(callback) }
        }
    }
    return allowed
}

/** A small bounded bitmap cache (memory plus disk), keyed by origin, account, profile, path, pixel size and file version. */
private object FileThumbnailCache {
    private const val MEMORY_BYTES = 12L * 1024 * 1024
    private const val MEMORY_COUNT = 96
    private const val DISK_DIR = "file-thumbnails-v2"
    private const val LEGACY_DISK_DIR = "file-thumbnails"
    @Volatile private var legacyCleared = false

    private val memory = LinkedHashMap<String, ImageBitmap>(32, 0.75f, true)
    private class Fetch(val result: CompletableDeferred<ImageBitmap?>)
    private val fetches = mutableMapOf<String, Fetch>()
    private val slots = Semaphore(2)
    private var bytes = 0L

    private fun sizeOf(bitmap: ImageBitmap): Long = bitmap.width.toLong() * bitmap.height.toLong() * 4L

    @Synchronized fun get(key: String): ImageBitmap? = memory[key]

    @Synchronized fun clear(context: Context) { memory.clear(); bytes = 0; File(context.cacheDir, DISK_DIR).deleteRecursively() }

    @Synchronized fun put(key: String, bitmap: ImageBitmap) {
        memory.remove(key)?.let { bytes -= sizeOf(it) }
        memory[key] = bitmap
        bytes += sizeOf(bitmap)
        val iterator = memory.entries.iterator()
        while ((bytes > MEMORY_BYTES || memory.size > MEMORY_COUNT) && iterator.hasNext()) {
            val entry = iterator.next()
            bytes -= sizeOf(entry.value)
            iterator.remove()
        }
    }

    private fun diskFile(context: Context, key: String): File =
        File(File(context.cacheDir, DISK_DIR).apply { mkdirs() }, key.digest())

    private fun clearLegacyCache(context: Context) {
        if (legacyCleared) return
        synchronized(this) {
            if (legacyCleared) return
            runCatching { File(context.cacheDir, LEGACY_DISK_DIR).deleteRecursively() }
            legacyCleared = true
        }
    }

    @Suppress("DEPRECATION")
    internal fun compressFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP

    private fun decode(bytes: ByteArray, edge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val target = edge.coerceAtLeast(32)
        val sample = thumbnailSampleSize(bounds.outWidth, bounds.outHeight, target)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    suspend fun loadDisk(context: Context, key: String, edge: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        clearLegacyCache(context)
        val file = diskFile(context, key)
        if (!file.isFile) return@withContext null
        val data = runCatching { file.readBytes() }.getOrNull() ?: return@withContext null
        runCatching { decode(data, edge)?.asImageBitmap() }.getOrNull()?.also { runCatching { file.setLastModified(System.currentTimeMillis()) } }
    }

    suspend fun fetch(context: Context, client: BeaconClient, scope: Scope, path: String, name: String, key: String, edge: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        clearLegacyCache(context)
        val limit = chatAttachmentDownloadLimit(false, AttachmentLimits(), name, receivedFileMime(name))
        val data = runCatching {
            client.bytes("/api/files/download", mapOf("session_id" to scope.session, "path" to path), limit = limit)
        }.getOrNull() ?: return@withContext null
        val bitmap = runCatching { decode(data, edge) }.getOrNull() ?: return@withContext null
        // Cache the small decoded picture, never the original download: a 12 MB photo becomes tens of KB on disk.
        val stored = thumbnailStorageBytes(bitmap)
        if (stored.isNotEmpty()) runCatching {
            val file = diskFile(context, key)
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeBytes(stored)
            if (!temp.renameTo(file)) { file.delete(); temp.renameTo(file) }
            trimFileThumbnails(file.parentFile)
        }
        bitmap.asImageBitmap()
    }

    /** Visible callers share one in-flight read per key; at most two original-byte reads overlap. */
    suspend fun fetchShared(context: Context, client: BeaconClient, scope: Scope, path: String, name: String, key: String, edge: Int): ImageBitmap? {
        while (true) {
            val (job, owner) = synchronized(this) {
                val existing = fetches[key]
                if (existing != null) existing to false
                else Fetch(CompletableDeferred<ImageBitmap?>()).also { fetches[key] = it } to true
            }
            if (!owner) {
                try {
                    return job.result.await()
                } catch (_: CancellationException) {
                    // The caller that owned the read left (or this waiter was itself cancelled): take over only while still active.
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            return try {
                val loaded = slots.withPermit { fetch(context, client, scope, path, name, key, edge) }
                job.result.complete(loaded)
                loaded
            } catch (e: CancellationException) {
                // Release the slot before waking waiters so a still-visible row can start the read again.
                synchronized(this) { if (fetches[key] === job) fetches.remove(key) }
                job.result.cancel()
                throw e
            } catch (_: Throwable) {
                job.result.complete(null)
                null
            } finally {
                synchronized(this) { if (fetches[key] === job) fetches.remove(key) }
            }
        }
    }
}

private const val DISK_BYTES = 64L * 1024 * 1024
private const val DISK_COUNT = 400

internal fun trimFileThumbnails(dir: File) {
    val files = dir.listFiles()?.mapNotNull { if (!it.name.endsWith(".tmp") && it.isFile) it to it.lastModified() else null } ?: return
    var total = 0L
    files.sortedByDescending { it.second }.forEachIndexed { index, (file, _) ->
        total += file.length()
        if (index >= DISK_COUNT || total > DISK_BYTES) file.delete()
    }
}

/** Sign-out: the small pictures of the account's files leave with it. */
internal suspend fun forgetFileThumbnails(context: Context) = withContext(Dispatchers.IO) { FileThumbnailCache.clear(context) }

/** One thumbnail as compressed bytes for the disk cache; empty when the platform could not encode it. */
internal fun thumbnailStorageBytes(bitmap: Bitmap, quality: Int = 80): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val wrote = runCatching { bitmap.compress(FileThumbnailCache.compressFormat(), quality.coerceIn(1, 100), out) }.getOrDefault(false)
    return if (wrote && out.size() > 0) out.toByteArray() else ByteArray(0)
}

/** The power-of-two decode step that brings both sides near [target] and keeps very wide or tall images bounded too. */
internal fun thumbnailSampleSize(width: Int, height: Int, target: Int): Int {
    if (width <= 0 || height <= 0) return 1
    val edge = target.coerceAtLeast(1)
    val widest = maxOf(width, height)
    var sample = 1
    while ((width / (sample * 2) >= edge && height / (sample * 2) >= edge) || widest / (sample * 2) >= edge * 4) sample *= 2
    return sample
}

/** One image row's thumbnail: a placeholder until the bitmap is cached or downloaded, then the picture itself. */
@Composable internal fun FileThumbnail(
    vm: BeaconViewModel, scope: Scope, file: JSONObject, modifier: Modifier = Modifier, allowNetwork: Boolean = true,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val edge = with(density) { 96.dp.roundToPx() }.coerceAtLeast(48)
    val path = file.string("path")
    val name = file.string("name")
    val knownSize = file.optLong("size", -1L)
    val version = fileThumbnailVersion(file)
    val key = remember(scope, path, edge, version) { fileThumbnailKey(scope, path, edge, edge, version) }
    var bitmap by remember(key) { mutableStateOf(FileThumbnailCache.get(key)) }
    LaunchedEffect(key, allowNetwork) {
        if (bitmap != null) return@LaunchedEffect
        FileThumbnailCache.get(key)?.let { bitmap = it; return@LaunchedEffect }
        // A thumbnail already on the phone shows on any network; only a fresh download waits for an unmetered connection.
        FileThumbnailCache.loadDisk(context, key, edge)?.let {
            FileThumbnailCache.put(key, it)
            bitmap = it
            return@LaunchedEffect
        }
        if (!allowNetwork) return@LaunchedEffect
        if (knownSize > MAX_THUMBNAIL_DOWNLOAD_BYTES) return@LaunchedEffect
        val client = vm.client ?: return@LaunchedEffect
        if (!client.scope.sameAccount(scope) || client.scope.profile != scope.profile) return@LaunchedEffect
        val loaded = FileThumbnailCache.fetchShared(context, client, scope, path, name, key, edge) ?: return@LaunchedEffect
        if (vm.client === client) {
            FileThumbnailCache.put(key, loaded)
            bitmap = loaded
        }
    }
    val tag = if (bitmap != null) "file-thumbnail-loaded:$path" else "file-thumbnail-placeholder:$path"
    Box(modifier.then(Modifier.testTag(tag)), contentAlignment = Alignment.Center) {
        val shown = bitmap
        if (shown != null) Image(shown, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        else Icon(Icons.Rounded.Image, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
