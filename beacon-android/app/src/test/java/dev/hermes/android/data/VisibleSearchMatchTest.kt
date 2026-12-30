package dev.hermes.android.data

import dev.hermes.android.Message
import dev.hermes.android.ui.ChatFindResult
import dev.hermes.android.ui.buildChatFindResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The check that a search hit lies in words the owner can see reads the query the way Hermes' message search does. */
class VisibleSearchMatchTest {
    private val text = SearchText("What color is the Square in this image")

    @Test fun marksThatMakeAnotherLetterStillCount() {
        for ((text, query) in listOf("\u304C" to "\u304B", "\u0E01\u0E35" to "\u0E01\u0E34", "\u0915\u093F" to "\u0915\u093E")) {
            assertFalse(SearchQuery(query).matches(SearchText(text)))
            assertFalse(SearchQuery(query, history = true).matches(SearchText(text)))
            assertEquals(emptyList<IntRange>(), SearchQuery(query).ranges(SearchText(text)))
        }
        assertEquals("the plain kana after the voiced one", listOf(1..1), SearchQuery("\u304B").ranges(SearchText("\u304C\u304B")))
        assertEquals("\u0E01 is found while its vowel is still being typed", listOf(0..0), SearchQuery("\u0E01").ranges(SearchText("\u0E01\u0E35")))
        assertTrue("Alef with and without its hamza", SearchQuery("\u0627\u062D\u0645\u062F").matches(SearchText("\u0623\u062D\u0645\u062F")))
    }

    @Test fun bothFindModesFoldAccentsAndKeepOriginalHighlightOffsets() {
        for ((text, query) in listOf("café" to "CAFE", "مَرْحَبًا" to "مرحبا", "Grün" to "grun", "Straße" to "STRAẞE", "Cafe\u0301" to "cafe")) {
            assertTrue(SearchQuery(query).matches(SearchText(text)))
            assertTrue(SearchQuery(query, history = true).matches(SearchText(text)))
            assertTrue(SearchQuery(text, history = true).matches(SearchText(query)))
            assertEquals(listOf(3 until 3 + text.length), SearchQuery(query).ranges(SearchText("🌙 $text!")))
            assertEquals(listOf(3 until 3 + text.length), dev.hermes.android.ui.historyMatchRanges("🌙 $text!", query))
        }
    }

    /** The bar says "No matches" for the word its search answered, never for one still being looked for. */
    @Test fun aWordNotSearchedYetIsNotCountedAsNoMatches() {
        assertEquals("", ChatFindResult("cat", emptyList()).barWord("dog"))
        assertEquals("dog", ChatFindResult("dog", emptyList()).barWord("dog"))
        assertEquals("cat", ChatFindResult("cat", listOf("m1")).barWord("dog"))
        assertEquals("", ChatFindResult("cat", listOf("m1")).barWord(""))
    }

    @Test fun aFailedTurnIsFoundInTheTranslatedWordsItsBubbleShows() = runBlocking {
        val notice = Message("failed", "assistant", "The model failed.", displayKind = "failed_turn")
        val shown = "The model could not answer."
        val translate: (String) -> String = { if (it == notice.text) shown else it }
        suspend fun result(query: String) = buildChatFindResult(
            listOf(IndexedValue(0, notice)), emptyMap(), emptyMap(), emptyList(), query, translate = translate,
        )

        val hit = result("could not answer")
        assertEquals(listOf("failed"), hit.ids)
        assertEquals(listOf("could not answer"), hit.marks.getValue(shown).map { shown.substring(it) })
        assertEquals("raw English words are not in the bubble", emptyList<String>(), result("model failed").ids)
    }

    @Test fun finishedFindOwnsMatchingTermsAndCallExpansion() {
        val chat = java.io.File("src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText()
        assertTrue(chat.contains("ChatFindResult"))
        assertFalse(chat.contains("searchExpanded = findHit != FindHit.None && foundHits.first == findQuery"))
    }

    @Test fun previewOffsetsDoNotBuildAnEntireRangesMap() {
        val source = java.io.File("src/main/java/dev/hermes/android/data/HistorySearch.kt").readText()
        val excerpt = source.substringAfter("fun excerpt(text: SearchText): String", "").substringBefore("internal class SearchText")
        assertTrue(excerpt.contains("text.originalOffset("))
        assertFalse(excerpt.contains(".ranges("))
    }

    @Test fun handedOverTermsAndLiteralFindUseTheSameRangesAsTheirMatch() {
        val words = "🌙 Invoice at the harbour\n   light with a receipt"
        val text = SearchText(words)
        val terms = SearchQuery("invoice \"harbour light\" receip*", history = true)
        assertTrue(terms.matches(text, every = true))
        assertEquals(listOf("Invoice", "harbour\n   light", "receip"), terms.ranges(text).map { words.substring(it) })
        val literal = SearchQuery("with a receipt")
        assertTrue(literal.matches(text))
        assertEquals(listOf("with a receipt"), literal.ranges(text).map { words.substring(it) })
        assertFalse(SearchQuery("invoice receip*").matches(text))
        val accents = SearchText("x \u0301  harbour\n light")
        assertEquals(listOf("harbour\n light"), SearchQuery("\"harbour light\"", history = true).ranges(accents).map { accents.original.substring(it) })
        val late = SearchText("earlier words ".repeat(30) + "harbour light")
        assertTrue(SearchQuery("\u0301 harbour", history = true).excerpt(late).endsWith("harbour light"))
    }

    @Test fun aTermIsReadWithoutCaseAndAnyOfTheTermsKeepsTheHit() {
        assertTrue(SearchQuery("square", history = true).matches(text))
        assertTrue(SearchQuery("COLOR square", history = true).matches(text))
        // Hermes relaxes a query nothing matched to ANY of its terms (hermes_state_search._or_relaxed_query), so one visible term is enough.
        assertTrue(SearchQuery("color rectangle", history = true).matches(text))
        // A hit whose words are only in Hermes' own note has none of them in what the owner sees.
        assertFalse(SearchQuery("rectangle circle", history = true).matches(text))
    }

    @Test fun aPrefixWildcardAndAQuotedPhraseAreRead() {
        assertTrue(SearchQuery("squ*", history = true).matches(text))
        assertTrue(SearchQuery("\"color is the\"", history = true).matches(text))
        assertFalse(SearchQuery("\"color the is\"", history = true).matches(text))
    }

    @Test fun orAcceptsAnyTermAndNotIsNotAskedFor() {
        assertTrue(SearchQuery("rectangle OR square", history = true).matches(text))
        assertFalse(SearchQuery("rectangle OR circle", history = true).matches(text))
        assertTrue(SearchQuery("square NOT circle", history = true).matches(text))
    }

    @Test fun aQueryWithNoTermsAsksForNothing() {
        assertTrue(SearchQuery("  ", history = true).matches(text))
        assertTrue(SearchQuery("*", history = true).matches(text))
    }

    /** R9 Should 2: Hermes turns `+{}():"^@/#&|~[]<>,;!?$=\'` into spaces before it searches (hermes_state_search._FTS5_SPECIAL_CHARS), so `invoice?` finds "Where is the invoice". */
    @Test fun punctuationHermesStripsIsNotPartOfTheTerm() {
        val own = SearchText("Where is the invoice")
        assertTrue(SearchQuery("invoice?", history = true).matches(own))
        assertTrue(SearchQuery("Hi,", history = true).matches(SearchText("Hi there")))
        assertTrue(SearchQuery("what time!", history = true).matches(SearchText("what time is it")))
        assertTrue(SearchQuery("plan/tomorrow", history = true).matches(SearchText("the plan for tomorrow")))
        assertTrue(SearchQuery("it's", history = true).matches(SearchText("it's fine")))
        // Only the stripped characters go; a hit that holds none of the cleaned terms still has nothing visible.
        assertFalse(SearchQuery("receipt?", history = true).matches(own))
    }

    @Test fun aRelaxedMultiWordQueryKeepsAnyVisibleTerm() {
        val own = SearchText("Where is the invoice")
        assertTrue(SearchQuery("invoice receipt", history = true).matches(own))
        assertTrue(SearchQuery("receipt, invoice?", history = true).matches(own))
        assertFalse(SearchQuery("receipt refund", history = true).matches(own))
    }

    @Test fun aQuotedPhraseKeepsItsPunctuationAsHermesHoldsQuotedPhrasesApart() {
        assertTrue(SearchQuery("\"the invoice? Yes\"", history = true).matches(SearchText("Is this the invoice? Yes")))
        assertFalse(SearchQuery("\"the invoice? Yes\"", history = true).matches(SearchText("Is this the invoice yes")))
    }

    /** Row 107: the query History handed to Find is read by History's rule; the same words typed into Find stay a phrase. */
    @Test fun findReadsAHandedOverSearchAsHistoryDid() {
        val row = SearchText("The invoice from Tuesday needs a receipt")
        fun handed(query: String) = SearchQuery(query, history = true).matches(row)
        assertTrue("several words", handed("receipt invoice"))
        assertFalse("typed, they are a phrase", SearchQuery("receipt invoice").matches(row))
        assertTrue("a quoted phrase", handed("\"from Tuesday\""))
        assertFalse("a quoted phrase the other way round", handed("\"Tuesday from\""))
        assertFalse("the term after NOT is not looked for", handed("refund NOT receipt"))
        assertTrue("a prefix", handed("invo*"))
        assertTrue("punctuation", handed("receipt?"))
        assertTrue("typed punctuation is still literal", SearchQuery("why?").matches(SearchText("why? because")))
    }

    /** Row 107: as Hermes, the rows with all the words; a newer row with only a common one is not where the search opens. */
    @Test fun aHandedOverSearchKeepsTheRowsWithAllItsWords() = runBlocking {
        val rows = listOf(
            Message("invoice", "user", "The invoice for Tuesday is paid"),
            Message("calendar", "assistant", "the calendar is clear"),
            Message("blank", "assistant", ""),
        ).withIndex().toList()
        suspend fun found(query: String, handedOver: Boolean = true) =
            buildChatFindResult(rows, emptyMap(), emptyMap(), emptyList(), query, handedOver).ids

        assertEquals(listOf("invoice"), found("the invoice for Tuesday"))
        assertEquals("no row has them all, so any word", listOf("invoice", "calendar"), found("the refund"))
        assertEquals("typed, a phrase", emptyList<String>(), found("invoice Tuesday", handedOver = false))
        assertEquals(listOf("calendar"), found("the calendar", handedOver = false))
        assertEquals("a blank row never matches", listOf("invoice", "calendar"), found("NOT receipt"))
    }
}
