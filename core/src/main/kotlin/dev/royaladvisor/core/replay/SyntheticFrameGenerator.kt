package dev.royaladvisor.core.replay

import dev.royaladvisor.core.constants.GameConstants
import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Conf
import dev.royaladvisor.core.model.Entity
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.model.Phase
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.model.Side
import dev.royaladvisor.core.model.Tile
import dev.royaladvisor.core.vision.Calibration
import dev.royaladvisor.core.vision.FRect
import dev.royaladvisor.core.vision.RgbaFrame
import dev.royaladvisor.core.vision.argbOf
import kotlin.math.floor
import kotlin.random.Random

/**
 * Stand-in for live capture in tests and the in-app demo:
 *  - [elixirStream] emits FrameStates from a ground-truth elixir model with scripted plays and OCR noise;
 *  - [render] draws real RGBA frames (bar, digits, hand-slot patterns) so VisionEngine can be tested
 *    without any game footage.
 */
class SyntheticFrameGenerator(seed: Int = 1) {
    private val rnd = Random(seed)

    data class Sample(val state: FrameState, val trueElixir: Float)

    /**
     * @param plays second → my card played at that second (removed from hand slot 0, replaced by next).
     * @param ocrNoise probability that the OCR digit is garbage (±1..3 or unknown).
     * @param dropSpawnsAt seconds whose play has NO spawn (simulates a missed detection).
     */
    fun elixirStream(
        seconds: Int,
        fps: Int = 10,
        phase: Phase = Phase.SINGLE,
        hand: List<String> = listOf("hog_rider", "musketeer", "ice_golem", "cannon"),
        queue: List<String> = listOf("fireball", "the_log", "skeletons", "ice_spirit"),
        plays: Map<Int, Int> = emptyMap(),            // second → hand slot index
        costs: Map<String, Int>,
        ocrNoise: Float = 0f,
        startElixir: Float = GameConstants.ELIXIR_START,
        dropSpawnsAt: Set<Int> = emptySet(),
        withBar: Boolean = true,
    ): List<Sample> {
        val out = ArrayList<Sample>()
        var e = startElixir
        val h = hand.toMutableList(); val q = ArrayDeque(queue)
        val rate = GameConstants.rateFor(phase)
        val dt = 1f / fps
        var entityId = 1000
        val remainingStart = if (phase == Phase.SINGLE) 170 else 50
        for (i in 0 until seconds * fps) {
            val t = (i * 1000L) / fps
            e = (e + rate * dt).coerceAtMost(GameConstants.ELIXIR_MAX)
            val spawns = ArrayList<Entity>()
            val sec = i / fps
            if (i % fps == 0 && plays.containsKey(sec)) {
                val slot = plays.getValue(sec)
                val card = h[slot]
                val cost = costs.getValue(card)
                if (e >= cost) {
                    e -= cost
                    q.addLast(card); h[slot] = q.removeFirst()
                    if (sec !in dropSpawnsAt) spawns += Entity(entityId++, card, CardId(card), Side.MINE, Tile(8, 8),
                        Box(100f, 400f, 130f, 430f), t, t, 0.9f)
                }
            }
            val trueInt = floor(e).toInt()
            val ocr: Conf<Int> = if (rnd.nextFloat() < ocrNoise) {
                if (rnd.nextBoolean()) Conf.unknown() else Conf((trueInt + listOf(-3, -2, -1, 1, 2, 3).random(rnd)).coerceIn(0, 10), 0.7f)
            } else Conf(trueInt, 0.9f)
            val bar = if (withBar) Conf((e + rnd.nextFloat() * 0.1f - 0.05f).coerceIn(0f, 10f), 0.9f) else Conf.unknown()
            val fs = FrameState(
                tMs = t, screen = ScreenKind.MATCH,
                hand = h.map { Conf(CardId(it), 0.9f) }, next = Conf(CardId(q.first()), 0.85f),
                elixirOcr = ocr, elixirBarFill = bar,
                timerSec = Conf(remainingStart - sec, 0.9f), towers = emptyMap(),
                entities = spawns, spawnsThisFrame = spawns,
            )
            out += Sample(fs, e)
        }
        return out
    }

    // ------------------------------------------------------------------ RGBA rendering

    /** Renders a frame whose layout matches [cal]. Hand-slot pattern is a deterministic function of the card. */
    fun render(
        cal: Calibration,
        w: Int, h: Int,
        elixir: Float,
        hand: List<String>,
        next: String?,
        clockSec: Int?,
        tMs: Long,
        letterboxTop: Int = 0,
    ): RgbaFrame {
        val px = IntArray(w * h) { argbOf(40, 90, 50) }           // grass-ish background
        for (y in 0 until letterboxTop) java.util.Arrays.fill(px, y * w, (y + 1) * w, 0xFF000000.toInt())
        for (y in h - letterboxTop until h) java.util.Arrays.fill(px, y * w, (y + 1) * w, 0xFF000000.toInt())
        val vp = IRect(0, letterboxTop, w, h - letterboxTop)
        val lay = cal.layout
        fun fill(r: IRect, c: Int) {
            for (y in r.top.coerceAtLeast(0) until r.bottom.coerceAtMost(h))
                for (x in r.left.coerceAtLeast(0) until r.right.coerceAtMost(w)) px[y * w + x] = c
        }
        // elixir bar: dark track + lit part
        val bar = lay.elixirBar.toPixels(vp)
        fill(bar, argbOf(30, 20, 40))
        val litW = (bar.width * (elixir / 10f)).toInt()
        fill(IRect(bar.left, bar.top, bar.left + litW, bar.bottom), hueColor(cal.elixirHue))
        // digit
        val dr = lay.elixirDigit.toPixels(vp)
        fill(dr, argbOf(30, 20, 40))
        drawNumber(px, w, dr, floor(elixir).toInt().toString())
        clockSec?.let {
            val tr = lay.timer.toPixels(vp)
            fill(tr, argbOf(20, 20, 20))
            drawNumber(px, w, tr, "${it / 60}:${(it % 60).toString().padStart(2, '0')}")
        }
        lay.handSlots.forEachIndexed { i, s -> hand.getOrNull(i)?.let { drawCard(px, w, s.toPixels(vp), it) } }
        next?.let { drawCard(px, w, lay.nextSlot.toPixels(vp), it) }
        return RgbaFrame(w, h, px, tMs)
    }

    private fun hueColor(hue: Float): Int {
        // HSV(hue, 0.8, 0.9) → RGB without java.awt (core also runs on Android).
        val s = 0.8f; val v = 0.9f
        val c = v * s; val hp = (hue % 360f) / 60f
        val x = c * (1 - kotlin.math.abs(hp % 2 - 1))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f); 2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c); 4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
        }
        val m = v - c
        return argbOf(((r1 + m) * 255).toInt(), ((g1 + m) * 255).toInt(), ((b1 + m) * 255).toInt())
    }

    private fun drawCard(px: IntArray, w: Int, r: IRect, card: String) {
        val rr = Random(card.hashCode())
        val cells = 6
        for (cy in 0 until cells) for (cx in 0 until cells) {
            val c = argbOf(rr.nextInt(256), rr.nextInt(256), rr.nextInt(256))
            val x0 = r.left + cx * r.width / cells; val x1 = r.left + (cx + 1) * r.width / cells
            val y0 = r.top + cy * r.height / cells; val y1 = r.top + (cy + 1) * r.height / cells
            for (y in y0 until y1) for (x in x0 until x1) if (x in 0 until w && y >= 0 && y * w + x < px.size) px[y * w + x] = c
        }
    }

    /** Simple 3x5 bitmap font, scaled into the rect. Original glyphs: not a game font. */
    private fun drawNumber(px: IntArray, w: Int, r: IRect, s: String) {
        val font = mapOf(
            '0' to "111101101101111", '1' to "010110010010111", '2' to "111001111100111", '3' to "111001111001111",
            '4' to "101101111001001", '5' to "111100111001111", '6' to "111100111101111", '7' to "111001010010010",
            '8' to "111101111101111", '9' to "111101111001111", ':' to "000010000010000",
        )
        val cellW = (r.width / (s.length * 4 + 1)).coerceAtLeast(1)
        val cellH = (r.height / 6).coerceAtLeast(1)
        var ox = r.left + cellW
        for (ch in s) {
            val g = font[ch] ?: continue
            for (gy in 0 until 5) for (gx in 0 until 3) if (g[gy * 3 + gx] == '1') {
                for (y in r.top + cellH / 2 + gy * cellH until r.top + cellH / 2 + (gy + 1) * cellH)
                    for (x in ox + gx * cellW until ox + (gx + 1) * cellW)
                        if (x in 0 until w && y >= 0 && y * w + x < px.size) px[y * w + x] = 0xFFFFFFFF.toInt()
            }
            ox += cellW * 4
        }
    }

    companion object {
        /** A layout with roomy digit/timer ROIs so the 3x5 font renders legibly at small frame sizes. */
        fun testCalibration(): Calibration {
            val base = Calibration().layout
            return Calibration(layout = base.copy(
                elixirDigit = FRect(0.02f, 0.955f, 0.12f, 0.04f),
                elixirBar = FRect(0.18f, 0.965f, 0.79f, 0.025f),
                timer = FRect(0.70f, 0.065f, 0.28f, 0.04f),
            ))
        }
    }
}
