package dev.hermes.android.data

import dev.hermes.android.core.NativeReference
import kotlinx.coroutines.*
import okhttp3.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** The file is a video or a recording, which plays as it is read. */
internal class ExternalVideoPreviewRequired(val mime: String) : IllegalStateException()

data class NativeMediaBytes(val bytes: ByteArray, val mime: String = "")
/** This client has no owner cookies, CSRF, profile headers, authentication or HTTP cache; the preview keeps a fetched file in the app's scoped in-memory MediaCache instead. */
internal fun isPublicExternalMediaAddress(address: InetAddress): Boolean {
    if (address is Inet6Address) {
        val bytes = address.address
        if (bytes.take(10).all { it == 0.toByte() } && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()) {
            return isPublicExternalMediaAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
        }
        if (bytes[0] == 0.toByte() && bytes[1] == 0x64.toByte() && bytes[2] == 0xff.toByte() && bytes[3] == 0x9b.toByte() && bytes.sliceArray(4..11).all { it == 0.toByte() }) {
            return isPublicExternalMediaAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
        }
        if ((bytes[0].toInt() and 0xfe) == 0xfc) return false
    }
    val ipv4 = address.address
    if (ipv4.size == 4 && ipv4[0] == 100.toByte() && (ipv4[1].toInt() and 0xff) in 64..127) return false
    return !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isLinkLocalAddress &&
        !address.isSiteLocalAddress && !address.isMulticastAddress
}

private val ipv4Literal = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
private fun requirePublicExternalMediaHost(url: HttpUrl) {
    val host = url.host
    if (':' in host || ipv4Literal.matches(host)) {
        require(isPublicExternalMediaAddress(InetAddress.getByName(host))) { "External previews cannot use private IP addresses" }
    }
}

internal fun externalMediaDns(system: Dns = Dns.SYSTEM): Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        system.lookup(hostname).filter(::isPublicExternalMediaAddress).ifEmpty {
            throw UnknownHostException("No public address for $hostname")
        }
}

private val externalMediaHttp = OkHttpClient.Builder().dns(externalMediaDns()).cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).followRedirects(false).followSslRedirects(false).connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
private val externalVideoHttp = externalMediaHttp.newBuilder().callTimeout(0, TimeUnit.SECONDS).build()

internal fun externalMediaRequest(url: HttpUrl): Request {
    require(url.scheme == "https" && url.username.isBlank() && url.password.isBlank()) { "External previews require credential-free HTTPS" }
    requirePublicExternalMediaHost(url)
    return Request.Builder().url(url).header("Accept", "image/*, audio/*, video/*, application/pdf").build()
}

internal fun externalVideoCall(url: HttpUrl, method: String, range: String?): Call =
    externalVideoHttp.newCall(externalMediaRequest(url).newBuilder().method(method, null)
        .header("Accept-Encoding", "identity").apply { range?.let { header("Range", it) } }.build())
suspend fun externalMediaBytes(reference: NativeReference.ExternalMedia): NativeMediaBytes {
    val output = ByteArrayOutputStream()
    val mime = copyExternalMedia(reference, output, 32L shl 20)
    return NativeMediaBytes(output.toByteArray(), mime)
}

internal suspend fun copyExternalMediaTo(reference: NativeReference.ExternalMedia, file: File, limit: Long) =
    withContext(Dispatchers.IO) { file.outputStream().use { copyExternalMedia(reference, it, limit, video = true) } }

private suspend fun copyExternalMedia(
    reference: NativeReference.ExternalMedia, output: OutputStream, limit: Long, video: Boolean = false,
): String = withContext(Dispatchers.IO) {
    var url = reference.url
    repeat(4) { redirect ->
        val request = externalMediaRequest(url)
        val call = (if (video) externalVideoHttp else externalMediaHttp).newCall(request)
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
        try { call.execute().use { response ->
            if (response.code in setOf(301, 302, 303, 307, 308)) { require(redirect < 3) { "External preview redirected too many times" }; url = url.resolve(response.header("Location").orEmpty()) ?: error("External preview redirect is invalid") }
            else {
                require(response.isSuccessful) { "External preview failed (${response.code})" }
                return@withContext copyExternalMediaBody(response.body ?: error("External preview is empty"), output, limit, video)
            }
        } } finally { cancellation.cancel() }
    }
    error("External preview redirect could not resolve")
}

internal suspend fun copyExternalMediaBody(body: ResponseBody, output: OutputStream, limit: Long, video: Boolean): String {
    val mime = body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty()
    if (!video && (mime.startsWith("video/") || mime.startsWith("audio/"))) throw ExternalVideoPreviewRequired(mime)
    val binary = mime == "application/octet-stream" || mime.isBlank()
    require(binary || mime.startsWith("video/") || mime.startsWith("audio/") || !video &&
        (mime.startsWith("image/") || mime == "application/pdf")) {
        "External response is not a supported media type"
    }
    val length = body.contentLength()
    require(length <= limit) { "External media exceeds its preview limit" }
    copyDownload(body.byteStream(), output, limit)
    return mime
}
