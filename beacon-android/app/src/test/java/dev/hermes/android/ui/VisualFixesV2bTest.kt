package dev.hermes.android.ui

import dev.hermes.android.data.COULDNT_FINISH_LINE
import dev.hermes.android.data.MODEL_BUSY_ERROR
import dev.hermes.android.data.MODEL_SIGN_IN_ERROR
import dev.hermes.android.data.MODEL_TIMED_OUT_ERROR
import dev.hermes.android.data.OUT_OF_CREDITS_ERROR
import dev.hermes.android.data.SCHEDULE_PROVIDER_BLOCKED_LINE
import dev.hermes.android.data.SCHEDULE_TOO_LONG_LINE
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

    @Test fun theClosedScheduleCountIncludesTheDeliveryError() {
        val gone = dev.hermes.android.data.CHAT_GONE_LINE
        val maybe = dev.hermes.android.data.MAYBE_DELIVERED_LINE
        val one = mapOf("phone:t" to gone)
        assertEquals(null, scheduleCountFailure("phone:t", one, gone))
        assertEquals(gone, scheduleCountFailure("phone:t2", one, gone))
        assertEquals(maybe, scheduleCountFailure("phone:healthy", one, maybe))
        assertEquals(maybe, scheduleCountFailure("phone:t", emptyMap(), maybe))
        assertEquals(maybe, scheduleCountFailure("phone:t", one + ("phone:t2" to maybe), maybe))
        assertTrue(source("TasksScreen.kt").contains("ScheduleDeliveryCount(chips.size - 1,"))
    }

    @Test fun collapsingCompletedDismissesOnlyACompletedWish() {
        assertTrue(source("TasksScreen.kt").substringAfter("CompletedHeader(completed.size").substringBefore("if (showCompleted) items")
            .contains("completed.any"))
    }

    @Test fun theScheduleTapFollowsTheRouteEvenWithoutTheDashboard() {
        val vm = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
        assertTrue(vm.contains("scheduleWishOnPage(") && vm.contains("it - SCHEDULE_ASKED_KEY"))
    }

    @Test fun runErrorsFromAnAdapterUseTheShortLine() {
        assertEquals(dev.hermes.android.data.CHAT_GONE_LINE, scheduleFailureReason(failed("live adapter send failed: That thread is no longer available")))
        assertEquals(dev.hermes.android.data.CHAT_GONE_LINE, scheduleFailureReason(failed("live adapter delivery to phone failed: That thread is no longer available")))
        assertEquals(dev.hermes.android.data.NOT_DELIVERED_LINE, scheduleFailureReason(failed("live adapter send failed: the destination refused the result")))
    }

    @Test fun theDeliveryChipUsesTheCurrentLineAndTheOldKeyIsGone() {
        val lists = source("AliveLists.kt")
        assertEquals(mapOf("phone:fixture" to dev.hermes.android.data.NOT_DELIVERED_LINE),
            dev.hermes.android.data.scheduleDeliveryTargets("delivery error: refused (target phone:fixture)", listOf("phone:fixture")))
        assertTrue("only the named chip takes the line", lists.contains("ScheduleDeliveryChip(chip, failures[chip.id]"))
        assertFalse("the delivery chip keeps the old line", lists.contains(listOf("Couldn't", "deliver", "this", "result.").joinToString(" ")))
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        assertEquals(16, catalog.length())
        for (language in catalog.keys().asSequence()) {
            assertFalse("$language kept the replaced delivery key", catalog.getJSONObject(language).has("couldn't deliver this result."))
        }
    }

    @Test fun recognizedRawReasonsUseTheScheduleLine() {
        assertEquals(MODEL_TIMED_OUT_ERROR, scheduleFailureReason(failed("timeout")))
        assertEquals(MODEL_SIGN_IN_ERROR, scheduleFailureReason(failed("RuntimeError: auth")))
        assertEquals(OUT_OF_CREDITS_ERROR, scheduleFailureReason(failed("RuntimeError: billing")))
        assertEquals(MODEL_BUSY_ERROR, scheduleFailureReason(failed("RuntimeError: rate_limit")))
        assertEquals(SCHEDULE_TOO_LONG_LINE, scheduleFailureReason(failed("RuntimeError: context_overflow")))
        assertEquals(SCHEDULE_PROVIDER_BLOCKED_LINE, scheduleFailureReason(failed("RuntimeError: provider_policy_blocked")))
        assertEquals(MODEL_SIGN_IN_ERROR, scheduleFailureReason(failed("HTTP 401: invalid key")))
    }

    @Test fun providerStatusAndScriptErrorsAreClassifiedInScheduleContext() {
        for ((code, line) in mapOf(
            401 to MODEL_SIGN_IN_ERROR, 402 to OUT_OF_CREDITS_ERROR, 403 to SCHEDULE_PROVIDER_BLOCKED_LINE,
            429 to MODEL_BUSY_ERROR, 408 to MODEL_TIMED_OUT_ERROR, 504 to MODEL_TIMED_OUT_ERROR,
            503 to dev.hermes.android.data.MODEL_NO_ANSWER_ERROR, 400 to COULDNT_FINISH_LINE, 422 to COULDNT_FINISH_LINE,
        )) assertEquals("HTTP $code", line, scheduleFailureReason(failed("HTTP $code: synthetic error")))
        assertEquals("The model doesn't allow this reasoning level.",
            scheduleFailureReason(failed("Error code: 403 - reasoning_effort_not_allowed")))
        for (detail in listOf("HTTP 429", "429", "timed out")) {
            assertEquals("Its script failed.", scheduleFailureReason(failed(detail).put("no_agent", true)))
        }
    }

    @Test fun unrecognizedReasonsSayOnlyCouldntFinish() {
        for (reason in listOf(
            "Couldn't reach the server, it's down",
            "RuntimeError: The model stopped responding",
            "delivery_platform_unknown",
            "agent's untagged error",
            "x".repeat(200),
        )) {
            assertEquals(reason, COULDNT_FINISH_LINE, scheduleFailureReason(failed(reason)))
        }
        val translate: (String) -> String = { key -> when (key) {
            COULDNT_FINISH_LINE -> "FR-FINISH"
            SCHEDULE_TOO_LONG_LINE -> "FR-LONG"
            else -> key
        } }
        assertEquals("FR-LONG", scheduleFailureReason(failed("context_overflow"), translate))
        assertEquals("FR-FINISH", scheduleFailureReason(failed("synthetic provider prose"), translate))
    }

    @Test fun onlyFailedSchedulesUseTheNeutralFallback() {
        assertEquals(COULDNT_FINISH_LINE, scheduleFailureReason(failed("")))
        assertEquals(COULDNT_FINISH_LINE, scheduleFailureReason(failed("   \n ")))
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

    @Test fun onlyAFreshSuccessfulListCanSettleAScheduleJump() {
        val result = JSONObject().put("jobs", org.json.JSONArray())
        assertFalse(scheduleListAnswered(result.put("_cached_at", 50L), 40L))
        assertFalse(scheduleListAnswered(result.put("_crons_read_at", 30L), 40L))
        assertFalse(scheduleListAnswered(JSONObject(result.toString()).put("_error", "offline").put("_crons_read_at", 50L), 40L))
        assertTrue(scheduleListAnswered(result.put("_crons_read_at", 50L), 40L))
        assertFalse("a wish without a timestamp cannot judge an already loaded list", scheduleListAnswered(result, 0L))
    }

    @Test fun aScheduleReadCarriesItsTransportStartAndJoinsBeforeRetryingAnOlderMiss() {
        val vm = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
        val fetch = vm.substringAfter("val response = screens.fetch(scope, if (pcListing)").substringBefore("}.let { fresh")
        assertTrue(fetch.contains("elapsedRealtimeNanos()"))
        assertTrue(fetch.contains("_crons_read_at"))
        assertTrue(source("TasksScreen.kt").contains("vm.load(\"crons\", \"/api/crons\", quiet = true).join()"))
    }

    @Test fun aQuietScheduleReadStillHandlesALoopbackSignInThatEnded() {
        val vm = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
        val failure = vm.substringAfter("val refused = error as? ScheduleListRefusal", "")
            .substringBefore("} finally { if (loads[key]")
        assertTrue(failure.contains("val e = refused?.original ?: error"))
        assertTrue(failure.contains("refused != null && e is LoopbackSessionRefreshFailed)) fail(failure)"))
    }

    @Test fun scheduleWishesUseTheLogicalPageAndRetryRefusedOldReads() {
        val page = source("TasksScreen.kt")
        val vm = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
        assertTrue("same page after rotation keeps its wish", page.contains("scheduleWishOnPage("))
        assertTrue("refusals keep their transport start", vm.contains("_crons_attempt_at"))
        assertTrue("a wish has only one follow-up", page.contains("scheduleListNeedsFollowUp("))
    }

    @Test fun aWishOutlivesCompositionOnlyOnItsProfileAndPage() {
        assertTrue(scheduleWishOnPage("work", "work", "Tasks", "Schedules"))
        assertFalse(scheduleWishOnPage("work", "work", "Tasks", "Board"))
        assertFalse(scheduleWishOnPage("work", "work", "Chat", "Schedules"))
        assertFalse(scheduleWishOnPage("work", "other", "Tasks", "Schedules"))
    }

    @Test fun onlyAPreTapReadGetsOneFollowUpEvenWhenItFoundTheCard() {
        val miss = JSONObject().put("jobs", org.json.JSONArray()).put("_crons_read_at", 30L)
        val refusal = JSONObject().put("_error", "refused").put("_crons_attempt_at", 30L)
        val hit = JSONObject(miss.toString()).put("jobs", org.json.JSONArray().put(JSONObject().put("id", "task-a")))
        assertTrue(scheduleListNeedsFollowUp(miss, 40L, false))
        assertTrue(scheduleListNeedsFollowUp(refusal, 40L, false))
        assertFalse(scheduleListNeedsFollowUp(refusal, 40L, true))
        assertTrue(scheduleListNeedsFollowUp(hit, 40L, false))
        assertFalse(scheduleListNeedsFollowUp(refusal.put("_crons_attempt_at", 50L), 40L, false))
        assertFalse(scheduleListAnswered(hit, 40L))
        assertTrue(scheduleListAnswered(miss.put("_crons_read_at", 50L), 40L))
        assertFalse(scheduleListNeedsFollowUp(miss, 40L, false))
        assertFalse(scheduleListAnswered(refusal, 40L))
    }

    @Test fun theFrenchGoneLinesUseTheSameApostrophe() {
        val fr = JSONObject(File(app, "src/main/assets/native-locales.json").readText()).getJSONObject("fr")
        for (key in listOf("that schedule is gone.", "its chat is gone.")) {
            assertTrue(fr.getString(key).contains("n'existe plus"))
        }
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
        assertEquals("Its script failed.", scheduleFailureReason(failed("Script not found: /synthetic/scripts/report.py. Cron scripts are looked up only in this profile's folder")))
        assertEquals("Its script failed.", scheduleFailureReason(failed("Interpreter not found: /synthetic/bin/python")))
        assertEquals("Its script failed.", scheduleFailureReason(failed("Cannot run .sh/.bash script 'report.sh': bash not found on PATH. Install bash or use a different interpreter.")))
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
        assertTrue(phone.contains("messageTimeLabel(entry.at, java.util.TimeZone.getTimeZone(zone), uiLocale(), phoneIs24Hour())"))
        assertFalse("The phone's own abbreviation (\"2 hr. ago\") is gone", phone.contains("getRelativeTimeSpanString"))
    }

    // Item 5: wording.

    @Test fun notificationsShowTheHeardStripWithoutPhoneContactWording() {
        val page = source("NotificationSettings.kt")
        // Row 412 replaced the old "Never · Never" metric row with the 24-hour heard strip; phone-contact wording stays out.
        assertTrue(page.contains("KeepConnectedHeardStrip(heardLine("))
        assertFalse(page.contains("uiText(\"Last contact\")"))
        assertFalse(page.contains("uiText(\"Heard from Hermes\")"))
        assertFalse(page.contains("uiText(\"Last heard from Hermes\")"))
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
