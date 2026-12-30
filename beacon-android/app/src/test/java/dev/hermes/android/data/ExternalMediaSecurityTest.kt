package dev.hermes.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

class ExternalMediaSecurityTest {
    @Test fun videoResponsesStreamOnlySupportedTypesAndRespectBothLimits() {
        val data = ByteArray(64 * 1024) { 0x41 }
        for (mime in listOf("video/mp4", "application/octet-stream")) {
            val output = ByteArrayOutputStream()
            runBlocking {
                assertEquals(mime, copyExternalMediaBody(data.toResponseBody(mime.toMediaType()), output,
                    data.size.toLong(), video = true))
            }
            assertTrue(data.contentEquals(output.toByteArray()))
        }
        val output = ByteArrayOutputStream()
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { copyExternalMediaBody(data.toResponseBody("image/png".toMediaType()), output, data.size.toLong(), video = true) }
        }
        assertThrows(ExternalVideoPreviewRequired::class.java) {
            runBlocking { copyExternalMediaBody(data.toResponseBody("video/mp4".toMediaType()), output, data.size.toLong(), video = false) }
        }
        val limit = 32L * 1024
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { copyExternalMediaBody(data.toResponseBody("video/mp4".toMediaType()), output, limit, video = true) }
        }
        assertEquals(0, output.size())
        val unannounced = object : ResponseBody() {
            override fun contentType() = "video/mp4".toMediaType()
            override fun contentLength() = -1L
            override fun source() = Buffer().write(data)
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { copyExternalMediaBody(unannounced, output, limit, video = true) }
        }
        assertEquals(limit, output.size().toLong())
    }

    @Test fun aRecordingBehindALinkPlaysAsItIsReadAndIsStillSavedWhole() {
        val data = ByteArray(64 * 1024) { 0x41 }
        val read = ByteArrayOutputStream()
        val answered = assertThrows(ExternalVideoPreviewRequired::class.java) {
            runBlocking { copyExternalMediaBody(data.toResponseBody("audio/mpeg".toMediaType()), read, data.size.toLong(), video = false) }
        }
        assertEquals("audio/mpeg", answered.mime)
        assertEquals("nothing of it is loaded for the preview", 0, read.size())
        val saved = ByteArrayOutputStream()
        runBlocking { copyExternalMediaBody(data.toResponseBody("audio/mpeg".toMediaType()), saved, data.size.toLong(), video = true) }
        assertTrue(data.contentEquals(saved.toByteArray()))
    }

    private fun address(value: String) = InetAddress.getByName(value)
    private fun mappedIpv4(value: String): InetAddress {
        val bytes = ByteArray(16).apply {
            this[10] = 0xff.toByte()
            this[11] = 0xff.toByte()
            address(value).address.copyInto(this, 12)
        }
        return Inet6Address.getByAddress(null, bytes, null)
    }

    @Test fun rejectsNonPublicAddressClassesIncludingMappedIpv6CgnatAndNat64() {
        listOf(
            "127.0.0.1", "::1", "10.0.0.1", "172.16.0.1", "192.168.1.1",
            "169.254.1.1", "fe80::1", "224.0.0.1", "ff02::1", "0.0.0.0",
            "::", "fc00::1", "fd00::1", "100.64.0.0", "100.100.100.100", "100.127.255.255",
            "64:ff9b::10.0.0.1", "64:ff9b::192.168.1.1", "64:ff9b::100.100.100.100",
        ).forEach { value -> assertFalse("$value must not be fetched", isPublicExternalMediaAddress(address(value))) }
        listOf("127.0.0.1", "192.168.1.1").forEach { value ->
            val mapped = mappedIpv4(value)
            assertTrue(mapped is Inet6Address)
            assertFalse("IPv4-mapped $value must not be fetched", isPublicExternalMediaAddress(mapped))
        }

        listOf("8.8.8.8", "2606:4700:4700::1111", "100.63.255.255", "100.128.0.0", "64:ff9b::8.8.8.8").forEach { value ->
            assertTrue("$value is a public address", isPublicExternalMediaAddress(address(value)))
        }
    }

    @Test fun rejectsPrivateIpLiteralUrlsAndRedirectTargets() {
        listOf("https://192.168.1.1/image.png", "https://[::1]/image.png").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) {
                externalMediaRequest(value.toHttpUrl())
            }
        }

        val redirect = "https://images.example/image.png".toHttpUrl()
            .resolve("https://192.168.1.1/private.png")!!
        assertThrows(IllegalArgumentException::class.java) {
            externalMediaRequest(redirect)
        }
    }

    @Test fun dnsDropsUnsafeAnswersAndFailsClosedWhenNoPublicAddressRemains() {
        val mixed = externalMediaDns(fixedDns(address("192.168.1.1"), address("8.8.8.8")))
        assertEquals(listOf(address("8.8.8.8")), mixed.lookup("media.example"))

        val privateOnly = externalMediaDns(fixedDns(address("127.0.0.1"), address("::1")))
        assertThrows(UnknownHostException::class.java) { privateOnly.lookup("media.example") }
    }
}

private fun fixedDns(vararg answers: java.net.InetAddress) = object : Dns {
    override fun lookup(hostname: String): List<java.net.InetAddress> = answers.toList()
}
