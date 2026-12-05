package dev.royaladvisor.core

import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.catalog.MetaDb
import dev.royaladvisor.core.decision.DecisionEngine
import dev.royaladvisor.core.decision.MatchMode
import dev.royaladvisor.core.deck.Deck
import dev.royaladvisor.core.deck.DeckContextEngine
import dev.royaladvisor.core.deck.SampleDecks
import dev.royaladvisor.core.elixir.ElixirState
import dev.royaladvisor.core.elixir.ElixirTracker
import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Conf
import dev.royaladvisor.core.model.Entity
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.Phase
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.model.Side
import dev.royaladvisor.core.model.Tile
import dev.royaladvisor.core.opponent.ArchetypeGuess
import dev.royaladvisor.core.opponent.OpponentDeckInferencer
import dev.royaladvisor.core.opponent.OpponentModel
import dev.royaladvisor.core.replay.SyntheticFrameGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.random.Random

object Fx {
    val catalog = CardCatalog.fromResources()
    val meta = MetaDb.fromResources(catalog)
    val samples = SampleDecks.load()
    val hog = samples.first { it.id == "sample_hog26" }
    val logBait = samples.first { it.id == "sample_logbait" }
    val golem = samples.first { it.id == "sample_golem" }
    val costs = catalog.all.associate { it.key to it.cost }

    fun hand(vararg cards: String, next: String? = null, t: Long = 10_000, entities: List<Entity> = emptyList()) = FrameState(
        tMs = t, screen = ScreenKind.MATCH,
        hand = cards.map { Conf(CardId(it), 0.9f) }, next = next?.let { Conf(CardId(it), 0.9f) } ?: Conf.unknown(),
        elixirOcr = Conf.unknown(), elixirBarFill = Conf.unknown(), timerSec = Conf(120, 0.9f), towers = emptyMap(),
        entities = entities, spawnsThisFrame = emptyList(),
    )

    fun elixir(v: Float) = ElixirState(v, 1f / 2.8f, Phase.SINGLE, true, 0.9f, 0f, emptyList())
}

class DataTests {
    @Test fun `bundled card catalog and meta db are valid`() {
        assertTrue(Fx.catalog.all.size >= 100, "catalog size ${Fx.catalog.all.size}")
        assertEquals(emptyList<String>(), Fx.meta.validate())
        assertTrue(Fx.meta.decks.size >= 20)
    }

    @Test fun `sample decks validate and have expected average elixir`() {
        for (d in Fx.samples) assertEquals(emptyList<String>(), d.validate(Fx.catalog), d.id)
        assertEquals(2.625, Fx.hog.avgElixir(Fx.catalog), 1e-9)
        assertEquals(3.25, Fx.logBait.avgElixir(Fx.catalog), 1e-9)
        assertEquals(4.25, Fx.golem.avgElixir(Fx.catalog), 1e-9)
    }
}

class ElixirTrackerTest {
    private val gen = SyntheticFrameGenerator(1)

    private fun run(samples: List<SyntheticFrameGenerator.Sample>, detector: Boolean = false): List<Pair<ElixirState, Float>> {
        val tr = ElixirTracker(Fx.catalog)
        return samples.map { tr.update(it.state, detector) to it.trueElixir }
    }

    @Test fun `regenerates at single rate from 5`() {
        val r = run(gen.elixirStream(5, costs = Fx.costs, withBar = false))
        val (s, truth) = r.last()
        assertEquals(truth, s.myElixir, 0.6f)
        assertEquals(5f + 4.9f / 2.8f, truth, 0.05f)
    }

    @Test fun `caps at 10 and counts leak`() {
        val (s, _) = run(gen.elixirStream(20, costs = Fx.costs)).last()
        assertEquals(10f, s.myElixir, 0.1f)
        assertTrue(s.leaked > 1.5f, "leaked ${s.leaked}")
    }

    @Test fun `double phase regen is learned and reported`() {
        val r = run(gen.elixirStream(4, phase = Phase.DOUBLE, startElixir = 2f, costs = Fx.costs))
        val (s, truth) = r.last()
        assertEquals(truth, s.myElixir, 0.3f)
        assertEquals(Phase.DOUBLE, s.phase)
    }

    @Test fun `subtracts confirmed play cost`() {
        // 7 elixir at t=0, play hog (slot 0, cost 4) at t=1 s
        val r = run(gen.elixirStream(3, startElixir = 7f, plays = mapOf(1 to 0), costs = Fx.costs, withBar = false, ocrNoise = 0f))
        val after = r[12] // t = 1.2 s
        assertEquals(after.second, after.first.myElixir, 0.6f)
        assertTrue(r.last().first.lastPlays.any { it.card.key == "hog_rider" })
    }

    @Test fun `survives 20 percent OCR garbage`() {
        val r = run(SyntheticFrameGenerator(7).elixirStream(30, plays = mapOf(3 to 0, 9 to 2, 15 to 3, 22 to 1), costs = Fx.costs, ocrNoise = 0.2f))
        val worst = r.drop(10).maxOf { abs(it.first.myElixir - it.second) }
        assertTrue(worst < 0.8f, "worst error $worst")
    }

    @Test fun `re-anchors after a missed play (hand change but no spawn, detector on)`() {
        val r = run(gen.elixirStream(8, startElixir = 8f, plays = mapOf(1 to 0), dropSpawnsAt = setOf(1), costs = Fx.costs), detector = true)
        val (s, truth) = r.last()
        assertEquals(truth, s.myElixir, 0.5f)
    }
}

class OpponentDeckInferencerTest {
    @Test fun `hog 2_6 reveal sequence converges`() {
        val inf = OpponentDeckInferencer(Fx.meta)
        listOf("ice_spirit", "hog_rider", "cannon", "the_log").forEach { inf.feed(it) }
        val m = inf.model
        assertEquals("hog_26", m.topDecks.first().first)
        assertTrue(m.topDecks.first().second > 0.7f, "p=${m.topDecks.first().second}")
        val rem = m.likelyRemaining.map { it.first.key }
        assertTrue(rem.any { it in setOf("fireball", "musketeer", "skeletons", "ice_golem") }, "$rem")
        assertTrue(m.likelyArchetype is ArchetypeGuess.Deck)
    }

    @Test fun `single misdetection does not kill the true deck`() {
        val inf = OpponentDeckInferencer(Fx.meta)
        listOf("hog_rider", "golem", "cannon", "ice_spirit", "the_log").forEach { inf.feed(it) }
        assertEquals("hog_26", inf.model.topDecks.first().first)
    }

    @Test fun `under 3 cards returns watch-for`() {
        val inf = OpponentDeckInferencer(Fx.meta)
        inf.feed("the_log")
        val g = inf.model.likelyArchetype
        assertTrue(g is ArchetypeGuess.Unknown)
        assertNotNull((g as ArchetypeGuess.Unknown).watchFor)
    }

    @Test fun `off-meta deck falls back to heuristic archetype`() {
        val inf = OpponentDeckInferencer(Fx.meta)
        listOf("golem", "x_bow", "giant_skeleton", "witch").forEach { inf.feed(it) }
        val g = inf.model.likelyArchetype
        assertTrue(g is ArchetypeGuess.Heuristic, "$g")
    }

    @Test fun `cycle tracker knows the last four plays are out of hand`() {
        val inf = OpponentDeckInferencer(Fx.meta)
        listOf("hog_rider", "ice_spirit", "the_log", "cannon", "fireball").forEach { inf.feed(it) }
        val c = inf.model.cycle
        assertEquals(listOf("ice_spirit", "the_log", "cannon", "fireball"), c.outOfHand.map { it.key })
        assertEquals("ice_spirit", c.nextCard?.key)
    }

    @Test fun `randomized - true deck in top 3 after 5 reveals in at least 90 percent of sims`() {
        val rnd = Random(42)
        var hits = 0
        val n = 1000
        val decks = Fx.meta.decks
        val allCards = Fx.catalog.all.map { it.key }
        repeat(n) {
            val d = decks[rnd.nextInt(decks.size)]
            val inf = OpponentDeckInferencer(Fx.meta)
            d.cards.shuffled(rnd).take(5).forEach { c ->
                inf.feed(c)
                if (rnd.nextFloat() < 0.03f) inf.feed(allCards[rnd.nextInt(allCards.size)])   // misdetection
            }
            if (inf.model.topDecks.take(3).any { it.first == d.id }) hits++
        }
        assertTrue(hits >= n * 0.9, "hits $hits / $n")
    }
}

class DeckContextEngineTest {
    @Test fun `locks the unique superset deck`() {
        val eng = DeckContextEngine { Fx.samples }
        val r = eng.update(Fx.hand("hog_rider", "cannon", "the_log", "skeletons"))
        assertEquals("sample_hog26", r.deck?.id)
    }

    @Test fun `ambiguous asks once per session`() {
        val a = Deck("a", "A", "hog_rider musketeer ice_golem cannon fireball the_log skeletons ice_spirit".split(" "))
        val b = Deck("b", "B", "hog_rider musketeer ice_golem cannon fireball the_log skeletons zap".split(" "))
        val eng = DeckContextEngine { listOf(a, b) }
        val f = Fx.hand("hog_rider", "musketeer", "ice_golem", "cannon")
        assertTrue(eng.update(f).needsUserPick)
        assertTrue(!eng.update(f).needsUserPick)
        eng.userPicked(b)
        assertEquals("b", eng.update(f).deck?.id)
    }

    @Test fun `unknown hand gives no deck`() {
        val eng = DeckContextEngine { Fx.samples }
        assertNull(eng.update(Fx.hand("pekka", "witch", "zap", "miner")).deck)
    }
}

class DecisionEngineTest {
    private val mk = Entity(7, "mega_knight", CardId("mega_knight"), Side.ENEMY, Tile(3, 16), Box(50f, 300f, 90f, 340f), 0, 9_000, 0.82f)

    @Test fun `MK at left bridge with Knight in hand and 4 elixir suggests Knight centre pull`() {
        val fs = Fx.hand("knight", "princess", "the_log", "goblin_gang", next = "inferno_tower", entities = listOf(mk))
        val s = DecisionEngine(Fx.catalog).decide(fs, Fx.logBait, OpponentModel.EMPTY, Fx.elixir(4.1f), MatchMode.DEFEND)
        assertNotNull(s)
        assertEquals("knight", s!!.card.key)
        assertEquals(Tile(8, 9), s.tile)
        assertTrue(s.reason.startsWith("MK push"), s.reason)
        assertTrue(s.followUp?.contains("Inferno") == true, "${s.followUp}")
    }

    @Test fun `mirrors the tile for a right-lane threat`() {
        val right = mk.copy(tile = Tile(14, 16))
        val fs = Fx.hand("knight", "princess", "the_log", "goblin_gang", entities = listOf(right))
        val s = DecisionEngine(Fx.catalog).decide(fs, Fx.logBait, OpponentModel.EMPTY, Fx.elixir(5f), MatchMode.DEFEND)
        assertEquals(Tile(17 - 8, 9), s!!.tile)
    }

    @Test fun `returns null when unaffordable`() {
        val fs = Fx.hand("knight", "princess", "the_log", "goblin_gang", entities = listOf(mk))
        assertNull(DecisionEngine(Fx.catalog).decide(fs, Fx.logBait, OpponentModel.EMPTY, Fx.elixir(2f), MatchMode.DEFEND))
    }

    @Test fun `returns null when threat confidence is below the gate`() {
        val fs = Fx.hand("knight", "princess", "the_log", "goblin_gang", entities = listOf(mk.copy(score = 0.5f)))
        assertNull(DecisionEngine(Fx.catalog).decide(fs, Fx.logBait, OpponentModel.EMPTY, Fx.elixir(6f), MatchMode.DEFEND))
    }

    @Test fun `leak warning in WAIT suggests a cheap cycle card`() {
        val fs = Fx.hand("hog_rider", "ice_spirit", "fireball", "musketeer")
        val s = DecisionEngine(Fx.catalog).decide(fs, Fx.hog, OpponentModel.EMPTY, Fx.elixir(9.6f), MatchMode.WAIT)
        assertEquals("ice_spirit", s!!.card.key)
    }
}
