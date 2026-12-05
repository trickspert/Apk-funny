package dev.royaladvisor.core.vision

import dev.royaladvisor.core.catalog.RaJson
import dev.royaladvisor.core.constants.GameConstants
import dev.royaladvisor.core.model.TowerSlot
import kotlinx.serialization.Serializable

/**
 * Screen layout as fractions of the game viewport (portrait).
 * DEFAULT values are unverified starting points: calibrate on a replay of your own device.
 */
@Serializable
data class LayoutProfile(
    val arena: FRect,
    val handSlots: List<FRect>,
    val nextSlot: FRect,
    val elixirBar: FRect,
    val elixirDigit: FRect,
    val timer: FRect,
    val towers: Map<TowerSlot, FRect>,
    val gridCols: Int = GameConstants.GRID_COLS,
    val gridRows: Int = GameConstants.GRID_ROWS,
    val source: String = GameConstants.SOURCE,
) {
    init {
        require(handSlots.size == 4) { "need exactly 4 hand slots" }
    }

    companion object {
        val DEFAULT = LayoutProfile(
            // Arena crop measured by the KataCR dataset author on a 2.16 h/w phone (split_bbox_params part2_2.16);
            // the built-in detector was trained on exactly this crop.
            arena = FRect(0.021f, 0.073f, 0.960f, 0.700f),
            handSlots = listOf(
                FRect(0.225f, 0.840f, 0.170f, 0.120f),
                FRect(0.410f, 0.840f, 0.170f, 0.120f),
                FRect(0.595f, 0.840f, 0.170f, 0.120f),
                FRect(0.780f, 0.840f, 0.170f, 0.120f),
            ),
            nextSlot = FRect(0.030f, 0.880f, 0.110f, 0.080f),
            elixirBar = FRect(0.180f, 0.965f, 0.790f, 0.025f),
            elixirDigit = FRect(0.200f, 0.955f, 0.060f, 0.040f),
            timer = FRect(0.780f, 0.065f, 0.200f, 0.040f),
            towers = mapOf(
                TowerSlot.ENEMY_LEFT to FRect(0.150f, 0.150f, 0.180f, 0.012f),
                TowerSlot.ENEMY_KING to FRect(0.380f, 0.080f, 0.240f, 0.012f),
                TowerSlot.ENEMY_RIGHT to FRect(0.670f, 0.150f, 0.180f, 0.012f),
                TowerSlot.MY_LEFT to FRect(0.150f, 0.640f, 0.180f, 0.012f),
                TowerSlot.MY_KING to FRect(0.380f, 0.730f, 0.240f, 0.012f),
                TowerSlot.MY_RIGHT to FRect(0.670f, 0.640f, 0.180f, 0.012f),
            ),
        )
    }
}

/** A hand-card template captured from the user's own screen during calibration. */
@Serializable
data class HandTemplate(val card: String, val hash: Long, val patch: List<Float>)

/** Learned digit glyph (running average of normalized 12x16 patches). */
@Serializable
data class DigitTemplate(val digit: Int, val patch: List<Float>, val samples: Int)

/** Everything that is learned or calibrated per device. Persisted as JSON by the app. */
@Serializable
data class Calibration(
    val layout: LayoutProfile = LayoutProfile.DEFAULT,
    /** Hue (degrees) of the filled elixir bar. Learned from the elixir ROI; default is a magenta guess. */
    val elixirHue: Float = 305f,
    val myBarHue: Float = 205f,
    val enemyBarHue: Float = 355f,
    val handTemplates: List<HandTemplate> = emptyList(),
    val digitTemplates: List<DigitTemplate> = emptyList(),
    /** Labelled unit crops for the model-free health-bar detector. */
    val unitExemplars: List<UnitExemplar> = emptyList(),
) {
    val layoutCalibrated get() = !layout.source.startsWith(dev.royaladvisor.core.constants.GameConstants.SOURCE)

    fun toJson(): String = RaJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(s: String): Calibration = RaJson.decodeFromString(serializer(), s)
    }
}
