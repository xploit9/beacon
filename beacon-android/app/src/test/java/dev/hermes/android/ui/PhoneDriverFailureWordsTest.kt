package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 176, owner 14 Dec 2026: the agent phone ended a task with "The phone task was stopped." or "You're using the phone", and
 * neither was in the app's allow-list, so the page showed a bare "Cancelled" or "Failed" instead of the reason. The lines
 * live in the plugin's `phone_driver_messages.json`, which the plugin itself reads, so this check compares the app with the
 * one source of truth rather than with a copy of it — a line the app cannot show is silent, and the other direction fails too.
 */
class PhoneDriverFailureWordsTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }

    /** The plugin's fixed public messages, read from the file Hermes' own phone driver loads. */
    private val sent: Set<String> by lazy {
        val file = generateSequence(module().absoluteFile) { it.parentFile }
            .map { File(it, "hermes-plugin/beacon/phone_driver_messages.json") }
            .firstOrNull(File::isFile) ?: error("the plugin's phone_driver_messages.json is not above ${module().absolutePath}")
        val messages = JSONObject(file.readText())
        messages.keys().asSequence().map { messages.getString(it) }.toSet()
    }

    private val shown: Set<String> by lazy {
        val settings = File(module(), "src/main/java/dev/hermes/android/ui/AgentPhoneSettings.kt").readText().replace("\r\n", "\n")
        Regex("\"([^\"]+)\"")
            .findAll(settings.substringAfter("val phoneDriverFailureWords = setOf(").substringBefore("\n)"))
            .map { it.groupValues[1] }.toSet()
    }

    @Test fun everyStopReasonThePluginSendsIsALabelThisAppShows() {
        assertTrue("the plugin's message file was not read", sent.size >= 10)
        assertEquals("the app's labels and the plugin's messages must be the same lines", sent, shown)
        // The two the owner met on 14 Dec.
        assertTrue("a stopped task says so", "The phone task was stopped." in shown)
        assertTrue("and so does a task that never started", "You're using the phone" in shown)
    }
}
