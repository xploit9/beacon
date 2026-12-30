package dev.hermes.android.ui

import androidx.compose.runtime.Composable

/**
 * How long ago something happened, as a kind and a count the screen words in the app's own language (round 3, 15 Dec).
 * `DateUtils.getRelativeTimeSpanString` words a span in the *phone's* locale, so an English phone with Beacon in Arabic read
 * "min. ago 39" and bidi put the unit first; every app-language row has to choose its words itself.
 */
internal enum class AgoKind { Never, JustNow, Seconds, Minutes, Hours, Days }

/** A span as its kind and count: minutes, hours or days as whole numbers, 0 for the kinds that carry none. */
internal class AgoWords(val kind: AgoKind, val count: Long = 0)

/**
 * A time from the future (a clock that moved, a server ahead) is not a negative age: it is no age at all, so every span in
 * the app is measured in whole seconds that never go below zero.
 */
internal fun agoSecondsBetween(now: Long, at: Long): Long = ((now - at) / 1_000L).coerceAtLeast(0L)

/**
 * An age in whole seconds, in the one unit that fits it without a second number: 4 s, 2 min, 5 h, 3 d. The rows that print an
 * age as a figure rather than a sentence — the beat, an update's age, a phone seen minutes ago, a run's countdown — all read
 * their unit here, so no row invents its own hour arithmetic.
 */
internal fun agoSeconds(seconds: Long): AgoWords = when {
    seconds < 60L -> AgoWords(AgoKind.Seconds, seconds.coerceAtLeast(0L))
    seconds < 3_600L -> AgoWords(AgoKind.Minutes, seconds / 60L)
    seconds < 86_400L -> AgoWords(AgoKind.Hours, seconds / 3_600L)
    else -> AgoWords(AgoKind.Days, seconds / 86_400L)
}

/** The span from [at] to [now]: never for no time, "just now" under a minute, then minutes, hours and days. */
internal fun relativeAgo(now: Long, at: Long): AgoWords {
    if (at <= 0L) return AgoWords(AgoKind.Never)
    val words = agoSeconds(agoSecondsBetween(now, at))
    return if (words.kind == AgoKind.Seconds) AgoWords(AgoKind.JustNow) else words
}

/** A wait of [next] from [now]: the same units, never under a minute, so a countdown never says "in 0 s". */
internal fun relativeAhead(now: Long, next: Long): AgoWords = agoSeconds(((next - now) / 1_000L).coerceAtLeast(60L))

/**
 * The catalogue key an age's own figure goes into — `{0} s`, `{0} min`, `{0} h`, `{0} d` — for a row that prints the number
 * without "ago". The words are the catalogue's, so the figure follows Beacon's language and not the phone's.
 */
internal fun agoFigure(words: AgoWords): String = when (words.kind) {
    AgoKind.Seconds -> "{0} s"
    AgoKind.Never -> "Never"
    AgoKind.JustNow -> "just now"
    AgoKind.Minutes -> "{0} min"
    AgoKind.Hours -> "{0} h"
    AgoKind.Days -> "{0} d"
}

/** [words] in the app's language and plural form: [plural] is the page's own lookup, so the words follow Beacon's language. */
internal fun agoLabel(words: AgoWords, plural: (String, Int) -> String): String = when (words.kind) {
    AgoKind.Never -> plural("Never", 0)
    // A few seconds is under a minute, and under a minute is just now: a span is never said in seconds with "ago".
    AgoKind.JustNow, AgoKind.Seconds -> plural("just now", 0)
    AgoKind.Minutes -> plural("{n} min ago", words.count.toInt())
    AgoKind.Hours -> plural("{n} h ago", words.count.toInt())
    AgoKind.Days -> plural("{n} d ago", words.count.toInt())
}

/** How long ago [at] was, in the app's own words and its own language. */
@Composable
internal fun agoText(now: Long, at: Long): String = agoLabel(relativeAgo(now, at), pluralTextLookup())
