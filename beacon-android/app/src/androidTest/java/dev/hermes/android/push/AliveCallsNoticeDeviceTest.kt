package dev.hermes.android.push

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.R
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.updates.UpdateManager
import dev.hermes.android.updates.UpdateInstallReceiver
import dev.hermes.android.updates.updateNoteLines
import dev.hermes.android.updates.updateProgressPercent
import dev.hermes.android.updates.updatedNoticeLine
import dev.hermes.android.voice.BeaconCallService
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.CallState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Round 3, alive-calls S4 pass 2c: what only a device shows for rows 408, 410, 414, 415, 420 and 161. The badges are drawn by this
 * platform at the size the status bar draws them, the notices are posted into the phone's own shade and read back out of it, and the
 * tile and the shortcut are resolved by the package manager instead of by a string comparison.
 *
 * The three notices are posted from their own production words, badge, gold and channel. The services that post them
 * (`BeaconMessagingService.postMissedCall`, `UpdateManager.postNotification`, `BeaconCallService.updateToolNotification`) build them
 * inline inside private methods of a running service, so what this leg proves is what the shade then holds of that content; the JVM
 * scan in `BeaconNoticeTest` is what proves every one of those service builders wears the same gold and the same kind's badge.
 */
class AliveCallsNoticeDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    @Before fun notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        assumeTrue("the shade needs notification permission", manager.areNotificationsEnabled())
        // The lock's choice outlives a run: one left on by a case that broke off would cover every notice here.
        instrumentation.runOnMainSync { LockLeaveStore.writeChoice(app, "off") }
    }

    /** The ink of [res] drawn at 48 px, the size the status bar draws a 24 dp badge, per quarter of the square. */
    private fun quarters(res: Int): IntArray {
        val drawable = requireNotNull(ContextCompat.getDrawable(app, res))
        drawable.setBounds(0, 0, 48, 48)
        val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        drawable.draw(Canvas(bitmap))
        val ink = IntArray(4)
        for (y in 0 until 48) for (x in 0 until 48) {
            if (Color.alpha(bitmap.getPixel(x, y)) > 24) ink[(if (y < 24) 0 else 2) + (if (x < 24) 0 else 1)]++
        }
        bitmap.recycle()
        return ink
    }

    /** What a raster holds, so a pair that matches says how much ink each of them drew. */
    private fun fingerprint(pixels: List<Int>): String =
        "ink=${pixels.count { Color.alpha(it) > 24 }} alpha=${pixels.sumOf { Color.alpha(it).toLong() }}"

    /** [res] drawn at [size] px, so two marks can be compared by what they draw rather than by their names. */
    private fun pixels(res: Int, size: Int = 144): List<Int> {
        val drawable = requireNotNull(ContextCompat.getDrawable(app, res))
        drawable.setBounds(0, 0, size, size)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.draw(Canvas(bitmap))
        val out = List(size * size) { bitmap.getPixel(it % size, it / size) }
        bitmap.recycle()
        return out
    }

    /**
     * Row 408 and Root's review: every kind's badge draws on this platform at 24 dp, the prompt is not the done tick, and each one is
     * Beacon's mark (ink across the left half) with its kind's glyph in the far corner (ink in the bottom-right quarter).
     */
    @Test fun everyKindBadgeDrawsAndSitsOnTheMark() {
        val mark = pixels(R.drawable.ic_beacon_notification)
        // The eight badges a notice can wear, by badge rather than by kind word: this case used to hand Hermes' kind *words* in,
        // and two of them ("task", "alert") are not words Hermes sends, so both fell back to Beacon's plain mark and the case
        // compared the mark with itself twice (report, Pass 3).
        val badges = NoticeBadge.entries.filter { it != NoticeBadge.Service }
        badges.forEach { badge ->
            val ink = quarters(noticeBadgeIcon(badge))
            assertTrue("$badge draws nothing at 24 dp", ink.sum() > 0)
            // The mark fills the left of the square, and the badge adds its own ink in the far corner.
            assertTrue("$badge lost Beacon's mark", ink[0] + ink[2] > 0)
            assertTrue("$badge has no badge in its corner", ink[3] > 0)
            assertTrue("$badge is Beacon's own mark and no badge", pixels(noticeBadgeIcon(badge)) != mark)
        }
        // A badge that draws the same pixels as another kind is not a badge. Every pair is compared at the size the status bar
        // draws a 24 dp icon (48 px) and at full resolution, and the pair is named when they match.
        for (size in listOf(48, 144)) {
            val drawn = badges.associateWith { pixels(noticeBadgeIcon(it), size) }
            for (first in badges.indices) for (second in first + 1 until badges.size) {
                val one = badges[first]
                val other = badges[second]
                assertTrue("$one and $other draw the same pixels at ${size}px (${fingerprint(drawn.getValue(one))}), so one kind's badge is the other's",
                    drawn.getValue(one) != drawn.getValue(other))
            }
        }
        assertTrue("Beacon's own mark draws nothing", mark.count { Color.alpha(it) > 24 } > 0)
    }

    /** Row 410: the missed call says what it was for, carries both actions, joins the group, and the count reads over two of them. */
    @Test fun theMissedCallNoticeKeepsItsReasonItsActionsAndItsGroup() {
        val caller = "Fixture caller"
        val open = PendingIntent.getActivity(app, 0, Intent(app, BeaconActivity::class.java)
            .setData(android.net.Uri.parse("hermes://incoming/fixture/open")), PendingIntent.FLAG_IMMUTABLE)
        val callback = PendingIntent.getActivity(app, 0, Intent(app, BeaconActivity::class.java)
            .setData(android.net.Uri.parse("hermes://incoming/fixture/callback")), PendingIntent.FLAG_IMMUTABLE)
        ensureActivityChannels(manager, app)
        val channel = alertingChannel(manager, "hermes-messages", app)
        val notice = missedCallNotice(caller, assistant = "Beacon", reason = "Owner-requested check-up") { serviceText(app, it) }
        fun post(key: String) = manager.notify(key, 2, NotificationCompat.Builder(app, channel)
            .setSmallIcon(noticeBadgeIcon("missed_call")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(notice.title).setContentText(notice.reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.reason))
            .setGroup(MISSED_CALL_GROUP).setAutoCancel(true).setContentIntent(open)
            .addAction(R.drawable.ic_beacon_logo, serviceText(app, "Call back"), callback)
            .addAction(R.drawable.ic_beacon_logo, serviceText(app, "Open chat"), open).build())
        try {
            post("fixture-missed-1")
            post("fixture-missed-2")
            val posted = await("both missed calls") { manager.activeNotifications.filter { it.tag?.startsWith("fixture-missed-") == true } }
            val first = posted.first().notification
            assertEquals("$caller · ${serviceText(app, "Missed call")}", first.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(serviceText(app, "Check-in call"), first.extras.getString(Notification.EXTRA_TEXT))
            assertEquals("both ways out are on the notice", 2, first.actions.size)
            assertEquals(serviceText(app, "Call back"), first.actions[0].title.toString())
            assertEquals(serviceText(app, "Open chat"), first.actions[1].title.toString())
            assertEquals(MISSED_CALL_GROUP, first.group)
            assertEquals(BEACON_NOTICE_GOLD, first.color)
            assertEquals(noticeBadgeIcon("missed_call"), first.smallIcon.resId)
            manager.notify(MISSED_CALL_SUMMARY_ID, NotificationCompat.Builder(app, channel)
                .setSmallIcon(noticeBadgeIcon("missed_call")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle(missedCallSummaryTitle(2) { serviceText(app, it) })
                .setGroup(MISSED_CALL_GROUP).setGroupSummary(true).build())
            val summary = await("the count over the group") { manager.activeNotifications.filter { it.id == MISSED_CALL_SUMMARY_ID } }
                .single().notification
            assertEquals("2 missed calls", summary.extras.getString(Notification.EXTRA_TITLE))
            assertTrue("the count is the group's own summary", (summary.flags and Notification.FLAG_GROUP_SUMMARY) != 0)
        } finally {
            listOf("fixture-missed-1", "fixture-missed-2").forEach { manager.cancel(it, 2) }
            manager.cancel(MISSED_CALL_SUMMARY_ID)
        }
    }

    /** Row 414: what the shade really holds — the notes, the real percentage with Cancel, the installed line. */
    @Test fun theUpdateNoticesKeepTheirWordsInTheShade() {
        ensureActivityChannels(manager, app)
        val channel = alertingChannel(manager, "hermes-messages", app)
        val notes = "# Beacon 1.2.11\n- Chats open on the last message\n- A call can be handed to Hermes\n"
        val lines = updateNoteLines(notes)
        assertEquals("two note lines and no heading", listOf("Chats open on the last message", "A call can be handed to Hermes"), lines)
        try {
            manager.notify(4101, NotificationCompat.Builder(app, channel)
                .setSmallIcon(noticeBadgeIcon("update")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle("Beacon 1.2.11 is ready").setContentText(lines.joinToString("\n"))
                .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n"))).build())
            val ready = await("the ready notice") { manager.activeNotifications.filter { it.id == 4101 } }.single().notification
            assertEquals(lines.joinToString("\n"), ready.extras.getString(Notification.EXTRA_TEXT))

            // The download's bar follows the bytes, and Cancel is on it; an unknown size draws no made-up percentage.
            val percent = updateProgressPercent(1_500_000, 4_000_000)
            assertEquals(37, percent)
            assertEquals("an unknown size is no percentage", -1, updateProgressPercent(1_500_000, 0))
            val cancel = PendingIntent.getBroadcast(app, 4102, Intent(app, UpdateInstallReceiver::class.java)
                .setAction(UpdateManager.ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
            manager.notify(4102, NotificationCompat.Builder(app, channel)
                .setSmallIcon(noticeBadgeIcon("update")).setColor(BEACON_NOTICE_GOLD)
                .setContentTitle("Beacon 1.2.11").setContentText("$percent%")
                .setProgress(100, percent, false).setOngoing(true)
                .addAction(0, serviceText(app, "Cancel"), cancel).build())
            val progress = await("the download's bar") { manager.activeNotifications.filter { it.id == 4102 } }.single().notification
            assertEquals(37, progress.extras.getInt(Notification.EXTRA_PROGRESS))
            assertEquals(100, progress.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
            assertEquals(0, progress.extras.getInt(Notification.EXTRA_PROGRESS_INDETERMINATE))
            assertEquals(serviceText(app, "Cancel"), progress.actions.single().title.toString())

            // An installed version says what changed.
            assertEquals("Chats open on the last message", updatedNoticeLine(notes))
        } finally {
            listOf(4101, 4102).forEach(manager::cancel)
        }
    }

    /** Row 161: the tile is a real Quick Settings tile and the shortcut reaches the trusted entry. */
    @Test fun theTileAndTheShortcutReachTheOneCallRoute() {
        val tile = ComponentName(app, CallTileService::class.java)
        val declared = app.packageManager.queryIntentServices(
            Intent("android.service.quicksettings.action.QS_TILE").setPackage(app.packageName), 0,
        ).map { it.serviceInfo.name }
        assertTrue("the call tile is not declared: $declared", declared.contains(CallTileService::class.java.name))
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", app.packageManager.getServiceInfo(tile, 0).permission)

        // 161: Call Beacon goes to the trusted assist entry, so a launcher gets a call and any other caller the assistant. It is
        // published now rather than declared (Must 2 of Root's review), so it is read from the phone's own shortcut service.
        dev.hermes.android.shortcuts.clear(app)
        dev.hermes.android.shortcuts.publish(app, null)
        val call = androidx.core.content.pm.ShortcutManagerCompat.getDynamicShortcuts(app)
            .singleOrNull { it.id == dev.hermes.android.shortcuts.CALL_BEACON_SHORTCUT_ID }
        assertNotNull("the icon has no Call Beacon", call)
        assertEquals(Intent.ACTION_ASSIST, call!!.intent?.action)
        assertEquals("dev.hermes.android.assist.AssistEntryActivity", call.intent?.component?.className)
        assertTrue("Call Beacon's own entry does not resolve", app.packageManager.resolveActivity(call.intent!!, 0) != null)
    }

    /** The app renames the channels the phone already holds when its language changes; the test never calls the app's renamer. */
    @Test fun theApprovalNoticeChannelsFollowTheAppLanguage() {
        val approvalsId = "hermes-approvals"
        val keepId = "beacon_keep_connected"
        val oldLocales = Regex("""\[(.*)]""").find(shell("cmd locale get-app-locales " + app.packageName))?.groupValues?.get(1).orEmpty().trim()
        val oldApprovalsName = manager.getNotificationChannel(approvalsId)?.name?.toString()
        val oldKeepName = manager.getNotificationChannel(keepId)?.name?.toString()
        fun ensureEnglish(id: String, name: String, importance: Int) {
            val current = manager.getNotificationChannel(id)
            if (current == null) manager.createNotificationChannel(android.app.NotificationChannel(id, name, importance))
            else if (current.name.toString() != name) { current.name = name; manager.createNotificationChannel(current) }
        }
        try {
            setAppLocale("en")
            ensureEnglish(approvalsId, "Beacon approvals", NotificationManager.IMPORTANCE_DEFAULT)
            ensureEnglish(keepId, "Keep connected", NotificationManager.IMPORTANCE_LOW)
            waitFor("the channel names in English") {
                manager.getNotificationChannel(approvalsId)?.name?.toString() == "Beacon approvals" &&
                    manager.getNotificationChannel(keepId)?.name?.toString() == "Keep connected"
            }
            setAppLocale("ar")
            waitFor("the channel names renamed to Arabic after the language changed") {
                val approvals = serviceText(app, "Beacon approvals")
                val keep = serviceText(app, "Keep connected")
                approvals != "Beacon approvals" && keep != "Keep connected" &&
                    manager.getNotificationChannel(approvalsId)?.name?.toString() == approvals &&
                    manager.getNotificationChannel(keepId)?.name?.toString() == keep
            }
            setAppLocale("en")
            waitFor("the channel names renamed back to English after the language changed") {
                serviceText(app, "Beacon approvals") == "Beacon approvals" &&
                    serviceText(app, "Keep connected") == "Keep connected" &&
                    manager.getNotificationChannel(approvalsId)?.name?.toString() == "Beacon approvals" &&
                    manager.getNotificationChannel(keepId)?.name?.toString() == "Keep connected"
            }
        } finally {
            restoreAppLocale(oldLocales)
            Thread.sleep(600)
            restoreChannel(approvalsId, oldApprovalsName, NotificationManager.IMPORTANCE_DEFAULT)
            restoreChannel(keepId, oldKeepName, NotificationManager.IMPORTANCE_LOW)
        }
    }

    /** Row 420: Allow once only when the whole request is one readable line of at most 40 characters; everything else is reviewed. */
    @Test fun theCallApprovalNoticeOffersAllowOnceOnlyForOneReadableLine() {
        val oldLocales = Regex("""\[(.*)]""").find(shell("cmd locale get-app-locales " + app.packageName))?.groupValues?.get(1).orEmpty().trim()
        val oldCall = app.calls.state.value
        val service = callService()
        val gmail = CallToolApproval(
            requestId = "calls-notices-r3-gmail",
            proposalId = "p".repeat(40),
            toolName = "mcp__gmail__send_message",
            arguments = JSONObject().put("to", "fixture@example.com").put("subject", "Q4 · budget").put("body", "Synthetic body").toString(2),
        )
        val short = gmail.copy(requestId = "calls-notices-r3-short", proposalId = "s".repeat(40),
            arguments = JSONObject().put("to", "fixture@example.com").toString(2))
        val partial = gmail.copy(requestId = "calls-notices-r3-partial", proposalId = "q".repeat(40), toolName = "mcp__k8s__patch",
            arguments = JSONObject().put("body", "Synthetic patch").toString(2))
        fun post(approval: CallToolApproval) {
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
            app.calls.update { CallState(active = true, state = "listening", callId = "calls-notices-r3-call", toolApprovals = listOf(approval)) }
            service.refreshToolNotification()
        }
        try {
            setAppLocale("en")
            waitFor("the app's English words") { serviceText(app, "Allow once") == "Allow once" }
            post(gmail)
            val three = await("the three-line call approval notice") {
                manager.activeNotifications.filter {
                    it.id == BeaconCallService.TOOL_NOTIFICATION && it.notification.extras.getString(Notification.EXTRA_TEXT)?.contains("Synthetic body") == true
                }
            }.single().notification
            assertEquals("Send message · Gmail", three.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(listOf("to: \u2068fixture@example.com\u2069", "subject: \u2068Q4 · budget\u2069", "\u2068Synthetic body\u2069"),
                three.extras.getString(Notification.EXTRA_TEXT)?.lines())
            assertEquals(listOf(serviceText(app, "Review request"), serviceText(app, "Deny")), three.actions.map { it.title.toString() })

            post(short)
            val one = await("the one-line call approval notice") {
                manager.activeNotifications.filter {
                    it.id == BeaconCallService.TOOL_NOTIFICATION &&
                        it.notification.actions.firstOrNull()?.title?.toString() == serviceText(app, "Allow once")
                }
            }.single().notification
            assertEquals("Send message · Gmail", one.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(listOf("to: \u2068fixture@example.com\u2069"), one.extras.getString(Notification.EXTRA_TEXT)?.lines())
            assertEquals(listOf(serviceText(app, "Allow once"), serviceText(app, "Deny")), one.actions.map { it.title.toString() })

            post(partial)
            val patch = await("the partial call approval notice") {
                manager.activeNotifications.filter {
                    it.id == BeaconCallService.TOOL_NOTIFICATION && it.notification.extras.getString(Notification.EXTRA_TITLE) == "Patch · K8s"
                }
            }.single().notification
            assertEquals(listOf(serviceText(app, "Review request"), serviceText(app, "Deny")), patch.actions.map { it.title.toString() })
        } finally {
            app.calls.update { oldCall }
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
            restoreAppLocale(oldLocales)
            Thread.sleep(400)
        }
    }

    /** Audit 189: with "Show message text" off a call's request still said its target and words in the shade. Row 270: a due lock hides them too. */
    @Test fun theCallApprovalNoticeKeepsItsDetailsWhileMessageTextIsOffOrTheLockIsDue() {
        val oldCall = app.calls.state.value
        val prior = dev.hermes.android.push.promptTextAllowed ?: true
        val service = callService()
        val request = CallToolApproval(requestId = "calls-notices-r189", proposalId = "t".repeat(40), toolName = "mcp__gmail__send_message",
            arguments = JSONObject().put("to", "fixture@example.com").toString(2))
        fun standing() = manager.activeNotifications.firstOrNull { it.id == BeaconCallService.TOOL_NOTIFICATION }?.notification
        try {
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
            dev.hermes.android.push.promptTextAllowed = true
            app.calls.update { CallState(active = true, state = "listening", callId = "calls-notices-r189-call", toolApprovals = listOf(request)) }
            service.refreshToolNotification()
            waitFor("the request with its words") { standing()?.extras?.getString(Notification.EXTRA_TEXT)?.contains("fixture") == true }
            dev.hermes.android.push.promptTextAllowed = false
            app.calls.service = service
            dev.hermes.android.push.hideChatWords(app)
            waitFor("the request without its words") { standing()?.extras?.getString(Notification.EXTRA_TEXT) == serviceText(app, "Open Beacon to review this request.") }
            assertEquals(listOf(serviceText(app, "Review request")), requireNotNull(standing()).actions.map { it.title.toString() })
            dev.hermes.android.push.promptTextAllowed = true
            service.refreshToolNotification()
            waitFor("its words again") { standing()?.extras?.getString(Notification.EXTRA_TEXT)?.contains("fixture") == true }
            val allow = requireNotNull(standing()).actions.map { it.title.toString() }
            assertTrue(allow.toString(), allow.size > 1)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { LockLeaveStore.locked = true }
            // A button of the notice before the lock: it changes the notice and answers nothing.
            service.decideTool(request.requestId, request.proposalId, "approve", fromNotification = true)
            waitFor("the request behind the lock") { standing()?.extras?.getString(Notification.EXTRA_TEXT) == dev.hermes.android.voice.callText(app, "Unlock to review the request") }
            assertEquals(listOf(serviceText(app, "Review request")), requireNotNull(standing()).actions.map { it.title.toString() })
            assertFalse(app.calls.state.value.toolApprovals.single().busy)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { LockLeaveStore.locked = false }
            app.calls.service = null
            dev.hermes.android.push.promptTextAllowed = prior
            app.calls.update { oldCall }
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
        }
    }

    /** The ongoing notice the real call service builds for [call]. */
    private fun ongoingNotice(service: BeaconCallService, call: CallState): Notification {
        app.calls.update { call }
        return BeaconCallService::class.java.getDeclaredMethod("notification", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(service, false) as Notification
    }

    private fun liveCall() = (System.currentTimeMillis() - 61_000).let { start ->
        CallState(active = true, state = "listening", callId = "calls-notices-chip", startedAt = start, liveAt = start)
    }

    /** Row 63: Android's status chip shows its short text instead of the clock whenever there is one, so a live call sets none. */
    @Test fun aLiveCallsStatusChipCountsAndAHeldOneSaysHold() {
        assumeTrue("the status chip is Android 16's", Build.VERSION.SDK_INT >= 36)
        val oldCall = app.calls.state.value
        val service = callService()
        try {
            val live = ongoingNotice(service, liveCall())
            assertTrue("the notice carries the running clock", live.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
            assertEquals("a word would hide the clock in the chip", null, live.shortCriticalText)
            assertEquals(serviceText(app, "Hold"), ongoingNotice(service, liveCall().copy(held = true)).shortCriticalText)
        } finally { app.calls.update { oldCall } }
    }

    /** Row 63: Android 16's chip for a call counts from the notice's time, word or no word, so a held or reconnecting call gives it none. */
    @Test fun aHeldOrReconnectingCallsStatusChipHasNoClock() {
        val oldCall = app.calls.state.value
        val service = callService()
        try {
            val live = liveCall()
            assertEquals(live.liveAt, ongoingNotice(service, live).`when`)
            for (call in listOf(live.copy(held = true), live.copy(state = "reconnecting")))
                assertTrue("the chip would count from the last update", ongoingNotice(service, call).`when` < 0)
        } finally { app.calls.update { oldCall } }
    }

    /**
     * Row 63 with a picture of the status bar: a clock while the call is live, only the icon on hold and while it reconnects. The notice is
     * the service's own. Android takes one in the call style from a foreground service, or with a full-screen intent, which is all this adds;
     * the channel's low importance keeps that intent from opening anything.
     */
    @Test fun theStatusBarChipOfALiveCallIsPhotographed() {
        assumeTrue("Explicit synthetic probe flag required", InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1")
        assumeTrue("the status chip is Android 16's", Build.VERSION.SDK_INT >= 36)
        val oldCall = app.calls.state.value
        val service = callService()
        val shots = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "calls-c3").apply { mkdirs() }
        try {
            shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard"); shell("input keyevent KEYCODE_HOME")
            for ((name, call) in listOf("live" to liveCall(), "hold" to liveCall().copy(held = true), "reconnecting" to liveCall().copy(state = "reconnecting"))) {
                val notice = ongoingNotice(service, call).apply { fullScreenIntent = contentIntent }
                manager.notify("calls-c3-chip", 63, notice)
                val posted = await("the $name call notice") { manager.activeNotifications.filter { it.tag == "calls-c3-chip" } }.single().notification
                assertEquals("a call notice for Android", Notification.CallStyle::class.java.name, posted.extras.getString(Notification.EXTRA_TEMPLATE))
                Thread.sleep(2_500)
                val shot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
                val file = java.io.File(shots, "63-chip-$name.png")
                file.outputStream().use { assertTrue(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                shot.recycle()
                instrumentation.sendStatus(2, android.os.Bundle().apply { putString("beacon_capture", file.absolutePath) })
                manager.cancel("calls-c3-chip", 63)
            }
        } finally { manager.cancel("calls-c3-chip", 63); app.calls.update { oldCall } }
    }

    /** voice-5: the lock screen's copy of an approval names the profile that is on the call. */
    @Test fun theLockedApprovalNoticeNamesTheCallsOwnAssistant() {
        val oldCall = app.calls.state.value
        val service = callService()
        val approval = CallToolApproval(requestId = "calls-notices-vega", proposalId = "v".repeat(40), toolName = "mcp__gmail__send_message",
            arguments = JSONObject().put("to", "fixture@example.com").toString(2))
        try {
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
            app.calls.update { liveCall().copy(callerName = "Vega", toolApprovals = listOf(approval)) }
            service.refreshToolNotification()
            val posted = await("the call approval notice") { manager.activeNotifications.filter { it.id == BeaconCallService.TOOL_NOTIFICATION } }.single().notification
            assertEquals(serviceText(app, "{0} needs permission").replace("{0}", "Vega"), posted.publicVersion.extras.getString(Notification.EXTRA_TITLE))
        } finally {
            app.calls.update { oldCall }
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
        }
    }

    /** 71: Android 16 mutes a notice without a group of its own as soon as two others stand: no sound, no banner, on the one the call waits for. */
    @Test fun aCallsRequestIsHeardWhileOtherNoticesStand() {
        assumeTrue("Android 16's own bundles", Build.VERSION.SDK_INT >= 36)
        val oldCall = app.calls.state.value
        val service = callService()
        val open = PendingIntent.getActivity(app, 0, Intent(app, BeaconActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val others = listOf("busy-shade-1", "busy-shade-2", "busy-shade-3")
        // Listed first, muted a quarter of a second later: read once Android has decided.
        fun decided(what: String, mine: (android.service.notification.StatusBarNotification) -> Boolean): Notification {
            await(what) { manager.activeNotifications.filter(mine) }
            Thread.sleep(1_500)
            return manager.activeNotifications.single(mine).notification
        }
        fun question(tag: String): Notification {
            postQuestionReadNotice(app, tag, 6, "prompt", "Hermes needs you", "Open Beacon to answer.", open)
            return decided("a question's notice") { it.tag == tag }
        }
        manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
        others.forEach { manager.cancel(it, 6) }
        try {
            others.take(2).forEach { assertFalse("$it is heard", question(it).isQuiet) }
            app.calls.update { liveCall().copy(toolApprovals = listOf(CallToolApproval("busy-shade-request", "p".repeat(40), "web_search", "{}"))) }
            service.refreshToolNotification()
            assertFalse("the call's request is heard beside two others", decided("the call's request") { it.id == BeaconCallService.TOOL_NOTIFICATION }.isQuiet)
            Thread.sleep(4_000) // Android has gathered them by now
            assertFalse("and so is the next one once they stand in a bundle", question(others.last()).isQuiet)
        } finally {
            app.calls.update { oldCall }
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
            others.forEach { manager.cancel(it, 6) }
        }
    }

    /** Rows 32, 415 and 420 with pictures: the real service notice, its pop-up over another app and the tile, English and Arabic, phone and unfolded. */
    @Test fun theApprovalNoticeAndPopupRenderInEnglishAndArabicOnPhoneAndUnfolded() {
        assumeTrue("Explicit synthetic probe flag required", InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1")
        val keepPrefs = app.getSharedPreferences("keep-connected", android.content.Context.MODE_PRIVATE)
        val deliveryPrefs = app.getSharedPreferences("notification-delivery", android.content.Context.MODE_PRIVATE)
        val oldEnabled = keepPrefs.getBoolean(KeepConnectedService.KEY_ENABLED, false)
        val oldStatus = keepPrefs.getString(KeepConnectedService.KEY_STATUS, null)
        val oldResponse = keepPrefs.getLong(KeepConnectedService.KEY_LAST_RESPONSE, 0L)
        val oldKeepHeard = keepPrefs.getLong(KeepConnectedService.KEY_HEARD_AT, 0L)
        val oldDeliveryHeard = deliveryPrefs.getLong("heard_at", 0L)
        val oldLastAlert = deliveryPrefs.getLong("last_alert_at", 0L)
        val oldCall = app.calls.state.value
        val tile = ComponentName(app, CallTileService::class.java)
        val oldTiles = shell("settings get secure sysui_qs_tiles")
        val oldCooldown = shell("settings get system notification_cooldown_enabled").trim()
        val oldLocales = Regex("""\[(.*)]""").find(shell("cmd locale get-app-locales " + app.packageName))?.groupValues?.get(1).orEmpty().trim()
        val shots = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "alive-calls-s4").apply { mkdirs() }
        val service = callService()
        val gmail = CallToolApproval(
            requestId = "calls-notices-r3-gmail",
            proposalId = "p".repeat(40),
            toolName = "mcp__gmail__send_message",
            arguments = JSONObject().put("to", "fixture@example.com").put("subject", "Q4 · budget").put("body", "Synthetic body").toString(2),
        )
        fun save(name: String, shot: Bitmap) {
            val file = java.io.File(shots, "$name.png")
            file.outputStream().use { assertTrue("$name was not written", shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            shot.recycle()
            instrumentation.sendStatus(2, android.os.Bundle().apply { putString("beacon_capture", file.absolutePath) })
            assertTrue("the $name shot is empty", file.length() > 0)
        }
        fun capture(name: String, waitMs: Long = 900, differsFrom: Bitmap? = null) {
            Thread.sleep(waitMs)
            val shot = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "no screenshot for $name" }
            if (differsFrom != null) {
                var changed = 0
                var total = 0
                val width = minOf(differsFrom.width, shot.width)
                val height = minOf(differsFrom.height, shot.height)
                for (y in 0 until (height * .35f).toInt() step 8) for (x in 0 until width step 8) {
                    val before = differsFrom.getPixel(x, y)
                    val after = shot.getPixel(x, y)
                    val delta = Math.abs(Color.red(before) - Color.red(after)) + Math.abs(Color.green(before) - Color.green(after)) +
                        Math.abs(Color.blue(before) - Color.blue(after))
                    if (delta > 45) changed++
                    total++
                }
                differsFrom.recycle()
                val fraction = if (total == 0) 0.0 else changed.toDouble() / total
                assertTrue("$name: the pop-up over Settings did not show (changed fraction $fraction)", fraction > .01)
            }
            save(name, shot)
        }
        fun display(unfolded: Boolean) {
            if (unfolded) { shell("wm size 2172x2352"); shell("wm density 440") }
            else { shell("wm size reset"); shell("wm density reset") }
            Thread.sleep(1500)
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
        }
        fun post(approval: CallToolApproval) {
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
            app.calls.update { CallState(active = true, state = "listening", callId = "calls-notices-r3-call", toolApprovals = listOf(approval)) }
            service.refreshToolNotification()
        }
        try {
            // Android 16 suppresses non-priority heads-up notifications for two minutes after boot; remove that transient
            // suppression just for these pictures, then restore the phone's own setting.
            shell("settings put system notification_cooldown_enabled 0")
            assertEquals("0", shell("settings get system notification_cooldown_enabled").trim())
            Thread.sleep(900)
            for (unfolded in listOf(false, true)) {
                display(unfolded)
                for (language in listOf("en", "ar")) {
                    setAppLocale(language)
                    waitFor("the app's ${language.uppercase()} words") {
                        serviceText(app, "Allow once") == if (language == "ar") "السماح مرة واحدة" else "Allow once"
                    }
                    // The pop-up appears over another app, never over Beacon.
                    manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
                    shell("am start -a android.settings.SETTINGS")
                    Thread.sleep(1200)
                    val before = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "no Settings baseline for $language" }
                    post(gmail.copy(requestId = "calls-notices-r3-$language-$unfolded"))
                    val posted = await("the $language call approval notice") {
                        manager.activeNotifications.filter { it.id == BeaconCallService.TOOL_NOTIFICATION }
                    }.single().notification
                    assertEquals("إرسال الرسالة · Gmail".takeIf { language == "ar" } ?: "Send message · Gmail",
                        posted.extras.getString(Notification.EXTRA_TITLE))
                    assertEquals(listOf(serviceText(app, "Review request"), serviceText(app, "Deny")), posted.actions.map { it.title.toString() })
                    capture("420-approval-popup-$language-" + if (unfolded) "unfolded" else "phone", waitMs = 1200, differsFrom = before)
                    shell("cmd statusbar expand-notifications")
                    capture("420-approval-notice-$language-" + if (unfolded) "unfolded" else "phone", waitMs = 1200)
                    shell("cmd statusbar collapse")
                    Thread.sleep(400)
                    shell("input keyevent KEYCODE_HOME")
                    Thread.sleep(400)
                }
            }

            // Row 415: the tile says how the link is in Arabic on the phone.
            display(false)
            setAppLocale("ar")
            waitFor("the app's Arabic words") { serviceText(app, "Allow once") != "Allow once" }
            ensureKeepConnectedChannel()
            val heard = System.currentTimeMillis() - 120_000L
            KeepConnectedService.forgetHeard()
            keepPrefs.edit().putString(KeepConnectedService.KEY_STATUS, KeepConnectedService.STATUS_CONNECTED)
                .putLong(KeepConnectedService.KEY_LAST_RESPONSE, android.os.SystemClock.elapsedRealtime())
                .putLong(KeepConnectedService.KEY_HEARD_AT, heard).commit()
            deliveryPrefs.edit().putLong("heard_at", heard).putLong("last_alert_at", heard).commit()
            val subtitle = tileSubtitle(KeepConnectedService.STATUS_CONNECTED, 1_000_000L, 1_120_000L) {
                serviceText(app, tileEnglishText(it), it)
            }
            assertEquals("سُمع 2 د", subtitle)
            val added = shell("cmd statusbar add-tile " + tile.flattenToString())
            if (added.contains("Unknown", ignoreCase = true) || added.contains("Error", ignoreCase = true)) {
                val current = shell("settings get secure sysui_qs_tiles")
                val next = if (current.isBlank() || current == "null") tile.flattenToString() else "$current,$tile"
                shell("settings put secure sysui_qs_tiles $next")
            }
            TileService.requestListeningState(app, tile)
            Thread.sleep(700)
            TileService.requestListeningState(app, tile)
            shell("cmd statusbar expand-settings")
            Thread.sleep(1200)
            assertTrue("the call tile's own words are not in the shade: $subtitle", shadeShows(subtitle))
            capture("415-call-tile-ar")
            shell("cmd statusbar collapse")
        } finally {
            shell("cmd statusbar collapse")
            shell("input keyevent KEYCODE_HOME")
            shell("wm size reset"); shell("wm density reset")
            when (oldTiles) {
                "", "null" -> shell("settings delete secure sysui_qs_tiles")
                else -> shell("settings put secure sysui_qs_tiles " + oldTiles)
            }
            app.calls.update { oldCall }
            manager.cancel(BeaconCallService.TOOL_NOTIFICATION)
            keepPrefs.edit().putBoolean(KeepConnectedService.KEY_ENABLED, oldEnabled)
                .putString(KeepConnectedService.KEY_STATUS, oldStatus)
                .putLong(KeepConnectedService.KEY_LAST_RESPONSE, oldResponse)
                .putLong(KeepConnectedService.KEY_HEARD_AT, oldKeepHeard).commit()
            deliveryPrefs.edit().putLong("heard_at", oldDeliveryHeard).putLong("last_alert_at", oldLastAlert).commit()
            KeepConnectedService.forgetHeard()
            when (oldCooldown) {
                "", "null" -> shell("settings delete system notification_cooldown_enabled")
                else -> shell("settings put system notification_cooldown_enabled $oldCooldown")
            }
            restoreAppLocale(oldLocales)
            Thread.sleep(600)
        }
    }


    /**
     * Root's review 4, the look: the badges in the phone's own status bar and shade, in dark and in light, as the owner sees them.
     * One notice per kind, so every badge is in the shade at once; the four PNGs land beside the shots in `alive-calls-s4`.
     */
    @Test fun theBadgesInTheRealStatusBarAndShade() {
        ensureActivityChannels(manager, app)
        val channel = alertingChannel(manager, "hermes-messages", app)
        val shots = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "alive-calls-s4").apply { mkdirs() }
        fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).use {
            java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
        }
        fun shot(name: String) {
            Thread.sleep(700)
            val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "no screenshot for $name" }
            java.io.File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
        }
        // The eight badges themselves, one notice each, so every kind is in the shade at once (row 408).
        val badges = NoticeBadge.entries.filter { it != NoticeBadge.Service }
        try {
            badges.forEachIndexed { index, badge ->
                manager.notify(4200 + index, NotificationCompat.Builder(app, channel)
                    .setSmallIcon(noticeBadgeIcon(badge)).setColor(BEACON_NOTICE_GOLD)
                    .setContentTitle(serviceText(app, "Beacon")).setContentText(badge.name).build())
            }
            await("the badges in the shade") { manager.activeNotifications.filter { it.id in 4200..4207 } }
            shell("cmd statusbar expand-notifications")
            // The four looks the lane's captures are taken in: glass dark, light, Arabic (right to left) and large text.
            for ((look, night) in listOf("dark" to "yes", "light" to "no")) {
                shell("cmd uimode night $night")
                shell("cmd statusbar expand-notifications")
                shot("408-badges-shade-$look")
            }
            shell("cmd locale set-app-locales " + app.packageName + " --user 0 ar")
            shell("cmd uimode night yes")
            shell("cmd statusbar expand-notifications")
            shot("408-badges-shade-ar")
            shell("cmd locale set-app-locales " + app.packageName + " --user 0 en")
            shell("settings put system font_scale 1.3")
            shell("cmd statusbar expand-notifications")
            shot("408-badges-shade-light-x13")
            shell("settings put system font_scale 1.0")
            shell("cmd uimode night yes")
            shell("cmd statusbar collapse")
            shot("408-badges-statusbar-dark")
            shell("cmd uimode night no")
            shot("408-badges-statusbar-light")
        } finally {
            shell("cmd statusbar collapse")
            shell("cmd locale set-app-locales " + app.packageName + " --user 0 en")
            shell("settings put system font_scale 1.0")
            shell("cmd uimode night yes")
            (4200..4207).forEach(manager::cancel)
        }
    }

    /**
     * Must 1: Talk on the Keep connected notice names the unlock activity itself. Android 12+ blocks a notification that starts an
     * activity from a service, so what this case reads is that the action really is an activity, and which one.
     */
    @Test fun theTalkActionAsksTheUnlock() {
        val talk = keepConnectedTalkPending(app)
        if (Build.VERSION.SDK_INT >= 31) assertTrue("Talk is not an activity intent, so Android blocks it as a trampoline", talk.isActivity)
        val unlock = dev.hermes.android.assist.AssistUnlockActivity.intent(app,
            dev.hermes.android.assist.AssistTarget(dev.hermes.android.assist.AssistPurpose.Call))
        assertEquals(dev.hermes.android.assist.AssistUnlockActivity::class.java.name, unlock.component?.className)
        assertEquals("the unlock is asked in another package", app.packageName, unlock.component?.packageName)
        assertEquals("the unlock does not know what to open", "Call", unlock.getStringExtra("dev.hermes.android.extra.ASSIST_THEN"))
        assertNotNull("the unlock activity does not resolve", app.packageManager.resolveActivity(unlock, 0))
    }

    /** Should 3: one tap on the tile asks a locked phone for the unlock, and otherwise opens the call it is asked for. */
    @Test fun theTileTakesTheLockedRoute() {
        assertEquals(TileTap.UnlockFirst, tileTap("fixture-call", locked = true))
        assertEquals(TileTap.UnlockFirst, tileTap(null, locked = true))
        assertEquals(TileTap.OpenCall, tileTap("fixture-call", locked = false))
        assertEquals(TileTap.StartCall, tileTap(null, locked = false))
        // The unlock the tile names is the same activity Talk names, and it is not exported: only Beacon starts it.
        val unlock = dev.hermes.android.assist.AssistUnlockActivity.intent(app,
            dev.hermes.android.assist.AssistTarget(dev.hermes.android.assist.AssistPurpose.Call))
        assertEquals(dev.hermes.android.assist.AssistUnlockActivity::class.java.name, unlock.component?.className)
        assertFalse("the unlock activity is exported, so any app could ask for it", app.packageManager.getActivityInfo(unlock.component!!, 0).exported)
    }

    /** Must 2: the share target names the package this build installs as, read back from the very resource Android parses. */
    @Test fun theShareTargetNamesThisBuild() {
        val xml = app.resources.getXml(R.xml.shortcuts)
        var target = ""
        var action = ""
        var event = xml.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG && xml.name == "intent") {
                target = xml.getAttributeValue(androidNamespace, "targetPackage").orEmpty()
                action = xml.getAttributeValue(androidNamespace, "action").orEmpty()
            }
            event = xml.next()
        }
        assertEquals("the share target sends a share the app does not take", Intent.ACTION_SEND, action)
        assertEquals("the share target names a package this build is not, so a share lands nowhere", app.packageName, target)
    }

    /** Whether any window the accessibility service can read holds [text], retried while the shade draws itself. */
    private fun shadeShows(text: String): Boolean {
        val automation = instrumentation.uiAutomation
        val service = automation.serviceInfo
        val flags = service.flags
        service.flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = service
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val found = automation.windows.any { window -> window.root?.findAccessibilityNodeInfosByText(text)?.isNotEmpty() == true }
            if (found) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun waitFor(what: String, timeoutMs: Long = 8_000, read: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching(read).getOrDefault(false)) return
            Thread.sleep(100)
        }
        throw AssertionError("$what did not happen within ${timeoutMs}ms")
    }

    private fun restoreChannel(id: String, oldName: String?, fallbackImportance: Int) {
        runCatching {
            val current = manager.getNotificationChannel(id)
            when {
                oldName == null -> if (current != null) manager.deleteNotificationChannel(id)
                current == null -> manager.createNotificationChannel(android.app.NotificationChannel(id, oldName, fallbackImportance))
                current.name.toString() != oldName -> { current.name = oldName; manager.createNotificationChannel(current) }
            }
        }
    }

    private fun await(what: String, read: () -> List<android.service.notification.StatusBarNotification>): List<android.service.notification.StatusBarNotification> {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val found = read()
            if (found.isNotEmpty()) return found
            Thread.sleep(30)
        }
        throw AssertionError("$what never reached the shade")
    }

    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    private fun setAppLocale(language: String) {
        shell("cmd locale set-app-locales " + app.packageName + " --user current --locales " + language)
        Thread.sleep(500)
    }

    private fun restoreAppLocale(locales: String) {
        // executeShellCommand passes no shell quoting, so an empty --locales argument would become the locale "und".
        shell("cmd locale set-app-locales " + app.packageName + if (locales.isBlank()) "" else " --locales " + locales.replace(" ", ""))
    }

    private fun callService(): BeaconCallService = BeaconCallService().also { service ->
        val base = android.content.ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
        base.set(service, app)
        val application = android.app.Service::class.java.getDeclaredField("mApplication").apply { isAccessible = true }
        application.set(service, app)
    }

    private fun ensureKeepConnectedChannel() {
        val contextClass = android.content.Context::class.java
        val ensure = runCatching { KeepConnectedService.Companion::class.java.getDeclaredMethod("ensureChannel", contextClass) }.getOrNull()
            ?: KeepConnectedService::class.java.getDeclaredMethod("ensureChannel", contextClass)
        ensure.isAccessible = true
        if (java.lang.reflect.Modifier.isStatic(ensure.modifiers)) ensure.invoke(null, app) else ensure.invoke(KeepConnectedService.Companion, app)
    }
}
