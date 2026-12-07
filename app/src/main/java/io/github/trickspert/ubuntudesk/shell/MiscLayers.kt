package io.github.trickspert.ubuntudesk.shell

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import io.github.trickspert.ubuntudesk.ui.Clock
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Fonts
import io.github.trickspert.ubuntudesk.ui.GlassPainter
import io.github.trickspert.ubuntudesk.ui.Glyphs
import io.github.trickspert.ubuntudesk.ui.Spring
import io.github.trickspert.ubuntudesk.ui.Tween
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Touch feedback on the Linux desktop: a soft ring where a tap (or right click) landed. */
class RippleLayer(s: ShellView) : Layer(s) {
    private class R(val x: Float, val y: Float, val right: Boolean, val born: Long)
    private val list = ArrayList<R>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    override val visible get() = list.isNotEmpty()

    /** [right]: long-press right click (draws a double ring). */
    fun at(x: Float, y: Float, right: Boolean = false) {
        list += R(x, y, right, Clock.now())
        s.invalidate()
    }

    override fun draw(c: Canvas, now: Long): Boolean {
        val dur = 420f
        list.removeAll { now - it.born > dur }
        for (r in list) {
            val f = ((now - r.born) / dur).coerceIn(0f, 1f)
            val e = Ease.decelerate.getInterpolation(f)
            val rad = (10f + 22f * e) * s.dp
            fill.color = 0xFFFFFFFF.toInt(); fill.alpha = (70 * (1f - f)).roundToInt()
            c.drawCircle(r.x, r.y, rad, fill)
            paint.strokeWidth = 2f * s.dp
            paint.color = if (r.right) s.theme.accent else 0xFFFFFFFF.toInt()
            paint.alpha = (200 * (1f - f)).roundToInt()
            c.drawCircle(r.x, r.y, rad, paint)
            if (r.right) c.drawCircle(r.x, r.y, rad * 0.6f, paint)
        }
        return list.isNotEmpty()
    }
}

/** A short glass capsule message above the dock ("Screenshot saved", hints...). */
class ToastLayer(s: ShellView) : Layer(s) {
    private var text = ""
    private val t = Spring(0f, 380f, 0.8f)
    private var hideAt = 0L

    override val visible get() = t.value > 0.002f || t.target > 0f

    fun show(msg: String, ms: Long = 2400) {
        text = msg
        t.target = 1f
        hideAt = Clock.now() + ms
        s.removeCallbacks(hide); s.postDelayed(hide, ms)
        s.invalidate()
    }

    private val hide = Runnable { t.target = 0f; s.invalidate() }

    override fun draw(c: Canvas, now: Long): Boolean {
        val anim = t.step(now)
        val v = t.value
        val a = v.coerceIn(0f, 1f)
        if (a <= 0.002f) return anim
        val dp = s.dp
        val p = s.glass.text(14f, Fonts.medium)
        val maxW = min(s.width - 40f * dp, 520f * dp)
        val line = s.glass.fit(text, p, maxW - 40f * dp)
        val w = p.measureText(line) + 40f * dp
        val h = 42f * dp
        val bottom = min(s.dock.top, s.height.toFloat()) - 18f * dp + (1f - v) * 30f * dp
        val sc = 0.9f + 0.1f * v
        val r = RectF(s.width / 2f - w / 2 * sc, bottom - h * sc, s.width / 2f + w / 2 * sc, bottom)
        s.glass.draw(c, r, h / 2, GlassPainter.Kind.BUBBLE, alpha = a)
        p.alpha = (255 * a).roundToInt()
        c.save(); c.scale(sc, sc, r.centerX(), r.centerY())
        c.drawText(line, s.width / 2f - p.measureText(line) / 2, r.centerY() + 5f * dp, p)
        c.restore()
        return anim
    }
}

/**
 * Shown while the Linux session starts (or if it stopped): a glass card with the logo, a spinner or
 * progress bar, and buttons. Lies over the wallpaper, under nothing.
 */
class StatusLayer(s: ShellView) : Layer(s) {
    class Action(val label: String, val primary: Boolean = false, val run: () -> Unit)

    private var title = ""
    private var detail = ""
    private var progress = -1f
    private var error = false
    private var actions: List<Action> = emptyList()
    private val t = Tween(0f)
    private val shownProgress = Spring(0f, 120f, 1f)
    private val card = RectF()
    private val buttons = ArrayList<Pair<RectF, Action>>()
    private var pressed: Action? = null
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    val isShown get() = t.target > 0f
    override val visible get() = t.value > 0.002f || t.target > 0f

    fun show(title: String, detail: String = "", progress: Float = -1f, error: Boolean = false, actions: List<Action> = emptyList()) {
        this.title = title; this.detail = detail; this.error = error; this.actions = actions
        if (progress >= 0f && this.progress < 0f) shownProgress.snap(progress)
        this.progress = progress
        shownProgress.target = max(0f, progress)
        t.to(1f, 360, Ease.emphasized)
        s.invalidate()
    }

    fun hide() { t.to(0f, 420, Ease.smooth); s.invalidate() }

    override fun hit(x: Float, y: Float) = visible && t.target > 0f && card.contains(x, y)

    override fun touch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> pressed = buttons.firstOrNull { it.first.contains(e.x, e.y) }?.second
            MotionEvent.ACTION_UP -> {
                val p = pressed
                if (p != null && buttons.any { it.second === p && it.first.contains(e.x, e.y) }) { s.haptic(); p.run() }
                pressed = null
            }
            MotionEvent.ACTION_CANCEL -> pressed = null
        }
        s.invalidate()
        return true
    }

    override fun draw(c: Canvas, now: Long): Boolean {
        var anim = t.step(now)
        if (shownProgress.step(now)) anim = true
        val v = t.value
        if (v <= 0.002f) return anim
        val dp = s.dp
        val g = s.glass
        val w = min(340f * dp, s.width - 40f * dp)
        val hasBar = progress >= 0f
        val h = 196f * dp + (if (hasBar) 18f * dp else 0f) + (if (actions.isNotEmpty()) 52f * dp else 0f)
        val cx = s.width / 2f
        val cy = s.height / 2f + (1f - v) * 24f * dp
        card.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
        g.draw(c, card, 30f * dp, GlassPainter.Kind.PANEL, alpha = v)
        val fg = s.theme.primaryText()

        // logo, or a spinner riding round it while busy
        val ly = card.top + 52f * dp
        Glyphs.orb(c, cx, ly, 44f * dp, if (error) s.theme.red else fg)
        if (!error) { Glyphs.spinner(c, cx, ly, 64f * dp, s.theme.secondaryText(), now); anim = true }

        val tp = g.text(17f, Fonts.semibold).also { it.alpha = (255 * v).roundToInt() }
        val tl = g.fit(title, tp, w - 32f * dp)
        c.drawText(tl, cx - tp.measureText(tl) / 2, card.top + 116f * dp, tp)
        val dpnt = g.text(13f, Fonts.regular, s.theme.secondaryText()).also { it.alpha = (it.alpha * v).roundToInt() }
        // detail: up to two lines
        val words = detail.split(' ')
        val lines = ArrayList<String>()
        var cur = ""
        for (wd in words) {
            val tryLine = if (cur.isEmpty()) wd else "$cur $wd"
            if (dpnt.measureText(tryLine) > w - 40f * dp && cur.isNotEmpty()) { lines += cur; cur = wd } else cur = tryLine
        }
        if (cur.isNotEmpty()) lines += cur
        var y = card.top + 140f * dp
        for (l in lines.take(3)) { val ft = g.fit(l, dpnt, w - 32f * dp); c.drawText(ft, cx - dpnt.measureText(ft) / 2, y, dpnt); y += 18f * dp }

        if (hasBar) {
            val br = RectF(card.left + 28f * dp, card.top + 194f * dp, card.right - 28f * dp, card.top + 200f * dp)
            fill.color = if (s.theme.dark) 0x33FFFFFF else 0x1F000000
            fill.alpha = (fill.alpha * v).roundToInt()
            c.drawRoundRect(br, 3f * dp, 3f * dp, fill)
            fill.color = s.theme.accent; fill.alpha = (255 * v).roundToInt()
            c.drawRoundRect(br.left, br.top, br.left + br.width() * shownProgress.value.coerceIn(0f, 1f), br.bottom, 3f * dp, 3f * dp, fill)
        }

        buttons.clear()
        if (actions.isNotEmpty()) {
            val gap = 10f * dp
            val bw = (w - 32f * dp - gap * (actions.size - 1)) / actions.size
            var bx = card.left + 16f * dp
            val by = card.bottom - 56f * dp
            for (a in actions) {
                val r = RectF(bx, by, bx + bw, by + 40f * dp)
                g.draw(c, r, 20f * dp, GlassPainter.Kind.CONTROL, alpha = v, tint = if (a.primary) 0xE60A84FF.toInt() else 0,
                    highlight = if (a === pressed) 1f else 0f, shadow = false)
                val bp = g.text(14f, Fonts.semibold, if (a.primary) 0xFFFFFFFF.toInt() else fg).also { it.alpha = (255 * v).roundToInt() }
                val lb = g.fit(a.label, bp, bw - 12f * dp)
                c.drawText(lb, r.centerX() - bp.measureText(lb) / 2, r.centerY() + 5f * dp, bp)
                buttons += r to a
                bx += bw + gap
            }
        }
        return anim
    }
}
