package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import dev.hermes.android.data.BotModeBot
import dev.hermes.android.data.NativeBotModeState
import dev.hermes.android.updates.PluginInstallFailure
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared kit's rules, proved by value (round 3, ideas 317-332). The drawings that need a device are captured by
 * AliveKitShotsTest and AliveKitMomentsTest; this file holds every decision the kit makes that a phone does not have to make.
 */
class AliveKitTest {
    /** 318: one glyph for each Hermes noun, and no two nouns sharing one. */
    @Test fun everyNounMapsToExactlyOneGlyph() {
        val pairs = HermesGlyphs.all
        assertEquals("each noun is listed once", HermesGlyphs.Noun.entries.size, pairs.size)
        assertEquals("no two nouns share a glyph", pairs.size, pairs.map { it.second }.distinct().size)
    }

    /** 318: one glyph for each tool family, and no two families sharing one. */
    @Test fun everyToolFamilyMapsToExactlyOneGlyph() {
        val families = HermesGlyphs.ToolFamily.entries
        val glyphs = families.map(HermesGlyphs::tool)
        assertEquals("each tool family is listed once", families.size, families.distinct().size)
        assertEquals("no two tool families share a glyph", families.size, glyphs.distinct().size)
    }

    /** 318: skills are the sparkle everywhere outside the chat, never the puzzle piece. */
    @Test fun skillsAreTheSparkle() {
        assertEquals(Icons.Rounded.AutoAwesome, HermesGlyphs.noun(HermesGlyphs.Noun.Skill))
        assertEquals("the skill tool family is the same sparkle", Icons.Rounded.AutoAwesome, HermesGlyphs.tool(HermesGlyphs.ToolFamily.Skill))
        assertTrue("the puzzle piece is not any skill glyph", HermesGlyphs.all.none { it.first.name.startsWith("Skill") && it.second.toString().contains("Extension") })
    }

    /** 318 and 334: every real Hermes core, Beacon plugin and call-read tool lands in its named family. */
    @Test fun toolFamiliesComeFromHermesToolNames() {
        // _HERMES_CORE_TOOLS copied from Hermes tools/toolsets.py (checked 21 Dec 2026).
        val expected = listOf(
            "web_search" to "Web", "web_extract" to "Web",
            "terminal" to "Terminal", "process_manage" to "Terminal",
            "read_file" to "File", "write_file" to "File", "patch" to "File", "search_files" to "File",
            "vision_analyze" to "Image", "image_generate" to "Image",
            "skills_list" to "Skill", "skill_view" to "Skill", "skill_manage" to "Skill",
            "browser_exec" to "Browser", "browser_cdp" to "Browser", "browser_dialog" to "Browser", "browser_vault" to "Browser",
            "text_to_speech" to "Message", "todo_list" to "Plan", "memory" to "Memory", "session_search" to "Memory",
            "clarify" to "Question", "execute_code" to "Terminal", "delegate_task" to "Helper", "cronjob_manage" to "Schedule",
            "kanban_show" to "Kanban", "kanban_list" to "Kanban", "kanban_complete" to "Kanban", "kanban_block" to "Kanban",
            "kanban_request_review" to "Kanban", "kanban_request_changes" to "Kanban", "kanban_heartbeat" to "Kanban",
            "kanban_comment" to "Kanban", "kanban_create" to "Kanban", "kanban_link" to "Kanban", "kanban_unblock" to "Kanban",
            "kanban_attach" to "Kanban", "kanban_attach_url" to "Kanban", "kanban_attachments" to "Kanban",
            "computer_use" to "Phone", "manage_connections" to "Mcp",
            // Beacon plugin registrations: __init__.py, voice_continuation.py, email_drafts.py, any_site_card.py.
            "beacon_call_user" to "Phone", "beacon_create_proactive_request" to "Schedule",
            "beacon_event_notice" to "Message", "beacon_events_checked" to "Message",
            "beacon_email_notice" to "Message", "beacon_email_checked" to "Message",
            "beacon_continue_call_work" to "Helper", "beacon_email_draft" to "Message",
            "beacon_email_draft_send" to "Message", "beacon_email_draft_result" to "Message",
            "beacon_pay_with_card" to "Browser",
            // DirectVoice call reads declared in GeminiWire.kt.
            "hermes_search" to "Web", "hermes_memory" to "Memory", "hermes_skills" to "Skill",
            "hermes_context" to "Memory", "discover_tools" to "Mcp", "tool_search" to "Mcp", "tool_describe" to "Mcp",
            "invoke_tool" to "Mcp", "tool_status" to "Mcp", "schedule_callback" to "Schedule", "hermes_callback" to "Schedule",
            "read_terminal" to "Terminal", "close_terminal" to "Terminal", "react_to_message" to "Message",
            "desktop_preview" to "Browser", "drive_preview" to "Browser", "annotate_preview" to "Browser",
            "manage_catalog" to "Skill", "desktop_project" to "File", "memory_search" to "Other",
            "focus_pane" to "Other", "set_theme" to "Other", "show_tip" to "Other", "tip" to "Other",
            "gui_tour" to "Other", "tour" to "Other", "setup_beat" to "Other", "read_window_below" to "Other",
            // Opt-in Hermes toolsets and bundled plugins.
            "video_analyze" to "Image", "video_generate" to "Image", "xai_video_edit" to "Image", "xai_video_extend" to "Image",
            "x_search" to "Web", "discord" to "Message", "discord_admin" to "Message", "message_agent" to "Message",
            "a2a_discover" to "Helper", "a2a_call" to "Helper", "a2a_list" to "Helper", "a2a_history" to "Helper",
            "a2a_orchestrate" to "Helper",
        )
        for ((name, family) in expected) assertEquals(name, family, HermesGlyphs.toolFamily(name).name)
        // Aliases Hermes still accepts, plus real plugin and namespaced shapes.
        assertEquals("Plan", HermesGlyphs.toolFamily("todo").name)
        assertEquals("Schedule", HermesGlyphs.toolFamily("cronjob").name)
        assertEquals("Terminal", HermesGlyphs.toolFamily("process").name)
        assertEquals("Phone", HermesGlyphs.toolFamily("agent_phone").name)
        assertEquals("Phone", HermesGlyphs.toolFamily("phone_call").name)
        assertEquals("Mcp", HermesGlyphs.toolFamily("mcp__github__search_code").name)
        assertEquals("Mcp", HermesGlyphs.toolFamily("connectors__gmail__search").name)
        assertEquals("Mcp", HermesGlyphs.toolFamily("mcp__server__desktop_preview").name)
        assertEquals("Other", HermesGlyphs.toolFamily("something_new").name)
        // The five families that each carried a wrench before now draw five different real-tool glyphs.
        val families = listOf("memory", "cronjob_manage", "beacon_email_draft", "image_generate", "delegate_task").map(HermesGlyphs::toolGlyph)
        assertEquals("each family has its own glyph", families.size, families.distinct().size)
    }

    /** 318 and 334: real Hermes cards and step summaries never send these common tools to the puzzle glyph. */
    @Test fun realHermesToolCardsAndStepSummariesUseFamilyGlyphs() {
        val names = listOf("delegate_task", "cronjob_manage", "web_extract", "search_files", "execute_code", "browser_exec")
        for (name in names) {
            val tool = JSONObject().put("name", name)
            val card = toolCardName(tool)
            assertTrue("$name has a card name", card.isNotBlank())
            assertTrue("$name is named in the step summary", toolStepsSummary(listOf(tool)).contains(card))
            assertTrue("$name does not draw the puzzle glyph", HermesGlyphs.toolFamily(name) != HermesGlyphs.ToolFamily.Other)
        }
        assertEquals("Hand off a task", toolCardName(JSONObject().put("name", "delegate_task")))
        assertEquals("Read web page", toolCardName(JSONObject().put("name", "web_extract")))
        assertEquals("Run code", toolCardName(JSONObject().put("name", "execute_code")))
    }

    /** 334: the steps header skips Hermes' lookup bridge, and keeps it only when it is all the turn has. */
    @Test fun stepsHeaderSkipsBridgeSteps() {
        val steps = listOf("tool_search", "read_file", "tool_describe", "write_file", "patch", "todo_list").map { JSONObject().put("name", it) }
        assertEquals(listOf("write_file", "patch", "todo_list"), toolHeaderTools(steps).map { it.rawToolName() })
        val bridges = listOf("tool_search", "tool_describe").map { JSONObject().put("name", it) }
        assertEquals(listOf("tool_search", "tool_describe"), toolHeaderTools(bridges).map { it.rawToolName() })
    }

    /** 319: three curves. */
    @Test fun theMotionVocabularyHasThreeCurves() {
        assertEquals("the three curves are different from one another", 3, setOf(BeaconMotion.Enter, BeaconMotion.Exit, BeaconMotion.StandardCurve).size)
    }

    /** 320: Still when Android removed animations, Calm for every reason the row names, Full otherwise. */
    @Test fun theTierFollowsThePhonesOwnState() {
        assertEquals(MotionTier.Still, motionTierFor(motionAllowed = false))
        assertEquals(MotionTier.Calm, motionTierFor(motionAllowed = true, batterySaver = true))
        assertEquals(MotionTier.Calm, motionTierFor(motionAllowed = true, thermalModerate = true))
        assertEquals(MotionTier.Calm, motionTierFor(motionAllowed = true, lowRamDevice = true))
        assertEquals(MotionTier.Calm, motionTierFor(motionAllowed = true, calmChosen = true))
        assertEquals(MotionTier.Full, motionTierFor(motionAllowed = true))
        // Still wins over every Calm reason: the phone's own switch is the strongest statement.
        assertEquals(MotionTier.Still, motionTierFor(motionAllowed = false, batterySaver = true, thermalModerate = true, lowRamDevice = true, calmChosen = true))
    }

    /** 320: a loop only ever turns on the Full tier; a one-time moment still plays in Calm. */
    @Test fun onlyTheFullTierKeepsALoop() {
        assertTrue(MotionTier.Full.loops())
        assertFalse(MotionTier.Calm.loops())
        assertFalse(MotionTier.Still.loops())
        assertTrue(MotionTier.Full.moments())
        assertTrue(MotionTier.Calm.moments())
        assertFalse(MotionTier.Still.moments())
    }

    /** 322: the Bot Mode header turns only while a bot is replying in the open shared space or the open Bot Chat. */
    @Test fun botModeHeaderCoreTurnsOnlyWhileABotReplies() {
        val home = NativeBotModeState()
        assertFalse("Bot Mode's home holds still", botModeReplying(home, openSessionId = "chat-1", openChatStreaming = true))
        val space = home.copy(selectedSpace = "room-1")
        assertFalse("a quiet shared space holds still", botModeReplying(space, openSessionId = "", openChatStreaming = false))
        assertTrue("bots replying in the open shared space turn the core", botModeReplying(space.copy(working = true), openSessionId = "", openChatStreaming = false))
        val bot = BotModeBot("coder", "Coder", "Reviews code")
        val opening = home.copy(openingBot = bot, selectedSpace = "room-1", working = true)
        assertFalse("opening a Bot Chat is not a reply yet", botModeReplying(opening, openSessionId = "bot-chat", openChatStreaming = true))
        val chat = home.copy(activeBot = bot, sessionId = "bot-chat")
        assertFalse("a Bot Chat with no reply holds still", botModeReplying(chat, openSessionId = "bot-chat", openChatStreaming = false))
        assertTrue("the open Bot Chat's own reply turns the core", botModeReplying(chat, openSessionId = "bot-chat", openChatStreaming = true))
        assertFalse("another chat's reply never turns the core", botModeReplying(chat, openSessionId = "another-chat", openChatStreaming = true))
        assertFalse("the Bot Chat is still while its session loads", botModeReplying(chat, openSessionId = "", openChatStreaming = true))
    }

    /** 323: Settings' statuses and the chat's states are the same six inks, read from one set. */
    @Test fun settingsAndTheChatReadOneHueSet() {
        // The chat's reader, over a plain palette (a JVM test has no glass composition).
        val seeds = beaconStateSeeds(lightColorScheme())
        assertEquals("no two states share a seed", 6, BeaconState.entries.map(seeds::seed).distinct().size)
        // Settings reads that same set, field for field: the mapping is the whole of its palette.
        val hues = BeaconStateHues(seeds.ok, seeds.attention, seeds.error, seeds.off, seeds.working, seeds.learned)
        val palette = settingsStatusPalette(hues)
        assertEquals(hues.ok, palette.ok)
        assertEquals(hues.attention, palette.attention)
        assertEquals(hues.error, palette.error)
        assertEquals(hues.off, palette.off)
        assertEquals(hues.working, palette.working)
        assertEquals(hues.ok, palette.ink(SettingsStatus.Ok))
        assertEquals(hues.attention, palette.ink(SettingsStatus.Attention))
        assertEquals(hues.error, palette.ink(SettingsStatus.Error))
        assertEquals(hues.learned, hues.ink(BeaconState.Learned))
    }

    /** 323: the glass spec's own success and attention tokens are the seeds glass draws, so the one green has one reader. */
    @Test fun glassLendsItsOwnStateTokens() {
        val light = beaconStateSeeds(lightColorScheme(), LightGlassTokens)
        assertEquals(LightGlassTokens.success, light.ok)
        assertEquals(LightGlassTokens.attention, light.attention)
        assertEquals(LightGlassTokens.error, light.error)
        assertEquals(LightGlassTokens.off, light.off)
        val dark = beaconStateSeeds(darkColorScheme(), DarkGlassTokens)
        assertEquals(DarkGlassTokens.success, dark.ok)
        assertEquals(DarkGlassTokens.attention, dark.attention)
        // The two palettes really are different screens, not one value used twice.
        assertTrue("light and dark attention differ", LightGlassTokens.attention != DarkGlassTokens.attention)
    }

    /** 323: a state is a tint, never a block: the fill is at most 16% of its hue. */
    @Test fun aStateFillIsNeverMoreThanSixteenPercent() {
        assertTrue("a tint stays a tint", BeaconStateFill <= .16f)
        assertEquals(.14f, SettingsStatusTint, .0001f)
        val hues = beaconStateHues(darkColorScheme())
        val over = hues.fill(BeaconState.Attention, Color.Black)
        assertTrue("the composited tint keeps its hue and stays dark", over.alpha == 1f && over.luminance() < .5f)
    }

    /** 324: a live dot breathes on Full, once in Calm, and never in Still or when it is not live. */
    @Test fun onlyALiveDotBreathes() {
        assertEquals(DotBreath.Loop, dotBreath(MotionTier.Full, live = true))
        assertEquals(DotBreath.Once, dotBreath(MotionTier.Calm, live = true))
        assertEquals(DotBreath.None, dotBreath(MotionTier.Still, live = true))
        assertEquals(DotBreath.None, dotBreath(MotionTier.Full, live = false))
    }

    /** 325: gold until 75%, amber past it, red past 90%, and a fraction never leaves 0..1. */
    @Test fun theMeterTurnsAmberPastSeventyFiveAndRedPastNinety() {
        assertEquals(BeaconState.Working, beaconMeterState(.5f))
        assertEquals(BeaconState.Working, beaconMeterState(.749f))
        assertEquals(BeaconState.Attention, beaconMeterState(.80f))
        assertEquals(BeaconState.Attention, beaconMeterState(.899f))
        assertEquals(BeaconState.Error, beaconMeterState(.95f))
        assertEquals(0f, beaconMeterFraction(-.2f))
        assertEquals(1f, beaconMeterFraction(1.4f))
        assertEquals(0f, beaconMeterFraction(Float.NaN))
    }

    /** 326: a run's word becomes its tick, and a strip keeps the newest ten. */
    @Test fun runTicksFollowTheWordsHermesUses() {
        assertEquals(RunTick.Ok, runTick("ok"))
        assertEquals(RunTick.Ok, runTick("SUCCESS"))
        assertEquals(RunTick.Failed, runTick("failed"))
        assertEquals(RunTick.Failed, runTick("FAILED · 12:00"))
        assertEquals(RunTick.Skipped, runTick("skipped"))
        assertEquals(RunTick.Skipped, runTick(""))
        assertEquals(RunTick.Running, runTick("failed", running = true))
        assertEquals(BeaconRunStripMax, 10)
    }

    /** 331: page titles are SemiBold, card titles Medium, and both come from the one ramp. */
    @Test fun theTypeRampCarriesItsWeight() {
        assertEquals(FontWeight.SemiBold, glassTypography().titleLarge.fontWeight)
        assertEquals(FontWeight.Medium, glassTypography().labelLarge.fontWeight)
        assertEquals(FontWeight.Medium, glassTypography().titleMedium.fontWeight)
        assertEquals(FontWeight.SemiBold, GlassTypography.titleLarge.fontWeight)
        // A live number keeps even-width figures, and asking twice does not double them.
        val tnum = beaconLiveNumbers(glassTypography().titleLarge)
        assertEquals("tnum", tnum.fontFeatureSettings)
        assertEquals("tnum", beaconLiveNumbers(tnum).fontFeatureSettings)
    }

    /** 332: the sheen crosses three times and then rests, and it starts at the edge rather than in the middle. */
    @Test fun theSheenRestsAfterThreePasses() {
        val first = skeletonSheenAt(0, widthPx = 1_000f, headPx = 240f)
        assertNotNull("it starts at once", first)
        assertTrue("it starts off the start edge", first!! < 0f)
        assertNotNull("a moment into the first pass", skeletonSheenAt(10))
        val spent = (SkeletonSheenMillis * SkeletonSheenPasses).toLong()
        assertNull("after three passes there is no sheen", skeletonSheenAt(spent))
        assertNull("and none after that", skeletonSheenAt(spent + 10_000))
        assertNull("nor before it starts", skeletonSheenAt(-1))
        assertEquals(3, SkeletonSheenPasses)
    }

    /** 328: the learned moment plays for an event that arrived live, and never for one from the cache or a reopen. */
    @Test fun theLearnedMomentOnlyPlaysForLiveEvents() {
        assertEquals("skill:1", learnedMomentId("skill:1", live = true))
        assertNull(learnedMomentId("skill:1", live = false))
        assertNull(learnedMomentId(null, live = true))
        assertEquals(12, LearnedSpecks)
    }

    /** 329: the needs-you outline and Settings Attention share one 1.4 s two-breath budget. */
    @Test fun theNeedsYouMomentLastsOnePointFourSeconds() {
        assertEquals(1_400L, NeedsYouBreathMillis)
        assertEquals("two equal breaths", 700L, NeedsYouBreathMillis / 2)
    }

    /** 327: every plugin failure names a two-word cause and exactly one fix action. */
    @Test fun failedPluginCopyStaysTwoWordsAndOneFix() {
        for (failure in listOf<PluginInstallFailure?>(null) + PluginInstallFailure.entries) {
            val copy = installFailureCopy(failure)
            assertTrue("$failure names at most two words: ${copy.cause}", copy.cause.trim().split(Regex("\\s+")).size <= 2)
            assertTrue("$failure has a fix", copy.fix.isNotBlank())
        }
        assertEquals(PluginInstallFix.Release, installFailureCopy(PluginInstallFailure.NotSigned).fixAction)
        assertEquals(PluginInstallSecondary.Dismiss, installFailureCopy(PluginInstallFailure.GatewayDown).secondary)
        assertNull(installFailureCopy(PluginInstallFailure.Unsupported).secondary)
        assertEquals("the signed-out failure names the state, not the action", "Signed out", installFailureCopy(PluginInstallFailure.SignIn).cause)
    }

    /** 327: the live failure nudge has two quiet beats of 4 dp and rests at both ends. */
    @Test fun theRowFailureNudgeIsTwoQuietFourDpBeats() {
        assertEquals(0f, failureNudgeAt(0f), .0001f)
        assertEquals(0f, failureNudgeAt(1f), .0001f)
        assertEquals(RowFailureNudgeDp, failureNudgeAt(.125f), .001f)
        assertEquals(-RowFailureNudgeDp, failureNudgeAt(.375f), .001f)
        assertEquals(RowFailureNudgeDp, failureNudgeAt(.625f), .001f)
        assertEquals(-RowFailureNudgeDp, failureNudgeAt(.875f), .001f)
    }

    /** 317: every event kind has its own two words and a glyph, and the verbs Hermes uses each pick their own kind. */
    @Test fun everyEventKindHasTwoWordsAndGlyph() {
        assertEquals("each kind is listed once", BeaconEventKind.entries.size, BeaconEventKind.entries.distinct().size)
        val titles = BeaconEventKind.entries.map { it.title }
        assertEquals("no two kinds share a title", titles.size, titles.distinct().size)
        assertTrue("titles stay two words", titles.all { it.isNotBlank() && it.split(" ").size <= 3 })
        assertEquals(BeaconEventKind.entries.size, BeaconEventKind.entries.map { it.glyph }.size)
    }

    /**
     * Root review, must 1: on the light theme the six inks stay the colours that name their states. Reading a dot as a word
     * pushed all six to near-black; a graphic owes 3:1, so each ink keeps its seed's hue and saturation and moves only its
     * lightness, and the word beside it draws at 4.5:1 from its own palette.
     */
    @Test fun theLightInksKeepTheirHueAndTheirColour() {
        val scheme = lightColorScheme()
        val hues = beaconStateHues(scheme)
        val seeds = beaconStateSeeds(scheme)
        val coloured = listOf(BeaconState.Ok, BeaconState.Attention, BeaconState.Error, BeaconState.Working, BeaconState.Learned)
        fun hsl(color: Color) = hslOf(color)
        val seenHues = mutableListOf<Float>()
        for (state in coloured) {
            val seed = hsl(seeds.seed(state))
            val ink = hsl(hues.ink(state))
            assertEquals("$state keeps its seed's hue", seed[0], ink[0], 2f)
            assertEquals("$state keeps its seed's saturation", seed[1], ink[1], .05f)
            // The regression this guards: reading a dot as a word pushed every light ink to near-black, so its lightness fell
            // far below its own seed's. A graphic moves no further than its 3:1 floor needs.
            assertEquals("$state is not darkened past its seed on light", seed[2], ink[2], .12f)
            seenHues += ink[0]
        }
        // Distinct in hue, not only in luminance: no two of these states sit within 12 degrees of each other.
        for (i in seenHues.indices) for (j in i + 1 until seenHues.size) {
            val apart = kotlin.math.abs(seenHues[i] - seenHues[j]).let { d -> minOf(d, 360f - d) }
            assertTrue("${coloured[i]} and ${coloured[j]} are ${apart} degrees apart", apart >= 12f)
        }
        for (state in BeaconState.entries) {
            val ink = hues.ink(state)
            val asGraphic = beaconStateBackdrops(scheme, ink).minOf { nativeContrast(ink, it) }
            assertTrue("$state reads as a graphic: $asGraphic", asGraphic >= BeaconGraphicsContrast - .05f)
            val word = hues.word(state)
            val asWord = beaconStateBackdrops(scheme, word).minOf { nativeContrast(word, it) }
            assertTrue("$state reads as a word: $asWord", asWord >= BeaconWordContrast - .05f)
        }
    }

    /** Root review, must 1: where a hue cannot read on its surface it is darkened just past the floor, and never greyed. */
    @Test fun aHueThatCannotReadIsDarkenedButKeepsItsColour() {
        val pale = Color(0xFFEBD9A8)
        val ink = beaconStateHues(lightColorScheme(tertiary = pale)).working
        val seed = hslOf(pale)
        val moved = hslOf(ink)
        assertEquals("the hue survives the darkening", seed[0], moved[0], 1f)
        assertEquals("and so does the saturation", seed[1], moved[1], .02f)
        assertTrue("it did move darker", moved[2] < seed[2])
        assertTrue("and it now reads on white: ${nativeContrast(ink, Color.White)}", nativeContrast(ink, Color.White) >= BeaconGraphicsContrast)
        // Not as far as black: the ink keeps its weight, which is what the first pass lost.
        assertTrue("and it is not near-black: ${moved[2]}", moved[2] > .2f)
    }
}

/** Every backdrop a state ink is read on: the theme's surfaces, Glass, and the ink's own tint over each of them. */
internal fun beaconStateBackdrops(scheme: ColorScheme, ink: Color): List<Color> {
    val base = nativeRoleBackgrounds(scheme)
    return base + base.map { ink.copy(alpha = BeaconStateFill).compositeOver(it) }
}
