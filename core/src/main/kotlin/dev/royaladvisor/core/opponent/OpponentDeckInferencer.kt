package dev.royaladvisor.core.opponent

import dev.royaladvisor.core.catalog.MetaDb
import dev.royaladvisor.core.constants.GameConstants
import dev.royaladvisor.core.elixir.OpponentElixir
import dev.royaladvisor.core.model.Archetype
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.Phase
import dev.royaladvisor.core.model.Play
import dev.royaladvisor.core.model.Side
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

sealed interface ArchetypeGuess {
    data class Unknown(val watchFor: CardId?) : ArchetypeGuess
    data class Deck(val deckId: String, val deckName: String, val archetype: Archetype, val p: Float) : ArchetypeGuess
    data class Mixed(val mass: Map<Archetype, Float>) : ArchetypeGuess
    data class Heuristic(val archetype: Archetype) : ArchetypeGuess

    fun archetypeOrNull(minP: Float = GameConstants.CONF_GATE): Archetype? = when (this) {
        is Deck -> archetype
        is Mixed -> mass.maxByOrNull { it.value }?.takeIf { it.value >= minP }?.key
        is Heuristic -> archetype
        is Unknown -> null
    }
}

/**
 * The game's hand is a queue: 4 in hand + 4 waiting. A played card goes to the back of the queue and
 * comes back after 4 more plays, so the last 4 plays are exactly the cards NOT in hand.
 */
data class CycleEstimate(
    val outOfHand: List<CardId>,      // last ≤4 plays, oldest first; first = their next card
    val nextCard: CardId?,
    val inHand: List<CardId>,         // only when all 8 cards are known
    val reliable: Boolean,
)

data class OpponentModel(
    val seenCards: List<CardId>,
    val likelyArchetype: ArchetypeGuess,
    val topDecks: List<Pair<String, Float>>,
    val likelyRemaining: List<Pair<CardId, Float>>,
    val opponentElixirEstimate: Float,
    val opponentElixirBand: Float,
    val cycle: CycleEstimate,
    val playCount: Int,
) {
    companion object {
        val EMPTY = OpponentModel(emptyList(), ArchetypeGuess.Unknown(null), emptyList(), emptyList(),
            GameConstants.ELIXIR_START, 0f, CycleEstimate(emptyList(), null, emptyList(), false), 0)
    }
}

class OpponentDeckInferencer(
    private val db: MetaDb,
    private val pMiss: Double = 0.02,
    private val detectionMissRate: Float = 0.1f,
) {
    private val catalog = db.catalog
    private val seen = LinkedHashMap<CardId, Long>()
    private val playLog = ArrayList<Play>()
    private var logPost = prior()
    private val oppElixir = OpponentElixir()
    private var lastT = -1L
    private var lastModel = OpponentModel.EMPTY

    private fun prior() = DoubleArray(db.decks.size) { ln(db.decks[it].popularity.coerceAtLeast(1e-4)) }

    fun reset() {
        seen.clear(); playLog.clear(); logPost = prior(); oppElixir.reset(); lastT = -1L; lastModel = OpponentModel.EMPTY
    }

    val model get() = lastModel

    /** Frame-driven update. [phase] drives the regen rate of the opponent elixir estimate. */
    fun update(fs: FrameState, phase: Phase): OpponentModel {
        val t = fs.tMs
        val dt = if (lastT < 0) 0f else ((t - lastT) / 1000f).coerceIn(0f, 2f)
        lastT = t
        val candidates = fs.spawnsThisFrame
            .filter { it.side == Side.ENEMY && it.card != null && it.score >= GameConstants.CONF_GATE }
            .map { Play(it.card!!, t, catalog.cost(it.card), Side.ENEMY, it.tile) }
        val newPlays = dedupe(candidates)
        newPlays.forEach(::record)
        val (m, b) = oppElixir.update(dt, GameConstants.rateFor(phase), newPlays, detectionMissRate)
        lastModel = build(m, b)
        return lastModel
    }

    /** Direct feed (tests, manual entry). */
    fun feed(card: String, tMs: Long = (playLog.lastOrNull()?.tMs ?: 0L) + 3000L) {
        val id = CardId(card)
        record(Play(id, tMs, catalog.cost(id), Side.ENEMY, null))
        lastModel = build(lastModel.opponentElixirEstimate, lastModel.opponentElixirBand)
    }

    /** Multi-unit cards spawn several tracks: same card within 1.2 s and 4 tiles is one play. */
    private fun dedupe(c: List<Play>): List<Play> {
        val out = ArrayList<Play>()
        for (p in c) {
            val dup = (out + playLog.takeLast(6)).any { q ->
                q.card == p.card && abs(q.tMs - p.tMs) <= 1200 &&
                    (q.tile == null || p.tile == null || abs(q.tile.x - p.tile.x) + abs(q.tile.y - p.tile.y) <= 4)
            }
            if (!dup) out += p
        }
        return out
    }

    private fun record(p: Play) {
        playLog += p
        if (seen.putIfAbsent(p.card, p.tMs) == null) {
            val lOut = ln(pMiss)
            for (i in logPost.indices) if (p.card !in db.decks[i].cardSet) logPost[i] += lOut
        }
    }

    fun posterior(): DoubleArray {
        val m = logPost.max()
        val w = DoubleArray(logPost.size) { exp(logPost[it] - m) }
        val s = w.sum()
        for (i in w.indices) w[i] /= s
        return w
    }

    private fun build(eMean: Float, eBand: Float): OpponentModel {
        val p = posterior()
        val order = p.indices.sortedByDescending { p[it] }
        val top = order.take(5).map { db.decks[it].id to p[it].toFloat() }

        val cardP = HashMap<CardId, Double>()
        for (i in p.indices) if (p[i] > 1e-4) for (c in db.decks[i].cardSet) if (c !in seen) cardP.merge(c, p[i], Double::plus)
        val remaining = cardP.entries.sortedByDescending { it.value }.take(6).map { it.key to it.value.toFloat().coerceAtMost(1f) }

        val fitsAny = db.decks.any { d -> seen.keys.all { it in d.cardSet } }
        val best = db.decks[order[0]]
        val guess = when {
            seen.size < 3 -> ArchetypeGuess.Unknown(highestEntropyCard(cardP))
            fitsAny && p[order[0]] >= 0.7 -> ArchetypeGuess.Deck(best.id, best.name, best.archetype, p[order[0]].toFloat())
            fitsAny -> ArchetypeGuess.Mixed(archetypeMass(p))
            else -> ArchetypeGuess.Heuristic(heuristicArchetype())
        }
        return OpponentModel(seen.keys.toList(), guess, top, remaining, eMean, eBand, cycle(), playLog.size)
    }

    private fun archetypeMass(p: DoubleArray): Map<Archetype, Float> {
        val m = HashMap<Archetype, Float>()
        for (i in p.indices) m.merge(db.decks[i].archetype, p[i].toFloat(), Float::plus)
        return m
    }

    /** The card whose presence is most uncertain (p ≈ 0.5) tells us the most when it shows up. */
    private fun highestEntropyCard(cardP: Map<CardId, Double>): CardId? =
        cardP.maxByOrNull { (_, q) ->
            val x = q.coerceIn(1e-6, 1 - 1e-6); -(x * ln(x) + (1 - x) * ln(1 - x))
        }?.key

    fun heuristicArchetype(): Archetype {
        val cards = seen.keys
        if (cards.isEmpty()) return Archetype.CONTROL
        val avg = cards.map(catalog::cost).average()
        val roles = cards.flatMap(catalog::roles).groupingBy { it }.eachCount()
        val bridgePlays = playLog.count { it.tile != null && it.tile.y in 14..18 }
        return when {
            (roles["siege"] ?: 0) >= 1 -> Archetype.SIEGE
            (roles["tank"] ?: 0) >= 1 && avg >= 4.0 -> Archetype.BEATDOWN
            (roles["bait_target"] ?: 0) >= 2 -> Archetype.BAIT
            playLog.size >= 4 && bridgePlays >= playLog.size / 2 -> Archetype.BRIDGE_SPAM
            avg <= 3.0 -> Archetype.CYCLE
            else -> Archetype.CONTROL
        }
    }

    private fun cycle(): CycleEstimate {
        val last4 = playLog.takeLast(4).map { it.card }
        val distinct = last4.toSet().size == last4.size
        val inHand = if (seen.size >= 8 && distinct && last4.size == 4) seen.keys.filter { it !in last4 } else emptyList()
        return CycleEstimate(
            outOfHand = last4, nextCard = if (last4.size == 4) last4.first() else null,
            inHand = inHand, reliable = distinct && detectionMissRate <= 0.15f,
        )
    }
}
