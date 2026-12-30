package dev.hermes.android.ui

import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.PRIVATE_MEDIA
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun videoAccountPrefix(scope: Scope): String = scope.copy(profile = "", session = "").key + "-"

internal fun videoProfilePrefix(scope: Scope): String = videoAccountPrefix(scope) + scope.copy(session = "").key.take(16) + "-"

internal fun videoChatPrefix(scope: Scope): String = videoProfilePrefix(scope) + scope.key.take(16) + "-"

/** Whose a kept video or a copy for another app is; a private chat's says so. */
internal fun mediaOwner(scope: Scope): String = videoChatPrefix(scope) + if (ChatAttachmentStore.isPrivate(scope)) PRIVATE_MEDIA else ""

internal fun videoKey(scope: Scope, reference: NativeReference): String {
    val identity = when (reference) {
        is NativeReference.LocalMedia -> listOf("file", reference.path, reference.snapshot.orEmpty())
        is NativeReference.ExternalMedia -> listOf("url", reference.url.newBuilder().fragment(null).build().toString())
        else -> error("Unsupported video source")
    }
    return mediaOwner(scope) + (listOf(scope.key) + identity).joinToString("\u0000").digest()
}

private val youtubeId = Regex("[A-Za-z0-9_-]{11}")

internal fun youtubeVideoId(raw: String): String? {
    val url = raw.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.port != 443) return null
    val path = url.pathSegments
    val candidate = when (url.host) {
        "youtu.be" -> path.singleOrNull()
        "youtube.com", "www.youtube.com", "m.youtube.com", "www.youtube-nocookie.com", "youtube-nocookie.com" -> when {
            path == listOf("watch") -> url.queryParameter("v")
            path.size == 2 && path[0] in setOf("shorts", "embed", "live") -> path[1]
            else -> null
        }
        else -> null
    }
    return candidate?.takeIf(youtubeId::matches)
}

internal fun youtubePlaybackUrl(id: String, tapped: Boolean, callActive: Boolean = false): String? =
    if (tapped && !callActive && youtubeId.matches(id)) "https://www.youtube-nocookie.com/embed/$id?autoplay=1&playsinline=1" else null

internal fun videoTime(millis: Long): String = formatCallDuration(millis.coerceAtLeast(0) / 1000)
