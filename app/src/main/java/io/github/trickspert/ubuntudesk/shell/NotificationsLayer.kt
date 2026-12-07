package io.github.trickspert.ubuntudesk.shell

import android.graphics.Canvas
import android.graphics.Shader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import io.github.trickspert.ubuntudesk.ui.Clock
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Fonts
import io.github.trickspert.ubuntudesk.ui.GlassPainter
import io.github.trickspert.ubuntudesk.ui.Glyphs
import io.github.trickspert.ubuntudesk.ui.Spring
import io.github.trickspert.ubuntudesk.ui.Tween
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Draws the contents of one notification card (shared by banners and the Notification Center). */
internal object NoticeCard {
    fun height(s: ShellView, n: Notice, w: Float): Float {
        val dp = s.dp
        val body = bodyLayout(s, n, w)
        return 14f * dp + 18f * dp + 20f * dp + (body?.height ?: 0) + (if (actions(n).isNotEmpty()) 40f * dp else 0f) + 12f * dp
    }

    fun actions(n: Notice) = n.actions.filter { it.first != "default" && it.second.isNotBlank() }.take(3)

    private fun bodyLayout(s: ShellView, n: Notice, w: Float): StaticLayout? {
        if (n.body.isBlank()) return null
        val p = s.glass.text(13f, Fonts.regular, s.theme.primaryText())
        val text = n.body.replace(Regex("<[^>]+>"), "")
        val width = max(10, (w - 66f * s.dp).toInt())
        return StaticLayout.Builder.obtain(text, 0, text.length, p, width)
            .setMaxLines(3).setEllipsize(android.text.TextUtils.TruncateAt.END)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
    }

    /** @return rects of the action buttons (in canvas coordinates). */
    fun draw(s: ShellView, c: Canvas, r: RectF, n: Notice, alpha: Float, time: String, pressedAction: Int = -1): List<RectF> {
        val dp = s.dp
        val a = (255 * alpha).toInt()
        val icon = n.icon ?: s.iconFor(n.app) ?: s.model.apps.firstOrNull { it.name.equals(n.app, true) }?.icon
        val ir = RectF(r.left + 14f * dp, r.top + 14f * dp, r.left + 50f * dp, r.top + 50f * dp)
        val ip = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { this.alpha = a }
        if (icon != null) c.drawBitmap(icon, null, ir, ip)
        else {
            s.glass.draw(c, ir, 9f * dp, GlassPainter.Kind.CONTROL, alpha = alpha, tint = 0x550A84FF)
            Glyphs.bell(c, ir.centerX(), ir.centerY(), 20f * dp, s.theme.primaryText())
        }
        val x = r.left + 62f * dp
        val right = r.right - 14f * dp
        val small = s.glass.text(11.5f, Fonts.medium, s.theme.secondaryText()).also { it.alpha = (it.alpha * alpha).toInt() }
        val tw = small.measureText(time)
        c.drawText(time, right - tw, r.top + 26f * dp, small)
        c.drawText(s.glass.fit(n.app.ifEmpty { "Notification" }.uppercase(Locale.getDefault()), small, right - x - tw - 8f * dp), x, r.top + 26f * dp, small)
        val sp = s.glass.text(14f, Fonts.semibold).also { it.alpha = a }
        c.drawText(s.glass.fit(n.summary, sp, right - x), x, r.top + 46f * dp, sp)
        var y = r.top + 52f * dp
        bodyLayout(s, n, r.width())?.let { bl ->
            (bl.paint as TextPaint).alpha = a
            c.save(); c.translate(x, y); bl.draw(c); c.restore()
            y += bl.height
        }
        val acts = actions(n)
        val rects = ArrayList<RectF>()
        if (acts.isNotEmpty()) {
            val gap = 8f * dp
            val bw = (r.width() - 28f * dp - gap * (acts.size - 1)) / acts.size
            var bx = r.left + 14f * dp
            val by = r.bottom - 44f * dp
            val bp = s.glass.text(13f, Fonts.medium).also { it.alpha = a }
            for ((i, act) in acts.withIndex()) {
                val br = RectF(bx, by, bx + bw, by + 32f * dp)
                s.glass.draw(c, br, 16f * dp, GlassPainter.Kind.CONTROL, alpha = alpha, highlight = if (i == pressedAction) 1f else 0f, shadow = false)
                val lbl = s.glass.fit(act.second, bp, bw - 12f * dp)
                c.drawText(lbl, br.centerX() - bp.measureText(lbl) / 2, br.centerY() + 4.5f * dp, bp)
                rects += br
                bx += bw + gap
            }
        }
        return rects
    }
}

/** Notification banners: slide in under the menu bar on the right, swipe away, tap to open. */
class NotificationsLayer(s: ShellView) : Layer(s) {
    private inner class Banner(val n: Notice) {
        val x = Spring(1f, 260f, 0.86f)      // 0 = shown, 1 = off-screen right
        val y = Spring(0f, 300f, 0.9f)
        var drag = 0f
        var closing = false
        val born = Clock.now()
        val rect = RectF()
        var actionRects: List<RectF> = emptyList()
        var dieAt = when { n.urgency >= 2 -> Long.MAX_VALUE; n.timeoutMs > 0 -> born + max(2500, n.timeoutMs); else -> born + 5500 }
        init { x.target = 0f }
    }

    private val banners = ArrayList<Banner>()
    private val dp = s.dp
    private var touched: Banner? = null
    private var downX = 0f; private var downY = 0f
    private var moved = false
    private var pressedAction = -1
    val history = ArrayList<Pair<Notice, Long>>()

    override val visible get() = banners.isNotEmpty()

    private val width get() = min(360f * dp, s.width - 16f * dp)

    fun post(n: Notice) {
        history.removeAll { it.first.nid == n.nid }
        history.add(0, n to System.currentTimeMillis())
        while (history.size > 60) history.removeAt(history.size - 1)
        val existing = banners.firstOrNull { it.n.nid == n.nid }
        if (existing != null) banners.remove(existing)
        if (s.notificationCenter.visible) { s.notificationCenter.changed(); return }
        banners.add(0, Banner(n))
        while (banners.count { !it.closing } > 3) banners.last { !it.closing }.let { close(it, false) }
        s.haptic()
        s.invalidate()
    }

    fun closed(nid: Long) {
        banners.filter { it.n.nid == nid }.forEach { close(it, false) }
        s.notificationCenter.changed()
    }

    /** Slides every banner off screen without dismissing the notification (it stays in [history]). */
    fun tuckAway() = banners.forEach { close(it, false) }

    private fun close(b: Banner, tellAgent: Boolean) {
        if (b.closing) return
        b.closing = true
        b.x.target = 1.15f
        if (tellAgent) s.host.agent?.cmd("notif_close", "nid" to b.n.nid)
        s.invalidate()
    }

    override fun hit(x: Float, y: Float) = banners.any { !it.closing && it.rect.contains(x, y) }

    override fun touch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touched = banners.firstOrNull { !it.closing && it.rect.contains(e.x, e.y) } ?: return false
                downX = e.x; downY = e.y; moved = false
                pressedAction = touched!!.actionRects.indexOfFirst { it.contains(e.x, e.y) }
                touched!!.dieAt = Long.MAX_VALUE
            }
            MotionEvent.ACTION_MOVE -> {
                val b = touched ?: return true
                val dx = e.x - downX; val dy = e.y - downY
                if (abs(dx) > 8f * dp || abs(dy) > 8f * dp) { moved = true; pressedAction = -1 }
                b.drag = if (dy < 0 && abs(dy) > abs(dx)) dy else max(0f, dx) + min(0f, dx) * 0.2f
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val b = touched ?: return true
                touched = null
                val cancel = e.actionMasked == MotionEvent.ACTION_CANCEL
                if (moved) {
                    val far = b.drag > width * 0.3f || b.drag < -30f * dp
                    if (far) {
                        b.x.snap(b.drag / (width + 16f * dp)); if (b.drag < 0) b.y.target = -1.2f
                        b.drag = 0f; close(b, true)
                    } else { b.x.snap(b.drag / (width + 16f * dp)); b.x.target = 0f; b.drag = 0f; b.dieAt = Clock.now() + 4000 }
                } else if (!cancel) {
                    val acts = NoticeCard.actions(b.n)
                    val key = if (pressedAction >= 0) acts.getOrNull(pressedAction)?.first else
                        b.n.actions.firstOrNull { it.first == "default" }?.first
                    if (key != null) s.host.agent?.cmd("notif_action", "nid" to b.n.nid, "action" to key)
                    else if (b.n.app.isNotEmpty()) s.model.apps.firstOrNull { it.name.equals(b.n.app, true) }?.let { s.activateApp(it.id) }
                    close(b, key == null)
                }
                pressedAction = -1
            }
        }
        s.invalidate()
        return true
    }

    override fun draw(c: Canvas, now: Long): Boolean {
        var anim = false
        val w = width
        val left = s.width - w - 8f * dp
        var top = s.menuBarHeight + 8f * dp
        val it = banners.iterator()
        while (it.hasNext()) {
            val b = it.next()
            if (!b.closing && now > b.dieAt) close(b, false)
            if (b.x.step(now)) anim = true
            if (b.y.step(now)) anim = true
            if (b.closing && !b.x.running && !b.y.running) { it.remove(); continue }
        }
        for ((i, b) in banners.withIndex()) {
            val h = NoticeCard.height(s, b.n, w)
            val off = b.x.value * (w + 16f * dp) + (if (b.drag > 0) b.drag else 0f)
            val lift = b.y.value * (h + top) + (if (b.drag < 0) b.drag else 0f)
            b.rect.set(left + off, top + lift, left + w + off, top + lift + h)
            val alpha = (1f - abs(b.x.value) * 0.6f).coerceIn(0f, 1f) * (if (i > 2) 0f else 1f)
            s.glass.draw(c, b.rect, 22f * dp, GlassPainter.Kind.PANEL, alpha = alpha)
            val time = timeAgo(b.born, now)
            b.actionRects = NoticeCard.draw(s, c, b.rect, b.n, alpha, time, if (b === touched) pressedAction else -1)
            if (!b.closing) top += h + 8f * dp
        }
        if (banners.any { it.dieAt != Long.MAX_VALUE }) { s.postInvalidateDelayed(500) }
        return anim
    }

    private fun timeAgo(born: Long, now: Long): String {
        val sec = (now - born) / 1000
        return if (sec < 60) "now" else "${sec / 60}m ago"
    }
}

/**
 * Notification Center (tap the clock): today's date, a month calendar and the notification history,
 * on a tall glass sheet that slides in from the right.
 */
class NotificationCenterLayer(s: ShellView) : Layer(s) {
    private val dp = s.dp
    private val t = Tween(0f)
    private var shown = false
    private val sheet = RectF()
    private var scroll = 0f
    private var maxScroll = 0f
    private var downY = 0f; private var downX = 0f; private var lastY = 0f
    private var dragging = false
    private var clearRect = RectF()
    private val itemRects = ArrayList<Pair<RectF, Notice>>()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    override val modal get() = shown
    override val visible get() = shown || t.value > 0.001f

    private val scrim = Paint()

    fun toggle() { if (shown) dismiss() else open() }

    fun open() {
        s.closeAll(except = this)
        s.notifications.tuckAway() // banners already live in the list below
        shown = true; scroll = 0f
        t.to(1f, 420, Ease.emphasized)
        s.invalidate()
    }

    override fun dismiss() { if (!shown) return; shown = false; t.to(0f, 260, Ease.accelerate); s.invalidate() }

    fun changed() = s.invalidate()

    override fun touch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!sheet.contains(e.x, e.y)) return false
                downX = e.x; downY = e.y; lastY = e.y; dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(e.y - downY) > 10f * dp || abs(e.x - downX) > 10f * dp) dragging = true
                if (dragging) { scroll = (scroll - (e.y - lastY)).coerceIn(0f, maxScroll); lastY = e.y }
                if (e.x - downX > 90f * dp && abs(e.y - downY) < 60f * dp) dismiss()
            }
            MotionEvent.ACTION_UP -> if (!dragging) {
                if (clearRect.contains(e.x, e.y)) {
                    for ((n, _) in s.notifications.history) s.host.agent?.cmd("notif_close", "nid" to n.nid)
                    s.notifications.history.clear(); s.haptic()
                } else itemRects.firstOrNull { it.first.contains(e.x, e.y) }?.let { (_, n) ->
                    n.actions.firstOrNull { it.first == "default" }?.let { s.host.agent?.cmd("notif_action", "nid" to n.nid, "action" to it.first) }
                        ?: s.model.apps.firstOrNull { it.name.equals(n.app, true) }?.let { s.activateApp(it.id) }
                    s.notifications.history.removeAll { it.first.nid == n.nid }
                    dismiss()
                }
            }
        }
        s.invalidate()
        return true
    }

    override fun draw(c: Canvas, now: Long): Boolean {
        val anim = t.step(now)
        val v = t.value
        val w = min(360f * dp, s.width - 16f * dp)
        val off = (1f - v) * (w + 24f * dp)
        sheet.set(s.width - w - 8f * dp + off, s.menuBarHeight + 6f * dp, s.width - 8f * dp + off, s.height - 8f * dp)
        // a soft shade on the right edge keeps the white headers readable over any window
        scrim.shader = LinearGradient(s.width - w * 1.7f, 0f, s.width.toFloat(), 0f, 0, (0x5A * v).toInt() shl 24, Shader.TileMode.CLAMP)
        c.drawRect(s.width - w * 1.7f, 0f, s.width.toFloat(), s.height.toFloat(), scrim)
        c.save()
        c.clipRect(sheet.left - 30f * dp, sheet.top - 30f * dp, s.width.toFloat(), s.height.toFloat())
        var y = sheet.top - scroll
        val x = sheet.left
        val g = s.glass

        // date header (big, like the widget at the top of macOS Notification Center)
        val cal = Calendar.getInstance()
        val dayP = g.text(13f, Fonts.semibold, s.theme.red).also { it.alpha = (255 * v).toInt() }
        val bigP = g.text(30f, Fonts.displaySemibold, 0xFFFFFFFF.toInt()).also { it.alpha = (255 * v).toInt(); it.setShadowLayer(8f * dp, 0f, 1f * dp, 0x55000000) }
        val headerP = g.text(15f, Fonts.semibold, 0xFFFFFFFF.toInt()).also { it.alpha = (240 * v).toInt(); it.setShadowLayer(6f * dp, 0f, 1f * dp, 0x55000000) }
        y += 4f * dp
        c.drawText(SimpleDateFormat("EEEE, MMMM d", Locale.getDefault()).format(Date()), x + 4f * dp, y + 32f * dp, bigP)
        y += 48f * dp

        // calendar widget
        val calR = RectF(x, y, sheet.right, y + 196f * dp)
        g.draw(c, calR, 22f * dp, GlassPainter.Kind.PANEL, alpha = v)
        c.drawText(SimpleDateFormat("MMMM", Locale.getDefault()).format(Date()).uppercase(Locale.getDefault()), calR.left + 16f * dp, calR.top + 26f * dp, dayP)
        drawMonth(c, calR, cal, v)
        y = calR.bottom + 18f * dp

        // notifications
        c.drawText("Notifications", x + 4f * dp, y + 14f * dp, headerP)
        val hist = s.notifications.history
        val clearP = g.text(13f, Fonts.medium, s.theme.primaryText()).also { it.alpha = (230 * v).toInt() }
        if (hist.isNotEmpty()) {
            val cw = clearP.measureText("Clear All") + 20f * dp
            clearRect = RectF(sheet.right - cw, y - 4f * dp, sheet.right, y + 22f * dp)
            g.draw(c, clearRect, 13f * dp, GlassPainter.Kind.CONTROL, alpha = v, shadow = false)
            c.drawText("Clear All", clearRect.left + 10f * dp, clearRect.centerY() + 4.5f * dp, clearP)
        } else clearRect = RectF()
        y += 28f * dp
        itemRects.clear()
        if (hist.isEmpty()) {
            val er = RectF(x, y, sheet.right, y + 64f * dp)
            g.draw(c, er, 20f * dp, GlassPainter.Kind.PANEL, alpha = v)
            val ep = g.text(13.5f, Fonts.medium, s.theme.secondaryText()).also { it.alpha = (it.alpha * v).toInt() }
            val msg = "No Notifications"
            c.drawText(msg, er.centerX() - ep.measureText(msg) / 2, er.centerY() + 5f * dp, ep)
            y = er.bottom
        } else for ((n, at) in hist) {
            val h = NoticeCard.height(s, n.copy(actions = emptyList()), w)
            val r = RectF(x, y, sheet.right, y + h)
            if (r.bottom > sheet.top - 200f * dp && r.top < s.height) {
                g.draw(c, r, 20f * dp, GlassPainter.Kind.PANEL, alpha = v)
                NoticeCard.draw(s, c, r, n.copy(actions = emptyList()), v, SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(at)))
            }
            itemRects += r to n
            y += h + 8f * dp
        }
        maxScroll = max(0f, y + scroll - sheet.bottom + 12f * dp)
        c.restore()
        return anim
    }

    private fun drawMonth(c: Canvas, r: RectF, today: Calendar, v: Float) {
        val g = s.glass
        val cal = today.clone() as Calendar
        cal.set(Calendar.DAY_OF_MONTH, 1)
        val firstDow = cal.firstDayOfWeek
        val offset = (cal.get(Calendar.DAY_OF_WEEK) - firstDow + 7) % 7
        val days = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        val cellW = (r.width() - 24f * dp) / 7f
        val top = r.top + 40f * dp
        val rowH = 22f * dp
        val head = g.text(10.5f, Fonts.semibold, s.theme.secondaryText()).also { it.alpha = (it.alpha * v).toInt() }
        val num = g.text(12.5f, Fonts.medium).also { it.alpha = (255 * v).toInt() }
        val sym = java.text.DateFormatSymbols.getInstance(Locale.getDefault()).shortWeekdays
        for (i in 0 until 7) {
            val dow = (firstDow - 1 + i) % 7 + 1
            val lbl = sym[dow].take(1).uppercase(Locale.getDefault())
            val cx = r.left + 12f * dp + cellW * (i + 0.5f)
            c.drawText(lbl, cx - head.measureText(lbl) / 2, top, head)
        }
        val todayN = today.get(Calendar.DAY_OF_MONTH)
        for (d in 1..days) {
            val idx = offset + d - 1
            val col = idx % 7; val row = idx / 7
            val cx = r.left + 12f * dp + cellW * (col + 0.5f)
            val cy = top + 16f * dp + row * rowH
            val txt = d.toString()
            if (d == todayN) {
                fill.color = s.theme.red; fill.alpha = (255 * v).toInt()
                c.drawCircle(cx, cy - 4.5f * dp, 10.5f * dp, fill)
                val wp = g.text(12.5f, Fonts.bold, 0xFFFFFFFF.toInt()).also { it.alpha = (255 * v).toInt() }
                c.drawText(txt, cx - wp.measureText(txt) / 2, cy, wp)
            } else c.drawText(txt, cx - num.measureText(txt) / 2, cy, num)
        }
    }
}
