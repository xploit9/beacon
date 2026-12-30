package dev.hermes.android.push

import dev.hermes.android.core.*
import org.junit.Assert.*
import org.junit.Test

class RedesignIslandTest {
    @Test fun notificationDeadlineCannotOverflowOrExtendAnUrgentRequest() {
        val now=1_800_000_000_250L
        assertEquals(14399750L,nativeActivityTimeout(Long.MAX_VALUE,now))
        assertEquals(0L,nativeActivityTimeout(now/1000,now))
        assertEquals(1750L,nativeActivityTimeout(now/1000+2,now))
        val command="printf 'a  b'\n  next"
        assertEquals(command,boundedNotificationText(command,640,preserveWhitespace=true))
    }
    @Test fun aQuestionOrApprovalAlertLastsAsLongAsHermesWaits() {
        // Hermes' default clarify wait is an hour; the alert ends at the request's own expiry (or the server's activity_end), not at 5 minutes.
        val now=1_800_000_000_250L
        assertEquals(3_599_750L,nativeActivityTimeout(now/1000+3600,now))
        assertEquals(899_750L,nativeActivityTimeout(now/1000+900,now))
        assertEquals(14_399_750L,nativeActivityTimeout(now/1000+86_400,now))  // "working" keeps its 4 h cap
    }
    @Test fun onlyActualWorkAndHumanWaitsAreOngoing() {
        listOf("working", "approval", "clarify").forEach { assertTrue(ongoingNativeKind(it)) }
        listOf("completion", "task_result", "activity_end", "incoming_call", "failed").forEach { assertFalse(ongoingNativeKind(it)) }
    }
    @Test fun notificationActionsCannotInventChoices() {
        val route = json("kind" to "approval","request_id" to "qa-approval","preview" to json("complete" to true),"actions" to org.json.JSONArray().put(json("value" to "once")).put(json("value" to "deny")))
        assertTrue(validNativeAnswer(route, "once", confirmPayments = false))
        assertFalse(validNativeAnswer(route, "always", confirmPayments = false))
        assertFalse(validNativeAnswer(route, "", confirmPayments = false))
        assertFalse(validNativeAnswer(route, "x".repeat(1025), confirmPayments = false))
        val question = json("kind" to "clarify", "request_id" to "qa-question", "preview" to json("complete" to true), "text_reply" to true)
        for (length in listOf(1025, 16_384)) assertTrue(validNativeAnswer(question, "x".repeat(length), confirmPayments = false))
        assertFalse(validNativeAnswer(question, "x".repeat(16_385), confirmPayments = false))
        route.getJSONObject("preview").put("complete",false)
        assertFalse(validNativeAnswer(route,"once",confirmPayments = false));assertTrue(validNativeAnswer(route,"deny",confirmPayments = false))
    }
    @Test fun fallbackNeverContainsCommandsOrQuestionContent() {
        assertEquals("Beacon · Working", notificationFallback("working").first)
        assertTrue(notificationFallback("approval").second.contains("approval"))
        assertTrue(notificationFallback("clarify").second.contains("answer"))
    }
    @Test fun denyStaysVisibleWhenNativeOffersFourApprovalChoices() {
        val route = json("request_id" to "qa-approval","preview" to json("complete" to true),"actions" to org.json.JSONArray(listOf("once", "session", "always", "deny").map { json("value" to it) }))
        assertEquals(listOf("once", "session", "deny"), nativeVisibleActions(route, "approval", confirmPayments = false).map { it.string("value") })
    }
    @Test fun aPaymentMarkedCardOffersDenyOnlyAndSendsNoOldYes() {
        val route = json("kind" to "approval","request_id" to "qa-payment","payment" to true,"preview" to json("complete" to true),"actions" to org.json.JSONArray(listOf("once","always","deny").map { json("value" to it) }))
        assertEquals("the switch on: the shade cannot ask for the unlock, so no yes is offered", listOf("deny"), nativeVisibleActions(route, "approval", confirmPayments = true).map { it.string("value") })
        assertFalse("a notification posted before the mark existed cannot send its yes", validNativeAnswer(route, "once", confirmPayments = true))
        assertTrue(validNativeAnswer(route, "deny", confirmPayments = true))
        assertEquals(listOf("once", "deny"), nativeVisibleActions(route, "approval", confirmPayments = false).map { it.string("value") })
        val unmarked = json("kind" to "approval","request_id" to "qa-plain","payment" to false,"preview" to json("complete" to true),"actions" to org.json.JSONArray(listOf("once","deny").map { json("value" to it) }))
        assertEquals("an unmarked approval keeps its yes", listOf("once", "deny"), nativeVisibleActions(unmarked, "approval", confirmPayments = true).map { it.string("value") })
        assertTrue("and a question's own choices are untouched", nativeVisibleActions(json("kind" to "clarify","request_id" to "qa-q","payment" to true,"preview" to json("complete" to true),"text_reply" to true,"actions" to org.json.JSONArray(listOf("once","deny").map { json("value" to it) })), "clarify", confirmPayments = true).map { it.string("value") } == listOf("once", "deny"))
    }
    @Test fun anUnboundNoticeOffersNeitherButtonsNorFreeText() {
        for (kind in listOf("approval","clarify")) {
            val route = json("kind" to kind,"text_reply" to true,"preview" to json("complete" to true),
                "actions" to org.json.JSONArray().put(json("value" to "deny")))
            for (id in listOf(null,""," ")) {
                route.put("request_id",id)
                assertTrue(nativeVisibleActions(route,kind,confirmPayments = false).isEmpty())
                assertFalse(validNativeAnswer(route,"deny",confirmPayments = false))
            }
            route.put("request_id","qa-prompt")
            assertTrue(validNativeAnswer(route,"deny",confirmPayments = false))
        }
    }
    @Test fun aQuestionDuringBeaconsCallPopsUpWithoutSoundAndHasItsSoundAfter() {
        assertEquals(IN_CALL_PROMPT_CHANNEL, promptChannelFor("hermes-prompts-v2", ownerChanged = false, inCall = true))
        assertEquals("hermes-prompts-v2", promptChannelFor("hermes-prompts-v2", ownerChanged = false, inCall = false))
        // The owner changed the prompt channel's importance or sound: their channel stays, in a call too.
        assertEquals("hermes-approvals", promptChannelFor("hermes-approvals", ownerChanged = true, inCall = true))
    }
    @Test fun theInCallChannelIsNamedInEveryLanguage() {
        val file = listOf(".", "app", "beacon-android/app").map { java.io.File(it, "src/main/assets/native-locales.json") }.first { it.isFile }
        val catalog = org.json.JSONObject(file.readText(Charsets.UTF_8))
        val key = dev.hermes.android.ui.normalized(IN_CALL_PROMPT_CHANNEL_NAME)
        assertEquals(16, catalog.length())
        for (language in catalog.keys()) {
            val name = catalog.getJSONObject(language).optString(key)
            assertTrue("$language names the channel", name.isNotBlank() && name.length <= 40)
            if (language != "en") assertNotEquals("$language is translated", IN_CALL_PROMPT_CHANNEL_NAME, name)
        }
        assertTrue(Regex("[؀-ۿ]").containsMatchIn(catalog.getJSONObject("ar").getString(key)))
    }

    @Test fun theWorkingTimerStartsAtZeroOnAPhoneWhoseClockIsNotHermes() {
        val now = 1_800_000_000_000L
        assertEquals("phone three minutes fast", now, phoneTime(now - 180_000, offset = -180_000, now = now))
        assertEquals("phone three minutes slow, work a minute old", now - 60_000, phoneTime(now + 120_000, offset = 180_000, now = now))
        assertEquals("no start time was sent", now, phoneTime(0, offset = -180_000, now = now))
    }
}
