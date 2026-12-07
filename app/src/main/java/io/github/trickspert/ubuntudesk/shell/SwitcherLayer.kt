package io.github.trickspert.ubuntudesk.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Fonts
import io.github.trickspert.ubuntudesk.ui.GlassPainter
import io.github.trickspert.ubuntudesk.ui.Glyphs
import io.github.trickspert.ubuntudesk.ui.Spring
import io.github.trickspert.ubuntudesk.ui.Tween
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Mission Control: every window flies from where it is on screen into a tidy grid over a frosted
 * desktop. Tap one to bring it forward (it zooms back into place), flick one up to close it.
 */
class SwitcherLayer(s: ShellView) : Layer(s) {
    private inner class Card(val w: WinEntry, val from: RectF, var thumb: Bitmap?) {
        val slot = RectF()
        val lift = Spring(0f, 380f, 0.8f)
        val gone = Tween(0f)
        val press = Tween(0f)
        val cur = RectF()
    }

    private val dp = s.dp
    private val t = Tween(0f)
    private var shown = false
    private var cards = ArrayList<Card>()
    private var chosen: Card? = null
    private var touched: Card? = null
    private var downX = 0f; private var downY = 0f
    private var dragY = 0f
    private var moved = false
    private var sel = -1
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()

    override val modal get() = shown
    override val visible get() = shown || t.value > 0.001f
    override fun wantsText() = false

    fun open() {
        if (shown) { dismiss(); return }
        s.closeAll(except = this)
        s.model.activeXid.takeIf { it != 0L }?.let { s.captureThumb(it) }
        val wins = s.model.windows.sortedWith(compareBy<WinEntry> { it.minimized }.thenByDescending { it.z })
        cards = ArrayList(wins.map { w ->
            val r = s.host.fbToView(w.frame)
            val from = if (w.minimized || r.width() < 4f) RectF(s.width / 2f - 40f * dp, s.height.toFloat(), s.width / 2f + 40f * dp, s.height + 60f * dp) else r
            Card(w, from, s.model.thumbs[w.xid] ?: if (!w.minimized) s.host.cropFramebuffer(w.frame, (360 * dp).toInt()) else null)
        })
        layoutGrid()
        chosen = null; sel = cards.indexOfFirst { it.w.active }
        shown = true
        t.to(1f, 460, Ease.emphasized)
        s.haptic(HapticFeedbackConstants.CONTEXT_CLICK)
        s.invalidate()
    }

    override fun dismiss() {
        if (!shown) return
        shown = false
        t.to(0f, 380, Ease.emphasized)
        s.invalidate()
    }

    fun windowsChanged() {
        if (!shown) return
        val live = s.model.windows.map { it.xid }.toSet()
        if (cards.any { it.w.xid !in live && it.gone.target == 0f }) {
            cards.filter { it.w.xid !in live }.forEach { it.gone.to(1f, 240) }
        }
    }

    private fun layoutGrid() {
        val active = cards.filter { it.gone.target == 0f }
        val n = active.size
        if (n == 0) return
        val top = s.menuBarHeight + 54f * dp
        val bottom = s.height - s.dockReserve - 36f * dp
        val left = 24f * dp; val right = s.width - 24f * dp
        val aw = right - left; val ah = max(100f * dp, bottom - top)
        var best = 1; var bestScore = -1f
        for (cols in 1..n) {
            val rows = ceil(n / cols.toFloat()).toInt()
            val cw = aw / cols; val ch = ah / rows
            var score = 0f
            for (cd in active) {
                val fw = max(1f, cd.w.frame.width().toFloat()); val fh = max(1f, cd.w.frame.height().toFloat())
                val sc = min((cw - 24f * dp) / fw, (ch - 40f * dp) / fh)
                score += sc * sc * fw * fh
            }
            if (score > bestScore) { bestScore = score; best = cols }
        }
        val cols = best
        val rows = ceil(n / cols.toFloat()).toInt()
        val cw = aw / cols; val ch = ah / rows
        for ((i, cd) in active.withIndex()) {
            val col = i % cols; val row = i / cols
            val inRow = if (row == rows - 1) n - row * cols else cols
            val rowOffset = (cols - inRow) * cw / 2
            val fw = max(1f, cd.w.frame.width().toFloat()); val fh = max(1f, cd.w.frame.height().toFloat())
            val sc = min(min((cw - 24f * dp) / fw, (ch - 40f * dp) / fh), 1.2f * dp)
            val w = fw * sc; val h = fh * sc
            val cx = left + rowOffset + cw * (col + 0.5f); val cy = top + ch * (row + 0.5f) - 10f * dp
            cd.slot.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
        }
    }

    override fun touch(e: MotionEvent): Boolean {
        if (!shown) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; moved = false; dragY = 0f
                touched = cards.lastOrNull { it.gone.target == 0f && it.cur.contains(e.x, e.y) }
                touched?.press?.to(1f, 120)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(e.x - downX) > 10f * dp || abs(e.y - downY) > 10f * dp) moved = true
                touched?.let { dragY = min(0f, e.y - downY) + max(0f, e.y - downY) * 0.15f }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val c = touched
                touched = null
                c?.press?.to(0f, 200)
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) { dragY = 0f; return true }
                if (c == null) { if (!moved) dismiss(); return true }
                if (moved && dragY < -90f * dp) {
                    c.lift.snap(dragY); c.lift.target = -s.height.toFloat(); c.gone.to(1f, 260)
                    s.windowCmd("close", c.w.xid)
                    s.haptic(HapticFeedbackConstants.VIRTUAL_KEY)
                    dragY = 0f
                    s.postDelayed({ layoutGrid(); s.invalidate() }, 160)
                } else if (moved) {
                    c.lift.snap(dragY); c.lift.target = 0f; dragY = 0f
                } else choose(c)
            }
        }
        s.invalidate()
        return true
    }

    private fun choose(c: Card) {
        chosen = c
        s.host.agent?.cmd("activate", "xid" to c.w.xid)
        s.haptic(HapticFeedbackConstants.VIRTUAL_KEY)
        dismiss()
    }

    override fun key(code: Int): Boolean {
        val live = cards.filter { it.gone.target == 0f }
        when (code) {
            KeyEvent.KEYCODE_ESCAPE -> dismiss()
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_TAB -> sel = if (live.isEmpty()) -1 else (sel + 1) % live.size
            KeyEvent.KEYCODE_DPAD_LEFT -> sel = if (live.isEmpty()) -1 else (sel - 1 + live.size) % live.size
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_SPACE -> live.getOrNull(sel)?.let { choose(it) } ?: dismiss()
            else -> return false
        }
        s.invalidate()
        return true
    }

    override fun draw(c: Canvas, now: Long): Boolean {
        var anim = t.step(now)
        val v = t.value
        s.glass.frost(c, s.width.toFloat(), s.height.toFloat(), v, 0.12f)
        if (cards.isEmpty()) {
            val p = s.glass.text(17f, Fonts.semibold, 0xFFFFFFFF.toInt()).also { it.alpha = (230 * v).toInt(); it.setShadowLayer(8f * s.dp, 0f, 1f, 0x66000000) }
            val msg = "No open windows"
            c.drawText(msg, s.width / 2f - p.measureText(msg) / 2, s.height / 2f, p)
            return anim
        }
        val titleP = s.glass.text(12.5f, Fonts.medium, 0xFFFFFFFF.toInt()).also { it.setShadowLayer(6f * dp, 0f, 1f * dp, 0x88000000.toInt()) }
        val live = cards.filter { it.gone.target == 0f }
        for (cd in cards) {
            if (cd.gone.step(now)) anim = true
            if (cd.lift.step(now)) anim = true
            if (cd.press.step(now)) anim = true
            // returning to the desktop: the chosen card zooms into its real place, the rest fly home
            val k = v
            val dst = cd.slot
            val src = cd.from
            cd.cur.set(lerp(src.left, dst.left, k), lerp(src.top, dst.top, k), lerp(src.right, dst.right, k), lerp(src.bottom, dst.bottom, k))
            val lift = cd.lift.value + (if (cd === touched) dragY else 0f)
            cd.cur.offset(0f, lift)
            val ps = 1f - 0.03f * cd.press.value
            val cx = cd.cur.centerX(); val cy = cd.cur.centerY()
            cd.cur.set(cx - cd.cur.width() / 2 * ps, cy - cd.cur.height() / 2 * ps, cx + cd.cur.width() / 2 * ps, cy + cd.cur.height() / 2 * ps)
            val alpha = (1f - cd.gone.value) * (if (cd.w.minimized) v else 1f) * (1f - (abs(min(0f, lift)) / (s.height * 0.6f))).coerceIn(0f, 1f)
            if (alpha <= 0.01f) continue
            val rad = 10f * dp * (0.4f + 0.6f * k)
            s.glass.draw(c, cd.cur, rad, GlassPainter.Kind.CONTROL, alpha = alpha * k, shadow = true)
            val th = cd.thumb
            if (th != null) {
                c.save()
                clip.reset(); clip.addRoundRect(cd.cur, rad, rad, Path.Direction.CW)
                c.clipPath(clip)
                bmpPaint.alpha = (255 * alpha).toInt()
                c.drawBitmap(th, null, cd.cur, bmpPaint)
                c.restore()
            } else {
                val ic = s.iconFor(cd.w.app)
                val isz = min(72f * dp, min(cd.cur.width(), cd.cur.height()) * 0.5f)
                if (ic != null) { bmpPaint.alpha = (255 * alpha).toInt(); c.drawBitmap(ic, null, RectF(cx - isz / 2, cy - isz / 2, cx + isz / 2, cy + isz / 2), bmpPaint) }
                else Glyphs.windows(c, cx, cy, isz, s.theme.primaryText())
            }
            if (live.indexOf(cd) == sel && shown) {
                fill.style = Paint.Style.STROKE; fill.strokeWidth = 3f * dp; fill.color = s.theme.accent; fill.alpha = (255 * v).toInt()
                c.drawRoundRect(cd.cur, rad, rad, fill); fill.style = Paint.Style.FILL
            }
            // label under the card: app icon + title
            if (k > 0.6f && cd.gone.value == 0f) {
                val la = ((k - 0.6f) / 0.4f).coerceIn(0f, 1f)
                val ic = s.iconFor(cd.w.app)
                val title = s.glass.fit(cd.w.title.ifEmpty { s.appName(cd.w.app) }, titleP, cd.slot.width() - 26f * dp)
                val tw = titleP.measureText(title) + (if (ic != null) 22f * dp else 0f)
                var lx = cd.cur.centerX() - tw / 2
                val ly = cd.cur.bottom + 18f * dp
                if (ic != null) { bmpPaint.alpha = (255 * la).toInt(); c.drawBitmap(ic, null, RectF(lx, ly - 13f * dp, lx + 17f * dp, ly + 4f * dp), bmpPaint); lx += 22f * dp }
                titleP.alpha = (255 * la).toInt()
                c.drawText(title, lx, ly, titleP)
            }
        }
        if (!shown && v <= 0.001f) { cards.clear(); chosen = null }
        return anim
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
}
