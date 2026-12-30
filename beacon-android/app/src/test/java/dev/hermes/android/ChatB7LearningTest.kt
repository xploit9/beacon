package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.ui.BeaconEventKind
import dev.hermes.android.ui.BeaconEventState
import dev.hermes.android.ui.learnedCardEvent
import dev.hermes.android.ui.learnedRows
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatB7LearningTest {
    private fun skillNote(id: String, name: String, action: String, at: Long, detail: Boolean = true): LearningNote {
        val verb = when (action) { "create" -> "created"; "delete", "remove_file" -> "removed"; "write_file" -> "written"; else -> "patched" }
        return LearningNote(id, "Skill '$name' $verb", at, "skill", if (detail) json("action" to action, "name" to name) else JSONObject())
    }

    @Test fun ownerSequenceMakesOneCardThreeRowsAndNoPlainLine() {
        val base = 1_700_000_000_000L
        val notes = buildList {
            add(skillNote("a1", "a", "create", base + 1))
            add(skillNote("a2", "a", "patch", base + 2))
            add(skillNote("a3", "a", "patch", base + 3))
            for (i in 1..15) add(skillNote("b$i", "b", if (i == 1) "create" else "patch", base + 3 + i))
            add(skillNote("a4", "a", "patch", base + 25))
            add(skillNote("c1", "c", "patch", base + 26))
        }
        val messages = listOf(
            0 to Message("u1", "user", "Synthetic question", recordedAt = base),
            1 to Message("reply", "assistant", "Synthetic reply", recordedAt = base + 5_000),
        )
        val out = interleaveLearningNotes(messages, notes)
        val cards = out.filter { it.second.displayKind == "learning" }
        assertEquals("one Learned card for the whole turn", 1, cards.size)
        val cardNotes = cards.single().second.learning
        assertEquals(20, cardNotes.size)
        val rows = learnedRows(cardNotes)
        assertEquals("a, b and c make exactly three rows", 3, rows.size)
        val a = rows.single { it.name == "a" }
        assertEquals("New skill", a.label)
        assertEquals(3, a.updates)
        assertEquals(4, a.notes.size)
        val b = rows.single { it.name == "b" }
        assertEquals("New skill", b.label)
        assertEquals(14, b.updates)
        assertEquals(15, b.notes.size)
        val c = rows.single { it.name == "c" }
        assertEquals("Skill updated", c.label)
        assertEquals(0, c.updates)
        assertEquals(1, c.notes.size)
        // No plain learning line sits beside the card.
        assertTrue(out.filter { it.second.role == "system" }.all { it.second.displayKind == "learning" })
    }

    /** The owner's screenshot with synthetic names: only the skill Hermes created is new, a file written into a skill that is there updates it. */
    @Test fun aFileWrittenIntoASkillThatExistsIsAnUpdateNotANewSkill() {
        for (detail in listOf(true, false)) {
            var at = 1_700_000_000_000L
            val notes = buildList {
                add(skillNote("a1", "a", "write_file", ++at, detail)); add(skillNote("a2", "a", "patch", ++at, detail))
                for (i in 1..15) {
                    add(skillNote("b$i", "b", if (i == 1) "create" else if (i % 2 == 0) "write_file" else "patch", ++at, detail))
                    if (i == 7) add(skillNote("a3", "a", "patch", ++at, detail))
                }
                add(skillNote("c1", "c", "patch", ++at, detail))
            }
            assertEquals(listOf("a" to "Skill updated", "b" to "New skill", "c" to "Skill updated"), learnedRows(notes).map { it.name to it.label })
            assertEquals(listOf(3, 15, 1), learnedRows(notes).map { it.notes.size })
            assertEquals(listOf(0, 14, 0), learnedRows(notes).map { it.updates })
        }
        val dropped = learnedRows(listOf(skillNote("d1", "d", "remove_file", 5))).single()
        assertEquals("a file removed from a skill leaves the skill", "Skill updated", dropped.label)
    }

    @Test fun aSkillDeletedInTheSameTurnIsRemovedAndAWaitingChangeKeepsItsButtons() {
        val gone = learnedRows(listOf(skillNote("a1", "a", "create", 1), skillNote("a2", "a", "patch", 2), skillNote("a3", "a", "delete", 3))).single()
        assertEquals("Skill removed", gone.label)
        assertEquals("Skill 'a' removed", learnedCardEvent(gone, { template, _ -> template }).spoken)
        val staged = LearningNote("a5", "Skill change is waiting.", 5, "skill", json("action" to "patch", "name" to "a", "pending_id" to "skill-1"))
        val rows = learnedRows(listOf(skillNote("a4", "a", "patch", 4), staged, skillNote("a6", "a", "patch", 6)))
        assertEquals(listOf("Skill updated", "Skill change"), rows.map { it.label })
        assertEquals("skill-1", rows.last().waiting?.id)
    }

    @Test fun aCachedPlainNoteFrom1210ReadsAndMergesLikeADetailNote() {
        val base = 1_700_000_000_000L
        val cached = listOf(
            skillNote("a1", "a", "create", base + 1, detail = false),
            skillNote("a2", "a", "patch", base + 2, detail = false),
            skillNote("a3", "a", "patch", base + 3, detail = false),
            LearningNote("old-plain", "Skill 'b' patched", base + 4, ""),
        )
        assertTrue(cached.all(::isLearnedCardNote))
        val rows = learnedRows(cached)
        assertEquals(2, rows.size)
        assertEquals("New skill", rows.first { it.name == "a" }.label)
        assertEquals(2, rows.first { it.name == "a" }.updates)
        assertEquals("Skill updated", rows.first { it.name == "b" }.label)
        assertEquals(1, rows.first { it.name == "b" }.notes.size)
        assertFalse(isLearnedCardNote(LearningNote("p", "Plugin card", 1, "plugin")))
    }

    @Test fun aSideAnswerDoesNotSplitTheTurnsLearnedCard() {
        val base = 1_700_000_000_000L
        val messages = listOf(
            0 to Message("u1", "user", "Synthetic question", recordedAt = base),
            1 to Message("reply", "assistant", "Synthetic reply", recordedAt = base + 5_000),
        )
        val notes = listOf(
            skillNote("a1", "a", "create", base + 10),
            LearningNote("btw1", "[btw]\nSynthetic answer", base + 11, "btw"),
            skillNote("a2", "a", "patch", base + 12),
        )
        val out = interleaveLearningNotes(messages, notes)
        assertEquals(1, out.count { it.second.displayKind == "learning" && it.second.learning.any(::isLearnedCardNote) })
        assertEquals(2, out.first { it.second.displayKind == "learning" }.second.learning.size)
        assertTrue(out.any { it.second.displayKind == "learning" && it.second.learning.singleOrNull()?.kind == "btw" })
    }

    @Test fun hermesPrintedLearningLineNeverDrawsBesideTheLearnedCard() {
        val printed = "Self-improvement review: Skill 'a' patched"
        assertEquals("", transcriptStatusLine(printed, hasLearnedCard = true))
        assertEquals(printed, transcriptStatusLine(printed, hasLearnedCard = false))
        assertEquals("Model fallback: using beta", transcriptStatusLine("Model fallback: using beta", hasLearnedCard = true))
        assertEquals("Connection lost", transcriptStatusLine("Connection lost", hasLearnedCard = true))
    }

    @Test fun learnedCardEventKeepsTheSkillFaceShortAndHermesSentenceFirst() {
        val base = 1_700_000_000_000L
        val notes = listOf(
            LearningNote("a1", "Skill 'daily-brief' created.", base + 1, "skill", json("action" to "create", "name" to "Daily brief")),
            LearningNote("a2", "Skill 'daily-brief' patched.", base + 2, "skill", json("action" to "patch", "name" to "Daily brief", "old" to "Run at 7", "new" to "Run at 8")),
            LearningNote("a3", "Skill 'daily-brief' patched again.", base + 3, "skill", json("action" to "patch", "name" to "Daily brief", "old" to "Run at 8", "new" to "Run at 9")),
        )
        val event = learnedCardEvent(learnedRows(notes).single(), { template, count -> "L:$template:$count" })
        assertEquals("New skill", event.title)
        assertEquals("Daily brief", event.detail)
        assertEquals("Skill 'daily-brief' created.", event.spoken)
        assertEquals(BeaconEventState.None, event.state)
        assertTrue("expanded preview starts with the localized updates line", event.preview.startsWith("L:updated {n} times:2\n"))
        assertTrue(event.preview.contains("Run at 7"))
        assertTrue(event.preview.contains("Run at 9"))
    }

    @Test fun learnedCardEventHandlesRemovedWaitingBlankAndLongValues() {
        val base = 1_700_000_000_000L
        val plain: (String, Int) -> String = { template, count -> template.replace("{n}", count.toString()) }
        val removed = learnedRows(listOf(LearningNote("r1", "Skill 'old-deploy' removed.", base + 1, "skill", json("action" to "delete", "name" to "old-deploy")))).single()
        val removedEvent = learnedCardEvent(removed, plain)
        assertEquals("Skill removed", removedEvent.title)
        assertEquals("old-deploy", removedEvent.detail)
        assertEquals(BeaconEventKind.SkillRemoved, removedEvent.kind)
        assertEquals("", removedEvent.preview)

        val blank = learnedRows(listOf(LearningNote("b1", "   ", base + 2, "skill", json("action" to "create", "name" to "blank-name")))).single()
        val blankEvent = learnedCardEvent(blank, plain)
        assertEquals("New skill", blankEvent.title)
        assertEquals("blank-name", blankEvent.detail)
        assertEquals("", blankEvent.spoken)

        val longName = "n".repeat(199) + "tail"
        val longSentence = "Synthetic Hermes sentence. ".repeat(20)
        val longEvent = learnedCardEvent(learnedRows(listOf(LearningNote("l1", longSentence, base + 3, "skill", json("action" to "create", "name" to longName)))).single(), plain)
        assertEquals(200, longEvent.detail.length)
        assertEquals(longSentence, longEvent.spoken)

        val waiting = LearningNote("w1", "Memory tidy-up is waiting.", base + 4, "memory",
            json("action" to "staged", "pending_id" to "mem-1", "description" to "Remove 2 old entries", "content" to "Prefers morning calls."))
        val waitingEvent = learnedCardEvent(learnedRows(listOf(waiting)).single(), plain)
        assertEquals("Memory tidy-up", waitingEvent.title)
        assertEquals("", waitingEvent.detail)
        assertEquals("Memory tidy-up is waiting.", waitingEvent.spoken)
        assertEquals(BeaconEventState.NeedsYou, waitingEvent.state)
        assertTrue(waitingEvent.preview.contains("Remove 2 old entries"))
        assertTrue(waitingEvent.preview.contains("Prefers morning calls."))

        val appliedEvent = learnedCardEvent(learnedRows(listOf(decidedLearningNote(waiting, json("ok" to true, "message" to "Applied memory tidy-up"), approve = true))).single(), plain)
        assertEquals("Applied", appliedEvent.title)
        assertEquals("Memory tidy-up is waiting.", appliedEvent.spoken)
        assertEquals(BeaconEventState.Done, appliedEvent.state)
        assertTrue(appliedEvent.preview.contains("Applied memory tidy-up"))
    }
}
