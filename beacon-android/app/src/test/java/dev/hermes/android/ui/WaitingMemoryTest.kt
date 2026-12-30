package dev.hermes.android.ui

import dev.hermes.android.data.WaitingDecision
import dev.hermes.android.data.parseWaitingChanges
import dev.hermes.android.data.waitingCounts
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WaitingMemoryTest {
    private fun row(fields: String = "") = JSONObject(
        """{"rows":[{"id":"m1","subsystem":"memory","summary":"background review consolidation (patch on user)"$fields}]}""",
    )

    @Test fun aPreviewKeepsNewlinesWhitespaceAndChangeOrder() {
        val response = row(
            ""","target":"user","changes":[{"op":"change","old":"tea ","new":"coffee "},
              {"op":"remove","old":"Keep Fridays free.\nExcept in June.","new":""}]""",
        )
        val memory = parseWaitingChanges(response).single().memory!!
        assertEquals("user", memory.target)
        assertFalse(memory.incomplete)
        assertEquals(listOf("tea ", "Keep Fridays free.\nExcept in June."), memory.changes.map { it.old })
        assertEquals(listOf("coffee ", ""), memory.changes.map { it.new })
    }

    @Test fun theBadgeCountsRecordsEvenWhenTheReviewCannotBeRead() {
        val answer = JSONObject("""{"rows":[null,{"subsystem":"skills"},{"id":"m1","subsystem":"memory","changes":"broken"},
            {"id":"s1","subsystem":"skills","skill_review":"broken"},{"id":"q1","subsystem":"cron"}]}""")
        assertEquals(1 to 1, waitingCounts(answer))
        assertEquals(0 to 0, waitingCounts(JSONObject()))
    }

    @Test fun aSkillRemovalIsOptionalAndNamesTheExactPath() {
        val answer = JSONObject("""{"rows":[{"id":"s1","subsystem":"skills","skill_review":{
            "names":["weekly","daily"],"count":2,"removals":["weekly/references/old.md"]}},
            {"id":"s2","subsystem":"skills","skill_review":{"description":"references/new.md"}}]}""")
        val (mixed, old) = parseWaitingChanges(answer)
        assertEquals(listOf("weekly/references/old.md"), mixed.skill!!.removals)
        assertTrue(old.skill!!.removals.isEmpty())
    }

    @Test fun onlyARefusedDecisionCanBeSentAgain() {
        val change = parseWaitingChanges(row()).single()
        for (approve in listOf(true, false)) {
            val pending = WaitingDecision(change, approve)
            assertFalse(pending.canRetry)
            assertFalse(pending.copy(running = false).canRetry)
            assertTrue(pending.copy(running = false, refusal = "The note changed.").canRetry)
        }
    }

    @Test fun onlyACompleteLiveListCanRetireARefusedChange() {
        val change = parseWaitingChanges(row()).single()
        val receipt = WaitingDecision(change, true, running = false, refusal = "Hermes did not apply that change")
        val receipts = mapOf(change.id to receipt)
        assertEquals(receipts, dev.hermes.android.data.reconcileWaitingDecisions(receipts, JSONObject()))
        assertEquals(receipts, dev.hermes.android.data.reconcileWaitingDecisions(receipts, row()))
        val gone = dev.hermes.android.data.reconcileWaitingDecisions(receipts, JSONObject("""{"rows":[]}""")).getValue(change.id)
        assertFalse(gone.canRetry)
        assertTrue(gone.change.noLongerWaiting)
        assertEquals(receipt.refusal, gone.refusal)
    }

    @Test fun onlyKnownPlainReasonsSurviveTheDecisionReply() {
        val neutral = "Hermes did not apply that change"
        for (message in listOf("", "   ", "File 'references/old.md' not found in skill 'weekly'.")) {
            assertEquals(neutral, dev.hermes.android.data.waitingDecisionRefusal(message))
        }
        assertEquals("That change is no longer waiting", dev.hermes.android.data.waitingDecisionRefusal("That change is no longer waiting"))
    }

    @Test fun anIncompleteSkillRemovalCannotBeAppliedButAnOlderRowStillCan() {
        val row = JSONObject("""{"id":"7ab9c140","subsystem":"skills","action":"remove_file","name":"weekly",
            "summary":"Remove a supporting file","skill_review":{"description":"","names":["weekly"],"count":1,
            "files":true,"removals":[]}}""")
        val record = JSONObject().put("rows", org.json.JSONArray().put(row))
        assertFalse(parseWaitingChanges(record).single().incomplete)
        row.put("changes_incomplete", true)
        assertTrue(parseWaitingChanges(record).single().incomplete)
        row.remove("skill_review")
        assertTrue(parseWaitingChanges(record).single().incomplete)
    }

    @Test fun missingFieldsAreLegacyButUnreadableAndPartialPreviewsAreNot() {
        val legacy = parseWaitingChanges(row()).single()
        assertNull(legacy.memory)
        assertEquals("background review consolidation (patch on user)", legacy.summary)
        for (fields in listOf(
            ""","target":"memory","changes":[]""",
            ""","target":"memory","changes":"broken"""",
            ""","target":"memory","changes":[{"op":"unknown","new":"A note"}]""",
            ""","target":"memory","changes":[{"op":"change","old":17,"new":"A note"}]""",
            ""","target":"memory","changes":[{"op":"add","old":"","new":"A note"}],"changes_incomplete":true""",
            ""","target":"unexpected","changes":[{"op":"add","old":"","new":"A note"}]""",
        )) {
            assertTrue(fields, parseWaitingChanges(row(fields)).single().memory!!.incomplete)
        }
    }

    @Test fun titlesSayWhatChangesEvenWhenSeveralNotesAreInvolved() {
        fun title(vararg ops: String): String {
            val changes = ops.joinToString(",") {
                """{"op":"$it","old":"${if (it == "add") "" else "Old"}","new":"${if (it == "remove") "" else "New"}"}"""
            }
            val memory = parseWaitingChanges(row(""","target":"memory","changes":[$changes]""")).single().memory!!
            return waitingMemoryTitle(memory)
        }
        assertEquals("Add a note", title("add"))
        assertEquals("Change a note", title("change"))
        assertEquals("Remove note", title("remove"))
        assertEquals("Add notes", title("add", "add"))
        assertEquals("Remove notes", title("remove", "remove"))
        assertEquals("Change notes", title("change", "change"))
        assertEquals("Change notes", title("remove", "add"))
        assertEquals("Review changes", title())
    }

    @Test fun everyLanguageCanShowTheTitleAndThePartsThatAreComingAndGoing() {
        val file = listOf(File("src/main/assets/native-locales.json"), File("beacon-android/app/src/main/assets/native-locales.json")).first { it.isFile }
        val catalog = JSONObject(file.readText())
        assertEquals(16, catalog.length())
        for (language in catalog.keys()) {
            val words = catalog.getJSONObject(language)
            for (key in listOf("add a note", "change a note", "remove note", "add notes", "remove notes", "change notes", "review changes",
                "about you", "to remove", "to add", "show details", "hide details", "show all", "show less", "can't show this change. review it on your computer.", "skill change", "{0} files", "{n} skills")) {
                assertTrue("$language: $key", words.optString(key).isNotBlank())
            }
            assertNotEquals(language, words.getString("to remove"), words.getString("to add"))
        }
    }
}
