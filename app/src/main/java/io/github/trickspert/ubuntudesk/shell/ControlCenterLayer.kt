package io.github.trickspert.ubuntudesk.shell

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Fonts
import io.github.trickspert.ubuntudesk.ui.GlassPainter
import io.github.trickspert.ubuntudesk.ui.Glyphs
import io.github.trickspert.ubuntudesk.ui.Spring
import io.github.trickspert.ubuntudesk.ui.Tween
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Control Center: glass modules under the menu bar — connectivity, Dark Mode, input mode, display
 * brightness, the Liquid Glass slider (Clear ↔ Tinted, as in macOS 27), quick buttons and power.
 */
class ControlCenterLayer(s: ShellView) : Layer(s) {
    private enum class Id {
        WIFI, NET, KEYBOARD_MODE, DARK, TOUCH, BRIGHTNESS, GLASS,
        SHOW_KEYBOARD, SCREENSHOT, MISSION, FIT, MAXIMIZE, AUTOHIDE, RESTART, LEAVE, POWER
    }

    private val dp = s.dp
    private val t = Spring(0f, 330f, 0.82f)
    private var shown = false
    private val panel = RectF()
    private val hits = LinkedHashMap<Id, RectF>()
    private var pressed: Id? = null
    private val press = Tween(0f)
    private var sliding: Id? = null
    private var slideRect = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    override val modal get() = shown
    override val visible get() = shown || t.value > 0.002f

    fun toggle() { if (shown) dismiss() else open() }

    fun open() {
        s.closeAll(except = this)
        shown = true
        t.target = 1f
        s.haptic(HapticFeedbackConstants.CONTEXT_CLICK)
        s.invalidate()
    }

    override fun dismiss() { if (!shown) return; shown = false; t.target = 0f; s.invalidate() }

    override fun touch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!panel.contains(e.x, e.y)) return false
                pressed = hits.entries.firstOrNull { it.value.contains(e.x, e.y) }?.key
                press.snap(0f); press.to(1f, 110)
                if (pressed == Id.BRIGHTNESS || pressed == Id.GLASS) { sliding = pressed; slideRect = RectF(hits[pressed]); slide(e.x) }
            }
            MotionEvent.ACTION_MOVE -> {
                if (sliding != null) slide(e.x)
                else pressed?.let { if (hits[it]?.contains(e.x, e.y) != true) { pressed = null; press.to(0f, 120) } }
            }
            MotionEvent.ACTION_UP -> {
                val p = pressed
                if (sliding != null) { sliding = null; s.haptic() }
                else if (p != null && hits[p]?.contains(e.x, e.y) == true) activate(p)
                pressed = null; press.to(0f, 200)
            }
            MotionEvent.ACTION_CANCEL -> { sliding = null; pressed = null; press.to(0f, 200) }
        }
        s.invalidate()
        return true
    }

    private fun slide(x: Float) {
        val r = slideRect
        val v = ((x - r.left - 14f * dp) / (r.width() - 28f * dp)).coerceIn(0f, 1f)
        when (sliding) {
            Id.BRIGHTNESS -> s.host.setBrightness(v)
            Id.GLASS -> {
                val old = s.theme.level
                s.host.setGlass(v)
                if ((old < 0.5f) != (v < 0.5f)) s.haptic()
            }
            else -> {}
        }
    }

    private fun activate(id: Id) {
        s.haptic(HapticFeedbackConstants.VIRTUAL_KEY)
        when (id) {
            Id.WIFI, Id.NET -> { s.host.openWifiSettings(); dismiss() }
            Id.KEYBOARD_MODE -> { s.host.setBuiltInKeyboard(!s.host.builtInKeyboard)
                s.showToast(if (s.host.builtInKeyboard) "Built-in glass keyboard" else "Android keyboard") }
            Id.DARK -> s.host.setDark(!s.theme.dark)
            Id.TOUCH -> { s.host.setTouchMode(!s.host.touchMode)
                s.showToast(if (s.host.touchMode) "Touch: tap to click, drag to scroll" else "Trackpad: drag moves the pointer") }
            Id.SHOW_KEYBOARD -> { dismiss(); s.host.toggleKeyboard() }
            Id.SCREENSHOT -> { dismiss(); s.postDelayed({
                s.host.agent?.cmd("launch", "cmd_line" to "xfce4-screenshooter -f -s /home/user/Pictures")
                s.showToast("Screenshot saved to Pictures") }, 350) }
            Id.MISSION -> { dismiss(); s.switcher.open() }
            Id.FIT -> { dismiss(); s.host.resetZoom() }
            Id.MAXIMIZE -> s.host.setMaximizeNew(!s.host.maximizeNew)
            Id.AUTOHIDE -> { s.host.setDockAutoHide(!s.host.dockAutoHide); s.dock.autoHideChanged() }
            Id.RESTART -> { dismiss(); s.host.restartDesktop() }
            Id.LEAVE -> { dismiss(); s.host.leaveDesktop() }
            Id.POWER -> { dismiss(); s.host.shutDown() }
            Id.BRIGHTNESS, Id.GLASS -> {}
        }
    }

    override fun draw(c: Canvas, now: Long): Boolean {
        val anim = t.step(now) or press.step(now)
        val v = t.value.coerceIn(0f, 1.08f)
        val a = v.coerceIn(0f, 1f)
        val w = min(330f * dp, s.width - 16f * dp)
        val g = s.glass
        val fg = s.theme.primaryText()
        val sec = s.theme.secondaryText()
        val pad = 12f * dp
        val gap = 10f * dp
        val left = s.width - w - 8f * dp
        val top = s.menuBarHeight + 6f * dp
        hits.clear()

        // the whole sheet grows from the Control Center icon (top right)
        c.save()
        // on short screens the whole sheet shrinks to fit between the menu bar and the bottom
        val needed = pad + (3 * 50f * dp + 8f * dp) + gap + 2 * (58f * dp + gap) + 64f * dp + gap + 2 * (46f * dp) + gap - 6f * dp + 40f * dp + pad
        val fit = ((s.height - top - 8f * dp) / needed).coerceAtMost(1f)
        val sc = (0.86f + 0.14f * v) * fit
        c.scale(sc, sc, s.width - 8f * dp, top)
        val colW = (w - pad * 2 - gap) / 2
        var y = top + pad

        fun module(r: RectF, id: Id? = null, delay: Float = 0f): Float {
            val ma = ((a - delay) / (1f - delay)).coerceIn(0f, 1f)
            g.draw(c, r, 20f * dp, GlassPainter.Kind.CONTROL, alpha = ma,
                highlight = if (id != null && id == pressed) press.value else 0f, shadow = false)
            if (id != null) hits[id] = r
            return ma
        }

        fun circle(cx: Float, cy: Float, on: Boolean, ma: Float, draw: (Int) -> Unit) {
            fill.color = if (on) s.theme.accent else (if (s.theme.dark) 0x33FFFFFF else 0x1A000000)
            fill.alpha = ((if (on) 255 else fill.alpha) * ma).roundToInt()
            c.drawCircle(cx, cy, 15f * dp, fill)
            draw(if (on) 0xFFFFFFFF.toInt() else fg)
        }

        val titleP = g.text(13f, Fonts.semibold)
        val subP = g.text(11.5f, Fonts.regular, sec)
        fun label(title: String, sub: String?, x: Float, cy: Float, maxW: Float, ma: Float) {
            titleP.alpha = (255 * ma).roundToInt(); subP.alpha = ((sec ushr 24) * ma).roundToInt()
            if (sub == null) c.drawText(g.fit(title, titleP, maxW), x, cy + 4.5f * dp, titleP)
            else {
                c.drawText(g.fit(title, titleP, maxW), x, cy - 1f * dp, titleP)
                c.drawText(g.fit(sub, subP, maxW), x, cy + 13f * dp, subP)
            }
        }

        // the sheet itself
        val net = s.host.network()

        // --- row 1: connectivity (left, tall) + Dark Mode / Touch (right)
        val r1h = 3 * 50f * dp + 8f * dp
        val conn = RectF(left + pad, y, left + pad + colW, y + r1h)
        // fixed layout: row 1, two sliders, quick buttons, two toggles, power row
        val height = pad + r1h + gap + 2 * (58f * dp + gap) + 64f * dp + gap + 2 * (46f * dp) + gap - 6f * dp + 40f * dp + pad
        panel.set(left, top, left + w, top + height)
        g.draw(c, panel, 26f * dp, GlassPainter.Kind.PANEL, alpha = a)

        var ma = module(conn)
        val rowsY = listOf(conn.top + 29f * dp, conn.top + 79f * dp, conn.top + 129f * dp)
        // Wi-Fi
        hits[Id.WIFI] = RectF(conn.left, conn.top, conn.right, conn.top + 54f * dp)
        circle(conn.left + 27f * dp, rowsY[0], net.wifi, ma) { col -> Glyphs.wifi(c, conn.left + 27f * dp, rowsY[0], 17f * dp, col) }
        label("Wi-Fi", if (net.wifi) net.label.takeIf { it.isNotEmpty() && it != "Wi-Fi" } ?: "Connected" else "Not connected", conn.left + 50f * dp, rowsY[0], colW - 58f * dp, ma)
        // other network
        hits[Id.NET] = RectF(conn.left, conn.top + 54f * dp, conn.right, conn.top + 104f * dp)
        circle(conn.left + 27f * dp, rowsY[1], net.cellular || (net.connected && !net.wifi), ma) { col ->
            if (net.connected) Glyphs.cellular(c, conn.left + 27f * dp, rowsY[1], 15f * dp, col) else Glyphs.noNetwork(c, conn.left + 27f * dp, rowsY[1], 15f * dp, col)
        }
        label("Network", when { net.cellular -> "Mobile data"; net.connected && !net.wifi -> "Connected"; net.connected -> "Online"; else -> "Offline" },
            conn.left + 50f * dp, rowsY[1], colW - 58f * dp, ma)
        // keyboard mode
        hits[Id.KEYBOARD_MODE] = RectF(conn.left, conn.top + 104f * dp, conn.right, conn.bottom)
        circle(conn.left + 27f * dp, rowsY[2], s.host.builtInKeyboard, ma) { col -> Glyphs.keyboard(c, conn.left + 27f * dp, rowsY[2], 17f * dp, col) }
        label("Keyboard", if (s.host.builtInKeyboard) "Built-in" else "Android", conn.left + 50f * dp, rowsY[2], colW - 58f * dp, ma)

        val rx = conn.right + gap
        val tileH = (r1h - gap) / 2
        val dark = RectF(rx, y, rx + colW, y + tileH)
        ma = module(dark, Id.DARK, delay = 0.05f)
        circle(dark.left + 27f * dp, dark.centerY(), s.theme.dark, ma) { col -> Glyphs.moon(c, dark.left + 27f * dp, dark.centerY(), 17f * dp, col) }
        label("Dark Mode", if (s.theme.dark) "On" else "Off", dark.left + 50f * dp, dark.centerY(), colW - 58f * dp, ma)
        val touch = RectF(rx, dark.bottom + gap, rx + colW, conn.bottom)
        ma = module(touch, Id.TOUCH, delay = 0.08f)
        circle(touch.left + 27f * dp, touch.centerY(), s.host.touchMode, ma) { col ->
            if (s.host.touchMode) Glyphs.hand(c, touch.left + 27f * dp, touch.centerY(), 17f * dp, col) else Glyphs.trackpad(c, touch.left + 27f * dp, touch.centerY(), 17f * dp, col)
        }
        label(if (s.host.touchMode) "Touch" else "Trackpad", "Input", touch.left + 50f * dp, touch.centerY(), colW - 58f * dp, ma)
        y = conn.bottom + gap

        // --- sliders
        fun slider(id: Id, title: String, value: Float, leftLbl: String?, rightLbl: String?, delay: Float, icon: (Float, Float, Int) -> Unit) {
            val r = RectF(left + pad, y, left + w - pad, y + 58f * dp)
            val sa = module(r, delay = delay)
            titleP.alpha = (255 * sa).roundToInt()
            c.drawText(title, r.left + 14f * dp, r.top + 19f * dp, titleP)
            if (rightLbl != null && leftLbl != null) {
                subP.alpha = (180 * sa).roundToInt()
                c.drawText(rightLbl, r.right - 14f * dp - subP.measureText(rightLbl), r.top + 19f * dp, subP)
                c.drawText(leftLbl, r.right - 24f * dp - subP.measureText(rightLbl) - subP.measureText(leftLbl) - 8f * dp, r.top + 19f * dp, subP)
            }
            val track = RectF(r.left + 12f * dp, r.top + 28f * dp, r.right - 12f * dp, r.top + 50f * dp)
            hits[id] = RectF(r.left, r.top, r.right, r.bottom)
            fill.color = if (s.theme.dark) 0x33FFFFFF else 0x22000000
            fill.alpha = (fill.alpha * sa).roundToInt()
            c.drawRoundRect(track, 11f * dp, 11f * dp, fill)
            val knobX = track.left + 11f * dp + (track.width() - 22f * dp) * value
            fill.color = 0xFFFFFFFF.toInt(); fill.alpha = (240 * sa).roundToInt()
            c.drawRoundRect(track.left, track.top, knobX + 11f * dp, track.bottom, 11f * dp, 11f * dp, fill)
            icon(track.left + 12f * dp, track.centerY(), 0xFF6E6E73.toInt())
            // the knob: a small glass lens that swells while dragged
            val kr = (10f + (if (sliding == id) 3f * press.value else 0f)) * dp
            g.draw(c, RectF(knobX - kr, track.centerY() - kr, knobX + kr, track.centerY() + kr), kr, GlassPainter.Kind.BUBBLE, alpha = sa, highlight = 0.6f)
            y = r.bottom + gap
        }
        slider(Id.BRIGHTNESS, "Display", s.host.brightness(), null, null, 0.1f) { x, cy, col -> Glyphs.brightness(c, x, cy, 13f * dp, col) }
        slider(Id.GLASS, "Liquid Glass", s.theme.level, "Clear", "Tinted", 0.13f) { x, cy, col -> Glyphs.drop(c, x, cy, 12f * dp, col) }

        // --- quick buttons
        val qb = listOf(Id.SHOW_KEYBOARD, Id.SCREENSHOT, Id.MISSION, Id.FIT)
        val qLabels = listOf("Keyboard", "Screenshot", "Windows", "Fit Screen")
        val qw = (w - pad * 2 - gap * 3) / 4
        val smallP = g.text(10.5f, Fonts.medium, sec)
        for ((i, id) in qb.withIndex()) {
            val r = RectF(left + pad + i * (qw + gap), y, left + pad + i * (qw + gap) + qw, y + 64f * dp)
            val qa = module(r, id, delay = 0.15f + i * 0.02f)
            val cx = r.centerX(); val cy = r.top + 25f * dp
            when (id) {
                Id.SHOW_KEYBOARD -> Glyphs.keyboard(c, cx, cy, 20f * dp, fg)
                Id.SCREENSHOT -> Glyphs.screenshot(c, cx, cy, 20f * dp, fg)
                Id.MISSION -> Glyphs.windows(c, cx, cy, 20f * dp, fg)
                else -> Glyphs.tile(c, cx, cy, 20f * dp, fg, 3)
            }
            smallP.alpha = (220 * qa).roundToInt()
            val l = g.fit(qLabels[i], smallP, qw - 6f * dp)
            c.drawText(l, cx - smallP.measureText(l) / 2, r.bottom - 10f * dp, smallP)
        }
        y += 64f * dp + gap

        // --- toggles
        fun toggleRow(id: Id, title: String, on: Boolean, delay: Float) {
            val r = RectF(left + pad, y, left + w - pad, y + 40f * dp)
            val ta = module(r, id, delay = delay)
            titleP.alpha = (255 * ta).roundToInt()
            c.drawText(title, r.left + 14f * dp, r.centerY() + 4.5f * dp, titleP)
            // switch
            val sw = RectF(r.right - 56f * dp, r.centerY() - 12f * dp, r.right - 12f * dp, r.centerY() + 12f * dp)
            fill.color = if (on) s.theme.green else (if (s.theme.dark) 0x40FFFFFF else 0x29000000)
            fill.alpha = ((if (on) 255 else fill.alpha) * ta).roundToInt()
            c.drawRoundRect(sw, 12f * dp, 12f * dp, fill)
            val kx = if (on) sw.right - 12f * dp else sw.left + 12f * dp
            fill.color = 0xFFFFFFFF.toInt(); fill.alpha = (255 * ta).roundToInt()
            c.drawCircle(kx, sw.centerY(), 10f * dp, fill)
            y = r.bottom + 6f * dp
        }
        toggleRow(Id.MAXIMIZE, "Open Windows Full Size", s.host.maximizeNew, 0.2f)
        toggleRow(Id.AUTOHIDE, "Automatically Hide Dock", s.host.dockAutoHide, 0.22f)
        y += gap - 6f * dp

        // --- power row
        val pw = (w - pad * 2 - gap * 2) / 3
        val power = listOf(Id.RESTART to "Restart", Id.LEAVE to "Leave", Id.POWER to "Shut Down")
        val pp = g.text(12.5f, Fonts.medium)
        for ((i, pr) in power.withIndex()) {
            val r = RectF(left + pad + i * (pw + gap), y, left + pad + i * (pw + gap) + pw, y + 40f * dp)
            val pa = module(r, pr.first, delay = 0.25f)
            val col = if (pr.first == Id.POWER) s.theme.red else fg
            pp.color = col; pp.alpha = (255 * pa).roundToInt()
            // icon + label centred together; the label shrinks before it gets cut
            val icon = if (pr.first == Id.POWER) 18f * dp else 0f
            pp.textSize = 12.5f * dp
            while (pp.measureText(pr.second) + icon > r.width() - 16f * dp && pp.textSize > 10f * dp) pp.textSize -= 0.5f * dp
            val tw = min(pp.measureText(pr.second), r.width() - 16f * dp - icon)
            val lx = r.centerX() - (tw + icon) / 2 + icon
            if (icon > 0f) Glyphs.power(c, lx - 11f * dp, r.centerY(), 13f * dp, col)
            c.drawText(g.fit(pr.second, pp, tw + 1f), lx, r.centerY() + 4.5f * dp, pp)
        }
        c.restore()
        // map hit rects through the scale so touches line up while it animates
        if (sc != 1f) {
            val px = s.width - 8f * dp
            for (r in hits.values) { r.set(px + (r.left - px) * sc, top + (r.top - top) * sc, px + (r.right - px) * sc, top + (r.bottom - top) * sc) }
            panel.set(px + (panel.left - px) * sc, top + (panel.top - top) * sc, px + (panel.right - px) * sc, top + (panel.bottom - top) * sc)
        }
        return anim
    }
}
