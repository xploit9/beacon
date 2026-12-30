package dev.hermes.android.ui

import dev.hermes.android.data.CHAT_GONE_LINE
import dev.hermes.android.data.COULDNT_FINISH_LINE
import dev.hermes.android.data.ErrorStrings
import dev.hermes.android.data.MAYBE_DELIVERED_LINE
import dev.hermes.android.data.NOT_DELIVERED_LINE
import dev.hermes.android.data.SCHEDULE_PROVIDER_BLOCKED_LINE
import dev.hermes.android.data.SCHEDULE_TOO_LONG_LINE
import dev.hermes.android.data.ConnectionDoctorStrings
import dev.hermes.android.data.SettingsTrustStrings
import dev.hermes.android.core.AutomaticTurnStrings
import dev.hermes.android.ComposerDestinationStrings
import dev.hermes.android.WaitStrings
import dev.hermes.android.tasks.ScheduleBuilderStrings
import dev.hermes.android.updates.PluginRowStrings
import dev.hermes.android.updates.UpdateFailureStrings
import dev.hermes.android.voice.CallFailureStrings
import dev.hermes.android.voice.CallStrings
import dev.hermes.android.voice.CallToolStrings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Text the UI passes to uiText needs an English entry in native-locales.json, or no language can translate it. Literals typed
 * inside uiText, form, field and notice calls and the values of an `optionLabels = mapOf(...)` are read from the source; fixed
 * labels that reach uiText through a variable are listed in a `...Strings` value next to their source, and every entry of
 * those lists is checked here.
 */
class TranslationKeysTest {
    // Gradle runs unit tests from the app module; the other roots cover the Android project and the repository.
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }

    @Test fun obsoleteCallActivityLabelsAreGone() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        for (language in catalog.keys()) for (key in listOf("using {0}...", "updating a file...", "file write", "file update", "file lookup", "{0} action")) {
            assertTrue("$language still has $key", !catalog.getJSONObject(language).has(key))
        }
    }

    @Test fun generateCommitMessageUsesAnOutcomeStatusInsteadOfTheLegacyCountTemplates() {
        val changes = File(app, "src/main/java/dev/hermes/android/ui/ChangesScreen.kt").readText()
        assertTrue(changes.contains("uiText(\"{0} · failed\").replace(\"{0}\", uiText(\"Generate commit message\"))"))
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        for (language in catalog.keys()) {
            val strings = catalog.getJSONObject(language)
            assertFalse("$language keeps the legacy count template", strings.has("{0} failed") || strings.has("{0} complete"))
        }
    }

    // The opening of a uiText or assistantText call; its argument is read up to the matching parenthesis.
    private val call = Regex("""\b(?:uiText|assistantText)\(""")
    // Plain arguments that NativeForm, Choice and the snackbar run through uiText: a form's title, a select's label, a notice.
    private val firstArgument = Regex("""\b(?:ActionForm|Choice|notice)\(""")
    private val fieldLabel = Regex("""\bField\(""")
    private val namedText = Regex("""\b(?:help|explanation|actionLabel|section)\s*=\s*""")
    // A Choice or Field option label: the text after `to` in each `"id" to "Text"` pair of the map.
    private val optionLabels = Regex("""\boptionLabels\s*=\s*mapOf\(""")
    private val pairKey = Regex("""^\s*"(?:[^"\\\n]|\\.)*"\s+to\s+""")
    // Kana, Chinese characters and Hangul; only the Japanese, Korean and Chinese catalogs may hold them.
    private val cjk = Regex("""[\u3040-\u30ff\u3400-\u9fff\uac00-\ud7af]""")
    private fun writtenInTheRightScript(language: String, value: String) = language in setOf("ja", "ko", "zh", "zh-Hant") || !cjk.containsMatchIn(value)
    private val branch = Regex("""^(?:if|when)\b""")
    private val quoted = Regex(""""((?:[^"\\\n]|\\.)*)"""")
    private val template = Regex("""(?<!\\)\$[A-Za-z_{]""")
    private fun unescape(raw: String) = Regex("""\\(u[0-9a-fA-F]{4}|.)""").replace(raw) { match ->
        val code = match.groupValues[1]
        when { code.length == 5 -> code.drop(1).toInt(16).toChar().toString(); code == "n" -> "\n"; code == "t" -> "\t"; code == "r" -> "\r"; code == "b" -> "\b"; else -> code }
    }
    /** The arguments of a call whose opening parenthesis comes just before [start], split at top-level commas; parentheses and commas inside string literals do not count. */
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
                c == ',' && depth == 1 -> { found += text.substring(from, i); from = i + 1 }
            }
            i++
        }
        return found + text.substring(from, (i - 1).coerceAtLeast(from))
    }
    /**
     * The fixed texts a call can show: its argument when that is one literal, or every result literal of an `if` or `when`
     * argument. A literal compared against, used as a `when` condition or passed to another call is code, not text.
     */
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
        // A "$name" template is not a fixed key, so it is left out.
        return found.map { it.groupValues[1] }.filterNot { template.containsMatchIn(it) }
    }
    /** Each literal in [text] with where it is called. assistantText passes its literal straight to uiText. */
    private fun literalsIn(text: String, name: String): List<Pair<String, String>> {
        // [pick] chooses which of a call's arguments are the shown text.
        fun read(open: Regex, pick: (List<String>) -> List<String>) = open.findAll(text).flatMap { match ->
            val line = text.take(match.range.first).count { c -> c == '\n' } + 1
            pick(arguments(text, match.range.last + 1)).flatMap(::shown).map { unescape(it) to "$name:$line" }
        }.toList()
        return (read(call) { listOf(it.first()) } + read(firstArgument) { listOf(it.first()) } + read(fieldLabel) { listOfNotNull(it.getOrNull(1)) } + read(namedText) { listOf(it.first()) } +
            read(optionLabels) { pairs -> pairs.map { it.replaceFirst(pairKey, "") } }).filter { it.first.isNotBlank() }
    }
    private fun literals(): List<Pair<String, String>> = File(app, "src/main").walkTopDown().filter { it.extension == "kt" }.sortedBy { it.path }.toList().flatMap { literalsIn(it.readText(), it.name) }

    /** The catalog lines that lack a translation, as "language where text". English falls back to the literal itself; every other language needs an entry, or uiText's alias for it. */
    private fun untranslated(found: List<Pair<String, String>>): List<String> {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        return catalog.keys().asSequence().filter { it != "en" }.flatMap { language ->
            val strings = catalog.getJSONObject(language)
            fun translated(key: String) = strings.optString(key).let { it.isNotBlank() && writtenInTheRightScript(language, it) }
            found.filterNot { (text, _) -> translated(normalized(text)) || translated(normalized(nativeAliases[text] ?: text)) }
                .map { (text, at) -> "$language $at \"$text\"" }
        }.distinct().toList()
    }

    /** The Settings overview shows each fixed summary part through uiText; a few snapshots reach every one of them. */
    private fun settingsSummaryTexts(): List<String> {
        val snapshots = listOf(
            SettingsSnapshot(connected = true, profile = "work", sendKey = "enter", showThinking = true, theme = "dark", installedVersion = "1.0.0", voiceProviderId = "gemini", voiceKeySaved = true, keepConnectedEnabled = true, hardwareKeyboard = true),
            SettingsSnapshot(sendKey = "ctrl_enter", showThinking = false, theme = "light", updateReady = true, voiceProviderId = "gemini", voiceKeySaved = false, keepConnectedEnabled = false, hardwareKeyboard = true),
            SettingsSnapshot(sendKey = "shift+enter", theme = "system", updateName = "1.1.0", installedVersion = "1.0.0", hardwareKeyboard = true),
            SettingsSnapshot(phoneAccess = emptyList()),
            SettingsSnapshot(phoneAccess = listOf("Calendar & reminders", "Alarms & timers", "Contacts", "Phone calls", "Messages")),
        )
        return snapshots.flatMap { snapshot -> settingsSearchRoutes.flatMap { route -> settingsSummary(route, snapshot) } }.filter { it.translate }.map { it.text }.distinct()
    }

    @Test fun branchLiteralsCountAndCodeComparisonsDoNot() {
        assertEquals(listOf("Checking for updates…", "You're up to date"), shown("""if (checking) "Checking for updates…" else "You're up to date""""))
        assertEquals(listOf("Done", "Failed"), shown("""when (state.outcome) { "success" -> "Done"; "failed", "refused" -> "Failed"; else -> label }"""))
        assertEquals(listOf("Answer"), shown("""if (call.state == "ringing") "Answer" else label"""))
        assertEquals(listOf("Pin"), shown(""" "Pin" """))
        assertEquals(emptyList<String>(), shown("""label"""))
        assertEquals(emptyList<String>(), shown("""if (x) "Hello ${'$'}name" else other"""))
    }

    @Test fun formFieldChoiceAndNoticeLiteralsAreRead() {
        val code = """
            vm.notice("Saved")
            vm.notice("Moved to " + name)
            vm.openForm(ActionForm("Delete project?", "/api/x", listOf(Field("title", "Project name", help = "Shown in the list")), explanation = "This can't be undone.", actionLabel = "Delete", destructive = true))
            ActionForm(if (job == null) "Create schedule" else "Edit schedule", path, fields)
            Field("section", "Start hour", FieldType.CHOICE, section = "Fixed window")
            Field("note", "Hello ${'$'}name")
            Choice("Theme", value, options, { })
            Choice("Delivery", value, options, { }, Modifier, optionLabels = mapOf("notify" to "Notify", "call" to "Call"), enabled = on)
            Choice("Model", key, keys, { }, optionLabels = mapOf("" to "Profile default") + models)
            Field("night", "Even at night", optionLabels = mapOf("a" to label, "b" to "Time to go"))
        """.trimIndent()
        assertEquals(
            setOf("Saved", "Delete project?", "Project name", "Shown in the list", "This can't be undone.", "Delete", "Create schedule", "Edit schedule", "Start hour", "Fixed window", "Theme", "Delivery", "Notify", "Call", "Model", "Profile default", "Even at night", "Time to go"),
            literalsIn(code, "Sample.kt").map { it.first }.toSet(),
        )
    }

    @Test fun aValueInChineseCharactersFitsOnlyAChineseJapaneseOrKoreanCatalog() {
        assertFalse(writtenInTheRightScript("es", "Servidores MCP 服务器"))
        assertFalse(writtenInTheRightScript("ru", "ファイル"))
        assertTrue(writtenInTheRightScript("es", "Servidores MCP"))
        assertTrue(writtenInTheRightScript("ru", "Серверы MCP"))
        listOf("ja" to "ファイル", "ko" to "파일", "zh" to "文件", "zh-Hant" to "檔案").forEach { (language, value) -> assertTrue(language, writtenInTheRightScript(language, value)) }
    }

    /** 1.2.9 menu strings were written through a non-UTF-8 pipe: every accented or non-Latin letter became '?' (ja "???????????", es "cambi?"). */
    @Test fun noTranslationLostItsLettersToAnEncodingPipe() {
        val mangled = Regex("""\?\?|�|\p{L}\?\p{L}""")
        assertTrue(listOf("???????????", "Int?ntalo", "Odpov?? se", "�").all(mangled::containsMatchIn))
        assertFalse(listOf("Sind Sie sicher?", "¿En gris? En", "このリンクを無効にしますか? 以前").any(mangled::containsMatchIn))
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        val hits = catalog.keys().asSequence().filter { it != "en" }.flatMap { language ->
            val strings = catalog.getJSONObject(language)
            strings.keys().asSequence().filter { mangled.containsMatchIn(strings.optString(it)) }.map { "$language \"$it\": ${strings.optString(it)}" }
        }.toList()
        assertTrue("These translations lost their letters to '?'; retranslate them with a UTF-8 file edit:\n" + hits.joinToString("\n"), hits.isEmpty())
    }

    /** Row 451: a line that already carries a renamed assistant's name is translated as its sentence with "Beacon", then given the name. */
    @Test fun aRenamedAssistantsLinesAreTranslatedToo() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText())
        val lines = listOf("Beacon didn't open in time. Try again.", "Open Beacon first. Your draft is kept.",
            "Send Beacon a message first, then turn this on.", "What should Beacon do?")
        val before = dev.hermes.android.data.currentAssistantName
        dev.hermes.android.data.currentAssistantName = "Cypher"
        try {
            catalog.keys().asSequence().filter { it != "en" }.forEach { language ->
                val strings = catalog.getJSONObject(language)
                for (line in lines) {
                    val shown = translateUi(strings, line.replace("Beacon", "Cypher"), language)
                    assertFalse("$language left English: $line", shown == line.replace("Beacon", "Cypher"))
                    assertEquals(language, translateUi(strings, line, language).replace("Beacon", "Cypher"), shown)
                }
            }
        } finally {
            dev.hermes.android.data.currentAssistantName = before
        }
    }

    @Test fun everyLiteralPassedToUiTextIsTranslatedInEveryLanguage() {
        val found = literals()
        assertTrue("Found only ${found.size} uiText literals, so the scan is broken.", found.size > 100)
        val missing = untranslated(found)
        assertTrue("These uiText, form and notice literals show in English in another language. Add their translations to native-locales.json:\n" +
            missing.joinToString("\n"), missing.isEmpty())
    }

    @Test fun everyFixedLabelBehindAVariableIsTranslatedInEveryLanguage() {
        val lists = mapOf(
            "ComposerDestinationStrings" to ComposerDestinationStrings,
            "dictationStopLine" to (0..15).flatMap { listOf(dictationStopLine(it, heard = true), dictationStopLine(it, heard = false)) }.distinct(),
            "BackgroundActivityStrings" to BackgroundActivityStrings, "ChatStrings" to ChatStrings, "WaitStrings" to WaitStrings, "ConversationStrings" to ConversationStrings,
            "AutomaticTurnStrings" to AutomaticTurnStrings,
            "HistoryStrings" to HistoryStrings, "KanbanStrings" to KanbanStrings, "SettingsStrings" to SettingsStrings, "settingsSummary" to settingsSummaryTexts(),
            "ScheduleStateStrings" to ScheduleStateStrings, "ApprovalStrings" to ApprovalStrings, "ApprovalKindStrings" to ApprovalKindStrings, "NavigationStrings" to NavigationStrings,
            "UpdateFailureStrings" to UpdateFailureStrings, "PluginRowStrings" to PluginRowStrings, "CallToolStrings" to CallToolStrings, "CallStrings" to CallStrings, "CallFailureStrings" to CallFailureStrings,
            "ScheduleFailureStrings" to listOf(COULDNT_FINISH_LINE, "Didn't run.", CHAT_GONE_LINE, NOT_DELIVERED_LINE, MAYBE_DELIVERED_LINE, SCHEDULE_TOO_LONG_LINE, SCHEDULE_PROVIDER_BLOCKED_LINE, "Open schedule"),
            "PhoneAccessStrings" to (PhoneAccessStrings + PhoneAccessLabels), "ErrorStrings" to ErrorStrings, "ScheduleBuilderStrings" to ScheduleBuilderStrings, "HistoryRetentionStrings" to HistoryRetentionStrings, "VoiceStyleStrings" to VoiceStyleStrings,
            "BotModeNavigationStrings" to BotModeNavigationStrings, "ScheduleRunStrings" to ScheduleRunStrings,
            "TasksTabs" to TasksTabs,
            // Should 6 of the S3 review: Health's pressure labels reach uiText through a variable, so they are listed here.
            "ServerPressureStrings" to ServerPressureStrings,
            // Row 27: Server updates' hero copy reaches uiText through ServerUpdateHeroView, so it is listed here.
            "ServerUpdateHeroStrings" to ServerUpdateHeroStrings,
            "SettingsTrustStrings" to SettingsTrustStrings,
            "ConnectionDoctorStrings" to ConnectionDoctorStrings,
            "LearningTimelineStrings" to LearningTimelineStrings,
            // Round 3, alive-calls S4 row 417: the two words under a permission step's preview.
            "PermissionUnlockStrings" to PermissionUnlockStrings,
            "AgentPhoneAskStrings" to AgentPhoneAskStrings,
            // Chat join (rules23): EMU-JOIN's host reason-code lines, shown through uiText on every agent-phone screen.
            "AgentPhoneLines" to dev.hermes.android.agentphone.AgentPhoneLines.templates.values.toList(),
        )
        lists.forEach { (name, texts) -> assertTrue("$name is empty, so nothing is checked.", texts.isNotEmpty()) }
        val missing = untranslated(lists.flatMap { (name, texts) -> texts.map { it to name } })
        assertTrue("These fixed labels show in English in another language. Add their translations to native-locales.json:\n" +
            missing.joinToString("\n"), missing.isEmpty())
    }

    // Chat join (Root msg_eeff791d557e): a line can reach notice() through a constant or a String helper, which the literal scan above cannot see.
    // CARDS-121's three answer lines did, with no translation anywhere, and so did four 1.2.0 progress notices. A constant named ..._NOTICE is an
    // on-screen line, and so is every result of a constant or helper passed to notice().
    @Test fun everyNoticeLineReachedThroughAConstantOrAHelperIsTranslatedInEveryLanguage() {
        val sources = File(app, "src/main").walkTopDown().filter { it.extension == "kt" }.sortedBy { it.path }.map { it.name to it.readText().replace("\r\n", "\n") }.toList()
        val constant = Regex("""\bconst val ([A-Z][A-Z0-9_]*)\s*=\s*"((?:[^"\\\n]|\\.)*)"""")
        val constants = sources.flatMap { (_, text) -> constant.findAll(text).map { it.groupValues[1] to unescape(it.groupValues[2]) } }.toMap()
        // A String helper with an expression body, read up to the next top-level declaration.
        val helper = Regex("""(?m)^(?:internal |private )?fun ([a-z][A-Za-z0-9]*)\([^)]*\)\s*:\s*String\s*=""")
        val declaration = Regex("""(?m)^(?:internal |private |public )?(?:fun|val|const|class|object|data|enum|sealed|interface|/\*\*|@)""")
        val helpers = sources.flatMap { (_, text) -> helper.findAll(text).map { m ->
            m.groupValues[1] to text.substring(m.range.last + 1, declaration.find(text, m.range.last + 1)?.range?.first ?: text.length) } }.toMap()
        val constantName = Regex("""\b([A-Z][A-Z0-9_]+)\b""")
        fun results(body: String) = shown(body.trim()) + constantName.findAll(body).filter { m -> m.groupValues[1] in constants &&
            listOf("->", "==", "!=").none { body.drop(m.range.last + 1).trimStart().startsWith(it) } }.map { constants.getValue(it.groupValues[1]) }
        val noticeCall = Regex("""\bnotice\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*([,()])""")
        val found = sources.flatMap { (name, text) -> noticeCall.findAll(text).flatMap { m ->
            val at = "$name:${text.take(m.range.first).count { c -> c == '\n' } + 1}"
            when {
                m.groupValues[2] != "(" -> listOfNotNull(constants[m.groupValues[1]])
                else -> helpers[m.groupValues[1]]?.let(::results).orEmpty()
            }.map { it to at }
        } } + constants.filterKeys { "NOTICE" in it && !it.endsWith("_EXTRA") }.map { (name, text) -> text to name }
        assertTrue("Found only ${found.size} lines through constants and helpers, so the scan is broken.", found.size >= 10)
        val missing = untranslated(found.filter { it.first.isNotBlank() })
        assertTrue("These notice lines reach the screen through a constant or a helper and show in English in another language. Add their translations to native-locales.json:\n" +
            missing.joinToString("\n"), missing.isEmpty())
    }

    @Test fun visibleTextGoesThroughUiText() {
        // A capitalised literal handed straight to Text or a setup button, or as an icon's description, skips translation.
        val raw = Regex("""\b(?:Text|SetupTextAction|SetupPrimaryButton)\(\s*"[A-Z]|\bIcon\([^"]*?,\s*"[A-Z]""")
        val found = File(app, "src/main").walkTopDown().filter { it.extension == "kt" }.sortedBy { it.path }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line -> "${file.name}:${index + 1}".takeIf { raw.containsMatchIn(line) && !line.trimEnd().endsWith("// verbatim") } }
        }.toList()
        assertTrue("Wrap these in uiText(...), or end the line with // verbatim when the text must stay as written:\n" + found.joinToString("\n"), found.isEmpty())
    }
}
