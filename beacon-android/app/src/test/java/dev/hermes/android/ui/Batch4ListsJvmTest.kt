package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.AttachmentLimits
import dev.hermes.android.data.NativeInboxItem
import dev.hermes.android.data.NativeInboxPage
import dev.hermes.android.data.attachmentLimitBytes
import dev.hermes.android.tasks.SCHEDULE_EFFORT_FIELD
import dev.hermes.android.tasks.scheduleModelValue
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lists batch 4: one Tasks destination, effort UI, Inbox page helpers and Files view/cache helpers. */
class Batch4ListsJvmTest {
    @Test fun fiveTilesKeepTasksAndBotModeCompatibility() {
        assertEquals(listOf("Vault", "Schedules", "Bots", "Kanban", "Settings"), navigationTiles)
        assertEquals(listOf("Vault", "Schedules", "Bots", "Memory", "Settings"), navigationTilesFor(true))
        assertEquals(listOf("Board", "Schedules"), TasksTabs)
        assertEquals("Schedules", DefaultTasksTab)
        assertEquals(NavigationRoute("Tasks", tasksTab = "Schedules"), navigationRoute("Cron"))
        assertEquals(NavigationRoute("Tasks", tasksTab = "Schedules"), navigationRoute("Schedules"))
        assertEquals(NavigationRoute("More", "Bots"), navigationRoute("Bots"))
        assertEquals(NavigationRoute("Tasks", tasksTab = "Board"), navigationRoute("Kanban"))
        assertTrue("Bots" in navigationTiles && "Kanban" in navigationTiles)
    }

    @Test fun normalAndBotModeEachKeepExactlyFiveTiles() {
        assertEquals(5, navigationTiles.size)
        assertEquals(5, navigationTilesFor(true).size)
        assertEquals(listOf("Vault", "Schedules", "Bots", "Memory", "Settings"), navigationTilesFor(true))
    }

    private val models = json(
        "groups" to JSONArray(listOf(
            json(
                "provider_id" to "fixture",
                "provider" to "Fixture",
                "models" to JSONArray(listOf(json("id" to "model-a", "label" to "Model A"), json("id" to "model-b", "label" to "Model B"))),
                "capabilities" to json(
                    "model-a" to json("reasoning_efforts" to JSONArray(listOf("low", "medium")), "can_disable_reasoning" to true),
                    "model-b" to json("reasoning_efforts" to JSONArray(listOf("high")), "can_disable_reasoning" to false),
                ),
            ),
        )),
    )

    @Test fun scheduleEffortMenuFollowsThePickedModelAndKeepsTheSavedLevel() {
        val words = ScheduleEffortWords()
        val first = scheduleEffortFieldOptions(models, scheduleModelValue("fixture", "model-a"), "medium", words)
        assertEquals(listOf("", "none", "low", "medium"), first.options)
        assertEquals("Same as chat", first.labels[""])
        assertEquals("None", first.labels["none"])
        assertEquals("Low", first.labels["low"])
        assertEquals("Medium", first.labels["medium"])
        assertEquals("", first.options.first())

        // A saved level the new model no longer offers stays visible, marked, and is never cleared by the model change.
        val second = scheduleEffortFieldOptions(models, scheduleModelValue("fixture", "model-b"), "medium", words)
        assertEquals(listOf("", "medium", "high"), second.options)
        assertEquals("Medium (Unavailable)", second.labels["medium"])
        assertEquals("High", second.labels["high"])
        assertTrue(second.offered.single { it.id == "medium" }.offered.not())
        assertEquals("medium", second.selected)
        assertEquals(SCHEDULE_EFFORT_FIELD, "_effort_choice")
    }

    @Test fun noTwoScheduleThinkingLevelsCarryTheSameName() {
        val all = json("provider" to "fixture", "model" to "model-c", "groups" to JSONArray().put(json("provider_id" to "fixture",
            "capabilities" to json("model-c" to json("reasoning_efforts" to JSONArray(listOf("minimal", "low", "medium", "high", "xhigh", "max")))))))
        fun menu(saved: String) = scheduleEffortFieldOptions(all, "", saved, ScheduleEffortWords())
        assertEquals(listOf("", "minimal", "low", "medium", "high", "xhigh", "max"), menu("").options)
        // Every offered level stands once under its own name; the saved level keeps its place too.
        assertEquals(listOf("", "minimal", "low", "medium", "high", "xhigh", "max"), menu("low").options)
        for (saved in listOf("", "low", "minimal")) assertEquals(menu(saved).labels.size, menu(saved).labels.values.toSet().size)
    }

    @Test fun pinnedScheduleSummaryUsesReadableModelAndEffortWords() {
        val words = ScheduleEffortWords()
        assertEquals("Model A · Medium", schedulePinnedSummary(models, "fixture", "model-a", "medium", words))
        assertEquals("High", schedulePinnedSummary(models, "", "", "high", words))
        assertEquals("Model B", schedulePinnedSummary(models, "fixture", "model-b", "", words))
        assertEquals("gone-model (Unavailable)", schedulePinnedSummary(models, "fixture", "gone-model", "", words))
        assertEquals("", schedulePinnedSummary(models, "", "", "", words))
        assertEquals("model-a · Medium", schedulePinnedSummary(null, "fixture", "model-a", "medium", words))
    }

    @Test fun onlyASchedulesRunIntoTheInboxAsksForTheInboxAgain() {
        fun job(id: String, deliver: String, last: String, next: String) = json("id" to id, "deliver" to deliver, "last_run_at" to last, "next_run_at" to next, "enabled" to true, "state" to "scheduled")
        fun crons(vararg jobs: JSONObject) = json("jobs" to JSONArray(jobs.toList()))
        val elsewhere = job("a", "phone", "2026-12-29T09:00:00+00:00", "2026-12-29T09:30:00+00:00")
        val filed = job("b", "phone, inbox", "2026-12-29T09:00:00+00:00", "2026-12-29T10:00:00+00:00")
        assertEquals("", inboxRuns(null))
        assertEquals("", inboxRuns(crons(elsewhere)))
        assertNotEquals("only its failures go into the Inbox", "", inboxRuns(crons(job("c", "phone", "2026-12-29T09:00:00+00:00", "").put("failure_deliver", "phone, Inbox"))))
        assertEquals(inboxRuns(crons(filed)), inboxRuns(crons(filed, job("a", "phone", "2026-12-29T09:30:00+00:00", ""))))
        assertNotEquals(inboxRuns(crons(filed)), inboxRuns(crons(job("b", "phone, inbox", "2026-12-29T10:00:01+00:00", ""))))
        fun outcome(value: String) = crons(filed.put("last_status", "error").put("latest_execution", json("delivery_outcome" to value)))
        val queued = inboxRuns(outcome("queued"))
        assertTrue("a failed run's report still waits in Hermes' queue", inboxRunsNow(outcome("queued")))
        assertNotEquals("filing it moves nothing but the outcome", queued, inboxRuns(outcome("delivered")))
        assertFalse(inboxRunsNow(crons(elsewhere.put("live_execution", json("id" to "x")), filed)))
        val ended = inboxRuns(crons(filed))
        assertTrue(inboxRunsNow(crons(filed.put("live_execution", json("id" to "x")))))
        assertNotEquals("a run sent without the queue is filed while its live mark still stands", ended, inboxRuns(crons(filed)))
        filed.remove("live_execution"); elsewhere.remove("live_execution")
        assertEquals(java.time.Instant.parse("2026-12-29T10:00:00Z"), nextInboxRun(crons(elsewhere, filed)))
        assertNull(nextInboxRun(crons(elsewhere)))
    }

    @Test fun readingOneInboxRowDoesNotCopyOtherRowsOrEditTheSavedPage() {
        val first = json("session_id" to "a", "unread" to true)
        val second = json("session_id" to "b", "unread" to true)
        val page = json("items" to JSONArray().put(first).put(second), "unread_count" to 2)
        val opened = inboxMarkedRead(page, "a")
        assertTrue(first.getBoolean("unread"))
        assertEquals(2, inboxUnreadCount(page))
        assertFalse(opened.getJSONArray("items").getJSONObject(0).getBoolean("unread"))
        assertTrue(second === opened.getJSONArray("items").getJSONObject(1))
        assertEquals(1, inboxUnreadCount(opened))
    }

    @Test fun inboxPageRoundTripsAndInboxMarkedReadKeepsTheBadgeAndRowAgreeing() {
        val page = NativeInboxPage(
            listOf(
                NativeInboxItem("s-1", "j-1", "Morning summary", 10.5, "First synthetic preview", unread = true, running = false),
                NativeInboxItem("s-2", "j-2", "Evening summary", 20.25, "Second synthetic preview", unread = false, running = true),
            ),
            unreadCount = 3,
        )
        val stored = inboxJson(page)
        assertEquals(page, inboxPage(stored))
        assertEquals(3, inboxUnreadCount(stored))

        val marked = inboxMarkedRead(stored, "s-1")
        assertEquals(2, inboxUnreadCount(marked))
        assertFalse(inboxPage(marked)!!.items.first().unread)
        assertEquals("s-2", inboxPage(marked)!!.items.last().sessionId)
        // Opening an already-read row or marking the same row twice never decrements the count twice.
        assertEquals(2, inboxUnreadCount(inboxMarkedRead(marked, "s-1")))
        assertEquals(3, inboxUnreadCount(inboxMarkedRead(stored, "s-2")))
        assertEquals(10_500L, inboxDeliveredMillis(10.5))
        assertEquals(20_250L, inboxDeliveredMillis(20.25))
        assertEquals(1_700_000_000_000L, inboxDeliveredMillis(1_700_000_000_000.0))
    }

    @Test fun imageNamesAndThumbnailsNeedUnmeteredNetwork() {
        fun entry(name: String, folder: Boolean = false) = json("name" to name, "path" to "/synthetic/$name", "is_directory" to folder)
        val twoOfFive = listOf(entry("one.png"), entry("two.JPG"), entry("notes.md"), entry("brief.pdf"), entry("folder", folder = true))
        assertFalse(isImageFileName("notes.md"))
        assertTrue(isImageFileName("Photo.WEBP"))

        assertTrue(thumbnailAutoFetchAllowed(internet = true, unmetered = true))
        assertFalse(thumbnailAutoFetchAllowed(internet = false, unmetered = true))
        assertFalse(thumbnailAutoFetchAllowed(internet = true, unmetered = false))
        assertEquals(1, thumbnailSampleSize(100, 100, 120))
        assertEquals(8, thumbnailSampleSize(4000, 3000, 288))
        assertEquals(8, thumbnailSampleSize(12000, 200, 288))
        assertEquals(1, thumbnailSampleSize(0, 100, 288))

        val scope = Scope("https://fixture.invalid", "owner-a", "default")
        val key = fileThumbnailKey(scope, "/synthetic/one.png", 120, 99)
        assertEquals(key, fileThumbnailKey(scope, "/synthetic/one.png", 120, 99))
        assertTrue(key.contains("fixture.invalid") && key.contains("one.png") && key.contains("default"))
        assertNotEquals(key, fileThumbnailKey(scope.copy(profile = "work"), "/synthetic/one.png", 120, 99))
        assertNotEquals(key, fileThumbnailKey(scope, "/synthetic/two.png", 120, 99))
        assertNotEquals(key, fileThumbnailKey(scope, "/synthetic/one.png", 121, 99))

        val limits = AttachmentLimits(frameBytes = 16L * 1024 * 1024, fileBytes = 20L * 1024 * 1024, imageBytes = 5L * 1024 * 1024)
        assertEquals(12L * 1024 * 1024, chatAttachmentDownloadLimit(false, limits, "report.pdf", "application/pdf"))
        assertEquals(attachmentLimitBytes(limits, "report.pdf", "application/pdf"), chatAttachmentDownloadLimit(true, limits, "report.pdf", "application/pdf"))
        assertEquals(attachmentLimitBytes(limits, "photo.jpg", "image/jpeg"), chatAttachmentDownloadLimit(true, limits, "photo.jpg", "image/jpeg"))
    }
}
