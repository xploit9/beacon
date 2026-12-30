package dev.hermes.agentphone.helper.core

/** One notification as the helper keeps it, in memory only: its sender package, time, title and text. */
class Note(val pkg: String, val postedMs: Long, val title: String, val text: String) {
    val all: String get() = "$title $text"
}

class Senders(val packages: List<String>, val hosts: List<String>, val mailPackages: List<String>) {
    companion object {
        fun of(m: Map<*, *>) = Senders(strings(m["packages"]), strings(m["hosts"]), strings(m["mail_packages"]))
        private fun strings(v: Any?) = (v as? List<*>)?.filterIsInstance<String>() ?: emptyList()
    }
}

/**
 * Codes and sign-in links from notifications (docs/agent-phone/channel-v1.md §6.4 and §6.6), read exactly
 * as the plugin's reference reading does (tests/test_agent_phone_channel.py): a note counts only from the site's own app,
 * or from a named mail app whose first e-mail address in title and text is on one of the site's hosts. That address is
 * written by the mail's author (Android documents no sender field for mail notifications: EXTRA_PEOPLE_LIST is "the
 * people that this notification relates to"), so what bounds a spoofed sender is the binding: a code only ever goes into
 * the site's own bound app or page, and a link only ever points at the site's own host. Whitespace is Python's, and a
 * regex holds only written-out characters, \p{L} and \p{Nd}, so the JVM and Android's ICU agree.
 */
class Notes(private val clock: () -> Long) {
    private val notes = ArrayList<Note>()

    @Synchronized
    fun add(note: Note) {
        notes.add(note)
        prune()
        while (notes.size > MAX_NOTES) notes.removeAt(0)
    }

    @Synchronized
    fun snapshot(): List<Note> {
        prune()
        return ArrayList(notes)
    }

    private fun prune() {
        val now = clock()
        notes.removeAll { now - it.postedMs > MAX_AGE_MS }
    }

    fun code(senders: Senders, maxAgeMs: Long): String? = code(snapshot(), senders, clock(), maxAgeMs)
    fun link(senders: Senders, maxAgeMs: Long): String? = link(snapshot(), senders, clock(), maxAgeMs)

    companion object {
        const val MAX_NOTES = 20
        const val MAX_AGE_MS = 600_000L
        private val ADDRESS = Regex("[A-Za-z0-9._%+-]+@([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+\\.?)")
        private val CODE_WORDS = listOf("code", "otp", "verification", "verify", "passcode", "رمز")
        /** The invisible direction marks of right-to-left messages, which also stand between the code word and the digits. */
        private val MARKS = Regex("[\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")
        private const val SPACES = "[ \\t\u00A0\u202F'\"`‘’“”«»‹›]*+"
        /** (a), grouped digits only: from the code word over up to five words of letters and ":", "is" or "هو" to the digits. */
        private val TO_GROUP = Regex("(?:$SPACES\\p{L}++){0,5}$SPACES(?::|[Ii][Ss]|هو)$SPACES(?=\\p{Nd}{3}[ -]\\p{Nd}{3})")
        private val HOST = Regex("[a-z0-9-]+(?:\\.[a-z0-9-]+)+")

        /** Python's whitespace for str: Unicode whitespace (categories Zs/Zl/Zp and the bidi whitespace controls). */
        fun isSpace(c: Char) = Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\u0085'

        fun hostOk(name: String, hosts: List<String>) = hosts.any { name == it || name.endsWith(".$it") }

        fun senderOk(note: Note, senders: Senders): Boolean {
            if (note.pkg in senders.packages) return true
            if (note.pkg !in senders.mailPackages) return false
            val found = ADDRESS.find(note.all) ?: return false
            val domain = found.groupValues[1].lowercase(java.util.Locale.ROOT)
            return hostOk(if (domain.endsWith(".")) domain.dropLast(1) else domain, senders.hosts)
        }

        /** The live notes from the site, newest first (a stable sort, as Python's). */
        fun matching(notes: List<Note>, senders: Senders, now: Long, maxAgeMs: Long): List<Note> =
            notes.filter { now - it.postedMs <= maxAgeMs && senderOk(it, senders) }.sortedByDescending { it.postedMs }

        /** Where the first of [words] (leftmost; at one place, the earlier word) occurs, ignoring case: (start, end) or null. */
        fun find(text: String, words: List<String>): Pair<Int, Int>? {
            for (i in text.indices) for (w in words) if (text.regionMatches(i, w, 0, w.length, ignoreCase = true)) return i to i + w.length
            return null
        }

        private fun digitRuns(text: String): List<IntRange> {
            val runs = ArrayList<IntRange>()
            var i = 0
            while (i < text.length) {
                if (!text[i].isDigit()) { i++; continue }
                val start = i
                while (i < text.length && text[i].isDigit()) i++
                if (i - start in 4..8) runs.add(start until i)
            }
            return runs
        }

        private fun codeValue(text: String, run: IntRange) = buildString {
            for (i in run) if (text[i].isDigit()) append(text[i].digitToInt())
        }

        /** (a)-(c) only: two groups of three digits joined by one space or hyphen, with no digit or longer group at either end. */
        private fun groupedCode(text: String, at: Int): String? {
            if (at < 0 || at + 7 > text.length || (text[at + 3] != ' ' && text[at + 3] != '-')) return null
            for (i in at until at + 7) if (i != at + 3 && !text[i].isDigit()) return null
            val before = at > 0 && (text[at - 1].isDigit() ||
                (at >= 2 && (text[at - 1] == ' ' || text[at - 1] == '-') && text[at - 2].isDigit()))
            val after = at + 7 < text.length && (text[at + 7].isDigit() ||
                (at + 8 < text.length && (text[at + 7] == ' ' || text[at + 7] == '-') && text[at + 8].isDigit()))
            return if (before || after) null else codeValue(text, at until at + 7)
        }

        private fun codeAt(text: String, runs: List<IntRange>, at: Int): String? =
            runs.firstOrNull { it.first == at }?.let { codeValue(text, it) } ?: groupedCode(text, at)

        private fun codeEndingAt(text: String, runs: List<IntRange>, end: Int): String? =
            runs.lastOrNull { it.last + 1 == end }?.let { codeValue(text, it) } ?: groupedCode(text, end - 7)

        private fun wordChar(c: Char) = c.isLetterOrDigit() || c == '_'

        private fun wordAt(text: String, at: Int, word: String): Boolean {
            val end = at + word.length
            return at >= 0 && end <= text.length && text.regionMatches(at, word, 0, word.length, ignoreCase = true) &&
                (at == 0 || !wordChar(text[at - 1])) && (end == text.length || !wordChar(text[end]))
        }

        private fun isGap(c: Char) = isSpace(c) || c == ':' || c == '-' || c == '\'' || c == '"' || c == '`' ||
            c == '‘' || c == '’' || c == '“' || c == '”' || c == '«' || c == '»' || c == '‹' || c == '›'

        private fun skipGaps(text: String, from: Int): Int {
            var i = from
            while (i < text.length && isGap(text[i])) i++
            return i
        }

        /** The code chosen by contract 6.4, step 3. */
        fun firstCode(raw: String): String? {
            val text = raw.replace(MARKS, "")
            val runs = digitRuns(text)
            // (a) right after a code word, through wording or punctuation that says only "the code is".
            for (i in text.indices) for (word in CODE_WORDS) if (text.regionMatches(i, word, 0, word.length, ignoreCase = true)) {
                var at = skipGaps(text, i + word.length)
                while (wordAt(text, at, "is") || wordAt(text, at, "هو")) at = skipGaps(text, at + 2)
                codeAt(text, runs, at)?.let { return it }
                TO_GROUP.matchAt(text, i + word.length)?.let { groupedCode(text, it.range.last + 1) }?.let { return it }
            }
            // (b) right after "is" anywhere.
            for (i in text.indices) if (wordAt(text, i, "is")) {
                val at = skipGaps(text, i + 2)
                codeAt(text, runs, at)?.let { return it }
            }
            // (c) right before "is your".
            for (i in text.indices) if (wordAt(text, i, "is")) {
                var your = i + 2
                while (your < text.length && isSpace(text[your])) your++
                if (!wordAt(text, your, "your")) continue
                var end = i
                while (end > 0 && isSpace(text[end - 1])) end--
                codeEndingAt(text, runs, end)?.let { return it }
            }
            // (d) the first run not joined through date, time or amount punctuation to another digit.
            for (run in runs) {
                val before = run.first >= 2 && text[run.first - 1] in ".,/:-" && text[run.first - 2].isDigit()
                val after = run.last + 2 < text.length && text[run.last + 1] in ".,/:-" && text[run.last + 2].isDigit()
                if (!before && !after) return codeValue(text, run)
            }
            return null
        }

        fun code(notes: List<Note>, senders: Senders, now: Long, maxAgeMs: Long): String? {
            for (note in matching(notes, senders, now, maxAgeMs)) {
                val text = note.all
                val code = firstCode(text)
                if (code != null && find(text, CODE_WORDS) != null) return code
            }
            return null
        }

        /** Every `https://` address, ended by whitespace or one of < > " ' ) (the reference's LINK pattern). */
        fun urls(text: String): List<String> {
            val out = ArrayList<String>()
            var from = 0
            while (true) {
                val start = text.indexOf("https://", from)
                if (start < 0) return out
                var end = start + 8
                while (end < text.length && !isSpace(text[end]) && text[end] !in "<>\"')") end++
                if (end > start + 8) out.add(text.substring(start, end))
                from = maxOf(end, start + 8)
            }
        }

        /**
         * The address's host, or null. Stricter than Python's urlsplit on purpose: an authority with user info (`@`), a
         * backslash or any character outside letters, digits, dots, hyphens and a numeric port counts as no host, because
         * a browser can read such an address's host differently (`https://evil.example\@kanto.example`).
         */
        fun hostOf(url: String): String? {
            val rest = url.removePrefix("https://")
            val cut = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val authority = if (cut < 0) rest else rest.substring(0, cut)
            val colon = authority.indexOf(':')
            val host = (if (colon < 0) authority else authority.substring(0, colon)).lowercase(java.util.Locale.ROOT)
            if (colon >= 0 && !authority.substring(colon + 1).all { it in '0'..'9' }) return null
            return if (HOST.matches(host)) host else null
        }

        /**
         * The site's link for `note_link` (contract revision 3, §6.6): in the newest matching notification, the first
         * `https://` address on one of the site's hosts (at most 2,048 characters), or null. The host checks it again and
         * opens it on the phone; the helper never opens it (Android 16 blocks a background app's activity starts).
         */
        fun link(notes: List<Note>, senders: Senders, now: Long, maxAgeMs: Long): String? {
            val note = matching(notes, senders, now, maxAgeMs).firstOrNull() ?: return null
            return urls(note.all).firstOrNull { u -> Messages.points(u) <= 2048 && hostOf(u)?.let { hostOk(it, senders.hosts) } == true }
        }
    }
}
