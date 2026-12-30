package dev.hermes.android.ui

import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.parseServerStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rows 380, 381, 382, 386 and 390 (round 3, alive-settings S3): the health page's vital signs, the platform chips, the
 * active-chat presence, the hub's small live states and the connection line. Every figure below is read from a status
 * payload shaped exactly as Hermes writes it (hermes_cli/web_routers/status.py:671-679); nothing here is a default the
 * phone makes up.
 *
 * The last five cases answer Root's re-review of 75bd7889: a stamp from the host's clock ahead of this phone's, the beat line a
 * rebind used to take away, the Memory ring moving to the row that opens the page, one relative-time helper instead of two, and
 * the plural forms "N chats working" was missing.
 */
class AliveSettingsS3bTest {
    private val now = 1_795_000_000_000L

    private fun stamp(millis: Long) = java.time.Instant.ofEpochMilli(millis).toString()

    /**
     * Hermes' own status answer. A field it did not send is JSON null here, which is how the real route writes an absent
     * `gateway_updated_at` or an absent stale figure.
     */
    private fun status(beat: String? = stamp(now - 4_000), stale: Int? = null, release: String = "2026.9.24", agents: Int? = 2, platforms: String = ""): JSONObject =
        JSONObject().put("overall", "ok").put("version", "0.9.4").put("gateway_state", "running")
            .put("gateway_updated_at", beat ?: JSONObject.NULL)
            .put("gateway_heartbeat_stale_s", stale ?: JSONObject.NULL)
            .put("release_date", release)
            .put("active_agents", agents ?: JSONObject.NULL)
            .put("gateway_platforms", if (platforms.isBlank()) JSONObject() else JSONObject(platforms))

    // --- 380 ---

    /** The three fields Hermes sends and the phone threw away now parse, and an answer without them stays unknown. */
    @Test fun theHealthPageReadsHermesOwnBeatAndRelease() {
        val read = parseServerStatus(status())
        assertEquals(stamp(now - 4_000), read.beatAt)
        assertEquals(-1, read.beatStale)
        assertEquals("2026.9.24", read.releaseAt)
        assertEquals(2, read.activeAgents)
        assertTrue("a beat read on this visit may be aged here", read.beatLive)
        assertEquals(4L, serverBeatAge(read, now))
        assertEquals(0.97f, serverBeatRing(serverBeatAge(read, now), false), 0.02f)
        assertEquals("Beat {0} ago", serverBeatKey(4L, false))

        val silent = parseServerStatus(JSONObject().put("overall", "ok").put("version", "0.9.4"))
        assertEquals("", silent.beatAt)
        assertEquals(-1, silent.beatStale)
        assertEquals(0, silent.activeAgents)
        assertNull("an absent stamp is not a fresh beat", serverBeatAge(silent, now))
        assertEquals("No beat yet", serverBeatKey(null, false))
        assertEquals(0f, serverBeatRing(null, false))
    }

    /** A stale beat turns a healthy Hermes' pill to Attention, and Hermes' own stale figure wins over the phone's clock. */
    @Test fun aStaleBeatTurnsThePillToAttention() {
        val staleByHermes = parseServerStatus(status(beat = stamp(now - 300_000), stale = 300))
        val age = serverBeatAge(staleByHermes, now)
        assertEquals(300L, age)
        assertTrue(serverBeatStale(staleByHermes))
        assertEquals(SettingsStatus.Attention, serverHealthVerdict("ok", false, true))
        assertEquals(SettingsStatus.Ok, serverHealthVerdict("ok", false, false))
        assertEquals("Beat {0} ago · stale", serverBeatKey(age, true))
        assertEquals(0f, serverBeatRing(age, true))

        // Hermes sets that figure exactly when its own 120 s TTL passed while the record still claimed a running gateway
        // (web_routers/status.py:415, gateway/status.py:1188-1204), so a stamp it did not flag is a stamp and not a verdict:
        // the phone recomputing the TTL would age a cached stamp into a false amber minutes later.
        val old = parseServerStatus(status(beat = stamp(now - 400_000)))
        assertTrue("an unflagged stamp is not a stale verdict", !serverBeatStale(old))
        assertEquals("and its age is still read, to say how old it is", 400L, serverBeatAge(old, now))
        val fresh = parseServerStatus(status(beat = stamp(now - 30_000)))
        assertTrue("under the stale line is not stale", !serverBeatStale(fresh))
        assertEquals(0.75f, serverBeatRing(30L, false), 0.01f)
    }

    /**
     * A page opened from the phone's cache must not flash "needs attention" at a healthy Hermes: the 10 minutes since the last
     * visit are not a stale beat, so only Hermes' own stale word may age a stamp the phone did not read on this visit.
     */
    @Test fun aCachedBeatIsNotAgedByThePhoneClock() {
        val cached = parseServerStatus(status(beat = stamp(now - 600_000)), live = false)
        assertTrue("a cached stamp is not a fresh read", !cached.beatLive)
        assertNull("the phone's clock may not age it", serverBeatAge(cached, now))
        assertTrue("and it is not stale", !serverBeatStale(cached))
        assertEquals(SettingsStatus.Ok, serverHealthVerdict(cached.overall, false, serverBeatStale(cached)))
        // Hermes' own stale figure still decides, cache or not: that is the case it reports and the phone must not recompute.
        val flagged = parseServerStatus(status(stale = 640), live = false)
        assertEquals(640L, serverBeatAge(flagged, now))
        assertTrue(serverBeatStale(flagged))
        assertEquals(SettingsStatus.Attention, serverHealthVerdict(flagged.overall, false, serverBeatStale(flagged)))
    }

    /**
     * Root's review 9: a beat read on an earlier visit must not age into a false amber in a live process. The owner opens
     * Health, spends fifteen minutes in chat, then returns to the hub, which ages the stamp against its own clock; nothing
     * ends the visit, so the phone stops deciding staleness at all and Hermes' own figure is the only word.
     */
    @Test fun aBeatFromAnEarlierVisitNeverTurnsTheServerAmber() {
        val read = parseServerStatus(status(beat = stamp(now - 4_000)))
        assertTrue("read on that visit", read.beatLive)
        assertTrue("fifteen minutes later Hermes has still said nothing stale", !serverBeatStale(read))
        assertEquals(SettingsStatus.Ok, serverHealthVerdict(read.overall, false, serverBeatStale(read)))
        assertEquals("the age it prints is the older figure, and the ring has drained", 0f,
            serverBeatRing(serverBeatAge(read, now + 15 * 60_000L), false), 0.001f)
        // A rebind carries the stamp and no fresh read with it, so the phone cannot age it at all.
        val rebound = parseServerStatus(status(beat = stamp(now - 4_000)), live = false)
        assertTrue("a copied stamp is not a read", !rebound.beatLive)
        assertNull(serverBeatAge(rebound, now + 15 * 60_000L))
        assertTrue(!serverBeatStale(rebound))
    }

    /** Release dates are written `2026.9.24` in Hermes' own source, so the age is that calendar gap and nothing else. */
    @Test fun theVersionChipDatesTheReleaseHermesNames() {
        val today = java.time.Instant.parse("2026-09-27T00:00:00Z").toEpochMilli()
        assertEquals(3L, serverReleaseDays("2026.9.24", today))
        assertEquals(0L, serverReleaseDays("2026.9.27", today))
        assertNull("a date Hermes never wrote is not a guess", serverReleaseDays("", today))
        assertNull(serverReleaseDays("unknown", today))
        assertNull(serverReleaseDays("2026.9.30", 0))
        // An age is one number in one unit: 4 s, 3 min, 7 h, 12 d, never a second figure beside it. The unit lives in the app's one
        // relative-time helper (RelativeTime.kt) now, so the beat, an update's age and a phone's chip all say the same thing.
        assertEquals("{0} s", agoFigure(agoSeconds(4L)))
        assertEquals("{0} min", agoFigure(agoSeconds(180L)))
        assertEquals("{0} h", agoFigure(agoSeconds(25_200L)))
        assertEquals("{0} d", agoFigure(agoSeconds(1_036_800L)))
        assertEquals(3L, agoSeconds(180L).count)
        assertEquals(7L, agoSeconds(25_200L).count)
    }

    // --- 381 ---

    /** Two platforms with two states draw two chips, each with its own live dot, and Hermes' error text is kept. */
    @Test fun thePlatformsComeFromHermesOwnMap() {
        val map = """{"telegram":{"state":"connected"},"discord":{"state":"retrying","error_message":"token rejected"}}"""
        val read = parseServerStatus(status(platforms = map))
        assertEquals(listOf("discord", "telegram"), read.platforms.map { it.name })
        assertEquals(SettingsStatus.Attention, serverPlatformStatus(read.platforms[0].state))
        assertEquals(SettingsStatus.Ok, serverPlatformStatus(read.platforms[1].state))
        assertEquals("token rejected", read.platforms[0].error)
        assertEquals(SettingsStatus.Error, serverPlatformStatus("fatal"))
        assertEquals(SettingsStatus.Attention, serverPlatformStatus("connecting"))
        assertNull("an unknown word is not a colour", serverPlatformStatus("synthetic-word"))
        assertEquals("Telegram", serverPlatformName("telegram"))
        assertEquals("Microsoft 365", serverPlatformName("msgraph"))
        assertEquals("two profiles on one platform stay apart", "Discord · Work", serverPlatformName("work:discord"))
        assertTrue("no platform map is no chips", parseServerStatus(status()).platforms.isEmpty())
    }

    // --- 382 ---

    /**
     * Presence is what is running: Hermes' own in-flight count, never the 300 s window `active_sessions` measures, so one
     * working chat is not "1 chats working" and a chat answered four minutes ago is not work.
     */
    @Test fun theActiveCountBecomesPresence() {
        assertEquals("{n} chats working", serverActiveKey(2))
        assertEquals("Idle", serverActiveKey(0))
        assertNull("no answer, no row", serverActiveKey(-1))
        assertEquals(0, parseServerStatus(status(agents = 0)).activeAgents)
        assertEquals(3, parseServerStatus(status(agents = 3)).activeAgents)
        // A count Hermes did not send is 0 in JSON, which is Hermes saying nothing is running, not an invented number.
        assertEquals(0, parseServerStatus(status(agents = null)).activeAgents)
        // The row is the runtime count: `active_sessions` is gone from the record entirely.
        val sessions = parseServerStatus(JSONObject().put("overall", "ok").put("active_sessions", 7))
        assertEquals("a 300 s window is not presence", 0, sessions.activeAgents)
    }

    // --- 386 ---

    /** The Memory row's ring appears only from 80% of the fullest enabled document, the one Hermes fills first. */
    @Test fun theMemoryRowRingShowsOnlyNearTheLimit() {
        fun memory(vararg documents: Pair<Int, Int>) = NativeMemoryState("me", documents = documents.mapIndexed { index, (length, limit) ->
            NativeMemoryDocument("doc$index", "x".repeat(length), "rev", true, limit)
        })
        assertNull("a document with room left says nothing", memoryRowFill(memory(10 to 100)))
        assertNull(memoryRowFill(NativeMemoryState("me")))
        assertEquals(0.8f, memoryRowFill(memory(10 to 100, 80 to 100))!!, 0.001f)
        assertEquals(1f, memoryRowFill(memory(100 to 100))!!, 0.001f)
        // An off document is not the one Hermes fills, so it cannot raise the row's ring.
        val off = NativeMemoryState("me", documents = listOf(NativeMemoryDocument("memory", "x".repeat(100), "rev", false, 100)))
        assertNull(memoryRowFill(off))
    }

    // --- 390 ---

    /** The line's ink is the measured round trip: sage under 300 ms, amber over 800 ms, broken when nothing answers. */
    @Test fun theConnectionLineInksItsOwnRoundTrip() {
        assertEquals(LinkInk.Fresh, connectionLinkInk(48L, false))
        assertEquals(LinkInk.Fresh, connectionLinkInk(299L, false))
        assertEquals(LinkInk.Fresh, connectionLinkInk(800L, false))
        assertEquals(LinkInk.Slow, connectionLinkInk(801L, false))
        assertEquals(LinkInk.Broken, connectionLinkInk(null, true))
        assertEquals("an unmeasured line is not a broken one", LinkInk.Unknown, connectionLinkInk(null, false))
    }

    // --- Root's re-review of 75bd7889 ---

    /**
     * Should 1: `last_seen` is stamped by the Hermes host clock and read against this phone's, so a stamp a few seconds ahead is a
     * clock that moved, not an old age. It reads Now in sage with no figure, instead of "Seen 0 s" on a grey dot.
     */
    @Test fun aStampFromTheFutureReadsNowNotGrey() {
        assertEquals(DeviceFreshness.Now, deviceFreshness(now + 5_000L, now))
        assertEquals("Now", deviceSeenChip(now + 5_000L, now))
        assertNull(deviceSeenCount(now + 5_000L, now))
        assertEquals(SettingsStatus.Ok, deviceFreshnessStatus(deviceFreshness(now + 5_000L, now)))
        assertEquals("and the age it is measured from never goes below zero", 0L, deviceSeenSeconds(now + 5_000L, now))
        // A whole minute ahead is still this minute: the clamp is the age, not a tolerance for one second.
        assertEquals(DeviceFreshness.Now, deviceFreshness(now + 60_000L, now))
    }

    /**
     * Should 2: "No beat yet" is Hermes saying it sent no stamp, never this phone being unable to age one it has. A cached answer,
     * or a rebind that carried its stamp, keeps the version line instead of telling a healthy server it has never beaten.
     */
    @Test fun aCachedStampKeepsTheBeatLineInsteadOfSayingNoBeatYet() {
        assertTrue("a beat read on this visit says its age", serverBeatSaid(4L, asked = true, beatAt = stamp(now - 4_000)))
        assertFalse("an unaged stamp is not \"No beat yet\"", serverBeatSaid(null, asked = true, beatAt = stamp(now - 4_000)))
        assertTrue("Hermes saying nothing about a beat is", serverBeatSaid(null, asked = true, beatAt = ""))
        assertTrue("Hermes' own stale figure always says its age", serverBeatSaid(640L, asked = false, beatAt = ""))
        assertFalse("a page no one has asked keeps its version line", serverBeatSaid(null, asked = false, beatAt = ""))
        // And the rebind to the same host carries the beat with the flag it was read under, so a reconnect keeps a live one.
        val source = sourceFile("src/main/java/dev/hermes/android/NativePhoneSettings.kt").readText()
        assertTrue("the same-host copy keeps the live beat", source.contains("beatLive = prior.beatLive"))
        assertFalse("a rebind is no reason to disown the beat", source.contains("beatLive = false"))
    }

    /**
     * Should 3 (row 386): the Settings path to Memory is the profile page's Memory row, so the ring is worn there, and the hub's dead
     * "Memory" entry goes with it — `settingsHubSections` lists no Memory row for it to draw on.
     */
    @Test fun theMemoryRingIsWornByTheRowThatOpensThePage() {
        val hub = sourceFile("src/main/java/dev/hermes/android/ui/MoreScreen.kt").readText()
        assertFalse("the hub has no Memory row to ring", hub.contains("\"Memory\" to"))
        val profile = sourceFile("src/main/java/dev/hermes/android/ui/NativeBotSettings.kt").readText()
        assertTrue("the profile page's Memory row wears it", profile.contains("trailing = memoryRing"))
        // The row is fed that profile's page: Hermes' saved `settings:memory` answer, read as the Memory page reads it.
        val saved = JSONObject()
            .put("status", JSONObject().put("active", "builtin"))
            .put("notes", JSONObject().put("documents", JSONArray()
                .put(JSONObject().put("target", "memory").put("content", "x".repeat(86)).put("revision", "r1").put("enabled", true).put("limit", 100))))
        val page = requireNotNull(savedMemoryState(saved, "scope-key")) { "a saved page reads" }
        assertEquals(0.86f, memoryRowFill(page)!!, 0.001f)
        assertNull("a copy this build cannot read draws no ring", savedMemoryState(JSONObject().put("status", JSONObject()), "scope-key"))
        assertNull("no saved copy at all draws no ring", savedMemoryState(null, "scope-key"))
    }

    /**
     * Should 4: settings has no relative-time copy of its own. RelativeTime.kt decides every unit the rows speak — the beat's age, a
     * phone's chip, a run's countdown — and the 300 s "Now" with Now/Minutes/Today/Older reads exactly as 394 asks.
     */
    @Test fun everyAgeInSettingsIsTheOneRelativeTimeHelper() {
        assertEquals(AgoKind.Seconds, agoSeconds(4L).kind)
        assertEquals(4L, agoSeconds(4L).count)
        assertEquals("{0} s", agoFigure(agoSeconds(4L)))
        assertEquals("{0} min", agoFigure(agoSeconds(59L * 60L)))
        assertEquals("{0} h", agoFigure(agoSeconds(7L * 3_600L)))
        assertEquals("{0} d", agoFigure(agoSeconds(12L * 86_400L)))
        // The countdown is the same buckets and never under a minute, so a row never says "In 0 s".
        assertEquals(AgoKind.Minutes, relativeAhead(now, now + 30_000L).kind)
        assertEquals(1L, relativeAhead(now, now + 30_000L).count)
        assertEquals(5L, relativeAhead(now, now + 5 * 3_600_000L).count)
        assertEquals(0L, agoSecondsBetween(now, now + 5_000L))
        // The window and its three buckets, unchanged: under 300 s is Now, under the hour minutes, under the day today.
        assertEquals(DeviceFreshness.Now, deviceFreshness(now - (DeviceNowSeconds - 1) * 1_000L, now))
        assertEquals(DeviceFreshness.Minutes, deviceFreshness(now - DeviceNowSeconds * 1_000L, now))
        assertEquals(DeviceFreshness.Minutes, deviceFreshness(now - 3_599_000L, now))
        assertEquals(DeviceFreshness.Today, deviceFreshness(now - 3_600_000L, now))
        assertEquals(DeviceFreshness.Today, deviceFreshness(now - 86_399_000L, now))
        assertEquals(DeviceFreshness.Older, deviceFreshness(now - 86_400_000L, now))
        assertEquals("a phone seen five minutes ago is minutes, not an hour", "{0} min", deviceSeenChip(now - 5 * 60_000L, now))
        assertEquals(5L, deviceSeenCount(now - 5 * 60_000L, now))
        // Settings keeps no copy of the helper; the app's one RelativeTime.kt decides the unit.
        val server = sourceFile("src/main/java/dev/hermes/android/ui/NativeServerSettings.kt").readText()
        assertFalse("settings keeps no copy of the unit helper", server.contains("fun serverAgeKey") || server.contains("fun serverAgeCount"))
        val relative = sourceFile("src/main/java/dev/hermes/android/ui/RelativeTime.kt").readText()
        assertTrue("RelativeTime owns the unit", relative.contains("fun agoSeconds(") && relative.contains("fun agoFigure("))
    }

    /**
     * Nice 2: two or three chats is the usual count, and each language's base phrase is its genitive "many" form ("3 чатов в
     * работе", "2 rozmów w toku"), which is why the few and many forms had to be written out. The words are the shipped catalogue's,
     * read through the same lookup the row uses.
     */
    @Test fun twoChatsWorkingSayTheFewFormNotTheManyOne() {
        fun row(language: String, count: Int, category: String) =
            pluralText(catalog(language), "{n} chats working", count, java.util.Locale.forLanguageTag(language), category = category)
        assertEquals("3 чата в работе", row("ru", 3, "few"))
        assertEquals("5 чатов в работе", row("ru", 5, "many"))
        assertEquals("2 rozmowy w toku", row("pl", 2, "few"))
        assertEquals("7 rozmów w toku", row("pl", 7, "many"))
        assertEquals("4 chaty pracují", row("cs", 4, "few"))
        assertEquals("محادثتان تعملان", row("ar", 2, "two"))
        assertEquals("11 محادثة تعمل", row("ar", 11, "many"))
        assertEquals("and a language with one plural still says its own words", "2 chats working", row("en", 2, "other"))
    }

    @Test fun stalePhoneRowsUseTheirOwnCountForms() {
        fun row(language: String, count: Int, category: String) =
            pluralText(catalog(language), "{n} phones not seen in 30 days · Remove", count, java.util.Locale.forLanguageTag(language), category = category)
        assertEquals("1 phone not seen in 30 days · Remove", row("en", 1, "one"))
        assertEquals("3 телефона не появлялись 30 дней · Удалить", row("ru", 3, "few"))
        assertEquals("5 телефонов не появлялись 30 дней · Удалить", row("ru", 5, "many"))
        assertEquals("2 telefony niewidoczne od 30 dni · Usuń", row("pl", 2, "few"))
        assertEquals("5 telefonów niewidocznych od 30 dni · Usuń", row("pl", 5, "many"))
        assertEquals("4 telefony nebyly vidět 30 dní · Odebrat", row("cs", 4, "few"))
        assertEquals("هاتفان لم يُريا منذ 30 يومًا · إزالة", row("ar", 2, "two"))
    }

    /** The app module, found by walking up from the module folder the tests run in. */
    private fun sourceRoot(): File = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }
        .firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }

    private fun sourceFile(path: String): File = File(sourceRoot(), path)

    /** The shipped catalogue for [language]: the words no code may write for itself. */
    private fun catalog(language: String): JSONObject =
        JSONObject(sourceFile("src/main/assets/native-locales.json").readText(Charsets.UTF_8).removePrefix("\uFEFF")).getJSONObject(language)
}
