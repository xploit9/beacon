package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * Row 379 on a device: from 80% of its limit a document says how full it is, the kit's ring carries the same fraction, and the
 * count the ring cannot be read to sits beside it. A document at its limit drops the count, because nothing is left in it.
 */
class AliveSettingsRowsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private val note = "Prefers short replies. § Keeps calls before 18:00. § Works from Dubai on weekdays."

    private fun screen(document: NativeMemoryDocument) {
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                NativeLocalization("en") {
                    Surface(Modifier.fillMaxSize()) {
                        NativeMemoryScreen(
                            state = NativeMemoryState(scope = "me", documents = listOf(document)),
                            onEdit = {}, onDraft = {}, onSave = {}, onCancel = {},
                        )
                    }
                }
            }
        }
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun showsTag(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** 379: 88% of the limit is amber, says "Almost full", and shows the count the ring stands for. */
    @Test
    fun aNearlyFullDocumentSaysHowFullItIs() = withClientlessVm(compose) { _ ->
        val limit = note.length * 100 / 88
        screen(NativeMemoryDocument("memory", note, "r1", true, limit))
        awaitTag("memory-fill-memory")
        assertTrue("the kit's ring draws the fill", showsTag("beacon-ring"))
        assertTrue("the word says nearly full", shows("Almost full"))
        assertTrue("the count the ring cannot be read to is beside it", shows("${note.length} / $limit"))
    }

    /** 379: a document at its limit says the full word in red, beside its count. */
    @Test
    fun aFullDocumentSaysItBesideItsCount() = withClientlessVm(compose) { _ ->
        screen(NativeMemoryDocument("memory", note, "r1", true, note.length))
        awaitTag("memory-fill-memory")
        assertTrue("the word says full", shows("Memory full"))
        assertTrue("the count stands beside it", shows("${note.length} / ${note.length}"))
    }

    /** 379: a document with room left says nothing, so the page stays quiet until the limit is close. */
    @Test
    fun aDocumentWithRoomSaysNothing() = withClientlessVm(compose) { _ ->
        screen(NativeMemoryDocument("memory", note, "r1", true, note.length * 2))
        awaitTag("memory-document")
        assertTrue("no fill row under 80%", !showsTag("memory-fill-memory"))
    }
}
