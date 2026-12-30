package dev.hermes.android.data

import androidx.compose.runtime.mutableStateMapOf

/**
 * Row 185: the whole text behind a tool result's bounded preview, read once for the card that shows or copies it. One map for the
 * app's view model, keyed by the chat's scope and the stored row, bounded in characters, and emptied when the account signs out.
 * The card holds no text of its own, so a rebuilt row, a send or a scroll away keeps what was already read.
 */
internal class FullToolResults(private val maxChars: Int = 4_000_000) {
    private val texts = mutableStateMapOf<String, String>()
    /** The characters each stored text costs, oldest first: what overflows the limit leaves from the front. */
    private val sizes = LinkedHashMap<String, Int>()
    private var total = 0

    @Synchronized fun get(scopeKey: String, row: Long): String? = texts[key(scopeKey, row)]

    @Synchronized fun put(scopeKey: String, row: Long, text: String) {
        val key = key(scopeKey, row)
        sizes.remove(key)?.let { total -= it }
        texts.remove(key)
        if (text.length > maxChars) return
        texts[key] = text
        sizes[key] = text.length
        total += text.length
        val oldest = sizes.entries.iterator()
        while (total > maxChars && oldest.hasNext()) {
            val entry = oldest.next()
            if (entry.key == key) continue
            total -= entry.value
            texts.remove(entry.key)
            oldest.remove()
        }
    }

    @Synchronized fun clear() {
        texts.clear()
        sizes.clear()
        total = 0
    }

    private fun key(scopeKey: String, row: Long): String = "$scopeKey\u0000$row"
}
