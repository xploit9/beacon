package dev.hermes.android

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationChannelsTest {
    @Test fun onlyIdsOutsideTheCurrentSetAreDeleted() {
        assertEquals(
            setOf("stale-one", "stale-two"),
            notificationChannelIdsToDelete(
                existingIds = setOf("hermes-messages", "beacon_keep_connected", "stale-one", "stale-two"),
                currentIds = setOf("hermes-messages", "beacon_keep_connected"),
            ),
        )
    }

    @Test fun noCurrentIdsAreDeleted() {
        assertEquals(
            emptySet<String>(),
            notificationChannelIdsToDelete(
                existingIds = setOf("xara-calls", "hermes-updates"),
                currentIds = setOf("xara-calls", "hermes-updates"),
            ),
        )
    }

    @Test fun everyChannelTheAppCreatesSurvivesStartup() {
        val sourceRoot = listOf("src/main/java", "app/src/main/java", "beacon-android/app/src/main/java")
            .map(::File).first { it.isDirectory }
        val createdByTheApp = notificationChannelIdsCreatedBy(sourceRoot)
        assertEquals(
            "Every channel the app creates must survive startup: $createdByTheApp",
            emptySet<String>(),
            notificationChannelIdsToDelete(createdByTheApp, CURRENT_NOTIFICATION_CHANNEL_IDS),
        )
    }

    private fun notificationChannelIdsCreatedBy(sourceRoot: File): Set<String> {
        val ids = sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { notificationChannelIdsCreatedIn(it).asSequence() }
            .toSet()
        check(ids.isNotEmpty()) { "No app-created notification channel was found under $sourceRoot" }
        return ids
    }

    private fun notificationChannelIdsCreatedIn(file: File): List<String> {
        val source = file.readText()
        val constants = Regex("""(?:const\s+)?val\s+([A-Z]\w*)\s*(?::\s*String\s*)?=\s*"([^"]+)"""")
            .findAll(source)
            .associate { it.groupValues[1] to it.groupValues[2] }
        return Regex("""\b(?:NotificationChannel|NotificationChannelCompat\.Builder)\s*\(\s*([^,)]+)""")
            .findAll(source)
            .map { match ->
                val argument = match.groupValues[1].trim()
                Regex("""^"([^"]+)"$""").matchEntire(argument)?.let { setOf(it.groupValues[1]) }
                    ?: constants[argument.substringAfterLast('.')]?.let(::setOf)
                    ?: localChannelIds(source, match.range.first, argument)
                    ?: error("Cannot resolve notification channel id '$argument' in " + file.name)
            }
            .flatMap { it }
            .toList()
    }

    private fun localChannelIds(source: String, before: Int, name: String): Set<String>? {
        val prefix = source.substring(0, before)
        val whenBlock = if (name == "id") Regex("""val\s*\(\s*id\s*,[^)]*\)\s*=\s*when\s*\([^)]*\)\s*\{""").findAll(prefix).lastOrNull() else null
        val direct = Regex("""\bval\s+""" + Regex.escape(name) + """\s*(?::\s*String\s*)?=\s*"([^"]+)"""").findAll(prefix).lastOrNull()
        if (whenBlock != null && (direct == null || whenBlock.range.last > direct.range.last)) {
            val ids = Regex("""->\s*"([^"]+)"""").findAll(blockAt(source, whenBlock.range.last))
                .map { it.groupValues[1] }.toSet()
            if (ids.isNotEmpty()) return ids
        }
        return direct?.let { setOf(it.groupValues[1]) }
    }

    private fun blockAt(source: String, open: Int): String {
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(open + 1, index)
            }
        }
        error("Unclosed when block")
    }
}
