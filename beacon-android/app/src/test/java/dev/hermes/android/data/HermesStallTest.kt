package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** tailnet-129 (owner, 1 Dec 2026): when the phone's Tailscale freezes, say so at once and log each stall with no identifiers. */
class HermesStallTest {
    private fun permit(origin: String) =
        StallPermit(NativePairing.Link(Scope(origin, "test-owner", "default", nativeProvider = "basic"), "test-phone", false, null), 0) { action ->
            action()
            true
        }
    @Test fun onlyATailscaleAddressIsATailnetHost() {
        for (host in listOf("hermes.tail1234.ts.net", "HERMES.TAIL1234.TS.NET.", "100.64.0.1", "100.101.102.103", "100.127.255.255")) assertTrue(host, tailnetHost(host))
        for (host in listOf("ts.net", "hermes.ts.net.example.com", "hermests.net", "fts.net", "100.63.255.255", "100.128.0.1", "10.0.0.5", "192.168.1.2",
            "100.64.0", "100.064.0.1", "100.64.0.256", "hermes.example.com", "")) assertFalse(host, tailnetHost(host))
    }

    @Test fun tailscaleIsNamedOnlyForATailnetHermesWithAVpnUpAndTheInternetWorking() {
        val up = ReachNetwork("cellular", vpn = true, internetValidated = true)
        assertTrue(tailscaleMayBeStuck("https://hermes.tail1234.ts.net", up))
        assertTrue(tailscaleMayBeStuck("http://100.101.102.103:9119", up))
        assertFalse("not a tailnet host", tailscaleMayBeStuck("https://hermes.example.com", up))
        assertFalse("no VPN", tailscaleMayBeStuck("https://hermes.tail1234.ts.net", up.copy(vpn = false)))
        assertFalse("the phone's own internet is down", tailscaleMayBeStuck("https://hermes.tail1234.ts.net", up.copy(internetValidated = false)))
    }

    private fun log(clock: () -> Long): Pair<HermesStallLog, File> {
        val file = Files.createTempDirectory("stalls").resolve("hermes-stalls.json").toFile()
        return HermesStallLog(file, clock) to file
    }

    @Test fun oneStallIsOneRowWithItsTimesTheNetworkAndNoIdentifier() {
        var now = 1_764_590_000_000L
        val (log, file) = log { now }
        val origin = "https://hermes.tail1234.ts.net"
        log.began(permit(origin), ReachNetwork("cellular", vpn = true, internetValidated = true))
        now += 5_000
        log.began(permit(origin), ReachNetwork("wifi", vpn = false, internetValidated = true)) // the same stall goes on: still one row
        assertTrue("an open stall does not have an end time", log.completedRows(origin).isEmpty())
        now += 37_000
        log.ended(permit(origin))
        val row = log.completedRows(origin).single()
        assertEquals(setOf("started_at", "ended_at", "network", "vpn", "tailnet_host", "internet_validated"), row.keys().asSequence().toSet())
        assertEquals(1_764_590_000_000L, row.getLong("started_at")); assertEquals(1_764_590_042_000L, row.getLong("ended_at"))
        assertEquals("cellular", row.getString("network")); assertTrue(row.getBoolean("vpn")); assertTrue(row.getBoolean("tailnet_host")); assertTrue(row.getBoolean("internet_validated"))
        // Nothing of the Hermes address is in the row or anywhere in the file (only a one-way hash routes it).
        val saved = file.readText()
        assertFalse(saved.contains("tail1234")); assertFalse(saved.contains("ts.net"))
        assertFalse(saved.contains("test-owner")); assertFalse(saved.contains("test-phone"))
        assertFalse(row.toString().contains("hermes\"")); assertFalse(row.has("link"))
        assertTrue("another Hermes gets none of it", log.completedRows("https://other.example").isEmpty())
    }

    @Test fun theLogKeepsFiftyRowsForSevenDaysAndForgetsAnAccountOnSignOut() {
        var now = 1_764_590_000_000L
        val origin = "https://hermes.tail1234.ts.net"
        val (log, _) = log { now }
        repeat(55) { log.began(permit(origin), ReachNetwork()); now += 10; log.ended(permit(origin)) }
        assertEquals(50, log.completedRows(origin).size)
        log.began(permit("https://other.example"), ReachNetwork()); log.ended(permit("https://other.example"))
        now += 7 * 24 * 3_600_000L - 5 // the first Hermes' rows are now older than seven days, the other's not quite
        assertEquals("older than seven days", 0, log.completedRows(origin).size)
        assertEquals(1, log.completedRows("https://other.example").size)
        log.forget("https://other.example")
        assertTrue(log.completedRows("https://other.example").isEmpty())
    }

    @Test fun readingLegacyStallsRemovesUploadFieldsFromMemoryAndDisk() {
        val now = 1_764_590_000_000L
        val (log, file) = log { now }
        val origin = "https://old-stalls.example"
        val reduced = JSONObject().put("started_at", now - 200).put("ended_at", now - 100)
            .put("network", "wifi").put("vpn", true).put("tailnet_host", false).put("internet_validated", true)
        val legacy = JSONObject(reduced.toString()).put("client_event_id", "synthetic-upload-id")
            .put("kind", "hermes_stall").put("app_version", "1.2.8")
        file.writeText(JSONArray().put(JSONObject().put("hermes", origin.digest()).put("link", "synthetic-binding").put("row", legacy)).toString())

        fun fields(row: JSONObject) = row.keys().asSequence().associateWith(row::get)
        val read = log.completedRows(origin).single()
        assertEquals("The reader exposes only local stall fields", fields(reduced), fields(read))
        val kept = JSONArray(file.readText()).getJSONObject(0)
        assertEquals(setOf("hermes", "row"), kept.keys().asSequence().toSet())
        assertEquals("Read retires the physical upload fields too", fields(reduced), fields(kept.getJSONObject("row")))
    }
}
