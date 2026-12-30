package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.migratedTab
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SettingsSearchTest {
    @Test fun delegationReasoningSearchOpensTheSheetThatAlreadyEditsTheSetting() {
        val hits = settingsMatchingEntries(profileSettingSearchEntries(), "delegation reasoning")
        assertEquals(listOf("Reasoning by task"), hits.filter { it.detail == "Helper models" }.map { it.label })
        assertEquals("delegation.reasoning_effort", profileHelperTasks().first().effortKey)
    }

    @Test fun settingsCommandSearchKeepsPlainProseAndOnlyOffersMobileCommands() {
        val prose = listOf("Post the report -- then email it", "Show usage: this week and last week", "/send records your draft")
        val commands = prose.mapIndexed { index, value -> json("name" to "command-$index", "description" to value, "own" to true) } +
            json("name" to "unsupported", "description" to "Unsupported", "runs" to false)
        val rows = settingsSearchEntries(emptyList(), emptyList(), commands)
        assertEquals(prose, rows.map { it.detail })
    }

    @Test fun commandResultsUseSlashNamesAndOfferOnlyPlainDescriptions() {
        val rows = listOf(
            json("name" to "model", "description" to "Switch model (session-scoped; --global to persist) (usage: /model …)"),
            json("name" to "/fixture", "description" to "Post the report --format"),
            json("name" to "empty", "description" to "(usage: /empty --all)"),
        )
        val hits = settingsSearchEntries(emptyList(), emptyList(), rows)
        assertEquals(listOf("/model" to "Change model", "/fixture" to "Post the report", "/empty" to ""), hits.map { it.label to it.detail })
    }

    @Test fun searchPageRowsHaveAtMostOneSharedHeaderPerDestination() {
        for (query in listOf("connection", "notifications", "phones")) {
            val rows = settingsSearchRoutes.filter { matches(it, query) }
            val shared = rows.filter { it == settingsRoute(it) }.map(::settingsRoute)
            assertEquals(query, shared.size, shared.distinct().size)
        }
        assertTrue(matches("Connection", "phones"))
        assertTrue(matches("Devices", "phones"))
        assertEquals(settingsRoute("Connection"), settingsRoute("Devices"))
    }
    private fun matches(route: String, query: String) = settingsRowMatches(
        route, settingsLabel(route), settingsDescriptions[route].orEmpty(), settingsKeywordsOf(route), query,
    )
    private fun matches(label: String, description: String, query: String, route: String = label) =
        settingsRowMatches(route, label, description, settingsKeywordsOf(route), query)

    @Test fun commonNamesFindTheirSettingsPagesWithoutChangingVisibleDescriptions() {
        for (query in listOf("proactive", "alerts", "watch", "What needs you")) assertTrue(matches("Assistant", query))
        assertTrue(matches("Voice & calls", "API key"))
        for (query in listOf("steer", "queue", "replying")) assertTrue(matches("Chat", query))
        assertTrue(matches("Devices", "linked"))
        assertEquals("Name and profile", settingsDescriptions.getValue("Assistant"))
        assertEquals("Voice and provider", settingsDescriptions.getValue("Voice & calls"))
        assertEquals("Connection", settingsRoute("Devices"))
    }

    @Test fun eachModelIdAppearsOnceInSearchEntries() {
        val group = json(
            "provider_id" to "fixture",
            "provider" to "Fixture",
            "models" to JSONArray().put(json("id" to "m1", "label" to "Example model")),
            "extra_models" to JSONArray().put(json("id" to "m1", "label" to "Example model")),
        )
        assertEquals(listOf("m1"), settingsSearchEntries(emptyList(), listOf(group), emptyList()).map { it.detail })
    }

    @Test fun checkupSearchOpensAssistantSettings() {
        for (query in listOf("check-up calls", "checkup", "scheduled calls")) {
            assertTrue("Assistant should match $query", matches("Assistant", query))
        }
    }
    @Test fun searchesVisibleLabelAndDescriptionWithoutChangingRoute() {
        assertEquals("Chat", settingsLabel("Settings"))
        assertEquals("Voice & calls", settingsLabel("Beacon"))
        val chatDescription = settingsDescriptions.getValue("Chat")
        assertTrue(matches(settingsLabel("Chat"), chatDescription, "chat display", route = "Chat"))
        assertTrue(matches(settingsLabel("Chat"), chatDescription, "SEND", route = "Chat"))
        assertTrue(matches(settingsLabel("Chat"), chatDescription, "sending  display", route = "Chat"))
        assertTrue(matches("Tools & MCP", "Tools and MCP servers", "tools & mcp"))
        assertFalse(matches(settingsLabel("Chat"), chatDescription, "camera", route = "Chat"))
        assertFalse(matches(settingsLabel("Chat"), chatDescription, "sending camera", route = "Chat"))
        assertTrue(matches("Appearance", "Theme and colors", " "))
        assertTrue(matches("Appearance", "Theme and colors", " appearance "))
        assertTrue(modelSearchMatches("provider", "model", "Configured model", " model "))
    }
    @Test fun connectionSearchFindsPairedDevices() {
        assertTrue(matches("Connection", "phones"))
    }
    @Test fun unicodeWhitespaceSeparatesSearchTerms() {
        val label = settingsLabel("Chat"); val description = settingsDescriptions.getValue("Chat")
        for (space in listOf(" ", "　", " ", " ", " ", "\t ")) {
            assertTrue("U+%04X must split terms".format(space.last().code), matches(label, description, "send${space}display", route = "Chat"))
            assertTrue(matches(label, description, "${space}chat$space", route = "Chat"))
            assertFalse(matches(label, description, "send${space}camera", route = "Chat"))
        }
        assertTrue(modelSearchMatches("provider", "model", "Configured model", "configured provider"))
    }
    @Test fun everyDestinationAndSearchAliasStaysSearchableInOrder() {
        assertEquals(settingsHubRoutes + "Devices", settingsSearchRoutes)
        for (route in settingsSearchRoutes) {
            val description = settingsDescriptions[route]
            assertNotNull("$route lost its search description", description)
            assertTrue("$route is not found by its visible label", matches(settingsLabel(route), description!!, settingsLabel(route), route = route))
            assertTrue("$route is not found by its description", matches(settingsLabel(route), description, description, route = route))
        }
        assertEquals("Each destination appears once", settingsSearchRoutes.size, settingsSearchRoutes.toSet().size)
        assertEquals("Devices is a search shortcut to Connection", "Connection", settingsRoute("Devices"))
        assertEquals("Memory opens the memory page", "Memory", settingsRoute("Memory"))
        assertEquals(settingsSearchRoutes.size - 1, settingsSearchRoutes.map(::settingsRoute).toSet().size)
        // Description-only words still find the row whose label does not contain them.
        assertTrue(matches("Session checkpoints", "versions"))
        assertTrue(matches("Chat", "sending"))
    }
    @Test fun rowsOpenTheIncumbentRouteArguments() {
        assertEquals(27, settingsHubRoutes.size)
        assertEquals(listOf("Assistant", "Knowledge", "Abilities", "Work", "This phone", "Server"), settingsHubSections.keys.toList())
        assertTrue(settingsHubRoutes.all { !settingsRoute(it).startsWith("category:") })
    }
    @Test fun approvalsAndWhoCanMessageAreHubRowsThatOpenTheirControls() {
        assertTrue("Approvals", "Approvals" in settingsHubSections.getValue("Abilities"))
        assertEquals(listOf("Connection", "Who can message"), settingsHubSections.getValue("Server").take(2))
        assertEquals(profileSettingRoute("approvals"), settingsRoute("Approvals"))
        assertEquals("Pairing", settingsRoute("Who can message"))
        for (query in listOf("approvals", "trust", "ask before")) assertTrue("Approvals should match $query", matches("Approvals", query))
        for (query in listOf("pairing", "someone new wants to talk", "approve new people")) assertTrue("Who can message should match $query", matches("Who can message", query))
        assertFalse("Profiles no longer claims trust", matches("Profiles", "trust"))
        val shown = settingsSearchRoutes.map { route ->
            Triple(settingsLabel(route), settingsDescriptions[route].orEmpty(), settingsKeywordsOf(route))
        }
        assertEquals("Approvals", settingsSearchResults(settingsSearchRoutes, shown, "ask before").first())
    }
    @Test fun whoCanMessageCountsOnlyPendingPairingRequests() {
        assertTrue("zero pending keeps the row description", settingsSummary("Who can message", SettingsSnapshot(pairingPending = 0)).isEmpty())
        assertTrue("an unread count claims nothing", settingsSummary("Who can message", SettingsSnapshot()).isEmpty())
        val parts = settingsSummary("Who can message", SettingsSnapshot(pairingPending = 3))
        assertEquals("{0} waiting", parts.single().text)
        assertEquals(listOf("3"), parts.single().args)
        assertEquals(SettingsStatus.Attention, parts.single().status)
    }
    @Test fun aBlankOrBrokenAssistantNameFallsBackToBeacon() {
        assertEquals("Nova", dev.hermes.android.data.assistantNameOf("  Nova "))
        for (bad in listOf(null, "", "   ", "No\u0000va")) assertEquals("Beacon", dev.hermes.android.data.assistantNameOf(bad))
        assertEquals(dev.hermes.android.data.ASSISTANT_NAME_MAX, dev.hermes.android.data.assistantNameOf("x".repeat(80)).length)
    }
    @Test fun retiredModelsAndToolsRoutesResolveToThePageTheyHeld() {
        // A saved route from an older build opens the page it held; no route brings a category back.
        assertEquals("Models & tools", settingsRoute("Models & tools"))
        assertEquals("Profiles", normalizeSettingsPage("Models & tools"))
        assertEquals("Profiles", normalizeSettingsPage("category:Models & tools"))
        assertEquals("System", normalizeSettingsPage("category:Server & support"))
        assertEquals("System", normalizeSettingsPage("category:Health, logs & updates"))
        assertEquals("Profiles", normalizeSettingsPage("category:Profiles & model"))
        assertEquals("Tools & commands", normalizeSettingsPage("category:Tools & MCP"))
        assertEquals("System", normalizeSettingsPage("category:Server"))
        assertEquals("", normalizeSettingsPage("category:NoSuchPage"))
        for (page in settingsHubRoutes.map(::settingsRoute)) assertFalse("$page is a page, not a category", normalizeSettingsPage(page).startsWith("category:"))
    }
    @Test fun onlyPluginBackedPagesShowTheMissingPluginState() {
        assertFalse(settingsNeedsBeaconPlugin("Skills", "absent"))
        assertFalse(settingsNeedsBeaconPlugin("Memory", "absent"))
        assertFalse(settingsNeedsBeaconPlugin("Server updates", "absent"))
        assertFalse(settingsNeedsBeaconPlugin("Beacon", "absent"))
        assertTrue(settingsNeedsBeaconPlugin("Notifications", "absent"))
        assertFalse(settingsNeedsBeaconPlugin("Tools & commands", "absent"))
        assertFalse(settingsNeedsBeaconPlugin("App updates", "absent"))
        assertFalse(settingsNeedsBeaconPlugin("Skills", "error"))
        assertFalse(settingsNeedsBeaconPlugin("Skills", "not_probed"))
    }
    @Test fun everyPageBacksOutToTheHubAndNeverToAMiddlePage() {
        // Idea 76: with no history, Back lands on the hub itself (BeaconViewModel.backFromSettings reads this rule).
        for (route in settingsHubRoutes.map(::settingsRoute))
            assertEquals("$route backs out to the Settings overview", SettingsBackTarget("More", ""), settingsBackTarget(route, null, null, ::migratedTab))
        assertEquals("The hub itself backs out to the chat", SettingsBackTarget("Chat", ""), settingsBackTarget("", null, null, ::migratedTab))
        assertEquals("A route in the history wins", SettingsBackTarget("More", "Profiles"), settingsBackTarget("Health", "More", "Profiles", ::migratedTab))
        assertEquals("An old saved tab name still lands on the tab it became", "Beacon",
            settingsBackTarget("Health", "Xara", "Profiles", ::migratedTab).tab)
        assertEquals("Tools & commands", settingsRoute("Tools & commands"))
    }

    // Must 2 of the S3 review: only Hermes' own pages ask for a connection; this phone's pages open offline.

    @Test fun phoneOnlyPagesOpenOfflineAndHermesPagesAskForAConnection() {
        for (page in listOf("Connection", "Appearance", "Privacy", "Phone access", "Assistant", "Beacon", "App updates", "Licenses", "Settings"))
            assertFalse("$page is this phone's own page and must open offline", page in settingsRemoteRoutes)
        for (page in listOf("System", "Skills", "Memory", "Projects", "Files", "Usage", "Learning", "Tools & commands", "MCP servers", "Notifications", "Logs", "Profiles", AGENT_PHONE_ROUTE))
            assertTrue("$page is answered by Hermes alone", page in settingsRemoteRoutes)
        assertFalse("Connection doctor is a phone-side diagnostic", "Connection doctor" in settingsRemoteRoutes)

    }
    @Test fun terminalSitsUnderAdvancedIsSearchableAndTakesTheWholeWindow() {
        assertEquals("Terminal", settingsRoute("Terminal"))
        assertEquals("Terminal", settingsLabel("Terminal"))
        assertEquals("Commands on your computer", settingsDescriptions.getValue("Terminal"))
        assertTrue("Terminal" in settingsHubSections.getValue("Server"))
        for (query in listOf("terminal", "shell", "powershell", "cmd", "command")) assertTrue("Terminal should match $query", matches("Terminal", query))
        assertFalse(settingsNeedsBeaconPlugin("Terminal", "absent"))
        assertFalse("Terminal is a phone page and stays reachable offline", "Terminal" in settingsRemoteRoutes)
        assertTrue(settingsFullWidthPage("Terminal"))
        assertTrue("Bots keep the full-width page they had", settingsFullWidthPage("Bots"))
        assertFalse(settingsFullWidthPage("Connection"))
        assertFalse("Unfolded upright gives Terminal the full width", settingsUsesWideSplit(724f, "Terminal"))
        assertFalse("Unfolded sideways gives Terminal the full width", settingsUsesWideSplit(784f, "Terminal"))
        assertTrue("Other settings keep the split at unfolded width", settingsUsesWideSplit(724f, "Connection"))
        assertFalse(settingsUsesWideSplit(360f, "Connection"))
    }
    private fun summary(route: String, state: SettingsSnapshot) = settingsSummary(route, state).map { it.text }.joinToString(" · ")
    @Test fun summariesReflectOnlyKnownState() {
        val unknown = SettingsSnapshot()
        for (route in settingsSearchRoutes - "Connection") assertEquals("$route must not invent a value", "", summary(route, unknown))
        assertEquals("Connection needs attention", summary("Connection", unknown))
        val known = SettingsSnapshot(
            connected = true, profile = "work", sendKey = "ctrl_enter", formatMessages = false, showThinking = true,
            theme = "dark", colorStyle = "graphite",
            installedVersion = "0.4.14", voiceProviderId = "gemini", voiceKeySaved = true, autoFollow = true, animateBackground = false,
            keepConnectedEnabled = true, hardwareKeyboard = true,
        )
        assertEquals("Connected · work", summary("Connection", known))
        assertEquals("Connection needs attention · work", summary("Connection", known.copy(connected = false)))
        assertEquals("work", summary("Profiles", known))
        // Two facts at most, so a hub row stays on one line.
        assertEquals("Enter adds a line · Thinking shown", summary("Chat", known))
        assertEquals("Dark · Graphite", summary("Appearance", known))
        assertEquals("System · Beacon",summary("Appearance", SettingsSnapshot(theme = "system", colorStyle = "default")))
        assertEquals("0.4.14", summary("App updates", known))
        assertEquals("Nova · coder", summary("Assistant", known.copy(assistantName = "Nova", assistantProfile = "coder")))
        assertEquals("Version · 0.4.14", summary("About & licenses", known))
        assertEquals("Version · 0.4.14", summary("About & licenses", known.copy(updateName = "0.4.15")))
        assertEquals("Update available · 0.4.15", summary("App updates", known.copy(updateName = "0.4.15")))
        assertEquals("Update ready to install · 0.4.15", summary("App updates", known.copy(updateName = "0.4.15", updateReady = true)))
        assertEquals("Gemini Live · Key saved", summary("Voice & calls", known))
        assertEquals("Keep connected is on", summary("Notifications & Keep connected", known))
        assertEquals("Keep connected is off", summary("Notifications & Keep connected", known.copy(keepConnectedEnabled = false)))
        assertEquals("Graphite", summary("Appearance", SettingsSnapshot(theme = "sepia", colorStyle = "graphite")))
        assertEquals("Enter sends", summary("Chat", SettingsSnapshot(sendKey = "enter", hardwareKeyboard = true)))
        assertEquals("", summary("Chat", SettingsSnapshot(sendKey = "shift_enter", hardwareKeyboard = true)))
        for ((stored, label) in mapOf("enter" to "Enter sends", "ctrl_enter" to "Enter adds a line", "ctrl+enter" to "Enter adds a line", "shift+enter" to "Enter adds a line")) assertEquals(label, summary("Chat", SettingsSnapshot(sendKey = stored, hardwareKeyboard = true)))
        for (stored in listOf("", "shift_enter", "alt+enter", "Enter ")) assertNull("$stored is not a composer shortcut", settingsSendKeyLabel(stored))
        for (route in settingsSearchRoutes - setOf("Connection", "Profiles", "Chat", "Appearance", "App updates", "Voice & calls", "Notifications & Keep connected", "Assistant", "About & licenses")) assertTrue("$route has no observable state to summarize", settingsSummary(route, known).isEmpty())
    }
    @Test fun userDataStaysVerbatimWhileFixedWordsTranslate() {
        val parts = settingsSummary("Profiles", SettingsSnapshot(profile = "Settings"))
        assertEquals(listOf(SettingsSummaryPart("Settings", false)), parts)
        assertTrue(settingsSummary("App updates", SettingsSnapshot(installedVersion = "0.4.14")).last().let { !it.translate && it.text == "0.4.14" })
    }
    @Test fun colorStyleTranslatesLikeTheAppearancePicker() {
        // Known skins use the picker's label, which the picker passes through uiText.
        assertEquals(listOf(SettingsSummaryPart("Graphite", true)), settingsSummary("Appearance", SettingsSnapshot(colorStyle = "graphite")))
        assertEquals(listOf(SettingsSummaryPart("Beacon", true)), settingsSummary("Appearance", SettingsSnapshot(colorStyle = "default")))
        assertEquals(listOf(SettingsSummaryPart("Neon Soft", true)), settingsSummary("Appearance", SettingsSnapshot(colorStyle = "neon-soft")))
        // An unknown stored key is shown as recorded, like the picker, and is not translated.
        assertEquals(listOf(SettingsSummaryPart("custom-skin", false)), settingsSummary("Appearance", SettingsSnapshot(colorStyle = "custom-skin")))
        for (skin in NativeSkins) assertEquals(skinLabels.getValue(skin), settingsSummary("Appearance", SettingsSnapshot(colorStyle = skin)).single().text)
    }
    private val base = SettingsSnapshot(connected = true, profile = "work", theme = "dark", hardwareKeyboard = true)
    /** Review R25 Should 3: a soft keyboard's Enter always adds a line (the composer sends only on a key event), so without a keyboard the hub says nothing about Enter. */
    @Test fun withoutAHardwareKeyboardTheHubSaysNothingAboutEnter() {
        val touch = base.copy(hardwareKeyboard = false)
        for (stored in listOf("enter", "ctrl_enter", "shift+enter")) assertEquals(stored, "", summary("Chat", touch.withLoaded(json("send_key" to stored))))
        assertEquals("Thinking shown", summary("Chat", touch.withLoaded(json("send_key" to "enter", "show_thinking" to true))))
        assertEquals("Thinking hidden", summary("Settings", touch.withLoaded(json("send_key" to "ctrl_enter", "show_thinking" to false))))
        assertEquals("Enter sends · Thinking shown", summary("Chat", base.withLoaded(json("send_key" to "enter", "show_thinking" to true))))
        assertFalse("Unknown is no keyboard", SettingsSnapshot().hardwareKeyboard)
    }
    @Test fun absentFailedOrLoadingRecordsLeaveEverySummaryUnknown() {
        // Each chat record carries non-default values; absent, failed and loading records still leave it unknown.
        fun chat() = json("send_key" to "ctrl_enter", "render_user_markdown" to false, "show_thinking" to true)
        val records = listOf<JSONObject?>(
            null,
            chat().put("_error", "Reconnect to refresh this page."),
            chat().put("_loading", true),
        )
        // The same values without the error/loading marker do produce summaries.
        assertEquals("Enter adds a line · Thinking shown", summary("Chat", base.withLoaded(chat())))
        assertEquals("Grok · Add key", summary("Voice & calls", base.copy(voiceProviderId = "grok", voiceKeySaved = false)))
        for (record in records) {
            val state = base.withLoaded(record)
            assertEquals("Chat must keep its description for $record", "", summary("Chat", state))
            assertEquals("Voice & calls must keep its description for $record", "", summary("Voice & calls", state))
            assertEquals("Nothing may be filled in for $record", base, state)
        }
    }
    @Test fun missingKeysAreNeverDefaulted() {
        val onlySendKey = base.withLoaded(json("send_key" to "ctrl_enter"))
        assertEquals("Enter adds a line", summary("Chat", onlySendKey))
        assertNull(onlySendKey.formatMessages)
        assertNull(onlySendKey.showThinking)
        assertNull(onlySendKey.autoFollow)
        assertNull(onlySendKey.animateBackground)
        assertEquals("A loaded but empty record claims nothing", "", summary("Chat", base.withLoaded(JSONObject())))
        assertEquals("Enter sends", summary("Chat", base.withLoaded(json("send_key" to "enter", "render_user_markdown" to "false", "show_thinking" to JSONObject.NULL, "auto_scroll_follow" to "false", "animate_background" to JSONObject.NULL))))
        assertEquals("Enter sends · Thinking shown", summary("Chat", base.withLoaded(json("send_key" to "enter", "render_user_markdown" to false, "show_thinking" to true, "auto_scroll_follow" to false, "animate_background" to true))))
    }
    @Test fun voiceSummaryNeedsKnownPhoneProviderAndKeyState() {
        assertEquals("Gemini Live · Key saved", summary("Voice & calls", base.copy(voiceProviderId = "gemini", voiceKeySaved = true)))
        assertEquals("Grok · Add key", summary("Voice & calls", base.copy(voiceProviderId = "grok", voiceKeySaved = false)))
        assertEquals("OpenAI Realtime · Key saved", summary("Voice & calls", base.copy(voiceProviderId = "openai", voiceKeySaved = true)))
        assertEquals("", summary("Voice & calls", base.copy(voiceProviderId = "gemini")))
        assertEquals("", summary("Voice & calls", base.copy(voiceProviderId = "unknown", voiceKeySaved = true)))
    }
    @Test fun overviewNeverAdvertisesRelayOnlyOrRemovedControls() {
        val forbidden = Regex("read.?aloud|insecure|http toggle|interrupt|plugin|relay", RegexOption.IGNORE_CASE)
        val known = SettingsSnapshot(connected = true, profile = "work", sendKey = "enter", formatMessages = true, showThinking = true, theme = "light", colorStyle = "default", installedVersion = "0.4.14", voiceProviderId = "gemini", voiceKeySaved = true)
        for (route in settingsSearchRoutes) {
            val visible = "${settingsLabel(route)} ${settingsDescriptions[route].orEmpty()} ${summary(route, known)}"
            assertFalse("$route advertises unsupported capability: $visible", forbidden.containsMatchIn(visible))
        }
    }
    @Test fun skillInstructionsHideEmptyAndWhitespaceDelimitedFrontmatter() {
        for (source in listOf("---\n---\nBody", "---\nname: test\n--- \t\nBody", "\uFEFF---\r\nname: test\r\n---\r\nBody")) {
            assertEquals("Body", skillInstructionBody(source))
        }
        assertEquals("---\nUnclosed", skillInstructionBody("---\nUnclosed"))
    }
    @Test fun ownCommandDescriptionsKeepFlagsAndArgumentsThatArePartOfProse() {
        val prose = listOf("Use --dry-run to preview the draft", "Save [draft] (optional note), then use --force only if the draft is stale",
            "Show usage: <budget> remains optional")
        val descriptions = prose + listOf("Save the draft [name] | <file>, --force", "Save the draft (usage: /plugin:draft [name])")
        val commands = descriptions.mapIndexed { index, text -> json("name" to "draft-$index", "description" to text, "own" to true) }
        assertEquals(prose + listOf("Save the draft", "Save the draft"), settingsSearchEntries(emptyList(), emptyList(), commands).map { it.detail })
    }

    @Test fun cachedSkillsModelsAndCommandsBecomeSearchResults() {
        val skills = listOf(dev.hermes.android.data.NativeSkill("sample-skill", "Useful skill", "test", true, "synthetic"))
        val models = listOf(org.json.JSONObject().put("models", org.json.JSONArray().put(org.json.JSONObject().put("id", "sample-model").put("label", "Sample model"))))
        val commands = listOf(org.json.JSONObject().put("name", "/sample-command").put("description", "Sample command"))
        val entries = settingsSearchEntries(skills, models, commands)
        assertEquals(listOf("skill:sample-skill", "Providers & models", "Commands"), entries.map { it.route })
        assertTrue(settingsValueMatches(entries[1].label, entries[1].detail, "", "sample model"))
        assertFalse(settingsValueMatches(entries[0].label, entries[0].detail, "", "missing"))
    }

    @Test fun chatTogglesUseTheChatPageDefaultsWhenKeysAreMissing() {
        val toggles = settingsToggles(json("render_user_markdown" to false, "send_key" to "enter"))
        assertEquals(listOf("render_user_markdown", "show_thinking", "auto_scroll_follow", "animate_background"), toggles.map { it.key })
        assertEquals(listOf(false, true, true, false), toggles.map { it.checked })
        assertTrue(toggles.last().inverted)
    }
}
