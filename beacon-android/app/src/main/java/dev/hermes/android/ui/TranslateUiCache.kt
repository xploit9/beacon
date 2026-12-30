package dev.hermes.android.ui

import org.json.JSONObject

/** Normalized lookup keys shared by UI and plural translations. A known language or dictionary change invalidates the bounded map. */
internal class TranslateUiCache(private val normalize: (String) -> String = ::normalized) {
    private var dictionary: JSONObject? = null
    private var language: String? = null
    private val entries = object : LinkedHashMap<String, String>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 1_024
    }

    @Synchronized fun normalized(dictionary: JSONObject, language: String?, value: String): String {
        // Null is a non-Compose caller with no language key; locale-invariant keys can reuse the current context.
        if (dictionary !== this.dictionary || language != null && language != this.language) {
            entries.clear()
            this.dictionary = dictionary
            this.language = language
        }
        return entries.getOrPut(value) { normalize(value) }
    }
}

internal val DefaultTranslateUiCache = TranslateUiCache()
