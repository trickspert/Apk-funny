package io.github.trickspert.ubuntudesk.ui

import kotlin.math.max
import kotlin.math.min

/** Small, allocation-light blur on ARGB pixel arrays (pure Kotlin, testable on the JVM). */
object Blur {
    /**
     * Three box-blur passes per axis approximate a Gaussian of sigma ≈ radius.
     * [px] is modified in place; [w]×[h] pixels, row-major.
     */
    fun boxBlur3(px: IntArray, w: Int, h: Int, radius: Int) {
        if (radius < 1 || w < 2 || h < 2) return
        val tmp = IntArray(px.size)
        repeat(3) {
            pass(px, tmp, w, h, radius, horizontal = true)
            pass(tmp, px, w, h, radius, horizontal = false)
        }
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val len = if (horizontal) w else h
        val step = if (horizontal) 1 else w
        val div = 2 * r + 1
        for (line in 0 until lines) {
            val base = if (horizontal) line * w else line
            var sa = 0; var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val c = src[base + min(len - 1, max(0, i)) * step]
                sa += c ushr 24; sr += (c shr 16) and 0xff; sg += (c shr 8) and 0xff; sb += c and 0xff
            }
            for (i in 0 until len) {
                dst[base + i * step] = ((sa / div) shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val out = src[base + max(0, i - r) * step]
                val inn = src[base + min(len - 1, i + r + 1) * step]
                sa += (inn ushr 24) - (out ushr 24)
                sr += ((inn shr 16) and 0xff) - ((out shr 16) and 0xff)
                sg += ((inn shr 8) and 0xff) - ((out shr 8) and 0xff)
                sb += (inn and 0xff) - (out and 0xff)
            }
        }
    }

    /** Mean perceived luminance (0..1) of a pixel region; used to pick dark or light menu bar text. */
    fun luminance(px: IntArray, w: Int, x0: Int, y0: Int, x1: Int, y1: Int): Float {
        var sum = 0.0; var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val c = px[y * w + x]
            sum += 0.2126 * ((c shr 16) and 0xff) + 0.7152 * ((c shr 8) and 0xff) + 0.0722 * (c and 0xff)
            n++
        }
        return if (n == 0) 0.5f else (sum / n / 255.0).toFloat()
    }
}
