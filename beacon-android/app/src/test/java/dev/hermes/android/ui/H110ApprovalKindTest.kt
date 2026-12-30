package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Hermes 1.1.0 sends the detailed kind in approval_kind while kind is the approval envelope; the old shape still works. */
class H110ApprovalKindTest {
    @Test fun approvalKindComesFirstThenTheOldKind() {
        assertEquals("Schedule this job?", approvalKindKey(json("kind" to "approval", "approval_kind" to "schedule")))
        assertEquals("Change this job?", approvalKindKey(json("kind" to "approval", "approval_kind" to "schedule_edit")))
        assertEquals("Open a folder", approvalKindKey(json("kind" to "approval", "approval_kind" to "access")))
        assertEquals("Visit a site", approvalKindKey(json("kind" to "approval", "approval_kind" to "network")))
        assertEquals("approval_kind wins over an older kind", "Open a folder", approvalKindKey(json("kind" to "network", "approval_kind" to "access")))
        assertEquals("Open a folder", approvalKindKey(json("kind" to "access")))
        assertEquals("Visit a site", approvalKindKey(json("kind" to "network")))
    }

    @Test fun anEnvelopeOrCommandApprovalKeepsItsFaceTitle() {
        assertNull(approvalKindKey(json("kind" to "approval")))
        assertNull(approvalKindKey(json("kind" to "approval", "approval_kind" to "command")))
        assertNull(approvalKindKey(json("kind" to "approval", "approval_kind" to " ")))
        assertNull(approvalKindKey(json("kind" to "command")))
    }
}
