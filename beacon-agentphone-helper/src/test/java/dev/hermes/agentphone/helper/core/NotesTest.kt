package dev.hermes.agentphone.helper.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Codes and links from notifications against L9's vectors (gate B8's look-alikes included). */
class NotesTest {
    private val n = Fixtures.notifications
    private val now = n["now_ms"] as Long
    private val senders = Senders.of(n["senders"] as Map<*, *>)
    private val at = String(charArrayOf('@'))

    @Suppress("UNCHECKED_CAST")
    private fun cases(kind: String) = n[kind] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun notes(case: Map<String, Any?>) = (case["notes"] as List<Map<String, Any?>>).map {
        Note(it["package"] as String, it["posted_ms"] as Long,
            (it["title"] as String).replace("{at}", at), (it["text"] as String).replace("{at}", at))
    }

    @Test
    fun codes() {
        val names = cases("codes").map { it["name"] as String }
        for (case in cases("codes")) {
            assertEquals(case["name"] as String, case["code"], Notes.code(notes(case), senders, now, case["max_age_ms"] as Long))
        }
        for (needed in listOf("another app", "longer domain", "look-alike", "Cyrillic", "not in mail_packages", "first address")) {
            assertTrue(needed, names.any { needed in it })
        }
    }

    @Test
    fun codesPreferTheNearbyRun() {
        val site = Senders(listOf("p"), emptyList(), emptyList())
        fun code(text: String) = Notes.code(listOf(Note("p", now, "", text)), site, now, 1000)
        assertEquals("118822", code("Sign-in on 12/27/2026. Your code is 118822"))
        assertEquals("118822", code("OTP for AED 1250.00 on card ending 4242 is 118822"))
        assertEquals("118822", code("118822 is your Amazon OTP"))
        assertEquals("118822", code("Your code: 118822. Valid until 15:30"))
        assertEquals("118822", code("رمز التحقق هو 118822"))
        assertEquals("118822", code("OTP for AED 1,250.00 on card ending 4242 is 118822"))
        assertEquals("2026", code("Your code is 2026"))
        assertEquals("118822", code("code is: '118822'"))
        assertEquals("118822", Notes.firstCode("رمز هو 118822"))
        assertEquals("4821", Notes.firstCode("on 12/27/2026 at 15:30 for AED 1,250.00, ref 4821"))
        assertEquals("2026", Notes.firstCode("Your 2026 code"))
        assertEquals("123456", code("رمز التحقق هو ١٢٣٤٥٦"))
        assertEquals("123456", code("رمز التحقق هو ۱۲۳۴۵۶"))
        assertEquals("123456", code("123 456 is your Instagram code"))
        assertEquals("482913", code("Your WhatsApp code is 482-913"))
        assertNull(code("971 555 000 123 is your verification code"))
        assertNull(code("Your WhatsApp code is 123-456-7890"))
        assertNull(code("Your verification code has expired. Order 123-456."))
        assertNull(code("Sign-in on 12/27/2026 at 15:30, AED 1,250.00. Your verification code has expired."))
        assertEquals("123456", code("رمز التحقق هو ١٢٣ ٤٥٦"))
        assertEquals("123456", code("رمز التحقق الخاص بك هو 123 456"))
        assertEquals("123456", code("رمز واتساب الخاص بك: 123-456"))
        assertEquals("123456", code("رمز التحقق هو \u200E١٢٣ ٤٥٦\u200F"))
        assertEquals("123456", code("رمز واتساب الخاص بك: \u2066123-456\u2069"))
        assertNull(code("Your verification code has expired. Sign-in on 12\u200E/27/2026"))
        assertEquals("123456", code("Login code for Telegram: 123-456"))
        assertEquals("123456", code("Your code for WhatsApp is 123 456"))
        assertNull(code("Your verification code has expired. Order: 123-456"))
        assertNull(code("code for order 123 456"))
        assertNull(code("رمز ... 971 555 000 123"))
        assertNull(code("123-456-7890"))
        assertNull(code("Your code is 123-456-7890"))
    }

    @Test
    fun links() {
        for (case in cases("links")) {
            val url = Notes.link(notes(case), senders, now, case["max_age_ms"] as Long)
            val got = if (url == null) mapOf("found" to false) else mapOf("found" to true, "url" to url)
            assertEquals(case["name"] as String, case["result"], got)
        }
    }

    @Test
    fun aLinkABrowserMightReadDifferentlyIsNeverHandedOver() {
        val site = listOf("kanto.example")
        for (url in listOf(
            "https://evil.example\\${at}kanto.example/x",
            "https://kanto.example${at}evil.example/x",
            "https://kanto.example:x/x",
            "https://kanto.example./x",
            "https://kаnto.example/x",
        )) {
            val host = Notes.hostOf(url)
            assertTrue(url, host == null || !Notes.hostOk(host, site))
        }
        assertEquals("kanto.example", Notes.hostOf("https://kanto.example:443/magic?t=abc"))
        assertEquals("a.kanto.example", Notes.hostOf("https://A.Kanto.Example#x"))
        val mail = Senders(listOf("p"), site, emptyList())
        val long = "https://kanto.example/" + "x".repeat(2030)
        assertNull(Notes.link(listOf(Note("p", now, "", "Sign in: $long")), mail, now, 1000))
        assertEquals("https://kanto.example/b", Notes.link(listOf(Note("p", now, "", "$long or https://kanto.example/b")), mail, now, 1000))
    }

    @Test
    fun firstCodeCountsUnicodeDigitsAndReturnsAscii() {
        assertEquals("1234", Notes.firstCode("abc 12 1234"))
        assertEquals("123456", Notes.firstCode("١٢٣٤٥٦ 123"))
        assertEquals("44567", Notes.firstCode("x٤4567"))
    }

    @Test
    fun theStoreKeepsTwentyForTenMinutes() {
        var clock = 1_000_000L
        val store = Notes { clock }
        repeat(25) { store.add(Note("p$it", clock, "t", "x")) }
        assertEquals(20, store.snapshot().size)
        assertEquals("p5", store.snapshot().first().pkg)
        clock += 600_001
        assertEquals(0, store.snapshot().size)
    }
}
