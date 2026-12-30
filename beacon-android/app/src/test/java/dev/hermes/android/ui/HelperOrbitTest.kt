package dev.hermes.android.ui

import dev.hermes.android.HelpersAtWork
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 22: where each helper's dust stands, from the time alone. */
class HelperOrbitTest {
    private fun at(vararg running: String, faded: Set<String> = emptySet()) = HelpersAtWork(running.toList(), faded)
    private fun names(count: Int) = Array(count) { "helper-$it" }

    @Test fun aHelperGathersOutOfTheBallAndGoesRoundAtOnePace() {
        val mote = orbitAfter(emptyList(), at("one"), now = 5f, moments = true).single()
        assertEquals(0f, moteReach(mote, 5f), .001f)
        assertEquals(0f, moteAlpha(mote, 5f), .001f)
        assertEquals(1f, moteReach(mote, 5f + ORBIT_GATHER), .001f)
        assertEquals(1f, moteAlpha(mote, 5f + ORBIT_GATHER), .001f)
        assertEquals(2 * PI.toFloat(), moteAngle(mote, 5f + ORBIT_ROUND) - moteAngle(mote, 5f), .01f)
        // The place comes from the time, so a slow phone draws fewer frames of the same round: ten long frames end where a hundred short ones do.
        assertEquals((1..10).fold(0f) { t, _ -> t + frameSeconds(400_000_000L) }, (1..100).fold(0f) { t, _ -> t + frameSeconds(40_000_000L) }, .001f)
    }

    @Test fun twoStandOppositeEachOtherAndSixShareTheRing() {
        val two = orbitAfter(emptyList(), at("one", "two"), 0f, moments = true)
        assertEquals(PI.toFloat(), abs(moteAngle(two[0], 3f) - moteAngle(two[1], 3f)), .01f)
        val six = orbitAfter(emptyList(), at(*names(6)), 0f, moments = true).map { moteAngle(it, 0f) }.sorted()
        six.zipWithNext { a, b -> assertEquals(PI.toFloat() / 3, b - a, .01f) }
    }

    @Test fun oneThatIsDoneRejoinsTheBallWithoutAJump() {
        val before = orbitAfter(emptyList(), at("one"), 0f, moments = true)
        // It ends while it is still on its way out.
        val end = ORBIT_GATHER / 3
        val left = orbitAfter(before, at(), end, moments = true).single()
        assertFalse(left.fades)
        assertEquals(moteReach(before.single(), end), moteReach(left, end), .001f)
        assertEquals(moteAlpha(before.single(), end), moteAlpha(left, end), .001f)
        val way = (0..10).map { moteReach(left, end + ORBIT_REJOIN * it / 10) }
        way.zipWithNext { a, b -> assertTrue("it only comes closer: $way", b <= a) }
        assertEquals(0f, way.last(), .001f)
        assertTrue(orbitAfter(listOf(left), at(), end + ORBIT_REJOIN + .01f, moments = true).isEmpty())
    }

    @Test fun aFailedOneFadesWhereItIs() {
        val before = orbitAfter(emptyList(), at("one"), 0f, moments = true)
        val left = orbitAfter(before, at(faded = setOf("one")), 10f, moments = true).single()
        assertTrue(left.fades)
        val lights = (0..10).map { moteAlpha(left, 10f + ORBIT_FADE * it / 10) }
        lights.zipWithNext { a, b -> assertTrue("it only dims: $lights", b < a) }
        assertEquals(0f, lights.last(), .001f)
        for (step in 0..10) assertEquals("it neither spreads nor comes closer", 1f, moteReach(left, 10f + ORBIT_FADE * step / 10), .001f)
        assertTrue(left.gone(10f + ORBIT_FADE + .01f))
    }

    @Test fun oneWhoseFailureIsToldLateStopsOnItsWayAndFades() {
        val running = orbitAfter(emptyList(), at("one"), 0f, moments = true)
        val done = orbitAfter(running, at(), 10f, moments = true)
        // The roster dropped it first; a third of the way in, the chat says that it failed.
        val told = 10f + ORBIT_REJOIN / 3
        val failed = orbitAfter(done, at(faded = setOf("one")), told, moments = true).single()
        assertTrue("it fades after all", failed.fades)
        assertEquals("without a jump", moteReach(done.single(), told), moteReach(failed, told), .001f)
        assertEquals("it comes no closer", moteReach(failed, told), moteReach(failed, told + ORBIT_FADE / 2), .001f)
        assertEquals(1f, moteAlpha(failed, told), .001f)
        assertEquals(.5f, moteAlpha(failed, told + ORBIT_FADE / 2), .001f)
        // Told again, it does not start over.
        assertEquals(failed, orbitAfter(listOf(failed), at(faded = setOf("one", "two")), told + 1f, moments = true).single())
    }

    @Test fun sixAreDrawnTheRestIsANumberAndAFreePlaceIsTaken() {
        val eight = names(8)
        val drawn = orbitAfter(emptyList(), at(*eight), 0f, moments = true)
        assertEquals(eight.take(6), drawn.map { it.id })
        assertEquals(listOf("", "", "", "+1", "+2"), listOf(0, 1, 6, 7, 8).map { helperCount(it, still = false) })
        // The third is done: its place is taken only once its dust is in the ball.
        val rest = at(*(eight.toList() - "helper-2").toTypedArray())
        val leaving = orbitAfter(drawn, rest, 10f, moments = true)
        assertEquals(6, leaving.size)
        val after = orbitAfter(leaving, rest, 10f + ORBIT_REJOIN + .01f, moments = true)
        assertEquals(6, after.size)
        assertEquals(drawn[2].place, after.single { it.id == "helper-6" }.place)
        (drawn - drawn[2]).forEach { assertTrue("$it keeps its place", it in after) }
    }

    @Test fun withoutMomentsTheyStandOrAreGone() {
        val standing = orbitAfter(emptyList(), at("one", "two"), 0f, moments = false)
        standing.forEach { assertEquals(1f, moteReach(it, 0f), .001f); assertEquals(1f, moteAlpha(it, 0f), .001f) }
        assertEquals(listOf("two"), orbitAfter(standing, at("two", faded = setOf("one")), 0f, moments = false).map { it.id })
    }

    @Test fun stillSaysThemAllInOneNumber() {
        assertEquals(listOf("", "1", "2", "8"), listOf(0, 1, 2, 8).map { helperCount(it, still = true) })
    }

    @Test fun theOneLineIsSaidInEveryLanguage() {
        val file = listOf("", "app/", "beacon-android/app/").map { File(it + "src/main/assets/native-locales.json") }.first { it.isFile }
        val catalog = JSONObject(file.readText())
        val line = "{n} helpers at work"
        fun said(language: String, count: Int, form: String) = pluralText(catalog.getJSONObject(language), line, count, Locale.forLanguageTag(language), category = form)
        val languages = catalog.keys().asSequence().toList()
        assertEquals(16, languages.size)
        for (language in languages) {
            assertTrue(language, catalog.getJSONObject(language).optString("$line|one").isNotBlank())
            assertTrue(language, "7" in said(language, 7, "many"))
            if (language != "en") assertFalse(language, "helpers" in said(language, 7, "many"))
        }
        assertEquals("3 помощника за работой", said("ru", 3, "few"))
        assertEquals("2 pomocnicy pracują", said("pl", 2, "few"))
        assertEquals("4 pomocníci pracují", said("cs", 4, "few"))
        assertEquals("مساعدان يعملان", said("ar", 2, "two"))
        assertEquals("1 helper at work", pluralText(EmptyUiStrings, line, 1, Locale.ENGLISH, category = "one"))
        assertEquals("2 helpers at work", pluralText(EmptyUiStrings, line, 2, Locale.ENGLISH, category = "other"))
    }
}
