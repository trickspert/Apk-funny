package dev.royaladvisor.core.elixir

import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.constants.GameConstants
import dev.royaladvisor.core.constants.GameConstants.ELIXIR_MAX
import dev.royaladvisor.core.constants.PhaseConfig
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.Phase
import dev.royaladvisor.core.model.Play
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.model.Side
import kotlin.math.abs
import kotlin.math.sqrt

data class ElixirState(
    val myElixir: Float,
    val rate: Float,
    val phase: Phase,
    val phaseFromClock: Boolean,
    val elixirConfidence: Float,
    val leaked: Float,
    val lastPlays: List<Play>,
    val active: Boolean = true,
) {
    val secondsPerElixir get() = if (rate > 1e-4f) 1f / rate else Float.POSITIVE_INFINITY

    companion object {
        fun inactive() = ElixirState(0f, 0f, Phase.UNKNOWN, false, 0f, 0f, emptyList(), active = false)
    }
}

/**
 * Detects MY plays: a hand slot changes from card A to card B and (when a detector is available)
 * a MINE-side spawn of A appears within ±[windowMs]. Without a detector, the hand change alone counts.
 */
class MyPlayDetector(private val catalog: CardCatalog, private val windowMs: Long = 600) {
    private var prevHand: List<CardId?> = List(4) { null }
    private val pendingRemovals = ArrayList<Pair<CardId, Long>>()
    private val pendingSpawns = ArrayList<Pair<CardId, Long>>()

    fun reset() { prevHand = List(4) { null }; pendingRemovals.clear(); pendingSpawns.clear() }

    fun update(fs: FrameState, requireSpawn: Boolean): List<Play> {
        val t = fs.tMs
        val now = fs.hand.map { if (it.known) it.value else null }
        for (i in 0 until 4) {
            val a = prevHand[i]; val b = now[i]
            if (a != null && b != null && a != b && b !in prevHand) pendingRemovals += a to t
        }
        // Keep the last known card per slot when a slot is momentarily unreadable.
        prevHand = List(4) { now[it] ?: prevHand[it] }
        for (e in fs.spawnsThisFrame) if (e.side == Side.MINE && e.card != null) pendingSpawns += e.card to t

        val plays = ArrayList<Play>()
        val itR = pendingRemovals.iterator()
        while (itR.hasNext()) {
            val (card, tr) = itR.next()
            val match = pendingSpawns.firstOrNull { it.first == card && abs(it.second - tr) <= windowMs }
            when {
                match != null -> { pendingSpawns.remove(match); plays += Play(card, tr, catalog.cost(card), Side.MINE, null); itR.remove() }
                !requireSpawn -> { plays += Play(card, tr, catalog.cost(card), Side.MINE, null); itR.remove() }
                t - tr > windowMs -> itR.remove()
            }
        }
        pendingSpawns.removeAll { t - it.second > windowMs }
        return plays
    }
}

/**
 * 2-state Kalman filter, x = [elixir, rate].
 * Measurements: OCR integer (floor of true value) and continuous bar fill.
 * Control input: confirmed plays (−cost). Rate gets a pseudo-measurement from the clock phase when known.
 * Tiebreak between OCR, bar and play history: whichever two agree win (docs §5.4).
 */
class ElixirTracker(
    private val catalog: CardCatalog,
    private val cfg: PhaseConfig = PhaseConfig.DEFAULT,
) {
    private var e = GameConstants.ELIXIR_START
    private var r = 1f / GameConstants.REGEN_SINGLE_S
    private var p00 = 0.25f; private var p01 = 0f; private var p11 = 4e-4f
    private val qE = 0.02f; private val qR = 2e-5f
    private var rOcr = 0.35f
    private val rBar = 0.08f
    private var lastT = -1L
    private var leaked = 0f
    private val plays = ArrayDeque<Play>()
    private var disagreeSince = -1L
    private var ocrDistrustUntil = -1L
    private val playDetector = MyPlayDetector(catalog)

    fun reset() {
        e = GameConstants.ELIXIR_START; r = 1f / GameConstants.REGEN_SINGLE_S
        p00 = 0.25f; p01 = 0f; p11 = 4e-4f; lastT = -1L; leaked = 0f; plays.clear()
        disagreeSince = -1L; ocrDistrustUntil = -1L; playDetector.reset()
    }

    fun update(fs: FrameState, detectorAvailable: Boolean, overtime: Boolean? = null): ElixirState {
        if (fs.screen != ScreenKind.MATCH) return ElixirState.inactive()
        val t = fs.tMs
        val dt = if (lastT < 0) 0f else ((t - lastT) / 1000f).coerceIn(0f, 2f)
        lastT = t

        val clockPhase = cfg.phaseFromClock(fs.timerSec.takeIf { it.known }?.value, overtime)

        // ---- predict
        val pred = e + r * dt
        if (pred > ELIXIR_MAX) leaked += pred - ELIXIR_MAX
        e = pred.coerceIn(0f, ELIXIR_MAX)
        // P = F P Fᵀ + Q, F = [[1, dt], [0, 1]]
        val n00 = p00 + 2 * dt * p01 + dt * dt * p11 + qE * dt
        val n01 = p01 + dt * p11
        val n11 = p11 + qR * dt
        p00 = n00; p01 = n01; p11 = n11

        if (clockPhase != Phase.UNKNOWN) measureRate(GameConstants.rateFor(clockPhase), 4e-5f)

        // ---- control: my plays
        for (pl in playDetector.update(fs, requireSpawn = detectorAvailable)) {
            e = (e - pl.cost).coerceAtLeast(0f)
            p00 += 0.05f
            plays.addLast(pl); if (plays.size > 16) plays.removeFirst()
        }

        // ---- measurements
        val ocr = fs.elixirOcr.takeIf { it.known }?.value
        val bar = fs.elixirBarFill.takeIf { it.known }?.value
        val ocrR = if (t < ocrDistrustUntil) rOcr * 4f else rOcr
        if (ocr != null) measureElixir(if (ocr >= 10) 10f else ocr + 0.5f, ocrR)
        if (bar != null) measureElixir(bar, rBar)

        reanchor(t, ocr, bar)

        val sigma = sqrt(p00.coerceAtLeast(0f))
        val measuredPhase = GameConstants.phaseForRate(r)
        val phase = if (clockPhase != Phase.UNKNOWN) clockPhase else measuredPhase
        return ElixirState(
            myElixir = e, rate = r, phase = phase, phaseFromClock = clockPhase != Phase.UNKNOWN,
            elixirConfidence = (1f - sigma / 1.5f).coerceIn(0f, 1f), leaked = leaked, lastPlays = plays.toList(),
        )
    }

    private fun measureElixir(z: Float, rVar: Float) {
        val y = z - e
        val s = p00 + rVar
        val k0 = p00 / s; val k1 = p01 / s
        e = (e + k0 * y).coerceIn(0f, ELIXIR_MAX)
        // Don't learn a rate from the cap plateau.
        if (e < ELIXIR_MAX - 0.05f) r = (r + k1 * y).coerceIn(0f, 1.5f)
        val n00 = (1 - k0) * p00
        val n01 = (1 - k0) * p01
        val n11 = p11 - k1 * p01
        p00 = n00; p01 = n01; p11 = n11.coerceAtLeast(1e-7f)
    }

    private fun measureRate(z: Float, rVar: Float) {
        val y = z - r
        val s = p11 + rVar
        val k0 = p01 / s; val k1 = p11 / s
        e = (e + k0 * y).coerceIn(0f, ELIXIR_MAX)
        r += k1 * y
        val n00 = p00 - k0 * p01
        val n01 = (1 - k1) * p01
        val n11 = (1 - k1) * p11
        p00 = n00.coerceAtLeast(1e-6f); p01 = n01; p11 = n11.coerceAtLeast(1e-7f)
    }

    /**
     * OCR and bar agree with each other but not with the filter for > 2 s → play history is wrong: snap.
     * Bar agrees with the filter but OCR doesn't → OCR is wrong: distrust it for 5 s.
     */
    private fun reanchor(t: Long, ocr: Int?, bar: Float?) {
        if (bar == null) { disagreeSince = -1; return }
        val pixelsAgree = ocr == null || abs((ocr + 0.5f).coerceAtMost(10f) - bar) < 1f
        if (ocr != null && !pixelsAgree && abs(bar - e) < 0.6f) ocrDistrustUntil = t + 5000
        if (pixelsAgree && abs(bar - e) > 1f) {
            if (disagreeSince < 0) disagreeSince = t
            if (t - disagreeSince > 2000) { e = bar; p00 = 0.1f; disagreeSince = -1 }
        } else disagreeSince = -1
    }
}

/** Opponent elixir from regen and observed play costs, with an uncertainty band. Never exact. */
class OpponentElixir {
    private var mean = GameConstants.ELIXIR_START
    private var varE = 0f

    fun reset() { mean = GameConstants.ELIXIR_START; varE = 0f }

    fun update(dtS: Float, rate: Float, plays: List<Play>, missRate: Float): Pair<Float, Float> {
        mean = (mean + rate * dtS).coerceAtMost(ELIXIR_MAX)
        varE += 0.01f * dtS
        for (p in plays) {
            mean -= p.cost
            if (mean < 0f) { mean = 0f; varE += 1f }   // impossible → missed regen or misread card
            varE += 0.15f
        }
        if (mean >= ELIXIR_MAX - 0.01f) varE *= 0.5f   // at cap the uncertainty collapses
        val band = (1.96f * sqrt(varE + missRate * 4f)).coerceAtMost(5f)
        return mean to band
    }
}
