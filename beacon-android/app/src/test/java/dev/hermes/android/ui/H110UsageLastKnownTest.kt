package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/**
 * APP-12: after a failed or throttled refresh Hermes sends the provider's last good reading under `usage.last_known`, dated and
 * bounded by `expires_at` (hermes_cli/model_picker_usage.py:67-85, hermes_cli/inventory.py:343-349); `usage_pending` means it is
 * still being read. A figure is true or absent (rule 344).
 */
class H110UsageLastKnownTest {
    private val now = Instant.parse("2026-12-14T12:00:00Z")

    private fun provider(expiresAt: String = "2026-12-14T12:30:00Z", asOf: String = "2026-12-14T11:55:00Z") = json(
        "provider_id" to "openai-codex",
        "usage" to json("windows" to JSONArray(), "last_known" to json(
            "windows" to JSONArray().put(json("label" to "5 h", "used_percent" to 91.0, "resets_at" to "2026-12-14T17:00:00Z")),
            "as_of" to asOf, "expires_at" to expiresAt, "reason" to "throttled", "retry_at" to "2026-12-14T12:05:00Z")),
    )

    @Test fun aDatedLastReadingIsShownRatherThanNothing() {
        assertNotNull("a dated last reading is worth showing", pickerUsage(provider(), now))
        assertEquals(91, pickerUsage(provider(), now)!!.usedPercent)
    }

    @Test fun aReadingGoneByItsOwnExpiryIsNotShown() {
        assertNull(pickerUsage(provider(expiresAt = "2026-12-14T11:59:00Z"), now))
    }

    @Test fun anUndatedReadingIsNoReading() {
        assertNull(pickerUsage(provider(asOf = ""), now))
    }

    @Test fun aReadStillOnItsWayShowsNoFigure() {
        assertNull(pickerUsage(json("provider_id" to "openai-codex", "usage_pending" to true), now))
    }

    @Test fun aKeptReadingCarriesTheTimeItsLinePrints() {
        assertEquals("2026-12-14T11:55:00Z", pickerUsage(provider(), now)!!.asOf)
        assertEquals("", pickerUsage(json("provider_id" to "openai-codex", "usage" to json("windows" to JSONArray().put(
            json("label" to "5 h", "used_percent" to 12.0, "resets_at" to "2026-12-14T17:00:00Z")))), now)!!.asOf)
    }

    @Test fun theComposerChipNeverDrawsAReadingThatIsNotLive() {
        assertNull(composerPlanSpent(json("groups" to JSONArray().put(provider())), "openai-codex", now = now))
    }
}
