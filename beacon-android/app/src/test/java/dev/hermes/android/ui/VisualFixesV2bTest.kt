package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The full-pass visual fixes, part B: the words and rules that are not a layout. */
class VisualFixesV2bTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private fun source(name: String) = File(app, "src/main/java/dev/hermes/android/ui/$name").readText()

    private fun failed(error: String, status: String = "error") = JSONObject().put("id", "j").put("state", "scheduled").put("next_run_at", "2026-11-01T08:00:00Z")
        .put("last_status", status).put("last_error", error)

    // Item 3: a Failed chip shows a short reason.

    @Test fun runErrorsFromAnAdapterUseTheDeliveryLine() {
        assertEquals(dev.hermes.android.tasks.DELIVERY_FAILED_LINE, scheduleFailureReason(failed("live adapter send failed: That thread is no longer available")))
        assertEquals(dev.hermes.android.tasks.DELIVERY_FAILED_LINE, scheduleFailureReason(failed("live adapter delivery to phone failed: That thread is no longer available")))
    }

    @Test fun unrecognizedReasonsLeaveOnlyTheFailedChip() {
        for (reason in listOf(
            "Couldn't reach the server, it's down",
            "RuntimeError: The model stopped responding",
            "Script exited with code 1\nNo report today",
            "delivery_platform_unknown",
            "agent's untagged error",
            "x".repeat(200),
        )) {
            assertEquals(reason, "", scheduleFailureReason(failed(reason)))
        }
    }

    @Test fun noReasonIsShownWhenThereIsNoneOrTheJobDidNotFail() {
        assertEquals("", scheduleFailureReason(failed("")))
        assertEquals("", scheduleFailureReason(failed("   \n ")))
        assertEquals("", scheduleFailureReason(JSONObject().put("id", "j").put("state", "scheduled").put("next_run_at", "2026-11-01T08:00:00Z").put("last_status", "ok")))
        // A job that ran well since carries no error, whatever an old one said.
        assertEquals("", scheduleFailureReason(failed("Gateway timed out").put("last_status", "ok").put("last_error", "")))
        // A paused job is Paused, not Failed.
        assertEquals("", scheduleFailureReason(failed("Gateway timed out").put("enabled", false)))
    }

    @Test fun aDeliveryFailureIsShownOnceBelowTheScheduleNotAgainOnTheChip() {
        val delivery = failed("That thread is no longer available", status = "delivery_failed").put("last_delivery_error", "That thread is no longer available")
        assertEquals("", scheduleFailureReason(delivery))
    }

    @Test fun failuresBeforeStartSayTheScheduleDidNotRun() {
        for (reason in listOf(
            "Dispatch claim rejected; execution was not started.",
            "Executor dispatch failed: worker pool exhausted",
            "Dispatch preparation failed: ValueError: Synthetic preparation error",
            "[blocked_config] delivery platform 'phone' is not a known channel",
            "[blocked_config:silent] delivery platform 'phone' is not a known channel",
            "Failed to compute next run for recurring schedule (is the 'croniter' package installed in the gateway's Python env?)",
        )) {
            assertEquals(reason, "Didn't run.", scheduleFailureReason(failed(reason)))
        }
        assertEquals("Didn't run.", scheduleFailureReason(failed("", status = "blocked_config").put("state", "error")))
    }

    @Test fun aShutdownOrStaleClaimSaysTheRunWasInterrupted() {
        for (reason in listOf(
            "Interrupted by shutdown before terminal completion.",
            "Interrupted by gateway shutdown before the run finished (tool subprocess was killed mid-flight).",
            "Gateway shutdown (restart) killed the job's tool subprocess before the run finished.",
            "Stale in-flight claim force-released after 21.0m (allowance 20.0m); previous run never released the scheduler in-flight guard",
        )) {
            assertEquals(reason, "The run was interrupted.", scheduleFailureReason(failed(reason)))
        }
    }

    @Test fun aScriptTimeoutHasItsOwnLine() {
        assertEquals("The script timed out.", scheduleFailureReason(failed("Script timed out after 120s: /synthetic/scripts/report.py")))
    }

    @Test fun aMissingScriptOrInterpreterPointsToTheSettings() {
        assertEquals("Check the script settings.", scheduleFailureReason(failed("Script not found: /synthetic/scripts/report.py. Cron scripts are looked up only in this profile's folder")))
        assertEquals("Check the script settings.", scheduleFailureReason(failed("Interpreter not found: /synthetic/bin/python")))
        assertEquals("Check the script settings.", scheduleFailureReason(failed("Cannot run .sh/.bash script 'report.sh': bash not found on PATH. Install bash or use a different interpreter.")))
    }

    @Test fun anEmptyReplyHasItsOwnLine() {
        assertEquals("No reply came back.", scheduleFailureReason(failed("Agent completed but produced empty response (model error, timeout, or misconfiguration)")))
    }

    @Test fun refusingEveryToolHasItsOwnLine() {
        assertEquals("Its tools were blocked.", scheduleFailureReason(failed(
            "RuntimeError: Every tool call in this run was refused before it ran (by a plugin, guardrail, scope, terminal guard or approval policy); no work was done."
        )))
    }

    @Test fun theSchedulesFixedLineHasArabic() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        assertTrue(catalog.getJSONObject("ar").optString("didn't run.").isNotBlank())
        assertTrue(catalog.getJSONObject("ar").optString("added {0}").isNotBlank())
    }

    // Item 4: one relative-time format.

    // 4 Nov 2026: Activity rows sit under a heading for their day, so each says its clock time ("3:00 PM") instead of how long ago.
    @Test fun phoneAccessActivitySaysTheClockTimeUnderItsDay() {
        val phone = source("PhoneAccessSettings.kt")
        assertTrue(phone.contains("PhoneTime.clock(entry.at"))
        assertFalse("The phone's own abbreviation (\"2 hr. ago\") is gone", phone.contains("getRelativeTimeSpanString"))
        assertEquals(Ago.Hours to 2L, deliveryAgo(2 * 3_600_000L + 5, 5))
        assertEquals(Ago.Minutes to 5L, deliveryAgo(5 * 60_000L + 7, 7))
    }

    // Item 5: wording.

    @Test fun notificationsSaysLastContactNotHeardFromHermes() {
        val page = source("NotificationSettings.kt")
        // Root, 13 Nov 2026 (slop list, UX P2-9): "Last contact" read like phone contacts, so the label names Hermes. The bare "Heard from Hermes" stays out.
        assertTrue(page.contains("uiText(\"Last heard from Hermes\") to agoText(now, heardAt)"))
        assertFalse(page.contains("uiText(\"Last contact\")"))
        assertFalse(page.contains("uiText(\"Heard from Hermes\")"))
    }

    @Test fun keepConnectedBeingOffIsWordedOneWayWhereverItShows() {
        // The hero and the plugin's Notifications row say it the same way: "Keep connected is off". The switch under the hero is the one control,
        // so the hero has no second "Turn on" button (slop list G3, 13 Nov 2026).
        assertTrue(source("NotificationSettings.kt").contains("uiText(\"Keep connected is off\")"))
        assertFalse(source("NotificationSettings.kt").contains("SettingsAction(uiText(\"Turn on\")"))
        assertTrue(source("NotificationSettings.kt").contains("DeliveryState.Off -> null"))
        assertTrue(source("NotificationSettings.kt").contains("testTag = \"keep-connected-toggle\""))
        assertTrue(source("PluginHealth.kt").contains("HealthLine(SettingsStatus.Off, \"Keep connected is off\""))
        assertFalse(source("PluginHealth.kt").contains("Turn on Keep connected"))
        assertTrue("Keep connected is off" in PluginHealthStrings)
        assertFalse("Turn on Keep connected" in PluginHealthStrings)
        // The Settings hub row and its search words say it the same way.
        for (state in listOf(true, false)) {
            val pill = settingsSummary("Notifications & Keep connected", SettingsSnapshot(keepConnectedEnabled = state)).single().text
            assertEquals(if (state) "Keep connected is on" else "Keep connected is off", pill)
            assertTrue(pill in settingsPillWords)
        }
        assertFalse(settingsPillWords.any { it == "Keep connected on" || it == "Keep connected off" })
    }

    @Test fun approvalsSaysWhatManualAndAutoDo() {
        val code = source("NativeApprovalMenu.kt")
        // The labels say it themselves now (Ask for risky ones / Hermes decides), so the caption that explained Manual and Auto is gone.
        assertFalse(code.contains("Manual asks every time"))
        assertFalse(code.contains("profile-approvals-caption"))
        assertEquals(listOf("Ask for risky ones", "Hermes decides"), ProfileApprovalChoices.map(::approvalChoiceLabel))
    }

    // Item 6: the plugin section shows its internal rows only when one needs attention.

    @Test fun onlyAnAttentionOrErrorRowNeedsAttention() {
        assertFalse(HealthLine(SettingsStatus.Ok, "Running").needsAttention)
        assertFalse(HealthLine(SettingsStatus.Working, "Working").needsAttention)
        assertFalse(HealthLine(SettingsStatus.Off, "Keep connected is off").needsAttention)
        assertTrue(HealthLine(SettingsStatus.Attention, "Needs restart", HealthTarget.AppUpdates).needsAttention)
        assertTrue(HealthLine(SettingsStatus.Error, "Stopped", HealthTarget.CheckNow).needsAttention)
    }

    @Test fun theDashboardAndGatewayRowsAreOnlyDrawnWhenTheyNeedAttention() {
        val code = source("PluginHealth.kt")
        assertTrue(code.contains("health.dashboard?.takeIf { it.needsAttention }"))
        assertTrue(code.contains("health.gateway?.takeIf { it.needsAttention }"))
    }

    // Item 2: Arabic small text.

    @Test fun smallTextInARightToLeftLayoutIsTwelveAndAHalfSp() {
        assertEquals(12.5f, RtlMetadataSize.value, 0f)
        assertTrue(source("NativeTheme.kt").contains("if (rtl) RtlMetadataSize else small.fontSize"))
    }

    // Item 1: row titles sit against the start edge beside the avatar.

    @Test fun everyRowOfTheListsAlignsItsTextToTheStartEdge() {
        assertTrue(source("Components.kt").contains("typography.titleMedium.copy(fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium).rowStart()"))
        val bots = source("BotTeammates.kt")
        assertEquals("Up next (title, bot) and Spaces (title, preview) use it too", 4, Regex("""\.rowStart\(\)""").findAll(bots).count())
    }
}
