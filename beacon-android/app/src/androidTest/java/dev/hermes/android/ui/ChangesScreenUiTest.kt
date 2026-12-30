package dev.hermes.android.ui

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.CompletionResult
import dev.hermes.android.CompletionStatus
import dev.hermes.android.EditorState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.showPage
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.useClient
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class ChangesScreenUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val repo = "C:/synthetic-workspace/repo"
    private val prefix = "/api/git/review/"

    private val nonFastForward = """
        To https://github.com/example/repository.git
         ! [rejected]        main -> main (fetch first)
        error: failed to push some refs to 'https://github.com/example/repository.git'
        hint: Updates were rejected because the remote contains work that you do not
        hint: have locally. This is usually caused by another repository pushing to
        hint: the same ref. If you want to integrate the remote changes, use
        hint: 'git pull' before pushing again.
        hint: See the 'Note about fast-forwards' in 'git push --help' for details.
    """.trimIndent()

    private val protectedBranch = """
        remote: error: GH006: Protected branch update failed for refs/heads/main.
        remote:
        remote: - Changes must be made through a pull request.
        To https://github.com/example/repository.git
         ! [remote rejected] main -> main (protected branch hook declined)
        error: failed to push some refs to 'https://github.com/example/repository.git'
    """.trimIndent()

    /** With [beside], the page is Arabic and right to left, with that content under it. */
    private fun withFixture(failure: Int? = null, bar: Boolean = false, configure: NativeExperienceFixture.() -> Unit = {}, beside: (@Composable (BeaconViewModel) -> Unit)? = null, test: NativeExperienceFixture.() -> Unit) = withClientlessVm(compose) { vm ->
        val fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}")
        try {
            val project = fixture.projects.getValue("p_project_a")
            project.getJSONArray("folders").put(json("path" to repo, "is_primary" to false))
            if (failure != null) fixture.reviewFailures["list"] = failure
            fixture.configure()
            compose.runOnIdle {
                vm.useClient(fixture.client)
                val scope = fixture.scope
                vm.appFlow.value = vm.appFlow.value.copy(origin = scope.origin, owner = scope.owner, profile = scope.profile,
                    authenticated = true, connected = true, tab = "Projects")
                vm.storeData("projects-open", json("id" to "p_project_a", "at" to System.currentTimeMillis()))
                vm.storeData("native-project:p_project_a", json("project" to project))
            }
            compose.showPage {
                if (beside == null) CompositionLocalProvider(LocalOfflineBannerShown provides bar) { NativeLocalization("en") { NativeProjectsScreen(vm) } }
                else CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { NativeLocalization("ar") {
                    Column(Modifier.safeDrawingPadding()) { Box(Modifier.weight(1f)) { NativeProjectsScreen(vm) }; beside(vm) }
                } }
            }
            compose.onNodeWithTag("projects-list").performScrollToNode(hasTestTag("project-changes:$repo"))
            compose.onNodeWithTag("project-changes:$repo").performClick()
            if (failure == null) awaitTag("changes-ready")
            fixture.test()
        } finally {
            compose.runOnIdle { vm.useClient(null); fixture.client.closeNative() }
        }
    }

    @Test fun aFailedReadLeavesTheButtonToTheAppsBar() = withFixture(failure = 500, bar = true) {
        val words = "Couldn't load results. Check your network, then retry."
        compose.waitUntil(20_000) { compose.onAllNodesWithText(words).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("changes-retry").assertCountEquals(0)
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private fun row(tag: String): SemanticsNodeInteraction {
        compose.onNodeWithTag("changes-list").performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag)
    }

    private fun NativeExperienceFixture.review() = requests.filter { it.string("path").startsWith(prefix) }
    private fun NativeExperienceFixture.writes() = review().filter { it.string("method") == "POST" }
    private fun NativeExperienceFixture.oneshots() = requests.filter { it.string("method") == "llm.oneshot" }

    private fun messageText(): String =
        compose.onNodeWithTag("changes-message").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()

    private fun messageTextAfterScroll(): String {
        row("changes-message")
        return messageText()
    }

    private fun awaitMessage(text: String, timeout: Long = 20_000) = compose.waitUntil(timeout) {
        runCatching { messageTextAfterScroll() == text }.getOrDefault(false)
    }

    private fun NativeExperienceFixture.preview(vararg lines: String) = previewAfter(0, *lines)

    private fun NativeExperienceFixture.previewAfter(expectedWrites: Int, vararg lines: String) {
        awaitTag("changes-confirm")
        val preview = compose.onNodeWithTag("changes-preview")
        for (line in lines.toList() + "repo") preview.assertTextContains(line, substring = true)
        for (mechanic in listOf("POST", prefix, "gh pr create", "C:/synthetic-workspace")) {
            preview.assert(!hasText(mechanic, substring = true))
        }
        assertEquals("No write happens before confirm", expectedWrites, writes().size)
    }

    private fun NativeExperienceFixture.awaitWrites(count: Int) {
        compose.waitUntil(20_000) {
            val calls = review()
            val lastWrite = calls.indexOfLast { it.string("method") == "POST" }
            writes().size == count && lastWrite >= 0 && calls.drop(lastWrite + 1)
                .map { it.string("path").removePrefix(prefix) }.containsAll(listOf("list", "commit-context", "ship-info"))
        }
        awaitTag("changes-ready")
    }

    private fun NativeExperienceFixture.confirm(vararg operations: String) {
        compose.onNodeWithTag("changes-confirm").performClick()
        awaitWrites(operations.size)
        assertEquals(operations.toList(), writes().map { it.string("path").removePrefix(prefix) })
        writes().forEach {
            assertEquals("", it.string("query"))
            assertEquals(repo, it.getJSONObject("body").getString("path"))
        }
    }

    private fun NativeExperienceFixture.commit(push: Boolean, message: String = "Ship fixture") {
        row("changes-message").performTextReplacement(message)
        val button = if (push) "changes-commit-push" else "changes-commit"
        // A keyboard still coming up shrinks the list after a scroll, so the button is scrolled to until it stays in view.
        compose.waitUntil(20_000) { runCatching { row(button).performScrollTo().assertIsDisplayed() }.isSuccess }
        compose.onNodeWithTag(button).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        preview("Commit staged changes. If nothing is staged, commit all changes.", message)
    }

    private fun NativeExperienceFixture.checkCommit() {
        val body = writes().first().getJSONObject("body")
        assertEquals(3, body.length())
        assertEquals("Ship fixture", body.getString("message"))
        assertFalse(body.getBoolean("push"))
    }

    @Test fun openingChangesWaitsForGenerateAndUsesHermesContextAndAvoid() = withFixture {
        compose.waitForIdle(); SystemClock.sleep(750); compose.waitForIdle()
        assertEquals("Opening Changes must not send llm.oneshot", 0, oneshots().size)
        row("changes-generate").assertIsEnabled().performClick()
        awaitMessage("Draft commit message")
        assertEquals(1, oneshots().size)
        val params = oneshots().single().getJSONObject("params")
        assertEquals("commit_message", params.getString("template"))
        assertEquals(0.8, params.getDouble("temperature"), 0.0001)
        val variables = params.getJSONObject("variables")
        assertEquals("+new line", variables.getString("diff"))
        assertEquals("Fixture subject", variables.getString("recent_commits"))
        assertFalse(variables.has("avoid"))

        row("changes-message").performTextReplacement("Owner's draft")
        // The keyboard is still coming up and moves the button away under a tap that aims at a point.
        row("changes-generate").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntil(20_000) { oneshots().size == 2 }
        awaitMessage("Draft commit message")
        val second = oneshots().last().getJSONObject("params").getJSONObject("variables")
        assertEquals("Owner's draft", second.getString("avoid"))
    }

    // Every wrong place is named at once, so one run on an older app shows them all.
    private val wrong = mutableListOf<String>()
    private fun check(what: String, right: Boolean) { if (!right) wrong += what }
    private fun node(matcher: SemanticsMatcher): SemanticsNode = compose.onNode(matcher, useUnmergedTree = true).fetchSemanticsNode()
    private fun left(what: String, matcher: SemanticsMatcher) =
        node(matcher).positionInRoot.x.let { check("$what: starts at the left", it >= 0f && it < compose.activity.window.decorView.width / 2) }
    private fun code(what: String, matcher: SemanticsMatcher) {
        check("$what: direction", drawn(node(matcher)).layoutInput.style.textDirection == TextDirection.Ltr)
        left(what, matcher)
    }
    /** The height is the real one; the test's copy of a text may be laid out for another direction. */
    private fun oneLine(what: String, matcher: SemanticsMatcher) =
        node(matcher).let { check("$what: one line", it.size.height < 1.5f * drawn(it).getLineBottom(0)) }
    private fun inOrder(what: String, matcher: SemanticsMatcher, first: String, then: String) = drawn(node(matcher)).let {
        val (a, b) = listOf(first, then).map { part -> it.getBoundingBox(it.layoutInput.text.indexOf(part)).left }
        check("$what: order", a < b)
    }
    private fun awaitNode(matcher: SemanticsMatcher) = compose.waitUntil(5_000) { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    /** The file open in the editor; one that cannot be edited opens in its preview. */
    private fun BeaconViewModel.showFile(name: String, text: String, readOnly: Boolean = false) = compose.runOnIdle {
        stateFlowNamed<EditorState>("_editor").value = EditorState(checkNotNull(pcScope()), "C:/synthetic-workspace/$name", TextFieldValue(text), text,
            json("truncated" to readOnly), pc = true, opened = true)
    }
    private fun picture() { if (InstrumentationRegistry.getArguments().containsKey("picture")) reportPicture() }

    /** 507: in Arabic, code and changes still read left to right, a long line from its beginning. "--arg picture=1" also hands back two pictures. */
    @Test fun rightToLeftCodeAndChangesReadLeftToRight() {
        val note = "\u0645\u0644\u0627\u062D\u0638\u0629"
        val first = "@@ -1 +1,2 @@"
        val added = "+size = 2 # $note"
        val source = listOf(first, "-size = 1", added, "+" + "wide ".repeat(18).trim()).joinToString("\n")
        withFixture(configure = { reviewDiff = source }, beside = { vm ->
            CodeBlock("diff", source)
            InlineDiffView(source)
            Markdown("$note `-v` $note", vm)
        }) {
            row("changes-file:src/Main.kt")
            check("counts", node(hasText("\u2212", substring = true) and hasAnyAncestor(hasTestTag("changes-file:src/Main.kt"))).config[SemanticsProperties.Text].single().text.endsWith("\u2068+1  \u22121\u2069"))
            row("changes-file:src/Main.kt").performClick()
            awaitTag("changes-revert")
            for (line in listOf(first, added)) {
                compose.onNodeWithTag("changes-diff").performScrollToNode(hasText(line))
                code("changes page $line", hasText(line) and hasAnyAncestor(hasTestTag("changes-diff")))
            }
            code("code block", hasText(source))
            // Compose gives the frame's place for a text that scrolls, so what the eye sees decides: at a line's beginning the block's margin is empty.
            // Without the lowest 16 dp: no text stands there, and the page shows through at the block's rounded corner.
            val block = compose.onNode(hasText(source), useUnmergedTree = true).captureToImage().asAndroidBitmap()
            val margin = (0 until (12 * compose.density.density).toInt()).flatMap { x -> (0 until block.height - (16 * compose.density.density).toInt()).map { y -> block.getPixel(x, y) } }
            check("code block: a long line is seen from its beginning", margin.distinct().size == 1)
            awaitTag("inline-diff-line:1")
            code("tool card", hasTestTag("inline-diff-line:1"))
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("-v", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            check("inline code", compose.onAllNodes(hasText("$note \u2066-v\u2069 $note"), useUnmergedTree = true).fetchSemanticsNodes().size == 1)
            assertTrue("the block's header keeps the page's direction", node(hasText("diff")).positionInRoot.x > 40 * compose.density.density)
            picture()

            compose.onNodeWithTag("full-screen-open:code").performClick()
            awaitTag("viewer-line:0")
            code("full screen", hasTestTag("viewer-line:0"))
            check("full screen: number before its line", node(hasTestTag("viewer-line-number:0")).positionInRoot.x < node(hasTestTag("viewer-line:0")).positionInRoot.x)
            picture()
            assertEquals("", wrong.joinToString("; "))
        }
    }

    /** 507: the same for JSON, a log, a tool and the file editor; an Arabic text file keeps its own direction. "--arg picture=1" also hands back three pictures. */
    @Test fun rightToLeftLogsCommandsAndCodeFilesReadLeftToRight() = withClientlessVm(compose) { vm ->
        val note = "\u0645\u0644\u0627\u062D\u0638\u0629"
        val command = "./$note.sh -v"
        val output = "$note.txt | 1 +"
        val log = Message("log", "user", "Background Process Completed", completion = CompletionResult("process", "Background Process Completed", output, CompletionStatus.Done))
        compose.runOnIdle { vm.openSyntheticChat("chat-a", scoped = true) }
        var editing by mutableStateOf(false)
        compose.showPage {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl, LocalBeaconSettings provides json("structured_code_default_view" to "on")) { NativeLocalization("ar") {
                Box(Modifier.safeDrawingPadding()) {
                    if (editing) SpacesScreen(vm) else Column(Modifier.verticalScroll(rememberScrollState())) {
                        CodeBlock("json", "{\"$note\": \"-v\", \"files\": [1], \"$note.\": [1, 2], \"$note $note\": 30}")
                        CompletionCard(log, vm, null)
                        ToolCard(json("tid" to "tool", "name" to "terminal", "args" to command, "result" to output))
                    }
                }
            } }
        }
        val (value, branch, arabicBranch, number) = listOf(": -v", "[ 1 ]", "[ 2 ]", ": 30").map { hasText(it, substring = true) }
        awaitNode(value)
        left("JSON value", value)
        left("JSON branch", branch)
        oneLine("JSON value", value)
        oneLine("JSON branch", arabicBranch)
        inOrder("JSON branch", arabicBranch, note, "2 ]")
        inOrder("JSON number", number, note, "30")
        compose.onNodeWithTag("completion-card:log").performScrollTo().performClick()
        awaitTag("completion-log:log")
        code("log", hasTestTag("completion-log:log"))
        compose.onNodeWithTag("tool-card-toggle").performScrollTo().performClick()
        awaitTag("tool-card-result")
        code("tool command", hasText("$ $command"))
        code("tool output", hasTestTag("tool-card-result"))
        picture()

        // A text field lays itself out, so here the direction it really has is known.
        fun direction(text: String, line: String) = drawn(node(hasSetTextAction() and hasText(text))).getParagraphDirection(text.indexOf(line))
        val source = "# $note\n$note = 2"
        vm.showFile("Main.kt", source)
        compose.runOnIdle { editing = true }
        awaitNode(hasSetTextAction() and hasText(source))
        check("editor, code", direction(source, "$note = 2") == ResolvedTextDirection.Ltr)
        picture()
        val prose = "$note.\nRead me."
        vm.showFile("notes.txt", prose)
        awaitNode(hasSetTextAction() and hasText(prose))
        check("editor, an Arabic line", direction(prose, note) == ResolvedTextDirection.Rtl)
        check("editor, an English line", direction(prose, "Read me.") == ResolvedTextDirection.Ltr)
        picture()
        assertEquals("", wrong.joinToString("; "))
    }

    /** 507: in an Arabic app a text file's preview begins where its own words do, also full screen. In a code file an Arabic comment stays on its line. "--arg picture=1" also hands back three pictures. */
    @Test fun aTextFilesPreviewBeginsWhereItsOwnWordsDo() = withClientlessVm(compose) { vm ->
        val note = "\u0645\u0644\u0627\u062D\u0638\u0629"
        compose.runOnIdle { vm.openSyntheticChat("chat-a", scoped = true) }
        compose.showPage {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { NativeLocalization("ar") {
                Box(Modifier.safeDrawingPadding()) { SpacesScreen(vm) }
            } }
        }
        // The block's buttons stand at its left end, on a phone and beside the unfolded phone's list.
        fun atTheRight(name: String, text: String): Boolean {
            vm.showFile(name, text, readOnly = true)
            awaitNode(hasText(text))
            return node(hasText(text)).boundsInRoot.left > node(hasTestTag("full-screen-open:code")).boundsInRoot.right
        }
        check("an English text file begins at the left", !atTheRight("readme.txt", "Read me.\n$note."))
        check("an Arabic text file begins at the right", atTheRight("notes.txt", "$note.\nRead me."))
        picture()
        compose.onNodeWithTag("full-screen-open:code").performClick()
        awaitTag("viewer-line:0")
        check("full screen: its numbers stand at the right", node(hasTestTag("viewer-line-number:0")).positionInRoot.x > node(hasTestTag("viewer-line:0")).positionInRoot.x)
        picture()

        compose.onNodeWithTag("viewer-close").performClick()
        val comment = "# $note."
        vm.showFile("Main.kt", "$comment\nsize = 2", readOnly = true)
        awaitNode(hasText("$comment\nsize = 2"))
        compose.onNodeWithTag("full-screen-open:code").performClick()
        awaitNode(hasTestTag("viewer-line:0") and hasText(comment))
        code("full screen, an Arabic comment", hasTestTag("viewer-line:0"))
        oneLine("full screen, an Arabic comment", hasTestTag("viewer-line:0"))
        picture()
        assertEquals("", wrong.joinToString("; "))
    }

    @Test fun openingAFileDuringDraftingDoesNotLoseTheMessage() = withFixture(configure = { holdNextOneshot = true }) {
        val hasGenerate = compose.onAllNodesWithTag("changes-generate").fetchSemanticsNodes().isNotEmpty()
        if (hasGenerate) row("changes-generate").performClick()
        assertTrue("draft request was not sent", oneshotCaptured.await(20, TimeUnit.SECONDS))
        if (hasGenerate) row("changes-generate").assertIsNotEnabled()
        row("changes-file:notes.md").performClick()
        awaitTag("changes-diff")
        compose.onNodeWithContentDescription("Back").performClick()
        awaitTag("changes-list") // it stands where he left it: on the lower unfolded window below the files' head
        releaseOneshot.countDown()
        awaitMessage("Draft commit message", 5_000)
        row("changes-message").assertTextContains("Draft commit message")
    }

    @Test fun typedMessageWinsOverALateDraftAndNothingIsShown() = withFixture(configure = { holdNextOneshot = true }) {
        row("changes-generate").performClick()
        assertTrue("draft request was not sent", oneshotCaptured.await(20, TimeUnit.SECONDS))
        row("changes-message").performTextReplacement("Owner's draft")
        releaseOneshot.countDown()
        compose.waitUntil(20_000) {
            runCatching { compose.onNodeWithTag("changes-generate").assertIsEnabled(); true }.getOrDefault(false)
        }
        compose.waitForIdle()
        assertEquals("Owner's draft", messageText())
        compose.onAllNodesWithTag("changes-generate-error").assertCountEquals(0)
    }

    @Test fun generateFailureShowsItsReasonAtTheButtonAndManualTextStillWorks() = withFixture(configure = { llmOneshotFailure = true }) {
        row("changes-generate").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("changes-generate-error").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("changes-generate-error").assertTextContains("Synthetic one-shot failure", substring = true)
        assertEquals("", messageTextAfterScroll())
        row("changes-message").performTextReplacement("Manual message")
        compose.waitForIdle()
        compose.onAllNodesWithTag("changes-generate-error").assertCountEquals(0)
        row("changes-commit").assertIsEnabled()
        assertEquals(1, oneshots().size)
    }

    /** Hermes answers "no files" for a folder that is not under Git: the page does not call it clean, nor offers a push. */
    @Test fun aFolderWithoutGitSaysNoCommitsAndOffersNoPush() = withFixture(configure = { reviewFiles.clear(); reviewRecent = "" }) {
        compose.onNodeWithText("No commits yet").assertIsDisplayed()
        compose.onNodeWithText("No changes").assertDoesNotExist()
        for (tag in listOf("changes-push", "changes-pr")) compose.onAllNodesWithTag(tag).assertCountEquals(0)
    }

    /** Nothing listed and the commit read refused: either tab says so and can ask again. */
    @Test fun aFailedCommitReadIsSaidOnBothTabsOfAFolderWithNothingListed() = withFixture(configure = { reviewFiles.clear(); reviewFailures["commit-context"] = 500 }) {
        row("changes-context-retry").assertExists()
        openBranchTab()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("changes-context-retry").fetchSemanticsNodes().isNotEmpty() }
        reviewFailures.clear()
        row("changes-context-retry").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("changes-context-retry").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("No changes").assertExists()
    }

    @Test fun pushIsAlwaysAvailableWithNoFilesAndDoesNotAskAgain() = withFixture(configure = { reviewFiles.clear() }) {
        row("changes-push").assertIsEnabled()
        compose.onAllNodesWithTag("changes-confirm").assertCountEquals(0)
        row("changes-push").performClick()
        awaitWrites(1)
        assertEquals(listOf("push"), writes().map { it.string("path").removePrefix(prefix) })
        compose.onAllNodesWithTag("changes-confirm").assertCountEquals(0)
        // 433: the page says it, in place of a pop-up.
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("changes-pushed").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun failedPushCanBeTappedAgainWithoutSecondConfirmation() = withFixture(configure = { reviewFailures["push"] = 400 }) {
        row("changes-push").performClick()
        awaitWrites(1)
        assertTrue(compose.onAllNodesWithTag("changes-write-error").fetchSemanticsNodes().isNotEmpty())
        reviewFailures.clear()
        row("changes-push").performClick()
        compose.waitForIdle()
        assertEquals("Push must not ask for a second confirmation", 0, compose.onAllNodesWithTag("changes-confirm").fetchSemanticsNodes().size)
        awaitWrites(2)
        assertEquals(listOf("push", "push"), writes().map { it.string("path").removePrefix(prefix) })
    }

    @Test fun failedPushAfterCommitKeepsANewMessageTypedBeforeTheRetry() = withFixture(configure = { reviewFailures["push"] = 400 }) {
        commit(true)
        confirm("commit", "push")
        awaitMessage("")
        row("changes-message").performTextReplacement("Next change")
        reviewFailures.clear()
        row("changes-push").performClick()
        awaitWrites(3)
        assertEquals(listOf("commit", "push", "push"), writes().map { it.string("path").removePrefix(prefix) })
        assertEquals("Next change", messageTextAfterScroll())
    }

    @Test fun refusedPushShowsTheRealGitReasonWithoutDestinationOrClipping() = withFixture(configure = { reviewFailureMessages["push"] = nonFastForward }) {
        commit(true)
        confirm("commit", "push")
        assertVisiblePushFailure("rejected")
        val directory = File(requireNotNull(ApplicationProvider.getApplicationContext<BeaconApplication>().getExternalFilesDir(null)), "changes-293-r3").apply { mkdirs() }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(directory, "changes-refused-push.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        // Fixed on the computer meanwhile: Refresh takes the old refusal away.
        compose.onNodeWithTag("changes-refresh").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("changes-write-error").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun aPushWhoseAnswerIsLostSaysItIsUnconfirmedNotFailed() = withFixture(configure = { reviewFailures["push"] = 502 }) {
        commit(true)
        confirm("commit", "push")
        compose.waitUntil(20_000) { compose.onAllNodesWithText("Change unconfirmed. Refresh before trying again.").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasText("failed", substring = true)).assertCountEquals(0)
    }

    @Test fun refusedPushShowsProtectedBranchReasonWithoutDestinationOrClipping() = withFixture(configure = { reviewFailureMessages["push"] = protectedBranch }) {
        commit(true)
        confirm("commit", "push")
        assertVisiblePushFailure("GH006: Protected branch")
    }

    private fun assertVisiblePushFailure(reason: String) {
        compose.waitUntil(20_000) { compose.onAllNodes(hasText(reason, substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val nodes = compose.onAllNodes(hasText(reason, substring = true))
        val layouts = mutableListOf<TextLayoutResult>()
        nodes[0].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val shown = layout.layoutInput.text.toString()
        assertFalse("To <address> is omitted: $shown", shown.contains("To https://"))
        assertTrue("reason may use at most six lines", layout.lineCount <= 6)
        assertFalse("no reason line is ellipsized", (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
        assertEquals("the whole reason is visible", shown.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
    }

    @Test fun secondFolderShowsStatusStagedDiffAndConfirmedRevertThenBack() = withFixture {
        val list = review().single { it.string("path") == prefix + "list" }
        assertEquals("GET", list.string("method"))
        val query = android.net.Uri.parse("https://fixture.invalid/?${list.string("query")}")
        assertEquals(repo, query.getQueryParameter("path"))
        assertEquals("uncommitted", query.getQueryParameter("scope"))
        row("changes-file:notes.md").assertTextContains("Untracked", substring = true)
        row("changes-file:added.md").assertTextContains("New", substring = true)
        row("changes-file:deleted.md").assertTextContains("Deleted", substring = true)
        row("changes-file:renamed.md").assertTextContains("Renamed", substring = true)
        row("changes-file:unknown.md").assertTextContains("+2", substring = true).assert(!hasText("X", substring = true)).assert(!hasText("·", substring = true))
        row("changes-file:src/Main.kt").assertTextContains("Modified", substring = true).assertTextContains("Staged", substring = true).performClick()
        awaitTag("changes-revert")
        compose.onNodeWithText("+new line").assertExists()
        val diff = review().single { it.string("path") == prefix + "diff" }
        assertEquals("GET", diff.string("method"))
        val params = android.net.Uri.parse("https://fixture.invalid/?${diff.string("query")}")
        assertEquals(repo, params.getQueryParameter("path"))
        assertEquals("src/Main.kt", params.getQueryParameter("file"))
        assertEquals("true", params.getQueryParameter("staged"))
        compose.onNodeWithTag("changes-revert").performClick()
        preview("Discard changes to this file. Untracked files are deleted.", "src/Main.kt")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("changes-revert").performClick()
        preview("Discard changes to this file. Untracked files are deleted.", "src/Main.kt")
        confirm("revert")
        val body = writes().single().getJSONObject("body")
        assertEquals(2, body.length())
        assertEquals("src/Main.kt", body.getString("file"))
        row("changes-file:notes.md").assertExists()
        compose.onNodeWithTag("changes-file:src/Main.kt").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        awaitTag("projects-list")
        compose.onNodeWithTag("projects-list").performScrollToNode(hasTestTag("project-changes:$repo"))
    }

    /** Reopened: every read is made before the list answers, the saved rows have no loading bars above them, and nothing can be committed yet. */
    @Test fun aReopenedPageReadsAtOnceAndShowsSavedRowsWithoutASkeleton() = withFixture {
        compose.onNodeWithContentDescription("Back").performClick()
        awaitTag("projects-list")
        val before = review().size
        fun reads() = review().drop(before).map { it.string("path").removePrefix(prefix) }.sorted()
        holdNextReviewList = true
        try {
            compose.onNodeWithTag("projects-list").performScrollToNode(hasTestTag("project-changes:$repo"))
            compose.onNodeWithTag("project-changes:$repo").performClick()
            compose.waitUntil(20_000) { reviewListCaptured.count == 0L }
            runCatching { compose.waitUntil(5_000) { reads().size >= 3 } }
            assertEquals("requests made before the list answered", listOf("commit-context", "list", "ship-info"), reads())
            compose.onAllNodesWithTag("settings-skeleton").assertCountEquals(0)
            row("changes-file:notes.md").assertIsNotEnabled()
            for (tag in listOf("changes-ready", "changes-commit", "changes-push")) compose.onAllNodesWithTag(tag).assertCountEquals(0)
        } finally {
            releaseReviewList.countDown()
        }
        awaitTag("changes-ready")
        row("changes-commit").assertExists()
    }

    private fun openBranchTab() {
        if (compose.onAllNodesWithTag("changes-branch").fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithTag("changes-scope-menu").performClick()
        }
        compose.onNodeWithTag("changes-branch").performClick()
    }

    @Test fun branchDiffUsesReturnedBaseAndCannotRevertCommittedChanges() = withFixture {
        openBranchTab()
        compose.waitUntil(20_000) { review().any { it.string("query").contains("scope=branch") } }
        awaitTag("changes-ready")
        row("changes-file:notes.md").performClick()
        awaitTag("changes-diff")
        val diff = review().single { it.string("path") == prefix + "diff" }
        assertTrue(diff.string("query").contains("base=main"))
        assertTrue(diff.string("query").contains("scope=branch"))
        compose.onNodeWithTag("changes-revert").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        awaitTag("changes-ready")
        assertTrue(writes().isEmpty())
        row("changes-push").assertExists()
    }

    @Test fun commitPreviewsMessageAndOnlyCommits() = withFixture {
        assertTrue(oneshots().isEmpty())
        commit(false)
        confirm("commit")
        checkCommit()
        awaitMessage("")
        assertTrue("Manual Commit never calls the model", oneshots().isEmpty())
    }

    @Test fun commitAndPushSendsTwoOrderedWrites() = withFixture {
        commit(true)
        confirm("commit", "push")
        checkCommit()
        assertEquals(1, writes().last().getJSONObject("body").length())
        awaitMessage("")
    }

    @Test fun openPrPreviewsPushAndRefreshesPullRequest() = withFixture {
        row("changes-pr").performClick()
        preview("Push the current branch and create a pull request.")
        confirm("create-pr")
        assertEquals(1, writes().single().getJSONObject("body").length())
        row("changes-pr-link").assertTextContains("https://git.invalid/pull/7", substring = true)
    }

    @Test fun refusedCommitNeverPushesAndSaysSo() = withFixture {
        reviewFailures["commit"] = 500
        commit(true)
        confirm("commit")
        awaitTag("changes-write-error")
        assertTrue("A refused commit never pushes", writes().none { it.string("path").removePrefix(prefix) == "push" })
        assertEquals("Ship fixture", messageTextAfterScroll())
    }

    @Test fun aRefusedPullRequestSaysSo() = withFixture {
        reviewFailures["create-pr"] = 500
        row("changes-pr").performClick()
        preview("Push the current branch and create a pull request.")
        confirm("create-pr")
        awaitTag("changes-write-error")
        assertEquals(1, writes().size)
    }

    @Test fun aRefusedRevertSaysSo() = withFixture {
        reviewFailures["revert"] = 500
        row("changes-file:notes.md").performClick()
        awaitTag("changes-diff")
        compose.onNodeWithTag("changes-revert").performClick()
        preview("Discard changes to this file. Untracked files are deleted.", "notes.md")
        confirm("revert")
        awaitTag("changes-write-error")
        assertEquals(1, writes().size)
    }

    @Test fun hermes4xxReadRefusalShowsItsMessageAndRetryRecovers() = withFixture(failure = 400) {
        awaitTag("changes-retry")
        compose.onNodeWithText("Synthetic git review failure").assertExists()
        compose.onNodeWithText("Couldn't load results. Check your network, then retry.").assertDoesNotExist()
        reviewFailures.clear()
        compose.onNodeWithTag("changes-retry").performClick()
        awaitTag("changes-ready")
    }

    @Test fun missingRouteHasNoWriteControlsAndRetryCanRecover() = withFixture(404) {
        awaitTag("changes-retry")
        compose.onNodeWithText("Changes aren't available on this Hermes").assertExists()
        compose.onNodeWithTag("changes-commit").assertDoesNotExist()
        compose.onNodeWithTag("changes-push").assertDoesNotExist()
        reviewFailures.clear()
        compose.onNodeWithTag("changes-retry").performClick()
        awaitTag("changes-ready")
        row("changes-file:notes.md").assertExists()
        assertTrue(writes().isEmpty())
    }
}
