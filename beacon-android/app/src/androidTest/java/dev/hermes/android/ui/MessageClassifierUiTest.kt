package dev.hermes.android.ui

import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.util.LruCache
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import android.view.textclassifier.TextLinks
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** Row 260: the on-device classifier and the calendar insert intent on a real Android runtime. */
class MessageClassifierUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aCalendarEntityCarriesPrefilledEventExtras() {
        val zone = ZoneId.of("America/Los_Angeles")
        val target = requireNotNull(messageDateTarget("14 Dec 2026", zone, LocalDate.of(2026, 12, 14)))
        val intent = messageLinkIntent(target)
        assertEquals(Intent.ACTION_INSERT, intent.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, intent.data)
        assertEquals(target.beginMs, intent.getLongExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1L))
        assertEquals(target.endMs, intent.getLongExtra(CalendarContract.EXTRA_EVENT_END_TIME, -1L))
        assertTrue(intent.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false))
        val timed = requireNotNull(messageDateTarget("14 Dec 2026 at 3 pm", zone, LocalDate.of(2026, 12, 14)))
        val timedIntent = messageLinkIntent(timed)
        assertEquals(requireNotNull(timed.beginMs) + 3_600_000L, timed.endMs)
        assertFalse(timedIntent.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false))
        val destination = messageLinkTargetForDestination(target.uri)
        assertNotNull(destination)
        assertEquals(Intent.ACTION_INSERT, messageLinkIntent(destination!!).action)
    }

    @Test fun theReplyLinksCacheReturnsTheStoredResult() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val key = ReplyMessageLinksCacheKey("Call +1 202 555 0100 on 14 Dec 2026", ZoneId.of("America/Los_Angeles"), LocalDate.of(2026, 12, 14))
        val first = cachedClassifiedMessageLinks(context, key)
        assertSame(first, cachedClassifiedMessageLinks(context, key))
    }

    @Test fun aCachedReplyPaintsItsStoredLinksWithoutReclassification() {
        val text = "Synthetic cached reply"
        val zone = ZoneId.systemDefault()
        val key = ReplyMessageLinksCacheKey(text, zone, LocalDate.now(zone))
        val sentinel = MessageLink(MessageLinkKind.EMAIL, text, 0, text.length,
            MessageLinkTarget("dev.hermes.test.CACHED", "https://example.com/cached"))
        val delegate = Class.forName("dev.hermes.android.ui.MessageLinkifyKt")
            .getDeclaredField("replyMessageLinksCache\$delegate").apply { isAccessible = true }.get(null) as Lazy<*>
        @Suppress("UNCHECKED_CAST")
        val cache = delegate.value as LruCache<ReplyMessageLinksCacheKey, List<MessageLink>>
        var clicked: MessageLink? = null
        cache.put(key, listOf(sentinel))
        try {
            compose.setContent { MaterialTheme { FinishedPlainText(text, onOpen = { clicked = it }) } }
            compose.onNodeWithTag("finished-reply-text").performClick()
            compose.runOnIdle { assertEquals(sentinel, clicked) }
        } finally {
            cache.remove(key)
        }
    }

    @Test fun wordsWithoutADigitAreNotSentToTheClassifier() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(TextClassificationManager::class.java)
        val asked = mutableListOf<String>()
        manager.setTextClassifier(object : TextClassifier {
            override fun getMaxGenerateLinksTextLength() = 10_000
            override fun generateLinks(request: TextLinks.Request): TextLinks {
                asked += request.text.toString()
                return TextLinks.Builder(request.text.toString()).build()
            }
        })
        try {
            classifiedMessageLinks(context, "A table cell with words only")
            classifiedMessageLinks(context, "Meet Fri 3 pm")
        } finally {
            manager.setTextClassifier(null)
        }
        assertEquals(listOf("Meet Fri 3 pm"), asked)
    }

    @Test fun theOnDeviceClassifierFindsATimeLinkWhenItsProviderIsPresent() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Assume.assumeTrue("No on-device text classifier provider is installed on this emulator", hasOnDeviceTextClassifier(context))
        val links = withContext(Dispatchers.Default) { classifiedMessageLinks(context, "Meet Fri 3 pm") }
        assertTrue("The emulator classifier did not report the date/time link: $links", links.any { it.kind == MessageLinkKind.DATE })
    }

    @Test fun aFinishedPlainReplyStillDrawsItsLinks() {
        var clicked: MessageLinkKind? = null
        compose.setContent { MaterialTheme { FinishedPlainText("Call +1 202 555 0100", onOpen = { clicked = it.kind }) } }
        compose.onNodeWithTag("finished-reply-text").performClick()
        compose.runOnIdle { assertEquals(MessageLinkKind.PHONE, clicked) }
    }

    /** The clock stands still after the first frame, so only what that frame draws can be found. */
    @Test fun aFinishedMarkdownReplyShowsItsWordsOnTheFirstFrameWhileItsLinksAreStillLookedUp() {
        val vm = compose.runOnUiThread {
            ViewModelProvider(compose.activity, viewModelFactory { initializer { BeaconViewModel(ApplicationProvider.getApplicationContext(), SavedStateHandle()) } })[BeaconViewModel::class.java]
        }
        val stamp = System.nanoTime()
        val prepared = "**Prepared** reply $stamp"
        val unprepared = "**Unprepared** reply $stamp"
        prepareBubbles(listOf(prepared))
        compose.mainClock.autoAdvance = false
        compose.setContent { BeaconTheme { Column { Markdown(prepared, vm, finishedReply = true); Markdown(unprepared, vm, finishedReply = true) } } }
        assertTrue("control: a reply nobody prepared is still empty on this frame",
            compose.onAllNodesWithText("Unprepared reply $stamp", substring = true).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Prepared reply $stamp", substring = true).assertIsDisplayed()
    }

    /** The date before the file's link becomes a link too once the reply is finished; the open file is still the one that was tapped, also after a fold. */
    @Test fun anOpenFileStaysWhenADateBeforeItBecomesALink() {
        val vm = compose.runOnUiThread {
            ViewModelProvider(compose.activity, viewModelFactory { initializer { BeaconViewModel(ApplicationProvider.getApplicationContext(), SavedStateHandle()) } })[BeaconViewModel::class.java]
        }
        val text = "On 14 Dec 2026: [the report](/home/example/report-${System.nanoTime()}.pdf)"
        val finished = mutableStateOf(false)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { BeaconTheme { Markdown(text, vm, Scope("https://example.com", "owner", "default", "chat-link"), finishedReply = finished.value) } }
        fun awaitLinks(count: Int) = compose.waitUntil(10_000) {
            compose.onAllNodesWithText("On 14 Dec 2026", substring = true).fetchSemanticsNodes().singleOrNull()
                ?.config?.get(SemanticsProperties.Text)?.sumOf { it.getLinkAnnotations(0, it.length).size } == count
        }
        fun assertReportOpen(why: String) = assertEquals(why, 1,
            compose.onAllNodes(hasText("the report") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size)
        awaitLinks(1)
        compose.onNodeWithText("On 14 Dec 2026", substring = true).performFirstLinkClick()
        compose.waitForIdle()
        assertReportOpen("control: the tap opens the report")
        compose.runOnIdle { finished.value = true }
        awaitLinks(2)
        assertReportOpen("the date is a link now, the report is still open")
        restoration.emulateSavedInstanceStateRestore()
        awaitLinks(2)
        assertReportOpen("after a fold")
    }

    private fun hasOnDeviceTextClassifier(context: Context): Boolean {
        val classifier = runCatching { context.getSystemService(TextClassificationManager::class.java)?.textClassifier }.getOrNull() ?: return false
        if (classifier === TextClassifier.NO_OP) return false
        return runCatching { classifier.maxGenerateLinksTextLength > 0 }.getOrDefault(false)
    }
}
