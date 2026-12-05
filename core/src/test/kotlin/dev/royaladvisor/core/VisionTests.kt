package dev.royaladvisor.core

import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Detection
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.model.Side
import dev.royaladvisor.core.pipeline.AdvisorCore
import dev.royaladvisor.core.replay.SyntheticFrameGenerator
import dev.royaladvisor.core.vision.ArenaGrid
import dev.royaladvisor.core.vision.HandMatcher
import dev.royaladvisor.core.vision.IouTracker
import dev.royaladvisor.core.vision.PHash
import dev.royaladvisor.core.vision.VisionEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VisionTests {
    private val gen = SyntheticFrameGenerator(3)
    private val hand = listOf("hog_rider", "musketeer", "ice_golem", "cannon")
    private val queue = listOf("fireball", "the_log", "skeletons", "ice_spirit")
    private val W = 360; private val H = 640

    private fun calibrated(): dev.royaladvisor.core.vision.Calibration {
        val base = SyntheticFrameGenerator.testCalibration()
        // Capture templates exactly like the calibration screen does: from rendered frames.
        val f1 = gen.render(base, W, H, 5.3f, hand, "fireball", 150, 0)
        val f2 = gen.render(base, W, H, 5.3f, queue, "hog_rider", 150, 0)
        val vp = IRect(0, 0, W, H)
        val t = base.layout.handSlots.flatMapIndexed { i, s ->
            listOf(HandMatcher.template(CardId(hand[i]), f1, s.toPixels(vp)), HandMatcher.template(CardId(queue[i]), f2, s.toPixels(vp)))
        }
        return base.copy(handTemplates = t)
    }

    @Test fun `phash is stable under small brightness change and separates different patches`() {
        val cal = calibrated()
        val vp = IRect(0, 0, W, H)
        val a = gen.render(cal, W, H, 5f, hand, null, null, 0)
        val r = cal.layout.handSlots[0].toPixels(vp)
        val dimmed = dev.royaladvisor.core.vision.RgbaFrame(W, H, IntArray(W * H) { i ->
            val c = a.px[i]; val k = 0.7f
            dev.royaladvisor.core.vision.argbOf(((c shr 16 and 255) * k).toInt(), ((c shr 8 and 255) * k).toInt(), ((c and 255) * k).toInt())
        }, 0)
        assertTrue(PHash.distance(PHash.of(a, r), PHash.of(dimmed, r)) <= 6)
        val other = cal.layout.handSlots[1].toPixels(vp)
        assertTrue(PHash.distance(PHash.of(a, r), PHash.of(a, other)) >= 16)
    }

    @Test fun `vision reads hand, bar and learns digits, then reads OCR and clock`() {
        val cal = calibrated()
        val v = VisionEngine(cal, Fx.catalog)
        // Warm-up: bar values with frac in 0.15..0.45 auto-label the digit glyphs 0..9.
        var t = 0L
        for (round in 0 until 4) for (k in 0..9) {
            v.analyze(gen.render(cal, W, H, k + 0.3f, hand, "fireball", 100 + k, t)); t += 100
        }
        assertEquals((0..9).toSet(), v.digits.learnedDigits)
        val fs = v.analyze(gen.render(cal, W, H, 7.6f, hand, "fireball", 95, t))
        assertEquals(ScreenKind.MATCH, fs.screen)
        assertEquals(hand, fs.hand.map { it.value?.key })
        assertTrue(fs.hand.all { it.known })
        assertEquals("fireball", fs.next.value?.key)
        assertEquals(7.6f, fs.elixirBarFill.value!!, 0.15f)
        assertEquals(7, fs.elixirOcr.value)
        assertEquals(95, fs.timerSec.value)
    }

    @Test fun `letterboxed frames still map the layout`() {
        val cal = calibrated()
        val v = VisionEngine(cal, Fx.catalog)
        val f = gen.render(cal, W, H + 80, 4.4f, hand, "fireball", 100, 0, letterboxTop = 40)
        val fs = v.analyze(f)
        // Templates were captured without letterbox at height H: the viewport keeps fractions aligned.
        assertEquals(ScreenKind.MATCH, fs.screen)
        assertEquals(4.4f, fs.elixirBarFill.value!!, 0.2f)
    }

    @Test fun `non-match frame is classified as such`() {
        val v = VisionEngine(calibrated(), Fx.catalog)
        val fs = v.analyze(dev.royaladvisor.core.vision.RgbaFrame.solid(W, H, dev.royaladvisor.core.vision.argbOf(200, 180, 120)))
        assertEquals(ScreenKind.NOT_MATCH, fs.screen)
    }

    @Test fun `tracker keeps ids, votes labels and confirms spawns after 3 hits`() {
        val tr = IouTracker()
        val grid = ArenaGrid(IRect(0, 0, 360, 480), 18, 32)
        var born = 0; var id = -1
        for (i in 0 until 5) {
            val lbl = if (i == 2) "valkyrie" else "knight"          // one misclassified frame
            val d = Detection(lbl, Box(100f + i * 2, 100f, 130f + i * 2, 140f), 0.8f)
            val (all, spawned) = tr.update(listOf(d), i * 50L, grid, { Side.ENEMY }, { CardId(it) }, { false })
            born += spawned.size
            if (id < 0) id = all.single().id else assertEquals(id, all.single().id)
            assertEquals("knight", all.single().label)
        }
        assertEquals(1, born)
    }

    @Test fun `full pipeline on rendered frames produces an elixir state`() {
        val cal = calibrated()
        val core = AdvisorCore(Fx.catalog, Fx.meta, VisionEngine(cal, Fx.catalog), { Fx.samples }, detectorAvailable = false)
        var out = core.process(gen.render(cal, W, H, 5f, hand, "fireball", 170, 0))
        var e = 5f
        for (i in 1..40) {
            e = (e + 0.1f / 2.8f).coerceAtMost(10f)
            out = core.process(gen.render(cal, W, H, e, hand, "fireball", 170 - i / 10, i * 100L))
        }
        assertEquals("sample_hog26", out.deck.deck?.id)
        assertEquals(e, out.elixir.myElixir, 0.3f)
        assertTrue(out.elixir.elixirConfidence >= 0.6f)
    }
}

class DemoScenarioTest {
    @Test fun `demo match produces a Knight defend suggestion against the scripted Mega Knight`() {
        val demo = dev.royaladvisor.core.replay.DemoScenario()
        val core = AdvisorCore(Fx.catalog, Fx.meta, VisionEngine(demo.calibration, Fx.catalog, demo.detector), { Fx.samples }, detectorAvailable = true)
        val outs = (0 until 120).map { i -> core.process(demo.frame(i * 100L)) }
        assertTrue(outs.take(55).all { it.suggestion == null || it.suggestion!!.card.key != "knight" })
        val sug = outs.drop(62).mapNotNull { it.suggestion }.firstOrNull()
        assertTrue(sug != null, "no suggestion; last mode=${outs.last().mode} deck=${outs.last().deck.deck?.id} ents=${outs.last().frame.entities}")
        assertEquals("knight", sug!!.card.key)
        assertEquals(dev.royaladvisor.core.model.Tile(8, 9), sug.tile)
        assertEquals("sample_logbait", outs.last().deck.deck?.id)
        assertTrue(outs.last().opponent.seenCards.any { it.key == "mega_knight" })
    }
}
