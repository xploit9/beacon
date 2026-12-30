package dev.hermes.android.push

import dev.hermes.android.core.Scope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 428: Android 16's segmented Live Update caps segments, marks approvals and updates at most once every 15 seconds. */
class LiveUpdateSegmentTest {
    private val scope = Scope("https://example.com", "owner", "default")
    private val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }
    private fun source(path: String) = File(root, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    private fun route(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply { pairs.forEach { (key, value) -> put(key, value) } }

    @Test fun segmentCountIsCappedAtNineAndNeverNegative() {
        assertEquals(0, liveUpdateSegmentCount(-5))
        assertEquals(0, liveUpdateSegmentCount(0))
        assertEquals(1, liveUpdateSegmentCount(1))
        assertEquals(3, liveUpdateSegmentCount(3))
        assertEquals(9, liveUpdateSegmentCount(9))
        // Android draws ten pieces at most; the bar adds the open one. With eleven it draws one plain bar.
        for (tools in listOf(10, 11, Int.MAX_VALUE)) assertEquals("$tools tools", 10, liveUpdateSegmentCount(tools) + 1)
    }

    @Test fun anApprovalIsMarkedAtThePiecesDoneByThen() {
        assertEquals(listOf(3), liveUpdateMarks(emptyList(), 3))
        assertEquals(listOf(3, 5), liveUpdateMarks(listOf(3), 5))
        assertEquals("two approvals at one place are one mark", listOf(3), liveUpdateMarks(listOf(3), 3))
        assertEquals("Android leaves out a point at the very start", listOf(1), liveUpdateMarks(emptyList(), 0))
        assertEquals("Android draws four; the newest stay", listOf(2, 4, 6, 8), liveUpdateMarks(listOf(1, 2, 4, 6), 8))
    }

    @Test fun segmentCountReadsOnlyAWholeNonNegativeToolCount() {
        assertEquals(0, liveUpdateSegments(null))
        assertEquals(0, liveUpdateSegments(JSONObject()))
        assertEquals(0, liveUpdateSegments(route("tool_count" to 0)))
        assertEquals(3, liveUpdateSegments(route("tool_count" to 3)))
        assertEquals(9, liveUpdateSegments(route("tool_count" to 23)))
        assertEquals(9, liveUpdateSegments(route("tool_count" to Int.MAX_VALUE)))
        for (bad in listOf(-1, 1.5, 1e20, Int.MAX_VALUE.toLong() + 1, "3", true, JSONObject.NULL))
            assertEquals("bad tool_count: $bad", 0, liveUpdateSegments(route("tool_count" to bad)))
    }

    @Test fun theThrottleAllowsTheFirstUpdateThenOneEveryFifteenSeconds() {
        assertTrue(liveUpdateAllowed(0L, 0L))
        assertTrue(liveUpdateAllowed(-1L, 0L))
        assertTrue(liveUpdateAllowed(1_000L, 1_000L + LIVE_UPDATE_MIN_INTERVAL_MS))
        assertFalse(liveUpdateAllowed(1_000L, 1_000L + LIVE_UPDATE_MIN_INTERVAL_MS - 1))
        assertFalse(liveUpdateAllowed(1_000L, 1_000L))
        assertFalse("a backward clock never earns another update", liveUpdateAllowed(1_000L, 999L))
        assertEquals(15_000L, LIVE_UPDATE_MIN_INTERVAL_MS)
    }

    @Test fun aLaterDetailCanOnlyAddSegmentsNeverShrinkTheBar() {
        assertEquals(3, nextLiveUpdateSegments(-1, route("tool_count" to 3)))
        assertEquals(5, nextLiveUpdateSegments(5, route("tool_count" to 3)))
        assertEquals(5, nextLiveUpdateSegments(5, null))
        assertEquals(9, nextLiveUpdateSegments(99, null))
        assertEquals(9, nextLiveUpdateSegments(0, route("tool_count" to 25)))
        assertEquals(6, nextLiveUpdateSegments(4, route("tool_count" to 6)))
        assertEquals(3, nextLiveUpdateSegments(0, route("tool_count" to 3)))
    }

    @Test fun theRefreshMatchesOnlyItsOwnOwnerProfileEventActivityAndKind() {
        fun good() = route("source_ref" to "source", "event_id" to "event", "owner_id" to "owner", "profile" to "default",
            "activity_ref" to "activity", "kind" to "working")
        assertTrue(matchesWorkingRoute(good(), "source", "event", "activity", scope))
        for (field in listOf("source_ref", "event_id", "owner_id", "profile", "activity_ref", "kind")) {
            val changed = good().put(field, if (field == "kind") "completion" else "other")
            assertFalse(field, matchesWorkingRoute(changed, "source", "event", "activity", scope))
        }
        assertFalse(matchesWorkingRoute(JSONObject(), "source", "event", "activity", scope))
        assertFalse(matchesWorkingRoute(good(), "source", "event", "activity", scope.copy(profile = "work")))
        assertFalse(matchesWorkingRoute(good(), "source", "event", "activity", scope.copy(owner = "other")))
    }

    @Test fun onlyAndroid16AndLaterUseTheSegmentedStyle() {
        assertFalse(liveUpdateSupported(35))
        assertTrue(liveUpdateSupported(36))
        assertTrue(liveUpdateSupported(37))
        assertFalse(liveUpdateSupported(0))
    }

    @Test fun aRequestWhileRunningBecomesOneFollowUpAndAFailedScheduleIsReported() {
        var pending = false
        var schedules = 0
        var failures = 0
        var result = true
        val delays = mutableListOf<Long>()
        val chain = LiveUpdateChain<Unit>(
            pending = { pending },
            schedule = { _, delayMs -> delays += delayMs; schedules++; result },
            onFailure = { failures++ },
        )

        chain.ensure(Unit)
        assertEquals(1, schedules)
        assertEquals(listOf(LIVE_UPDATE_MIN_INTERVAL_MS), delays)
        pending = true
        chain.ensure(Unit)
        assertEquals("a pending job is not rescheduled", 1, schedules)
        pending = false

        chain.started()
        chain.ensure(Unit)
        chain.ensure(Unit)
        assertEquals("requests made while the job runs wait for it", 1, schedules)
        chain.finished(Unit, again = false, delayMs = 60_000L)
        assertEquals("any number of requests during a run makes one follow-up", 2, schedules)
        assertEquals(60_000L, delays.last())

        chain.started()
        chain.ensure(Unit)
        chain.finished(Unit, again = true)
        assertEquals("still-active work gets one more run", 3, schedules)
        assertEquals(LIVE_UPDATE_MIN_INTERVAL_MS, delays.last())

        chain.started()
        chain.finished(Unit, again = false)
        assertEquals("finishing with nothing active or requested schedules nothing", 3, schedules)

        result = false
        chain.started()
        chain.finished(Unit, again = true)
        assertEquals("failed scheduling is still attempted and reported", 4, schedules)
        assertEquals(1, failures)
        result = true

        chain.started()
        chain.ensure(Unit)
        chain.stopped()
        chain.finished(Unit, again = false)
        assertEquals("a stopped job drops its pending request", 4, schedules)
    }

    @Test fun unchangedRefreshesBackOffToSixtySecondsAndResetOnAChange() {
        assertEquals(30_000L, nextLiveUpdateDelayMs(15_000L, changed = false))
        assertEquals(60_000L, nextLiveUpdateDelayMs(30_000L, changed = false))
        assertEquals(60_000L, nextLiveUpdateDelayMs(60_000L, changed = false))
        assertEquals(15_000L, nextLiveUpdateDelayMs(60_000L, changed = true))
        assertEquals(15_000L, nextLiveUpdateDelayMs(15_000L, changed = true))
        assertEquals(LIVE_UPDATE_MIN_INTERVAL_MS, nextLiveUpdateDelayMs(1L, changed = false))
    }

    @Test fun everyStaticJobSchedulerIdUnderPushIsUnique() {
        val ids = mutableMapOf<Int, String>()
        val duplicates = mutableListOf<String>()
        val patterns = listOf(Regex("""\b(?:JOB_)?ID\s*=\s*(\d+)"""), Regex("""JobInfo\.Builder\((\d+)"""))
        File(root, "src/main/java/dev/hermes/android/push").listFiles { file -> file.name.endsWith(".kt") }!!.forEach { file ->
            val text = file.readText()
            patterns.forEach { pattern ->
                pattern.findAll(text).forEach { match ->
                    val id = match.groupValues[1].toInt()
                    val previous = ids.put(id, file.name)
                    if (previous != null && previous != file.name) duplicates += "$id in $previous and ${file.name}"
                }
            }
        }
        assertTrue(ids.containsKey(7244) && ids.containsKey(7243))
        assertEquals("duplicate static JobScheduler ids: $duplicates", emptyList<String>(), duplicates)
    }

    @Test fun platformStyleAndSchedulingStayBehindTheSdkGuard() {
        val update = source("push/LiveUpdate.kt")
        val refresh = update.substringAfter("internal suspend fun refreshActiveLiveUpdates")
        assertTrue(update.contains("if (liveUpdateSupported(Build.VERSION.SDK_INT)) {"))
        assertTrue(update.contains("chain.ensure(context)"))
        assertTrue(update.contains("private const val JOB_ID = 7244"))
        assertTrue(update.contains("if (running) { requested = true; return }"))
        assertTrue(update.contains("scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS"))
        assertTrue(update.contains("Android could not schedule the live progress refresh"))
        assertEquals(15_000L, LIVE_UPDATE_MIN_INTERVAL_MS)
        assertEquals(60_000L, LIVE_UPDATE_MAX_INTERVAL_MS)
        assertTrue("unchanged refreshes back off to sixty seconds", update.contains("60_000L"))
        assertFalse("periodic Live Update never bootstraps or re-signs in", refresh.contains("client.bootstrap()"))
        assertTrue("the periodic read uses the bound native request", refresh.contains("client.nativeRequest(\"/api/plugins/beacon/mobile/notifications/events/\$event\")"))
        assertTrue("permanent 4xx stops the refresh chain", refresh.contains("error.status !in 400..499"))
        assertTrue(update.contains("extras.getString(\"native_work_event\").orEmpty().ifBlank { extras.getString(\"native_event\").orEmpty() }"))
        assertTrue(update.contains("if (segments > previous && liveUpdateAllowed(last, now))"))
        assertTrue(update.contains("if (!liveUpdateSupported(Build.VERSION.SDK_INT)) return LiveUpdateRun(false, false)"))
        assertTrue(update.contains("return LiveUpdateRun((retry || supported) && hasActiveLiveUpdate(context), changed)"))
        val finished = update.indexOf("jobFinished(params, false)")
        val rescheduled = update.indexOf("chain.finished(this@LiveUpdateRefreshJob, again, delayMs)", finished)
        assertTrue("the next refresh is scheduled only after the running job finishes", finished > 0 && rescheduled > finished)

        val style = source("push/LiveUpdateSdk36.kt")
        assertTrue(style.contains("@RequiresApi(36)"))
        assertTrue(style.contains("Notification.ProgressStyle()"))
        assertTrue(style.contains("val total = count + 1"))
        assertTrue(style.contains("setProgressSegments(List(total) { index ->"))
        assertTrue(style.contains("Notification.ProgressStyle.Segment(1).setId(index).setColor(BEACON_NOTICE_GOLD)"))
        assertTrue(style.contains(".setProgress(count)"))

        val native = source("push/NativeActivity.kt")
        assertTrue(native.contains("if (Build.VERSION.SDK_INT >= 36 && segments > 0 && !waiting) LiveUpdateSdk36.apply(builder, segments, marks)"))
        assertTrue(native.contains("if (kind == \"working\" && verifiedOwn && Build.VERSION.SDK_INT >= 36) LiveUpdateRefreshJob.ensure(context)"))
        assertTrue(native.contains("val advance = wanted > oldSegments && (approval || liveUpdateAllowed(oldAt, now))"))
        assertTrue(native.contains("putInt(\"native_live_segments\", segments)"))
        assertTrue(native.contains("putLong(\"native_live_update_at\", updatedAt)"))
        assertTrue(native.contains("applyLiveProgress(builder, previous, route)"))

        val manifest = File(root, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("<service android:name=\".push.LiveUpdateRefreshJob\" android:exported=\"false\" android:permission=\"android.permission.BIND_JOB_SERVICE\" />"))
    }
}
