package dev.hermes.android.voice

import dev.hermes.android.updates.updateNoteLines
import dev.hermes.android.updates.updateProgressPercent
import dev.hermes.android.updates.updatedNoticeLine
import dev.hermes.android.push.MISSED_CALL_GROUP
import dev.hermes.android.push.MISSED_CALL_SUMMARY_ID
import dev.hermes.android.push.missedCallNotice
import dev.hermes.android.push.missedCallSummaryTitle
import dev.hermes.android.push.tileSubtitle
import dev.hermes.android.push.heardForTile
import dev.hermes.android.ui.KeepConnectedLink
import dev.hermes.android.ui.keepConnectedLinkShape
import dev.hermes.android.ui.normalized
import dev.hermes.android.ui.permissionUnlockLabel
import dev.hermes.android.ui.setupGather
import dev.hermes.android.ui.setupGatherTarget
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Round 3, alive-calls S4 pass 2b: Root's brief rows 410, 413, 414, 416, 417 and 420. Each case is written at the seam the row lives in,
 * and each one fails on the base that has not got the row yet.
 */
class AliveCallsPass2bTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/java").isDirectory }) {
        "Run this check from the Beacon app, Android project or repository root."
    }

    private fun source(path: String) = File(app, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    private fun locales() = JSONObject(File(app, "src/main/assets/native-locales.json").readText())

    // --- 410: a missed call says why, and groups with the others -------------------------------------------------------------------

    @Test fun aMissedCheckInSaysWhatItWasFor() {
        val notice = missedCallNotice("Beacon", "Beacon", "Owner-requested check-up")
        assertEquals("Beacon · Missed call", notice.title.trim())
        assertEquals("Check-in call", notice.reason)
        assertEquals("Missed call back: Requested reminder", missedCallNotice("Beacon", "Beacon", "Missed scheduled callback: Requested reminder").reason)
        val italian = locales().getJSONObject("it")
        assertEquals("A private chat names no reason", "Richiamata persa", missedCallNotice("Beacon", "Beacon", "Missed scheduled callback") { italian.optString(it.lowercase(), it) }.reason)
    }

    @Test fun aMissedCallHermesNamedNoReasonForSaysNothingItCannotKnow() {
        assertEquals("", missedCallNotice("Beacon", "Beacon", null).reason)
        assertEquals("", missedCallNotice("Beacon", "Beacon", "   ").reason)
        // An unknown reason is Hermes' own words, shown as they are rather than dropped.
        assertEquals("Watch the loft", missedCallNotice("Beacon", "Beacon", "Watch the loft").reason)
    }

    @Test fun aMissedCallWithoutACallerNameNamesTheAssistantAndGroupsWithTheOthers() {
        assertEquals("Aurora · Missed call", missedCallNotice("", "Aurora", null).title)
        assertEquals("2 missed calls", missedCallSummaryTitle(2))
        // A count can never be one: a single missed call shows its own notice, not a count over it.
        // Nit 1 of Root's review: the count is the real count, and one is not "2 missed calls".
        assertEquals("Missed call", missedCallSummaryTitle(1))
    }

    @Test fun theMissedCallNoticePostsItsReasonBothActionsAndTheGroup() {
        val text = source("push/BeaconMessagingService.kt")
        assertTrue("the missed call does not join its group", text.contains("setGroup(MISSED_CALL_GROUP)"))
        assertTrue("the missed call has no Call back", text.contains("serviceText(app, \"Call back\"), callback)"))
        assertTrue("the missed call has no Open chat", text.contains("serviceText(app, \"Open chat\"), openChat)"))
        assertTrue("the group has no count over it", text.contains("missedCallSummaryTitle(missed.size)"))
        assertEquals("the count has its own slot", 4508, MISSED_CALL_SUMMARY_ID)
        assertEquals("beacon-missed-calls", MISSED_CALL_GROUP)
        // The reason is the plugin's own, read from its call list; nothing is invented for a call Hermes said nothing about.
        assertTrue(text.contains("dev.hermes.android.voice.missedCallReason(app, source, event)"))
    }

    // --- 413: the Keep connected card draws the link as the dust ---------------------------------------------------------------

    @Test fun theKeepConnectedCardDrawsTheLinkWithTheDust() {
        assertEquals(KeepConnectedLink.Resting, keepConnectedLinkShape("connected"))
        assertEquals(KeepConnectedLink.Gathering, keepConnectedLinkShape("reconnecting"))
        assertEquals(KeepConnectedLink.Gathering, keepConnectedLinkShape("starting"))
        assertEquals(KeepConnectedLink.Off, keepConnectedLinkShape("signed_out"))
        assertEquals(KeepConnectedLink.Off, keepConnectedLinkShape("off"))
        // A card that is connected rests: the turning core belongs to the link that is being rebuilt, and nothing else moves.
        val card = source("ui/NotificationSettings.kt")
        val link = source("ui/KeepConnectedLink.kt")
        assertTrue("the card draws no dust", card.contains("KeepConnectedLinkMark(keepConnectedLinkShape(status))"))
        assertTrue("a connected card is not the still mark", link.contains("KeepConnectedLink.Resting -> BeaconDustMark(size"))
        assertTrue("a reconnecting card does not turn", link.contains("KeepConnectedLink.Gathering -> Box("))
        assertTrue("a reconnecting card has no arc", link.contains("KeepConnectedArc(size)"))
        assertTrue("an off card is not dimmed", link.contains("KeepConnectedLink.Off -> BeaconDustMarkIdle(size"))
        // The arc's clock is only reachable from the turning shape, so a connected card reads no frame clock.
        // Nit 2: the tags are the test's own words; the app carries no helper for a test to read.
        assertTrue("a resting card draws no tagged mark", link.contains("modifier.testTag(\"keep-connected-link-resting\")"))
        assertTrue("an off card draws no tagged mark", link.contains("modifier.testTag(\"keep-connected-link-off\")"))
        assertTrue("a rebuilding card draws no tagged core", link.contains("modifier.size(size).testTag(\"keep-connected-link-gathering\")"))
    }

    // --- 414: update notices say what changed, how far the download got, and what installed -------------------------------------

    @Test fun aReadyUpdateNoticeShowsTheFirstTwoLinesOfItsNotes() {
        val notes = "## What's new\n• Calls show their stages\n• Notifications wear Beacon gold\n• Setup gathers its dust\n- a fourth line"
        assertEquals(listOf("Calls show their stages", "Notifications wear Beacon gold"), updateNoteLines(notes))
        assertEquals(listOf("Calls show their stages"), updateNoteLines(notes, limit = 1))
        assertEquals(emptyList<String>(), updateNoteLines(""))
        // A bullet's mark never reaches the shade, whatever mark the notes use.
        assertTrue(updateNoteLines("- only one").none { it.startsWith("-") || it.startsWith("•") })
    }

    @Test fun aDownloadingUpdateShowsItsRealPercentageAndNeverAFakeOne() {
        assertEquals(42, updateProgressPercent(42, 100))
        assertEquals(0, updateProgressPercent(0, 100))
        assertEquals(100, updateProgressPercent(100, 100))
        // A release with no known size draws no bar rather than a made-up one.
        assertEquals(-1, updateProgressPercent(42, 0))
        // A download that somehow overran its own size still says 100, never more.
        assertEquals(100, updateProgressPercent(140, 100))
    }

    @Test fun anInstalledUpdateSaysWhatChangedAndKeepsItsNotes() {
        assertEquals("Calls show their stages", updatedNoticeLine("## What's new\n• Calls show their stages\n• Notifications wear Beacon gold"))
        assertEquals("", updatedNoticeLine(""))
        val manager = source("updates/UpdateManager.kt")
        assertTrue("the download posts no progress", manager.contains("postDownloadProgress("))
        assertTrue("the download cannot be cancelled from the shade", manager.contains("serviceText(app, \"Cancel\")"))
        // Android's answer comes to the new process, which has let go of the session by then: its start says it, once, when the channel is there.
        assertTrue(manager.substringAfter("if (pending in 1..installed) {").substringBefore("val latest").contains("tellsUpdated = true"))
        val start = manager.substringAfter("fun schedule(").substringBefore("getPendingJob(")
        assertTrue(start.indexOf("ensureChannel()") in 0 until start.indexOf("tellsUpdated.also { tellsUpdated = false } } && !onScreen()"))
        assertEquals("one place posts it", 1, Regex("::postUpdatedNotice").findAll(manager).count())
    }

    // --- 416: setup's dust gathers page by page, with one gather at the end -----------------------------------------------------

    @Test fun setupGathersByPageAndNeverWhileAwaits() {
        val first = setupGather("connect")
        val last = setupGather("done")
        assertTrue("the first page has no dust at all", first >= .3f)
        assertTrue("the dust does not gather page by page", last > first)
        assertEquals(first.toDouble(), setupGather("probe").toDouble(), 0.0001)
        assertEquals("the pages gather as setup goes on", last > setupGather("permission-microphone"), true)
        assertEquals(1.0, last.toDouble(), 0.0001)
        // Should 4 of Root's review: the gather is the last page's own animation, not a branch that starts at its end.
        assertEquals(1.0, setupGatherTarget("done").toDouble(), 0.0001)
        assertTrue("the pages before the end already rest at it", setupGather("permission-full-screen") < setupGatherTarget("done"))
        // The header holds still: the old always-on pulse is gone, or a waiting step would draw frames for ever.
        val shell = source("ui/SetupShell.kt")
        assertFalse("the setup header still pulses", shell.contains("BeaconSignal(BeaconMotionMode.Pulse, Modifier.testTag(\"setup-beacon-glow\"), 48.dp)"))
        assertTrue("the header draws no dust", shell.contains("setupGatherTarget(LocalSetupStep.current"))
    }

    // --- 417: each permission step shows what it unlocks, in two words ----------------------------------------------------------

    @Test fun everyPermissionStepSaysWhatItUnlocksInTwoWords() {
        val microphone = permissionUnlockLabel("permission-microphone")
        val notifications = permissionUnlockLabel("permission-notifications")
        val fullScreen = permissionUnlockLabel("permission-full-screen")
        listOf(microphone, notifications, fullScreen).forEach { words ->
            assertEquals("a preview line is two words: $words", 2, words.trim().split(" ").size)
        }
        assertEquals(setOf(microphone, notifications, fullScreen).size, 3)
        assertEquals("", permissionUnlockLabel("connect"))
        val wizard = source("ui/SetupWizard.kt")
        assertTrue("the permission page draws no preview", wizard.contains("SetupPermissionPreview("))
    }

    // --- 420: a call's approval notice says the action, the service and three lines, and no arguments --------------------------

    @Test fun aGmailSendApprovalSaysWhatItWillDoAndNeverTheArguments() {
        val approval = CallToolApproval.from(JSONObject("""{"request_id":"r1","proposal_id":"pppppppppppppppppppppppppppppppp","tool_name":"mcp__gmail__send_email",
            "arguments":{"to":"owner@example.com","subject":"The loft","body":"Thursday works."}}"""))
        val notice = callApprovalNotice(approval)
        assertEquals("Send email · Gmail", notice.title)
        assertEquals(3, notice.lines.size)
        assertTrue(notice.lines.toString(), notice.lines.any { it.contains("owner@example.com") })
        assertTrue(notice.lines.toString(), notice.lines.any { it.contains("The loft") })
        assertFalse("the notice shows the raw arguments", notice.lines.any { it.contains("{") || it.contains("request_id") })
        assertTrue("a line is not kept short", notice.lines.all { it.length <= CALL_APPROVAL_NOTICE_LINE_MAX })
    }

    @Test fun aPhonesOwnRequestKeepsTheCardsOwnWordsAndBeaconsOwnAsksForItself() {
        val send = CallToolApproval.from(JSONObject("""{"request_id":"r1","proposal_id":"pppppppppppppppppppppppppppppppp","tool_name":"mcp__gmail__send_email",
            "arguments":{"to":"owner@example.com","subject":"The loft"}}"""))
        assertEquals("Send email · Gmail", callApprovalNotice(send).title)
        val bash = CallToolApproval.from(JSONObject("""{"request_id":"r2","proposal_id":"qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq","tool_name":"write_file",
            "arguments":{"path":"notes/today.md","content":"hello"}}"""))
        assertEquals("Write a file", callApprovalNotice(bash).title)
        // No service in the tool's name means no service in the title, rather than an empty side of the dot.
        assertFalse(callApprovalNotice(bash).title.contains("·"))
        val notice = callApprovalNotice(bash)
        assertTrue(notice.lines.toString(), notice.lines.any { it.contains("today.md") })
    }

    @Test fun theCallApprovalNotificationDrawsTheNoticeAndNotTheArguments() {
        val service = source("voice/BeaconCallService.kt")
        assertTrue("the approval notice does not use the service translations", service.contains("callApprovalNotice(request) { dev.hermes.android.push.serviceText(this, it) }"))
        assertFalse("the approval notice still shows the raw arguments", service.contains("listOf(it.action, it.target, it.details, it.preview)"))
    }

    @Test fun theApprovalNoticeWordsAreTranslatedInEveryLanguage() {
        val locales = locales()
        val added = listOf("Read file", "Search files", "Beacon approvals", "Beacon messages", "Beacon tasks",
            "Beacon incoming calls", "Beacon app updates", "Questions and permissions", "Keeps you reachable for incoming calls.",
            "Beacon calls", "Bcc", "Query", "Filename")
        val existing = listOf("Write a file", "Create a file", "Edit a file", "Delete a file", "Review this action", "Send email", "Send message",
            "Run command", "Edit file", "Memory", "Manage schedules", "Skills", "Process", "Web search", "Read web page", "Browse",
            "Open web page", "Keep connected", "to", "cc", "subject", "title", "name")
        for (language in locales.keys()) {
            val dictionary = locales.getJSONObject(language)
            for (title in added) {
                val translation = dictionary.optString(normalized(title))
                if (language == "en") assertEquals(title, translation)
                else assertTrue("$language is missing a translation for '$title'", translation.isNotBlank() && translation != title)
            }
            if (language != "en") for (title in existing) {
                assertTrue("$language is missing a translation for '$title'", dictionary.optString(normalized(title)).isNotBlank())
            }
        }
        for (language in listOf("pt", "ar")) assertTrue("$language is missing the url label", locales.getJSONObject(language).optString("url").isNotBlank())
    }

    @Test fun anUnmappedToolKeepsItsReadableNameAndNeedsReviewInTheApp() {
        val approval = CallToolApproval("request", "p".repeat(32), "mcp__files__delete_path", """{"path":"notes/a.md"}""")
        val notice = callApprovalNotice(approval)
        assertEquals("Delete path · Files", notice.title)
        assertTrue(notice.lines.toString(), notice.lines.any { it.contains("a.md") })
        assertFalse("an unmapped action may not be allowed from the shade", mayAllowFromTheShade(notice, needsScreen = false))
    }

    @Test fun aToolWithNoUsableNameUsesTheReviewTitleAndNeverOffersShadeApproval() {
        val approval = CallToolApproval("request", "p".repeat(32), "mcp__files__", """{"path":"notes/a.md"}""")
        val notice = callApprovalNotice(approval)
        assertEquals("Review this action · Files", notice.title)
        assertFalse(notice.complete)
        assertFalse(mayAllowFromTheShade(notice, needsScreen = false))
    }

    @Test fun callApprovalTitlesUseTheArabicCatalog() {
        val arabic = locales().getJSONObject("ar")
        fun translated(value: String) = arabic.optString(normalized(value)).ifBlank { value }
        fun title(tool: String, arguments: String = "{}") = callApprovalNotice(CallToolApproval("request", "p".repeat(32), tool, arguments)) {
            translated(it)
        }.title
        assertEquals("كتابة ملف", title("write_file"))
        assertEquals("إرسال الرسالة · Gmail", title("mcp__gmail__send_message"))
        assertEquals("إرسال البريد · Gmail", title("mcp__gmail__send_email"))
        assertEquals("تنفيذ الأمر", title("terminal"))
        assertEquals("Delete path · Files", title("mcp__files__delete_path", """{"path":"notes/a.md"}"""))
        assertEquals("Todo · Fixture", title("mcp__fixture__todo"))
        assertEquals("مراجعة هذا الإجراء · Fixture", title("mcp__fixture__"))
    }

    @Test fun callApprovalFieldsStayPairedAndLocalized() {
        val arabic = locales().getJSONObject("ar")
        fun translated(value: String) = arabic.optString(normalized(value)).ifBlank { value }
        val approval = CallToolApproval("request", "p".repeat(32), "send_email", JSONObject()
            .put("to", "owner@example.com").put("subject", "Q4 · budget").put("body", "Friday works.").toString())
        val notice = callApprovalNotice(approval) { translated(it) }
        // Each value is isolated, so an Arabic line cannot reorder an address or a subject written left to right.
        assertEquals(listOf("إلى: \u2068owner@example.com\u2069", "الموضوع: \u2068Q4 · budget\u2069", "\u2068Friday works.\u2069"), notice.lines)
        assertTrue("all three lines show the entire request", notice.complete)
        assertFalse("a heads-up shows one line, so three need Review request", mayAllowFromTheShade(notice, needsScreen = false))
        val bcc = callApprovalNotice(CallToolApproval("request", "p".repeat(32), "send_email",
            JSONObject().put("bcc", "copy@example.com").toString())) { translated(it) }
        assertEquals(listOf("نسخة مخفية: \u2068copy@example.com\u2069"), bcc.lines)
        assertTrue("one short whole line may be allowed from the shade", mayAllowFromTheShade(bcc, needsScreen = false))
    }

    @Test fun hermesCoreToolsKeepTheirActionName() {
        fun action(tool: String) = callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), tool, "{}")).action
        assertEquals("Run command", action("terminal"))
        assertEquals("Read file", action("read_file"))
        assertEquals("Search files", action("search_files"))
        assertEquals("Edit file", action("patch"))
        assertEquals("Memory", action("memory"))
        assertEquals("Manage schedules", action("cronjob_manage"))
        assertEquals("Skills", action("skill_manage"))
        assertEquals("Process", action("process_manage"))
        assertEquals("Web search", action("web_search"))
        assertEquals("Read web page", action("web_extract"))
        assertEquals("Open web page", action("browser_navigate"))
        assertEquals("Send message", action("mcp__gmail__send_message"))
        assertEquals("Send email", action("send_gmail_message"))
        // Names Hermes does not register keep their own words and never borrow a built-in action.
        for ((name, words) in listOf("bash" to "Bash", "shell" to "Shell", "delete_file" to "Delete file", "create_file" to "Create file",
            "edit_file" to "Edit file", "execute_command" to "Execute command", "run_command" to "Run command",
            "run_shell_command" to "Run shell command", "Terminal" to "Terminal")) {
            assertEquals(name, words, action(name))
            assertFalse(name, callToolApprovalSummary(CallToolApproval("request", "p".repeat(32), name, "{}")).allArgumentsShown)
        }
    }

    // --- 161, 415: the tile, the shortcut and Talk on the notice -------------------------------------------------------------

    @Test fun theTileSaysHowTheLinkIsAndNeverInventsAFreshOne() {
        val now = 1_700_000_000_000L
        assertEquals("Connected", tileSubtitle("connected", 0L, now))
        assertEquals("Heard 2m", tileSubtitle("connected", now - 120_000L, now))
        assertEquals("Heard 5h", tileSubtitle("connected", now - 5 * 3_600_000L, now))
        assertEquals("Heard 3d", tileSubtitle("connected", now - 3 * 86_400_000L, now))
        assertEquals("Reconnecting", tileSubtitle("reconnecting", now - 120_000L, now))
        assertEquals("Starting", tileSubtitle("starting", 0L, now))
        assertEquals("Keep connected is off", tileSubtitle("off", 0L, now))
        // A clock that ran backwards says nothing rather than a made-up age.
        assertEquals("", heardForTile(now + 60_000L, now))
        assertEquals("", heardForTile(0L, now))
    }

    @Test fun theTileUsesTheArabicAgeUnits() {
        val arabic = locales().getJSONObject("ar")
        val now = 1_700_000_000_000L
        fun heard(age: Long) = tileSubtitle("connected", now - age, now) { arabic.getString(normalized(it)) }
        assertEquals("سُمع 1 د", heard(0L))
        assertEquals("سُمع 2 د", heard(120_000L))
        assertEquals("سُمع 59 د", heard(3_599_999L))
        assertEquals("سُمع 1 س", heard(3_600_000L))
        assertEquals("سُمع 23 س", heard(86_399_999L))
        assertEquals("سُمع 1 ي", heard(86_400_000L))
    }

    @Test fun theSystemTilePickerHasTheLabelInEverySupportedLanguage() {
        val res = File(app, "src/main/res")
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val languages = parser.parse(File(res, "xml/locales_config.xml")).getElementsByTagName("locale")
        val locales = locales()
        for (index in 0 until languages.length) {
            val language = languages.item(index).attributes.getNamedItem("android:name").nodeValue
            val qualifier = when (language) {
                "en" -> "values"
                "zh-Hans", "zh-Hant" -> "values-b+" + language.replace('-', '+')
                else -> "values-$language"
            }
            val strings = File(res, "$qualifier/strings.xml")
            assertTrue("$language is missing its system tile resource", strings.isFile)
            val entries = parser.parse(strings).getElementsByTagName("string")
            val label = (0 until entries.length).map(entries::item).single {
                it.attributes.getNamedItem("name").nodeValue == "tile_call_beacon"
            }.textContent.replace("\\'", "'")
            val expected = if (language == "en") "Call Beacon"
            else locales.getJSONObject(if (language == "zh-Hans") "zh" else language).getString("call beacon")
            assertEquals(language, expected, label)
        }
    }

    @Test fun theTileTheShortcutAndTalkAllStartTheOneCallRoute() {
        val manifest = File(app, "src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue("no Quick Settings tile", manifest.contains("android:name=\".push.CallTileService\""))
        assertTrue("anything may bind the tile", manifest.contains("android:permission=\"android.permission.BIND_QUICK_SETTINGS_TILE\""))
        assertTrue("the launcher offers no shortcut", manifest.contains("android.app.shortcuts"))
        // Must 2 of Root's review: no entry is declared, because a declared one names one package; the share target stays.
        val shortcuts = File(app, "src/main/res/xml/shortcuts.xml").readText()
        assertTrue("the share target is gone", shortcuts.contains("dev.hermes.android.share.ShareActivity"))
        assertFalse("a shortcut is still declared with one package", shortcuts.contains("android:shortcutId="))
        val tile = source("push/CallTile.kt")
        assertTrue("the tile does not start a call", tile.contains("openBeaconIntent(this, AssistTarget(AssistPurpose.Call))"))
        assertTrue("the tile draws no link state", tile.contains("tileSubtitle(status, heardAt, System.currentTimeMillis())"))
        val keep = source("push/KeepConnectedService.kt")
        assertTrue("the notice has no Talk", keep.contains("serviceText(context, \"Talk\"), keepConnectedTalkPending(context)"))
        // Must 1 of Root's review: Talk is the unlock activity's own intent, not a service that then starts an activity.
        assertFalse("Talk still goes through the service", keep.contains("ACTION_TALK"))
        assertTrue("Talk does not name the unlock activity", keep.contains("AssistUnlockActivity.intent(context, AssistTarget(AssistPurpose.Call))"))
        assertTrue("Talk is not an activity intent", keep.contains("internal fun keepConnectedTalkPending(context: Context): PendingIntent = PendingIntent.getActivity("))
    }
}
