package dev.hermes.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress

/** The tailnet host is resolved once per [HermesDns] TTL, and a failed lookup is retried. */
class HermesDnsTest {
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
}
