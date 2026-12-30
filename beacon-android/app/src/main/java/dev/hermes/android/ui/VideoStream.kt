package dev.hermes.android.ui

import android.media.MediaDataSource
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.SimpleCache
import dev.hermes.android.core.NativeReference
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.externalVideoCall
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.Response

private val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
private val unsatisfiedRange = Regex("bytes \\*/(\\d+)")

/** MediaPlayer drives reads and seeks. Media3 commits reusable ranges but never makes the decoder wait on another writer. */
@OptIn(UnstableApi::class)
internal class VideoStream(
    val key: String,
    cache: () -> SimpleCache,
    private val reference: NativeReference,
    private val client: BeaconClient?,
    budget: Long,
    private val progress: ((Long) -> Unit)?,
    private val onClose: (VideoStream) -> Unit,
) : MediaDataSource() {
    private val cancelled = AtomicBoolean()
    private val call = AtomicReference<Call?>()
    private val uri = Uri.parse("beacon-video://cache/$key")
    private val disk by lazy {
        cache().also { disk ->
            val touched = disk.getCachedSpans(key).maxOfOrNull { it.lastTouchTimestamp }
            if (touched != null && System.currentTimeMillis() - touched > TimeUnit.DAYS.toMillis(1)) disk.removeResource(key)
        }
    }
    private var remaining = budget
    private val preview = budget != Long.MAX_VALUE
    private var total = -1L
    private var loaded = 0L
    private var next = -1L
    private var streamRoute = false
    private var warming = false
    private var input: CacheDataSource? = null
    private val page = ByteArray(32 shl 10)
    private var pageStart = -1L
    private var pageSize = 0

    /** A read failed for good: Android then takes every later read as the end, so its player may report "completed" in the middle. */
    @Volatile var broken = false
        private set

    private inline fun <T> reading(read: () -> T): T = synchronized(this) {
        try { read() } catch (lost: Exception) { if (!cancelled.get()) broken = true; throw lost }
    }

    fun cancel() {
        cancelled.set(true)
        call.getAndSet(null)?.cancel()
    }

    override fun getSize(): Long = reading {
        checkOpen()
        if (total < 0) total = ContentMetadata.getContentLength(disk.getContentMetadata(key))
        if (total < 0) {
            response("HEAD", null).use {
                if (it.isSuccessful) total = it.header("Content-Length")?.toLongOrNull()?.takeIf { value -> value >= 0 } ?: -1
            }
        }
        total
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = reading {
        checkOpen()
        if (size == 0) return 0
        if (total >= 0 && position >= total) return -1
        // Container sniffers repeatedly read tiny fields at nearby offsets.
        var copied = 0
        while (copied < size) {
            val readPosition = position + copied
            if (total >= 0 && readPosition >= total) break
            if (readPosition !in pageStart until pageStart + pageSize) {
                pageStart = readPosition - readPosition % page.size
                pageSize = 0
                pageSize = try { readPage(pageStart) } catch (lost: IOException) {
                    checkOpen()
                    if (preview || input == null) throw lost
                    // Paused for long, its connection is gone when it plays on: ask once more from here.
                    input?.close()
                    input = null
                    readPage(pageStart)
                }
            }
            val start = (readPosition - pageStart).toInt()
            val count = minOf(size - copied, pageSize - start)
            if (count <= 0) break
            page.copyInto(buffer, offset + copied, start, start + count)
            copied += count
        }
        if (copied == 0) C.RESULT_END_OF_INPUT else copied
    }

    private fun readPage(position: Long): Int {
        if (total >= 0 && position >= total) return 0
        val posterPage = preview && !warming
        if (position != next || input == null || posterPage) {
            input?.close()
            next = position
            input = CacheDataSource.Factory().setCache(disk)
                .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(disk).setFragmentSize(1L shl 20))
                .setUpstreamDataSourceFactory { HttpRanges() }.createDataSource()
            val spec = DataSpec.Builder().setUri(uri).setKey(key).setPosition(position)
                .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).apply {
                    if (posterPage) setLength(minOf(page.size.toLong(), if (total >= 0) total - position else Long.MAX_VALUE))
                }.build()
            try { input!!.open(spec) }
            catch (failure: Exception) { input?.close(); input = null; throw failure }
        }
        val source = requireNotNull(input)
        var read = 0
        while (read < page.size && (total < 0 || next < total)) {
            val count = source.read(page, read, page.size - read)
            if (count <= 0) break
            read += count
            next += count
        }
        return read
    }

    fun posterInput(): MediaDataSource = object : MediaDataSource() {
        override fun getSize(): Long = this@VideoStream.getSize()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) =
            this@VideoStream.readAt(position, buffer, offset, size)
        override fun close() = Unit
    }

    fun warmPrefix() = synchronized(this) {
        if (getSize() in 1..VideoWarmLimit) return@synchronized
        input?.close()
        input = null
        warming = true
        remaining += VideoWarmLimit - VideoPosterLimit
        val buffer = ByteArray(32 shl 10)
        var position = 0L
        while (!cancelled.get() && remaining > 0 && position < VideoWarmLimit) {
            val read = try { readAt(position, buffer, 0, buffer.size) } catch (_: IOException) { break }
            if (read <= 0) break
            position += read
        }
    }

    override fun close() {
        cancel()
        synchronized(this) {
            try { input?.close() } finally {
                input = null
                client?.closeNative()
                onClose(this)
            }
        }
    }

    private fun checkOpen() {
        if (cancelled.get()) throw IOException("Video stream closed")
    }

    private fun response(method: String, range: String?, streaming: Boolean = streamRoute): Response {
        var external = (reference as? NativeReference.ExternalMedia)?.url
        repeat(4) {
            checkOpen()
            val request = when (reference) {
                is NativeReference.LocalMedia -> {
                    val reader = requireNotNull(client)
                    val path = when {
                        streaming -> "/api/files/stream"
                        reference.endpoint in setOf("/api/file/raw", "/api/media") -> "/api/fs/download"
                        else -> reference.endpoint
                    }
                    val builder = reader.request(path, reference.query() + ("profile" to reader.auth.profile), method)
                        .header("Accept", "video/*, audio/*, application/octet-stream").header("Accept-Encoding", "identity")
                    range?.let { builder.header("Range", it) }
                    reader.http.newCall(builder.build())
                }
                is NativeReference.ExternalMedia -> externalVideoCall(requireNotNull(external), method, range)
                else -> error("Unsupported video source")
            }
            call.set(request)
            if (cancelled.get()) request.cancel()
            val answer = request.execute()
            if (external == null || answer.code !in setOf(301, 302, 303, 307, 308)) return answer
            external = answer.use { external?.resolve(it.header("Location").orEmpty()) }
                ?: throw IOException("Invalid video redirect")
        }
        throw IOException("Too many video redirects")
    }

    private inner class HttpRanges : BaseDataSource(true) {
        private var reply: Response? = null
        private var opened = false
        private var left = -1L
        override fun getUri(): Uri = this@VideoStream.uri

        override fun open(dataSpec: DataSpec): Long {
            checkOpen()
            val start = dataSpec.position
            if (remaining <= 0) throw IOException("Video preview budget reached")
            val wanted = if (dataSpec.length == C.LENGTH_UNSET.toLong()) remaining else minOf(remaining, dataSpec.length)
            val end = if (wanted >= Long.MAX_VALUE - start) "" else (start + wanted - 1).toString()
            transferInitializing(dataSpec)
            val range = "bytes=$start-$end"
            var response = response("GET", range)
            // SSH downloads may return 200 for a valid range request, and Hermes caps the whole-file route at 100 MiB with a 413.
            // The session-authorized media route can seek, and sends only the part being played.
            if (reference is NativeReference.LocalMedia && !streamRoute && (response.code == 413 || response.code == 200 && start > 0)) {
                call.getAndSet(null)?.cancel() // cancel first: close() alone drains the unwanted full-file body for up to 100 ms
                response.close()
                response = response("GET", range, streaming = true)
                streamRoute = response.code == 206
            }
            reply = response
            if (response.code == 416) {
                val length = unsatisfiedRange.matchEntire(response.header("Content-Range").orEmpty())
                    ?.groupValues?.get(1)?.toLongOrNull()
                if (length != null && start >= length) {
                    total = length
                    left = 0
                    opened = true
                    transferStarted(dataSpec)
                    return 0
                }
            }
            if (!response.isSuccessful) throw IOException("Video response ${response.code}")
            val body = response.body ?: throw IOException("Missing video response")
            if (reference is NativeReference.ExternalMedia) {
                val type = body.contentType()
                if (type != null && type.type != "video" && type.type != "audio" && "${type.type}/${type.subtype}" != "application/octet-stream") {
                    throw IOException("Unsupported video response")
                }
            }
            if (response.code == 206) {
                val fields = contentRange.matchEntire(response.header("Content-Range").orEmpty())?.groupValues
                    ?: throw IOException("Missing video range")
                val first = fields[1].toLongOrNull()
                val last = fields[2].toLongOrNull() ?: throw IOException("Invalid video range")
                val length = fields[3].toLongOrNull() ?: throw IOException("Invalid video length")
                if (first != start || last !in start until length || last - start >= wanted) throw IOException("Invalid video range")
                total = length
                left = last - start + 1
            } else {
                // A legacy server may ignore Range. It can still serve a continuous read from byte zero.
                if (start != 0L) throw IOException("Video server could not seek")
                total = body.contentLength().takeIf { it >= 0 } ?: total
                left = total
            }
            opened = true
            transferStarted(dataSpec)
            // For a preview, report the resource length, then enforce the budget in read().
            // Otherwise Media3 would cache the end of the preview as the end of the video.
            return if (preview && total >= 0) total - start else left
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (left == 0L) {
                if (preview && remaining == 0L && next < total) throw IOException("Video preview budget reached")
                return C.RESULT_END_OF_INPUT
            }
            checkOpen()
            val response = requireNotNull(reply)
            // Okio can read a segment ahead when a legacy server ignores the preview's Range.
            val available = if (preview && response.code == 200) remaining - 8192 else remaining
            if (available <= 0L) throw IOException("Video preview budget reached")
            val limit = minOf(length.toLong(), available, left.takeIf { it >= 0 } ?: Long.MAX_VALUE).toInt()
            val count = requireNotNull(reply?.body).byteStream().read(buffer, offset, limit)
            if (count < 0) {
                if (left > 0) throw IOException("Incomplete video range")
                return C.RESULT_END_OF_INPUT
            }
            if (left >= 0) left -= count
            remaining -= count
            loaded += count
            progress?.invoke(loaded)
            bytesTransferred(count)
            return count
        }

        override fun close() {
            if (preview) remaining -= reply?.body?.source()?.buffer?.size ?: 0L
            call.getAndSet(null)?.cancel()
            reply?.close()
            reply = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}
