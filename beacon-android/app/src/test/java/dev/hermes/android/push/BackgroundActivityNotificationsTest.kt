package dev.hermes.android.push

import dev.hermes.android.core.Scope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundActivityNotificationsTest {
    @Test fun aClarificationDeleteAtItsDeadlineCountsAsExpiry() {
        // Hermes waits 90 seconds by default: a swipe inside them stays a swipe, whatever the wall clock says by then.
        val deadline = 95_000L
        assertFalse(clarificationTimedOut(deadline, 15_000))
        assertFalse(clarificationTimedOut(deadline, 94_999))
        assertTrue(clarificationTimedOut(deadline, 95_000))
        assertFalse(clarificationTimedOut(0, 95_000))
        assertTrue(clarificationTimedOut(deadline, 95_001))
    }

    @Test fun rebuildingAQuestionOnlyUsesTimeLeftOnTheRunningClock() {
        val deadline = 95_000L
        assertEquals(90_000L, promptRemaining(deadline, 5_000))
        assertEquals(60_000L, promptRemaining(deadline, 35_000))
        assertEquals(1L, promptRemaining(deadline, 94_999))
        assertEquals(0L, promptRemaining(deadline, 95_001))
    }

    @Test fun oldWallTimestampsCannotExtendTheRetry() {
        val elapsed = 55_000L
        assertFalse(clarificationTimedOut(elapsed + 86_400_000L, elapsed))
        assertTrue(clarificationTimedOut(elapsed + 86_400_001L, elapsed))
        assertEquals(0L, promptRemaining(1_800_000_000_000L, elapsed))
        assertTrue(clarificationTimedOut(1_800_000_000_000L, elapsed))
    }

    @Test fun titleAndBodyUseTheSameMessageTextSetting() {
        val path = "src/main/java/dev/hermes/android/push/NotificationPreviewJob.kt"
        val source = listOf(".", "app", "beacon-android/app").map { java.io.File(it, path) }.first { it.isFile }.readText()
        assertTrue("the title uses the final preference", "val assistantTitle = nativeMessageText &&" in source)
        assertTrue("the word gate uses the final preference", "noticeShowsWords(kind, nativeMessageText, activity)" in source)
    }

    @Test fun onlyTheExactAuthenticatedAnsweredQuestionCanCancelRecovery() {
        val scope = Scope("https://fixture.invalid", "owner", "profile")
        val route = org.json.JSONObject().put("event_id", "notice").put("owner_id", scope.owner)
            .put("profile", scope.profile).put("source_ref", "source").put("kind", "clarify").put("state", "answered")
        assertTrue(answeredClarificationEvent(route, scope, "source", "notice"))
        assertFalse(answeredClarificationEvent(route, scope, "source", "other"))
        assertFalse(answeredClarificationEvent(route, scope.copy(profile = "other"), "source", "notice"))
        assertFalse(answeredClarificationEvent(route.put("state", "settled"), scope, "source", "notice"))
    }

    @Test fun jobDurationJoinsHoursAndMinutesAndNeverShowsZeroMinutes() {
        val hours = { count: Long -> "$count h" }
        val minutes = { count: Long -> "$count min" }
        assertEquals("Done", endedTitle("Done", 0, hours, minutes))
        assertEquals("Done", endedTitle("Done", 59_999, hours, minutes))
        assertEquals("Done \u00b7 59 min", endedTitle("Done", 59 * 60_000L, hours, minutes))
        assertEquals("Done \u00b7 1 h", endedTitle("Done", 60 * 60_000L, hours, minutes))
        assertEquals("Done \u00b7 3 h", endedTitle("Done", 180 * 60_000L, hours, minutes))
        assertEquals("Done \u00b7 3 h 5 min", endedTitle("Done", 185 * 60_000L, hours, minutes))
    }

    @Test fun onlyAnUnboundEndInFrontWaitsForItsDetail() {
        assertTrue(waitForJobEndChat(inFront = true, session = ""))
        assertFalse(waitForJobEndChat(inFront = false, session = ""))
        assertFalse(waitForJobEndChat(inFront = true, session = "chat-a"))
        val detail = org.json.JSONObject("""{"session_id":"chat-a"}""")
        assertEquals("chat-a", jobEndSession(detail, "chat-old"))
        assertEquals("chat-old", jobEndSession(org.json.JSONObject(), "chat-old"))
    }

    @Test fun onlyBackgroundJobKeysSkipThePhoneTurnProof() {
        assertTrue(backgroundWorkNotice("bg-" + "a".repeat(64)))
        assertFalse(backgroundWorkNotice(""))
        assertFalse(backgroundWorkNotice("work-bg"))
        assertFalse(backgroundWorkNotice("a".repeat(64)))
    }

    @Test fun tickDeliveryQuietsOnlyRoutineRepliesAndLetsFailuresAndFinalAlertsThrough() {
        val id = "loop-or-heartbeat-id"
        assertEquals(TickDelivery.QUIET, tickDelivery("completion", "loop", id))
        assertEquals(TickDelivery.QUIET, tickDelivery("completion", "heartbeat", id))
        assertEquals(TickDelivery.ALERT, tickDelivery("completion", "loop_complete", id))
        assertEquals(TickDelivery.ALERT, tickDelivery("failure", "tick_failure", id))
        assertEquals(TickDelivery.NONE, tickDelivery("completion", "loop", ""))
        assertEquals(TickDelivery.NONE, tickDelivery("failure", "loop", id))
        assertEquals(TickDelivery.NONE, tickDelivery("completion", "", id))
        assertEquals(activityTag("source-one", id), activityTag("source-one", id))
        assertTrue(activityTag("source-one", "loop") != activityTag("source-one", "heartbeat"))
    }

    @Test fun ordinaryWorkIsQuietWithOrWithoutTheUi() {
        assertTrue("A background start must not make a sound", silentPushNotification("working", false))
        assertTrue("An on-screen start must not make a sound", silentPushNotification("working", true))
    }

    // cron.delivery.notify: false: Hermes delivers that result quietly, so its alert is listed with no sound whatever it is.
    @Test fun aQuietDeliveryMakesNoSound() {
        assertTrue("a quiet failure is still quiet", silentPushNotification("failure", false, deliveredQuiet = true))
        assertTrue("a quiet completion", silentPushNotification("completion", false, deliveredQuiet = true))
        assertFalse("a loud one is unchanged", silentPushNotification("failure", false, deliveredQuiet = false))
    }

    @Test fun meaningfulAlertsKeepTheirExistingPolicy() {
        // R3-F4: a thread post that lands while Beacon is open is listed quietly, as a reply is: no heads-up over the chat being read.
        listOf("completion", "task_result").forEach { kind ->
            assertTrue(kind, silentPushNotification(kind, true))
            assertFalse(kind, silentPushNotification(kind, false))
        }
        listOf("failure", "approval", "clarify", "test", "incoming_call").forEach { kind ->
            assertFalse(kind, silentPushNotification(kind, false))
            assertFalse(kind, silentPushNotification(kind, true))
        }
    }

    // Root's exception: an important alert ("Important from…", told by its route) is not kept quiet by Beacon being open; old or burst alerts stay quiet.
    @Test fun anImportantAlertIsNeverQuietedByBeaconBeingOpen() {
        assertTrue("quiet because Beacon is open", updateStaysQuiet(postedQuiet = true, oldOrBurst = false, important = false))
        assertFalse("important: its words arrive loud", updateStaysQuiet(postedQuiet = true, oldOrBurst = false, important = true))
        assertTrue("an old or burst one stays quiet, important or not", updateStaysQuiet(postedQuiet = true, oldOrBurst = true, important = true))
        assertFalse("a loud one stays loud", updateStaysQuiet(postedQuiet = false, oldOrBurst = false, important = false))
    }

    // R3-F4: the open chat's own reply or post shows in that chat; only the same account, profile and chat count.
    @Test fun onlyTheChatOnScreenTakesItsOwnAlert() {
        val account = Scope("https://hermes.example", "synthetic-owner", "default", nativeProvider = "fixture")
        val shown = account.session("chat-a")
        assertTrue(shownChatNotice(shown, account, "chat-a"))
        assertFalse(shownChatNotice(shown, account, "chat-b"))
        assertFalse(shownChatNotice(shown, account, ""))
        assertFalse("nothing on screen", shownChatNotice(null, account, "chat-a"))
        assertFalse(shownChatNotice(shown, account.copy(profile = "coder"), "chat-a"))
        assertFalse(shownChatNotice(shown, account.copy(owner = "another-owner"), "chat-a"))
    }

    // 25 Dec, live: "Schedule this job?" dropped down over the card it was about.
    @Test fun aRequestIsQuietOnlyOverTheOpenChatOfItsOwnAccount() {
        val account = Scope("https://hermes.example", "synthetic-owner", "default", nativeProvider = "fixture")
        val shown = account.session("chat-a")
        assertTrue("its card is on the screen", promptStaysQuiet(shown, account, "chat-a"))
        assertTrue("which chat asks is not known yet", promptStaysQuiet(shown, account, ""))
        assertFalse("another chat asks", promptStaysQuiet(shown, account, "chat-b"))
        assertFalse("no chat is on the screen", promptStaysQuiet(null, account, ""))
        assertFalse("another account asks", promptStaysQuiet(shown, account.copy(profile = "coder"), ""))
        assertFalse("nobody signed in", promptStaysQuiet(shown, null, "chat-a"))
    }
}
