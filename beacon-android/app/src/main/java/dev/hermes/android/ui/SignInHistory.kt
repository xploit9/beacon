package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/** 266: the plugin's read-only route over Hermes' own `logs/dashboard-auth.log` (the audit line per sign-in). */
internal const val SIGN_INS_PATH = "/api/plugins/beacon/security/sign-ins"

/** How many of the newest lines the Phones page shows: the list is a glance, and Hermes' log holds fifty. */
internal const val SIGN_INS_SHOWN = 8

/** 266: the page says why it has no lines, and never shows an empty list as "nothing ever signed in". */
internal const val SignInsLoadFailed = "Couldn't load sign-ins. Check your connection."

/** One line of Hermes' sign-in log as the phone shows it: when, what happened, who, and whether it failed. */
internal data class SignInRow(val at: String, val event: String, val who: String, val failed: Boolean)

/**
 * The last audit lines the route returned (Hermes' log is oldest first), newest on top. Anything the plugin did not mark as a sign-in (or a row without a
 * word for it) is left out rather than guessed at: an unreadable line is not a sign-in that happened.
 */
internal fun signInRows(result: JSONObject, shown: Int = SIGN_INS_SHOWN): List<SignInRow> {
    val rows = result.optJSONArray("sign_ins") ?: return emptyList()
    val parsed = (0 until rows.length()).mapNotNull { index ->
        val row = rows.optJSONObject(index) ?: return@mapNotNull null
        val event = row.optString("event").trim().take(60)
        if (event.isEmpty()) return@mapNotNull null
        SignInRow(row.optString("at").trim().take(40), event, row.optString("who").trim().take(60), row.optBoolean("failed"))
    }
    return parsed.takeLast(shown.coerceAtLeast(0)).asReversed()
}

/**
 * 266: Hermes' own event names (`hermes_cli/dashboard_auth/audit.py:34-58`) as the phone says them. Only a successful sign-in, a
 * failed one, a sign-out and everything else that is activity: the owner does not need the nine internal names.
 */
internal fun signInWords(event: String): String = when {
    event.endsWith("_failure") || event.endsWith("_rejected") -> "Failed sign-in"
    event in setOf("login_success", "token_auth_success", "native_token_success", "refresh_success") -> "Signed in"
    event in setOf("logout", "revoke") -> "Signed out"
    else -> "Sign-in activity"
}

/** The audit line's own time as the phone's clock reads it, or the text Hermes wrote when it cannot be read. */
internal fun signInWhen(at: String, zone: ZoneId = ZoneId.systemDefault(), locale: java.util.Locale, is24Hour: Boolean = true): String {
    val text = at.trim()
    if (text.isEmpty()) return ""
    val local = runCatching { Instant.parse(text).atZone(zone) }.getOrNull() ?: return text.take(24)
    val pattern = nativeDateTimePattern(locale, is24Hour, withYear = false, withWeekday = false)
    return java.text.SimpleDateFormat(pattern, locale).apply { timeZone = java.util.TimeZone.getTimeZone(zone) }
        .format(java.util.Date.from(local.toInstant()))
}

/** What a row says under its line: who signed in, and when. */
internal fun signInRowDetail(row: SignInRow, zone: ZoneId = ZoneId.systemDefault(), locale: java.util.Locale, is24Hour: Boolean = true): String =
    listOf(row.who, signInWhen(row.at, zone, locale, is24Hour)).filter(String::isNotBlank).joinDots()
