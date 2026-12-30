package dev.hermes.android.ui

import dev.hermes.android.core.NativeReference
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.PRIVATE_MEDIA
import dev.hermes.android.data.RECEIVED_FILE_LIMIT
import java.io.File

/** Item 306: the viewer reads at most this much of a text attachment for its preview. */
internal const val ATTACHMENT_TEXT_PREVIEW_CHARS = 400_000
/** Item 306: an exported copy lives a day, long enough for a share target that reads it after the viewer closes. */
internal const val ATTACHMENT_EXPORT_KEEP_MILLIS = 24L * 60 * 60 * 1000

/** A long text in parts cut at line ends, so the viewer lays out only the ones on screen. A line longer than a part is cut inside, never through an emoji. */
internal fun attachmentTextParts(text: String, size: Int = 4_000): List<String> = buildList {
    var from = 0
    while (from < text.length) {
        val end = minOf(from + size, text.length)
        val line = text.lastIndexOf('\n', end - 1) + 1
        val cut = if (end == text.length) end else if (line > from) line else if (text[end - 1].isHighSurrogate()) end - 1 else end
        add(text.substring(from, cut).removeSuffix("\n").removeSuffix("\r"))
        from = cut
    }
}

/** A fresh folder under cache/exports for one exported copy, so two saves of the same name never overwrite each other. */
internal fun attachmentExportFile(cacheDir: File, name: String, prefix: String = "", private: Boolean = PRIVATE_MEDIA in prefix): File {
    val safe = name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "file" }
    val id = (if (private) PRIVATE_MEDIA else "") + java.util.UUID.randomUUID()
    val folder = File(File(cacheDir, "exports").apply { mkdirs() }, id)
    if (prefix.isNotEmpty()) {
        File(File(cacheDir, "export-owners").apply { mkdirs() }, id).writeText(prefix)
    }
    folder.mkdirs()
    return File(folder, safe)
}

internal fun clearAttachmentExports(cacheDir: File, prefix: String) {
    val exports = File(cacheDir, "exports")
    val owners = File(cacheDir, "export-owners")
    exports.listFiles().orEmpty().filter { folder ->
        folder.name.startsWith(prefix) || runCatching { File(owners, folder.name).readText().startsWith(prefix) }.getOrDefault(false)
    }.forEach { folder ->
        folder.deleteRecursively()
        File(owners, folder.name).delete()
    }
}

/** Drops exported copies older than a day; the viewer never deletes one on close (a share target may still read it). */
internal fun sweepAttachmentExports(cacheDir: File, now: Long = System.currentTimeMillis()) {
    File(cacheDir, "exports").listFiles()?.forEach { entry ->
        if (now - entry.lastModified() > ATTACHMENT_EXPORT_KEEP_MILLIS) {
            if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
        }
    }
    File(cacheDir, "export-owners").listFiles().orEmpty().filter {
        now - it.lastModified() > ATTACHMENT_EXPORT_KEEP_MILLIS && !File(cacheDir, "exports/${it.name}").exists()
    }.forEach { it.delete() }
}

/** The first [limit] characters of a text file, read as a bounded stream (never the whole file). */
internal fun readAttachmentTextPrefix(file: File, limit: Int = ATTACHMENT_TEXT_PREVIEW_CHARS): String {
    if (limit <= 0) return ""
    file.inputStream().bufferedReader(Charsets.UTF_8).use { reader ->
        val buffer = CharArray(minOf(limit, 8192))
        val out = StringBuilder(buffer.size)
        while (out.length < limit) {
            val count = reader.read(buffer, 0, minOf(buffer.size, limit - out.length))
            if (count < 0) break
            out.append(buffer, 0, count)
        }
        return out.toString()
    }
}

/** Streams a Hermes attachment into [destination] without holding the file's bytes in memory. */
internal suspend fun BeaconClient.copyAttachmentTo(reference: NativeReference.LocalMedia, destination: File, limit: Long = RECEIVED_FILE_LIMIT): File {
    destination.outputStream().use { output -> copyTo(reference.endpoint, output, reference.query(), limit = limit) }
    return destination
}

/** A bounded text preview streamed from Hermes (a received copy is read from the phone directly by the viewer). */
internal suspend fun BeaconClient.attachmentTextPreview(reference: NativeReference.LocalMedia, limit: Int = ATTACHMENT_TEXT_PREVIEW_CHARS): String {
    val output = java.io.ByteArrayOutputStream()
    copyTo(reference.endpoint, output, reference.query(), limit = limit.toLong(), truncate = true)
    return output.toString(Charsets.UTF_8.name())
}
