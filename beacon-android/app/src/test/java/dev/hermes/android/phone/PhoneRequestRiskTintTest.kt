package dev.hermes.android.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 91: a phone request that changes state wears the quiet accent tint, a read stays neutral, on every in-app card that draws it. */
class PhoneRequestRiskTintTest {
    private val root = listOf(File("src/main/java/dev/hermes/android"), File("app/src/main/java/dev/hermes/android"),
        File("beacon-android/app/src/main/java/dev/hermes/android")).first { it.isDirectory }
    private fun source(path: String) = File(root, path).readText().replace("\r\n", "\n")

    @Test fun everyToolClassifiesByItsOwnSpecAsAChangeOrARead() {
        // Listed here from the contract, independently of the spec table: anything with a side effect changes state.
        val changes = setOf("phone_calendar_create", "phone_calendar_update", "phone_calendar_delete", "phone_reminder_create",
            "phone_alarm_set", "phone_timer_set", "phone_call", "phone_message_draft")
        val reads = setOf("phone_calendars", "phone_calendar_list", "phone_contacts_search")
        assertEquals("the spec table's changes", changes, PhoneSpecs.all.filter { it.write }.map { it.name }.toSet())
        assertEquals("the spec table's reads", reads, PhoneSpecs.all.filter { !it.write }.map { it.name }.toSet())
        for (tool in changes) assertTrue(tool, PhoneTools.isWrite(tool))
        for (tool in reads) assertFalse(tool, PhoneTools.isWrite(tool))
        assertFalse("an unknown tool is not a change", PhoneTools.isWrite("phone_not_a_tool"))
    }

    @Test fun everyInAppCardDrawsTheTintFromTheSameClassifier() {
        val dialog = source("ui/HermesPhoneApproval.kt")
        assertTrue("the dialog's tint rides the write branch", dialog.contains(
            "if (PhoneTools.isWrite(tool)) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = .06f)).testTag(\"phone-request-tint\")"))
        val countdown = source("ui/PhoneCallCountdown.kt")
        assertTrue("the countdown card's tint rides the same classifier", countdown.contains(
            "if (PhoneTools.isWrite(approval.toolName)) Modifier.background(accent.copy(alpha = .06f)).testTag(\"phone-countdown-tint\")"))
    }
}
