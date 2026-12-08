package io.github.trickspert.ubuntudesk.web

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.sin

/** The browser's app icon: a glassy blue tile with a compass dial, drawn in code. */
object WebIcon {
    fun make(size: Int): Bitmap {
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val s = size.toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val m = s * 0.06f
        val tile = RectF(m, m, s - m, s - m)
        val r = tile.width() * 0.235f
        // drop shadow
        p.color = 0x33000000
        c.drawRoundRect(RectF(tile.left, tile.top + s * 0.015f, tile.right, tile.bottom + s * 0.015f), r, r, p)
        p.shader = LinearGradient(0f, tile.top, 0f, tile.bottom, intArrayOf(0xFFFFFFFF.toInt(), 0xFFE9EDF3.toInt()), null, Shader.TileMode.CLAMP)
        c.drawRoundRect(tile, r, r, p)
        // dial
        val cx = s / 2; val cy = s / 2; val dr = tile.width() * 0.40f
        p.shader = RadialGradient(cx, cy - dr * 0.3f, dr * 1.3f, intArrayOf(0xFF6CD2FF.toInt(), 0xFF1E8BFF.toInt(), 0xFF1257E0.toInt()),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, dr, p)
        p.shader = null
        // ticks
        p.color = 0xE6FFFFFF.toInt(); p.strokeCap = Paint.Cap.ROUND
        for (i in 0 until 48) {
            val a = Math.PI * 2 * i / 48
            val long = i % 6 == 0
            val r0 = dr * (if (long) 0.78f else 0.86f); val r1 = dr * 0.93f
            p.strokeWidth = s * (if (long) 0.012f else 0.007f)
            c.drawLine(cx + (cos(a) * r0).toFloat(), cy + (sin(a) * r0).toFloat(), cx + (cos(a) * r1).toFloat(), cy + (sin(a) * r1).toFloat(), p)
        }
        // needle, tilted like a compass pointing north-east
        c.save(); c.rotate(45f, cx, cy)
        val nw = dr * 0.13f; val nl = dr * 0.72f
        val north = Path().apply { moveTo(cx, cy - nl); lineTo(cx + nw, cy); lineTo(cx - nw, cy); close() }
        val south = Path().apply { moveTo(cx, cy + nl); lineTo(cx + nw, cy); lineTo(cx - nw, cy); close() }
        p.style = Paint.Style.FILL
        p.color = 0xFFFF3B30.toInt(); c.drawPath(north, p)
        p.color = 0xFFFFFFFF.toInt(); c.drawPath(south, p)
        c.restore()
        p.color = 0xFF1D1D1F.toInt(); c.drawCircle(cx, cy, dr * 0.05f, p)
        // glass sheen
        p.shader = LinearGradient(0f, tile.top, 0f, tile.centerY(), 0x55FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawRoundRect(tile, r, r, p)
        p.shader = null
        p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.006f; p.color = 0x22000000
        c.drawRoundRect(tile, r, r, p)
        return b
    }
}
