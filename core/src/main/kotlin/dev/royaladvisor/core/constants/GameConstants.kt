package dev.royaladvisor.core.constants

import dev.royaladvisor.core.model.Phase

/**
 * Every game-dependent constant lives here.
 * SOURCE: general game knowledge, NOT measured in this project. Verify against a replay (see docs §10.4).
 */
object GameConstants {
    const val SOURCE = "unverified"

    const val CONF_GATE = 0.6f
    const val DET_SCORE_MIN = 0.35f
    const val NMS_IOU = 0.45f

    const val ELIXIR_MAX = 10f
    const val ELIXIR_START = 5f

    /** Seconds per elixir point. */
    const val REGEN_SINGLE_S = 2.8f
    const val REGEN_DOUBLE_S = 1.4f
    const val REGEN_TRIPLE_S = 0.93f

    const val REGULATION_S = 180

    const val GRID_COLS = 18
    const val GRID_ROWS = 32

    /** Tiles with y < RIVER_Y are on my side (unverified; calibrate). */
    const val RIVER_Y = 15

    fun rateFor(phase: Phase): Float = when (phase) {
        Phase.SINGLE -> 1f / REGEN_SINGLE_S
        Phase.DOUBLE -> 1f / REGEN_DOUBLE_S
        Phase.TRIPLE -> 1f / REGEN_TRIPLE_S
        Phase.UNKNOWN -> 1f / REGEN_SINGLE_S
    }

    /** Nearest phase for a measured regen rate (elixir/s). */
    fun phaseForRate(rate: Float): Phase {
        val candidates = listOf(Phase.SINGLE, Phase.DOUBLE, Phase.TRIPLE)
        return candidates.minBy { kotlin.math.abs(rateFor(it) - rate) }
    }
}

/** Clock → phase mapping. Defaults are unverified and season-dependent. */
data class PhaseConfig(
    /** Double elixir starts when this many seconds of regulation remain. */
    val doubleAtRemainingS: Int = 60,
) {
    fun phaseFromClock(remainingS: Int?, overtime: Boolean?): Phase = when {
        remainingS == null -> Phase.UNKNOWN
        overtime == true -> Phase.DOUBLE
        remainingS <= doubleAtRemainingS -> Phase.DOUBLE
        else -> Phase.SINGLE
    }

    companion object {
        val DEFAULT = PhaseConfig()
    }
}
