package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 475 phase 2: the calls area moves chat, call, View chat and a failed call as one scene. */
class CallSceneTest {
    @Test fun theTwoSharingQuestionsAreRegisteredAboveTheTabSwitch() {
        val host = source("BeaconActivity.kt")
        val chat = source("ui/ChatScreen.kt")
        for (question in listOf("permissionCall", "screenToken")) {
            assertFalse("a tab must not own $question", chat.contains(question))
            assertTrue(host.contains(question))
        }
        assertEquals(1, host.split("rememberCallSharing(model)").size - 1)
        assertTrue(host.contains("permissionCall != call.callId"))
        assertTrue(host.contains("screenCall != call.callId"))
    }

    @Test fun aSharingAnswerBelongsOnlyToTheStillActiveCall() {
        val call = dev.hermes.android.voice.CallState(active = true, callId = "one")
        check(call.acceptsSharingAnswer("one"))
        check(!call.acceptsSharingAnswer(""))
        check(!call.acceptsSharingAnswer("two"))
        check(!call.copy(active = false).acceptsSharingAnswer("one"))
    }

    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "the app module is above this test" }
    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")
    private fun section(text: String, start: String, end: String): String {
        val from = text.indexOf(start)
        assertTrue("missing section start: $start", from >= 0)
        val to = text.indexOf(end, from + start.length)
        assertTrue("missing section end: $end", to > from)
        return text.substring(from, to)
    }

    @Test fun theComposerAndFindReserveCallControlsBeforeMeasuring() {
        val chat = source("ui/ChatScreen.kt")
        assertFalse(chat.contains("if (chatStage == ChatStage.CallChat || !(tight"))
        assertTrue(chat.contains("reserveCallDock"))
    }

    @Test fun voiceActivityAnnouncesOnlyCallState() {
        assertTrue(source("ui/VoicePresence.kt").contains("callStatusText(call, withTool = false)"))
    }

    @Test fun theLiveFoldSurvivesLeavingTheChatComposition() {
        assertTrue(source("ui/ChatScreen.kt").contains("vm.closedCallId"))
    }

    @Test fun aFollowingCallTargetsItsRecordEvenWithLaterPosts() {
        val chat = source("ui/ChatScreen.kt")
        val follow = section(chat, "val transcriptHasContent", "// list is a key here too")
        assertTrue(follow.contains("val target = callRowIndex ?:"))
        val latest = section(chat, "if (latestControl) ChatLatestButton(", "onLongClick = { ownMessageRailOpen")
        assertTrue("Latest hands an open call to the follower without scrolling to the last post",
            latest.substringBefore("scope.launch").contains("callRowIndex != null"))
    }

    @Test fun followUsesOneDistinctMeasurementAndOnlyMarksTheLiveItem() {
        val follow = section(source("ui/ChatScreen.kt"), "val transcriptHasContent", "// list is a key here too")
        assertFalse(follow.contains("}.distinctUntilChanged()"))
        assertTrue(follow.contains("tail = tail?.let { TranscriptRowBox(it.offset, it.size) }"))
    }

    @Test fun aNarrowCompactDockKeepsTheActiveStop() {
        val dock = section(source("ui/LiveCallUi.kt"), "val five = small", "internal fun shouldAskCallBubble(")
        assertTrue("the five-slot threshold cannot be the only way to reach Stop", dock.contains("cameraOn") && dock.contains("screenOn"))
    }

    @Test fun aForcedFindHitHasNoIneffectiveToggle() {
        assertTrue(source("ui/CallTranscriptRow.kt").contains("ordered.isEmpty() || searchExpanded"))
    }

    @Test fun theOutcomeDoesNotShareTheNamesLineLimit() {
        val chips = source("ui/CallToolChips.kt")
        assertTrue(chips.contains("Text(template.replace(\"{0}\", name), spoken, style = style)"))
    }

    @Test fun backDismissesTheEndCard() {
        val notice = section(source("ui/LiveCallUi.kt"), "internal fun CallEndNotice(", "internal val CallBackground")
        assertTrue(notice.contains("BackHandler"))
    }

    @Test fun groupedLinesAreNotSortedAgainInTheRowOrRibbon() {
        assertFalse(source("ui/CallTranscriptRow.kt").contains("orderCallTranscriptLines("))
    }

    @Test fun theReturnActionSpansAvatarAndTitle() {
        val chat = source("ui/ChatScreen.kt")
        assertFalse(chat.contains("Box(returnToCall)"))
        assertTrue(chat.contains("then(returnToCall)"))
    }

    @Test fun visibilityChecksDoNotBuildToolLabelsOrRepeatRunningStatuses() {
        val chips = source("ui/CallToolChips.kt")
        assertFalse(chips.contains("ToolRunning"))
        assertFalse(chips.contains("it.chipText(unreachable) != null"))
        assertFalse(source("ui/LiveCallUi.kt").contains("it.chipText(call.hermesUnreachable) != null"))
    }

    @Test fun theChatCallSceneUsesOneSwitchAndDropsTheOldPageSwaps() {
        val chat = source("ui/ChatScreen.kt")
        assertTrue("the call stages are scene states", chat.contains("internal enum class ChatStage { Conversation, Call, CallChat, CallFailure }"))
        val stage = section(chat, "val chatStage = when {", "val idleSphereShown")
        assertTrue("View chat is a scene state of the call", stage.contains("ChatStage.CallChat"))
        assertTrue("two-pane call keeps the shared transcript slot", stage.contains("!callTwoPane"))
        val switch = section(chat, "BeaconSceneSwitch(", "// Finding is reading")
        assertTrue("the chat/call/View-chat/failure tree goes through the scene kit", switch.contains("label = \"chat-stage\""))
        assertTrue("only the transcript states share a content key", switch.contains("contentKey = { chatSceneKey(it, callTwoPane) }"))
        assertTrue("the move direction follows the stage order", switch.contains("direction = ::chatSceneDirection"))
        assertTrue("the outgoing transcript cannot take the destination tap", chat.contains("LocalConversationScrollEnabled provides (showing == chatStage)"))
        assertTrue("the transcript scroll input follows the scene target", chat.contains("userScrollEnabled = LocalConversationScrollEnabled.current"))
        assertTrue("the outgoing page keeps the call it was showing", chat.contains("val shownCall = if (activeHere) call else lastActiveCall ?: call"))
        assertFalse("the old per-screen AnimatedContent swap is gone", switch.contains("AnimatedContent("))
        assertFalse("the old per-screen fades are gone", switch.contains("fadeIn(tween(200") || switch.contains("fadeOut(tween(160"))
        assertFalse("no bare page swap remains beside the scene", switch.contains("stageContent(chatStage,"))
        assertFalse("the fixed 220 ms settle is gone", chat.contains("delay(220)"))
        assertFalse("the old instant-pair flag is gone", chat.contains("lastCallTranscript"))
        val callStage = section(chat, "@Composable private fun BeaconCallStage(", "internal fun openChatPinned(")
        assertFalse("BeaconCallStage keeps no inner AnimatedContent for View chat", callStage.contains("AnimatedContent("))
        assertFalse("BeaconCallStage keeps no inner View-chat fade", callStage.contains("label = \"call-conversation\"") || callStage.contains("fadeIn(tween(200, easing = FastOutSlowInEasing)) togetherWith fadeOut"))
        assertTrue("View chat renders from the outer scene state", callStage.contains("if (showHistory) conversationPanel() else stage(Modifier.fillMaxSize()) { onHistory(true) }"))
        assertTrue("View chat Back returns through the scene kit", switch.contains("back = if (chatStage == ChatStage.CallChat) ({ showCallHistory = false }) else null"))
        assertFalse("View chat keeps no BackHandler beside the scene scrub", chat.contains("BackHandler(activeHere && showCallHistory)"))
        assertFalse("View chat has no second move beside the scene", chat.contains("predictiveBackTransform"))
        assertTrue("the wide call does not share the chat dust with its call hero", callStage.contains("conversation(Modifier.width(320.dp).fillMaxHeight(), false)"))
        assertTrue("View chat keeps the shared chat dust for its handoff", callStage.contains("conversation(Modifier.weight(1f), true)"))
    }

    @Test fun onlyTheTranscriptStatesShareASceneSlotAndTheRestMoveForwardBack() {
        assertNotEquals(chatSceneKey(ChatStage.Call, twoPane = false), chatSceneKey(ChatStage.Conversation, twoPane = false))
        assertNotEquals(chatSceneKey(ChatStage.Call, twoPane = false), chatSceneKey(ChatStage.CallChat, twoPane = false))
        assertEquals(chatSceneKey(ChatStage.Conversation, twoPane = true), chatSceneKey(ChatStage.Call, twoPane = true))
        assertEquals(chatSceneKey(ChatStage.Conversation, twoPane = false), chatSceneKey(ChatStage.CallChat, twoPane = false))
        assertNotEquals(chatSceneKey(ChatStage.CallChat, twoPane = false), chatSceneKey(ChatStage.CallFailure, twoPane = false))
        assertNotEquals(chatSceneKey(ChatStage.Conversation, twoPane = false), chatSceneKey(ChatStage.CallFailure, twoPane = false))
        assertEquals(1, chatSceneDirection(ChatStage.Conversation, ChatStage.Call))
        assertEquals(-1, chatSceneDirection(ChatStage.Call, ChatStage.Conversation))
        assertEquals(1, chatSceneDirection(ChatStage.Call, ChatStage.CallChat))
        assertEquals(-1, chatSceneDirection(ChatStage.CallChat, ChatStage.Call))
        assertEquals(1, chatSceneDirection(ChatStage.Call, ChatStage.CallFailure))
        assertEquals(-1, chatSceneDirection(ChatStage.CallFailure, ChatStage.Call))
        assertEquals(-1, chatSceneDirection(ChatStage.CallFailure, ChatStage.Conversation))
        assertEquals(1, chatSceneDirection(ChatStage.Conversation, ChatStage.CallFailure))
    }

    @Test fun thePresenceDustIsTheNamedSharedElementAcrossChatAndCall() {
        assertTrue("the key is named beside the one presence", source("ui/VoicePresence.kt").contains("internal const val BeaconPresenceKey = \"beacon-presence\""))
        val chat = source("ui/ChatScreen.kt")
        assertTrue("the chat dust shares with the call hero only for a lone transcript", chat.contains("val presenceModifier = if (sharePresence) Modifier.beaconShared(BeaconPresenceKey) else Modifier"))
        assertEquals("both empty layouts use the same dust slot", 2, Regex("emptyBall\\(Modifier").findAll(chat).count())
        assertTrue(chat.contains("Box(presenceModifier.then(size).clipToBounds().testTag(\"chat-sphere-empty\")"))
        val live = source("ui/LiveCallUi.kt")
        assertTrue("the call hero carries the shared key", live.contains("Modifier.beaconShared(BeaconPresenceKey).fillMaxSize().testTag(\"beacon-call-hero\")"))
        assertFalse("the call status and timer no longer use the 150 ms fade pair", live.contains("fadeIn(tween(150"))
    }

    @Test fun stillShowsNoPresenceStaggerRevealOrLocalMoveInTheCallsArea() {
        // The kit's Still guarantees (pinned by BeaconSceneTest) are what the calls area's shared, stagger and reveal calls go through.
        val scene = source("ui/BeaconScene.kt")
        assertTrue("beaconShared and beaconStagger are no-ops under Still", Regex("if \\(!scene\\.tier\\.moments\\(\\)\\) return this").findAll(scene).count() >= 2)
        assertTrue("TextReveal starts complete under Still", scene.contains("Animatable(if (tier.moments()) 0f else 1f)"))
        val live = source("ui/LiveCallUi.kt")
        assertEquals("the call status and start timer swap as glyphs", 2, Regex("transitionSpec = \\{ glyphSwap\\(motionEnabled\\) \\}").findAll(live).count())
        val presence = source("ui/VoicePresence.kt")
        assertTrue("Calm stops the looping presence clock", presence.contains("val looping = motionAllowed && activeTier.loops()"))
        assertTrue("Calm keeps its one-time colour and height easing", presence.contains("val still = !motionAllowed"))
        val chat = source("ui/ChatScreen.kt")
        assertTrue("the call pane rise runs only with motion", chat.contains("LaunchedEffect(Unit) { if (motionEnabled) pane.animateTo(1f, BeaconMotion.enter(BeaconMotion.Emphasis)) }"))
        assertTrue("the pane starts settled under Still", chat.contains("val pane = remember { Animatable(if (motionEnabled) 0f else 1f) }"))
        assertTrue("View chat waits only while a real move runs", chat.contains("if (!activeHere || !sceneMoves) { callEntryOver = true; return@LaunchedEffect }"))
        val history = source("ui/CallHistory.kt")
        assertTrue("the call history title reveals through the kit", history.contains("TextReveal(uiText(\"Call history\"), textKey = \"call-history-title\""))
        assertTrue("the cached call rows stagger through the kit", history.contains("Modifier.beaconStagger(stagger)"))
        assertTrue("the stagger set is frozen for the sheet's client and scope", history.contains("val entryRows = remember(activeClient, requestScope) { mutableMapOf<String, Int>() }"))
        assertTrue("the stagger set fills only when its first non-empty list arrives", history.contains("if (entryRows.isEmpty()) items.forEachIndexed { index, item -> entryRows[item.key] = index }"))
        assertTrue("a scrolled-out call row does not stagger again when it returns", history.contains("val stagger = entryRows[item.key]?.takeIf { item.key !in staggered }") && history.contains("onDispose { staggered.add(item.key) }"))
        assertFalse("the call history adds no clock of its own", Regex("Animatable\\(|animateFloatAsState\\(|rememberInfiniteTransition").containsMatchIn(history))
        assertTrue("the call history stays a Material modal sheet (rise + dimming scrim)", history.contains("ModalBottomSheet(onDismissRequest = onDismiss)"))
    }
}
