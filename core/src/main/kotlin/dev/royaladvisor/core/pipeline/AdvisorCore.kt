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
    private val detectorAvailable: Boolean,
) {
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

    private fun newMatch(t: Long) {
        matchStartMs = t
        elixir.reset(); opponent.reset(); fsm.reset()
    }
}
