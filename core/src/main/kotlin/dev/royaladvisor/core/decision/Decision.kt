package dev.royaladvisor.core.decision

import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.constants.GameConstants
import dev.royaladvisor.core.constants.GameConstants.CONF_GATE
import dev.royaladvisor.core.deck.CounterRule
import dev.royaladvisor.core.deck.Deck
import dev.royaladvisor.core.deck.Lane
import dev.royaladvisor.core.elixir.ElixirState
import dev.royaladvisor.core.model.Archetype
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Entity
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.model.Side
import dev.royaladvisor.core.model.Tile
import dev.royaladvisor.core.model.TowerSlot
import dev.royaladvisor.core.opponent.OpponentModel
import kotlin.math.exp
import kotlin.math.hypot

enum class MatchMode { WAIT, DEFEND, COUNTERPUSH, SPELL_CYCLE, OVERTIME }

data class Suggestion(
    val card: CardId,
    val handSlot: Int,          // 0..3, or -1 for a next-card pre-hint
    val tile: Tile,
    val cost: Int,
    val confidence: Float,
    val reason: String,
    val mode: MatchMode,
    val preHint: Boolean = false,
    val followUp: String? = null,
)

class MatchStateMachine(private val minDwellMs: Long = 600) {
    var mode = MatchMode.WAIT
        private set
    private var since = 0L
    private var defenders: Set<Int> = emptySet()
    private var lastThreatMs = -1L
    private val towerHist = HashMap<TowerSlot, Pair<Long, Float>>()

    fun reset() { mode = MatchMode.WAIT; since = 0L; defenders = emptySet(); lastThreatMs = -1; towerHist.clear() }

    fun update(fs: FrameState, el: ElixirState, opp: OpponentModel, overtime: Boolean = false): MatchMode {
        if (fs.screen != ScreenKind.MATCH) { reset(); return mode }
        val t = fs.tMs
        val threats = fs.entities.filter { it.side == Side.ENEMY && it.tile.y <= GameConstants.RIVER_Y + 3 }
        if (threats.isNotEmpty()) lastThreatMs = t
        val myUnits = fs.entities.filter { it.side == Side.MINE }
        val towerDrop = myTowerDropping(fs)

        val next = when {
            threats.isNotEmpty() || towerDrop -> {
                defenders = myUnits.filter { it.tile.y <= GameConstants.RIVER_Y }.map { it.id }.toSet()
                MatchMode.DEFEND
            }
            (mode == MatchMode.DEFEND || mode == MatchMode.COUNTERPUSH) && t - lastThreatMs < 6000 &&
                myUnits.any { it.id in defenders } -> MatchMode.COUNTERPUSH
            overtime -> MatchMode.OVERTIME
            opp.likelyArchetype.archetypeOrNull() in setOf(Archetype.BAIT, Archetype.CYCLE) -> MatchMode.SPELL_CYCLE
            else -> MatchMode.WAIT
        }
        if (next != mode && (next == MatchMode.DEFEND || t - since >= minDwellMs)) { mode = next; since = t }
        return mode
    }

    private fun myTowerDropping(fs: FrameState): Boolean {
        var dropping = false
        for (slot in listOf(TowerSlot.MY_LEFT, TowerSlot.MY_KING, TowerSlot.MY_RIGHT)) {
            val c = fs.towers[slot] ?: continue
            val v = c.takeIf { it.known }?.value ?: continue
            val prev = towerHist[slot]
            if (prev != null && fs.tMs - prev.first < 1500 && prev.second - v > 0.02f) dropping = true
            towerHist[slot] = fs.tMs to v
        }
        return dropping
    }
}

/**
 * Picks one suggestion from MY deck: (a) in hand (or next → pre-hint), (b) affordable,
 * (c) weighted by the inferred opponent archetype. Silence beats a bad hint: < CONF_GATE → null.
 */
class DecisionEngine(
    private val catalog: CardCatalog,
    private val cols: Int = GameConstants.GRID_COLS,
    private val cooldownMs: Long = 1500,
) {
    private data class Candidate(
        val card: CardId, val slot: Int, val tile: Tile, val cost: Int,
        val score: Float, val confidence: Float, val reason: String, val preHint: Boolean = false, val followUp: String? = null,
    )

    private val knowledge = CounterKnowledge(catalog)
    private var lastKey: String? = null
    private var lastAt = 0L

    fun decide(fs: FrameState, deck: Deck?, opp: OpponentModel, el: ElixirState, mode: MatchMode): Suggestion? {
        if (deck == null || fs.screen != ScreenKind.MATCH || !el.active || el.elixirConfidence < CONF_GATE) return null
        val hand = fs.hand.mapIndexedNotNull { i, c -> if (c.known) i to c.value!! else null }
        if (hand.isEmpty()) return null

        val cands = when (mode) {
            MatchMode.DEFEND, MatchMode.OVERTIME -> defend(fs, deck, opp, el, hand)
            MatchMode.COUNTERPUSH -> counterpush(fs, deck, el, hand)
            MatchMode.SPELL_CYCLE -> spellCycle(fs, deck, opp, el, hand)
            MatchMode.WAIT -> waitAdvice(deck, el, hand)
        }
        val best = cands.filter { !it.preHint }.maxByOrNull { it.score } ?: cands.maxByOrNull { it.score } ?: return null
        if (best.confidence < CONF_GATE) return null
        if (!best.preHint && best.cost > el.myElixir + 0.05f) return null

        val key = "${best.card}@${best.tile}"
        if (key != lastKey || fs.tMs - lastAt >= cooldownMs) { lastKey = key; lastAt = fs.tMs }
        return Suggestion(best.card, best.slot, best.tile, best.cost, best.confidence, best.reason.take(48), mode, best.preHint, best.followUp)
    }

    // ---------------------------------------------------------------- DEFEND
    private fun defend(fs: FrameState, d: Deck, opp: OpponentModel, el: ElixirState, hand: List<Pair<Int, CardId>>): List<Candidate> {
        // Identified threats first; an unidentified enemy unit on my side still triggers generic defence.
        val enemies = fs.entities.filter { it.side == Side.ENEMY }
        val threat = enemies.filter { it.card != null }.maxByOrNull(::threatValue)
            ?: enemies.filter { it.tile.y <= GameConstants.RIVER_Y + 3 }.minByOrNull { it.tile.y }
            ?: return emptyList()
        val handWritten = threat.card?.let { d.context.counters[it.key] }.orEmpty().sortedBy { it.priority }
        val rules: List<Pair<CounterRule, Float>> = if (handWritten.isNotEmpty()) handWritten.map { it to 1f }
            else knowledge.counters(threat.card, d).map { it.rule to it.fit }
        val matchW = opp.likelyArchetype.archetypeOrNull()?.let { d.context.matchupWeights[it] } ?: 1f
        val threatCost = threat.card?.let(catalog::cost) ?: 4
        val out = ArrayList<Candidate>()
        for ((r, fit) in rules) {
            val card = CardId(r.card)
            val cost = catalog.cost(card)
            val slot = hand.firstOrNull { it.second == card }?.first
            if (slot == null) {
                if (fs.next.known && fs.next.value == card) {
                    out += Candidate(card, -1, resolveTile(r, threat), cost, 0.1f,
                        minOf(threat.score, fs.next.p, el.elixirConfidence), "${catalog.name(card)} next, $cost elixir.", preHint = true)
                }
                continue
            }
            if (el.myElixir < r.elixirThreshold) continue
            val tradeW = sigmoid((threatCost - cost).toFloat() / 2f)
            val towerW = towerPreserved(r, threat)
            val conf = minOf(threat.score.coerceAtLeast(if (threat.card == null) 0.65f else 0f), fs.hand[slot].p, el.elixirConfidence)
            val followUp = rules.firstOrNull { it.first.card != r.card && fs.next.value == CardId(it.first.card) }?.let { (r2, _) ->
                val c2 = catalog.cost(CardId(r2.card))
                val wait = ((c2 - (el.myElixir - cost)).coerceAtLeast(0f) * el.secondsPerElixir)
                "${catalog.name(CardId(r2.card))} next, $c2 elixir, ~${"%.1f".format(wait)}s"
            }
            out += Candidate(card, slot, resolveTile(r, threat), cost,
                fit * tradeW * towerW * matchW - 0.05f * r.priority, conf, r.reason, followUp = followUp)
        }
        return out
    }

    private fun threatValue(e: Entity): Float {
        val cost = catalog.cost(e.card!!).toFloat()
        val proximity = 1f + (GameConstants.RIVER_Y + 3 - e.tile.y).coerceAtLeast(0) / 6f
        return cost * proximity
    }

    private fun towerPreserved(r: CounterRule, threat: Entity): Float {
        val roles = threat.card?.let(catalog::roles).orEmpty()
        val centrePull = r.lane == Lane.MIRROR_TO_THREAT && r.tile.x in (cols / 2 - 3)..(cols / 2 + 2)
        return when {
            threat.tile.y < 6 -> 0.3f                                                     // already at my tower
            centrePull && ("building_targeter" in roles || "tank" in roles) -> 1.0f
            else -> 0.6f
        }
    }

    fun resolveTile(r: CounterRule, threat: Entity): Tile {
        val threatRight = threat.tile.x >= cols / 2
        return when (r.lane) {
            Lane.FIXED -> r.tile
            Lane.ON_THREAT -> threat.tile
            Lane.IN_FRONT -> Tile(threat.tile.x, (threat.tile.y - 1).coerceAtLeast(0))
            Lane.MIRROR_TO_THREAT -> if (threatRight) Tile(cols - 1 - r.tile.x, r.tile.y) else r.tile
        }
    }

    // ---------------------------------------------------------------- COUNTERPUSH
    private fun counterpush(fs: FrameState, d: Deck, el: ElixirState, hand: List<Pair<Int, CardId>>): List<Candidate> {
        val wc = d.context.winCondition ?: return emptyList()
        val card = CardId(wc.card)
        val slot = hand.firstOrNull { it.second == card }?.first ?: return emptyList()
        val cost = catalog.cost(card)
        if (el.myElixir < cost + 1) return emptyList()
        val defender = fs.entities.filter { it.side == Side.MINE }.maxByOrNull { it.tile.y } ?: return emptyList()
        val right = defender.tile.x >= cols / 2
        val bridge = if (right) Tile(cols - 4, GameConstants.RIVER_Y - 1) else Tile(3, GameConstants.RIVER_Y - 1)
        val tilesToBridge = (bridge.y - defender.tile.y).coerceAtLeast(0)
        val secs = tilesToBridge / 1.0f   // ~1 tile/s medium speed: unverified, tune in replay
        val conf = minOf(fs.hand[slot].p, el.elixirConfidence, defender.score)
        return listOf(Candidate(card, slot, bridge, cost, 0.8f, conf,
            "${catalog.name(card)} at bridge in ${"%.0f".format(secs)}s, ${el.myElixir.toInt()} elixir."))
    }

    // ---------------------------------------------------------------- SPELL_CYCLE
    private fun spellCycle(fs: FrameState, d: Deck, opp: OpponentModel, el: ElixirState, hand: List<Pair<Int, CardId>>): List<Candidate> {
        val out = ArrayList<Candidate>()
        // 1) Their counter to my win condition is out of cycle → push now.
        val wc = d.context.winCondition
        if (wc != null && opp.cycle.reliable) {
            val outCounters = opp.cycle.outOfHand.filter { it.key in d.context.hardCounters }
            val card = CardId(wc.card)
            val slot = hand.firstOrNull { it.second == card }?.first
            if (outCounters.isNotEmpty() && slot != null && el.myElixir >= catalog.cost(card)) {
                val tile = Tile(3, GameConstants.RIVER_Y - 1)
                out += Candidate(card, slot, tile, catalog.cost(card), 0.9f, minOf(fs.hand[slot].p, el.elixirConfidence),
                    "Their ${catalog.name(outCounters.first())} out of cycle: ${catalog.name(card)}.")
            }
        }
        // 2) Value spell on a clump worth ≥ 2× the spell.
        for ((slot, card) in hand) {
            if (!catalog.isSpell(card)) continue
            val cost = catalog.cost(card)
            if (el.myElixir < cost) continue
            val enemies = fs.entities.filter { it.side == Side.ENEMY && it.card != null }
            for (c in enemies) {
                val clump = enemies.filter { hypot((it.tile.x - c.tile.x).toFloat(), (it.tile.y - c.tile.y).toFloat()) <= 2.5f }
                val value = clump.sumOf { e -> catalog.cost(e.card!!).toDouble() / (catalog[e.card]?.units ?: 1) }
                if (value >= 2.0 * cost) {
                    out += Candidate(card, slot, c.tile, cost, (value / cost).toFloat() / 4f,
                        minOf(fs.hand[slot].p, el.elixirConfidence, clump.minOf { it.score }),
                        "${catalog.name(card)} clump, +${"%.0f".format(value - cost)}.")
                }
            }
        }
        return out
    }

    // ---------------------------------------------------------------- WAIT
    private fun waitAdvice(d: Deck, el: ElixirState, hand: List<Pair<Int, CardId>>): List<Candidate> {
        val secsToCap = (GameConstants.ELIXIR_MAX - el.myElixir) * el.secondsPerElixir
        if (secsToCap > 2.5f) return emptyList()
        val (slot, card) = hand.filter { !catalog.isSpell(it.second) }.minByOrNull { catalog.cost(it.second) } ?: return emptyList()
        val cost = catalog.cost(card)
        if (cost > 3) return emptyList()
        return listOf(Candidate(card, slot, Tile(cols / 2, 1), cost, 0.3f, el.elixirConfidence,
            "Leaking: cycle ${catalog.name(card)} back."))
    }

    private fun sigmoid(x: Float) = 1f / (1f + exp(-x))
}
