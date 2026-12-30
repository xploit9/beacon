package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The kit's source rules (round 3, ideas 319, 321, 322, 323 and 331), read from the files themselves: the parts that are about
 * which code exists cannot be proved by a value or a capture.
 *
 * Each scan reads a file under `src/main/java/dev/hermes/android`, normalised to LF so a Windows checkout reads the same.
 */
class AliveKitSourceTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "the app module is above this test" }
    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    @Test fun theSearchPreviewAndUnreadStatusHaveSeparateAccessibilityText() {
        val row = source("ui/Components.kt").substringAfter("fun ChatListRow(").substringBefore("fun ChatRow")
        assertTrue(row.contains("stateDescription = stateLabel"))
        assertTrue(row.indexOf("if (highlightQuery.isBlank()) unreadLabel.takeIf { unread }.orEmpty()") in 0 until row.indexOf("val status = when (presence)"))
        assertTrue(row.contains("unreadLabel.takeIf { unread }"))
    }
    @Test fun thePausedCardsVisibleCadenceUsesTheSameStateAsTheRing() {
        val card = source("ui/TasksScreen.kt").substringAfter("val state = scheduleState(job, strip)").substringBefore("val pinnedWords")
        assertTrue(card.contains("val nextText = if (paused) uiText(state)"))
        assertTrue(card.contains("Text(meta, Modifier.weight(1f).testTag("))
    }

    @Test fun cronNameUsesTheHighlightedTitleRatherThanTheUnmarkedSenderPrefix() {
        val row = source("ui/HistorySearchPage.kt").substringAfter("fun MessageHitRow(").substringBefore("fun SavedRow(")
        assertTrue(row.contains("HighlightedMatchText(scheduleName, query"))
    }

    @Test fun theFramedExcerptCanStartDirectlyAtAnOverwideMatch() {
        val view = source("ui/HistorySearchViews.kt").substringAfter("fun HighlightedMatchText(")
        assertTrue(view.contains("highlighted.subSequence(match.start, highlighted.length)"))
    }

    /** The repository root, found by walking up from the module, because Gradle runs this from the app directory. */
    private val repository = requireNotNull(generateSequence(module.absoluteFile) { it.parentFile }.firstOrNull { File(it, "hermes-plugin/beacon").isDirectory }) {
        "the repository is above the app module"
    }

    /** 319: the kit's helpers take every duration and curve from one vocabulary. */
    @Test fun theKitsHelpersInventNoDurationOfTheirOwn() {
        val kit = listOf("ui/BeaconMotion.kt", "ui/WorkingSignal.kt", "ui/StatusDot.kt", "ui/BeaconMoments.kt", "ui/BeaconSkeleton.kt", "ui/BeaconMeter.kt")
        val literal = Regex("""tween\(\s*\d""")
        kit.forEach { path ->
            val text = source(path)
            if (path == "ui/BeaconMotion.kt") return@forEach
            assertFalse("$path names its own duration instead of BeaconMotion's", literal.containsMatchIn(text))
            if (text.contains("tween(")) assertTrue("$path reads its speeds from BeaconMotion", text.contains("BeaconMotion."))
            listOf("FastOutSlowInEasing", "LinearEasing", "CubicBezierEasing(").forEach { curve ->
                assertFalse("$path names its own curve instead of BeaconMotion's", text.contains(curve))
            }
        }
        val motion = source("ui/BeaconMotion.kt")
        listOf(120, 220, 320, 700, 2400).forEach { assertTrue("BeaconMotion names $it", motion.contains("= $it")) }
    }

    /** 319: the four shared helpers live in the kit, their old call sites outside ChatScreen.kt use them, and the files they came from no longer define them. */
    @Test fun theSharedHelpersLiveInTheKit() {
        val motion = source("ui/BeaconMotion.kt")
        listOf("fun Modifier.contentEntry(", "fun glyphSwap(", "fun momentRipple(", "fun Modifier.momentGlow(", "fun Modifier.glyphBlur(").forEach {
            assertTrue("the kit owns $it", motion.contains(it))
        }
        assertFalse("the theme no longer defines contentEntry", source("ui/NativeTheme.kt").contains("fun Modifier.contentEntry("))
        assertFalse("the steer queue no longer defines glyphSwap", source("ui/SteerQueue.kt").contains("fun glyphSwap("))
        // Old call sites outside ChatScreen.kt use the kit helpers rather than copies of their own.
        assertTrue("LiveCallUi uses the kit's contentEntry", source("ui/LiveCallUi.kt").contains("Modifier.contentEntry("))
        assertTrue("SteerQueue uses the kit's glyphSwap", source("ui/SteerQueue.kt").contains("transitionSpec = { glyphSwap(motion) }"))
        assertTrue("AgentPhoneSetup uses the kit's Ripple for its done signal", source("ui/AgentPhoneSetup.kt").contains("momentRipple("))
        assertTrue("Settings uses the kit's Ripple for its OK state", source("ui/SettingsKit.kt").contains("momentRipple("))
    }

    /** 319 and 329: the old Ripple and Pulse take their motion from the kit, and BeaconSignal settles after 1.4 s. */
    @Test fun theOldSignalAndRippleUseTheKitTokens() {
        val signal = source("ui/Components.kt")
        assertFalse("the Attention pulse no longer loops", signal.contains("rememberInfiniteTransition"))
        assertFalse("the Attention pulse no longer repeats forever", signal.contains("infiniteRepeatable"))
        assertTrue("the Attention pulse uses the needs-you budget", signal.contains("NeedsYouBreathMillis"))
        assertTrue("the Attention pulse enters on the kit's curve", signal.contains("BeaconMotion.enter<Float>(breath)"))
        assertTrue("the Attention pulse leaves on the kit's curve", signal.contains("BeaconMotion.exit<Float>(breath)"))
        assertFalse("the pulse invents no duration of its own", signal.contains("tween(2200"))
        assertFalse("the old Ripple mode invents no duration of its own", signal.contains("tween(520"))
        assertFalse("the signal keeps no private ripple animation", signal.contains("ripple.animateTo(1f, tween("))
        val motion = source("ui/BeaconMotion.kt")
        assertTrue("the Ripple helper takes the kit's Moment", motion.contains("ripple.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Moment))"))
        val setup = source("ui/AgentPhoneSetup.kt")
        assertTrue("the phone done signal draws the kit's Ripple", setup.contains("momentRipple(144.dp") && setup.contains("agent-phone-done-signal"))
        assertFalse("the phone done signal no longer asks for the old Ripple mode", setup.contains("BeaconMotionMode.Ripple"))
        val settings = source("ui/SettingsKit.kt")
        assertTrue("Settings draws the kit's Ripple for OK", settings.contains("BeaconMotionMode.Ripple -> momentRipple("))
    }

    /** 329: the needs-you outline is finite and worn by real waiting surfaces; Settings Attention stops after the same 1.4 s. */
    @Test fun needsYouAndSettingsAttentionAreOneShotMoments() {
        val moments = source("ui/BeaconMoments.kt")
        assertTrue("the outline names its 1.4 s budget", moments.contains("const val NeedsYouBreathMillis = 1_400L"))
        assertTrue("the outline is a Modifier helper", moments.contains("fun Modifier.needsYouOutline("))
        assertTrue("the outline enters on the kit's curve", moments.contains("BeaconMotion.enter<Float>((NeedsYouBreathMillis / 4).toInt())"))
        assertTrue("the outline leaves on the kit's curve", moments.contains("BeaconMotion.exit<Float>((NeedsYouBreathMillis / 4).toInt())"))
        val events = source("ui/BeaconEventCard.kt")
        assertEquals(
            "both event variants can wear the waiting outline",
            2,
            Regex("""needsYouOutline\(waiting = (?:outline && )?event\.state == BeaconEventState\.NeedsYou""").findAll(events).count(),
        )
        assertTrue(
            "the event card lets a wrapping surface own the one waiting outline",
            events.contains("animate: Boolean = true, outline: Boolean = true") &&
                events.contains("needsYouOutline(waiting = outline && event.state == BeaconEventState.NeedsYou)"),
        )
        val learned = source("ui/AliveChatRows.kt")
        assertTrue(
            "the Learned card wears the waiting outline only while a row still waits",
            learned.contains("needsYouOutline(waiting = rows.any { it.waiting != null && noteDecision(it.notes.first()).isBlank() }"),
        )
        assertTrue(
            "a learned row borrows the Learned card's outline so the waiting row draws exactly one",
            learned.contains("BeaconEventCard(event, initiallyOpen = change != null && decision.isBlank(), maxWidth = Dp.Infinity, animate = tier.moments(), outline = false)"),
        )
        val signal = source("ui/Components.kt")
        assertFalse("the Attention signal no longer loops", signal.contains("rememberInfiniteTransition"))
        assertFalse("the Attention signal no longer repeats forever", signal.contains("infiniteRepeatable"))
        assertTrue("the Attention signal shares the 1.4 s budget", signal.contains("NeedsYouBreathMillis"))
        assertTrue("the signal settles the glyph when its two pulses finish", signal.contains("onFinished"))
        val settings = source("ui/SettingsKit.kt")
        assertTrue("the Settings hero routes Attention through the one-shot signal", settings.contains("signal = settingsStatusMotion(shown) == BeaconMotionMode.Pulse"))
        assertTrue("the Attention glyph settles back to its static icon", settings.contains("pulseDone = true"))
        val chat = source("ui/ChatScreen.kt")
        assertTrue(
            "the approval card wears the waiting outline while no answer is in flight",
            chat.contains("Glass(Modifier.padding(top = 10.dp).needsYouOutline(waiting = answer == null, corner = 24.dp))"),
        )
        assertTrue(
            "the clarification card wears the waiting outline until its answer is sent",
            chat.contains("Glass(Modifier.needsYouOutline(waiting = sent == null, corner = 24.dp))"),
        )
        assertTrue(
            "the AgentPhone needs-you section wears the waiting outline",
            source("ui/AgentPhoneSettings.kt").contains("SettingsSection(modifier = Modifier.needsYouOutline(waiting = true, corner = 24.dp), testTag = \"agent-phone-needs-you\")"),
        )
        assertTrue(
            "a docked warning tile wears the waiting outline",
            source("ui/ChatNoticeDock.kt").contains("needsYouOutline(waiting = levelState == BeaconEventState.NeedsYou, corner = 14.dp)"),
        )
    }

    /** 327: Done and Failed live in the kit, plugin install and the update sheet use them, and the tool row earns its one-shot moment. */
    @Test fun doneFailedAndRowMomentUseTheKit() {
        val moments = source("ui/BeaconMoments.kt")
        assertTrue("the kit owns BeaconDone", moments.contains("fun BeaconDone("))
        assertTrue("the kit owns BeaconFailed", moments.contains("fun BeaconFailed("))
        assertTrue("the kit owns the live failure nudge", moments.contains("fun Modifier.rowFailureNudge("))
        val rows = source("ui/AliveChatRows.kt")
        assertTrue("the tool row swaps its glyph through the kit", rows.contains("transitionSpec = { glyphSwap("))
        assertTrue("the tool row ripple uses the kit's Moment", rows.contains("BeaconMotion.standard<Float>(BeaconMotion.Moment)"))
        assertTrue("a live failed tool row nudges once", source("ui/ChatScreen.kt").contains(".rowFailureNudge("))
        val components = source("ui/Components.kt")
        assertTrue("plugin install uses BeaconDone", components.contains("BeaconDone("))
        assertTrue("plugin install uses BeaconFailed", components.contains("BeaconFailed("))
        assertTrue("BeaconFailed's fix wears a tonal primary button", moments.contains("FilledTonalButton(onClick = onFix"))
        assertFalse("BeaconFailed's fix is no longer a plain text button", moments.contains("TextButton(onClick = onFix"))
        assertTrue("the post-update sheet uses BeaconDone", source("updates/UpdateScreen.kt").contains("BeaconDone("))
    }

    /** 321 and 322: the kit's own parts draw no stock spinner or indeterminate bar, and the busy core only means work. */
    @Test fun theKitsOwnPartsUseNoStockProgress() {
        val kit = listOf("ui/WorkingSignal.kt", "ui/StatusDot.kt", "ui/BeaconMoments.kt", "ui/BeaconEventCard.kt", "ui/BeaconSkeleton.kt", "ui/BeaconMeter.kt", "ui/BeaconDustMark.kt")
        kit.forEach { path ->
            val text = source(path)
            assertFalse("$path draws a stock circular spinner", text.contains("CircularProgressIndicator"))
            assertFalse("$path draws a stock linear bar", text.contains("LinearProgressIndicator"))
        }
        // The still mark is the only dust the decoration sites draw; the turning core is left to real work.
        assertTrue("the Bot Mode header turns its core only while a bot replies", source("ui/BotModeHeader.kt").contains("if (working) BeaconDustCore(HeaderMarkSize"))
        assertTrue("the Bot Mode header's working state is wired to live bot replies", source("ui/SidebarNavigation.kt").contains("BotModeHeader(working = botModeReplying("))
        assertFalse("the empty Projects page holds still", source("ui/NativeProjects.kt").contains("BeaconDustCore(56.dp)"))
        assertFalse("the missing-plugin picture holds still", source("ui/Components.kt").contains("BeaconDustCore(if (compact)"))
        assertFalse("the phone setup page's private still dust is gone", source("ui/AgentPhoneSetup.kt").contains("private fun StillDust"))
        assertTrue("one public still mark serves them all", source("ui/BeaconDustMark.kt").contains("fun BeaconDustMark("))
    }

    /** 318: skills draw the sparkle on every screen outside the chat, and the Beacon plugin draws Beacon's own mark. */
    @Test fun skillsAndTheBeaconPluginUseTheirOwnGlyphs() {
        val more = source("ui/MoreScreen.kt")
        assertTrue("the drawer and Settings use the sparkle for Skills", more.contains("internal val SkillsIcon = Icons.Rounded.AutoAwesome"))
        assertFalse("the Skills destination no longer draws the puzzle piece", more.contains("Icons.Rounded.Extension"))
        assertTrue("a profile opens Skills with the same glyph", source("ui/NativeBotSettings.kt").contains("icon = SkillsIcon"))
        assertTrue("the catalog maps skills to the one glyph", source("ui/NativeCatalog.kt").contains("\"skills\" -> SkillsIcon"))
        val hub = source("ui/NativeSkillsHub.kt")
        assertFalse("the skills hub no longer draws the puzzle piece", hub.contains("Icons.Rounded.Extension"))
        assertTrue("the skills hub draws the same SkillsIcon on its rows", hub.contains("icon = SkillsIcon"))
        assertFalse("the skills screen no longer draws the puzzle piece", source("ui/NativeSkillsScreen.kt").contains("Icons.Rounded.Extension"))
        val absent = source("ui/PluginHealth.kt").lines().filter { it.contains("plugin-health-absent") }
        assertEquals("both absent Beacon plugin rows are checked", 2, absent.size)
        assertTrue("absent plugin rows draw Beacon's own mark", absent.all { it.contains("mark = { SettingsIconTile { BeaconMark(") })
        assertFalse("neither absent plugin row draws the puzzle piece", absent.any { it.contains("Icons.Rounded.Extension") })
        // Outside ChatScreen.kt the puzzle piece is only the generic plugin card, the unknown-tool fallback and the phone's Autofill row.
        val production = File(module, "src/main/java/dev/hermes/android").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(File(module, "src/main/java/dev/hermes/android")).invariantSeparatorsPath to it.readText().replace("\r\n", "\n") }
            .toList()
        val remaining = production.filter { (path, text) -> path != "ui/ChatScreen.kt" && text.contains("Icons.Rounded.Extension") }.map { it.first }.sorted()
        assertEquals(
            "no skill or Beacon plugin screen keeps the puzzle piece",
            listOf("ui/AgentPhoneSettings.kt", "ui/BeaconEventCard.kt", "ui/HermesGlyphs.kt"),
            remaining,
        )
    }

    /** 323: a state hue is a tint, so no state fill is written above 16%. */
    @Test fun noStateFillIsWrittenAboveSixteenPercent() {
        val hues = source("ui/BeaconHues.kt")
        assertTrue("and the value every pill uses", hues.contains("BeaconStateFill = .14f"))
        // A state ink may only be tinted, so no hue is given a stronger alpha anywhere in the event and moment families.
        val tints = Regex("""(?:hues\.[a-z]+|accent|ink)\.copy\(alpha = \.(\d+)f\)""").findAll(source("ui/BeaconEventCard.kt") + source("ui/BeaconMoments.kt")).map { it.groupValues[1].toInt() }.toList()
        assertTrue("every state tint stays a tint, found $tints", tints.all { it <= 16 })
    }

    /** 323: the glass spec's success token is read, and Settings is not painting a second green. */
    @Test fun theOneGreenHasAReader() {
        assertTrue("the kit reads the glass success token", source("ui/BeaconHues.kt").contains("glass?.success"))
        assertFalse("Settings no longer builds its own palette from raw seeds", source("ui/SettingsKit.kt").contains("0xFF356944"))
        assertFalse("nor its own amber", source("ui/SettingsKit.kt").contains("0xFF8A5A00"))
        assertTrue("it maps the kit's hues instead", source("ui/SettingsKit.kt").contains("settingsStatusPalette(hues: BeaconStateHues)"))
    }

    /** 331: the one ramp is the theme's, with the weights the row asks for. */
    @Test fun theRampIsTheThemesTypography() {
        val ramp = source("ui/GlassType.kt")
        assertTrue("page titles are SemiBold", ramp.contains("titleLarge = base.titleLarge.copy(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold)"))
        assertTrue("card titles are Medium", ramp.contains("labelLarge = base.labelLarge.copy(fontFamily = FontFamily.SansSerif, letterSpacing = 0.sp, fontWeight = FontWeight.Medium)"))
        assertTrue("the glass theme draws the kit's ramp", source("ui/GlassTheme.kt").contains("typography = glassTypography()"))
        assertFalse("and no longer builds one privately", source("ui/GlassTheme.kt").contains("private fun glassTypography()"))
    }

    /** 320: one tier is resolved at the theme root and provided, so a screen never registers a second listener. */
    @Test fun oneTierIsResolvedAtTheThemeRoot() {
        assertTrue("the theme provides the tier", source("ui/NativeTheme.kt").contains("MotionTierProvider(motion)"))
        val tier = source("ui/BeaconMotionTier.kt")
        listOf("isPowerSaveMode", "getCurrentThermalStatus", "isLowRamDevice", "\"animate_background\"").forEach {
            assertTrue("the tier reads $it", tier.contains(it))
        }
        assertTrue("Calm and Still are named", tier.contains("enum class MotionTier { Full, Calm, Still }"))
    }

    /** 324: no dot breathes where the tier forbids it, because the clock is only built for a whole breath. */
    @Test fun aDotOnlyBreathesWhereTheTierAllowsIt() {
        val dot = source("ui/StatusDot.kt")
        assertTrue("the dot asks the tier", dot.contains("dotBreath(tier, live)"))
        assertTrue("a loop is only the Full tier's", dot.contains("BeaconMotion.Breath"))
        assertFalse("no dot turns forever past the tier", dot.contains("rememberBeaconClock("))
    }

    /** 317: the event family is one file with its row and card variants, and the tile is a tint in every state. */
    @Test fun theEventFamilyHasItsVariants() {
        val card = source("ui/BeaconEventCard.kt")
        listOf("fun BeaconEventRow(", "fun BeaconEventCard(").forEach {
            assertTrue("the family has $it", card.contains(it))
        }
        // The state never recolours the tile: the tile's fill is the accent, and the badge carries the state.
        assertTrue("the tile is a tint of the accent", card.contains("accent.copy(alpha = if (MaterialTheme.colorScheme.background.luminance() > .5f) .12f else .09f)"))
        assertTrue("Hermes' sentence is the row's own description", card.contains("contentDescription = spoken"))
    }

    /** 332: one skeleton serves the app, so the three copies are gone. */
    @Test fun oneSkeletonServesEveryPage() {
        assertTrue("the kit owns the skeleton", source("ui/BeaconSkeleton.kt").contains("fun BeaconSkeletonRows("))
        assertTrue("Settings draws the kit's rows", source("ui/SettingsKit.kt").contains("BeaconSkeletonRows(count, modifier.fillMaxWidth(), testTag = \"settings-skeleton\")"))
        assertTrue("the catalog draws them too", source("ui/NativeCatalog.kt").contains("BeaconSkeletonRows(ReasoningSkeletonRows"))
        assertFalse("the catalog's own bars are gone", source("ui/NativeCatalog.kt").contains("bar.copy(alpha = .08f)"))
    }

    /** 317 and the plugin's half: the note carries its details, and the route that lists waiting changes exists. */
    @Test fun thePluginKeepsEachEventsDetails() {
        val plugin = File(repository, "hermes-plugin/beacon")
        val learning = File(plugin, "learning.py").readText().replace("\r\n", "\n")
        val mobile = File(plugin, "mobile.py").readText().replace("\r\n", "\n")
        val api = File(plugin, "dashboard/plugin_api.py").readText().replace("\r\n", "\n")
        val init = File(plugin, "__init__.py").readText().replace("\r\n", "\n")
        assertTrue("a note keeps a detail column", mobile.contains("detail TEXT"))
        assertTrue("the detail is written with the note", mobile.contains("detail"))
        assertTrue("the learning module returns each line with its own details", learning.contains("def notes("))
        assertTrue("the hook stores them", init.contains("learning.notes(") && init.contains("detail=detail"))
        assertTrue("a read-only route lists waiting changes", api.contains("@router.get('/mobile/pending-changes')"))
        assertTrue("and calls Hermes' own list_pending", api.contains("list_pending"))
    }
}
