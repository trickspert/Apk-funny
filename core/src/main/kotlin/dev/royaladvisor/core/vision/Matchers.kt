package dev.royaladvisor.core.vision

import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Conf
import dev.royaladvisor.core.model.IRect
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/** 64-bit DCT perceptual hash on a 32x32 normalized grayscale patch. */
object PHash {
    private const val N = 32
    private val cosTable = Array(8) { u -> FloatArray(N) { x -> cos((2 * x + 1) * u * PI / (2 * N)).toFloat() } }

    fun of(f: RgbaFrame, r: IRect): Long = ofPatch(grayPatch(f, r, N))

    fun ofPatch(p: FloatArray): Long {
        require(p.size == N * N)
        val coeff = FloatArray(64)
        val tmp = FloatArray(8 * N)
        for (u in 0 until 8) for (y in 0 until N) {          // rows: DCT along x
            var s = 0f; val ct = cosTable[u]
            for (x in 0 until N) s += p[y * N + x] * ct[x]
            tmp[u * N + y] = s
        }
        for (v in 0 until 8) for (u in 0 until 8) {           // cols: DCT along y
            var s = 0f; val ct = cosTable[v]
            for (y in 0 until N) s += tmp[u * N + y] * ct[y]
            coeff[v * 8 + u] = s
        }
        val median = coeff.copyOfRange(1, 64).sorted()[31]
        var h = 0L
        for (i in 0 until 64) if (coeff[i] > median) h = h or (1L shl i)
        return h
    }

    fun distance(a: Long, b: Long) = java.lang.Long.bitCount(a xor b)
}

/** Matches a hand-slot crop against user-captured templates. */
class HandMatcher(templates: List<HandTemplate>) {
    private val tpl = templates.map { Triple(CardId(it.card), it.hash, it.patch.toFloatArray()) }
    val isEmpty get() = tpl.isEmpty()
    val cards: Set<CardId> = tpl.map { it.first }.toSet()

    fun match(f: RgbaFrame, r: IRect, restrictTo: Set<CardId>? = null): Conf<CardId> {
        if (tpl.isEmpty() || r.isEmpty) return Conf.unknown()
        val h = PHash.of(f, r)
        val patch = grayPatch(f, r, PATCH)
        // Best distance per card (a card may have several templates, e.g. normal + greyed-out).
        val perCard = HashMap<CardId, Pair<Int, Float>>()
        for ((c, th, tp) in tpl) {
            if (restrictTo != null && c !in restrictTo) continue
            val d = PHash.distance(h, th)
            val n = ncc(patch, tp)
            val cur = perCard[c]
            if (cur == null || d < cur.first || (d == cur.first && n > cur.second)) perCard[c] = d to n
        }
        if (perCard.isEmpty()) return Conf.unknown()
        val ranked = perCard.entries.sortedWith(compareBy({ it.value.first }, { -it.value.second }))
        val best = ranked[0]
        var p = (1f - best.value.first / 24f).coerceIn(0f, 1f) * 0.5f + ((best.value.second + 1f) / 2f) * 0.5f
        if (ranked.size > 1) {
            val second = ranked[1]
            val margin = second.value.first - best.value.first
            if (margin < 4) {
                // Close call on hash: let NCC decide, but lower confidence.
                val winner = if (second.value.second > best.value.second + 0.05f) second else best
                p *= 0.8f
                return Conf(winner.key, p)
            }
        }
        return Conf(best.key, p)
    }

    companion object {
        const val PATCH = 16
        fun template(card: CardId, f: RgbaFrame, r: IRect) =
            HandTemplate(card.key, PHash.of(f, r), grayPatch(f, r, PATCH).toList())
    }
}

/**
 * Template OCR for white digits. Templates are learned at runtime (see VisionEngine auto-labelling),
 * so no game font is bundled.
 */
class DigitBank(initial: List<DigitTemplate>) {
    private val sums = HashMap<Int, FloatArray>()
    private val counts = HashMap<Int, Int>()

    init {
        for (t in initial) { sums[t.digit] = t.patch.toFloatArray(); counts[t.digit] = t.samples }
    }

    val learnedDigits: Set<Int> get() = counts.filterValues { it >= MIN_SAMPLES }.keys
    var dirty = false
        private set

    fun export(): List<DigitTemplate> = sums.map { (d, p) -> DigitTemplate(d, p.toList(), counts[d] ?: 0) }.also { dirty = false }

    /** Returns glyph patches left→right. Glyphs much shorter than the tallest (e.g. ':') are dropped. */
    fun glyphs(f: RgbaFrame, r0: IRect): List<FloatArray> {
        val r = r0.clampTo(f.width, f.height)
        if (r.isEmpty) return emptyList()
        val hsvTmp = FloatArray(3)
        val mask = BooleanArray(r.width * r.height)
        for (y in r.top until r.bottom) for (x in r.left until r.right) {
            hsv(f.argb(x, y), hsvTmp)
            mask[(y - r.top) * r.width + (x - r.left)] = hsvTmp[2] > 0.82f && hsvTmp[1] < 0.30f
        }
        val colHas = BooleanArray(r.width) { x -> (0 until r.height).any { y -> mask[y * r.width + x] } }
        val runs = ArrayList<IntRange>()
        var x = 0
        while (x < r.width) {
            if (!colHas[x]) { x++; continue }
            val s = x
            while (x < r.width && colHas[x]) x++
            runs += s until x
        }
        val boxes = runs.mapNotNull { run ->
            var top = r.height; var bot = -1
            for (yy in 0 until r.height) for (xx in run) if (mask[yy * r.width + xx]) { top = min(top, yy); bot = max(bot, yy) }
            if (bot < 0) null else IRect(r.left + run.first, r.top + top, r.left + run.last + 1, r.top + bot + 1)
        }
        val maxH = boxes.maxOfOrNull { it.height } ?: return emptyList()
        return boxes.filter { it.height >= maxH * 0.7f && it.height >= 5 }.map { binaryPatch(f, it) }
    }

    private fun binaryPatch(f: RgbaFrame, b: IRect): FloatArray {
        val out = FloatArray(GW * GH)
        val hsvTmp = FloatArray(3)
        for (gy in 0 until GH) for (gx in 0 until GW) {
            val x = b.left + (gx * b.width + b.width / 2) / GW
            val y = b.top + (gy * b.height + b.height / 2) / GH
            hsv(f.argb(x.coerceIn(0, f.width - 1), y.coerceIn(0, f.height - 1)), hsvTmp)
            out[gy * GW + gx] = if (hsvTmp[2] > 0.82f && hsvTmp[1] < 0.30f) 1f else 0f
        }
        normalizeInPlace(out)
        return out
    }

    fun classify(glyph: FloatArray): Pair<Int, Float>? {
        var best = -1; var bestS = -2f
        for ((d, s) in sums) {
            if ((counts[d] ?: 0) < MIN_SAMPLES) continue
            val t = s.copyOf(); normalizeInPlace(t)
            val sc = ncc(glyph, t)
            if (sc > bestS) { bestS = sc; best = d }
        }
        return if (best < 0) null else best to bestS
    }

    fun learn(digit: Int, glyph: FloatArray) {
        val n = counts[digit] ?: 0
        if (n >= MAX_SAMPLES) return
        val s = sums.getOrPut(digit) { FloatArray(GW * GH) }
        for (i in s.indices) s[i] = (s[i] * n + glyph[i]) / (n + 1)
        counts[digit] = n + 1
        dirty = true
    }

    /** Reads a 0..10 integer. */
    fun readInt(f: RgbaFrame, r: IRect, range: IntRange): Conf<Int> {
        val g = glyphs(f, r)
        if (g.isEmpty() || g.size > 2) return Conf.unknown()
        val parts = g.map { classify(it) ?: return Conf.unknown() }
        val v = parts.fold(0) { acc, p -> acc * 10 + p.first }
        if (v !in range) return Conf.unknown()
        val p = parts.minOf { it.second }.coerceIn(0f, 1f)
        return Conf(v, p)
    }

    /** Reads "m:ss" → seconds. */
    fun readClock(f: RgbaFrame, r: IRect): Conf<Int> {
        val g = glyphs(f, r)
        if (g.size != 3) return Conf.unknown()
        val parts = g.map { classify(it) ?: return Conf.unknown() }
        val m = parts[0].first; val s = parts[1].first * 10 + parts[2].first
        if (parts[1].first > 5) return Conf.unknown()
        return Conf(m * 60 + s, parts.minOf { it.second }.coerceIn(0f, 1f))
    }

    companion object {
        const val GW = 12
        const val GH = 16
        const val MIN_SAMPLES = 3
        const val MAX_SAMPLES = 40
    }
}
