package dev.hermes.android.updates

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import dev.hermes.android.ui.children
import dev.hermes.android.ui.markdownWords
import dev.hermes.android.ui.parseNativeMarkdown
import org.commonmark.node.Heading

/**
 * A release body (public GitHub text, so untrusted) as one run of text, parsed and styled by the app's own Markdown path.
 * Images, tables and HTML become plain text and nothing is fetched; every link goes to [onLink], which decides what may open.
 */
internal fun releaseNotesText(source: String, primary: Color, onLink: (String) -> Unit): AnnotatedString =
    // A leading heading ("## Beacon 1.1.3", "What's new") repeats the card's own title and label.
    markdownWords(parseNativeMarkdown(source).children().dropWhile { it is Heading && it.previous == null }, primary, onLink = onLink)

/** 392: how many bullets the update page's notes card shows before "Show more". */
internal const val RELEASE_NOTES_TEASER_BULLETS = 3

/**
 * 392: the body the update screen shows: the release being offered, or once the app is current, this build's own notes that
 * [AppUpdateUi.latest] still carries. Null while a checklist runs, where the steps are what the screen is saying, and with nothing to say.
 */
internal fun releaseNotesFor(state: AppUpdateUi): String? {
    if (!state.supported || state.phase != UpdatePhase.Idle && state.phase != UpdatePhase.Available) return null
    return (state.release ?: state.latest)?.notes?.takeIf(String::isNotBlank)
}

/**
 * [text] cut after its third bullet, for the update page's notes card: its reader wants the
 * headlines, not the whole changelog. Anything before the next bullet (its heading, its opening line) stays, so the cut never
 * leaves a bullet half said. A body with no more bullets comes back whole.
 */
internal fun releaseNotesTeaser(text: AnnotatedString): AnnotatedString {
    val plain = text.text
    var seen = 0
    var cut = -1
    var line = 0
    while (cut < 0 && line < plain.length) {
        val end = plain.indexOf(NEWLINE, line).let { if (it < 0) plain.length else it }
        if (isReleaseNoteBullet(plain.substring(line, end))) {
            if (++seen > RELEASE_NOTES_TEASER_BULLETS) cut = line
        }
        line = end + 1
    }
    if (cut < 0) return text
    while (cut > 0 && plain[cut - 1].isWhitespace()) cut--
    return text.subSequence(0, cut)
}

/** What stands between the blocks [releaseNotesText] writes. */
private const val NEWLINE = '\n'

/** A bullet as [releaseNotesText] writes one: "• " for an unordered list, "3. " for an ordered one. */
private fun isReleaseNoteBullet(line: String): Boolean {
    val trimmed = line.trimStart()
    if (trimmed.startsWith("• ")) return true
    val digits = trimmed.takeWhile(Char::isDigit)
    return digits.isNotEmpty() && trimmed.drop(digits.length).startsWith(". ")
}
