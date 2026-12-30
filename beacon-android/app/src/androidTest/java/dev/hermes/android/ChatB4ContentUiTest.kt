package dev.hermes.android

import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.hermes.android.ui.SentFileCard
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.data.UploadProgress
import dev.hermes.android.data.UploadProgressState
import dev.hermes.android.data.UploadProgressStore
import dev.hermes.android.ui.FinishedPlainText
import dev.hermes.android.ui.FullScreenContentButton
import dev.hermes.android.ui.FullScreenContentKind
import dev.hermes.android.ui.InlineDiffView
import dev.hermes.android.ui.MessageLinkKind
import dev.hermes.android.ui.OutgoingUploadCard
import dev.hermes.android.ui.OutgoingUploadCards
import dev.hermes.android.ui.SearchSource
import dev.hermes.android.ui.SearchSourceChips
import dev.hermes.android.ui.messageLinkIntent
import dev.hermes.android.ui.messageLinks
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ChatB4ContentUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun outgoingCardsRecomposeFromAcknowledgedProgressAndKeepTerminalStates() {
        val attachment = JSONObject().put("id", "synthetic-upload").put("name", "synthetic.pdf").put("size", 1000)
        val key = UploadProgressStore.key("synthetic-scope", "synthetic-upload")
        UploadProgressStore.start(key)
        UploadProgressStore.progress(key, 25, 100)
        try {
            compose.setContent { MaterialTheme { OutgoingUploadCards(listOf(attachment), "synthetic-scope") } }
            compose.onNodeWithTag("outgoing-upload:synthetic-upload").assertIsDisplayed()
            compose.onNodeWithText("PDF · 1 KB").assertIsDisplayed()
            compose.onNodeWithTag("outgoing-upload-percent:synthetic-upload").assertTextEquals("25%")
            compose.runOnUiThread { UploadProgressStore.progress(key, 50, 100) }
            compose.waitForIdle()
            compose.onNodeWithTag("outgoing-upload-percent:synthetic-upload").assertTextEquals("50%")
            compose.runOnUiThread { UploadProgressStore.complete(key) }
            compose.waitForIdle()
            compose.onNodeWithTag("outgoing-upload-state:synthetic-upload").assertTextEquals("Done")
            compose.onNodeWithTag("outgoing-upload-percent:synthetic-upload").assertTextEquals("100%")
            compose.runOnUiThread { UploadProgressStore.fail(key) }
            compose.waitForIdle()
            compose.onNodeWithTag("outgoing-upload-state:synthetic-upload").assertTextEquals("Upload failed. Try again.")
        } finally {
            UploadProgressStore.clear(key)
        }
    }

    /** Row 98: the sent card for three kinds, a long name, large text and right to left; pictures go to the app's external files folder (sent-files/). */
    @Test fun sentFileCardsKeepNameTypeAndSizeInEveryShape() {
        val files = listOf(Triple("synthetic.pdf", 24_000L, "PDF · 24 KB"), Triple("synthetic-photo.png", 3_400_000L, "PNG · 3.4 MB"),
            Triple("A very long synthetic name for a quarterly planning sheet that cannot fit in one bubble.xlsx", 812L, "XLSX · 812 B"))
        val shape = mutableStateOf(1f to LayoutDirection.Ltr)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, shape.value.first), LocalLayoutDirection provides shape.value.second) {
                MaterialTheme { Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    files.forEachIndexed { index, (name, size) -> SentFileCard(name, size, Modifier.testTag("sent-$index"), onClick = {}) }
                } }
            }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val folder = File(requireNotNull(instrumentation.targetContext.getExternalFilesDir("sent-files")).path)
        val width = compose.activity.resources.configuration.screenWidthDp
        for ((scale, direction) in listOf(1f to LayoutDirection.Ltr, 2f to LayoutDirection.Ltr, 1f to LayoutDirection.Rtl, 2f to LayoutDirection.Rtl)) {
            compose.runOnIdle { shape.value = scale to direction }
            compose.waitForIdle()
            files.forEachIndexed { index, (name, _, detail) ->
                compose.onNodeWithTag("sent-$index").assertIsDisplayed().assertTextEquals(name, detail)
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            }
            instrumentation.uiAutomation.waitForIdle(350, 3_000)
            val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            File(folder, "cards-${width}dp-$scale-$direction.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            image.recycle()
        }
    }

    @Test fun outgoingCardCanBeRenderedWithoutAKnownTotal() {
        val preparing = JSONObject().put("id", "preparing").put("name", "synthetic.txt")
        val unknown = JSONObject().put("id", "unknown").put("name", "synthetic.txt")
        compose.setContent { MaterialTheme { Column {
            OutgoingUploadCard(preparing, UploadProgress(UploadProgressState.PREPARING))
            OutgoingUploadCard(unknown, UploadProgress(UploadProgressState.UPLOADING, 10, -1))
        } } }
        compose.onNodeWithTag("outgoing-upload-state:preparing").assertExists()
        compose.onNodeWithTag("outgoing-upload-state:unknown").assertExists()
    }

    @Test fun sourceChipsAreTappableAndCarryTheRealUrl() {
        var opened = ""
        compose.setContent { MaterialTheme {
            SearchSourceChips(listOf(SearchSource("Example", "https://example.com/answer")), onOpen = { opened = it })
        } }
        compose.onNodeWithTag("search-source:0").performClick()
        compose.runOnIdle { assertEquals("https://example.com/answer", opened) }
    }

    @Test fun codeViewerHasNumberedLinesZoomAndACleanReturn() {
        compose.setContent { MaterialTheme { FullScreenContentButton(FullScreenContentKind.CODE, source = "one\ntwo") } }
        compose.onNodeWithTag("full-screen-open:code").performClick()
        compose.onNodeWithTag("full-screen-viewer").assertIsDisplayed()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("viewer-line:1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("viewer-line-number:0").assertTextEquals("1")
        compose.onNodeWithTag("viewer-line:1").assertTextEquals("two")
        compose.onNodeWithTag("viewer-zoom-in").performClick()
        compose.onNodeWithTag("viewer-scale").assertTextEquals("2x")
        compose.onNodeWithTag("viewer-line:0").assertIsDisplayed()
        compose.onNodeWithTag("viewer-zoom-reset").performClick()
        compose.onNodeWithTag("viewer-scale").assertTextEquals("1x")
        compose.onNodeWithTag("viewer-close").performClick()
        compose.onNodeWithTag("full-screen-viewer").assertDoesNotExist()
        compose.onNodeWithTag("full-screen-open:code").assertIsDisplayed()
    }

    @Test fun tableViewerLinesUpItsColumnsAndKeepsTheOrdinaryTableAction() {
        compose.setContent { MaterialTheme {
            FullScreenContentButton(FullScreenContentKind.TABLE, rows = listOf(listOf("Name", "Value"), listOf("A much longer name", "one")))
        } }
        compose.onNodeWithTag("full-screen-open:table").performClick()
        compose.onNodeWithTag("viewer-table-row:1").assertIsDisplayed()
        fun left(words: String) = compose.onNodeWithText(words).fetchSemanticsNode().positionInRoot.x
        assertEquals("a value stands under its column's name", left("Value"), left("one"), 0.5f)
        compose.onNodeWithTag("viewer-close").performClick()
        compose.onNodeWithTag("full-screen-open:table").assertIsDisplayed()
    }

    @Test fun aTallZoomedTableHeadingScrollsAway() {
        val heading = "Long column name ".repeat(96)
        compose.setContent { MaterialTheme {
            FullScreenContentButton(FullScreenContentKind.TABLE, rows = listOf(listOf(heading)) + List(30) { listOf("Value $it") })
        } }
        compose.onNodeWithTag("full-screen-open:table").performClick()
        repeat(2) { compose.onNodeWithTag("viewer-zoom-in").performClick() }
        compose.onNodeWithTag("viewer-list").performScrollToIndex(8)
        compose.onNodeWithTag("viewer-table-row:0").assertDoesNotExist()
        compose.onNodeWithTag("viewer-table-row:8").assertIsDisplayed()
    }

    @Test fun inlineDiffShowsOnlyPlainLines() {
        compose.setContent { MaterialTheme { InlineDiffView("\u001B[36m┊ Review diff\u001B[0m\n\u001B[32m+new\u001B[0m\n\u001B[31m-old\u001B[0m") } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("inline-diff-line:0").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("inline-diff-line:0").assertTextEquals("+new")
        compose.onNodeWithTag("inline-diff-line:1").assertTextEquals("-old")
        compose.onNodeWithText("┊ Review diff").assertDoesNotExist()
    }

    @Test fun finishedPlainReplyLinksAndPhoneIntentIsDialOnly() {
        var clicked: MessageLinkKind? = null
        compose.setContent { MaterialTheme {
            FinishedPlainText("Call +1 202 555 0100", onOpen = { clicked = it.kind })
        } }
        compose.onNodeWithTag("finished-reply-text").performClick()
        compose.runOnIdle { assertEquals(MessageLinkKind.PHONE, clicked) }
        val link = messageLinks("Call +1 202 555 0100").single { it.kind == MessageLinkKind.PHONE }
        val intent = messageLinkIntent(link.target)
        assertEquals(Intent.ACTION_DIAL, intent.action)
        assertEquals("tel", intent.scheme)
        assertNotEquals("android.intent.action.CALL", intent.action)
        assertTrue(intent.dataString?.startsWith("tel:+12025550100") == true)
    }

    @Test fun contentSurfacesCaptureAtThisGeometry() {
        val shape = InstrumentationRegistry.getArguments().getString("chat_b4_shape") ?: if (compose.activity.resources.configuration.screenWidthDp >= 600) "wide" else "compact"
        val id = "synthetic-$shape"
        val attachment = JSONObject().put("id", id).put("name", "synthetic.txt")
        val key = UploadProgressStore.key("synthetic-scope", id)
        UploadProgressStore.start(key)
        UploadProgressStore.progress(key, 50, 100)
        try {
            compose.setContent { MaterialTheme {
                Column(Modifier.fillMaxSize().padding(16.dp).testTag("chat-b4-shape")) {
                    OutgoingUploadCards(listOf(attachment), "synthetic-scope")
                    SearchSourceChips(listOf(SearchSource("Example synthetic result with a long title that must stay inside the bubble", "https://example.com/answer")))
                    FullScreenContentButton(FullScreenContentKind.CODE, source = "one\ntwo")
                    InlineDiffView("+new\n-old")
                    FinishedPlainText("Call +1 202 555 0100", onOpen = {})
                }
            } }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("inline-diff-line:0").fetchSemanticsNodes().isNotEmpty() }
            val width = compose.runOnUiThread { compose.activity.resources.configuration.screenWidthDp }
            val height = compose.runOnUiThread { compose.activity.resources.configuration.screenHeightDp }
            if (shape == "wide") assertTrue("wide geometry was ${width}dp", width >= 600)
            else assertTrue("compact geometry was ${width}dp", width < 600)
            compose.onNodeWithTag("outgoing-upload:$id").assertIsDisplayed()
            compose.onNodeWithTag("search-source:0").assertIsDisplayed()
            compose.onNodeWithTag("full-screen-open:code").assertIsDisplayed()
            compose.onNodeWithTag("finished-reply-text").assertIsDisplayed()
            val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "chat-b4-content").apply { mkdirs() }
            fun shot(name: String) {
                val image = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                assertTrue("$name screenshot", image != null)
                File(dir, "$name.png").outputStream().use { check(image!!.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            }
            shot("$shape-content")
            compose.onNodeWithTag("full-screen-open:code").performClick()
            compose.onNodeWithTag("full-screen-viewer").assertIsDisplayed()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("viewer-line:1").fetchSemanticsNodes().isNotEmpty() }
            // Platform dialog animations are not Compose idling resources.
            Thread.sleep(750)
            shot("$shape-viewer")
            compose.onNodeWithTag("viewer-close").performClick()
            File(dir, "$shape.txt").writeText("shape=$shape\nwidthDp=$width\nheightDp=$height\ncontent=true\nviewer=true\n")
        } finally {
            UploadProgressStore.clear(key)
        }
    }

    /** 104: the old viewer built the first 2,000 lines, all at once, and ended there as if the file did. */
    @Test fun aLongFileIsShownToItsEnd() {
        val source = (1..2_500).joinToString("\n") { "synthetic line $it" }
        compose.setContent { MaterialTheme { FullScreenContentButton(FullScreenContentKind.CODE, source = source) } }
        compose.onNodeWithTag("full-screen-open:code").performClick()
        compose.waitUntil(60_000) { compose.onAllNodesWithTag("viewer-line:0").fetchSemanticsNodes().isNotEmpty() }
        if (compose.onAllNodesWithTag("viewer-list").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("viewer-list").performScrollToIndex(2_499)
        compose.onNodeWithTag("viewer-line:2499").assertIsDisplayed()
    }

    /** 104: the row names tables too; the old viewer ended a long one at 2,000 rows. */
    @Test fun aLongTableIsShownToItsEnd() {
        val rows = (1..2_500).map { listOf("synthetic row $it", "value $it") }
        compose.setContent { MaterialTheme { FullScreenContentButton(FullScreenContentKind.TABLE, rows = rows) } }
        compose.onNodeWithTag("full-screen-open:table").performClick()
        compose.waitUntil(60_000) { compose.onAllNodesWithTag("viewer-table-row:0").fetchSemanticsNodes().isNotEmpty() }
        if (compose.onAllNodesWithTag("viewer-list").fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("viewer-list").performScrollToIndex(2_499)
        compose.onNodeWithTag("viewer-table-row:2499").assertIsDisplayed()
    }

    /** 230: the old view showed every line in a small box that scrolled inside the chat. */
    @Test fun aLongDiffStartsFoldedOpensInFullAndFoldsBack() {
        val raw = (1..20).joinToString("\n") { "+changed $it" }
        val restoration = StateRestorationTester(compose)
        restoration.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) { InlineDiffView(raw) } } }
        fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        compose.waitUntil(5_000) { exists("inline-diff-line:0") }
        compose.onNodeWithTag("inline-diff-line:5").assertExists()
        compose.onNodeWithTag("inline-diff-line:6").assertDoesNotExist()
        compose.onNodeWithText("Show all").assertHasClickAction().performClick()
        compose.onNodeWithTag("inline-diff-line:19").assertExists()
        restoration.emulateSavedInstanceStateRestore()
        compose.waitUntil(5_000) { exists("inline-diff-line:19") }
        compose.onNodeWithText("Show less").performScrollTo().performClick()
        compose.onNodeWithTag("inline-diff-line:19").assertDoesNotExist()
    }
}
