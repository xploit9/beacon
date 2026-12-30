package dev.hermes.android.data

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 422: the Constellation's sky. Sizes are dp, so one dp is one pixel here. */
class LearningSkyTest {
    private val notes = listOf(
        "Maya prefers simple answers with a clear recommendation first", "Window cleaner comes every second Tuesday", "Maya is vegetarian",
        "Maya's inbox, calendar and travel plans live in one place", "Rents a flat near the harbour", "Short", "User prefers concise replies",
    )
    private val arabicNotes = listOf(
        "تفضل ليلى الردود القصيرة والواضحة", "عامل النظافة يأتي كل ثلاثاء", "ليلى نباتية", "تسكن قرب الميناء", "تحب القهوة صباحا بلا سكر",
    )

    private fun graph(count: Int, labels: List<String> = notes): NativeLearningGraph {
        val skills = (count / 8).coerceAtLeast(1)
        val nodes = List(count) { index ->
            if (index < skills) NativeLearningNode("skill-$index", "structured-output-$index", "skill", "work", useCount = index * 3)
            else NativeLearningNode("memory:memory:$index:abc", labels[index % labels.size], "memory", "memory", useCount = 0)
        }
        return NativeLearningGraph(nodes, nodes.drop(skills).filterIndexed { index, _ -> index % 3 > 0 }.mapIndexed { index, node -> NativeLearningEdge(node.id, "skill-${index % skills}") })
    }

    private fun sky(graph: NativeLearningGraph, width: Float, height: Float, text: Float = 1f) =
        learningGraphLayout(graph, width, height, dp = 1f, lineHeight = 14f * text) { it.length * 6.2f * text }

    private fun apart(boxes: List<Rect>) = boxes.indices.none { a -> (0 until a).any { boxes[a].deflate(.01f).overlaps(boxes[it]) } }

    @Test fun motionChangesSettleEvenAnUnloadedSkyWithoutResettingTheEntrance() {
        val source = java.io.File("src/main/java/dev/hermes/android/ui/NativeLearningGraphUi.kt").readText()
        val entrance = source.substringAfter("var progress by rememberSaveable(scope)", "").substringBefore("val scheme")
        assertTrue(entrance.contains("LaunchedEffect(scope, ready, motion)"))
        assertTrue(entrance.substringBefore("if (!ready").contains("if (!motion) progress = 1f"))
    }

    @Test fun nothingLiesOnAnythingElse() {
        for (labels in listOf(notes, arabicNotes)) for (count in listOf(1, 5, 21, 60, 200)) for (text in listOf(1f, 2f))
            for ((width, height) in listOf(360f to 340f, 411f to 600f, 724f to 500f, 379f to 108f)) {
                val case = "$count stars, $width x $height, text $text"
                val sky = sky(graph(count, labels), width, height, text)
                val card = Rect(0f, 0f, width, height).inflate(.01f)
                val taps = sky.stars.map { Rect(it.center, sky.tap / 2) }
                val written = sky.stars.filter { it.labelBox != null }
                assertEquals(case, count, sky.stars.map { it.node.id }.distinct().size)
                assertTrue("$case: tap areas", apart(taps))
                assertTrue("$case: inside the card", (taps + written.mapNotNull { it.labelBox }).all { it.left >= card.left && it.top >= card.top && it.right <= card.right && it.bottom <= card.bottom })
                assertTrue("$case: names apart", apart(written.mapNotNull { it.labelBox }))
                assertTrue("$case: no name on a star", written.none { named -> val box = named.labelBox!!; sky.stars.any { it != named && Rect(it.center, 10f).overlaps(box) || Rect(it.center, it.radius).overlaps(box) } })
                assertTrue("$case: no line through a name", sky.links.none { (from, to) ->
                    (0..200).map { lerp(from, to, it / 200f) }.any { at -> written.any { at in it.labelBox!! } }
                })
            }
    }

    @Test fun theSkyFillsItsCardAndNamesWhatItCan() {
        val sky = sky(graph(21), 379f, 560f)
        assertEquals("a full tap area each", LearningTapDp, sky.tap, 0f)
        assertTrue("to every side", sky.stars.minOf { it.center.x } < 80f && sky.stars.maxOf { it.center.x } > 299f && sky.stars.minOf { it.center.y } < 80f && sky.stars.maxOf { it.center.y } > 480f)
        assertTrue("skills always named", sky.stars.all { it.node.kind != "skill" || it.labelBox != null })
        assertEquals("the same sky each time", sky, sky(graph(21), 379f, 560f))
    }

    @Test fun aSkyTooFullForItsCardGrowsUntilEveryStarHasItsTapArea() {
        for (count in listOf(5, 21, 60, 200)) for (width in listOf(320f, 379f, 692f)) {
            val height = learningGraphHeight(count, width, LearningCellDp)
            assertEquals("$count in $width", LearningTapDp, sky(graph(count), width, height).tap, .01f)
        }
    }

    /** A note takes the free place nearest to its skill, so no line runs down the sky past other stars. */
    @Test fun aNoteStandsNearItsSkill() {
        for (count in listOf(21, 60, 200)) for (width in listOf(379f, 692f)) {
            val graph = graph(count)
            val sky = sky(graph, width, maxOf(520f, learningGraphHeight(count, width, LearningCellDp)))
            val at = sky.stars.associate { it.node.id to it.center }
            val far = graph.edges.maxOf { (at.getValue(it.source) - at.getValue(it.target)).getDistance() }
            assertTrue("$count in $width: $far", far <= if (count == 21) 330f else 200f)
            for (text in listOf(1f, 2f)) assertEquals("$count in $width, text $text: skills without a name", 0, sky(graph, width, maxOf(460f, learningGraphHeight(count, width, LearningCellDp * (1 + text) / 2)), text)
                .stars.count { it.node.kind == "skill" && it.labelBox == null })
            assertTrue("$count in $width: skills inside", sky.stars.filter { it.node.kind == "skill" }.all { it.center.x > 52f && it.center.x < width - 52f })
        }
    }

    /** A crowd of skills retries placement; each name is measured once and a retry that cannot change the order stops. */
    @Test fun crowdedNamesAreMeasuredOnce() {
        val graph = NativeLearningGraph(List(12) { index -> NativeLearningNode("skill-$index", "structured-output-$index", "skill", "work", useCount = index) })
        val measured = mutableMapOf<String, Int>()
        val sky = learningGraphLayout(graph, 120f, 320f, dp = 1f, lineHeight = 14f) { label ->
            measured[label] = measured.getOrDefault(label, 0) + 1
            88f
        }
        assertEquals(12, sky.stars.size)
        assertTrue("only the skills that fit get a name", sky.stars.any { it.labelBox == null })
        assertTrue("every name is measured once: $measured", measured.isNotEmpty() && measured.values.all { it == 1 })
    }

    @Test fun aSkyOfLoneStarsPlacesEachOne() {
        val nodes = List(500) { index -> NativeLearningNode("memory:memory:$index:${"%012x".format(index)}", "Lone note $index", "memory", "memory", useCount = 0) }
        val sky = learningGraphLayout(NativeLearningGraph(nodes), 379f, learningGraphHeight(500, 379f, LearningCellDp), dp = 1f, lineHeight = 14f, measure = null)
        assertEquals(500, sky.stars.size)
        assertEquals(500, sky.stars.map { it.center }.distinct().size)
    }
}
