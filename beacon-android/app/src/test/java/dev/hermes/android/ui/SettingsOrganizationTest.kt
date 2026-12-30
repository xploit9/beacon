package dev.hermes.android.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 472 and row 476: the Settings organization, canonical search homes and link ownership. */
class SettingsOrganizationTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }

    private fun source(name: String): String =
        File(app, "src/main/java/dev/hermes/android/ui/$name").readText().replace("\r\n", "\n")

    /** Text once saved in the wrong encoding shows as two or three odd letters. The catalogs hold real ones, so only the source is read. */
    @Test fun noSourceLineHoldsDamagedText() {
        val marks = listOf("\u00c2\u00b7", "\u00c3\u00a9", "\u00e2\u20ac", "\u00d8\u00a7", "\ufffd")
        val damaged = File(app, "src/main/java").walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line -> "${file.name}:${index + 1}".takeIf { marks.any(line::contains) } }
        }.toList()
        assertEquals(emptyList<String>(), damaged)
    }

    @Test fun hubSectionsAndSearchRoutesMatchTheApprovedOrganization() {
        assertEquals(listOf("Assistant", "Knowledge", "Abilities", "Work", "This phone", "Server"), settingsHubSections.keys.toList())
        assertEquals(listOf("Assistant", "Profiles", "Providers & models", "Voice & calls"), settingsHubSections.getValue("Assistant"))
        assertEquals(listOf("Skills", "Memory", "Learning"), settingsHubSections.getValue("Knowledge"))
        assertEquals(listOf("Tools & commands", "MCP servers", "Phone access", AGENT_PHONE_ROUTE, "Approvals"), settingsHubSections.getValue("Abilities"))
        assertEquals(listOf("Projects", "Files", "Session checkpoints"), settingsHubSections.getValue("Work"))
        assertEquals(listOf("Chat", "Notifications & Keep connected", "Appearance", "Privacy", "App updates", "About & licenses"), settingsHubSections.getValue("This phone"))
        assertEquals(listOf("Connection", "Who can message", "System", "Usage", "Logs", "Terminal"), settingsHubSections.getValue("Server"))
        assertEquals(27, settingsHubRoutes.size)
        assertEquals(settingsHubRoutes + "Devices", settingsSearchRoutes)
        val redirects = mapOf("Trust" to profileSettingRoute("approvals"), "Health" to "System", "Server updates" to "System", "Connection doctor" to "Connection doctor", "category:Server" to "System", "Server" to "System", "category:Profiles & model" to "Profiles", "Profiles & model" to "Profiles", "category:Tools & MCP" to "Tools & commands", "Tools & MCP" to "Tools & commands", "category:Models & tools" to "Profiles", "Models & tools" to "Profiles", "category:Server & support" to "System", "Server & support" to "System", "category:Health, logs & updates" to "System", "Health, logs & updates" to "System")
        redirects.forEach { (old, home) -> assertEquals(old, home, normalizeSettingsPage(old)) }
        assertEquals(profileSettingRoute("approvals"), settingsRoute("Approvals"))
        assertEquals("Pairing", settingsRoute("Who can message"))
        assertEquals("Who can message", settingsLabel("Pairing"))
        mapOf("approvals" to "Approvals", "trust" to "Approvals", "ask before" to "Approvals", "pairing" to "Who can message", "someone new wants to talk" to "Who can message", "checkpoint" to "Session checkpoints", "provider" to "Providers & models", "memory" to "Memory", "usage" to "Usage", "health" to "System", "server updates" to "System", "connection doctor" to "Connection").forEach { (word, route) ->
            assertTrue(word, settingsRowMatches(route, settingsLabel(route), settingsDescriptions[route].orEmpty(), settingsKeywordsOf(route), word))
        }
        assertFalse("Files checks the requested folder in its own offline view", savedPageHasCopy("Files", mapOf("files" to JSONObject())))
        assertTrue(savedPageHasCopy("Projects", mapOf("native-projects" to JSONObject())))
        assertTrue(savedPageHasCopy("System", mapOf("settings:health" to JSONObject())))
    }

    @Test fun canonicalProfileHomesAreSharedByDirectRoutesAndSearch() {
        val homes = mapOf(
            "remember-notes" to ("Memory" to "Memory"),
            "remember-about-you" to ("Memory" to "Memory"),
            "notes-approval" to ("Memory" to "Memory"),
            "skills-approval" to ("Memory" to "Memory"),
            "save-file-versions" to ("Session checkpoints" to "Earlier versions"),
        )
        val entries = profileSettingSearchEntries()
        for ((id, home) in homes) {
            val route = profileSettingRoute(id)
            assertEquals(home, canonicalNativeHermesHome(route))
            assertTrue("$id still uses its profile destination", entries.none { it.route == route })
            val page = if (home.first == "Memory") NativeHermesSettingPage.Memory else NativeHermesSettingPage.FileBackups
            assertEquals(page, nativeHermesSettingPage(route))
            assertTrue("$id lost its canonical search row", entries.any {
                it.label == profileHermesSpec(id)!!.label && it.route == home.first && it.detail == home.second && it.localized
            })
        }
        assertEquals(3, entries.count { it.row == 461 })
        assertTrue(entries.filter { it.row == 461 }.all { it.route == "Memory" && it.detail == "Memory" })
        assertEquals(listOf("Session checkpoints" to "Earlier versions"), entries.filter { it.row == 465 }.map { it.route to it.detail })
        assertEquals(listOf("Remember notes"), settingsMatchingEntries(entries, "Remember notes").map { it.label }.distinct())
        assertEquals(
            listOf("Session checkpoints" to "Earlier versions"),
            settingsMatchingEntries(entries, "Save file versions").map { it.route to it.detail }.distinct(),
        )
        assertNull("the Schedules offer keeps its own direct route", canonicalNativeHermesHome(profileSettingRoute("phone-time-zone")))
        assertEquals("Show reasoning", profileHermesSpec("show-reasoning")!!.label)
        assertEquals("In the terminal and messaging apps", profileHermesSpec("show-reasoning")!!.detail)
        assertTrue("thinking" in profileHermesSpec("show-reasoning")!!.keywords)
    }

    @Test fun profileHomeScopeKeepsTheViewedProfile() {
        for (id in listOf("remember-notes", "remember-about-you", "notes-approval", "skills-approval")) {
            assertEquals("coder" to "Memory", profileHermesHomeScope("coder", id))
        }
        assertEquals("coder" to "Session checkpoints", profileHermesHomeScope("coder", "save-file-versions"))
        assertNull("a non-home spec keeps its own editor", profileHermesHomeScope("coder", "personality"))
        assertNull("a page without a profile never falls back to the active one", profileHermesHomeScope("", "remember-notes"))
        val wiring = source("NativePhonePreferences.kt")
        assertTrue(wiring, "leave { if (state.editing) vm.phoneSettings.editBot(false); vm.openSettingsProfileTool(profile, page) }" in wiring)
        assertTrue(wiring, "NativeProfileHermesMorePage(hermes, moreFocus, openProfilePage)" in wiring)
        assertTrue(wiring, "NativeProfileHermesMemory(hermes, openProfilePage)" in wiring)
    }

    @Test fun memoryPageOwnsItsFourLiveSwitchesInOrder() {
        val page = source("NativeHermesPageSettings.kt")
        val rows = listOf(
            Triple("memory.memory_enabled", "Remember notes", "profile-hermes:remember-notes"),
            Triple("memory.user_profile_enabled", "Remember about you", "profile-hermes:remember-about-you"),
            Triple("memory.write_approval", "Ask before saving notes", "profile-hermes:notes-approval"),
            Triple("skills.write_approval", "Ask before changing skills", "profile-hermes:skills-approval"),
        )
        val positions = rows.map { (key, label, tag) ->
            val needle = "Triple(\"$key\", \"$label\", \"$tag\")"
            page.indexOf(needle).also { assertTrue("Memory page is missing $needle", it >= 0) }
        }
        assertEquals("Memory page rows keep their order", positions.sorted(), positions)
        assertTrue("Memory page shows four loading rows", "NativeHermesSettingsLoading(state, 4, onRetry)" in page)
    }

    @Test fun generalSettingsCatalogCoversEveryAuditedFixedLabel() {
        val expected = mapOf(
            "If you send while Beacon replies" to ("Settings" to "Chat"),
            "Enter key" to ("Settings" to "Chat"),
            "Format your messages" to ("Settings" to "Chat"),
            "Show thinking" to ("Settings" to "Chat"),
            "Catch me up" to ("Settings" to "Chat"),
            "Follow new replies" to ("Settings" to "Chat"),
            "Calm motion" to ("Settings" to "Chat"),
            "Theme" to ("Appearance" to "Appearance"),
            "Message text size" to ("Appearance" to "Appearance"),
            "Language" to ("Appearance" to "Appearance"),
            "Lock Beacon" to ("Privacy" to "Privacy"),
            "Private screen" to ("Privacy" to "Privacy"),
            "Block screenshots" to ("Privacy" to "Privacy"),
            "Incognito keyboard" to ("Privacy" to "Privacy"),
            "Keep connected" to ("Notifications" to "Notifications & Keep connected"),
            "Show message text" to ("Notifications" to "Notifications & Keep connected"),
            "Keep call and task history" to ("Notifications" to "Notifications & Keep connected"),
            "Live Updates" to ("Notifications" to "Notifications & Keep connected"),
            "Notification types" to ("Notifications" to "Notifications & Keep connected"),
            "Background use" to ("Notifications" to "Notifications & Keep connected"),
            "Calendar & reminders" to ("Phone access" to "Phone access"),
            "Alarms & timers" to ("Phone access" to "Phone access"),
            "Contacts" to ("Phone access" to "Phone access"),
            "Phone calls" to ("Phone access" to "Phone access"),
            "Messages" to ("Phone access" to "Phone access"),
            "Let Hermes use phone access" to ("Phone access" to "Phone access"),
            "Phone actions" to ("Phone access" to "Phone access"),
            "Profile" to ("Assistant" to "Assistant"),
            "Model" to ("Assistant" to "Assistant"),
            "Personal info when locked" to ("Assistant" to "Assistant"),
            "Watch for me" to ("Assistant" to "Assistant"),
            "Delivery" to ("Assistant" to "Assistant"),
            "Check every" to ("Assistant" to "Assistant"),
            "Beacon calls you" to ("Assistant" to "Assistant"),
            "How often" to ("Assistant" to "Assistant"),
            "Phone assistant" to ("Assistant" to "Assistant"),
            "Read replies aloud" to ("Beacon" to "Voice & calls"),
            "Sources" to ("Assistant" to "Assistant"),
            "Server address" to ("Connection" to "Connection"),
            "Send app logs to Hermes" to ("Logs" to "Logs"),
            "Record the next slow send" to ("Logs" to "Phone log"),
            "Hermes commands" to (profileSettingRoute("profile-settings") to "Profile settings"),
            "Let {name} use its phone" to (AGENT_PHONE_ROUTE to "Agent phone"),
            "Ask before" to (AGENT_PHONE_ROUTE to "Agent phone"),
            "Apps it may use" to (AGENT_PHONE_ROUTE to "Agent phone"),
            "Confirm payments with fingerprint" to (AGENT_PHONE_ROUTE to "Agent phone"),
            "Saved logins" to (AGENT_PHONE_ROUTE to "Agent phone"),
            "Autofill" to (AGENT_PHONE_ROUTE to "Agent phone"),
        )
        val entries = profileSettingSearchEntries() + generalSettingsSearchEntries()
        for ((label, destination) in expected) {
            assertTrue("missing $label", entries.any { it.label == label && it.route == destination.first && it.detail == destination.second })
        }
        for (entry in generalSettingsSearchEntries()) {
            assertTrue("${entry.label} must localize", entry.localized)
            assertTrue("${entry.label} needs keywords", entry.keywords.isNotBlank())
            assertTrue(modelSearchMatches(entry.label, entry.detail, entry.keywords, entry.label))
            assertEquals(entry.route to entry.label, settingsMatchingEntries(listOf(entry), entry.label).single().let { it.route to it.label })
        }
        assertTrue("capability labels come from PhoneAccessLabels", PhoneAccessLabels.take(5).all { label -> entries.any { it.label == label && it.route == "Phone access" } })
        val extracted = auditedSettingLabels()
        assertTrue("source scan found too few labels: ${extracted.size}", extracted.size >= 40)
        assertTrue("missing source labels: ${extracted - entries.map { it.label }.toSet()}", (extracted - entries.map { it.label }.toSet()).isEmpty())
    }

    private fun auditedSettingLabels(): Set<String> {
        // Pages that own Settings rows: switches, choices and page links whose one literal caption names a setting.
        val names = listOf(
            "MoreScreen.kt", "BeaconSettings.kt", "PrivacySettings.kt", "NotificationSettings.kt", "PhoneAccessSettings.kt",
            "VoiceSetupPages.kt", "NativeServerSettings.kt", "SlowSendTraceControls.kt", "NativeApprovalMenu.kt",
            "AgentPhoneSettings.kt", "ApprovalChoiceRow.kt",
        )
        // Rows that run an action, show a status or leave Settings for another page instead of owning a setting.
        val actions = setOf("Ask Beacon", "Diagnose", "Get a key", "Provider", "Last test", "Schedules", "Show all", "Give a task", "What needs you", "Phone access", "Phone log")
        val labels = linkedSetOf<String>()
        for (name in names) {
            val text = source(name)
            for (call in Regex("""\bSettings(?:Switch|Choice|Nav)Row\s*\(""").findAll(text)) {
                val args = callArguments(text, call.range.last + 1)
                val first = args.firstOrNull()?.trim() ?: continue
                val labelArg = Regex("""(?s)^label\s*=\s*(.*)$""").find(first)?.groupValues?.get(1)?.trim() ?: first
                // One literal caption only: conditional or variable captions are covered by their own behaviour tests.
                val literal = Regex("""^(?:uiText|assistantText)\(\s*"((?:[^"\\]|\\.)*)"\s*\)$""").find(labelArg)?.groupValues?.get(1) ?: continue
                if ("{0}" in literal || literal.contains("$")) continue
                val label = literal.replace("\\\"", "\"").replace("\\\\", "\\")
                if (label !in actions) labels += label
            }
        }
        return labels
    }

    @Test fun settingsSceneMovesForwardToADeeperPageAndBackToTheHub() {
        val hub = SettingsScene("")
        val page = SettingsScene("Connection")
        val panel = SettingsScene("Beacon", "voice-provider")
        val editing = SettingsScene("Profiles", "coder" to true)
        assertEquals(1, settingsSceneDirection(hub, page))
        assertEquals(-1, settingsSceneDirection(page, hub))
        assertEquals(1, settingsSceneDirection(page, panel))
        assertEquals(-1, settingsSceneDirection(panel, page))
        assertEquals(3, settingsPageDepth(editing.page, editing.panel))
        assertEquals(-1, settingsSceneDirection(editing, page))
    }

    /** Top-level comma-separated arguments after an already-opened call parenthesis. */
    private fun callArguments(text: String, start: Int): List<String> {
        val found = mutableListOf<String>()
        var depth = 1
        var from = start
        var i = start
        var inString = false
        var escaped = false
        while (i < text.length && depth > 0) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '(', '{', '[' -> depth++
                ')', '}', ']' -> depth--
                ',' -> if (depth == 1) { found += text.substring(from, i); from = i + 1 }
            }
            i++
        }
        if (from <= i - 1) found += text.substring(from, i - 1)
        return found
    }
}
