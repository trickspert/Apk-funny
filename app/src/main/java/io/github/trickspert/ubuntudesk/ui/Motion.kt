package io.github.trickspert.ubuntudesk.ui

import android.view.animation.PathInterpolator
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/** Easing curves (cubic-bezier, the same family Apple and Material use for "emphasized" motion). */
object Ease {
    val emphasized = PathInterpolator(0.2f, 0f, 0f, 1f)
    val decelerate = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    val accelerate = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
    val standard = PathInterpolator(0.2f, 0f, 0f, 1f)
    val smooth = PathInterpolator(0.4f, 0f, 0.2f, 1f)
}

/** A value animated over time toward a target with an easing curve. Call [step] every frame. */
class Tween(initial: Float = 0f) {
    var value = initial; private set
    var target = initial; private set
    private var from = initial
    private var start = 0L
    private var duration = 0L
    private var interp: android.view.animation.Interpolator = Ease.emphasized

    val running get() = value != target

    fun to(t: Float, durationMs: Long = 300, curve: android.view.animation.Interpolator = Ease.emphasized, now: Long = Clock.now()) {
        if (t == target && (running || value == t)) return
        from = value; target = t; start = now; duration = durationMs; interp = curve
        if (durationMs <= 0) value = t
    }

    fun snap(v: Float) { value = v; target = v; from = v }

    /** @return true while still moving. */
    fun step(now: Long): Boolean {
        if (value == target) return false
        val f = if (duration <= 0) 1f else ((now - start).toFloat() / duration).coerceIn(0f, 1f)
        value = if (f >= 1f) target else from + (target - from) * interp.getInterpolation(f)
        return value != target
    }
}

/**
 * Damped spring (critically damped or bouncy), integrated analytically per frame so it is
 * stable at any frame rate. dampingRatio < 1 overshoots a little: the "liquid" feel.
 */
class Spring(initial: Float = 0f, var stiffness: Float = 420f, var dampingRatio: Float = 0.78f) {
    var value = initial; private set
    var velocity = 0f
    var target = initial
    private var last = 0L

    val running get() = abs(value - target) > 0.0005f || abs(velocity) > 0.005f

    fun snap(v: Float) { value = v; target = v; velocity = 0f }

    fun step(now: Long): Boolean {
        if (last == 0L || now - last > 100) last = now - 16
        var dt = (now - last) / 1000f
        last = now
        if (!running) { value = target; velocity = 0f; return false }
        // sub-steps keep stiff springs stable
        while (dt > 0f) {
            val h = minOf(dt, 1f / 240f)
            val w0 = sqrt(stiffness)
            val force = -stiffness * (value - target) - 2f * dampingRatio * w0 * velocity
            velocity += force * h
            value += velocity * h
            dt -= h
        }
        if (!running) { value = target; velocity = 0f; return false }
        return true
    }

    /** Restarts the clock (call when the spring begins moving after being idle). */
    fun wake(now: Long) { last = now }

    companion object {
        /** Exponential approach, for smoothing a value toward a moving target (e.g. a finger). */
        fun approach(current: Float, target: Float, dtMs: Float, tauMs: Float): Float =
            target + (current - target) * exp(-dtMs / tauMs)
    }
}

object Clock {
    fun now(): Long = android.os.SystemClock.uptimeMillis()
}
