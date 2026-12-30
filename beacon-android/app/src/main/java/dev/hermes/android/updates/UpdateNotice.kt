package dev.hermes.android.updates

/** How long the download's notice waits between updates (Should 2): Android sheds app updates above about five a second. */
internal const val DOWNLOAD_NOTICE_MILLIS = 1_000L

/** Whether the download's notice is worth posting: a new whole percentage, and no more than once a second. */
internal fun downloadNoticeDue(percent: Int, shown: Int, postedAt: Long, now: Long): Boolean =
    percent != shown && now - postedAt >= DOWNLOAD_NOTICE_MILLIS

/**
 * What an update notice says (round 3, idea 414): what the new version changes while it waits, how far a download has got, and what
 * changed once it installed. Each is read from what the release really carries — the notes GitHub published and the bytes that
 * arrived — so a notice never promises a version it has not got and never draws a bar it cannot measure.
 */
internal const val UPDATE_NOTICE_NOTE_LINES = 2

/** The longest one note line shows in the shade before it ends with an ellipsis; a notice is one glance, not the changelog. */
internal const val UPDATE_NOTICE_LINE_MAX = 96

private val NOTE_MARKS = listOf("•", "-", "*", "+")
private val NOTE_NUMBER = Regex("""^\d+[.)]\s+""")

/**
 * The first [limit] lines of a release's own notes, without their Markdown: a heading goes (it repeats the notice's own title),
 * bullet and number marks go, and empty lines go. A body with fewer lines comes back whole.
 */
internal fun updateNoteLines(notes: String, limit: Int = UPDATE_NOTICE_NOTE_LINES): List<String> {
    if (limit <= 0) return emptyList()
    val lines = mutableListOf<String>()
    for (raw in notes.replace("\r\n", "\n").lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        noteLine(line).takeIf(String::isNotEmpty)?.let { lines += it }
        if (lines.size >= limit) break
    }
    return lines
}

/** One note line as the shade shows it: no bullet or number mark, and no longer than [UPDATE_NOTICE_LINE_MAX]. */
private fun noteLine(line: String): String {
    var text = line
    val mark = NOTE_MARKS.firstOrNull(text::startsWith)
    if (mark != null) text = text.removePrefix(mark).trim()
    NOTE_NUMBER.find(text)?.let { match -> if (match.range.first == 0) text = text.removePrefix(match.value).trim() }
    if (text.length <= UPDATE_NOTICE_LINE_MAX) return text
    return text.take(UPDATE_NOTICE_LINE_MAX - 1) + "…"
}

/** How far the download has got, 0..100; a release with no known size reports -1, so the notice draws no fake bar. */
internal fun updateProgressPercent(downloaded: Long, size: Long): Int {
    if (size <= 0L || downloaded < 0L) return -1
    return ((downloaded.toDouble() / size.toDouble()) * 100.0).toInt().coerceIn(0, 100)
}

/** The one line beside "Updated to <version>": the change at the top of the notes of the version that installed. */
internal fun updatedNoticeLine(notes: String): String = updateNoteLines(notes, limit = 1).firstOrNull().orEmpty()
