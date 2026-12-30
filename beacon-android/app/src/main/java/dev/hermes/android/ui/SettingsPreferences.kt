package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots


import org.json.JSONObject
import dev.hermes.android.core.string

internal fun privateStructuredKey(key: String): Boolean {
    val normalized = key.replace("_", "").replace("-", "").lowercase(java.util.Locale.ROOT)
    return normalized.endsWith("token") ||
        listOf("password", "authorization", "bearer", "secret", "cookie", "apikey").any(normalized::contains)
}

internal val skinLabels = NativeSkins.associateWith { key -> if (key == "default") "Beacon" else if (key == "github") "GitHub" else key.split('-').joinToString(" ") { it.replaceFirstChar(Char::titlecase) } }

internal fun displayedBoolean(field: Field, stored: String) = if (field.inverse) !stored.toBoolean() else stored.toBoolean()
internal fun storedBoolean(field: Field, displayed: Boolean) = (if (field.inverse) !displayed else displayed).toString()
/** The texts a page's error row can show without the server saying anything: the offline answer of `BeaconViewModel.load` and [recordError]'s default. Pages show them through uiText. */
internal const val OfflineReadError = "Reconnect to refresh this page."
internal const val DefaultReadError = "Hermes couldn't load this. Try again."
internal fun recordError(value: JSONObject?): String = when {
    value == null -> ""
    value.string("_error").isNotBlank() -> value.string("_error")
    value.has("error") && !value.isNull("error") && value.string("error").isNotBlank() -> value.string("error")
    value.has("success") && !value.optBoolean("success") -> value.string("message", DefaultReadError)
    else -> ""
}

/** A read failed and nothing is on screen from before. An empty list that was saved is not an answer: the page says the failure, never "nothing here". */
internal fun failedAndEmpty(error: String?, rows: Collection<*>?): Boolean = !error.isNullOrBlank() && rows.isNullOrEmpty()

internal fun unavailableOnHermes(value: JSONObject?): Boolean = value?.optInt("_status") == 404

internal fun usableRead(value: JSONObject?, vararg fields: String): Boolean =
    value != null && !unavailableOnHermes(value) && fields.all { value.has(it) }

internal const val UsagePath = "/api/analytics/usage"
internal const val UsageModelsPath = "/api/analytics/models"
internal const val LearningGraphPath = "/api/learning/graph"
internal const val LearningGraphKey = "settings:learning:graph"

/**
 * [value] as the phone writes a number: the locale's own separators and digits Beacon can address, and no trailing zeros, so a bound
 * of 200.0 reads "200" rather than "200.0". The digits stay Latin because the template is read beside Hermes' own numbers.
 */
internal fun settingNumber(value: Double, locale: java.util.Locale): String =
    java.text.DecimalFormat("#.######", java.text.DecimalFormatSymbols.getInstance(locale).apply { zeroDigit = '0' }).format(value)

/** 177's range template: translated on its own, then filled, so the sentence is the phone's language and only the values are data. */
internal const val SettingRangeWords = "{0} must be between {1} and {2}."

/** Idea 287: a range a form checks, shown under its field before anything is typed. */
internal fun settingBounds(field: Field): Pair<Double, Double>? = when (field.key) {
    "tts_rate" -> .5 to 2.0
    "tts_pitch" -> 0.0 to 2.0
    "voice_silence_ms" -> 200.0 to 60000.0
    "pinned_sessions_limit" -> 1.0 to 99.0
    "inflight_state_max_sessions" -> 1.0 to 25.0
    "structured_code_auto_tree_lines" -> 1.0 to 1000.0
    else -> null
}

/**
 * Idea 287: the help line a field shows before anything is typed — its own help, then its range in the short form ("1 to 25"), so a
 * bound is a promise, not a surprise after Save. Fields without a bound keep their help alone.
 */
internal fun settingHelp(field: Field, between: String, locale: java.util.Locale): String {
    val bounds = settingBounds(field) ?: return field.help
    val range = between.replace("{0}", settingNumber(bounds.first, locale)).replace("{1}", settingNumber(bounds.second, locale))
    return listOf(field.help, range).filter(String::isNotBlank).joinDots()
}

/** The words a form's own checks speak, translated where uiText can run; a check is a plain function, so it takes them. */
internal data class FormWords(val required: String = "Required", val wholeNumber: String = "Enter a whole number.", val number: String = "Enter a number.", val range: String = SettingRangeWords)

/**
 * Idea 287: what is wrong with [value] in [field] right now, or null. The one check every form runs, so the sentence a field shows
 * when it loses focus is the same one Save would refuse with — required first, then a number, then a range.
 */
internal fun formFieldProblem(field: Field, value: String, words: FormWords = FormWords(), locale: java.util.Locale): String? {
    val blank = value.isBlank()
    if (field.required && blank) return words.required
    if (blank) return null
    val number = when (field.type) {
        FieldType.INTEGER -> value.trim().toLongOrNull() ?: return words.wholeNumber
        FieldType.DECIMAL -> value.trim().toDoubleOrNull()?.takeIf(Double::isFinite) ?: return words.number
        else -> return null
    }
    val bounds = settingBounds(field) ?: return null
    if (number.toDouble() in bounds.first..bounds.second) return null
    return words.range.replace("{0}", field.label)
        .replace("{1}", settingNumber(bounds.first, locale)).replace("{2}", settingNumber(bounds.second, locale))
}

/**
 * [field]'s bounds as the form's own sentence. [text] translates a template before it is filled with [field]'s label and the bounds,
 * which is what lets the sentence read Arabic in Arabic instead of an English sentence with numbers in it.
 */
internal fun validateSetting(field: Field, value: Any, text: (String) -> String = { it }, locale: java.util.Locale) {
    val bounds = settingBounds(field)
    if (bounds != null) require(value is Number && value.toDouble() in bounds.first..bounds.second) {
        text(SettingRangeWords).replace("{0}", field.label)
            .replace("{1}", settingNumber(bounds.first, locale)).replace("{2}", settingNumber(bounds.second, locale))
    }
    if (field.key == "max_tokens") require(value == JSONObject.NULL || value is Number && value.toLong() > 0) { "Max tokens must be positive, or blank for the server default." }
    if (field.key == "provider_cost_budget") require(value == JSONObject.NULL || value is Number && value.toDouble() >= .01 && value.toDouble() < 1e9) { "Provider budget must be at least 0.01 and less than 1,000,000,000, or blank." }
    if (field.key == "tts_voice") require(value.toString().length <= 200 && !value.toString().contains('\u0000')) { "Voice name must be at most 200 characters." }
}
