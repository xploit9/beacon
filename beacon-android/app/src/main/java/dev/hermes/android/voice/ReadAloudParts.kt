package dev.hermes.android.voice

/** [text] in parts of at most [limit] characters (Android refuses to speak a longer one): cut after a line end, else after a space, never inside a surrogate pair. */
internal fun readAloudParts(text: String, limit: Int): List<String> = buildList {
    var from = 0
    while (text.length - from > limit) {
        val end = from + limit
        val cut = listOf('\n', ' ').map { text.lastIndexOf(it, end - 1) + 1 }.firstOrNull { it > from }
            ?: if (text[end - 1].isHighSurrogate()) end - 1 else end
        add(text.substring(from, cut))
        from = cut
    }
    add(text.substring(from))
}.filter(String::isNotBlank)
