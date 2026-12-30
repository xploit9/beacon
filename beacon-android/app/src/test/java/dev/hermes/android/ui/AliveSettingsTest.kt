package dev.hermes.android.ui

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The settings rows this slice builds (round 3, alive-settings: ideas 373, 374 and 379). The pages themselves are captured by
 * AliveSettingsShotsTest; this file holds the decisions a phone does not have to make.
 */
class AliveSettingsTest {
    /** Row 375: text that stands twice in a skill does not say where the change is. */
    @Test fun aChangedSkillOpensOnlyAtALineThatStandsOnce() {
        assertEquals("## B\nCheck the label.", changedPassage("## A\nSign in.\n\n## B\nCheck the label.", "Check the label."))
        assertEquals("", changedPassage("Check the label.\n\n## B\nCheck the label.", "Check the label."))
    }

    /** Row 374: the folders Hermes ships its skills in (skills/ in its source) are told apart by their glyph. */
    @Test fun eachCategoryHermesShipsHasItsOwnGlyph() {
        val shipped = listOf("apple", "autonomous-ai-agents", "creative", "devops", "email", "media", "note-taking", "productivity", "research", "social-media", "software-development", "web")
        val glyphs = shipped.map { HermesGlyphs.skillGlyph(it) }
        assertEquals("one glyph each", shipped.size, glyphs.distinct().size)
        assertEquals("none of them is the unknown glyph", false, HermesGlyphs.skillGlyph("a category Hermes invents later") in glyphs)
    }

    /** Row 373: Hermes' own words for a skill from the hub or a mounted folder carry a mark. */
    @Test fun aHubOrExternalSkillHasAnOriginMark() {
        assertEquals(HermesGlyphs.SkillOrigin.Installed, HermesGlyphs.skillOrigin("hub"))
        assertEquals(HermesGlyphs.SkillOrigin.Linked, HermesGlyphs.skillOrigin("external"))
    }

    /** 374: every skill category has exactly one glyph, an unknown category still gets one, and the mapping ignores case. */
    @Test fun everySkillCategoryHasExactlyOneGlyph() {
        val all = HermesGlyphs.categories.toList()
        assertEquals("each category is listed once", HermesGlyphs.SkillCategory.entries.size, all.size)
        assertEquals("no two categories share a glyph", all.size, all.map { it.second }.distinct().size)
        assertEquals(HermesGlyphs.SkillCategory.Code, HermesGlyphs.skillCategory("Code"))
        assertEquals(HermesGlyphs.SkillCategory.Mail, HermesGlyphs.skillCategory(" email "))
        assertEquals(HermesGlyphs.SkillCategory.Home, HermesGlyphs.skillCategory("Smart Home"))
        assertEquals(HermesGlyphs.SkillCategory.Other, HermesGlyphs.skillCategory("a category Hermes invents later"))
        assertEquals(HermesGlyphs.SkillCategory.Other, HermesGlyphs.skillCategory(""))
        assertEquals("case never changes the glyph", HermesGlyphs.skillGlyph("CODE"), HermesGlyphs.skillGlyph("code"))
        assertEquals("and neither does padding", HermesGlyphs.skillGlyph(" code "), HermesGlyphs.skillGlyph("code"))
    }

    /** 373: Hermes' provenance word picks the origin mark; the ordinary (bundled or unknown) case draws none. */
    @Test fun theOriginMarkOnlyShowsWhereItSaysSomething() {
        assertEquals(HermesGlyphs.SkillOrigin.Learned, HermesGlyphs.skillOrigin("learned"))
        assertEquals(HermesGlyphs.SkillOrigin.Installed, HermesGlyphs.skillOrigin("Installed"))
        assertEquals(HermesGlyphs.SkillOrigin.Linked, HermesGlyphs.skillOrigin(" linked "))
        assertNull("a bundled skill is the ordinary case", HermesGlyphs.skillOrigin("bundled"))
        assertNull("an empty provenance says nothing", HermesGlyphs.skillOrigin(""))
        assertNull("so does a word this build does not know", HermesGlyphs.skillOrigin("something-new"))
        val marks = HermesGlyphs.origins.toList()
        assertEquals("each origin is listed once", HermesGlyphs.SkillOrigin.entries.size, marks.size)
        assertEquals("no two origins share a mark", marks.size, marks.map { it.second }.distinct().size)
        // Every origin has its TalkBack word, and none of them is blank.
        HermesGlyphs.SkillOrigin.entries.forEach { origin ->
            assertTrue("$origin has a word", skillOriginLabel(origin).isNotBlank())
        }
        assertEquals("each origin reads differently", HermesGlyphs.SkillOrigin.entries.size, HermesGlyphs.SkillOrigin.entries.map { skillOriginLabel(it) }.distinct().size)
    }

    /** 379: the page stays quiet until 80% of the document's limit, and Hermes stops adding at 100%. */
    @Test fun memoryWarnsFromEightyPercentAndIsFullAtItsLimit() {
        assertEquals(MemoryFill.Room, memoryFill(0, 100))
        assertEquals(MemoryFill.Room, memoryFill(79, 100))
        assertEquals("80% is where the page starts saying so", MemoryFill.AlmostFull, memoryFill(80, 100))
        assertEquals(MemoryFill.AlmostFull, memoryFill(99, 100))
        assertEquals("a document at its limit is full", MemoryFill.Full, memoryFill(100, 100))
        assertEquals("and one over it stays full", MemoryFill.Full, memoryFill(1_500, 100))
        assertEquals("a limit Hermes did not send never warns", MemoryFill.Room, memoryFill(10_000, 0))
        // The fill and the length counter are the same 80% rule, so the page never shows one without the other.
        for (length in 0..120) {
            assertEquals("length $length agrees with the counter", memoryFill(length, 100) != MemoryFill.Room, memoryCounterVisible(length, 100))
        }
    }

    /** 379: the ring reads the document's own fill, which is what turns the kit's ring amber and then red. */
    @Test fun theFillRingReadsTheDocumentsOwnFraction() {
        assertEquals(.8f, memoryFraction(80, 100), .0001f)
        assertEquals(1f, memoryFraction(120, 100), .0001f)
        assertEquals(0f, memoryFraction(0, 100), .0001f)
        assertEquals("no limit means no fill to draw", 0f, memoryFraction(80, 0), .0001f)
        assertTrue("80% already reads amber", abs(beaconMeterFraction(memoryFraction(80, 100)) - .8f) < .0001f)
        assertEquals(BeaconState.Attention, beaconMeterState(memoryFraction(80, 100)))
        assertEquals(BeaconState.Error, beaconMeterState(memoryFraction(100, 100)))
    }
}
