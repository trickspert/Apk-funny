package dev.royaladvisor.core.pipeline

import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.catalog.MetaDb
import dev.royaladvisor.core.decision.DecisionEngine
import dev.royaladvisor.core.decision.MatchMode
import dev.royaladvisor.core.decision.MatchStateMachine
import dev.royaladvisor.core.decision.Suggestion
import dev.royaladvisor.core.deck.ActiveDeckContext
import dev.royaladvisor.core.deck.Deck
import dev.royaladvisor.core.deck.DeckContextEngine
import dev.royaladvisor.core.elixir.ElixirState
import dev.royaladvisor.core.elixir.ElixirTracker
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.opponent.OpponentDeckInferencer
import dev.royaladvisor.core.opponent.OpponentModel
import dev.royaladvisor.core.vision.RgbaFrame
import dev.royaladvisor.core.vision.VisionEngine

data class Diagnostics(
    val visionMs: Float = 0f,
    val enginesMs: Float = 0f,
    val analyzed: Long = 0,
    val dropped: Long = 0,
    val detectorAvailable: Boolean = false,
    val learnedDigits: Int = 0,
    val handTemplates: Int = 0,
)

data class AdvisorOutput(
    val frame: FrameState,
    val deck: ActiveDeckContext,
    val elixir: ElixirState,
    val opponent: OpponentModel,
    val mode: MatchMode,
    val suggestion: Suggestion?,
    val diag: Diagnostics,
    /** True for the first ~3 s of a match (opening animation): suggestions are suppressed. */
    val opening: Boolean,
)

/**
 * Wires every engine together. Pure Kotlin: the Android pipeline calls [process] on a worker thread,
 * tests call it directly with synthetic frames or [processState] with synthetic FrameStates.
 */
class AdvisorCore(
    val catalog: CardCatalog,
    metaDb: MetaDb,
    val vision: VisionEngine,
    decks: () -> List<Deck>,
    @Suppress("unused") detectorAvailable: Boolean = vision.detectorAvailable,
) {
    private val detectorAvailable get() = vision.detectorAvailable
    /** Called with hand templates the live enroller just learned (the app persists them). */
    var onHandLearned: ((List<dev.royaladvisor.core.vision.HandTemplate>) -> Unit)? = null
    private val costObserver = CostObserver()
    val deckEngine = DeckContextEngine(decks)
    private val elixir = ElixirTracker(catalog)
    private val opponent = OpponentDeckInferencer(metaDb)
    private val fsm = MatchStateMachine()
    private val decision = DecisionEngine(catalog, vision.calibration.layout.gridCols)
    private var inMatch = false
    private var matchStartMs = -1L
    private var lastMatchSeenMs = -1L
    private var analyzed = 0L

    fun process(f: RgbaFrame, dropped: Long = 0): AdvisorOutput {
        val t0 = System.nanoTime()
        val fs = vision.analyze(f)
        val t1 = System.nanoTime()
        return processState(fs, dropped, (t1 - t0) / 1e6f)
    }

    fun processState(fs: FrameState, dropped: Long = 0, visionMs: Float = 0f): AdvisorOutput {
        val t1 = System.nanoTime()
        analyzed++
        if (fs.screen == ScreenKind.MATCH) {
            // A gap of > 5 s without a match screen means a new match.
            if (!inMatch && (lastMatchSeenMs < 0 || fs.tMs - lastMatchSeenMs > 5000)) newMatch(fs.tMs)
            inMatch = true; lastMatchSeenMs = fs.tMs
        } else if (inMatch && fs.tMs - lastMatchSeenMs > 5000) inMatch = false

        val deck = deckEngine.update(fs)
        vision.restrictHandTo = deck.deck?.cardSet
        val el = elixir.update(fs, detectorAvailable)
        if (fs.screen == ScreenKind.MATCH) learnCosts(fs, el, deck.deck)
        val opp = if (fs.screen == ScreenKind.MATCH) opponent.update(fs, el.phase) else opponent.model
        val mode = fsm.update(fs, el, opp)
        val opening = matchStartMs >= 0 && fs.tMs - matchStartMs < 3000
        val sug = if (opening) null else decision.decide(fs, deck.deck, opp, el, mode)
        val t2 = System.nanoTime()
        return AdvisorOutput(
            fs, deck, el, opp, mode, sug,
            Diagnostics(visionMs, (t2 - t1) / 1e6f, analyzed, dropped, detectorAvailable,
                vision.digits.learnedDigits.size, vision.calibration.handTemplates.size),
            opening,
        )
    }

    /**
     * When a hand card leaves the hand, the elixir bar drops by its cost. Measure the drop
     * (max before vs min shortly after, regen-corrected) and feed it to the enroller, which
     * names clusters against the active deck.
     */
    private fun learnCosts(fs: FrameState, el: ElixirState, deck: Deck?) {
        val enr = vision.enroller
        if (enr.clusters.isEmpty()) return
        fun clusterOf(c: dev.royaladvisor.core.model.CardId?): Int? = when {
            c == null -> null
            c.key.startsWith("unk:") -> c.key.removePrefix("unk:").toIntOrNull()
            else -> enr.clusters.firstOrNull { it.label == c }?.id
        }
        val obs = costObserver.update(fs, el.rate) { slotCard -> clusterOf(slotCard) }
        for ((cid, cost) in obs) enr.recordCost(cid, cost)
        if (obs.isNotEmpty() && deck != null) {
            val newly = enr.autoLabel(deck.cards.map { dev.royaladvisor.core.model.CardId(it) }, catalog::cost)
            if (newly.isNotEmpty()) onHandLearned?.invoke(newly.mapNotNull(enr::toTemplate))
        }
    }

    /** Label a live cluster by hand (Teach screen) and persist it. */
    fun teachHand(clusterId: Int, card: dev.royaladvisor.core.model.CardId) {
        val enr = vision.enroller
        enr.label(clusterId, card)
        enr.clusters.firstOrNull { it.id == clusterId }?.let { c -> enr.toTemplate(c)?.let { onHandLearned?.invoke(listOf(it)) } }
    }

    private fun newMatch(t: Long) {
        costObserver.reset()
        matchStartMs = t
        elixir.reset(); opponent.reset(); fsm.reset()
    }
}

/** Pairs a hand-slot change with the elixir drop around it. Pure; unit-tested. */
class CostObserver(private val windowMs: Long = 800) {
    private val bars = ArrayDeque<Pair<Long, Float>>()
    private var prev: List<dev.royaladvisor.core.model.CardId?> = List(4) { null }
    private class Pending(val cluster: Int, val t0: Long, val preMax: Float)
    private val pending = ArrayList<Pending>()

    fun reset() { bars.clear(); prev = List(4) { null }; pending.clear() }

    /** Returns (clusterId, cost) observations that completed this frame. */
    fun update(fs: FrameState, rate: Float, clusterOf: (dev.royaladvisor.core.model.CardId?) -> Int?): List<Pair<Int, Int>> {
        val t = fs.tMs
        fs.elixirBarFill.takeIf { it.known }?.value?.let { bars.addLast(t to it) }
        while (bars.isNotEmpty() && t - bars.first().first > 3000) bars.removeFirst()
        val now = fs.hand.map { if (it.known) it.value else null }
        for (i in 0 until 4) {
            val a = prev[i]; val b = now[i]
            if (a != null && b != null && a != b && b !in prev) {
                val cid = clusterOf(a) ?: continue
                val pre = bars.filter { it.first in (t - 400)..t }.maxOfOrNull { it.second } ?: continue
                pending += Pending(cid, t, pre)
            }
        }
        prev = List(4) { now[it] ?: prev[it] }
        val done = ArrayList<Pair<Int, Int>>()
        val it = pending.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (t - p.t0 < windowMs) continue
            it.remove()
            val after = bars.filter { b -> b.first > p.t0 - 200 && b.first <= p.t0 + windowMs }
            val min = after.minByOrNull { b -> b.second } ?: continue
            val regen = rate * ((min.first - p.t0).coerceAtLeast(0) / 1000f)
            val cost = kotlin.math.round(p.preMax - min.second + regen).toInt()
            if (cost in 1..10) done += p.cluster to cost
        }
        return done
    }
}
