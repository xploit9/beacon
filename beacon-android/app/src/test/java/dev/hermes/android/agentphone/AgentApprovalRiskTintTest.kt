package dev.hermes.android.agentphone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AgentApprovalRiskTintTest {
    private fun record(kind: ApprovalKind, risk: ApprovalRisk? = null) = AgentApproval("0".repeat(32), kind, 1000, risk)

    private val root = listOf(File("src/main/java/dev/hermes/android"), File("app/src/main/java/dev/hermes/android"),
        File("beacon-android/app/src/main/java/dev/hermes/android")).first { it.isDirectory }
    private fun source(path: String) = File(root, path).readText().replace("\r\n", "\n")

    @Test fun changesAreAccentedWhileReadsAndNoticesStayNeutral() {
        for (kind in listOf(ApprovalKind.NewLogin, ApprovalKind.Save, ApprovalKind.Update)) {
            assertTrue(kind.name, approvalChanges(record(kind)))
        }
        for (risk in ApprovalRisk.entries.filter { it != ApprovalRisk.Other })
            assertTrue(risk.name, approvalChanges(record(ApprovalKind.Action, risk)))
        assertFalse(approvalChanges(record(ApprovalKind.Action, ApprovalRisk.Other)))
        assertFalse(approvalChanges(record(ApprovalKind.Action)))
        for (kind in listOf(ApprovalKind.Code, ApprovalKind.NeedsYou)) {
            assertFalse(kind.name, approvalChanges(record(kind)))
        }
        assertTrue(approvalFace(record(ApprovalKind.Action, ApprovalRisk.Payment)).money)
    }

    @Test fun theCardDrawsTheTintFromTheSameClassifier() {
        val card = source("agentphone/AgentApprovalCard.kt")
        assertTrue(card.contains("val changes = approvalChanges(ui.record)"))
        assertTrue("the tint rides the classifier's branch", card.contains(
            "if (changes) Modifier.background(ink.copy(alpha = .06f)).testTag(\"agent-approval-tint\")"))
    }
}
