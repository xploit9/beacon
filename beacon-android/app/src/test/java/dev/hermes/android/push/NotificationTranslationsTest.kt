package dev.hermes.android.push

import dev.hermes.android.ui.NativeLanguages
import dev.hermes.android.ui.normalized
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 32: call-approval and Keep connected notification words come from the shipped locale catalog. */
class NotificationTranslationsTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }

    private fun source(path: String) = File(app, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    private fun between(text: String, start: String, end: String): String {
        val from = text.indexOf(start)
        val to = text.indexOf(end, from + start.length)
        require(from >= 0 && to > from) { "Could not find $start ... $end" }
        return text.substring(from, to)
    }

    private val quoted = Regex(""""((?:[^"\\\n]|\\.)*)"""")
    private val branch = Regex("""^(?:if|when)\b""")
    private val template = Regex("""(?<!\\)\$[A-Za-z_{]""")

    private fun unescape(raw: String) = Regex("""\\(u[0-9a-fA-F]{4}|.)""").replace(raw) { match ->
        val code = match.groupValues[1]
        when {
            code.length == 5 -> code.drop(1).toInt(16).toChar().toString()
            code == "n" -> "\n"
            code == "t" -> "\t"
            code == "r" -> "\r"
            code == "b" -> "\b"
            else -> code
        }
    }

    private fun arguments(text: String, start: Int): List<String> {
        val found = mutableListOf<String>()
        var depth = 1
        var from = start
        var i = start
        var inString = false
        while (i < text.length && depth > 0) {
            val c = text[i]
            when {
                inString && c == '\\' -> i++
                inString -> inString = c != '"'
                c == '"' -> inString = true
                c == '(' || c == '{' || c == '[' -> depth++
                c == ')' || c == '}' || c == ']' -> depth--
                c == ',' && depth == 1 -> {
                    found += text.substring(from, i)
                    from = i + 1
                }
            }
            i++
        }
        return found + text.substring(from, (i - 1).coerceAtLeast(from))
    }

    private fun shown(argument: String): List<String> {
        val whole = quoted.matchEntire(argument.trim())
        val found = when {
            whole != null -> listOf(whole)
            branch.containsMatchIn(argument.trimStart()) -> quoted.findAll(argument).filter { match ->
                val before = argument.take(match.range.first).trimEnd()
                val after = argument.drop(match.range.last + 1).trimStart()
                listOf("==", "!=", "(", ",").none { before.endsWith(it) } && listOf("->", "==", "!=", ",", ".", ")").none { after.startsWith(it) }
            }.toList()
            else -> emptyList()
        }
        return found.map { it.groupValues[1] }.filterNot { template.containsMatchIn(it) }
    }

    private fun literalsInCalls(text: String, vararg names: String): List<String> {
        val call = Regex("""\b(?:${names.joinToString("|")})\(""")
        return call.findAll(text).flatMap { match ->
            shown(arguments(text, match.range.last + 1).getOrElse(1) { "" })
        }.map(::unescape).filter(String::isNotBlank).toList()
    }

    private fun returnedLiterals(function: String): List<String> =
        Regex("""(?m)->\s*(.+?)\s*$""").findAll(function).flatMap { shown(it.groupValues[1]) }.map(::unescape).toList()

    private fun notificationLiterals(): Pair<Set<String>, Set<String>> {
        val callApproval = source("voice/BeaconCallService.kt").let {
            between(it, "private fun updateToolNotification()", "override fun onDestroy()")
        }
        val connected = source("push/KeepConnectedService.kt")
        assertFalse("Keep connected sign-in notification literals must go through serviceText",
            Regex("""postSignInNotification\(context,\s*["]""").containsMatchIn(connected))
        val plan = between(connected, "internal fun keepConnectedNoticePlan(", "/** The stored [keepConnectedFailureReason]")
        val reason = between(connected, "internal fun keepConnectedReasonText(", "/** Why the last Beacon process ended")
        return literalsInCalls(callApproval, "callText").toSet() to
            (literalsInCalls(connected, "serviceText") + returnedLiterals(plan) + returnedLiterals(reason)).toSet()
    }

    private fun missingTranslations(catalog: JSONObject, keys: Set<String>): List<String> =
        NativeLanguages.keys.flatMap { language ->
            val words = catalog.optJSONObject(language)
            if (words == null) listOf("$language: missing catalog")
            else keys.filter { words.optString(normalized(it)).isBlank() }.map { "$language: $it" }
        }

    @Test fun frenchAndTurkishUseRestoredEndedWords() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        listOf("fr", "tr").forEach { language ->
            val words = catalog.getJSONObject(language)
            val done = words.optString(normalized("done"))
            val ended = words.optString(normalized("ended"))
            val jobEnded = words.optString(normalized("job ended"))
            assertTrue("$language needs both Done and Ended", done.isNotBlank() && ended.isNotBlank())
            assertTrue("$language needs Job ended", jobEnded.isNotBlank())
            assertTrue(ended == (if (language == "fr") "Terminé" else "Bitti"))
            assertFalse("$language must not say Done for an unknown end", jobEnded == done)
        }
    }

    @Test fun everyLanguageHasJobEnded() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        NativeLanguages.keys.forEach { language ->
            val words = catalog.getJSONObject(language)
            assertTrue("$language: job ended", words.optString(normalized("job ended")).let { it.isNotBlank() && it != words.optString(normalized("done")) })
        }
    }

    @Test fun everyCallApprovalAndKeepConnectedLiteralIsTranslatedInEveryLanguage() {
        val (callApproval, keepConnected) = notificationLiterals()
        val knownCallApproval = setOf(
            "{0} needs permission", "Unlock to review the request", "Review", "Allow once", "Deny", "Review request",
        )
        val knownKeepConnected = setOf(
            "Beacon", "Sign in again", "Your Hermes sign-in expired. Sign in to keep getting calls.", "Stop", "Talk", "Open Tailscale",
            "Open Beacon", "Open Beacon once to keep receiving calls.",
            "Connected", "Reconnecting\u2026", "Connecting\u2026", "Keep connected is off",
            "Lost the connection to Hermes. Retrying\u2026", "Network changed. Retrying\u2026", "Android paused Beacon. Retrying\u2026",
            "Open Beacon to reconnect.", "Can't reach Hermes. Retrying\u2026", "Hermes refused the connection. Retrying\u2026",
            "Check Beacon on Hermes.", "Hermes had a problem. Retrying\u2026",
        )
        assertTrue("call-approval extraction is missing known text: ${knownCallApproval - callApproval}", callApproval.containsAll(knownCallApproval))
        assertTrue("Keep connected extraction is missing known text: ${knownKeepConnected - keepConnected}", keepConnected.containsAll(knownKeepConnected))
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        val missing = missingTranslations(catalog, callApproval + keepConnected)
        assertTrue("These notification literals show in English:\n" + missing.joinToString("\n"), missing.isEmpty())
    }

    @Test fun notificationChannelsUseTheAppsLanguage() {
        val call = source("voice/BeaconCallService.kt")
        val messaging = source("push/BeaconMessagingService.kt")
        val keep = source("push/KeepConnectedService.kt")
        assertTrue("Beacon calls is still fixed English", call.contains("serviceText(this, \"Beacon calls\")"))
        assertTrue("Questions and permissions is still fixed English", messaging.contains("serviceText(context, \"Questions and permissions\")"))
        assertTrue("Keep connected is still fixed English", keep.contains("serviceText(context, \"Keep connected\")"))
        assertTrue("The Keep connected description is still fixed English",
            keep.contains("description = serviceText(context, \"Keeps you reachable for incoming calls.\")"))
        assertFalse("A secret question's notice is still fixed English",
            Regex("""setContent(Title|Text)\((?!serviceText\(|answer\))""").containsMatchIn(source("push/SecurePromptNotice.kt")))
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        val names = setOf("Questions and permissions", "Keeps you reachable for incoming calls.", "Beacon calls")
        val missing = NativeLanguages.keys.filter { it != "en" }.flatMap { language ->
            val words = catalog.optJSONObject(language)
            if (words == null) listOf("$language: missing catalog")
            else names.filter { key ->
                val value = words.optString(normalized(key))
                value.isBlank() || value.equals(key, ignoreCase = true)
            }.map { "$language: $it" }
        }
        assertTrue("These notification channel names show in English:\n" + missing.joinToString("\n"), missing.isEmpty())
    }

    @Test fun aRemovedOrBlankedTranslationIsReported() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        catalog.getJSONObject("de").remove(normalized("Allow once"))
        assertTrue(missingTranslations(catalog, setOf("Allow once")).any { it.startsWith("de:") })
        catalog.getJSONObject("fr").put(normalized("Allow once"), "  ")
        assertTrue(missingTranslations(catalog, setOf("Allow once")).any { it.startsWith("fr:") })
    }
}
