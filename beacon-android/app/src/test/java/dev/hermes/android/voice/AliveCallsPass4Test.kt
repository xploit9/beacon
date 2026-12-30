package dev.hermes.android.voice

import dev.hermes.android.push.TileTap
import dev.hermes.android.push.missedCallSummaryTitle
import dev.hermes.android.push.tileTap
import dev.hermes.android.ui.setupDustSize
import dev.hermes.android.ui.setupGather
import dev.hermes.android.ui.setupGatherTarget
import dev.hermes.android.updates.DOWNLOAD_NOTICE_MILLIS
import dev.hermes.android.updates.downloadNoticeDue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Round 3, alive-calls S4 pass 4: Root's review of passes 2b and 2c (`.unlazy/release-1211/REVIEW-ALIVE-CALLS-P2.md`), its four
 * Musts, its five Shoulds and its three nits. Every case here fails on the base that has not got the fix yet, at the seam the item
 * lives in: a pure function wherever the decision can be read, and the one source fact where the decision is a PendingIntent or a
 * composition.
 */
class AliveCallsPass4Test {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/java").isDirectory }) {
        "Run this check from the Beacon app, Android project or repository root."
    }

    private fun source(path: String) = File(app, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    /** The body of the one declaration after [marker], from its first `{` to the line that closes it. */
    private fun body(text: String, marker: String): String {
        val at = text.indexOf(marker)
        assertTrue("$marker is gone", at >= 0)
        val from = text.indexOf('{', at)
        return text.substring(from + 1, text.indexOf("\n    }", from).takeIf { it > 0 } ?: text.length)
    }

    private fun approval(tool: String, arguments: String) = CallToolApproval.from(JSONObject(
        """{"request_id":"r1","proposal_id":"pppppppppppppppppppppppppppppppp","tool_name":"$tool","arguments":$arguments}"""))

    // --- Must 1: Talk is an activity intent for the unlock, not a service that then starts an activity -------------------------

    @Test fun talkOnTheKeepConnectedNoticeAsksTheUnlockItself() {
        val service = source("push/KeepConnectedService.kt")
        assertFalse("Talk still starts the service, which Android 12+ blocks from starting an activity", service.contains("ACTION_TALK"))
        // An expression-bodied function has no brace of its own, so the window is the lines it is written on.
        val talk = service.substringAfter("internal fun keepConnectedTalkPending(").substringBefore("\n\n")
        assertTrue("Talk is not an activity intent: the trampoline is only moved, not removed", talk.contains("PendingIntent.getActivity("))
        assertTrue("Talk does not hand the call to the unlock activity", talk.contains("AssistUnlockActivity.intent("))
    }

    // --- Must 2: the icon's own entries are published at start, and the share target names this build's package ----------------

    @Test fun theIconsOwnEntriesArePublishedWithTheChatsNotDeclared() {
        val xml = File(app, "src/main/res/xml/shortcuts.xml").readText()
        assertFalse("Call Beacon is still a static entry naming one package", xml.contains("android:shortcutId=\"call_beacon\""))
        assertFalse("New chat is still a static entry naming one package", xml.contains("android:shortcutId=\"new_chat\""))
        assertTrue("the share target went with them", xml.contains("<share-target>"))
        // The one package the file may name is this build's own: every build type overrides it with its own application id.
        assertEquals("the share target names a package no build type installs", listOf("android:targetPackage=\"dev.hermes.android\""),
            Regex("""android:targetPackage="([^"]*)"""").findAll(xml).map { it.value }.toList())
        mapOf("debug" to "dev.hermes.android.debug", "stable" to "dev.hermes.android.stable").forEach { (type, id) ->
            val own = File(app, "src/$type/res/xml/shortcuts.xml")
            assertTrue("$type has no share target of its own, so a share lands nowhere", own.isFile)
            assertTrue("$type's share target names ${own.readText()}", own.readText().contains("android:targetPackage=\"$id\""))
        }
        // Published with row 55's chats, and labelled through the app's own words rather than a resource only English reads.
        val shortcuts = source("shortcuts/ConversationShortcuts.kt")
        assertTrue("Call Beacon is not published", shortcuts.contains("Intent.ACTION_ASSIST"))
        assertTrue("Call Beacon does not follow the app's language", shortcuts.contains("serviceText(context, \"Call Beacon\")"))
        assertTrue("New chat does not follow the app's language", shortcuts.contains("serviceText(context, \"New chat\")"))
        val strings = File(app, "src/main/res/values/strings.xml").readText()
        assertFalse("the static Call Beacon label is still a string", strings.contains("shortcut_call_beacon"))
        assertFalse("the static New chat label is still a string", strings.contains("shortcut_new_chat"))
        assertTrue("the icon no longer declares the share target", File(app, "src/main/AndroidManifest.xml").readText().contains("android.app.shortcuts"))
    }

    // --- Must 3: Allow once only when the notice shows everything --------------------------------------------------------------

    @Test fun theShadeOffersAllowOnceOnlyWhenItShowsTheWholeRequest() {
        // A mail with a cc fills the three lines with fields, so its body never reaches the shade.
        val mail = callApprovalNotice(approval("mcp__gmail__send_email",
            """{"to":"a@example.com","cc":"b@example.com","subject":"The loft","body":"Thursday works."}"""))
        assertEquals(3, mail.lines.size)
        assertFalse("the body was dropped and the shade still offers Allow once", mail.complete)
        assertFalse(mayAllowFromTheShade(mail, needsScreen = false))
        // A 500-character command is cut at 96, so 405 characters of it never reach the shade.
        val command = callApprovalNotice(approval("terminal", """{"command":"${"x".repeat(500)}"}"""))
        assertTrue("the command is shown whole, so this case proves nothing", command.lines.single().length < 500)
        assertFalse("the command was clipped and the shade still offers Allow once", command.complete)
        // An MCP tool whose arguments use keys the summary does not read shows nothing but its title.
        val unknown = callApprovalNotice(approval("mcp__db__query", """{"sql":"select 1"}"""))
        assertTrue("the unknown-key notice draws a line now", unknown.lines.isEmpty())
        assertFalse(unknown.complete)
        assertFalse(mayAllowFromTheShade(unknown, needsScreen = false))
        // Two lines are shown whole, but a heads-up shows one: they still need Review request.
        val twoLines = callApprovalNotice(approval("write_file", """{"path":"notes/today.md","content":"hello"}"""))
        assertTrue(twoLines.complete)
        assertFalse("a two-line request needs Review request", mayAllowFromTheShade(twoLines, needsScreen = false))
        // One short line shown whole keeps its Allow once, unless the tool opens another app.
        val whole = callApprovalNotice(approval("read_file", """{"path":"notes/today.md"}"""))
        assertTrue(whole.complete)
        assertTrue(mayAllowFromTheShade(whole, needsScreen = false))
        assertFalse("a tool that opens another app may be allowed unseen", mayAllowFromTheShade(whole, needsScreen = true))
        // The guard that could never fail is gone: three lines of 96 are 288 characters, never 640.
        assertFalse("the shade still decides by a character count", source("voice/BeaconCallService.kt").contains("<=640"))
    }

    @Test fun unseenAttachmentNeverPermitsShadeApproval() {
        val attachment = callApprovalNotice(approval("mcp__gmail__send_email",
            """{"to":"a${'@'}example.com","subject":"Hi","body":"See you","attachments":["notes/tax.pdf"]}"""))
        assertFalse("attachment is hidden", attachment.complete)
    }

    @Test fun unseenSecondBodyNeverPermitsShadeApproval() {
        val twoBodies = callApprovalNotice(approval("write_file", """{"content":"a","body":"b"}"""))
        assertFalse("second body is hidden", twoBodies.complete)
    }

    @Test fun changingWhitespaceRequiresReviewAndAPathIsShownWhole() {
        val multiline = callApprovalNotice(approval("terminal", """{"command":"echo a\necho b"}"""))
        assertFalse("line breaks were changed", multiline.complete)
        val deepPath = callApprovalNotice(approval("read_file", """{"path":"one/two/three"}"""))
        assertTrue("the whole path is shown, so it is complete", deepPath.complete)
        assertEquals(listOf("\u2068one/two/three\u2069"), deepPath.lines)
        assertTrue("one short whole line may be allowed", mayAllowFromTheShade(deepPath, needsScreen = false))
    }

    // --- Must 4: a failed or cancelled download takes its progress notice with it ---------------------------------------------

    @Test fun aFailedDownloadTakesItsNoticeWithIt() {
        val manager = source("updates/UpdateManager.kt")
        val cleanup = body(manager, "private suspend fun download(").substringAfter("finally {")
        assertFalse("the cleanup still skips a download that failed while Downloading", cleanup.contains("phase != UpdatePhase.Downloading"))
        assertTrue("a failed download leaves its progress notice in the shade",
            cleanup.trimStart().substringBefore('\n').let { it.contains("notifications.cancel(NOTIFICATION_ID)") }
                || cleanup.contains("\n            notifications.cancel(NOTIFICATION_ID)"))
    }

    // --- Should 1: a missed call the owner dismissed stays dismissed -----------------------------------------------------------

    @Test fun aDismissedMissedCallDoesNotComeBackWhenItsReasonLands() {
        val service = source("push/BeaconMessagingService.kt")
        val reason = service.substringAfter("val reason = dev.hermes.android.voice.missedCallReason")
        assertTrue("the reason re-posts a notice the owner already swiped away", reason.contains("missedCallPosted(invite.key)"))
    }

    // --- Should 2: the progress notice updates at most once a second, and only on a new percentage -----------------------------

    @Test fun theProgressNoticeUpdatesUnderFiveTimesASecondAndOnlyOnANewPercent() {
        val perSecond = 1000 / DOWNLOAD_NOTICE_MILLIS
        assertTrue("the notice updates $perSecond times a second", perSecond <= 5)
        assertFalse("an unchanged percentage is posted again", downloadNoticeDue(percent = 41, shown = 41, postedAt = 1_000, now = 5_000))
        assertFalse("a new percentage is posted twice inside a second", downloadNoticeDue(percent = 41, shown = 40, postedAt = 1_000, now = 1_400))
        assertTrue("a new percentage a second later is never posted", downloadNoticeDue(percent = 41, shown = 40, postedAt = 1_000, now = 2_000))
        val manager = source("updates/UpdateManager.kt")
        val download = body(manager, "private suspend fun download(")
        assertTrue("the download does not ask when its notice is due", download.contains("downloadNoticeDue("))
        assertTrue("the in-app bar lost its own faster updates", download.contains("now - lastPublished"))
    }

    // --- Should 3: the tile asks the unlock on a locked phone and always closes the shade ---------------------------------------

    @Test fun theTileAsksTheUnlockWhenLockedAndAlwaysClosesTheShade() {
        assertEquals("a locked phone is opened behind the keyguard", TileTap.UnlockFirst, tileTap(callId = "call-1", locked = true))
        assertEquals(TileTap.UnlockFirst, tileTap(callId = null, locked = true))
        assertEquals(TileTap.OpenCall, tileTap(callId = "call-1", locked = false))
        assertEquals(TileTap.StartCall, tileTap(callId = null, locked = false))
        val tile = source("push/CallTile.kt")
        assertTrue("the tile cannot ask for the unlock", tile.contains("AssistUnlockActivity.intent("))
        assertTrue("the tile leaves the shade open", tile.contains("startActivityAndCollapse("))
        assertFalse("the tile still starts an activity that closes no shade", tile.contains("openBeacon(this,"))
    }

    // --- Should 4: the closing gather starts below its end ----------------------------------------------------------------------

    @Test fun theClosingGatherStartsBelowItsEnd() {
        assertEquals(1.0, setupGatherTarget("done").toDouble(), 0.0001)
        assertTrue("the page before the end rests at the end already, so the gather has nowhere to come from",
            setupGather("permission-full-screen") < setupGatherTarget("done"))
        val shell = source("ui/SetupShell.kt")
        assertTrue("the gather is not animated from the page before it", shell.contains("animateFloatAsState("))
        assertFalse("the gather still sits behind its own branch, which starts at its end value", shell.contains("if (gatherPlays && motion)"))
        assertFalse("a page that waits still plays a gather", shell.contains("setupGatherPlays"))
    }

    /** The dust is drawn behind a 28 dp mark inside a 48 dp box: smaller than the mark and no capture shows it at all. */
    @Test fun theDustShowsAroundTheMarkOnEveryPage() {
        listOf("connect", "voice-provider", "permission-microphone", "permission-full-screen", "done").forEach { page ->
            val dust = setupDustSize(setupGather(page))
            // At least 5 dp of glow has to read around the 28 dp mark, or the capture shows a plain mark.
            assertTrue("$page's dust ($dust dp) hides under the 28 dp mark", dust > 33f)
            assertTrue("$page's dust ($dust dp) is clipped by the 48 dp box", dust <= 48f)
        }
    }

    // --- Nit 1: the summary over the missed calls says the real count ----------------------------------------------------------

    @Test fun theSummarySaysHowManyCallsWereMissed() {
        assertEquals("Missed call", missedCallSummaryTitle(1))
        assertEquals("2 missed calls", missedCallSummaryTitle(2))
        assertEquals("5 missed calls", missedCallSummaryTitle(5))
    }

    // --- Nit 2: no test-only helper lives in the app ---------------------------------------------------------------------------

    @Test fun noTestOnlyHelperSitsInTheApp() {
        listOf("permissionPreviewSteps", "keepConnectedLinkTag", "keepConnectedLinkMoves").forEach { helper ->
            val hits = File(app, "src/main").walkTopDown().filter { it.extension == "kt" }
                .filter { it.readText().contains("fun $helper(") }.map { it.name }.toList()
            assertTrue("$helper is a test-only helper living in the app: $hits", hits.isEmpty())
        }
    }

    // --- Nit 3: the arc is drawn at the size the mark is given -----------------------------------------------------------------

    @Test fun theArcDrawsAtTheSizeItIsGiven() {
        val link = source("ui/KeepConnectedLink.kt")
        assertTrue("the arc is not told the mark's size", link.contains("KeepConnectedArc(size)"))
        assertFalse("the arc draws at a fixed 28 dp whatever the mark is", link.contains("Canvas(Modifier.size(28.dp))"))
    }
}
