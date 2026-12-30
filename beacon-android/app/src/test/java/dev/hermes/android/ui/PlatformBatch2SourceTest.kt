package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File

/** Release 1.2.11 platform batch 2: the five rows are wired in production, not only in the shared kit. */
class PlatformBatch2SourceTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "the app module is above this test" }

    private fun file(path: String) = File(module, "src/main/java/dev/hermes/android/$path")
    private fun source(path: String) = file(path).readText().replace("\r\n", "\n")
    private fun count(text: String, token: String) = Regex(Regex.escape(token)).findAll(text).count()
    private fun production(): List<Pair<String, String>> = File(module, "src/main/java/dev/hermes/android").walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .map { it.relativeTo(File(module, "src/main/java/dev/hermes/android")).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }
        .toList()

    @Test fun row57UsesKitProgressEverywhere() {
        val offenders = production().filter { (path, text) ->
            text.contains("CircularProgressIndicator") || text.contains("LinearProgressIndicator")
        }.map { it.first }
        assertTrue("stock progress remains: $offenders", offenders.isEmpty())
    }

    @Test fun row57ReducesOffTokenRadiiInTouchedSurfaces() {
        val targets = listOf(
            "ui/WorkingSignal.kt", "ui/SettingsKit.kt", "ui/BeaconSettings.kt", "ui/Components.kt", "ui/TasksScreen.kt",
            "ui/SpacesScreen.kt", "ui/CallHistory.kt", "updates/UpdateScreen.kt", "ui/ReceivedFileCard.kt", "ui/NativeBotMode.kt",
            "ui/NotificationSettings.kt", "ui/NativeApprovalMenu.kt", "ui/NativeProjects.kt", "ui/AgentPhoneSetup.kt",
            "assist/AssistLive.kt", "agentphone/AgentApprovalCard.kt", "BeaconActivity.kt", "ui/NativeLearningGraphUi.kt",
        )
        val stray = Regex("""RoundedCornerShape\((?:12|14|18|20|26|34)\.dp\)""")
        val found = targets.flatMap { path -> stray.findAll(source(path)).map { "$path:${it.value}" }.toList() }
        assertTrue("off-token corner radii remain in the touched surfaces: $found", found.isEmpty())
    }

    @Test fun row321WiresAllFourWorkingSignalsOutsideChatScreen() {
        val outside = production().filterNot { it.first in setOf("ui/ChatScreen.kt", "ui/WorkingSignal.kt") }.joinToString("\n") { it.second }
        listOf("BeaconWorkingCore(", "GoldThread(", "BeaconWorkingRing(").forEach { call ->
            assertTrue("production outside ChatScreen does not use $call", outside.contains(call))
        }
        val shared = source("ui/SharedSpaceChat.kt")
        assertTrue("the shared-space typing row uses the kit's TypingDots", shared.contains("TypingDots("))
        assertFalse("the shared-space screen keeps its private TypingDots copy", shared.contains("private fun TypingDots"))
        assertTrue("GoldThread returns without drawing when work ends", source("ui/WorkingSignal.kt").contains("if (!working) return@Canvas"))
    }

    @Test fun row85EligibleScreensUseOneBottomEndCreateFab() {
        assertTrue("the shared create FAB exists", file("ui/BeaconCreateFab.kt").isFile)
        val eligible = listOf("ui/TasksScreen.kt", "ui/SpacesScreen.kt", "ui/KanbanScreen.kt", "ui/NativeProjects.kt", "ui/NativeBotMode.kt",
            "ui/NativeVault.kt", "ui/NativeBotSettings.kt", "ui/NativeMcpExtras.kt")
        eligible.forEach { path ->
            assertEquals("$path has one shared create FAB", 1, count(source(path), "BeaconCreateFab("))
        }
        val chat = source("ui/ChatScreen.kt")
        assertFalse("ChatScreen has no create FAB", chat.contains("BeaconCreateFab("))
        assertFalse("ChatScreen has no chat-new tag", chat.contains("\"chat-new\""))
        assertTrue("ChatScreen restores transcript padding", chat.contains("if (latestControl) 72.dp else 12.dp"))
        assertTrue("ChatScreen restores scroll-to-latest padding", chat.contains("bottom = 16.dp + feedbackInset"))
        val botMode = source("ui/NativeBotMode.kt")
        assertTrue("Bot Mode shows its create FAB on the home screen only", botMode.contains("if (!shared) BeaconCreateFab("))
        assertFalse("Bot Mode has no shared create FAB branches", botMode.contains("if (shared) emptyList()"))
        assertFalse("Bot Mode no longer swaps the FAB label by room", botMode.contains("label = uiText(if (shared)"))
        assertFalse("Schedules no longer keeps its top add button", source("ui/TasksScreen.kt").contains("Icon(Icons.Rounded.Add, uiText(\"Create schedule\"))"))
        val projects = source("ui/NativeProjects.kt")
        assertFalse("Projects no longer keeps its top add button", projects.contains("Icon(Icons.Rounded.Add, uiText(\"New project\"))"))
        assertFalse("Projects no longer duplicates New project in the empty state", projects.contains("Button(onClick = { edit() }) { Text(uiText(\"New project\")) }"))
        assertFalse("Bot Mode no longer renders its top create pair", source("ui/NativeBotMode.kt").contains("BotModeActions("))
        assertFalse("Files uses the shared create FAB instead of its own upload FAB", source("ui/SpacesScreen.kt").contains("ExtendedFloatingActionButton"))
        assertFalse("Kanban uses the shared create FAB", source("ui/KanbanScreen.kt").contains("ExtendedFloatingActionButton"))
    }

    @Test fun row325DownloadsUseBeaconThread() {
        listOf("updates/UpdateScreen.kt", "ui/ReceivedFileCard.kt", "ui/AgentPhoneSetup.kt", "ui/CallHistory.kt", "ui/RichContent.kt", "ui/ChatVideoControls.kt").forEach { path ->
            val text = source(path)
            assertTrue("$path does not use BeaconThread", text.contains("BeaconThread("))
            assertTrue("$path's progress meter stays gold", text.contains("BeaconMeterKind.Progress"))
        }
        val meter = source("ui/BeaconMeter.kt")
        assertTrue("BeaconThread changes colour only through its value", meter.contains("animateColorAsState"))
        assertFalse("BeaconThread has no frame-clock loop", meter.contains("rememberBeaconClock("))
        assertEquals("progress at 95% stays working", BeaconState.Working, beaconMeterState(.95f, BeaconMeterKind.Progress))
        assertEquals("a budget at 95% is danger", BeaconState.Error, beaconMeterState(.95f, BeaconMeterKind.Budget))
        assertEquals("the default budget stays working at 50%", BeaconState.Working, beaconMeterState(.5f))
        assertEquals("a budget at 80% is attention", BeaconState.Attention, beaconMeterState(.80f))
    }

    @Test fun row332ChosenScreensUseBeaconEmptyWithRealGhosts() {
        val ghosts = mapOf("ui/NativeSkillsScreen.kt" to 1, "ui/NativeMemoryScreen.kt" to 1, "ui/NativeToolSettings.kt" to 2, "ui/NativeBotMode.kt" to 1)
        ghosts.forEach { (path, expected) ->
            val text = source(path)
            assertTrue("$path does not use BeaconEmpty", text.contains("BeaconEmpty("))
            assertTrue("$path's BeaconEmpty has a real-item ghost", text.contains("ghost = {"))
            assertEquals("$path has one ghost per empty page", expected, count(text, "ghost = {"))
            assertFalse("$path no longer uses an event-card ghost", text.contains("ghost = { BeaconEventRow("))
        }
        val toolAndServer = source("ui/NativeToolSettings.kt")
        listOf("Web search", "Calendar server").forEach { assertTrue("$it is translated", toolAndServer.contains("uiText(\"$it\")")) }
        assertTrue("Bots previews a bot", source("ui/NativeBotMode.kt").contains("uiText(\"Research bot\")"))
        assertTrue("Memory previews a note", source("ui/NativeMemoryScreen.kt").contains("uiText(\"Prefers morning replies\")"))
        assertTrue("Skills previews a skill", source("ui/NativeSkillsScreen.kt").contains("uiText(\"Booking watch\")"))
        assertTrue("the ghost wrapper is decorative", source("ui/BeaconSkeleton.kt").contains("Box(Modifier.graphicsLayer { alpha = .40f }.clearAndSetSemantics {})"))
        assertTrue("Memory keeps its existing add-notes tag", source("ui/NativeMemoryScreen.kt").contains("memory-add"))
        assertTrue("Settings uses the kit skeleton", source("ui/SettingsKit.kt").contains("BeaconSkeletonRows(count"))
        assertTrue("NativeCatalog uses the kit skeleton", source("ui/NativeCatalog.kt").contains("BeaconSkeletonRows("))
    }

    @Test fun row332GhostStringsExistInAllSixteenLocales() {
        val catalog = JSONObject(File(module, "src/main/assets/native-locales.json").readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        val languages = listOf("en", "it", "ja", "ru", "es", "de", "zh", "zh-Hant", "pt", "ko", "fr", "cs", "tr", "pl", "vi", "ar")
        val strings = listOf("Web search", "Calendar server", "Research bot", "Prefers morning replies", "Booking watch")
        assertEquals("the catalog ships sixteen locales", languages.size, catalog.length())
        for (language in languages) {
            val stringsForLanguage = catalog.getJSONObject(language)
            for (text in strings) assertTrue("$language is missing \"$text\"", stringsForLanguage.optString(normalized(text)).isNotBlank())
        }
    }
}
