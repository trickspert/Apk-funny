package dev.royaladvisor.core.replay

import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Detection
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.vision.Calibration
import dev.royaladvisor.core.vision.Detector
import dev.royaladvisor.core.vision.HandMatcher
import dev.royaladvisor.core.vision.RgbaFrame
import dev.royaladvisor.core.vision.argbOf
import kotlin.math.floor

/**
 * Self-contained synthetic match for the in-app "Demo" button and pipeline tests: no game footage,
 * no trained model. Plain coloured blocks stand in for units; a scripted detector reports them.
 *
 * Script (Log Bait in hand): elixir regenerates from 5; at 6 s an enemy "mega_knight" appears at the
 * left bridge and walks towards my tower, which should trigger a DEFEND suggestion (Knight centre pull).
 */
class DemoScenario(val width: Int = 360, val height: Int = 640) {
    val calibration: Calibration
    private val gen = SyntheticFrameGenerator(11)
    private val hand = listOf("knight", "princess", "the_log", "goblin_gang")
    private val queue = listOf("inferno_tower", "rocket", "goblin_barrel", "ice_spirit")
    val durationMs = 20_000L

    init {
        val base = SyntheticFrameGenerator.testCalibration()
        val vp = IRect(0, 0, width, height)
        val f1 = gen.render(base, width, height, 5.3f, hand, queue[0], 170, 0)
        val f2 = gen.render(base, width, height, 5.3f, queue, hand[0], 170, 0)
        val tpl = base.layout.handSlots.flatMapIndexed { i, s ->
            listOf(HandMatcher.template(CardId(hand[i]), f1, s.toPixels(vp)), HandMatcher.template(CardId(queue[i]), f2, s.toPixels(vp)))
        } + HandMatcher.template(CardId(queue[0]), f1, base.layout.nextSlot.toPixels(vp))
        calibration = base.copy(handTemplates = tpl)
    }

    private fun elixirAt(tMs: Long) = (5f + tMs / 1000f / 2.8f).coerceAtMost(10f)

    /** Enemy unit box at time t (frame pixels), or null before it is deployed. */
    fun enemyBox(tMs: Long): Box? {
        if (tMs < 6000) return null
        val arena = calibration.layout.arena.toPixels(IRect(0, 0, width, height))
        val tileW = arena.width / 18f; val tileH = arena.height / 32f
        val tilesWalked = ((tMs - 6000) / 1000f).coerceAtMost(10f)
        val tileY = 16f - tilesWalked
        val cx = arena.left + 3.5f * tileW
        val by = arena.bottom - tileY * tileH
        return Box(cx - 1.2f * tileW, by - 2.4f * tileH, cx + 1.2f * tileW, by)
    }

    fun frame(tMs: Long): RgbaFrame {
        val e = elixirAt(tMs)
        val f = gen.render(calibration, width, height, e, hand, queue[0], (170 - tMs / 1000).toInt(), tMs)
        // Arena tint, so the demo reads as a "field".
        val arena = calibration.layout.arena.toPixels(IRect(0, 0, width, height))
        val river = arena.top + arena.height / 2
        for (y in river - 4 until river + 4) for (x in 0 until width) f.px[y * width + x] = argbOf(60, 120, 200)
        enemyBox(tMs)?.let { b ->
            fillBox(f, b, argbOf(110, 60, 140))
            // red health bar just above the unit (side detection reads this colour)
            fillBox(f, Box(b.l, b.t - b.h * 0.25f, b.r, b.t - b.h * 0.1f), argbOf(230, 40, 50))
        }
        return f
    }

    private fun fillBox(f: RgbaFrame, b: Box, c: Int) {
        for (y in b.t.toInt().coerceAtLeast(0) until b.b.toInt().coerceAtMost(f.height))
            for (x in b.l.toInt().coerceAtLeast(0) until b.r.toInt().coerceAtMost(f.width)) f.px[y * f.width + x] = c
    }

    /** Detector that reports the scripted unit (stands in for a trained model in the demo). */
    val detector = object : Detector {
        override val available = true
        override fun detect(frame: RgbaFrame, roi: IRect): List<Detection> =
            enemyBox(frame.tMs)?.let { listOf(Detection("mega_knight", it, 0.86f)) } ?: emptyList()
    }

    @Suppress("unused")
    fun trueElixirFloor(tMs: Long) = floor(elixirAt(tMs)).toInt()
}
