package dev.hermes.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Round 3, alive-calls S4 row 408: every notification Beacon posts wears its gold in the shade and the small badge of its kind, so
 * the owner can tell an approval from a task result from a call at a glance.
 */
class BeaconNoticeTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/java").isDirectory }) {
        "Run this check from the Beacon app, Android project or repository root."
    }

    /** Every builder in the app, except one that reposts an existing notification (which keeps the badge it was posted with). */
    @Test fun everyNoticeWearsBeaconGoldAndItsKindsBadge() {
        val openings = listOf("NotificationCompat.Builder(", "Notification.Builder(")
        val badge = Regex("""setSmallIcon\((?:dev\.hermes\.android\.push\.)?noticeBadgeIcon\(""")
        val findings = mutableListOf<String>()
        var checked = 0
        File(app, "src/main").walkTopDown().filter { it.extension == "kt" }.sortedBy { it.path }.forEach { file ->
            val text = file.readText().replace("\r\n", "\n")
            openings.forEach { opening ->
                var from = text.indexOf(opening)
                while (from >= 0) {
                    // A nested public version is its own builder: its gold may not stand in for the one around it (review 3).
                    val chain = without(text.substring(from, (from + 1600).coerceAtMost(text.length)), "setPublicVersion(").substringBefore(".build()")
                    // A repost of an existing notification carries its badge and colour with it.
                    if (!isRepost(opening, chain)) {
                        checked++
                        val at = "${file.name}:${text.take(from).count { it == '\n' } + 1}"
                        if (!chain.contains("setColor(BEACON_NOTICE_GOLD)")) findings += "$at has no Beacon gold"
                        // The ongoing call keeps the voice mark it has always worn.
                        if (!badge.containsMatchIn(chain) && !chain.contains("R.drawable.ic_beacon_voice")) findings += "$at has no kind badge"
                    }
                    from = text.indexOf(opening, from + opening.length)
                }
            }
        }
        assertTrue("Found only $checked notification builders, so the scan is broken.", checked >= 20)
        assertTrue("These notifications show without Beacon's gold or their kind's badge:\n" + findings.joinToString("\n"), findings.isEmpty())
    }

    private fun isRepost(opening: String, chain: String) = opening == "NotificationCompat.Builder(" &&
        Regex("""^NotificationCompat\.Builder\((?:context|this|app), (?:notice|posted(?:\.notification)?)\)""").containsMatchIn(chain)

    @Test fun copyConstructorExemptionDoesNotExemptFreshBuilders() {
        assertTrue(isRepost("NotificationCompat.Builder(", "NotificationCompat.Builder(context, notice).clearActions()"))
        assertFalse(isRepost("NotificationCompat.Builder(", "NotificationCompat.Builder(context, channel)"))
        assertFalse(isRepost("NotificationCompat.Builder(", "NotificationCompat.Builder(context, channel).setContentText(posted)"))
        assertFalse(isRepost("Notification.Builder(", "Notification.Builder(context, notice)"))
    }

    /**
     * [text] without every balanced `marker(…)` span: a nested builder is its own, and the scan must read the one it is looking
     * at. An unbalanced span is dropped to the end of the text, which leaves the outer builder without its gold and fails loudly.
     */
    private fun without(text: String, marker: String): String {
        var out = text
        while (true) {
            val at = out.indexOf(marker)
            if (at < 0) return out
            var depth = 0
            var end = at + marker.length - 1
            while (end < out.length) {
                if (out[end] == '(') depth++
                if (out[end] == ')' && --depth == 0) break
                end++
            }
            out = out.removeRange(at, (end + 1).coerceAtMost(out.length))
        }
    }

    /** Review 1: an approval left unseen times out, so its badge may not say the same thing as a finished job. */
    @Test fun thePromptBadgeIsNotTheDoneOne() {
        val drawables = File(app, "src/main/res/drawable")
        val prompt = marks(drawables, "ic_notice_prompt")
        val done = marks(drawables, "ic_notice_done")
        assertTrue("ic_notice_prompt draws nothing", prompt.isNotBlank())
        assertNotEquals("a request for an answer wears the mark of a finished job", done, prompt)
    }

    /** Review 4: a badge sits on Beacon's own mark, so the status bar still says the notice is Beacon's. */
    @Test fun everyKindOfNoticeKeepsBeaconsMark() {
        val drawables = File(app, "src/main/res/drawable")
        val caduceus = Regex("android:pathData=\"(M52\\.6,45\\.2[^\"]*)\"")
            .find(File(drawables, "ic_beacon_notification.xml").readText())?.groupValues?.get(1)
        assertTrue("the mark's own first path is missing", !caduceus.isNullOrBlank())
        NoticeBadge.entries.filter { it != NoticeBadge.Service }.forEach { badge ->
            val name = File(drawables, "ic_notice_${badge.name.lowercase()}.xml")
            assertTrue("${name.name} is missing", name.isFile)
            assertTrue("${name.name} does not wear Beacon's mark", name.readText().contains(caduceus!!))
        }
    }

    /** Every path a drawable draws, so two icons can be told apart by what they draw rather than by their names. */
    private fun marks(drawables: File, name: String) = Regex("android:pathData=\"([^\"]*)\"")
        .findAll(File(drawables, "$name.xml").readText()).joinToString(" ") { it.groupValues[1] }

    @Test fun everyKindOfNoticeHasItsOwnBadge() {
        assertEquals(NoticeBadge.Message, noticeBadge("message"))
        assertEquals(NoticeBadge.Prompt, noticeBadge("approval"))
        assertEquals(NoticeBadge.Prompt, noticeBadge("clarify"))
        assertEquals(NoticeBadge.Task, noticeBadge("task_result"))
        assertEquals(NoticeBadge.Task, noticeBadge("working"))
        assertEquals(NoticeBadge.Call, noticeBadge("incoming_call"))
        assertEquals(NoticeBadge.Call, noticeBadge("missed_call"))
        assertEquals(NoticeBadge.Alert, noticeBadge("failure"))
        assertEquals(NoticeBadge.Done, noticeBadge("completion"))
        assertEquals(NoticeBadge.Update, noticeBadge("update"))
        assertEquals(NoticeBadge.Link, noticeBadge("device_linked"))
        assertEquals(NoticeBadge.Service, noticeBadge("a kind Hermes adds later"))
        assertEquals(NoticeBadge.Service, noticeBadge(""))

        // Each badge draws its own mark, and every one of those files is in the app.
        val drawn = NoticeBadge.entries.map(::noticeBadgeIcon)
        assertEquals("one drawable per badge", NoticeBadge.entries.size, drawn.toSet().size)
        val names = listOf(
            noticeBadgeIcon(NoticeBadge.Message) to "ic_notice_message", noticeBadgeIcon(NoticeBadge.Prompt) to "ic_notice_prompt",
            noticeBadgeIcon(NoticeBadge.Task) to "ic_notice_task", noticeBadgeIcon(NoticeBadge.Call) to "ic_notice_call",
            noticeBadgeIcon(NoticeBadge.Alert) to "ic_notice_alert", noticeBadgeIcon(NoticeBadge.Done) to "ic_notice_done",
            noticeBadgeIcon(NoticeBadge.Update) to "ic_notice_update", noticeBadgeIcon(NoticeBadge.Link) to "ic_notice_link",
        )
        val drawables = File(app, "src/main/res/drawable")
        names.forEach { (_, name) -> assertTrue("$name.xml is missing", File(drawables, "$name.xml").isFile) }
        assertTrue("Beacon's own mark is the service badge", File(drawables, "ic_beacon_notification.xml").isFile)

        // Beacon gold is the one accent, and it is a real colour rather than a theme attribute a shade cannot read.
        assertEquals(0xFFFFC85C.toInt(), BEACON_NOTICE_GOLD)
    }
}
