package dev.hermes.android.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A saved settings answer restored before this run may still be fresh; an older or another request's copy may not. */
class PerfBScreenCacheTest {
    private val now = 10_000_000L

    @Test fun savedSettingsCopiesAreFreshOnlyInsideTheirWindow() {
        // A copy saved before this run loaded anything counts by its own timestamp.
        assertTrue(savedCopyFresh(0L, now - 1_000L, "/api/tools/toolsets", now))
        assertTrue(savedCopyFresh(0L, now - STARTUP_READ_TTL + 1_000L, "/api/mcp/servers", now))
        assertFalse(savedCopyFresh(0L, now - STARTUP_READ_TTL, "/api/tools/toolsets", now))
        assertFalse(savedCopyFresh(0L, now - STARTUP_READ_TTL - 1_000L, "/api/mcp/servers", now))
        // Another request's newer answer (loadedAt differs) or an invalidation is never fresh.
        assertTrue(savedCopyFresh(now - 1_000L, now - 1_000L, "/api/tools/toolsets", now))
        assertFalse(savedCopyFresh(now - 2_000L, now - 1_000L, "/api/tools/toolsets", now))
        assertFalse(savedCopyFresh(0L, now - 1_000L, "/api/tools/toolsets", now, invalidatedAt = now - 500L))
        // A chat's approval keeps its shorter window.
        assertTrue(savedCopyFresh(0L, now - 9_000L, "$CHAT_APPROVAL_PATH", now))
        assertFalse(savedCopyFresh(0L, now - 10_000L, "$CHAT_APPROVAL_PATH", now))
        // The run is only green when every assertion above passed; this names it for the ledger.
        println("PERF_B_SCREEN_FRESHNESS_OK")
    }
}
