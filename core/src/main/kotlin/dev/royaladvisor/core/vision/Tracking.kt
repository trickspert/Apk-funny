package dev.royaladvisor.core.vision

import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Detection
import dev.royaladvisor.core.model.Entity
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.model.Side
import dev.royaladvisor.core.model.Tile

/** Object detector over an ROI of a frame. Implementations: TFLite (app), scripted (tests), none. */
interface Detector {
    val available: Boolean
    fun detect(frame: RgbaFrame, roi: IRect): List<Detection>
}

object NoDetector : Detector {
    override val available = false
    override fun detect(frame: RgbaFrame, roi: IRect) = emptyList<Detection>()
}

/** Arena pixel ↔ tile mapping. Tile y = 0 is MY back row (bottom of the screen). */
class ArenaGrid(val arena: IRect, val cols: Int, val rows: Int) {
    fun toTile(px: Float, py: Float): Tile {
        val x = ((px - arena.left) / arena.width * cols).toInt().coerceIn(0, cols - 1)
        val y = ((arena.bottom - py) / arena.height * rows).toInt().coerceIn(0, rows - 1)
        return Tile(x, y)
    }

    fun tileCenter(t: Tile): Pair<Float, Float> =
        arena.left + (t.x + 0.5f) * arena.width / cols to arena.bottom - (t.y + 0.5f) * arena.height / rows

    val tileW get() = arena.width.toFloat() / cols
    val tileH get() = arena.height.toFloat() / rows
}

/** Greedy IoU tracker with label majority vote and confirmed-spawn events. */
class IouTracker(
    private val iouMin: Float = 0.3f,
    private val maxAgeMs: Long = 400,
    private val confirmHits: Int = 3,
    private val confirmMs: Long = 150,
) {
    private class Track(val id: Int, var box: Box, val born: Long, var last: Long) {
        val labels = ArrayDeque<String>()
        val sides = ArrayDeque<Side>()
        var hits = 0
        var score = 0f
        var emitted = false

        fun observe(d: Detection, side: Side, t: Long) {
            box = d.box; last = t; score = if (hits == 0) d.score else 0.7f * score + 0.3f * d.score; hits++
            labels.addLast(d.label); if (labels.size > 8) labels.removeFirst()
            sides.addLast(side); if (sides.size > 8) sides.removeFirst()
        }

        fun label() = labels.groupingBy { it }.eachCount().maxBy { it.value }.key
        fun side() = sides.groupingBy { it }.eachCount().maxBy { it.value }.key
    }

    private val tracks = ArrayList<Track>()
    private var nextId = 1

    fun reset() { tracks.clear() }

    /** Live tracks without a new detection pass (frames where the detector is skipped). */
    fun current(t: Long, grid: ArenaGrid, cardOf: (String) -> CardId?): List<Entity> {
        tracks.removeAll { t - it.last > maxAgeMs }
        return tracks.map { tr ->
            val label = tr.label()
            Entity(tr.id, label, cardOf(label), tr.side(), grid.toTile(tr.box.cx, tr.box.b), tr.box, tr.born, tr.last, tr.score)
        }
    }

    /**
     * @param instant labels that confirm on the first hit (spell effects are short-lived).
     * @return (all live entities, entities whose spawn was confirmed this frame)
     */
    fun update(
        dets: List<Detection>,
        t: Long,
        grid: ArenaGrid,
        sideOf: (Box) -> Side,
        cardOf: (String) -> CardId?,
        instant: (String) -> Boolean,
    ): Pair<List<Entity>, List<Entity>> {
        val pairs = ArrayList<Triple<Track, Detection, Float>>()
        for (tr in tracks) for (d in dets) {
            val iou = tr.box.iou(d.box)
            if (iou >= iouMin && (tr.label() == d.label || iou >= 0.6f)) pairs += Triple(tr, d, iou)
        }
        pairs.sortByDescending { it.third }
        val usedT = HashSet<Track>(); val usedD = HashSet<Detection>()
        for ((tr, d, _) in pairs) {
            if (tr in usedT || d in usedD) continue
            tr.observe(d, sideOf(d.box), t); usedT += tr; usedD += d
        }
        for (d in dets) if (d !in usedD) {
            tracks += Track(nextId++, d.box, t, t).also { it.observe(d, sideOf(d.box), t) }
        }
        tracks.removeAll { t - it.last > maxAgeMs }

        val born = ArrayList<Entity>()
        val all = tracks.map { tr ->
            val label = tr.label()
            val e = Entity(tr.id, label, cardOf(label), tr.side(), grid.toTile(tr.box.cx, tr.box.b), tr.box, tr.born, tr.last, tr.score)
            if (!tr.emitted && (instant(label) || tr.hits >= confirmHits || (tr.hits >= 2 && t - tr.born >= confirmMs))) {
                tr.emitted = true; born += e
            }
            e
        }
        return all to born
    }
}
