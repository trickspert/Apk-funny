package dev.royaladvisor.core.vision

import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Conf
import dev.royaladvisor.core.model.Detection
import dev.royaladvisor.core.model.IRect
import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.min

// =====================================================================================================
// Auto layout: find the elixir bar in a live frame and derive the hand row from it.
// Geometry ratios below are UNVERIFIED starting points; the calibration screen can refine them.
// =====================================================================================================
object AutoLayout {
    data class Result(val layout: LayoutProfile, val elixirHue: Float, val confidence: Float)

    /** Searches the bottom 22% of the viewport for a long magenta-range run (lit part of the elixir bar). */
    fun find(f: RgbaFrame, vp: IRect, base: LayoutProfile = LayoutProfile.DEFAULT): Result? {
        val t = FloatArray(3)
        val y0 = vp.bottom - (vp.height * 0.22f).toInt()
        var bestRows = ArrayList<Triple<Int, Int, Int>>()   // (y, start, end)
        val hues = ArrayList<Float>()
        for (y in y0 until vp.bottom) {
            var runStart = -1; var bestS = -1; var bestE = -1
            for (x in vp.left until vp.right) {
                hsv(f.argb(x, y), t)
                val lit = t[1] > 0.45f && t[2] > 0.45f && (t[0] >= 265f && t[0] <= 340f)
                if (lit) { if (runStart < 0) runStart = x }
                else if (runStart >= 0) {
                    if (x - runStart > bestE - bestS) { bestS = runStart; bestE = x }
                    runStart = -1
                }
            }
            if (runStart >= 0 && vp.right - runStart > bestE - bestS) { bestS = runStart; bestE = vp.right }
            if (bestE - bestS >= vp.width * 0.12f) bestRows += Triple(y, bestS, bestE)
        }
        if (bestRows.size < 2) return null
        // Largest group of consecutive rows sharing a left edge (±3 px) = the bar.
        val groups = ArrayList<ArrayList<Triple<Int, Int, Int>>>()
        for (r in bestRows) {
            val g = groups.lastOrNull()
            if (g != null && r.first - g.last().first <= 1 && kotlin.math.abs(r.second - g.last().second) <= 3) g += r else groups += arrayListOf(r)
        }
        val bar = groups.maxBy { it.size }
        if (bar.size < 2 || bar.size > vp.height * 0.05f) return null
        val top = bar.first().first; val bottom = bar.last().first + 1
        val left = bar.minOf { it.second }
        for (r in bar) for (x in r.second until r.third step 3) { hsv(f.argb(x, r.first), t); hues += t[0] }
        val hue = hues.sorted()[hues.size / 2]
        val right = vp.right - (vp.width * 0.03f).toInt()        // full bar end; lit part may be shorter
        val barH = bottom - top
        val barRect = IRect(left, top - barH / 2, right, bottom + barH / 2)

        // Hand row sits directly above the bar, spanning the bar's width; 4 slots, card aspect ~0.8.
        val rowL = left.toFloat(); val rowR = right.toFloat()
        val slotPitch = (rowR - rowL) / 4f
        val slotW = slotPitch * 0.88f
        val slotH = slotW * 1.2f
        val slotBottom = top - barH * 1.5f
        val slots = (0 until 4).map { i ->
            val l = rowL + i * slotPitch + (slotPitch - slotW) / 2
            FRect.fromPixels(IRect(l.toInt(), (slotBottom - slotH).toInt(), (l + slotW).toInt(), slotBottom.toInt()), vp)
        }
        val nextW = slotW * 0.55f; val nextH = nextW * 1.2f
        val nextL = max(vp.left.toFloat() + 2, rowL - nextW - slotPitch * 0.25f)
        val next = FRect.fromPixels(IRect(nextL.toInt(), (slotBottom - nextH).toInt(), (nextL + nextW).toInt(), slotBottom.toInt()), vp)
        val digit = FRect.fromPixels(IRect(max(vp.left, left - (barH * 5)), top - barH * 2, left + barH, bottom + barH * 2), vp)

        val layout = base.copy(
            handSlots = slots, nextSlot = next,
            elixirBar = FRect.fromPixels(barRect, vp), elixirDigit = digit,
            source = "auto:elixir-bar",
        )
        val conf = (bar.size / 3f).coerceAtMost(1f) * if (left < vp.left + vp.width * 0.45f) 1f else 0.5f
        return Result(layout, hue, conf)
    }
}

// =====================================================================================================
// Hand enroller: learns my cards live, without any templates.
//  - Clusters stable hand-slot crops by pHash.
//  - Records the elixir drop observed when a cluster leaves the hand (= its cost).
//  - Auto-labels clusters against the active deck: unique cost → that card; last unlabeled → elimination.
//  - Anything still ambiguous can be labelled once in the app ("Teach cards").
// =====================================================================================================
class HandEnroller(private val maxClusters: Int = 24) {
    class Cluster(val id: Int, var hash: Long, val patch: FloatArray, val thumb: IntArray, val thumbW: Int, val thumbH: Int) {
        var label: CardId? = null
        var seen = 0
        val costObs = ArrayList<Int>()
        fun costEstimate(): Int? {
            if (costObs.size < 2) return null
            val m = costObs.groupingBy { it }.eachCount().maxBy { it.value }
            return if (m.value * 2 > costObs.size) m.key else null
        }
    }

    val clusters = ArrayList<Cluster>()
    private var nextId = 1
    private val lastHash = LongArray(5) { 0L }
    var changed = false

    fun reset() { clusters.clear(); nextId = 1; lastHash.fill(0L) }

    /** slot 0..3 = hand, 4 = next. Returns the cluster for a STABLE crop (same as previous frame), else null. */
    fun observe(f: RgbaFrame, r: IRect, slot: Int): Cluster? {
        if (r.isEmpty) return null
        val h = PHash.of(f, r)
        val stable = PHash.distance(h, lastHash[slot]) <= 6
        lastHash[slot] = h
        if (!stable) return null
        val patch = grayPatch(f, r, HandMatcher.PATCH)
        val best = clusters.minByOrNull { PHash.distance(it.hash, h) }
        if (best != null && PHash.distance(best.hash, h) <= 10 && ncc(best.patch, patch) > 0.5f) { best.seen++; return best }
        if (slot == 4) return null    // the small next-card slot never founds a cluster (different scale)
        if (clusters.size >= maxClusters) clusters.removeAll { it.label == null && it.seen < 3 }
        if (clusters.size >= maxClusters) return null
        val (thumb, tw, th) = thumbnail(f, r, 40)
        val c = Cluster(nextId++, h, patch, thumb, tw, th).also { it.seen = 1 }
        clusters += c; changed = true
        return c
    }

    fun recordCost(clusterId: Int, cost: Int) {
        if (cost !in 1..10) return
        clusters.firstOrNull { it.id == clusterId }?.let { it.costObs += cost; changed = true }
    }

    fun label(clusterId: Int, card: CardId) { clusters.firstOrNull { it.id == clusterId }?.let { it.label = card; changed = true } }

    /** Cost-based auto labelling against my deck. Returns newly labelled clusters. */
    fun autoLabel(deckCards: List<CardId>, costOf: (CardId) -> Int): List<Cluster> {
        val real = clusters.filter { it.seen >= 5 }
        val taken = real.mapNotNull { it.label }.toSet()
        val free = deckCards.filter { it !in taken }
        val newly = ArrayList<Cluster>()
        for (c in real.filter { it.label == null }) {
            val cost = c.costEstimate() ?: continue
            val cands = free.filter { costOf(it) == cost && it !in newly.mapNotNull { n -> n.label } }
            if (cands.size == 1) { c.label = cands[0]; newly += c }
        }
        // Elimination: 7 of 8 known and exactly one well-seen unlabeled cluster left.
        val unl = real.filter { it.label == null && it.seen >= 15 }
        val left = deckCards.filter { d -> real.none { it.label == d } }
        if (unl.size == 1 && left.size == 1) { unl[0].label = left[0]; newly += unl[0] }
        if (newly.isNotEmpty()) changed = true
        return newly
    }

    fun toTemplate(c: Cluster): HandTemplate? = c.label?.let { HandTemplate(it.key, c.hash, c.patch.toList()) }
}

fun thumbnail(f: RgbaFrame, r0: IRect, maxSide: Int): Triple<IntArray, Int, Int> {
    val r = r0.clampTo(f.width, f.height)
    val s = maxSide.toFloat() / max(r.width, r.height).coerceAtLeast(1)
    val w = max(1, (r.width * s).toInt()); val h = max(1, (r.height * s).toInt())
    val out = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
        out[y * w + x] = f.argb(min(f.width - 1, r.left + (x / s).toInt()), min(f.height - 1, r.top + (y / s).toInt()))
    }
    return Triple(out, w, h)
}

// =====================================================================================================
// Unit detection without a trained model: health bars.
// Enemy units carry red bars, mine blue (hues from calibration). The unit is the area under the bar.
// Identity: k-NN over exemplars the user labelled (features = 12x12 gray patch + 12-bin hue histogram).
// =====================================================================================================
@Serializable
data class UnitExemplar(val card: String, val patch: List<Float>, val hist: List<Float>)

object UnitFeatures {
    const val P = 12
    fun of(f: RgbaFrame, r: IRect): Pair<FloatArray, FloatArray> {
        val patch = grayPatch(f, r, P)
        val hist = FloatArray(12); val t = FloatArray(3); var n = 0
        val rr = r.clampTo(f.width, f.height)
        for (y in rr.top until rr.bottom step 2) for (x in rr.left until rr.right step 2) {
            hsv(f.argb(x, y), t)
            if (t[1] > 0.3f && t[2] > 0.25f) { hist[(t[0] / 30).toInt().coerceIn(0, 11)]++; n++ }
        }
        if (n > 0) for (i in hist.indices) hist[i] /= n
        return patch to hist
    }

    fun similarity(p1: FloatArray, h1: FloatArray, p2: FloatArray, h2: FloatArray): Float {
        var inter = 0f
        for (i in h1.indices) inter += min(h1[i], h2[i])
        return 0.5f * ((ncc(p1, p2) + 1f) / 2f) + 0.5f * inter
    }
}

class ExemplarClassifier(exemplars: List<UnitExemplar>) {
    private val ex = exemplars.map { Triple(it.card, it.patch.toFloatArray(), it.hist.toFloatArray()) }
    val size get() = ex.size

    fun classify(patch: FloatArray, hist: FloatArray, minSim: Float = 0.78f): Pair<String, Float>? {
        val best = ex.map { (c, p, h) -> c to UnitFeatures.similarity(patch, hist, p, h) }.maxByOrNull { it.second } ?: return null
        return if (best.second >= minSim) best else null
    }
}

/** A crop the user can label later (thumbnail + features). */
class UnknownUnit(val id: Long, val side: String, val patch: FloatArray, val hist: FloatArray, val thumb: IntArray, val w: Int, val h: Int)

class HealthBarDetector(
    private val calibration: () -> Calibration,
    private val viewport: (RgbaFrame) -> IRect,
) : Detector {
    override val available = true
    private var classifier = ExemplarClassifier(calibration().unitExemplars)
    private var exemplarCount = calibration().unitExemplars.size
    private val t = FloatArray(3)
    /** Unknown enemy crops awaiting a label (newest last, capped). */
    val unknowns = ArrayDeque<UnknownUnit>()
    private var unknownSeq = 0L
    @Volatile var unknownsChanged = false

    override fun detect(frame: RgbaFrame, roi: IRect): List<Detection> {
        val cal = calibration()
        if (cal.unitExemplars.size != exemplarCount) { classifier = ExemplarClassifier(cal.unitExemplars); exemplarCount = cal.unitExemplars.size }
        val vp = viewport(frame)
        val towers = cal.layout.towers.values.map { it.toPixels(vp) }.map { IRect(it.left - 6, it.top - 10, it.right + 6, it.bottom + 10) }
        val r = roi.clampTo(frame.width, frame.height)
        val minW = max(4, (r.width * 0.025f).toInt()); val maxW = (r.width * 0.13f).toInt()
        // Horizontal runs of bar colour per row, merged vertically into bars.
        data class Bar(var l: Int, var r: Int, var t: Int, var b: Int, val enemy: Boolean)
        val bars = ArrayList<Bar>()
        for (y in r.top until r.bottom) {
            var x = r.left
            while (x < r.right) {
                val side = barSide(frame.argb(x, y), cal)
                if (side == 0) { x++; continue }
                val s = x
                while (x < r.right && barSide(frame.argb(x, y), cal) == side) x++
                val w = x - s
                if (w in minW..maxW) {
                    val enemy = side == 2
                    val prev = bars.firstOrNull { it.enemy == enemy && y - it.b <= 1 && s < it.r && x > it.l }
                    if (prev != null) { prev.b = y + 1; prev.l = min(prev.l, s); prev.r = max(prev.r, x) }
                    else bars += Bar(s, x, y, y + 1, enemy)
                }
            }
        }
        val out = ArrayList<Detection>()
        for (b in bars) {
            val h = b.b - b.t
            if (h < 2 || h > 8) continue
            if (towers.any { b.l >= it.left && b.r <= it.right && b.t >= it.top && b.b <= it.bottom }) continue
            val bw = (b.r - b.l).toFloat()
            val unit = IRect((b.l - bw * 0.15f).toInt(), b.b + 1, (b.r + bw * 0.15f).toInt(), (b.b + bw * 1.5f).toInt()).clampTo(frame.width, frame.height)
            if (unit.isEmpty) continue
            val (patch, hist) = UnitFeatures.of(frame, unit)
            val known = classifier.classify(patch, hist)
            val label = known?.first ?: if (b.enemy) UNKNOWN_ENEMY else UNKNOWN_MINE
            val score = known?.second ?: 0.66f
            out += Detection(label, Box(unit.left.toFloat(), unit.top.toFloat(), unit.right.toFloat(), unit.bottom.toFloat()), score)
        }
        return out
    }

    /** Called for confirmed spawns that are still unknown: queue a crop for labelling. */
    fun enqueueUnknown(frame: RgbaFrame, box: Box, enemy: Boolean) {
        val r = IRect(box.l.toInt(), box.t.toInt(), box.r.toInt(), box.b.toInt())
        val (patch, hist) = UnitFeatures.of(frame, r)
        if (unknowns.any { UnitFeatures.similarity(patch, hist, it.patch, it.hist) > 0.9f }) return
        val (th, w, h) = thumbnail(frame, r, 48)
        unknowns.addLast(UnknownUnit(++unknownSeq, if (enemy) "enemy" else "mine", patch, hist, th, w, h))
        while (unknowns.size > 40) unknowns.removeFirst()
        unknownsChanged = true
    }

    /** 0 = none, 1 = my bar, 2 = enemy bar. */
    private fun barSide(c: Int, cal: Calibration): Int {
        hsv(c, t)
        if (t[1] < 0.5f || t[2] < 0.55f) return 0
        if (hueDistance(t[0], cal.enemyBarHue) < 14f) return 2
        if (hueDistance(t[0], cal.myBarHue) < 16f) return 1
        return 0
    }

    companion object {
        const val UNKNOWN_ENEMY = "unknown_enemy"
        const val UNKNOWN_MINE = "unknown_mine"
    }
}

/** Convenience for engines: a hand slot reading from an enroller cluster. */
fun HandEnroller.Cluster.asConf(p: Float): Conf<CardId> = Conf(label ?: CardId("unk:$id"), p)
