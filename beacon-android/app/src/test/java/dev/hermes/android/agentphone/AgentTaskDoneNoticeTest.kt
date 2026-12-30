package dev.hermes.android.agentphone

import dev.hermes.android.push.NoticeBadge
import dev.hermes.android.push.noticeBadge
import dev.hermes.android.push.noticeReadsRoute
import dev.hermes.android.push.noticeShowsWords
import dev.hermes.android.push.notificationChannel
import dev.hermes.android.push.previewReadNeeded
import dev.hermes.android.push.previewReadWanted
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 246: one notification when a phone task is done, couldn't finish, or the phone is ready to set up, read from the authenticated task detail. */
class AgentTaskDoneNoticeTest {
    private fun route(id: Any? = "task-1", state: Any? = "completed", steps: Any? = 14, message: Any? = ABSENT) = JSONObject().apply {
        put("task", JSONObject().apply {
            if (message !== ABSENT) put("message", message)
            if (id !== ABSENT) put("id", id)
            if (state !== ABSENT) put("state", state)
            if (steps !== ABSENT) put("steps", steps)
            put("started_at", 1_800_000_000)
        })
    }

    private fun source(path: String): String {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }
        return File(root, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")
    }

    @Test fun taskDetailParsesOnlyTerminalStatesWithValidIdsAndStepCounts() {
        for (state in listOf("completed", "failed", "ready")) {
            val parsed = parseAgentPhoneTaskDone(route(state = state))
            assertEquals(AgentPhoneTaskDone("task-1", state, 14), parsed)
        }
        assertEquals(AgentPhoneTaskDone("A_b-9", "completed", 0), parseAgentPhoneTaskDone(route(id = "A_b-9", steps = 0)))
        assertEquals(1_000_000, parseAgentPhoneTaskDone(route(steps = 1_000_000))?.steps)

        assertNull(parseAgentPhoneTaskDone(null))
        assertNull(parseAgentPhoneTaskDone(JSONObject()))
        assertNull(parseAgentPhoneTaskDone(JSONObject().put("task", "not an object")))
        for (id in listOf(ABSENT, "", "../stop", "two words", "x".repeat(101), 7, JSONObject.NULL))
            assertNull("id: $id", parseAgentPhoneTaskDone(route(id = id)))
        // Cancelled: the owner's own Stop posts nothing, from an older Hermes too.
        for (state in listOf(ABSENT, "cancelled", "running", "done", "Completed", 1, JSONObject.NULL))
            assertNull("state: $state", parseAgentPhoneTaskDone(route(state = state)))
        for (steps in listOf(ABSENT, -1, 1.5, 1_000_001, "14", JSONObject.NULL))
            assertNull("steps: $steps", parseAgentPhoneTaskDone(route(steps = steps)))
    }

    @Test fun onlyAVerifiedTaskSaysDoneAndAFailedOneSaysItCouldntFinish() {
        val done = AgentPhoneTaskDone("task-1", "completed", 14)
        assertEquals("Done on Beacon's phone · 14 steps", agentPhoneTaskDoneTitle(done, "Beacon") { it })
        assertEquals("Done on Beacon's phone", agentPhoneTaskDoneTitle(done.copy(steps = 0), "Beacon") { it })
        val failed = requireNotNull(parseAgentPhoneTaskDone(route(state = "failed", message = "Approval expired.")))
        assertEquals("Couldn't finish · Open", agentPhoneTaskDoneTitle(failed, "Beacon") { it })
        assertEquals("Approval expired.", failed.reason)
        assertEquals("Beacon's phone is ready · Set it up", agentPhoneTaskDoneTitle(done.copy(state = "ready", steps = 0), "Beacon") { it })
    }

    @Test fun aReasonIsOnlyOneOfThePluginsOwnLines() {
        for (message in listOf(ABSENT, "Call +1 555 0100 now", 7, JSONObject.NULL)) assertNull("$message", parseAgentPhoneTaskDone(route(state = "failed", message = message))?.reason)
        assertNull("a done task has no reason", parseAgentPhoneTaskDone(route(message = "Approval expired."))?.reason)
    }

    @Test fun theReadyNoticeOpensThePhonesOwnPage() {
        assertEquals("beacon://agent-phone", AGENT_PHONE_DEEP_LINK)
        assertTrue("Uri.parse(AGENT_PHONE_DEEP_LINK), context, BeaconActivity::class.java" in source("push/NativeActivity.kt"))
        val activity = source("BeaconActivity.kt").substringAfter("it.host.equals(\"agent-phone\", true) }?.let {").substringBefore("}")
        assertTrue("pendingSettingsPage = dev.hermes.android.ui.AGENT_PHONE_ROUTE" in activity)
    }

    @Test fun titleTranslatesBothTemplatesAndFillsTheAssistantsName() {
        val translate = mapOf("Done on {name}'s phone" to "Fatto su {name}", "{0} steps" to "{0} passaggi")
        assertEquals("Fatto su Beacon · 14 passaggi", agentPhoneTaskDoneTitle(AgentPhoneTaskDone("t", "completed", 14), "Beacon") { translate[it] ?: it })
        assertEquals("Done on Beacon's phone · 1 step", agentPhoneTaskDoneTitle(AgentPhoneTaskDone("t", "completed", 1), "Beacon") { it })
    }

    @Test fun theDetailReadAlwaysHappensEvenWhenThePushCarriedWordsAndKeepsTheMessageTextSwitchHonest() {
        assertTrue(previewReadWanted("agent_phone_task_done", showMessageText = false))
        assertTrue(noticeShowsWords("agent_phone_task_done", showMessageText = false))
        assertTrue(noticeReadsRoute("agent_phone_task_done", showMessageText = false))
        assertTrue(previewReadNeeded("agent_phone_task_done", showMessageText = false, carried = true))
        assertTrue(previewReadNeeded("agent_phone_task_done", showMessageText = false, carried = false))
        assertTrue(previewReadNeeded("agent_phone_task_done", showMessageText = true, carried = true))
        assertEquals("hermes-tasks", notificationChannel("agent_phone_task_done"))
        assertEquals(NoticeBadge.Done, noticeBadge("agent_phone_task_done"))
    }

    @Test fun pushCarriesNoTaskContentAndTheNotificationUsesTheExistingActivityPathOnce() {
        val preview = source("push/NotificationPreviewJob.kt")
        assertTrue(preview.contains("val route = if (carried != null && !carriedNeedsDetail(kind)) carried else run {"))
        assertTrue(preview.contains("if (kind == \"agent_phone_task_done\" && validOpaque(activityRef))"))
        val taskDoneBranch = preview.indexOf("if (kind == \"agent_phone_task_done\" && validOpaque(activityRef))")
        val wordsGate = preview.indexOf("if (!noticeShowsWords(")
        assertTrue(taskDoneBranch in 1 until wordsGate)

        val native = source("push/NativeActivity.kt")
        val branch = native.substring(
            native.indexOf("if (kind == \"agent_phone_task_done\")"),
            native.indexOf("val ownTag = activityTag(source, activity)", native.indexOf("if (kind == \"agent_phone_task_done\")")),
        )
        assertTrue(branch.contains("val task = parseAgentPhoneTaskDone(route) ?: return"))
        assertTrue(branch.contains("agentPhoneTaskDoneTitle(task, dev.hermes.android.data.currentAssistantName) { serviceText(context, it) }"))
        assertTrue(branch.contains("serviceText(context, task.reason ?: \"Open Beacon to see it.\")"))
        assertTrue("a failed task wears the alert badge", branch.contains("if (task.state == \"failed\") \"failed\" else kind") && noticeBadge("failed") == NoticeBadge.Alert)
        assertTrue(branch.contains("activityTag(source, activity)") && branch.contains("notificationChannel(kind)"))
        assertTrue("the Done tap opens the phone activity log", branch.contains("AgentPhoneLogActivity.intent(context, null)"))
        assertFalse("the Done tap no longer routes into a missing chat", branch.contains("activityTap(context, source, event)"))
        assertTrue(branch.contains(".setOngoing(false).setAutoCancel(true)"))
        assertTrue(branch.contains("app.push.postArrival(source, event) { manager.notify("))
        for (forbidden in listOf("optString(\"title\"", "optString(\"body\"", "optJSONObject(\"preview\"", "string(\"task\""))
            assertTrue("push content must not be painted: $forbidden", !branch.contains(forbidden))

        val service = source("push/BeaconMessagingService.kt")
        val start = service.indexOf("internal fun receivePush(")
        val end = service.indexOf("internal fun notificationChannel(", start)
        val receive = service.substring(start, if (end > start) end else service.length)
        assertTrue(receive.contains("if (nativeKind == \"agent_phone_task_done\")"))
        val handled = receive.indexOf("if (nativeKind == \"agent_phone_task_done\")")
        val allowList = receive.indexOf("if (nativeKind !in setOf(")
        assertTrue(handled in 1 until allowList)
        val taskPush = receive.substring(handled, allowList)
        assertTrue(taskPush.contains("alertsPresentable(context)"))
        assertTrue(taskPush.contains("hasArrived(source, event)"))
        assertTrue(taskPush.contains("fetchPreview(nativeKind)"))
    }

    @Test fun noticeWordsIncludeEveryTitleAndTheStepTemplate() {
        assertTrue("Done on {name}'s phone" in AgentApprovalNoticeWords)
        assertTrue("Couldn't finish · Open" in AgentApprovalNoticeWords)
        assertTrue("{name}'s phone is ready · Set it up" in AgentApprovalNoticeWords)
        assertFalse(AgentApprovalNoticeWords.any { it.startsWith("Ready on") })
        assertTrue("1 step" in AgentApprovalNoticeWords && "{0} steps" in AgentApprovalNoticeWords)
    }

    private companion object {
        val ABSENT = Any()
    }
}
