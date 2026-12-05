package dev.royaladvisor.core

import dev.royaladvisor.core.decision.CounterKnowledge
import dev.royaladvisor.core.decision.DecisionEngine
import dev.royaladvisor.core.decision.MatchMode
import dev.royaladvisor.core.deck.Deck
import dev.royaladvisor.core.deck.DeckContext
import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Conf
import dev.royaladvisor.core.model.Entity
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.model.Side
import dev.royaladvisor.core.model.Tile
import dev.royaladvisor.core.opponent.OpponentModel
import dev.royaladvisor.core.pipeline.AdvisorCore
import dev.royaladvisor.core.pipeline.CostObserver
import dev.royaladvisor.core.replay.SyntheticFrameGenerator
import dev.royaladvisor.core.vision.AutoLayout
import dev.royaladvisor.core.vision.HealthBarDetector
import dev.royaladvisor.core.vision.RgbaFrame
import dev.royaladvisor.core.vision.UnitExemplar
import dev.royaladvisor.core.vision.UnitFeatures
import dev.royaladvisor.core.vision.VisionEngine
import dev.royaladvisor.core.vision.argbOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class AutoLayoutTest {
    @Test fun `finds the elixir bar and places the hand row above it`() {
        val cal = SyntheticFrameGenerator.testCalibration()
        val f = SyntheticFrameGenerator(1).render(cal, 360, 640, 6.2f, listOf("knight", "zap", "arrows", "bats"), null, null, 0)
        val vp = IRect(0, 0, 360, 640)
        val res = AutoLayout.find(f, vp)
        assertNotNull(res)
        val bar = res!!.layout.elixirBar.toPixels(vp)
        val truth = cal.layout.elixirBar.toPixels(vp)
        assertTrue(abs(bar.left - truth.left) <= 3, "bar left ${bar.left} vs ${truth.left}")
        assertTrue(bar.centerY in truth.top..truth.bottom, "bar y ${bar.centerY} vs ${truth.top}..${truth.bottom}")
        assertEquals(305f, res.elixirHue, 12f)
        assertTrue(res.layout.handSlots.all { it.toPixels(vp).bottom <= bar.top })
    }

    @Test fun `no bar on a non-match frame`() {
        assertNull(AutoLayout.find(RgbaFrame.solid(360, 640, argbOf(30, 120, 40)), IRect(0, 0, 360, 640)))
    }
}

class CostObserverTest {
    private fun fs(t: Long, hand: List<String>, bar: Float) = FrameState(t, ScreenKind.MATCH, hand.map { Conf(CardId(it), 0.9f) },
        Conf.unknown(), Conf.unknown(), Conf(bar, 0.9f), Conf.unknown(), emptyMap(), emptyList(), emptyList())

    @Test fun `hand change plus bar drop gives the card cost`() {
        val o = CostObserver()
        val ids = mapOf("unk:1" to 1, "unk:2" to 2, "unk:3" to 3, "unk:4" to 4, "unk:5" to 5)
        val res = ArrayList<Pair<Int, Int>>()
        var bar = 7f
        for (i in 0 until 30) {
            val t = i * 100L
            bar += 0.1f / 2.8f
            val hand = if (i < 10) listOf("unk:1", "unk:2", "unk:3", "unk:4") else listOf("unk:5", "unk:2", "unk:3", "unk:4")
            if (i == 10) bar -= 4f
            res += o.update(fs(t, hand, bar), 1f / 2.8f) { c -> c?.key?.let(ids::get) }
        }
        assertEquals(listOf(1 to 4), res)
    }
}

class LiveLearningTest {
    /** Simulated live match: no templates, no calibration; the enroller must name unique-cost cards by itself. */
    @Test fun `enroller auto-labels unique-cost cards of the active deck from elixir drops`() {
        val gen = SyntheticFrameGenerator(5)
        val cal = SyntheticFrameGenerator.testCalibration()      // layout ok, NO hand templates
        val deck = Fx.logBait
        val vision = VisionEngine(cal, Fx.catalog, autoLearn = true)
        val core = AdvisorCore(Fx.catalog, Fx.meta, vision, { listOf(deck) })
        val learned = ArrayList<String>()
        core.onHandLearned = { l -> learned += l.map { it.card } }

        val hand = deck.cards.take(4).toMutableList(); val queue = ArrayDeque(deck.cards.drop(4))
        var e = 7f; var slot = 0; var nextPlay = 2000L
        for (i in 0 until 1500) {
            val t = i * 100L
            e = (e + 0.1f / 2.8f).coerceAtMost(10f)
            if (t >= nextPlay) {
                val card = hand[slot]; val cost = Fx.catalog.cost(CardId(card))
                if (e >= cost) {
                    e -= cost; queue.addLast(card); hand[slot] = queue.removeFirst()
                    slot = (slot + 1) % 4; nextPlay = t + 2500
                }
            }
            core.process(gen.render(cal, 360, 640, e, hand, queue.first(), 170 - (t / 1000).toInt(), t))
        }
        val unique = listOf("the_log", "ice_spirit", "inferno_tower", "rocket")
        assertTrue(learned.containsAll(unique), "learned=$learned")
        // Every learned label must be right: check clusters against the pattern each card renders.
        val wrong = vision.enroller.clusters.filter { it.label != null }.count { c ->
            val f = gen.render(cal, 360, 640, 5f, listOf(c.label!!.key, "x", "y", "z"), null, null, 0)
            val h = dev.royaladvisor.core.vision.PHash.of(f, cal.layout.handSlots[0].toPixels(IRect(0, 0, 360, 640)))
            dev.royaladvisor.core.vision.PHash.distance(h, c.hash) > 10
        }
        assertEquals(0, wrong)
    }
}

class HealthBarDetectorTest {
    private val cal = SyntheticFrameGenerator.testCalibration()
    private val vp = IRect(0, 0, 360, 640)

    private fun frameWithUnit(): RgbaFrame {
        val f = RgbaFrame.solid(360, 640, argbOf(40, 90, 50))
        fun fill(l: Int, t: Int, r: Int, b: Int, c: Int) { for (y in t until b) for (x in l until r) f.px[y * 360 + x] = c }
        fill(100, 200, 130, 204, argbOf(235, 30, 40))       // red bar (enemy)
        fill(98, 206, 132, 246, argbOf(150, 110, 60))       // unit body
        fill(105, 215, 125, 230, argbOf(220, 210, 80))
        return f
    }

    @Test fun `finds an enemy unit under a red bar, then identifies it once labelled`() {
        var c = cal
        val det = HealthBarDetector({ c }, { vp })
        val f = frameWithUnit()
        val arena = cal.layout.arena.toPixels(vp)
        val d = det.detect(f, arena)
        assertEquals(1, d.size, "$d")
        assertEquals(HealthBarDetector.UNKNOWN_ENEMY, d[0].label)
        val box = d[0].box
        val (p, h) = UnitFeatures.of(f, IRect(box.l.toInt(), box.t.toInt(), box.r.toInt(), box.b.toInt()))
        c = cal.copy(unitExemplars = listOf(UnitExemplar("mini_pekka", p.toList(), h.toList())))
        assertEquals("mini_pekka", det.detect(f, arena).single().label)
    }
}

class CounterKnowledgeTest {
    private val k = CounterKnowledge(Fx.catalog)
    private val plainHog = Deck("p", "Hog no rules", Fx.hog.cards)   // no hand-written counters

    @Test fun `air threats only get air-hitting answers`() {
        val c = k.counters(CardId("balloon"), plainHog).map { it.rule.card }
        assertTrue(c.isNotEmpty())
        assertTrue(c.all { Fx.catalog.info(CardId(it))!!.hitsAir }, "$c")
        assertEquals("musketeer", c.first())
    }

    @Test fun `swarm gets a spell or splash, building targeter gets a centre building`() {
        assertEquals("fireball", k.counters(CardId("minion_horde"), plainHog).first().rule.card)
        assertEquals("the_log", k.counters(CardId("goblin_gang"), plainHog).first().rule.card)
        val vsHog = k.counters(CardId("hog_rider"), plainHog).first().rule
        assertEquals("cannon", vsHog.card)
        assertEquals(Tile(8, 9), vsHog.tile)
    }

    @Test fun `win conditions never defend`() {
        assertTrue(k.counters(CardId("knight"), plainHog).none { it.rule.card == "hog_rider" })
    }

    @Test fun `decision engine defends with generated counters and against unidentified units`() {
        val mk = Entity(1, "mega_knight", CardId("mega_knight"), Side.ENEMY, Tile(3, 16), Box(0f, 0f, 10f, 10f), 0, 0, 0.8f)
        val fs = Fx.hand("cannon", "musketeer", "the_log", "skeletons", entities = listOf(mk))
        val s = DecisionEngine(Fx.catalog).decide(fs, plainHog, OpponentModel.EMPTY, Fx.elixir(6f), MatchMode.DEFEND)
        assertNotNull(s); assertTrue(s!!.card.key in setOf("cannon", "skeletons", "musketeer"), "${s.card}")

        val unknown = mk.copy(label = HealthBarDetector.UNKNOWN_ENEMY, card = null, score = 0.66f)
        val s2 = DecisionEngine(Fx.catalog).decide(Fx.hand("cannon", "musketeer", "the_log", "skeletons", entities = listOf(unknown)),
            plainHog, OpponentModel.EMPTY, Fx.elixir(6f), MatchMode.DEFEND)
        assertEquals("cannon", s2!!.card.key)
        assertTrue(s2.reason.startsWith("Enemy push"), s2.reason)
    }

    @Test fun `higher level counter wins a tie`() {
        val d = Deck("l", "levels", listOf("minions", "bats", "knight", "zap", "arrows", "giant", "musketeer", "fireball"),
            context = DeckContext(), levels = mapOf("bats" to 14, "minions" to 9, "musketeer" to 9))
        val c = k.counters(CardId("baby_dragon"), d).map { it.rule.card }
        assertTrue(c.indexOf("bats") < c.indexOf("minions"), "$c")
    }
}
