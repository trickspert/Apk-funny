package dev.royaladvisor.core.vision

import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.IRect
import kotlinx.serialization.Serializable
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** ARGB_8888 pixels, row-major, no padding. Pure-JVM frame type used by every engine. */
class RgbaFrame(val width: Int, val height: Int, val px: IntArray, val tMs: Long) {
    init {
        require(width > 0 && height > 0) { "empty frame" }
        require(px.size >= width * height) { "pixel buffer too small: ${px.size} < ${width * height}" }
    }

    fun argb(x: Int, y: Int): Int = px[y * width + x]

    /** Copy with the given rects filled by the median color of their 1-px border (hides our own overlay). */
    fun masked(rects: List<Box>): RgbaFrame {
        if (rects.isEmpty()) return this
        val out = px.copyOf()
        for (b in rects) {
            val r = IRect(b.l.toInt(), b.t.toInt(), b.r.toInt() + 1, b.b.toInt() + 1).clampTo(width, height)
            if (r.isEmpty) continue
            val border = ArrayList<Int>()
            for (x in r.left until r.right) {
                if (r.top > 0) border += px[(r.top - 1) * width + x]
                if (r.bottom < height) border += px[r.bottom * width + x]
            }
            val fill = if (border.isEmpty()) 0xFF000000.toInt() else border.sortedBy { luminance(it) }[border.size / 2]
            for (y in r.top until r.bottom) java.util.Arrays.fill(out, y * width + r.left, y * width + r.right, fill)
        }
        return RgbaFrame(width, height, out, tMs)
    }

    companion object {
        fun solid(w: Int, h: Int, argb: Int, tMs: Long = 0) = RgbaFrame(w, h, IntArray(w * h) { argb }, tMs)
    }
}

fun luminance(c: Int): Int = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000

/** HSV with h in [0,360), s and v in [0,1]. */
fun hsv(c: Int, out: FloatArray) {
    val r = (c shr 16 and 0xFF) / 255f
    val g = (c shr 8 and 0xFF) / 255f
    val b = (c and 0xFF) / 255f
    val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val d = mx - mn
    var h = when {
        d == 0f -> 0f
        mx == r -> 60f * (((g - b) / d) % 6f)
        mx == g -> 60f * (((b - r) / d) + 2f)
        else -> 60f * (((r - g) / d) + 4f)
    }
    if (h < 0f) h += 360f
    out[0] = h; out[1] = if (mx == 0f) 0f else d / mx; out[2] = mx
}

fun hueDistance(a: Float, b: Float): Float {
    val d = kotlin.math.abs(a - b) % 360f
    return if (d > 180f) 360f - d else d
}

fun argbOf(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

/** Fractional rectangle relative to the game viewport. */
@Serializable
data class FRect(val x: Float, val y: Float, val w: Float, val h: Float) {
    fun toPixels(vp: IRect): IRect {
        val l = vp.left + (x * vp.width).roundToInt()
        val t = vp.top + (y * vp.height).roundToInt()
        return IRect(l, t, l + max(1, (w * vp.width).roundToInt()), t + max(1, (h * vp.height).roundToInt()))
    }

    companion object {
        fun fromPixels(r: IRect, vp: IRect) = FRect(
            (r.left - vp.left).toFloat() / vp.width, (r.top - vp.top).toFloat() / vp.height,
            r.width.toFloat() / vp.width, r.height.toFloat() / vp.height,
        )
    }
}

/** Detects letterbox bars (near-black, low-variance rows/cols) once per frame size. */
class ViewportDetector(private val darkLum: Int = 14) {
    private var cachedFor = -1 to -1
    private var cached: IRect? = null

    fun viewport(f: RgbaFrame): IRect {
        if (cachedFor == f.width to f.height) cached?.let { return it }
        fun rowDark(y: Int): Boolean {
            var sum = 0; var mx = 0
            var x = 0
            while (x < f.width) { val l = luminance(f.argb(x, y)); sum += l; mx = max(mx, l); x += 4 }
            return sum / (f.width / 4 + 1) < darkLum && mx < darkLum * 3
        }
        fun colDark(x: Int): Boolean {
            var sum = 0; var mx = 0
            var y = 0
            while (y < f.height) { val l = luminance(f.argb(x, y)); sum += l; mx = max(mx, l); y += 4 }
            return sum / (f.height / 4 + 1) < darkLum && mx < darkLum * 3
        }
        var top = 0; while (top < f.height / 4 && rowDark(top)) top++
        var bottom = f.height; while (bottom > f.height * 3 / 4 && rowDark(bottom - 1)) bottom--
        var left = 0; while (left < f.width / 4 && colDark(left)) left++
        var right = f.width; while (right > f.width * 3 / 4 && colDark(right - 1)) right--
        val vp = IRect(left, top, right, bottom)
        // An all-dark frame (loading screen) must not get cached as the viewport.
        if (top == 0 && bottom == f.height && left == 0 && right == f.width) {
            cachedFor = f.width to f.height; cached = vp
        } else if (vp.width > f.width / 2 && vp.height > f.height / 2) {
            cachedFor = f.width to f.height; cached = vp
        }
        return if (vp.width > f.width / 2 && vp.height > f.height / 2) vp else IRect(0, 0, f.width, f.height)
    }

    fun reset() { cached = null; cachedFor = -1 to -1 }
}

/** Area-averaged grayscale resample of a pixel rect into a size×size float grid, normalized to mean 0 / std 1. */
fun grayPatch(f: RgbaFrame, r: IRect, gw: Int, gh: Int = gw): FloatArray {
    val out = FloatArray(gw * gh)
    val rr = r.clampTo(f.width, f.height)
    if (rr.isEmpty) return out
    for (gy in 0 until gh) {
        val y0 = rr.top + gy * rr.height / gh
        val y1 = max(y0 + 1, rr.top + (gy + 1) * rr.height / gh)
        for (gx in 0 until gw) {
            val x0 = rr.left + gx * rr.width / gw
            val x1 = max(x0 + 1, rr.left + (gx + 1) * rr.width / gw)
            var s = 0; var n = 0
            var y = y0
            while (y < y1) { var x = x0; while (x < x1) { s += luminance(f.argb(x, y)); n++; x++ }; y++ }
            out[gy * gw + gx] = s.toFloat() / n
        }
    }
    normalizeInPlace(out)
    return out
}

fun normalizeInPlace(v: FloatArray) {
    val mean = v.average().toFloat()
    var varSum = 0f
    for (i in v.indices) { v[i] -= mean; varSum += v[i] * v[i] }
    val std = kotlin.math.sqrt(varSum / v.size)
    if (std > 1e-3f) for (i in v.indices) v[i] /= std
}

/** Normalized cross-correlation of two zero-mean unit-std vectors, in [-1, 1]. */
fun ncc(a: FloatArray, b: FloatArray): Float {
    require(a.size == b.size)
    var s = 0f
    for (i in a.indices) s += a[i] * b[i]
    return s / a.size
}
