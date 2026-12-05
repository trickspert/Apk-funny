package dev.royaladvisor.core.model

import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.min

/** Stable card key, e.g. "hog_rider", "the_log". Matches detector labels and catalog keys. */
@Serializable
@JvmInline
value class CardId(val key: String) {
    override fun toString() = key
}

/** Arena tile. x: 0..cols-1 left→right. y: 0..rows-1 with y = 0 at MY back row. */
@Serializable
data class Tile(val x: Int, val y: Int)

enum class Side { MINE, ENEMY }

enum class Phase { SINGLE, DOUBLE, TRIPLE, UNKNOWN }

enum class ScreenKind { MATCH, NOT_MATCH }

enum class TowerSlot { ENEMY_LEFT, ENEMY_KING, ENEMY_RIGHT, MY_LEFT, MY_KING, MY_RIGHT }

enum class Archetype { BEATDOWN, CONTROL, CYCLE, BRIDGE_SPAM, BAIT, SIEGE }

/** A value with a confidence. value == null means UNKNOWN. */
data class Conf<out T>(val value: T?, val p: Float) {
    val known: Boolean get() = value != null && p >= dev.royaladvisor.core.constants.GameConstants.CONF_GATE

    companion object {
        private val UNKNOWN = Conf<Nothing>(null, 0f)
        fun <T> unknown(): Conf<T> = UNKNOWN
    }
}

/** Axis-aligned box in frame pixel coordinates. */
data class Box(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l
    val h get() = b - t
    val cx get() = (l + r) / 2f
    val cy get() = (t + b) / 2f
    val area get() = max(0f, w) * max(0f, h)

    fun iou(o: Box): Float {
        val iw = min(r, o.r) - max(l, o.l)
        val ih = min(b, o.b) - max(t, o.t)
        if (iw <= 0f || ih <= 0f) return 0f
        val inter = iw * ih
        val u = area + o.area - inter
        return if (u <= 0f) 0f else inter / u
    }

    fun overlapFractionWith(o: Box): Float {
        val iw = min(r, o.r) - max(l, o.l)
        val ih = min(b, o.b) - max(t, o.t)
        if (iw <= 0f || ih <= 0f || area <= 0f) return 0f
        return iw * ih / area
    }
}

/** Integer pixel rectangle, [left, right) x [top, bottom). */
data class IRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    val isEmpty get() = width <= 0 || height <= 0
    fun clampTo(w: Int, h: Int) = IRect(left.coerceIn(0, w), top.coerceIn(0, h), right.coerceIn(0, w), bottom.coerceIn(0, h))
}

/** Raw detector output. label is the model's class name (usually a card key). */
data class Detection(val label: String, val box: Box, val score: Float)

data class Entity(
    val id: Int,
    val label: String,
    val card: CardId?,
    val side: Side,
    val tile: Tile,
    val box: Box,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val score: Float,
)

data class Play(val card: CardId, val tMs: Long, val cost: Int, val side: Side, val tile: Tile?)

data class FrameState(
    val tMs: Long,
    val screen: ScreenKind,
    val hand: List<Conf<CardId>>,
    val next: Conf<CardId>,
    val elixirOcr: Conf<Int>,
    val elixirBarFill: Conf<Float>,
    val timerSec: Conf<Int>,
    val towers: Map<TowerSlot, Conf<Float>>,
    val entities: List<Entity>,
    val spawnsThisFrame: List<Entity>,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
) {
    companion object {
        fun nonMatch(tMs: Long, w: Int = 0, h: Int = 0) = FrameState(
            tMs, ScreenKind.NOT_MATCH, List(4) { Conf.unknown() }, Conf.unknown(), Conf.unknown(), Conf.unknown(),
            Conf.unknown(), emptyMap(), emptyList(), emptyList(), w, h,
        )
    }
}
