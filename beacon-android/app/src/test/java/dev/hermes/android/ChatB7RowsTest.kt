package dev.hermes.android

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativeSkillUsage
import dev.hermes.android.ui.BeaconPresence
import dev.hermes.android.ui.CutCodeLines
import dev.hermes.android.ui.LEARNED_FLIGHT_MILLIS
import dev.hermes.android.ui.LearnedDustFlightHost
import dev.hermes.android.ui.MotionTier
import dev.hermes.android.ui.JobLane
import dev.hermes.android.ui.JobRun
import dev.hermes.android.ui.RichItem
import dev.hermes.android.ui.RichItemKind
import dev.hermes.android.ui.RunningHere
import dev.hermes.android.ui.Workbench
import dev.hermes.android.ui.without
import dev.hermes.android.ui.beaconMarkAvatarSize
import dev.hermes.android.ui.chatStarterChips
import dev.hermes.android.ui.lastChatStarter
import dev.hermes.android.ui.learnedFlightId
import dev.hermes.android.ui.recentLearnedSkillStarters
import dev.hermes.android.ui.richItems
import dev.hermes.android.ui.setupRestartNeededAfter
import dev.hermes.android.ui.skillCommandSlug
import dev.hermes.android.ui.starterDraft
import dev.hermes.android.updates.PluginInstallStage
import dev.hermes.android.updates.PluginInstallUi
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatB7RowsTest {
    private val now = Instant.parse("2026-12-20T00:00:00Z").toEpochMilli()
    private fun stamp(daysAgo: Long) = Instant.ofEpochMilli(now - daysAgo * 86_400_000L).toString()
    private fun skill(name: String, enabled: Boolean = true, createdDaysAgo: Long? = null, patchedDaysAgo: Long? = null, uses: Int = 0) = NativeSkill(
        name = name, description = "Synthetic skill", category = "synthetic", enabled = enabled, provenance = "agent",
        usage = NativeSkillUsage(uses = uses, createdAt = createdDaysAgo?.let(::stamp).orEmpty(), lastPatchedAt = patchedDaysAgo?.let(::stamp).orEmpty(), createdBy = if (createdDaysAgo != null) "agent" else ""),
    )

    @Test fun starterChipsComeFromThisProfilesSkillsCommandsAndLastChat() {
        val skills = listOf(skill("deploy-watch", uses = 5), skill("off", enabled = false), skill("inbox-triage", uses = 1))
        val commands = listOf(
            json("name" to "/learn", "description" to "Learn", "runs" to true),
            json("name" to "/plan", "description" to "Plan", "runs" to true),
            json("name" to "/redraw", "description" to "Redraw", "runs" to true),
            json("name" to "/custom", "description" to "Own", "own" to true, "runs" to true),
        )
        val sessions = listOf(
            json("session_id" to "old", "title" to "Older chat", "profile" to "default", "last_active" to 1_700_000_100.0, "message_count" to 2),
            json("session_id" to "new", "title" to "Newer chat", "profile" to "default", "last_active" to 1_700_000_200.0, "message_count" to 2),
            json("session_id" to "other-profile", "title" to "Not mine", "profile" to "work", "last_active" to 1_700_000_900.0, "message_count" to 2),
        )
        val chips = chatStarterChips(skills, commands, sessions, "default", now)
        assertEquals(listOf("/deploy-watch", "/inbox-triage"), chips.filter { it.kind == dev.hermes.android.ui.StarterKind.Skill }.map { it.fill })
        assertTrue(chips.none { it.fill == "/off" })
        assertTrue(chips.none { it.fill == "/redraw " })
        assertTrue(chips.filter { it.kind == dev.hermes.android.ui.StarterKind.Command }.any { it.fill == "/learn " })
        val last = chips.single { it.kind == dev.hermes.android.ui.StarterKind.LastChat }
        assertEquals("Newer chat", last.label)
        assertEquals("new", last.chat?.optString("session_id"))
        assertTrue("no chip writes a chat's id into the box", chips.none { "/resume" in it.fill })
    }

    @Test fun aChipGoesBeforeHisWordsAndTakesAnotherChipsPlace() {
        val chips = chatStarterChips(listOf(skill("inbox-triage")), listOf(json("name" to "/plan", "description" to "Plan", "runs" to true)), emptyList(), "default", now)
        fun tap(fill: String, box: String) = starterDraft(fill, box, chips)
        assertEquals("/plan ", tap("/plan ", ""))
        assertEquals("/plan a week in Rome", tap("/plan ", "a week in Rome"))
        assertEquals("/plan ", tap("/plan ", "/inbox-triage"))
        assertEquals("/inbox-triage a week in Rome", tap("/inbox-triage", "/plan a week in Rome"))
        assertEquals("/plan /planet is his own", tap("/plan ", "/planet is his own"))
    }

    @Test fun aNewChatOffersUpToThreeNewestRecentlyLearnedSkills() {
        val skills = listOf(
            skill("one", createdDaysAgo = 3), skill("two", createdDaysAgo = 1), skill("three", patchedDaysAgo = 0),
            skill("four", createdDaysAgo = 2), skill("old", createdDaysAgo = 20), skill("disabled", enabled = false, createdDaysAgo = 0),
        )
        val recent = recentLearnedSkillStarters(skills, now)
        assertEquals(listOf("three", "two", "four"), recent.map { it.id.removePrefix("learned-skill:") })
        assertEquals(listOf("/three", "/two", "/four"), recent.map { it.fill })
        assertEquals(3, recent.size)
    }

    @Test fun skillCommandsUseHermesSlug() {
        assertEquals("foo-bar", skillCommandSlug("Foo Bar"))
        assertEquals("my-skill-extra", skillCommandSlug("My_Skill + Extra"))
        assertEquals("plan-trip", skillCommandSlug("  Plan   Trip  "))
    }

    @Test fun lastChatIgnoresArchivedAndLocalOnlyRows() {
        val sessions = listOf(
            json("session_id" to "archived", "title" to "Archived", "profile" to "default", "archived" to true, "last_active" to 1_700_000_900.0, "message_count" to 2),
            json("session_id" to "live", "title" to "Synthetic chat", "profile" to "default", "last_active" to 1_700_000_100.0, "message_count" to 2),
        )
        assertEquals("live", lastChatStarter(sessions, "default")?.chat?.optString("session_id"))
        assertEquals("Synthetic chat", lastChatStarter(sessions, "default")?.label)
    }

    @Test fun lastChatUsesTheRowIdKeepsTheTitleAndSkipsTheOpenChat() {
        val longTitle = "A very long planning chat title ".repeat(6).trim()
        val sessions = listOf(
            json("session_id" to "older", "title" to "Same title", "profile" to "default", "last_active" to 1_700_000_100.0, "message_count" to 2),
            json("session_id" to "newer", "title" to "Same title", "profile" to "default", "last_active" to 1_700_000_200.0, "message_count" to 2),
            json("session_id" to "long", "title" to longTitle, "profile" to "default", "last_active" to 1_700_000_300.0, "message_count" to 2),
        )
        // The chip carries its own row, so a long or repeated title still opens exactly one chat.
        val newest = requireNotNull(lastChatStarter(sessions, "default"))
        assertEquals("long", newest.id.removePrefix("last-chat:"))
        assertEquals(longTitle, newest.label)
        assertEquals("long", newest.chat?.optString("session_id"))
        // With the newest chat open, the chip skips it and opens the next one.
        val next = requireNotNull(lastChatStarter(sessions, "default", openSessionId = "long"))
        assertEquals("Same title", next.label)
        assertEquals("newer", next.chat?.optString("session_id"))
        // A chat with no name yet shows no raw id.
        assertEquals("", lastChatStarter(listOf(json("session_id" to "raw-id", "profile" to "default", "last_active" to 1_700_000_100.0)), "default")?.label)
        // The chat open now is never offered back to itself.
        assertNull(lastChatStarter(sessions.filter { it.optString("session_id") == "long" }, "default", openSessionId = "long"))
        assertNull("An empty chat is no suggestion", lastChatStarter(listOf(json("session_id" to "empty", "title" to "New chat", "profile" to "default", "message_count" to 0)), "default"))
    }

    private val scope = Scope("https://example.com", "owner", "default", "chat")
    private fun code(lines: Int, words: String = "line") = "```kotlin\n" + (1..lines).joinToString("\n") { "$words $it" } + "\n```"
    private fun writing(text: String, stream: String = "run-1") = ChatState(sessionId = "chat", streamId = stream, liveText = text)
    private fun saved(text: String) = ChatState(sessionId = "chat", messages = listOf(Message("u1", "user", "Synthetic question"), Message("a1", "assistant", text)))
    private fun Workbench.sees(chat: ChatState, room: Boolean = true) = runBlocking { read(scope, chat) { room } }

    @Test fun onlyAPageAPdfOrCodeItsBubbleCutsOpensByItself() {
        fun opens(text: String) = richItems(text).filter { it.opensByItself }.map { it.kind }
        assertEquals(emptyList<RichItemKind>(), opens(code(5)))
        assertEquals(emptyList<RichItemKind>(), opens(code(CutCodeLines)))
        assertEquals(listOf(RichItemKind.Code), opens(code(CutCodeLines + 1)))
        assertEquals(listOf(RichItemKind.Page), opens("```html\n<p>Hello</p>\n```"))
        assertEquals("a page half written", emptyList<RichItemKind>(), opens("```mermaid\ngraph TD; A-->"))
        assertEquals("a picture in its bubble", emptyList<RichItemKind>(), opens("```svg\n<svg/>\n```"))
        assertEquals(listOf(RichItemKind.Pdf), opens("Here it is.\n\nMEDIA:/tmp/report.pdf"))
        assertEquals(emptyList<RichItemKind>(), opens("MEDIA:/tmp/picture.png"))
        assertEquals(2, richItems("${code(2)}\n\n${code(3)}").size)
    }

    @Test fun anOldItemNeverOpensAndANewOneOpensOnce() {
        val bench = Workbench().apply { enter(scope) }
        bench.sees(saved(code(40)))
        assertNull("a saved chat", bench.open)
        bench.sees(writing(code(5)))
        assertNull("five lines", bench.open)
        bench.sees(writing(code(20)))
        assertEquals(20, bench.open?.item?.source?.lines()?.size)
        bench.sees(writing(code(30)))
        assertEquals("it grows with the reply", 30, bench.open?.item?.source?.lines()?.size)
        bench.close()
        bench.sees(writing(code(35)))
        assertNull("closed while it is written", bench.open)
        bench.sees(writing(code(35) + "\n\n" + code(19, "next")))
        assertEquals("the next new item", "next 1", bench.open?.item?.source?.lines()?.first())
        bench.close()
        bench.sees(saved(code(35) + "\n\n" + code(19, "next")))
        assertNull("the reply ends", bench.open)
    }

    @Test fun aReplyIsKnownByTheMessageItAnswersNotByItsStream() {
        val bench = Workbench().apply { enter(scope) }
        fun answering(id: String, text: String, stream: String = "run-1") = writing(text, stream).copy(messages = listOf(Message(id, "user", "Synthetic question")))
        bench.sees(answering("u1", code(20)))
        bench.close()
        bench.sees(answering("u1", "", "run-2"))
        bench.sees(answering("u1", code(24), "run-2"))
        assertNull("the same reply after a reconnect", bench.open)
        bench.sees(answering("added", code(24) + "\n\nMore", "run-2"))
        assertNull("a message added meanwhile", bench.open)
        bench.enter(scope.copy(session = "other")); bench.enter(scope)
        bench.sees(answering("added", code(24), "run-2"))
        assertNull("back from another chat", bench.open)
        bench.sees(answering("u2", "", "run-2"))
        bench.sees(answering("u2", code(30), "run-2"))
        assertEquals("written again in the next reply, with the same beginning", 30, bench.open?.item?.source?.lines()?.size)
    }

    @Test fun aStreamThatEndsWithNothingSavedOpensNoOlderReply() {
        val bench = Workbench().apply { enter(scope) }
        val old = saved(code(40))
        bench.sees(old.copy(streamId = "run-1"))
        bench.sees(old)
        assertNull(bench.open)
        bench.sees(old.copy(streamId = "run-1"))
        bench.sees(old.copy(messages = old.messages + Message("a2", "assistant", code(19, "new"))))
        assertEquals("new 1", bench.open?.item?.source?.lines()?.first())
    }

    @Test fun theEndOfAReplyKeepsTheItemAndTakesItsLastWords() {
        val bench = Workbench().apply { enter(scope) }
        bench.sees(writing(code(20).removeSuffix("20\n```")))
        bench.sees(saved(code(24)))
        assertEquals(24, bench.open?.item?.source?.lines()?.size)
        val open = bench.open
        bench.sees(saved(code(24)))
        assertTrue("nothing new to draw", bench.open === open)
        bench.sees(ChatState(sessionId = "chat", streamId = "run-2", liveText = "Words"))
        bench.sees(saved(code(24)).let { it.copy(messages = it.messages + Message("a2", "assistant", code(19, "all at once"))) })
        assertEquals("a block first seen in the saved reply", "all at once 1", bench.open?.item?.source?.lines()?.first())
    }

    /** Row 21: one pane at a time, and the jobs are of no chat. */
    @Test fun theJobsStayUntilClosedOrUntilAnotherItemIsOpened() {
        val bench = Workbench().apply { enter(scope) }
        bench.sees(writing(code(20)))
        bench.showJobs(all = false)
        assertNull("one pane", bench.open)
        bench.sees(writing(code(20) + "\n\n" + code(19, "next")))
        assertNull("nothing takes their place by itself", bench.open)
        bench.enter(scope.copy(session = "other"))
        assertEquals("another chat", false, bench.jobs?.all)
        bench.show(scope.copy(session = "other"), RichItem(RichItemKind.Code, "short", "kotlin"))
        assertNull(bench.jobs)
        bench.showJobs(all = true)
        bench.close()
        assertNull(bench.jobs); assertNull(bench.open)
    }

    @Test fun aJobThatStandsWithItsButtonsAboveIsNotListedAgain() {
        fun run(id: String) = JobRun(id, id, "Running", 1, 0)
        val here = RunningHere(scope, setOf("process:p1")) {}
        val lanes = listOf(
            JobLane("a", scope.profile, "This chat", listOf(run("process:p1"), run("process:p2")), session = scope.session),
            JobLane("b", scope.profile, "Another chat", listOf(run("process:p1")), session = "other"),
            JobLane("c", scope.profile, "A schedule", listOf(run("process:p1"))))
        assertEquals(listOf("a" to listOf("process:p2"), "b" to listOf("process:p1"), "c" to listOf("process:p1")), lanes.without(here).map { lane -> lane.key to lane.runs.map { it.id } })
        assertEquals("a lane with nothing left goes", emptyList<JobLane>(), lanes.take(1).without(RunningHere(scope, setOf("process:p1", "process:p2")) {}))
    }

    @Test fun whatHeTappedStaysAndWhatCameWithoutRoomIsNotOpenedLater() {
        val bench = Workbench().apply { enter(scope) }
        bench.sees(writing(code(20)), room = false)
        bench.sees(writing(code(22)))
        assertNull(bench.open)
        bench.show(scope, RichItem(RichItemKind.Code, "short", "kotlin"))
        bench.sees(writing(code(22) + "\n\n" + code(19, "next")))
        assertEquals("short", bench.open?.item?.source)
        bench.enter(scope)
        assertEquals("the same chat after a fold", "short", bench.open?.item?.source)
        bench.enter(scope.copy(profile = "other"))
        assertNull("another profile", bench.open)
    }

    @Test fun dustFlightIsFullMotionOnlyAndZeroPointNineSeconds() {
        assertEquals(900, LEARNED_FLIGHT_MILLIS)
        assertEquals("learned:1", learnedFlightId("learned:1", live = true, tier = MotionTier.Full))
        assertNull(learnedFlightId("learned:1", live = true, tier = MotionTier.Calm))
        assertNull(learnedFlightId("learned:1", live = true, tier = MotionTier.Still))
        assertNull(learnedFlightId("learned:1", live = false, tier = MotionTier.Full))
        assertNull(learnedFlightId(null, live = true, tier = MotionTier.Full))
    }

    @Test fun aLearnedCardSendsItsDustOnceThoughAnotherCardFlewSince() {
        val card = Rect(40f, 320f, 360f, 440f)
        val host = LearnedDustFlightHost()
        host.play("learned:1", card)
        assertNull("no header to fly to yet", host.flight.value)
        host.headerBounds = Rect(12f, 12f, 60f, 60f)
        host.play("learned:1", card)
        assertEquals("learned:1", host.flight.value?.id)
        host.play("learned:2", card)
        assertEquals("learned:2", host.flight.value?.id)
        host.play("learned:1", card)
        assertEquals("a card that is only scrolled", "learned:2", host.flight.value?.id)
    }

    @Test fun theBeadonMarkGrowsIntoTheCallState() {
        assertEquals(48.dp * .72f, beaconMarkAvatarSize(48.dp, BeaconPresence.Idle))
        assertTrue(beaconMarkAvatarSize(48.dp, BeaconPresence.OnCall) > beaconMarkAvatarSize(48.dp, BeaconPresence.Thinking))
        assertEquals(48.dp * .88f, beaconMarkAvatarSize(48.dp, BeaconPresence.OnCall))
    }

    @Test fun setupKeepsTheRestartChipAfterRestartLaterAndClearsItOnceDone() {
        assertTrue(setupRestartNeededAfter(false, PluginInstallUi(stage = PluginInstallStage.NeedsRestart)))
        assertTrue(setupRestartNeededAfter(false, PluginInstallUi(stage = PluginInstallStage.Restarting)))
        assertTrue(setupRestartNeededAfter(false, PluginInstallUi(stage = PluginInstallStage.Failed, restartPending = true)))
        // Restart later resets to Idle: the promise to restart Hermes remains on the final setup page.
        assertTrue(setupRestartNeededAfter(true, PluginInstallUi(stage = PluginInstallStage.Idle)))
        assertEquals(false, setupRestartNeededAfter(true, PluginInstallUi(stage = PluginInstallStage.Done)))
        assertEquals(false, setupRestartNeededAfter(false, PluginInstallUi(stage = PluginInstallStage.Done)))
    }
}
