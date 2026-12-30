package dev.hermes.android.ui

import android.icu.text.PluralRules
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import org.json.JSONObject

val LocalBeaconSettings = staticCompositionLocalOf { JSONObject() }
val NativeLanguages = linkedMapOf("en" to "English", "ar" to "العربية", "it" to "Italiano", "ja" to "日本語", "ru" to "Русский", "es" to "Español", "de" to "Deutsch", "zh" to "简体中文", "zh-Hant" to "繁體中文", "pt" to "Português", "ko" to "한국어", "fr" to "Français", "cs" to "Čeština", "tr" to "Türkçe", "pl" to "Polski", "vi" to "Tiếng Việt")
internal fun nativeLanguageFor(locale: java.util.Locale): String {
    val language = locale.toLanguageTag().substringBefore('-')
    if (language == "zh") return when {
        locale.script == "Hant" -> "zh-Hant"
        locale.script == "Hans" -> "zh"
        locale.country in setOf("TW", "HK", "MO") -> "zh-Hant"
        else -> "zh"
    }
    return language.takeIf { it in NativeLanguages } ?: "en"
}
// One shared empty dictionary: English and a catalog still loading look nothing up.
private val NoStrings = JSONObject()
private val LocalUiStrings = staticCompositionLocalOf { NoStrings }
/** The language the screen is shown in, set by [NativeLocalization]; blank outside it. */
private val LocalUiLanguage = staticCompositionLocalOf { "" }
/** The locale a date or time is drawn in: the shown language, keeping the device's own region when the device is set to that language (British English stays "12 Nov"). */
internal fun uiLocaleFor(language: String, device: java.util.Locale): java.util.Locale =
    if (language.isBlank() || nativeLanguageFor(device) == language) device else java.util.Locale.forLanguageTag(language)
@Composable fun uiLocale(): java.util.Locale = uiLocaleFor(LocalUiLanguage.current, androidx.compose.ui.platform.LocalConfiguration.current.locales[0])
internal val nativeAliases = mapOf("Conversations" to "Sessions", "Spaces" to "Workspaces", "Connect securely" to "Sign in", "Beacon password" to "Password", "Model & provider" to "Model", "Providers & models" to "Providers", "Tools & commands" to "Tools", "App updates" to "Updates", "Search conversations" to "Search sessions", "New conversation" to "New chat", "Search this conversation" to "Search in conversation", "Undo last turn" to "Undo", "Retry last turn" to "Retry", "Attach a file" to "Attach file", "Stop response" to "Stop", "Dictate message" to "Dictate", "Toolsets" to "Toolsets")
private val whitespace = Regex("\\s+")
internal fun normalized(value: String) = value.lowercase().replace("…", "...").replace(whitespace, " ").trim()

/** Bundled Hermes WebUI translations plus Beacon interface text. Message content stays verbatim. */
@Composable fun NativeLocalization(language: String, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as dev.hermes.android.BeaconApplication
    // English shows the app's own words as written, so it never reads the catalog; its entries differ in case and would only change them.
    val strings by produceState(app.cachedTranslations(language), app, language) {
        // A new language starts empty rather than showing the previous language's words while its own file is read.
        value = app.cachedTranslations(language)
        if (value == null && language != "en") value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { app.readTranslations(language) }
    }
    CompositionLocalProvider(LocalUiStrings provides (strings?.takeIf { language != "en" } ?: NoStrings), LocalUiLanguage provides language, content = content)
}
/** The assistant's display name from Settings › Assistant (the app itself stays Beacon). */
val LocalAssistantName = staticCompositionLocalOf { dev.hermes.android.data.DEFAULT_ASSISTANT_NAME }
/** Fixed words that name the assistant, localized, then carrying the owner's chosen name. */
internal fun assistantName(value: String, name: String): String =
    value.replace(dev.hermes.android.data.DEFAULT_ASSISTANT_NAME, name)

@Composable fun assistantText(value: String): String {
    val name = LocalAssistantName.current
    return assistantName(uiText(value), name)
}
/** English and a catalog still loading share the empty dictionary: nothing to look up, so skip the normalizing (it runs ~200 times per frame). */
internal fun translateUi(dictionary: JSONObject, value: String, language: String? = null, cache: TranslateUiCache = DefaultTranslateUiCache): String {
    if (dictionary === NoStrings) return value
    fun key(text: String) = cache.normalized(dictionary, language, text)
    fun found(text: String) = dictionary.optString(key(text)).ifBlank { dictionary.optString(key(nativeAliases[text] ?: text)) }
    val direct = found(value)
    if (direct.isNotBlank()) return direct
    // Row 451: a line that already carries a renamed assistant's name is looked up as its sentence with "Beacon", then given the name.
    val name = dev.hermes.android.data.currentAssistantName
    if (name.isBlank() || name == dev.hermes.android.data.DEFAULT_ASSISTANT_NAME || name !in value) return value
    val sentence = found(value.replace(name, dev.hermes.android.data.DEFAULT_ASSISTANT_NAME))
    return if (sentence.isBlank()) value else assistantName(sentence, name)
}

/** The plural category the phone names for [count] in [locale] (zero, one, two, few, many, other); blank when it cannot say. */
internal fun pluralCategory(locale: java.util.Locale, count: Int): String =
    runCatching { PluralRules.forLocale(locale).select(count.toDouble()) }.getOrNull().orEmpty()

/**
 * English's own singulars, written with the app's words: English never reads a catalogue, so a count-bearing phrase names its
 * one form here rather than leaving "1 works" on the page. The other fifteen languages carry every form in the catalogue.
 */
private val englishOneForms = mapOf(
    "{n} chats" to "{n} chat",
    "{n} chats working" to "{n} chat working",
    "{n} helpers at work" to "{n} helper at work",
    "{n} works" to "{n} work",
    "{n} skills" to "{n} skill",
    "{n} marked lines" to "{n} marked line",
    "{n} tools" to "{n} tool",
    "{n} files changed since that message · Review" to "{n} file changed since that message · Review",
    "{n} files restored" to "{n} file restored",
    "{n} files kept" to "{n} file kept",
    "{n} items" to "{n} item",
    "updated {n} times" to "updated {n} time",
    "{n} phones not seen in 30 days · Remove" to "{n} phone not seen in 30 days · Remove",
)

/** A count-bearing phrase in the plural form the platform chooses for [locale], with its own `{n}` filled in. */
internal fun pluralText(dictionary: JSONObject, template: String, count: Int, locale: java.util.Locale, category: String = pluralCategory(locale, count),
    cache: TranslateUiCache = DefaultTranslateUiCache, language: String? = null): String {
    val lookupLanguage = language ?: locale.toLanguageTag()
    val translated = translateUi(dictionary, template, lookupLanguage, cache)
    if (dictionary === NoStrings) {
        val english = englishOneForms[template].takeIf { category == "one" } ?: translated
        return english.replace("{n}", "$count")
    }
    fun form(key: String) = dictionary.optString(cache.normalized(dictionary, lookupLanguage, key)).takeIf { it.isNotBlank() }
    val chosen = form("$template|$category") ?: form("$template|other") ?: translated
    return chosen.replace("{n}", "$count")
}

@Composable internal fun pluralTextLookup(): (String, Int) -> String {
    val strings = LocalUiStrings.current
    val locale = uiLocale()
    val language = LocalUiLanguage.current
    return remember(strings, locale, language) { { template, count -> pluralText(strings, template, count, locale, language = language) } }
}
internal val EmptyUiStrings: JSONObject get() = NoStrings
@Composable fun uiText(value: String): String = translateUi(LocalUiStrings.current, value, LocalUiLanguage.current)
/** A translator for code that picks its text outside a composable: the current language's table, read once here. */
@Composable internal fun uiTextLookup(): (String) -> String {
    val strings = LocalUiStrings.current
    val language = LocalUiLanguage.current
    return remember(strings, language) { { text -> translateUi(strings, text, language) } }
}
