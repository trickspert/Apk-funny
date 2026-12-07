package io.github.trickspert.ubuntudesk.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Line-art system symbols drawn in code (crisp at any size). (cx, cy) centre, s box size. */
object Glyphs {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val path = Path()
    private val r = RectF()

    private fun stroke(color: Int, w: Float) { p.style = Paint.Style.STROKE; p.color = color; p.strokeWidth = w }
    private fun fill(color: Int) { p.style = Paint.Style.FILL; p.color = color }

    fun wifi(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, bars: Int = 3) {
        val w = s * 0.11f
        val base = cy + s * 0.32f
        for (i in 1..3) {
            val rad = s * (0.16f + 0.17f * i)
            stroke(if (i <= bars) color else (color and 0x00FFFFFF) or 0x40000000, w)
            r.set(cx - rad, base - rad, cx + rad, base + rad)
            c.drawArc(r, 225f, 90f, false, p)
        }
        fill(color); c.drawCircle(cx, base - s * 0.02f, w * 0.95f, p)
    }

    fun cellular(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        fill(color)
        val bw = s * 0.14f; val gap = s * 0.08f
        for (i in 0 until 4) {
            val h = s * (0.25f + 0.17f * i)
            val x = cx - s * 0.38f + i * (bw + gap)
            r.set(x, cy + s * 0.3f - h, x + bw, cy + s * 0.3f)
            c.drawRoundRect(r, bw / 3, bw / 3, p)
        }
    }

    fun noNetwork(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        wifi(c, cx, cy, s, (color and 0x00FFFFFF) or 0x60000000, 0)
        stroke(color, s * 0.09f)
        c.drawLine(cx - s * 0.35f, cy - s * 0.3f, cx + s * 0.35f, cy + s * 0.35f, p)
    }

    fun battery(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, level: Float, charging: Boolean, low: Int) {
        val w = s * 1.05f; val h = s * 0.5f
        stroke((color and 0x00FFFFFF) or 0x8C000000.toInt(), s * 0.06f)
        r.set(cx - w / 2, cy - h / 2, cx + w / 2 - s * 0.08f, cy + h / 2)
        c.drawRoundRect(r, h * 0.3f, h * 0.3f, p)
        fill((color and 0x00FFFFFF) or 0x8C000000.toInt())
        r.set(cx + w / 2 - s * 0.04f, cy - h * 0.18f, cx + w / 2 + s * 0.03f, cy + h * 0.18f)
        c.drawRoundRect(r, s * 0.03f, s * 0.03f, p)
        val inset = s * 0.08f
        val full = (w - s * 0.08f) - inset * 2
        fill(if (level < 0.2f && !charging) low else color)
        r.set(cx - w / 2 + inset, cy - h / 2 + inset, cx - w / 2 + inset + full * level.coerceIn(0.05f, 1f), cy + h / 2 - inset)
        c.drawRoundRect(r, h * 0.16f, h * 0.16f, p)
        if (charging) {
            fill(0xFFFFFFFF.toInt())
            path.reset()
            path.moveTo(cx + s * 0.05f, cy - h * 0.42f); path.lineTo(cx - s * 0.12f, cy + h * 0.06f)
            path.lineTo(cx - s * 0.01f, cy + h * 0.06f); path.lineTo(cx - s * 0.06f, cy + h * 0.42f)
            path.lineTo(cx + s * 0.12f, cy - h * 0.08f); path.lineTo(cx + s * 0.01f, cy - h * 0.08f); path.close()
            c.drawPath(path, p)
        }
    }

    fun search(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.1f)
        c.drawCircle(cx - s * 0.07f, cy - s * 0.07f, s * 0.26f, p)
        c.drawLine(cx + s * 0.13f, cy + s * 0.13f, cx + s * 0.34f, cy + s * 0.34f, p)
    }

    fun controlCenter(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.08f)
        val w = s * 0.72f; val h = s * 0.26f
        r.set(cx - w / 2, cy - s * 0.34f, cx + w / 2, cy - s * 0.34f + h); c.drawRoundRect(r, h / 2, h / 2, p)
        r.set(cx - w / 2, cy + s * 0.08f, cx + w / 2, cy + s * 0.08f + h); c.drawRoundRect(r, h / 2, h / 2, p)
        fill(color)
        c.drawCircle(cx - w / 2 + h / 2, cy - s * 0.34f + h / 2, h * 0.32f, p)
        c.drawCircle(cx + w / 2 - h / 2, cy + s * 0.08f + h / 2, h * 0.32f, p)
    }

    fun keyboard(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.075f)
        r.set(cx - s * 0.45f, cy - s * 0.28f, cx + s * 0.45f, cy + s * 0.3f)
        c.drawRoundRect(r, s * 0.09f, s * 0.09f, p)
        fill(color)
        for (row in 0..1) for (i in 0..4) c.drawCircle(cx - s * 0.28f + i * s * 0.14f, cy - s * 0.12f + row * s * 0.14f, s * 0.035f, p)
        stroke(color, s * 0.075f)
        c.drawLine(cx - s * 0.18f, cy + s * 0.16f, cx + s * 0.18f, cy + s * 0.16f, p)
    }

    /** Ubuntu Desk's own system-menu mark: a glass orb with an orbit (not any vendor's logo). */
    fun orb(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        fill(color); c.drawCircle(cx, cy, s * 0.2f, p)
        stroke(color, s * 0.075f)
        c.save(); c.rotate(-28f, cx, cy)
        r.set(cx - s * 0.44f, cy - s * 0.18f, cx + s * 0.44f, cy + s * 0.18f)
        c.drawArc(r, 200f, 320f, false, p)
        c.restore()
    }

    fun appsGrid(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        fill(color)
        val g = s * 0.26f; val d = s * 0.2f
        for (i in -1..1) for (j in -1..1) {
            r.set(cx + i * g - d / 2, cy + j * g - d / 2, cx + i * g + d / 2, cy + j * g + d / 2)
            c.drawRoundRect(r, d * 0.3f, d * 0.3f, p)
        }
    }

    fun chevronRight(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.12f)
        path.reset(); path.moveTo(cx - s * 0.12f, cy - s * 0.28f); path.lineTo(cx + s * 0.16f, cy); path.lineTo(cx - s * 0.12f, cy + s * 0.28f)
        c.drawPath(path, p)
    }

    fun chevronDown(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.12f)
        path.reset(); path.moveTo(cx - s * 0.28f, cy - s * 0.12f); path.lineTo(cx, cy + s * 0.16f); path.lineTo(cx + s * 0.28f, cy - s * 0.12f)
        c.drawPath(path, p)
    }

    fun check(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.13f)
        path.reset(); path.moveTo(cx - s * 0.3f, cy + s * 0.02f); path.lineTo(cx - s * 0.08f, cy + s * 0.24f); path.lineTo(cx + s * 0.32f, cy - s * 0.24f)
        c.drawPath(path, p)
    }

    fun dot(c: Canvas, cx: Float, cy: Float, rad: Float, color: Int) { fill(color); c.drawCircle(cx, cy, rad, p) }

    fun close(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.11f)
        c.drawLine(cx - s * 0.25f, cy - s * 0.25f, cx + s * 0.25f, cy + s * 0.25f, p)
        c.drawLine(cx + s * 0.25f, cy - s * 0.25f, cx - s * 0.25f, cy + s * 0.25f, p)
    }

    fun minus(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.11f); c.drawLine(cx - s * 0.28f, cy, cx + s * 0.28f, cy, p)
    }

    fun plus(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.11f)
        c.drawLine(cx - s * 0.28f, cy, cx + s * 0.28f, cy, p); c.drawLine(cx, cy - s * 0.28f, cx, cy + s * 0.28f, p)
    }

    fun moon(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        fill(color)
        path.reset()
        path.addCircle(cx, cy, s * 0.32f, Path.Direction.CW)
        val cut = Path().apply { addCircle(cx + s * 0.17f, cy - s * 0.13f, s * 0.27f, Path.Direction.CW) }
        path.op(cut, Path.Op.DIFFERENCE)
        c.drawPath(path, p)
    }

    fun sun(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        fill(color); c.drawCircle(cx, cy, s * 0.17f, p)
        stroke(color, s * 0.08f)
        for (i in 0 until 8) {
            val a = i * PI / 4
            c.drawLine(cx + (cos(a) * s * 0.28f).toFloat(), cy + (sin(a) * s * 0.28f).toFloat(),
                cx + (cos(a) * s * 0.4f).toFloat(), cy + (sin(a) * s * 0.4f).toFloat(), p)
        }
    }

    fun hand(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        // a fingertip touching a surface with ripples
        stroke(color, s * 0.08f)
        c.drawCircle(cx, cy - s * 0.05f, s * 0.12f, p)
        r.set(cx - s * 0.3f, cy - s * 0.35f, cx + s * 0.3f, cy + s * 0.25f)
        c.drawArc(r, 200f, 140f, false, p)
        c.drawLine(cx - s * 0.36f, cy + s * 0.34f, cx + s * 0.36f, cy + s * 0.34f, p)
    }

    fun trackpad(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.08f)
        r.set(cx - s * 0.4f, cy - s * 0.3f, cx + s * 0.4f, cy + s * 0.3f)
        c.drawRoundRect(r, s * 0.1f, s * 0.1f, p)
        c.drawLine(cx - s * 0.4f, cy + s * 0.12f, cx + s * 0.4f, cy + s * 0.12f, p)
    }

    fun power(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.1f)
        r.set(cx - s * 0.3f, cy - s * 0.28f, cx + s * 0.3f, cy + s * 0.32f)
        c.drawArc(r, -60f, 300f, false, p)
        c.drawLine(cx, cy - s * 0.38f, cx, cy + s * 0.02f, p)
    }

    fun gear(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.09f)
        c.drawCircle(cx, cy, s * 0.13f, p)
        for (i in 0 until 8) {
            val a = i * PI / 4
            c.drawLine(cx + (cos(a) * s * 0.26f).toFloat(), cy + (sin(a) * s * 0.26f).toFloat(),
                cx + (cos(a) * s * 0.38f).toFloat(), cy + (sin(a) * s * 0.38f).toFloat(), p)
        }
        c.drawCircle(cx, cy, s * 0.27f, p)
    }

    /** Window layout symbols: 0 fill, 1 left half, 2 right half, 3 centre. */
    fun tile(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, which: Int) {
        stroke(color, s * 0.07f)
        r.set(cx - s * 0.42f, cy - s * 0.3f, cx + s * 0.42f, cy + s * 0.3f)
        c.drawRoundRect(r, s * 0.08f, s * 0.08f, p)
        fill(color)
        val i = s * 0.1f
        when (which) {
            0 -> r.set(cx - s * 0.42f + i, cy - s * 0.3f + i, cx + s * 0.42f - i, cy + s * 0.3f - i)
            1 -> r.set(cx - s * 0.42f + i, cy - s * 0.3f + i, cx - i * 0.3f, cy + s * 0.3f - i)
            2 -> r.set(cx + i * 0.3f, cy - s * 0.3f + i, cx + s * 0.42f - i, cy + s * 0.3f - i)
            else -> r.set(cx - s * 0.2f, cy - s * 0.15f, cx + s * 0.2f, cy + s * 0.15f)
        }
        c.drawRoundRect(r, s * 0.04f, s * 0.04f, p)
    }

    fun windows(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.07f)
        r.set(cx - s * 0.42f, cy - s * 0.18f, cx - s * 0.04f, cy + s * 0.22f); c.drawRoundRect(r, s * 0.06f, s * 0.06f, p)
        r.set(cx + s * 0.04f, cy - s * 0.18f, cx + s * 0.42f, cy + s * 0.22f); c.drawRoundRect(r, s * 0.06f, s * 0.06f, p)
        c.drawLine(cx - s * 0.3f, cy - s * 0.34f, cx + s * 0.3f, cy - s * 0.34f, p)
    }

    fun screenshot(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.08f)
        val a = s * 0.38f; val l = s * 0.16f
        for ((sx, sy) in listOf(-1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f)) {
            c.drawLine(cx + sx * a, cy + sy * a, cx + sx * (a - l), cy + sy * a, p)
            c.drawLine(cx + sx * a, cy + sy * a, cx + sx * a, cy + sy * (a - l), p)
        }
        c.drawCircle(cx, cy, s * 0.1f, p)
    }

    fun bell(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.08f)
        path.reset()
        path.moveTo(cx - s * 0.3f, cy + s * 0.18f)
        path.cubicTo(cx - s * 0.22f, cy + s * 0.05f, cx - s * 0.26f, cy - s * 0.32f, cx, cy - s * 0.32f)
        path.cubicTo(cx + s * 0.26f, cy - s * 0.32f, cx + s * 0.22f, cy + s * 0.05f, cx + s * 0.3f, cy + s * 0.18f)
        path.close()
        c.drawPath(path, p)
        c.drawLine(cx - s * 0.06f, cy + s * 0.3f, cx + s * 0.06f, cy + s * 0.3f, p)
    }

    fun globe(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.07f)
        c.drawCircle(cx, cy, s * 0.36f, p)
        r.set(cx - s * 0.15f, cy - s * 0.36f, cx + s * 0.15f, cy + s * 0.36f); c.drawOval(r, p)
        c.drawLine(cx - s * 0.36f, cy, cx + s * 0.36f, cy, p)
    }

    fun folder(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.07f)
        path.reset()
        path.moveTo(cx - s * 0.4f, cy - s * 0.25f); path.lineTo(cx - s * 0.12f, cy - s * 0.25f)
        path.lineTo(cx - s * 0.04f, cy - s * 0.16f); path.lineTo(cx + s * 0.4f, cy - s * 0.16f)
        path.lineTo(cx + s * 0.4f, cy + s * 0.28f); path.lineTo(cx - s * 0.4f, cy + s * 0.28f); path.close()
        c.drawPath(path, p)
    }

    fun doc(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.07f)
        r.set(cx - s * 0.26f, cy - s * 0.36f, cx + s * 0.26f, cy + s * 0.36f); c.drawRoundRect(r, s * 0.06f, s * 0.06f, p)
        for (i in 0..2) c.drawLine(cx - s * 0.14f, cy - s * 0.14f + i * s * 0.13f, cx + s * 0.14f, cy - s * 0.14f + i * s * 0.13f, p)
    }

    fun calculator(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.07f)
        r.set(cx - s * 0.28f, cy - s * 0.38f, cx + s * 0.28f, cy + s * 0.38f); c.drawRoundRect(r, s * 0.08f, s * 0.08f, p)
        c.drawLine(cx - s * 0.16f, cy - s * 0.2f, cx + s * 0.16f, cy - s * 0.2f, p)
        fill(color)
        for (i in 0..1) for (j in 0..2) c.drawCircle(cx - s * 0.1f + i * s * 0.2f, cy + j * s * 0.13f - s * 0.02f, s * 0.035f, p)
    }

    fun terminal(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.08f)
        r.set(cx - s * 0.42f, cy - s * 0.32f, cx + s * 0.42f, cy + s * 0.32f); c.drawRoundRect(r, s * 0.08f, s * 0.08f, p)
        path.reset(); path.moveTo(cx - s * 0.24f, cy - s * 0.1f); path.lineTo(cx - s * 0.08f, cy + s * 0.02f); path.lineTo(cx - s * 0.24f, cy + s * 0.14f)
        c.drawPath(path, p)
        c.drawLine(cx + s * 0.0f, cy + s * 0.14f, cx + s * 0.2f, cy + s * 0.14f, p)
    }

    fun arrow(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, dir: Int) {
        // 0 left, 1 up, 2 right, 3 down
        c.save(); c.rotate(dir * 90f, cx, cy)
        stroke(color, s * 0.11f)
        c.drawLine(cx + s * 0.28f, cy, cx - s * 0.26f, cy, p)
        path.reset(); path.moveTo(cx - s * 0.04f, cy - s * 0.22f); path.lineTo(cx - s * 0.27f, cy); path.lineTo(cx - s * 0.04f, cy + s * 0.22f)
        c.drawPath(path, p)
        c.restore()
    }

    fun shift(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, filled: Boolean, lock: Boolean) {
        path.reset()
        path.moveTo(cx, cy - s * 0.36f); path.lineTo(cx + s * 0.34f, cy + s * 0.02f); path.lineTo(cx + s * 0.15f, cy + s * 0.02f)
        path.lineTo(cx + s * 0.15f, cy + s * (if (lock) 0.18f else 0.3f)); path.lineTo(cx - s * 0.15f, cy + s * (if (lock) 0.18f else 0.3f))
        path.lineTo(cx - s * 0.15f, cy + s * 0.02f); path.lineTo(cx - s * 0.34f, cy + s * 0.02f); path.close()
        if (filled) { fill(color); c.drawPath(path, p) } else { stroke(color, s * 0.07f); c.drawPath(path, p) }
        if (lock) { fill(color); r.set(cx - s * 0.15f, cy + s * 0.26f, cx + s * 0.15f, cy + s * 0.34f); c.drawRect(r, p) }
    }

    fun backspace(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.075f)
        path.reset()
        path.moveTo(cx - s * 0.42f, cy); path.lineTo(cx - s * 0.2f, cy - s * 0.26f); path.lineTo(cx + s * 0.4f, cy - s * 0.26f)
        path.lineTo(cx + s * 0.4f, cy + s * 0.26f); path.lineTo(cx - s * 0.2f, cy + s * 0.26f); path.close()
        c.drawPath(path, p)
        c.drawLine(cx - s * 0.02f, cy - s * 0.1f, cx + s * 0.2f, cy + s * 0.1f, p)
        c.drawLine(cx + s * 0.2f, cy - s * 0.1f, cx - s * 0.02f, cy + s * 0.1f, p)
    }

    fun returnKey(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        stroke(color, s * 0.09f)
        path.reset()
        path.moveTo(cx + s * 0.3f, cy - s * 0.28f); path.lineTo(cx + s * 0.3f, cy + s * 0.08f); path.lineTo(cx - s * 0.28f, cy + s * 0.08f)
        c.drawPath(path, p)
        path.reset(); path.moveTo(cx - s * 0.12f, cy - s * 0.08f); path.lineTo(cx - s * 0.3f, cy + s * 0.08f); path.lineTo(cx - s * 0.12f, cy + s * 0.24f)
        c.drawPath(path, p)
    }

    fun hideKeyboard(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        keyboard(c, cx, cy - s * 0.12f, s * 0.78f, color)
        chevronDown(c, cx, cy + s * 0.32f, s * 0.4f, color)
    }

    fun brightness(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) = sun(c, cx, cy, s * 0.9f, color)

    fun drop(c: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        // the Liquid Glass slider symbol: a droplet
        fill(color)
        path.reset()
        path.moveTo(cx, cy - s * 0.4f)
        path.cubicTo(cx + s * 0.1f, cy - s * 0.2f, cx + s * 0.3f, cy - s * 0.02f, cx + s * 0.3f, cy + s * 0.12f)
        path.cubicTo(cx + s * 0.3f, cy + s * 0.3f, cx + s * 0.16f, cy + s * 0.4f, cx, cy + s * 0.4f)
        path.cubicTo(cx - s * 0.16f, cy + s * 0.4f, cx - s * 0.3f, cy + s * 0.3f, cx - s * 0.3f, cy + s * 0.12f)
        path.cubicTo(cx - s * 0.3f, cy - s * 0.02f, cx - s * 0.1f, cy - s * 0.2f, cx, cy - s * 0.4f)
        c.drawPath(path, p)
    }

    fun ring(c: Canvas, cx: Float, cy: Float, rad: Float, color: Int, width: Float) {
        stroke(color, width); c.drawCircle(cx, cy, rad, p)
    }

    /** Indeterminate activity spinner (12 fading spokes). [t] in ms drives the rotation. */
    fun spinner(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, t: Long) {
        val head = ((t / 83) % 12).toInt()
        for (i in 0 until 12) {
            val a = (i * 30 - 90) * PI / 180
            val age = (head - i + 12) % 12
            val alpha = (255 * (1f - age / 12f) * 0.9f).toInt().coerceIn(30, 255)
            stroke((color and 0x00FFFFFF) or (alpha shl 24), s * 0.085f)
            c.drawLine(cx + (cos(a) * s * 0.22f).toFloat(), cy + (sin(a) * s * 0.22f).toFloat(),
                cx + (cos(a) * s * 0.42f).toFloat(), cy + (sin(a) * s * 0.42f).toFloat(), p)
        }
    }

    fun min3(a: Float, b: Float, c: Float) = min(a, min(b, c))
}
