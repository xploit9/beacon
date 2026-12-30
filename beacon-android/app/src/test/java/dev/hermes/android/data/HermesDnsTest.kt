package dev.hermes.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress

/** The tailnet host is resolved once per [HermesDns] TTL, a failed lookup is retried, and a tailnet name never resolves off the tailnet. */
class HermesDnsTest {
    private val ORIGIN = "https://hermes.tail1234.ts.net"
    private val loopback: InetAddress = InetAddress.getLoopbackAddress()

    @Test fun oneAnswerServesTheWholeTtlThenExpires() {
        var now = 0L
        var lookups = 0
        val dns = HermesDns(ttlMs = 100, now = { now }, resolve = { lookups++; listOf(loopback) })
        val first = dns.lookup("hermes.example")
        assertSame("the same answer is reused inside the TTL", first, dns.lookup("hermes.example"))
        assertEquals(1, lookups)
        now = 101
        dns.lookup("hermes.example")
        assertEquals("the TTL expired: one fresh lookup", 2, lookups)
    }

    @Test fun aFailedLookupIsNotCached() {
        var attempts = 0
        val dns = HermesDns(now = { 0L }, resolve = {
            attempts++
            if (attempts == 1) throw java.net.UnknownHostException("Synthetic lookup failure")
            listOf(loopback)
        })
        try { dns.lookup("hermes.example"); fail("the first lookup must fail") } catch (_: java.net.UnknownHostException) { }
        assertEquals(listOf(loopback), dns.lookup("hermes.example"))
        assertEquals(2, attempts)
    }

    /** 473: the owner's MagicDNS name failed at 17:06, 17:28 and 17:38; the tailnet address Hermes last answered with still reaches it. */
    @Test fun aLookupThatCannotResolveFallsBackToTheRememberedTailnetAddress() {
        val tailnetV4 = InetAddress.getByName("100.101.102.103")
        val memory = HermesDnsMemory()
        HermesDns(now = { 0L }, resolve = { listOf(tailnetV4) }, memory = memory).lookup("hermes.tail1234.ts.net")
        var failing = true
        var attempts = 0
        val dns = HermesDns(now = { 0L }, resolve = {
            attempts++
            if (failing) throw java.net.UnknownHostException("private dns") else listOf(tailnetV4)
        }, memory = memory)
        assertEquals("the remembered address answers a failed lookup", listOf(tailnetV4), dns.lookup("hermes.tail1234.ts.net"))
        failing = false
        assertEquals("a working resolver is used again at once", listOf(tailnetV4), dns.lookup("hermes.tail1234.ts.net"))
        assertEquals(2, attempts)
    }

    /** 473 (S1): a tailnet address cannot be reached with Tailscale off, so the memory stays out of it and the lookup fails at once. */
    @Test fun theRememberedAddressIsNotUsedWhileTheVpnIsOff() {
        val tailnetV4 = InetAddress.getByName("100.101.102.103")
        val memory = HermesDnsMemory()
        memory.remember("hermes.tail1234.ts.net", listOf(tailnetV4))
        var vpn = false
        val dns = HermesDns(now = { 0L }, resolve = { throw java.net.UnknownHostException("private dns") }, memory = memory)
        dns.vpnUp = { vpn }
        val off = runCatching { dns.lookup("hermes.tail1234.ts.net") }.exceptionOrNull()
        assertTrue("with Tailscale off the lookup fails instead of waiting out a connect: $off", off is java.net.UnknownHostException)
        vpn = true
        assertEquals("Tailscale back on: the remembered address answers again", listOf(tailnetV4), dns.lookup("hermes.tail1234.ts.net"))
    }

    /**
     * 473 (S6): a real client with a failing resolver and the remembered address: OkHttp opens the socket to the tailnet address instead
     * of failing the lookup. The socket factory only redirects the connect to a socket that refuses, because no test machine holds a
     * 100.x address; the address the client asked for is what the test reads.
     */
    @Test(timeout = 30_000) fun aRealClientOpensTheSocketToTheRememberedAddressWhenTheLookupFails() {
        val tailnetV4 = InetAddress.getByName("100.101.102.103")
        val memory = HermesDnsMemory()
        memory.remember("hermes.tail1234.ts.net", listOf(tailnetV4))
        val dns = HermesDns(now = { 0L }, resolve = { throw java.net.UnknownHostException("private dns") }, memory = memory)
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = okhttp3.OkHttpClient.Builder().dns(dns).socketFactory(RefusingSocketFactory(asked)).retryOnConnectionFailure(false).build()
        val request = okhttp3.Request.Builder().url("$ORIGIN/api/session").build()
        val failure = runCatching { client.newCall(request).execute().use { it.code } }.exceptionOrNull()
        assertTrue("the client connected to the remembered address, not to a failed lookup: $failure", failure is java.net.ConnectException)
        assertEquals(listOf("100.101.102.103"), asked)
        client.dispatcher.executorService.shutdown()
    }


    /** Records the address the client asked for, then refuses: no test machine holds a 100.x address to connect to. */
    private class RefusingSocketFactory(private val asked: MutableList<String>) : javax.net.SocketFactory() {
        override fun createSocket(): java.net.Socket = refused()
        override fun createSocket(host: String, port: Int): java.net.Socket = refused()
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): java.net.Socket = refused()
        override fun createSocket(host: InetAddress, port: Int): java.net.Socket = refused()
        override fun createSocket(address: InetAddress, port: Int, localHost: InetAddress, localPort: Int): java.net.Socket = refused()
        private fun refused() = object : java.net.Socket() {
            override fun connect(endpoint: java.net.SocketAddress, timeout: Int) {
                asked += (endpoint as java.net.InetSocketAddress).address.hostAddress.orEmpty()
                throw java.net.ConnectException("redirected")
            }
        }
    }

    /** 267 with 473: an address off the tailnet is never kept, so the fallback can never carry the sign-in over the internet. */
    @Test fun aPublicAnswerIsNeverRemembered() {
        val publicV4 = InetAddress.getByName("203.0.113.9")
        val memory = HermesDnsMemory()
        val first = HermesDns(now = { 0L }, resolve = { listOf(publicV4) }, memory = memory)
        val refused = runCatching { first.lookup("hermes.tail1234.ts.net") }.exceptionOrNull()
        assertTrue("a public answer is dropped: $refused", refused is java.net.UnknownHostException)
        memory.remember("hermes.tail1234.ts.net", listOf(publicV4))
        assertEquals("offered a public address, the memory keeps nothing", emptyList<InetAddress>(), memory.addresses("hermes.tail1234.ts.net"))
        val failing = HermesDns(now = { 0L }, resolve = { throw java.net.UnknownHostException("private dns") }, memory = memory)
        val nothing = runCatching { failing.lookup("hermes.tail1234.ts.net") }.exceptionOrNull()
        assertTrue("with nothing tailnet-shaped to fall back to, the lookup still fails: $nothing", nothing is java.net.UnknownHostException)
    }

    /** 473: the addresses are kept in a file, so a cold start while nothing resolves still reaches Hermes. */
    @Test fun theRememberedAddressSurvivesARestart() {
        val file = File.createTempFile("hermes-dns", ".json").apply { deleteOnExit() }
        val tailnetV4 = InetAddress.getByName("100.101.102.103")
        val tailnetV6 = InetAddress.getByName("fd7a:115c:a1e0::42")
        HermesDnsMemory().apply { attach(file) }.remember("hermes.tail1234.ts.net", listOf(tailnetV4, tailnetV6))
        val cold = HermesDnsMemory().apply { attach(file) }
        assertEquals(listOf(tailnetV4, tailnetV6), cold.addresses("hermes.tail1234.ts.net"))
        val dns = HermesDns(now = { 0L }, resolve = { throw java.net.UnknownHostException("private dns") }, memory = cold)
        assertEquals("a cold start in the bad state reaches the tailnet", listOf(tailnetV4, tailnetV6), dns.lookup("hermes.tail1234.ts.net"))
    }

    /** 473 with 267: the sign-in client asks for the same name on its own, and that must not cost the main client its address. */
    @Test fun everyClientSharesWhatANameLastAnswered() {
        val tailnetV4 = InetAddress.getByName("100.101.102.103")
        val otherV4 = InetAddress.getByName("100.64.0.9")
        val memory = HermesDnsMemory()
        HermesDns(now = { 0L }, resolve = { listOf(tailnetV4) }, memory = memory).lookup("hermes.tail1234.ts.net")
        val signIn = HermesDns(now = { 0L }, resolve = { throw java.net.UnknownHostException("private dns") }, memory = memory)
        assertEquals("the sign-in client is answered too", listOf(tailnetV4), signIn.lookup("hermes.tail1234.ts.net"))
        assertTrue("another name gets nothing", runCatching { signIn.lookup("other.tail9999.ts.net") }.exceptionOrNull() is java.net.UnknownHostException)
        memory.remember("other.tail9999.ts.net", listOf(otherV4))
        assertEquals("a second Hermes keeps the first one's address", listOf(tailnetV4), signIn.lookup("hermes.tail1234.ts.net"))
        assertEquals(listOf(otherV4), signIn.lookup("other.tail9999.ts.net"))
    }

    /** 473: the memory answers with an address, never with a name: OkHttp's own hostname check on the URL's host stays in force. */
    @Test fun theClientNeverRelaxesTheHostnameCheck() {
        val source = listOf(File("src/main/java/dev/hermes/android/data/BeaconClient.kt"),
            File("app/src/main/java/dev/hermes/android/data/BeaconClient.kt"),
            File("beacon-android/app/src/main/java/dev/hermes/android/data/BeaconClient.kt")).first { it.isFile }.readText()
        assertFalse("a verifier override would stop the name check", source.contains("hostnameVerifier("))
        assertFalse("a socket factory override would stop the name check", source.contains("sslSocketFactory("))
        assertTrue("the remembered addresses reach the client's own DNS", source.contains("dns(HERMES_DNS)"))
    }


    /** 267: a `*.ts.net` name answers with Tailscale's own ranges and drops whatever the public internet answered with. */
    @Test fun aTailnetNameKeepsOnlyTailscaleAnswers() {
        val publicV4 = InetAddress.getByName("203.0.113.9")
        val tailnetV4 = InetAddress.getByName("100.101.102.103")
        val tailnetV6 = InetAddress.getByName("fd7a:115c:a1e0::42")
        val publicV6 = InetAddress.getByName("2001:db8::9")
        val dns = HermesDns(now = { 0L }, resolve = { listOf(publicV4, tailnetV4, publicV6, tailnetV6) })
        assertEquals("only Tailscale's own answers reach the socket", listOf(tailnetV4, tailnetV6), dns.lookup("hermes.tail1234.ts.net"))
        assertEquals("a name that is not a tailnet name keeps every answer", listOf(publicV4, tailnetV4, publicV6, tailnetV6),
            dns.lookup("hermes.example"))
    }

    /** 267: off the tailnet there is nothing to connect to, so the lookup fails with the thing to turn on, and it is not cached. */
    @Test fun aTailnetNameResolvedOffTheTailnetSaysTurnOnTailscale() {
        var attempts = 0
        val tailnetV4 = InetAddress.getByName("100.101.102.103")
        val dns = HermesDns(now = { 0L }, resolve = {
            attempts++
            if (attempts == 1) listOf(InetAddress.getByName("203.0.113.9")) else listOf(tailnetV4)
        })
        val failure = runCatching { dns.lookup("hermes.tail1234.ts.net") }.exceptionOrNull()
        assertTrue("a public answer must not be used: $failure", failure is java.net.UnknownHostException)
        assertEquals("Turn on Tailscale to reach hermes.tail1234.ts.net", failure?.message)
        assertEquals("a failed answer is not cached", listOf(tailnetV4), dns.lookup("hermes.tail1234.ts.net"))
        assertEquals(2, attempts)
    }
}
