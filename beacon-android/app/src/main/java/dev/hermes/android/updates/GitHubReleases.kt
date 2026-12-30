package dev.hermes.android.updates

// Release selection follows Hermes Relay's sideload UpdateChecker (MIT; see licenses/Hermes-Relay-MIT.txt): GitHub's
// releases API with an Accept and User-Agent header, drafts and prereleases ignored, assets matched by name. Relay hands the
// APK to the browser; Beacon downloads it itself and checks it against the release metadata before anything is installed.

import dev.hermes.android.core.MAX_UPDATE_APK_BYTES
import dev.hermes.android.core.PLUGIN_VERSION_PATTERN
import dev.hermes.android.core.Release
import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * [kind] separates "GitHub or the connection failed" from "what GitHub served is not an acceptable update"; [Busy] is GitHub's rate
 * limit (403 or 429). [retryAt] is when GitHub said it would answer again, in wall-clock milliseconds, or null when it did not say.
 */
internal class UpdateException(val kind: Kind, message: String, cause: Throwable? = null, val retryAt: Long? = null) : IOException(message, cause) {
    enum class Kind { Network, Verification, Signature, Busy }
}

/** The plugin version of a signed release and the commit its signed metadata names. */
internal data class PublishedCommit(val version: String, val commit: String)

/** A stable release the phone skipped on its way to the release being offered. */
internal data class SkippedReleaseNotes(val version: String, val notes: String)

internal sealed interface LatestRelease {
    data object NotModified : LatestRelease
    /** [release] is null when GitHub has no complete Beacon release to offer. */
    data class Found(val release: Release?, val etag: String?) : LatestRelease
}

private const val API_LIMIT = 256 * 1024
private const val LIST_LIMIT = 8 * API_LIMIT
private const val METADATA_LIMIT = 16 * 1024
private const val NOTES_LIMIT = 8 * 1024
private const val MAX_REDIRECTS = 5
private const val COMMIT_LIMIT = 128
private val TAG_NAME = Regex("v?[0-9][A-Za-z0-9._-]{0,62}")
/** A full commit id, as Hermes' installer takes it for `ref`: 40 lowercase hex digits and nothing else. */
internal val COMMIT_SHA = Regex("[0-9a-f]{40}")
private val METADATA_NAME = Regex("Beacon-([A-Za-z0-9][A-Za-z0-9._-]{0,63})\\.json")
private val VERSION_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
private val STORED_SHA = Regex("[a-f0-9]{64}")
private val SIGNER_SHA = Regex("[a-fA-F0-9]{64}")

/**
 * The public latest release of [repo]: no token, no Hermes. Tests move [apiBase], [repo] and the host rules; the app uses the defaults.
 * Every request and every redirect hop must stay on an allowed host over HTTPS.
 */
internal class GitHubReleases(
    http: OkHttpClient = OkHttpClient(),
    private val apiBase: String = "https://api.github.com",
    private val repo: String = "xploit9/beacon",
    private val userAgent: String = "Beacon-Android",
    private val assetHosts: Set<String> = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com"),
    private val secureOnly: Boolean = true,
) {
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    private fun permitted(url: HttpUrl, hosts: Set<String>) = (url.isHttps || !secureOnly) && url.host in hosts && url.username.isEmpty() && url.password.isEmpty()
    private fun verification(message: String) = UpdateException(UpdateException.Kind.Verification, message)
    private fun network(message: String, cause: Throwable? = null) = UpdateException(UpdateException.Kind.Network, message, cause)
    private fun signature(message: String) = UpdateException(UpdateException.Kind.Signature, message)
    /**
     * GitHub's own "not now" for an unauthenticated address (403, or 429 for its secondary limit) is not "no release" or "no
     * connection". Its two documented wait headers are read here, before the response is closed, so the screen can say when to come
     * back: `retry-after` counts the seconds to wait, and `x-ratelimit-reset` is the UTC epoch second the primary limit refills.
     * See https://docs.github.com/en/rest/using-the-rest-api/best-practices-for-using-the-rest-api
     */
    private fun refused(response: Response): UpdateException {
        if (response.code != 403 && response.code != 429) return network("GitHub answered ${response.code}")
        val now = System.currentTimeMillis()
        val retryAt = response.header("retry-after")?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.let { now + it * 1_000 }
            ?: response.header("x-ratelimit-reset")?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.let { it * 1_000 }?.takeIf { it > now }
        return UpdateException(UpdateException.Kind.Busy, "GitHub answered ${response.code}", retryAt = retryAt)
    }

    /** [etag] is the one stored from the last answer; GitHub replies 304 while nothing was published since. */
    suspend fun latest(etag: String?): LatestRelease {
        val api = "$apiBase/repos/$repo/releases/latest".toHttpUrl()
        val request = Request.Builder().url(api).header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", userAgent)
            .apply { if (!etag.isNullOrBlank()) header("If-None-Match", etag) }.build()
        val (code, answerEtag, body) = fetch(request, setOf(api.host)) { response ->
            when (response.code) {
                304, 404, 200 -> Triple(response.code, response.header("ETag"), if (response.code == 200) response.bounded(API_LIMIT) else ByteArray(0))
                else -> throw refused(response)
            }
        }
        return when (code) {
            304 -> LatestRelease.NotModified
            404 -> LatestRelease.Found(null, null)
            else -> LatestRelease.Found(try { release(JSONObject(String(body, Charsets.UTF_8))) } catch (error: JSONException) { throw verification("GitHub answered with an unreadable release") }, answerEtag)
        }
    }

    /**
     * The notes of stable releases between [installed] and [offered], newest first. This read is for the What's new card only: it
     * names each release's metadata asset but never downloads an APK, metadata file or signature, and no update decision reads it.
     */
    suspend fun skippedNotes(installed: String, offered: String): List<SkippedReleaseNotes> = skippedReleaseNotes(releaseList(), installed, offered)

    /** GitHub's published releases, one page (its own order). */
    private suspend fun releaseList(): JSONArray {
        val api = "$apiBase/repos/$repo/releases".toHttpUrl().newBuilder().addQueryParameter("per_page", "100").build()
        val request = Request.Builder().url(api).header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", userAgent).build()
        val body = fetch(request, setOf(api.host)) { response ->
            if (response.code != 200) throw refused(response)
            response.bounded(LIST_LIMIT)
        }
        return try { JSONArray(String(body, Charsets.UTF_8)) } catch (error: JSONException) {
            throw verification("GitHub answered with an unreadable release list")
        }
    }

    /**
     * 304: the newest stable release older than [installed], for Go back. Read exactly like an offer — its metadata, the signature over
     * it and the commit its tag names — so the ref it returns is one Beacon's own key named, never a tag, branch or commit from anyone
     * else. Null when GitHub lists none older than [installed]; a list it could not read is an [UpdateException], and Go back is not offered.
     */
    suspend fun previousCommit(installed: String): PublishedCommit? {
        if (!PLUGIN_VERSION_PATTERN.matches(installed)) return null
        for (older in completeReleases(releaseList()).filter { olderVersion(it.version, installed) }.sortedWith(newestFirst { it.version })) {
            // A row that is not a release the app could install on its own (no APK, no metadata, another key's signature) is passed over.
            val candidate = try { release(older.row) } catch (error: CancellationException) { throw error } catch (_: UpdateException) { null } ?: continue
            return PublishedCommit(candidate.name, candidate.commit)
        }
        return null
    }

    /**
     * The signed commit the latest complete release was built from, for the plugin install that pins it.
     * [expectedVersion] ties the commit to the release an update is for, so a release published meanwhile is never installed under the old one's name.
     */
    suspend fun latestCommit(expectedVersion: String? = null): PublishedCommit {
        val release = (latest(null) as? LatestRelease.Found)?.release ?: throw verification("GitHub has no complete Beacon release")
        if (expectedVersion != null && release.name != expectedVersion) throw verification("The latest release is not the one being installed")
        return PublishedCommit(release.name, release.commit)
    }

    /** The commit [tag] names, asked as a bare SHA and accepted only as exactly 40 lowercase hex digits. */
    private suspend fun commitOf(tag: String): String {
        val commits = "$apiBase/repos/$repo/commits".toHttpUrl().newBuilder().addPathSegment(tag).build()
        val ask = Request.Builder().url(commits).header("Accept", "application/vnd.github.sha").header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", userAgent).build()
        val sha = fetch(ask, setOf(commits.host)) { response ->
            if (response.code != 200) throw if (response.code == 404 || response.code == 422) verification("The release tag names no commit") else refused(response)
            String(response.bounded(COMMIT_LIMIT), Charsets.UTF_8).trim()
        }
        if (!COMMIT_SHA.matches(sha)) throw verification("GitHub answered with something that is not a commit")
        return sha
    }

    /**
     * GitHub's latest-release document as the owner's Hermes read and passed it on: read exactly like GitHub's own answer, so its
     * metadata and APK still come from GitHub's hosts and pass every check below. Null for a draft, a prerelease or no Beacon assets.
     */
    suspend fun relayed(json: JSONObject): Release? = release(json)

    /** The release this document describes, with the signed commit its metadata names: found here, once, so an Update or Repair tap needs no GitHub call of its own. */
    private suspend fun release(json: JSONObject): Release? {
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
        val assets = json.optJSONArray("assets")?.let { rows -> (0 until rows.length()).mapNotNull { rows.optJSONObject(it) } }.orEmpty()
            .filter { it.string("state", "uploaded") == "uploaded" }
        val metadataAssets = assets.filter { METADATA_NAME.matches(it.string("name")) }
        if (metadataAssets.isEmpty()) return null
        if (metadataAssets.size > 1) throw verification("The release has more than one metadata file")
        val metadataAsset = metadataAssets.single()
        val versionName = METADATA_NAME.matchEntire(metadataAsset.string("name"))!!.groupValues[1]
        val apk = assets.firstOrNull { it.string("name") == "Beacon-$versionName.apk" } ?: return null
        // 279: a release with no signature asset is refused before its metadata is downloaded, so an unsigned release costs one call.
        if (assets.none { it.string("name") == "${metadataAsset.string("name")}.sig" }) throw signature("This release isn't signed by Beacon's key.")
        val metadataBytes = fetch(Request.Builder().url(assetUrl(metadataAsset)).header("User-Agent", userAgent).build(), assetHosts) { response ->
            if (response.code != 200) throw network("GitHub answered ${response.code}")
            response.bounded(METADATA_LIMIT)
        }
        val metadata = try { JSONObject(String(metadataBytes, Charsets.UTF_8)) } catch (error: JSONException) { throw verification("The release metadata is unreadable") }
        checkMetadata(metadata, versionName, apk.optLong("size"))
        requireSigned(metadataBytes, metadataAsset.string("name"), assets)
        // One release is one version: its tag has to name that version, or the commit it names is not the plugin this release ships.
        val tag = json.string("tag_name")
        if (!TAG_NAME.matches(tag) || tag.removePrefix("v") != versionName) throw verification("The release tag does not match its version")
        // 279: the commit the tag names has to be the commit the key signed, so metadata edited after signing installs nothing.
        val commit = commitOf(tag)
        val named = metadata.optString("plugin_commit")
        if (named != commit) throw signature("This release isn't signed by Beacon's key.")
        val notes = json.string("body").replace("\r\n", "\n").take(NOTES_LIMIT).trim()
        return Release.from(metadata, assetUrl(apk).toString(), notes, json.string("published_at"), named)
    }

    /** 279: `Beacon-<version>.json.sig`, over exactly the bytes of `Beacon-<version>.json`, made by the pinned stable release key. */
    private suspend fun requireSigned(metadata: ByteArray, metadataName: String, assets: List<JSONObject>) {
        val signatures = assets.filter { it.string("name") == "$metadataName.sig" }
        if (signatures.size > 1) throw signature("This release is signed more than once")
        val bytes = fetch(Request.Builder().url(assetUrl(signatures.single())).header("User-Agent", userAgent).build(), assetHosts) { response ->
            if (response.code != 200) throw network("GitHub answered ${response.code}")
            response.bounded(ReleaseSignature.MAX_SIGNATURE_BYTES)
        }
        if (!ReleaseSignature.verify(metadata, bytes, ReleaseSigner.releaseKey())) throw signature("This release isn't signed by Beacon's key.")
    }

    private fun assetUrl(asset: JSONObject): HttpUrl =
        asset.string("browser_download_url").toHttpUrlOrNull()?.takeIf { permitted(it, assetHosts) } ?: throw verification("The release points to an address Beacon does not download from")

    /**
     * The rules for `Beacon-<version>.json` (written by tools/release-metadata.py), plus the API's asset size as a second witness.
     * One release is one version of the app and of the Hermes plugin, so a plugin version that differs from the app's is refused, and
     * the metadata has to name the plugin commit the signature covers.
     */
    private fun checkMetadata(metadata: JSONObject, versionName: String, apiSize: Long) {
        fun text(key: String) = metadata.opt(key) as? String ?: ""
        fun whole(key: String): Long? = (metadata.opt(key) as? Number)?.takeIf { it.toDouble() == it.toLong().toDouble() }?.toLong()
        val code = whole("version_code")
        val size = whole("size_bytes")
        val sound = VERSION_NAME.matches(versionName) && text("version_name") == versionName && text("artifact_filename") == "Beacon-$versionName.apk" &&
            text("package_name").isNotBlank() && code != null && code > 20 && size != null && size in 1..MAX_UPDATE_APK_BYTES && (apiSize <= 0 || apiSize == size) &&
            STORED_SHA.matches(text("sha256")) && SIGNER_SHA.matches(text("certificate_sha256")) && PLUGIN_VERSION_PATTERN.matches(text("plugin_version")) &&
            text("plugin_version") == versionName && COMMIT_SHA.matches(text("plugin_commit"))
        if (!sound) throw verification("The release metadata does not describe a Beacon update")
    }

    /**
     * Streams the APK into [part] and refuses anything that is not exactly the announced size and SHA-256.
     *
     * 226: the bytes already in [part] are kept. They are sent back as `Range: bytes=<kept>-`, and GitHub's `206 Partial Content`
     * continues from there; a `200` means GitHub ignored the range (or the kept bytes cannot be trusted), so the file restarts at
     * zero rather than being stitched together wrongly. One SHA-256 spans both parts: the kept bytes are hashed before the rest is
     * read, so the check still proves the whole file and not only its tail. Nothing is resumed for an empty or oversized part.
     */
    suspend fun download(release: Release, part: File, progress: (Long) -> Unit) {
        val url = release.url.toHttpUrlOrNull()?.takeIf { permitted(it, assetHosts) } ?: throw verification("The release points to an address Beacon does not download from")
        // A part that already holds every byte is not a resume point: asking from its end answers 416, so it starts again at zero.
        val kept = part.length().takeIf { it in 0 until release.size } ?: 0L
        val request = Request.Builder().url(url).header("User-Agent", userAgent)
            .apply { if (kept > 0) header("Range", "bytes=$kept-") }
            .build()
        fetch(request, assetHosts) { response ->
            when (response.code) {
                // The rest of the file, from the byte asked for.
                206 -> {
                    val start = response.header("Content-Range")?.substringAfter(' ', "").orEmpty().substringBefore('-').trim().toLongOrNull()
                    if (start != null && start != kept) throw verification("GitHub continued the update from the wrong byte")
                    receive(response, part, release, kept, progress)
                }
                // GitHub sent the whole file: the kept bytes are dropped rather than appended to.
                200 -> receive(response, part, release, 0L, progress)
                else -> throw refused(response)
            }
        }
    }

    /** Reads [response]'s body into [part] from byte [from], then checks the size and the hash of the whole file. */
    private fun receive(response: Response, part: File, release: Release, from: Long, progress: (Long) -> Unit) {
        val body = response.body ?: throw network("GitHub sent no data")
        val expected = release.size - from
        if (body.contentLength().let { it >= 0 && it != expected }) throw verification("The update is not the announced size")
        val digest = MessageDigest.getInstance("SHA-256")
        // The kept bytes go into the hash first, so one digest still covers the whole file.
        if (from > 0 && part.isFile) part.inputStream().use { copyInto(it, digest, from) }
        var total = from
        java.io.FileOutputStream(part, from > 0).use { out ->
            val buffer = ByteArray(64 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > release.size) throw verification("The update is larger than announced")
                    out.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    progress(total)
                }
            }
        }
        if (total != release.size || !digest.digest().joinToString("") { "%02x".format(it) }.equals(release.sha, true)) throw verification("Update checksum or size failed. The installed app is unchanged.")
    }

    /** Feeds exactly [count] bytes of [input] to [digest], so the hash covers the kept part before the rest is read. */
    private fun copyInto(input: java.io.InputStream, digest: MessageDigest, count: Long) {
        val buffer = ByteArray(64 * 1024)
        var left = count
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) throw verification("The kept part of the update is shorter than it says")
            digest.update(buffer, 0, read)
            left -= read
        }
    }

    /** Cancelling the coroutine cancels the in-flight call, so a stalled read ends at once. */
    private suspend fun <T> fetch(request: Request, hosts: Set<String>, read: (Response) -> T): T = coroutineScope {
        val active = AtomicReference<Call?>()
        val watcher = launch { try { awaitCancellation() } finally { active.get()?.cancel() } }
        try {
            withContext(Dispatchers.IO) {
                try { open(request, hosts, active).use(read) }
                catch (error: UpdateException) { throw error }
                catch (error: IOException) { throw network("Could not reach GitHub", error) }
            }
        } finally { watcher.cancel() }
    }

    private fun open(first: Request, hosts: Set<String>, active: AtomicReference<Call?>): Response {
        var request = first
        for (hop in 0..MAX_REDIRECTS) {
            if (!permitted(request.url, hosts)) throw verification("The download left the hosts Beacon trusts")
            val call = http.newCall(request)
            active.set(call)
            val response = call.execute()
            if (!response.isRedirect) return response
            val next = response.header("Location")?.let { response.request.url.resolve(it) }
            response.close()
            request = request.newBuilder().url(next ?: throw verification("GitHub sent an invalid redirect")).build()
        }
        throw network("Too many redirects")
    }

    private fun Response.bounded(limit: Int): ByteArray {
        val source = body ?: throw network("GitHub sent no data")
        if (source.contentLength() > limit) throw verification("GitHub answered with too much data")
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        source.byteStream().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (out.size() + count > limit) throw verification("GitHub answered with too much data")
                out.write(buffer, 0, count)
            }
        }
        return out.toByteArray()
    }
}

/** One published Beacon release in GitHub's list: the version its tag names, and the row itself. */
private data class ListedRelease(val version: String, val row: JSONObject)

/**
 * The rows of GitHub's release list that are stable, complete Beacon releases: no draft or prerelease, a tag that is exactly its
 * version, a version the plugin also reads, and the `Beacon-<version>.json` asset that marks a release published.
 */
private fun completeReleases(rows: JSONArray) = (0 until rows.length()).mapNotNull { index ->
    val row = rows.optJSONObject(index) ?: return@mapNotNull null
    if (row.optBoolean("draft") || row.optBoolean("prerelease")) return@mapNotNull null
    val tag = row.opt("tag_name") as? String ?: return@mapNotNull null
    val version = tag.removePrefix("v")
    if (!TAG_NAME.matches(tag) || tag != version && tag != "v$version" || !PLUGIN_VERSION_PATTERN.matches(version)) return@mapNotNull null
    val assets = row.optJSONArray("assets") ?: return@mapNotNull null
    if ((0 until assets.length()).none { assets.optJSONObject(it)?.optString("name") == "Beacon-$version.json" }) return@mapNotNull null
    ListedRelease(version, row)
}

/** Newest version first; two versions that read equal keep the order GitHub gave them. */
private fun <T> newestFirst(version: (T) -> String) = Comparator<T> { left, right ->
    when {
        olderVersion(version(left), version(right)) -> 1
        olderVersion(version(right), version(left)) -> -1
        else -> 0
    }
}

/** The stable releases after [installed] and before [offered], from GitHub's release-list document alone. */
internal fun skippedReleaseNotes(rows: JSONArray, installed: String, offered: String): List<SkippedReleaseNotes> {
    if (!PLUGIN_VERSION_PATTERN.matches(installed) || !PLUGIN_VERSION_PATTERN.matches(offered) || !olderVersion(installed, offered)) return emptyList()
    return completeReleases(rows)
        .filter { olderVersion(installed, it.version) && olderVersion(it.version, offered) }
        .map { SkippedReleaseNotes(it.version, (it.row.opt("body") as? String).orEmpty().replace("\r\n", "\n").take(NOTES_LIMIT).trim()) }
        .sortedWith(newestFirst { it.version })
}

/** A history failure never blocks the update or replaces the offered release's own notes. */
internal suspend fun releaseHistoryOrEmpty(read: suspend () -> List<SkippedReleaseNotes>): List<SkippedReleaseNotes> = try {
    read()
} catch (error: kotlinx.coroutines.CancellationException) {
    throw error
} catch (_: Exception) {
    emptyList()
}
