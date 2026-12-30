package dev.hermes.android.ui

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.net.Uri
import android.os.Build
import android.provider.CalendarContract
import android.util.LruCache
import android.view.textclassifier.TextClassification
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import android.view.textclassifier.TextLinks
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.net.URLDecoder
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

enum class MessageLinkKind { PHONE, EMAIL, ADDRESS, DATE }
data class MessageLinkTarget(val action: String, val uri: String, val beginMs: Long? = null, val endMs: Long? = null, val allDay: Boolean = false, val title: String = "")
data class MessageLink(val kind: MessageLinkKind, val text: String, val start: Int, val end: Int, val target: MessageLinkTarget)
internal data class ClassifiedMessageEntity(val kind: MessageLinkKind, val start: Int, val end: Int)
internal data class MessageDateTime(val beginMs: Long, val endMs: Long, val allDay: Boolean = false)
internal data class ReplyMessageLinksCacheKey(val text: String, val zone: ZoneId, val today: LocalDate)

private data class Span(val start: Int, val end: Int)
private data class Candidate(val kind: MessageLinkKind, val value: String, val start: Int, val end: Int)

private val codeSpan = Regex("`[^`\\n]+`")
private val markdownLink = Regex("\\[[^\\]\\n]{0,160}\\]\\([^)\\n]{1,2048}\\)")
private val emailAddress = Regex("(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+\\x40[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(?![A-Za-z0-9_-])")
private val phoneNumber = Regex("(?<![\\p{L}\\p{N}])\\+?\\d[\\d \\t().-]{5,}\\d(?![\\p{L}\\p{N}])")
private val isoDate = Regex("(?<!\\d)\\d{4}-\\d{1,2}-\\d{1,2}(?!\\d)")
private const val MONTHS = "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)"
private val namedDate = Regex("\\b(?:\\d{1,2}[ \\t]+$MONTHS[ \\t]+\\d{4}|$MONTHS[ \\t]+\\d{1,2}(?:,[ \\t]*|[ \\t]+)\\d{4})\\b", RegexOption.IGNORE_CASE)
private const val STREET = "(?:street|st\\.?|avenue|ave\\.?|road|rd\\.?|boulevard|blvd\\.?|lane|ln\\.?|drive|dr\\.?|court|ct\\.?|place|pl\\.?|square|sq\\.?|terrace|ter\\.?|highway|hwy\\.?)"
private val postalAddress = Regex("\\b\\d{1,6}[ \\t]+[\\p{L}\\p{N}.'-]+(?:[ \\t]+[\\p{L}\\p{N}.'-]+){0,5}[ \\t]+$STREET\\b", RegexOption.IGNORE_CASE)
private val phoneContext = Regex("\\b(?:call|phone|tel|mobile|cell|dial|ring|contact|number)\\b", RegexOption.IGNORE_CASE)
private const val OCTET = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
/** Written like a phone number, but a date or a network address. Asked in Latin digits. */
private val dateShapedNumber = Regex("\\d{4}-\\d{1,2}-\\d{1,2}|^(?:19|20)\\d\\d\\.\\d{1,2}\\.\\d{1,2}(?!\\d)|^\\d{1,2}([.-])\\d{1,2}\\1(?:19|20)\\d\\d(?!\\d)|^(?:$OCTET\\.){3}$OCTET(?!\\.?\\d)")
private val weekdayTime = Regex("(?i)^(mon(?:day)?|tue(?:sday)?|wed(?:nesday)?|thu(?:rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?)(?:[ ,]+(?:at\\s+)?(.+))?$")
private val timeOfDay = Regex("(?i)^(?:at\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?$")
private val namedTimeOfDay = Regex("(?i)^(?:at\\s+)?(noon|midnight)$")
private val replyMessageLinksCache by lazy { LruCache<ReplyMessageLinksCacheKey, List<MessageLink>>(200) }
private const val CLASSIFIED_CALENDAR_PREFIX = "content://com.android.calendar/beacon-insert/"
private const val CLASSIFIED_DATE_ACTION_PREFIX = "content://com.android.calendar/beacon-date-action/"
private const val CALENDAR_INSERT_MAX_SPAN_MS = 366L * 24 * 60 * 60 * 1000
private val classifiedCalendarDestination = Regex("^content://com\\.android\\.calendar/beacon-insert/(\\d{1,16})/(\\d{1,16})/([01])(?:/([^/?#\\s\\p{Cntrl}]{1,2048}))?$")
private val classifiedDateAction = Regex("^content://com\\.android\\.calendar/beacon-date-action/([^/?#\\s\\p{Cntrl}]{1,2048})$")
/** Platform date RemoteActions carry a PendingIntent, which cannot be stored in a Markdown destination; its text re-registers it. */
private val platformDateActions by lazy { LruCache<String, PendingIntent>(512) }

private fun overlaps(a: Span, b: Span): Boolean = a.start < b.end && b.start < a.end
private fun Candidate.span() = Span(start, end)

private fun candidates(regex: Regex, text: String, kind: MessageLinkKind): List<Candidate> = regex.findAll(text).map {
    Candidate(kind, it.value, it.range.first, it.range.last + 1)
}.toList()

private fun monthNumber(value: String): Int = when (value.take(3).lowercase()) {
    "jan" -> 1; "feb" -> 2; "mar" -> 3; "apr" -> 4; "may" -> 5; "jun" -> 6
    "jul" -> 7; "aug" -> 8; "sep" -> 9; "oct" -> 10; "nov" -> 11; "dec" -> 12
    else -> throw IllegalArgumentException("Unknown month")
}

private fun parsedDate(value: String): LocalDate? = runCatching {
    val clean = value.replace(",", " ").replace(Regex("\\s+"), " ").trim()
    if (clean.matches(Regex("\\d{4}-\\d{1,2}-\\d{1,2}"))) {
        val parts = clean.split('-')
        LocalDate.of(parts[0].toInt(), parts[1].toInt(), parts[2].toInt())
    } else {
        val parts = clean.split(Regex("[ ]+"))
        val day: String
        val month: String
        val year: String
        if (parts[0].first().isDigit()) { day = parts[0]; month = parts[1]; year = parts[2] }
        else { day = parts[1]; month = parts[0]; year = parts[2] }
        LocalDate.of(year.toInt(), monthNumber(month), day.toInt())
    }
}.getOrNull()

private fun parsedTime(value: String): LocalTime? {
    val clean = value.trim().removePrefix("T").trim()
    if (clean.isEmpty()) return null
    namedTimeOfDay.matchEntire(clean)?.let { match ->
        return if (match.groupValues[1].equals("noon", ignoreCase = true)) LocalTime.NOON else LocalTime.MIDNIGHT
    }
    val match = timeOfDay.matchEntire(clean) ?: return null
    val hour = match.groupValues[1].toIntOrNull() ?: return null
    val minute = match.groupValues[2].toIntOrNull() ?: 0
    if (minute !in 0..59) return null
    return when (match.groupValues[3].lowercase()) {
        "am" -> hour.takeIf { it in 1..12 }?.let { LocalTime.of(it % 12, minute) }
        "pm" -> hour.takeIf { it in 1..12 }?.let { LocalTime.of(it % 12 + 12, minute) }
        else -> hour.takeIf { it in 0..23 }?.let { LocalTime.of(it, minute) }
    }
}

private fun weekday(value: String): DayOfWeek? = when (value.take(3).lowercase()) {
    "mon" -> DayOfWeek.MONDAY; "tue" -> DayOfWeek.TUESDAY; "wed" -> DayOfWeek.WEDNESDAY
    "thu" -> DayOfWeek.THURSDAY; "fri" -> DayOfWeek.FRIDAY; "sat" -> DayOfWeek.SATURDAY; "sun" -> DayOfWeek.SUNDAY
    else -> null
}

private fun dateRange(date: LocalDate, time: LocalTime?, zone: ZoneId): MessageDateTime {
    if (time == null) {
        val begin = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return MessageDateTime(begin, end, allDay = true)
    }
    val begin = date.atTime(time).atZone(zone).toInstant().toEpochMilli()
    return MessageDateTime(begin, begin + 3_600_000L)
}

/** A parsed local start, preferring the phone's zone and today's date for a relative weekday. */
internal fun messageDateRange(value: String, zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)): MessageDateTime? {
    val clean = value.replace(",", " ").replace(Regex("\\s+"), " ").trim()
    if (clean.isEmpty()) return null
    weekdayTime.matchEntire(clean)?.let { match ->
        val day = weekday(match.groupValues[1]) ?: return null
        val timeText = match.groupValues[2]
        val time = if (timeText.isBlank()) null else parsedTime(timeText) ?: return null
        val date = (0L..6L).map { today.plusDays(it) }.first { it.dayOfWeek == day }
        return dateRange(date, time, zone)
    }
    val dateMatch = isoDate.find(clean) ?: namedDate.find(clean) ?: return null
    val date = parsedDate(dateMatch.value) ?: return null
    val tail = clean.substring(dateMatch.range.last + 1).trim()
    val time = if (tail.isEmpty()) null else parsedTime(tail) ?: return null
    return dateRange(date, time, zone)
}

internal fun messageDateTarget(value: String, zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)): MessageLinkTarget? {
    val range = messageDateRange(value, zone, today) ?: return null
    return MessageLinkTarget(Intent.ACTION_INSERT, "content://com.android.calendar/time/${range.beginMs}", range.beginMs, range.endMs, range.allDay)
}

/** A classified date's platform parse, carried through a Markdown destination that [messageLinkTargetForDestination] validates strictly. */
internal fun classifiedDateTarget(range: MessageDateTime, title: String = ""): MessageLinkTarget? {
    val begin = range.beginMs
    val end = range.endMs
    if (begin <= 0L || end <= begin || end - begin > CALENDAR_INSERT_MAX_SPAN_MS) return null
    val cleanTitle = title.filterNot { it.isISOControl() }.trim().take(200)
    val destination = buildString {
        append(CLASSIFIED_CALENDAR_PREFIX).append(begin).append('/').append(end).append('/').append(if (range.allDay) 1 else 0)
        if (cleanTitle.isNotEmpty()) append('/').append(URLEncoder.encode(cleanTitle, "UTF-8"))
    }
    return if (destination.length <= 2048) MessageLinkTarget(Intent.ACTION_INSERT, destination, begin, end, range.allDay, cleanTitle) else null
}

/** Digits of any script as 0-9, one for one. */
private fun latinDigits(value: String) = buildString { value.forEach { append(if (it.isDigit()) '0' + it.digitToInt() else it) } }

private fun normalizedPhone(value: String): String {
    val trimmed = value.trim()
    return (if (trimmed.startsWith("+")) "+" else "") + latinDigits(trimmed).filter(Char::isDigit)
}

private fun targetFor(kind: MessageLinkKind, value: String, zone: ZoneId, today: LocalDate): MessageLinkTarget = when (kind) {
    MessageLinkKind.PHONE -> MessageLinkTarget(Intent.ACTION_DIAL, "tel:${normalizedPhone(value)}")
    MessageLinkKind.EMAIL -> MessageLinkTarget(Intent.ACTION_SENDTO, "mailto:$value")
    MessageLinkKind.ADDRESS -> MessageLinkTarget(Intent.ACTION_VIEW, "geo:0,0?q=${URLEncoder.encode(value, "UTF-8")}")
    MessageLinkKind.DATE -> requireNotNull(messageDateTarget(value, zone, today))
}

private fun protectedMessageSpans(text: String): List<Span> = buildList {
        codeSpan.findAll(text).mapTo(this) { Span(it.range.first, it.range.last + 1) }
        markdownLink.findAll(text).mapTo(this) { Span(it.range.first, it.range.last + 1) }
        webAddressRanges(text).mapTo(this) { Span(it.first, it.last + 1) }
}

/** A bare run of digits is as often an order number: a phone is written like one, or named as one just before. */
private fun readsAsPhone(text: String, start: Int, value: String): Boolean =
    value.contains('+') || value.count { it in " -.\t()" } >= 2 || phoneContext.containsMatchIn(text.substring(maxOf(0, start - 24), start))

/** Conservative regex entities only: code, web addresses, existing Markdown links and ambiguous bare numbers stay plain. */
fun messageLinks(text: String): List<MessageLink> {
    val zone = ZoneId.systemDefault()
    return messageLinks(text, zone, LocalDate.now(zone))
}

internal fun messageLinks(text: String, zone: ZoneId, today: LocalDate): List<MessageLink> {
    if (text.isEmpty() || text.length > 100_000) return emptyList()
    val protectedSpans = protectedMessageSpans(text)
    fun allowed(candidate: Candidate, extra: List<Span> = emptyList()): Boolean =
        protectedSpans.none { overlaps(candidate.span(), it) } && extra.none { overlaps(candidate.span(), it) }

    val dates = (candidates(isoDate, text, MessageLinkKind.DATE) + candidates(namedDate, text, MessageLinkKind.DATE))
        .filter { messageDateRange(it.value, zone, today) != null && allowed(it) }
    val special = (candidates(emailAddress, text, MessageLinkKind.EMAIL) + dates + candidates(postalAddress, text, MessageLinkKind.ADDRESS))
        .filter { allowed(it) }
        .sortedWith(compareBy<Candidate> { it.start }.thenBy { it.end - it.start })
        .fold(ArrayList<Candidate>()) { accepted, candidate ->
            if (accepted.none { overlaps(candidate.span(), it.span()) }) accepted += candidate
            accepted
        }
    val specialSpans = special.map(Candidate::span)
    val phones = candidates(phoneNumber, text, MessageLinkKind.PHONE).filter { candidate ->
        val digits = candidate.value.count(Char::isDigit)
        val groups = candidate.value.split(Regex("[ \\t().-]+")).filter(String::isNotEmpty)
        if (digits !in 7..15 || groups.size !in 1..4 || dateShapedNumber.containsMatchIn(latinDigits(candidate.value)) || !allowed(candidate, specialSpans)) return@filter false
        readsAsPhone(text, candidate.start, candidate.value)
    }
    return (special + phones).sortedBy { it.start }.fold(ArrayList<Candidate>()) { accepted, candidate ->
        if (accepted.none { overlaps(candidate.span(), it.span()) }) accepted += candidate
        accepted
    }.map {
        MessageLink(it.kind, it.value, it.start, it.end, targetFor(it.kind, it.value, zone, today))
    }
}

/** Merge on-device classifier ranges over the regex fallback; protected spans and non-date links stay untouched. */
internal fun mergeClassifiedMessageLinks(
    text: String,
    classified: List<ClassifiedMessageEntity>,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
    classifiedDateTarget: ((from: Int, to: Int, value: String) -> MessageLinkTarget?)? = null,
): List<MessageLink> {
    if (text.isEmpty() || text.length > 100_000) return emptyList()
    val accepted = ArrayList(messageLinks(text, zone, today))
    val protectedSpans = protectedMessageSpans(text)
    classified.sortedWith(compareBy<ClassifiedMessageEntity> { it.start }.thenBy { it.end - it.start }).forEach { entity ->
        var from = entity.start
        var to = entity.end
        if (from !in 0 until text.length || to <= from || to > text.length) return@forEach
        while (from < to && text[from].isWhitespace()) from++
        while (to > from && text[to - 1].isWhitespace()) to--
        if (from >= to) return@forEach
        val span = Span(from, to)
        if (protectedSpans.any { overlaps(span, it) }) return@forEach
        val overlapping = accepted.filter { it.start < to && from < it.end }
        // A resolved classified date/time phrase may replace date-only regex links inside it; other links win.
        if (overlapping.any { it.kind != MessageLinkKind.DATE } || (overlapping.isNotEmpty() && entity.kind != MessageLinkKind.DATE)) return@forEach
        val value = text.substring(from, to)
        val target: MessageLinkTarget? = when (entity.kind) {
            MessageLinkKind.PHONE -> latinDigits(value).takeIf { candidate ->
                val digits = candidate.count(Char::isDigit)
                // The phone took it for a number, and one that begins with 0 is how a local one is written in any language.
                digits in 7..15 && !dateShapedNumber.containsMatchIn(candidate) && (candidate.startsWith("0") || readsAsPhone(text, from, candidate))
            }?.let { MessageLinkTarget(Intent.ACTION_DIAL, "tel:${normalizedPhone(it)}") }
            MessageLinkKind.EMAIL -> value.takeIf { emailAddress.matches(it) }?.let { MessageLinkTarget(Intent.ACTION_SENDTO, "mailto:$it") }
            MessageLinkKind.ADDRESS -> value.takeIf { it.length <= 2048 }?.let { MessageLinkTarget(Intent.ACTION_VIEW, "geo:0,0?q=${URLEncoder.encode(it, "UTF-8")}") }
            // The app's own reading first: it counts from the reply's own day and opens a filled-in event. A bare "tomorrow" is a word, not a date to add.
            MessageLinkKind.DATE -> messageDateTarget(value, zone, today) ?: classifiedDateTarget?.takeIf { value.any(Char::isDigit) }?.invoke(from, to, value)
        }
        if (target == null) return@forEach
        if (overlapping.isNotEmpty()) accepted.removeAll { it.kind == MessageLinkKind.DATE && it.start < to && from < it.end }
        accepted += MessageLink(entity.kind, value, from, to, target)
    }
    return accepted.sortedBy { it.start }
}

internal fun classifiedEntityKind(type: String): MessageLinkKind? = when (type) {
    TextClassifier.TYPE_DATE, TextClassifier.TYPE_DATE_TIME -> MessageLinkKind.DATE
    TextClassifier.TYPE_ADDRESS -> MessageLinkKind.ADDRESS
    TextClassifier.TYPE_PHONE -> MessageLinkKind.PHONE
    TextClassifier.TYPE_EMAIL -> MessageLinkKind.EMAIL
    else -> null
}

private fun textClassifier(context: Context): TextClassifier? =
    runCatching { context.getSystemService(TextClassificationManager::class.java)?.textClassifier }.getOrNull()

/** Must 11: the platform's own calendar parse for a classified date span, in the phone's language and zone. */
private fun platformDateTarget(classifier: TextClassifier, phrase: String, zone: ZoneId, today: LocalDate): MessageLinkTarget? {
    if (phrase.isBlank()) return null
    val classification = runCatching {
        classifier.classifyText(TextClassification.Request.Builder(phrase, 0, phrase.length)
            .setReferenceTime(today.atStartOfDay(zone)).build())
    }.getOrNull() ?: return null
    runCatching { classification.intent }.getOrNull()?.let { intent ->
        platformCalendarTarget(intent, phrase, zone, today)?.let { return it }
    }
    val action = runCatching { classification.actions.firstOrNull { it.isEnabled && it.actionIntent != null } }.getOrNull() ?: return null
    val pending = runCatching { action.actionIntent }.getOrNull() ?: return null
    val destination = CLASSIFIED_DATE_ACTION_PREFIX + URLEncoder.encode("$today $phrase", "UTF-8")
    if (destination.length > 2048) return null
    platformDateActions.put(destination, pending)
    return MessageLinkTarget(Intent.ACTION_INSERT, destination)
}

private fun platformCalendarTarget(intent: Intent?, phrase: String, zone: ZoneId, today: LocalDate): MessageLinkTarget? {
    if (intent == null || intent.action !in setOf(Intent.ACTION_INSERT, Intent.ACTION_INSERT_OR_EDIT, Intent.ACTION_VIEW)) return null
    val data = intent.data
    val begin = intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, 0L).takeIf { it > 0L }
        ?: data?.takeIf { it.scheme == "content" && it.authority == "com.android.calendar" && it.path?.startsWith("/time/") == true }
            ?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0L }
        ?: return null
    val parsed = messageDateRange(phrase, zone, today)
    val end = intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, 0L).takeIf { it > begin }
        ?: parsed?.endMs?.takeIf { it > begin } ?: (begin + 3_600_000L)
    val allDay = if (intent.hasExtra(CalendarContract.EXTRA_EVENT_ALL_DAY)) intent.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false)
        else parsed?.allDay == true
    val title = runCatching { intent.getStringExtra(CalendarContract.Events.TITLE) }.getOrNull().orEmpty()
    return classifiedDateTarget(MessageDateTime(begin, end, allDay), title)
}

/** On-device classification for a finished plain reply, off the main thread; any unavailable path falls back to regex links. */
internal fun classifiedMessageLinks(context: Context, text: String, zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)): List<MessageLink> {
    val fallback = messageLinks(text, zone, today)
    // One system call per piece of text, and a long table is many: words without a digit are not worth one.
    if (text.none(Char::isDigit) || text.length > 10_000) return fallback
    val classifier = textClassifier(context)?.takeIf { it !== TextClassifier.NO_OP } ?: return fallback
    val max = runCatching { classifier.maxGenerateLinksTextLength }.getOrDefault(0)
    if (max <= 0 || text.length > max) return fallback
    val entities = runCatching {
        val config = TextClassifier.EntityConfig.Builder()
            .setIncludedTypes(setOf(TextClassifier.TYPE_DATE, TextClassifier.TYPE_DATE_TIME, TextClassifier.TYPE_ADDRESS,
                TextClassifier.TYPE_PHONE, TextClassifier.TYPE_EMAIL))
            .includeTypesFromTextClassifier(false)
            .build()
        val request = TextLinks.Request.Builder(text).setEntityConfig(config).build()
        classifier.generateLinks(request).links.mapNotNull { link ->
            val best = (0 until link.entityCount).mapNotNull { index ->
                val type = link.getEntity(index)
                classifiedEntityKind(type)?.let { it to link.getConfidenceScore(type) }
            }.maxByOrNull { it.second } ?: return@mapNotNull null
            ClassifiedMessageEntity(best.first, link.start, link.end)
        }
    }.getOrNull().orEmpty()
    return if (entities.isEmpty()) fallback else mergeClassifiedMessageLinks(text, entities, zone, today) { _, _, value ->
        platformDateTarget(classifier, value, zone, today)
    }
}

internal fun cachedClassifiedMessageLinks(context: Context, key: ReplyMessageLinksCacheKey): List<MessageLink> {
    if (key.text.length > 10_000) return classifiedMessageLinks(context, key.text, key.zone, key.today)
    return replyMessageLinksCache.get(key) ?: classifiedMessageLinks(context, key.text, key.zone, key.today).also { replyMessageLinksCache.put(key, it) }
}

internal fun messageLinkTargetForDestination(destination: String): MessageLinkTarget? {
    if (destination.length !in 1..2048 || destination.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) return null
    return when {
        destination.startsWith("tel:") && Regex("^tel:\\+?\\d{7,15}$").matches(destination) -> MessageLinkTarget(Intent.ACTION_DIAL, destination)
        destination.startsWith("mailto:") && emailAddress.matches(destination.removePrefix("mailto:")) -> MessageLinkTarget(Intent.ACTION_SENDTO, destination)
        destination.startsWith("geo:0,0?q=") && destination.length > "geo:0,0?q=".length -> MessageLinkTarget(Intent.ACTION_VIEW, destination)
        destination.startsWith("content://com.android.calendar/time/") && destination.substringAfterLast('/').toLongOrNull() != null -> {
            val begin = destination.substringAfterLast('/').toLong()
            MessageLinkTarget(Intent.ACTION_INSERT, destination, begin, begin + 3_600_000L)
        }
        destination.startsWith(CLASSIFIED_CALENDAR_PREFIX) -> classifiedCalendarDestination.matchEntire(destination)?.let { match ->
            val begin = match.groupValues[1].toLongOrNull()
            val end = match.groupValues[2].toLongOrNull()
            val title = match.groupValues[4].takeIf(String::isNotEmpty)
                ?.let { raw -> runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull() }
                ?.filterNot { it.isISOControl() }?.trim()?.take(200).orEmpty()
            if (begin == null || end == null || begin <= 0L || end <= begin || end - begin > CALENDAR_INSERT_MAX_SPAN_MS) null
            else MessageLinkTarget(Intent.ACTION_INSERT, destination, begin, end, match.groupValues[3] == "1", title)
        }
        destination.startsWith(CLASSIFIED_DATE_ACTION_PREFIX) && classifiedDateAction.matches(destination) ->
            MessageLinkTarget(Intent.ACTION_INSERT, destination)
        else -> null
    }
}

fun messageLinkIntent(target: MessageLinkTarget): Intent {
    val insert = target.action == Intent.ACTION_INSERT && target.beginMs != null
    val intent = Intent(target.action, if (insert) CalendarContract.Events.CONTENT_URI else Uri.parse(target.uri))
    target.beginMs?.let { intent.putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it) }
    target.endMs?.let { intent.putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it) }
    if (insert && target.allDay) intent.putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true)
    if (insert && target.title.isNotBlank()) intent.putExtra(CalendarContract.Events.TITLE, target.title)
    return intent
}

private fun launchMessageLink(context: Context, target: MessageLinkTarget): Boolean = runCatching {
    val intent = messageLinkIntent(target)
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
    true
}.getOrDefault(false)

internal fun startMessageLink(context: Context, target: MessageLinkTarget): Boolean {
    if (target.uri.startsWith(CLASSIFIED_DATE_ACTION_PREFIX)) {
        val pending = platformDateActions.get(target.uri) ?: return false
        return runCatching {
            // Since Android 14 the sender must allow the calendar to open; without it send() reports success and nothing happens.
            if (Build.VERSION.SDK_INT >= 34) pending.send(ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED).toBundle())
            else pending.send()
            true
        }.getOrDefault(false)
    }
    if (launchMessageLink(context, target)) return true
    val begin = target.beginMs ?: return false
    if (target.action != Intent.ACTION_INSERT) return false
    return launchMessageLink(context, MessageLinkTarget(Intent.ACTION_VIEW, "content://com.android.calendar/time/$begin"))
}

/** 260: a reply's links resolve against the day that reply was written, so an old reply's "Fri 3 pm" is that Friday, not the next one. */
internal fun replyLinksToday(recordedAtMs: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
    if (recordedAtMs > 0L) Instant.ofEpochMilli(recordedAtMs).atZone(zone).toLocalDate() else LocalDate.now(zone)

@Composable
internal fun rememberReplyMessageLinks(text: String, enabled: Boolean = true, today: LocalDate? = null): List<MessageLink> {
    if (!enabled) return emptyList()
    val context = LocalContext.current
    val zone = ZoneId.systemDefault()
    val key = ReplyMessageLinksCacheKey(text, zone, today ?: LocalDate.now(zone))
    val cached = remember(key) { replyMessageLinksCache.get(key) }
    // Held per text: a link found in other words could end behind these.
    var links by remember(key) { mutableStateOf(cached ?: messageLinks(text, zone, key.today)) }
    LaunchedEffect(key, context) { if (cached == null) links = withContext(Dispatchers.Default) { cachedClassifiedMessageLinks(context, key) } }
    return links
}

@Composable
fun FinishedPlainText(text: String, find: List<IntRange> = emptyList(), selectable: Boolean = false, onOpen: ((MessageLink) -> Unit)? = null, links: List<MessageLink>? = null, announce: Boolean = false) {
    val context = LocalContext.current
    val base = findHighlighted(text, find)
    val shownLinks = links ?: rememberReplyMessageLinks(text)
    val ink = MaterialTheme.colorScheme.primary
    val annotated = remember(base, shownLinks, ink, context, onOpen) {
        buildAnnotatedString {
            append(base)
            shownLinks.forEach { link ->
                val styles = TextLinkStyles(SpanStyle(color = ink, textDecoration = TextDecoration.Underline))
                addLink(LinkAnnotation.Clickable(link.target.uri, styles) {
                    val callback = onOpen
                    if (callback != null) callback(link) else startMessageLink(context, link.target)
                }, link.start, link.end)
            }
        }
    }
    val modifier = Modifier.testTag("finished-reply-text").then(if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier)
    if (selectable) SelectionContainer { BubbleWords(annotated, modifier) }
    else BubbleWords(annotated, modifier)
}
