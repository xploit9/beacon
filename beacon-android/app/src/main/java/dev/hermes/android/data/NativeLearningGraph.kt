package dev.hermes.android.data

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import dev.hermes.android.core.string
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min

data class NativeLearningNode(
    val id: String,
    val label: String,
    val kind: String,
    val category: String,
    val useCount: Int,
    val memorySource: String = "",
    val timestamp: Long? = null,
    val pinned: Boolean = false,
)

data class NativeLearningEdge(val source: String, val target: String)

data class NativeLearningGraph(
    val nodes: List<NativeLearningNode> = emptyList(),
    val edges: List<NativeLearningEdge> = emptyList(),
) {
    val skills: Int get() = nodes.count { it.kind == "skill" }
    val notes: Int get() = nodes.count { it.kind == "memory" }
}

internal fun parseLearningGraph(response: JSONObject): NativeLearningGraph {
    val rows = response.optJSONArray("nodes")
    val nodes = (0 until (rows?.length() ?: 0)).mapNotNull { index ->
        val row = rows?.optJSONObject(index) ?: return@mapNotNull null
        val id = row.string("id")
        if (id.isBlank()) return@mapNotNull null
        NativeLearningNode(
            id = id,
            label = row.string("label", id).ifBlank { id },
            kind = row.string("kind").lowercase().ifBlank { "skill" },
            category = row.string("category"),
            useCount = row.optInt("useCount", 0),
            memorySource = row.string("memorySource").lowercase(),
            timestamp = parseLearningTimestamp(row.opt("timestamp")),
            pinned = row.opt("pinned") == true,
        )
    }
    val known = nodes.mapTo(mutableSetOf()) { it.id }
    val edgeRows = response.optJSONArray("edges")
    val edges = (0 until (edgeRows?.length() ?: 0)).mapNotNull { index ->
        val row = edgeRows?.optJSONObject(index) ?: return@mapNotNull null
        val source = row.string("source")
        val target = row.string("target")
        if (source == target || source !in known || target !in known) null else NativeLearningEdge(source, target)
    }.distinct()
    return NativeLearningGraph(nodes, edges)
}

internal fun parseLearningTimestamp(value: Any?): Long? {
    val number = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    } ?: return null
    if (!number.isFinite() || number <= 0.0 || number > 253_402_300_799.0) return null
    return number.toLong()
}


/** Newest first, a stable id tie-break, and nodes without a timestamp last. */
internal fun learningTimeline(nodes: List<NativeLearningNode>): List<NativeLearningNode> =
    nodes.sortedWith(
        compareBy<NativeLearningNode> { if (it.timestamp == null) 1 else 0 }
            .thenByDescending { it.timestamp ?: Long.MIN_VALUE }
            .thenBy { it.id }
    )

/** A star of the map: its middle, and its whole name where that found room beside it ([labelBox] is null without one). */
internal data class LearningStar(val node: NativeLearningNode, val center: Offset, val radius: Float, val labelBox: Rect? = null)

/** [tap] is the side of the square each star answers to; no two of them overlap. A name answers for its own star. [links] run from rim to rim and leave the names out. */
internal data class LearningSky(val stars: List<LearningStar> = emptyList(), val links: List<Pair<Offset, Offset>> = emptyList(), val tap: Float = 0f)

/** A completed sky with the account/profile [scope] it was laid out in; only that scope may show it. */
internal data class LearningSkyMap(val scope: String, val sky: LearningSky)

/** The sky [map] may stand for [scope]: a map of another account or profile never stands in for one. */
internal fun shownLearningSky(map: LearningSkyMap?, scope: String): LearningSky? =
    map?.takeIf { it.scope == scope }?.sky

internal const val LearningTapDp = 48f

/** What a star takes of a sky that grows: its tap area and some air, and more with larger text. */
internal const val LearningCellDp = 52f

/** The height at which [count] stars have [cell] pixels each way. */
internal fun learningGraphHeight(count: Int, width: Float, cell: Float): Float =
    ceil(count / floor(width / cell).coerceAtLeast(1f)) * cell

/** Each node goes with the most linked one it knows, which stands first; the largest constellation leads. */
private fun constellations(graph: NativeLearningGraph): List<List<NativeLearningNode>> {
    val nodes = graph.nodes.associateBy { it.id }
    val linked = (graph.edges + graph.edges.map { NativeLearningEdge(it.target, it.source) }).groupBy({ it.source }, { it.target })
    val placed = HashSet<String>()
    return graph.nodes.sortedWith(compareByDescending<NativeLearningNode> { linked[it.id].orEmpty().size }.thenBy { it.category }.thenBy { it.id })
        .map { hub -> if (hub.id in placed) emptyList() else (listOf(hub.id) + linked[hub.id].orEmpty()).filter(placed::add).mapNotNull(nodes::get) }
        .filter { it.isNotEmpty() }.sortedByDescending { it.size }
}

/** What the line [from] [to] leaves outside [boxes]; crumbs under [least] long go too. */
private fun lineOutside(from: Offset, to: Offset, boxes: List<Rect>, least: Float): List<Pair<Offset, Offset>> {
    val way = to - from
    fun inside(start: Float, step: Float, low: Float, high: Float) = ((low - start) / step).let { a -> ((high - start) / step).let { b -> minOf(a, b) to maxOf(a, b) } }
    val gaps = boxes.map { box ->
        val (left, right) = inside(from.x, way.x, box.left, box.right)
        val (top, bottom) = inside(from.y, way.y, box.top, box.bottom)
        maxOf(left, top) to minOf(right, bottom)
    }.filter { (enter, leave) -> enter < leave && leave > 0f && enter < 1f }.sortedBy { it.first }
    var at = 0f
    return (gaps + (1f to 1f)).mapNotNull { (enter, leave) ->
        (at to enter).also { at = maxOf(at, leave) }.takeIf { (enter - it.first) * way.getDistance() > least }
    }.map { (start, end) -> from + way * start to from + way * end }
}

/** The part of a name left of its star, the nearest to centred first. */
private val SLIDES = listOf(.5f, .4f, .6f, .3f, .7f, .2f, .8f, .1f, .9f, 0f, 1f)

/**
 * The stars stand in rows with uneven gaps, the same each time, so the sky is full and never a grid. A skill stands amid its notes.
 * [dp] is one dp in pixels; without [measure] no names are written.
 */
internal fun learningGraphLayout(graph: NativeLearningGraph, width: Float, height: Float, dp: Float, lineHeight: Float, measure: ((String) -> Float)?): LearningSky {
    val groups = constellations(graph)
    val count = groups.sumOf { it.size }
    if (count == 0) return LearningSky()
    fun across(rows: Int) = (count + rows - 1) / rows
    val rows = (1..count).maxBy { min(width / across(it), height / it) }
    val cell = min(width / across(rows), height / rows)
    // A sky too small for its tap areas is a picture; there the stars keep room to stray from their rows, and shrink with it.
    val tap = if (cell < LearningTapDp * dp) cell * .6f else LearningTapDp * dp
    val scale = min(1f, tap / (24 * dp)) * dp
    fun uneven(index: Int, step: Double) = ((index * step + .5) % 1.0).toFloat()
    val places = (0 until rows).flatMap { row ->
        val first = count * row / rows
        val inRow = count * (row + 1) / rows - first
        val gaps = List(inRow + 1) { .2f + uneven(first + row + it, .7548777) }
        val free = (width - inRow * tap) / gaps.sum()
        var x = 0f
        List(inRow) { at ->
            x += gaps[at] * free
            Offset(x + (at + .5f) * tap, row * height / rows + tap / 2 + uneven(first + at, .5698403) * (height / rows - tap))
        }
    }
    // The largest constellation chooses first: its skill the place, not at the edge, with the closest free ones around it, its notes those.
    val inner = Rect(width / across(rows), height / rows, width - width / across(rows), height - height / rows)
    val free = places.indices.toMutableSet()
    // Distance and place in one number: a sky of lone stars needs no neighbour sort; only a constellation with one asks for it.
    val near = HashMap<Int, IntArray>()
    fun around(spot: Int, size: Int): Sequence<Int> = near.getOrPut(spot) {
        val sorted = LongArray(count) { other -> ((places[other] - places[spot]).getDistanceSquared().toLong() shl 20) + other }
        sorted.sort()
        IntArray(count) { index -> (sorted[index] and 0xFFFFF).toInt() }
    }.asSequence().filter { it in free }.take(size)
    val stars = groups.flatMap { own ->
        val chosen = if (own.size == 1) listOf(free.first()) else {
            val spots = free.filter { places[it] in inner }.ifEmpty { free }
            around(spots.minBy { spot -> around(spot, own.size).sumOf { (places[it] - places[spot]).getDistance().toDouble() } }, own.size).toList()
        }
        free -= chosen.toSet()
        own.zip(chosen) { node, spot -> LearningStar(node, places[spot], radius = (4f + min(node.useCount.coerceAtLeast(0), 12) * .2f) * scale) }
    }
    val byId = stars.associateBy { it.node.id }
    // A name lies clear of every other star and its glow, where a finger aims, of every other name and of the card's round corners, or it is not written.
    val aimed = stars.map { Rect(it.center, maxOf(10 * dp, it.radius * 2 + 2 * dp)) }
    val written = HashMap<Int, Rect>()
    val sky = Rect(12 * dp, 8 * dp, width - 12 * dp, height - 8 * dp)
    val widths = HashMap<String, Float>()
    fun write(index: Int): Boolean {
        val star = stars[index]
        val skill = star.node.kind == "skill"
        val wide = widths.getOrPut(star.node.label) { measure!!(star.node.label) }
        // A skill's name may take the card's width; a note's longer than this would crowd out three others.
        if (wide > if (skill) sky.width else min(14 * lineHeight, sky.width)) return false
        val (x, y) = star.center
        val off = maxOf(star.radius + 5 * dp, 11 * dp)
        // Centred under or over its star if it can be, else slid along it; a skill's also a little further off.
        val along = (if (skill) SLIDES else SLIDES.take(3)).map { (x - wide * it).coerceIn(sky.left, sky.right - wide) }
        fun beyond(far: Float) = along.map { Offset(it, y + far) } + along.map { Offset(it, y - far - lineHeight) }
        val beside = listOf(Offset(x + off, y - lineHeight / 2), Offset(x - off - wide, y - lineHeight / 2))
        val box = (beyond(off) + beside + if (skill) beyond(off + .3f * lineHeight) + beyond(off + .6f * lineHeight) else emptyList()).map { Rect(it, Size(wide, lineHeight)) }.firstOrNull { box ->
            box.left >= sky.left && box.top >= sky.top && box.right <= sky.right && box.bottom <= sky.bottom &&
                aimed.indices.none { it != index && aimed[it].overlaps(box) } && written.values.none(box.inflate(4 * dp)::overlaps)
        } ?: return false
        written[index] = box
        return true
    }
    if (measure != null) {
        val (first, notes) = stars.indices.partition { stars[it].node.kind == "skill" }
        var skills = first
        // A skill's name always stands: one that found no room chooses first the next time.
        for (attempt in 1..12) {
            written.clear()
            val stuck = skills.filterNot(::write)
            if (stuck.isEmpty()) break
            val next = stuck + (skills - stuck.toSet())
            if (next == skills) break // The same order tries the same places: no later attempt can place what this one could not.
            skills = next
        }
        notes.forEach(::write)
    }
    val names = written.values.map { it.inflate(2 * dp) }
    val links = graph.edges.flatMap { edge ->
        val from = byId[edge.source] ?: return@flatMap emptyList()
        val to = byId[edge.target] ?: return@flatMap emptyList()
        val way = (to.center - from.center).let { it / it.getDistance() }
        lineOutside(from.center + way * (from.radius + 3 * scale), to.center - way * (to.radius + 3 * scale), names, 10 * scale)
    }
    return LearningSky(stars.mapIndexed { index, star -> written[index]?.let { star.copy(labelBox = it) } ?: star }, links, tap)
}
