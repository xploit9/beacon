package dev.hermes.android.data

import dev.hermes.android.core.json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommitMessageDraftTest {
    private val context = GitCommitContext(diff = "+new line", recent = "Fix parser\nAdd tests")

    @Test fun commitContextKeepsTheFullDiffAndRecentSubjects() {
        assertEquals(context, gitCommitContext(json("diff" to "+new line", "recent" to "Fix parser\nAdd tests")))
        assertEquals(GitCommitContext("", ""), gitCommitContext(JSONObject()))
    }

    @Test fun commitMessageRequestMatchesHermesTemplateAndOnlyAddsAvoidWhenRegenerating() {
        val request = requireNotNull(gitCommitMessageRequest(context))
        assertEquals("commit_message", request.getString("template"))
        assertEquals(0.8, request.getDouble("temperature"), 0.0001)
        val variables = request.getJSONObject("variables")
        assertEquals(setOf("diff", "recent_commits"), variables.keys().asSequence().toSet())
        assertEquals("+new line", variables.getString("diff"))
        assertEquals("Fix parser\nAdd tests", variables.getString("recent_commits"))
        assertFalse(variables.has("avoid"))

        val regenerate = requireNotNull(gitCommitMessageRequest(context, avoid = "Previous message"))
        val nextVariables = regenerate.getJSONObject("variables")
        assertEquals(setOf("diff", "recent_commits", "avoid"), nextVariables.keys().asSequence().toSet())
        assertEquals("Previous message", nextVariables.getString("avoid"))
        assertNull(gitCommitMessageRequest(GitCommitContext(diff = " \n", recent = "recent")))
    }

    @Test fun commitMessageResponseIsTrimmedAndBlankOrInvalidTextIsIgnored() {
        assertEquals("feat: ship it", gitCommitMessage(json("text" to "  feat: ship it \n")))
        assertNull(gitCommitMessage(null))
        assertNull(gitCommitMessage(json("text" to "   ")))
        assertNull(gitCommitMessage(json("text" to 5)))
        assertNull(gitCommitMessage(json("text" to "bad\u0000message")))
    }

    @Test fun commitMessageRequestSendsAtMost12000DiffCharacters() {
        val diff = "x".repeat(12_001)
        val sent = requireNotNull(gitCommitMessageRequest(GitCommitContext(diff, ""))).getJSONObject("variables").getString("diff")
        assertEquals(12_000, sent.length)
        assertTrue(sent.all { it == 'x' })
    }

    @Test fun oneshotFailureKeepsOnlyTheFirstShortReason() {
        assertEquals("Model refused", gitOneshotFailure(ApiFailure(5030, "  Model refused \nsecond line")))
        assertEquals("the phone's own text is internal", "", gitOneshotFailure(java.io.IOException("Native request outcome may be unknown")))
    }
}
