package io.github.trickspert.ubuntudesk.shell

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import io.github.trickspert.ubuntudesk.ui.Clock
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
import kotlin.math.roundToInt

/**
 * Apps: every installed application on frosted glass, with a search field and category chips
 * at the top, paged left/right. Icons ripple in with a short stagger when it opens.
 */
class LaunchpadLayer(s: ShellView) : Layer(s) {
    private val dp = s.dp
    private val t = Tween(0f)
    private var shown = false
    private val query = TextQuery()
    private var category = 0
    private var filtered: List<AppEntry> = emptyList()
    private val page = Spring(0f, 300f, 0.9f)
    private var dragX = 0f
    private var downX = 0f; private var downY = 0f; private var downAt = 0L
    private var moved = false
    private var pressedId: String? = null
    private var pressedChip = -1
    private var sel = 0
    private var longFired = false
    private val searchRect = RectF()
    private val chipRects = ArrayList<RectF>()
    private val cellRects = ArrayList<Pair<RectF, AppEntry>>()
    private val press = Tween(0f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var cols = 6; private var rows = 4

    private val categories = listOf(
        "All" to emptyList(),
        "Internet" to listOf("Network", "WebBrowser"),
        "Office" to listOf("Office", "TextEditor", "WordProcessor"),
        "Graphics" to listOf("Graphics", "Viewer", "Photography"),
        "Media" to listOf("AudioVideo", "Audio", "Video"),
        "Development" to listOf("Development"),
        "Utilities" to listOf("Utility", "Accessories", "Archiving", "Calculator", "FileManager"),
        "System" to listOf("System", "Settings", "Monitor", "TerminalEmulator"),
        "Games" to listOf("Game"),
    )
    private var visibleCats = categories.indices.toList()

    override val modal get() = shown
    override val visible get() = shown || t.value > 0.001f
    override fun wantsText() = shown

    private val longPress = Runnable {
        val id = pressedId ?: return@Runnable
        if (moved) return@Runnable
        longFired = true
        s.haptic(HapticFeedbackConstants.LONG_PRESS)
        val r = cellRects.firstOrNull { it.second.id == id }?.first ?: return@Runnable
        val pinned = s.dock.isPinned(id)
        s.dockMenu.open(listOf(
            MItem("Open") { s.launch(id); dismiss() },
            MItem.sep(),
            MItem(if (pinned) "Remove from Dock" else "Keep in Dock") { s.dock.setPinned(id, !pinned) },
        ), RectF(r.left, r.top, r.right, r.top + r.width()), above = false, owner = this)
    }

    fun toggle() { if (shown) dismiss() else open() }

    fun open() {
        s.closeAll(except = this)
        shown = true
        query.clear(); category = 0; page.snap(0f); sel = 0
        refilter()
        t.to(1f, 480, Ease.emphasized)
        s.haptic(HapticFeedbackConstants.CONTEXT_CLICK)
        s.invalidate()
    }

    override fun dismiss() {
        if (!shown) return
        shown = false
        t.to(0f, 280, Ease.accelerate)
        if (s.host.builtInKeyboard && s.host.keyboardVisible) s.host.toggleKeyboard(false)
        s.invalidate()
    }

    fun appsChanged() { visibleCats = categories.indices.filter { i -> i == 0 || s.model.apps.any { inCategory(it, i) } }; refilter() }

    private fun inCategory(a: AppEntry, i: Int): Boolean {
        if (i == 0) return true
        val cats = a.categories.split(';')
        return categories[i].second.any { it in cats }
    }

    private fun refilter() {
        val q = query.text.trim()
        filtered = if (q.isNotEmpty()) Search.rankApps(s.model.apps, q) else
            s.model.apps.filter { inCategory(it, category) }.sortedBy { it.name.lowercase() }
        sel = 0
        page.target = 0f
        s.invalidate()
    }

    override fun text(t: String) { query.type(t); refilter() }

    override fun key(code: Int): Boolean {
        when (code) {
            KeyEvent.KEYCODE_DEL -> { if (query.text.isEmpty()) return true; query.backspace(); refilter() }
            KeyEvent.KEYCODE_ESCAPE -> if (query.text.isNotEmpty()) { query.clear(); refilter() } else dismiss()
            KeyEvent.KEYCODE_ENTER -> filtered.getOrNull(sel)?.let { s.launch(it.id); dismiss() }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_TAB -> sel = min(filtered.size - 1, sel + 1)
            KeyEvent.KEYCODE_DPAD_LEFT -> sel = max(0, sel - 1)
            KeyEvent.KEYCODE_DPAD_DOWN -> sel = min(filtered.size - 1, sel + cols)
            KeyEvent.KEYCODE_DPAD_UP -> sel = max(0, sel - cols)
            else -> return false
        }
        val per = cols * rows
        if (per > 0) page.target = (sel / per).toFloat()
        s.invalidate()
        return true
    }

    private val pageCount get() = max(1, ceil(filtered.size / max(1, cols * rows).toFloat()).toInt())

    override fun touch(e: MotionEvent): Boolean {
        if (!shown) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; downAt = Clock.now(); moved = false; dragX = 0f; longFired = false
                pressedChip = chipRects.indexOfFirst { it.contains(e.x, e.y) }
                pressedId = if (pressedChip >= 0) null else cellRects.firstOrNull { it.first.contains(e.x, e.y) }?.second?.id
                if (pressedId != null) { press.snap(0f); press.to(1f, 120); s.postDelayed(longPress, 500) }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                if (abs(dx) > 10f * dp || abs(e.y - downY) > 10f * dp) {
                    if (!moved) { moved = true; s.removeCallbacks(longPress); press.to(0f, 120) }
                }
                if (moved && abs(dx) > abs(e.y - downY)) {
                    dragX = dx
                    val p0 = page.target
                    if ((p0 <= 0f && dx > 0) || (p0 >= pageCount - 1 && dx < 0)) dragX = dx * 0.3f
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                s.removeCallbacks(longPress)
                press.to(0f, 160)
                if (e.actionMasked == MotionEvent.ACTION_CANCEL || longFired) { dragX = 0f; return true }
                if (moved) {
                    val w = s.width.toFloat()
                    val cur = page.target
                    val v = dragX / w
                    var next = cur
                    if (v < -0.12f) next = min(pageCount - 1f, cur + 1) else if (v > 0.12f) next = max(0f, cur - 1)
                    page.snap(cur - dragX / w); page.target = next
                    if (next != cur) s.haptic()
                    // a downward swipe dismisses, like pulling Apps away
                    if (e.y - downY > 140f * dp && abs(dragX) < 60f * dp) dismiss()
                    dragX = 0f
                } else {
                    when {
                        searchRect.contains(e.x, e.y) -> if (!s.host.keyboardVisible) s.host.toggleKeyboard(true)
                        pressedChip >= 0 -> { category = visibleCats[pressedChip]; query.clear(); refilter(); s.haptic() }
                        pressedId != null -> { s.launch(pressedId!!); dismiss() }
                        else -> dismiss()
                    }
                }
                pressedId = null; pressedChip = -1
            }
        }
        s.invalidate()
        return true
    }

    override fun draw(c: Canvas, now: Long): Boolean {
        var anim = t.step(now)
        if (page.step(now)) anim = true
        if (press.step(now)) anim = true
        query.blink(now)
        if (shown) s.postInvalidateDelayed(265)
        val v = t.value
        val w = s.width.toFloat(); val h = s.height.toFloat()
        s.glass.frost(c, w, h, v, if (s.theme.dark) 0.10f else 0.02f)
        if (v <= 0.001f) return anim
        val g = s.glass

        // search field
        val sw = min(320f * dp, w - 48f * dp)
        val top = s.menuBarHeight + 18f * dp + (1f - v) * -20f * dp
        searchRect.set(w / 2 - sw / 2, top, w / 2 + sw / 2, top + 36f * dp)
        g.draw(c, searchRect, 18f * dp, GlassPainter.Kind.BAR, alpha = v)
        val fg = s.theme.primaryText()
        Glyphs.search(c, searchRect.left + 20f * dp, searchRect.centerY(), 15f * dp, s.theme.secondaryText())
        val qp = g.text(14.5f, Fonts.regular, if (query.text.isEmpty()) s.theme.secondaryText() else fg).also { it.alpha = (it.alpha * v).toInt() }
        val shownText = query.text.ifEmpty { "Search" }
        c.drawText(g.fit(shownText, qp, sw - 60f * dp), searchRect.left + 36f * dp, searchRect.centerY() + 5f * dp, qp)
        if (query.caretOn) {
            val cx = searchRect.left + 37f * dp + (if (query.text.isEmpty()) 0f else qp.measureText(query.text))
            fill.color = s.theme.accent; fill.alpha = (255 * v).toInt()
            c.drawRect(cx, searchRect.centerY() - 9f * dp, cx + 2f * dp, searchRect.centerY() + 9f * dp, fill)
        }

        // category chips
        chipRects.clear()
        val chipY = searchRect.bottom + 14f * dp
        if (query.text.isEmpty() && visibleCats.size > 1) {
            val cp = g.text(13f, Fonts.medium)
            val widths = visibleCats.map { cp.measureText(categories[it].first) + 26f * dp }
            val total = widths.sum() + 8f * dp * (widths.size - 1)
            var x = max(16f * dp, w / 2 - total / 2)
            for ((k, ci) in visibleCats.withIndex()) {
                val r = RectF(x, chipY, x + widths[k], chipY + 30f * dp)
                if (r.right > w - 8f * dp) break
                val on = ci == category
                g.draw(c, r, 15f * dp, GlassPainter.Kind.CONTROL, alpha = v, tint = if (on) 0xCC0A84FF.toInt() else 0,
                    highlight = if (k == pressedChip) 1f else 0f, shadow = false)
                val tp = g.text(13f, Fonts.medium, if (on) 0xFFFFFFFF.toInt() else fg).also { it.alpha = (255 * v).toInt() }
                c.drawText(categories[ci].first, r.left + 13f * dp, r.centerY() + 4.5f * dp, tp)
                chipRects += r
                x = r.right + 8f * dp
            }
        }

        // grid
        val gridTop = chipY + 48f * dp
        val gridBottom = h - 24f * dp - maxOf(s.dockReserve, s.keyboard.heightPx)
        val cell = if (w / dp < 600f) 84f * dp else 112f * dp
        val icon = if (w / dp < 600f) 56f * dp else 72f * dp
        cols = max(3, min(8, ((w - 48f * dp) / cell).toInt()))
        rows = max(1, ((gridBottom - gridTop) / (cell + 6f * dp)).toInt())
        val per = cols * rows
        val gridW = cols * cell
        val left0 = w / 2 - gridW / 2
        // labels: dark on the light frost, white (with a soft shadow) in Dark Mode
        val lp = g.text(12f, Fonts.medium, s.theme.primaryText()).also { if (s.theme.dark) it.setShadowLayer(4f * dp, 0f, 1f * dp, 0x88000000.toInt()) }
        val pageOffset = page.value - dragX / w
        cellRects.clear()
        val zoom = 1.08f - 0.08f * v
        c.save()
        c.scale(zoom, zoom, w / 2, h / 2)
        for ((i, a) in filtered.withIndex()) {
            val pg = i / per; val k = i % per
            val col = k % cols; val row = k / cols
            val px = (pg - pageOffset) * w
            if (px < -w || px > w) continue
            val cx = left0 + cell * (col + 0.5f) + px
            val cy = gridTop + (cell + 6f * dp) * row + icon / 2
            // staggered entrance
            val st = ((v - (row * 0.06f + col * 0.02f)).coerceIn(0f, 1f) / max(0.01f, 1f - (rows * 0.06f + cols * 0.02f).coerceAtMost(0.6f))).coerceIn(0f, 1f)
            val sc = (0.7f + 0.3f * st) * (if (a.id == pressedId) 1f - 0.08f * press.value else 1f)
            val half = icon / 2 * sc
            val r = RectF(cx - half, cy - half, cx + half, cy + half)
            cellRects += RectF(cx - cell / 2, cy - icon / 2 - 4f * dp, cx + cell / 2, cy + icon / 2 + 24f * dp) to a
            if (i == sel && query.text.isNotEmpty()) {
                val hr = RectF(cx - cell / 2 + 4f * dp, cy - icon / 2 - 8f * dp, cx + cell / 2 - 4f * dp, cy + icon / 2 + 28f * dp)
                g.draw(c, hr, 18f * dp, GlassPainter.Kind.CONTROL, alpha = v * st, shadow = false)
            }
            bmp.alpha = (255 * v * st).roundToInt()
            val ic = a.icon
            if (ic != null) c.drawBitmap(ic, null, r, bmp)
            else { g.draw(c, r, r.width() * 0.23f, GlassPainter.Kind.CONTROL, alpha = v * st); Glyphs.appsGrid(c, cx, cy, half, fg) }
            lp.alpha = (255 * v * st).roundToInt().coerceAtMost(lp.color ushr 24)
            val name = g.fit(a.name, lp, cell - 8f * dp)
            c.drawText(name, cx - lp.measureText(name) / 2, cy + icon / 2 + 18f * dp, lp)
        }
        c.restore()
        if (filtered.isEmpty()) {
            val ep = g.text(16f, Fonts.semibold, s.theme.secondaryText())
            val msg = if (s.model.apps.isEmpty()) "Loading apps…" else "No Results"
            c.drawText(msg, w / 2 - ep.measureText(msg) / 2, gridTop + 80f * dp, ep)
        }
        // page dots
        if (pageCount > 1) {
            val dy = gridBottom + 6f * dp // just above the dock (or the keyboard)
            val gap = 14f * dp
            val x0 = w / 2 - (pageCount - 1) * gap / 2
            for (p in 0 until pageCount) {
                val on = 1f - min(1f, abs(pageOffset - p))
                fill.color = s.theme.primaryText(); fill.alpha = ((60 + 170 * on) * v).toInt()
                c.drawCircle(x0 + p * gap, dy, (3f + 0.8f * on) * dp, fill)
            }
        }
        return anim
    }
}

/** A one-line text query with a blinking caret (Spotlight and Apps search). */
class TextQuery {
    var text = ""; private set
    private var lastEdit = 0L
    var caretOn = true; private set

    fun type(t: String) { text += t.replace("\n", ""); lastEdit = Clock.now() }
    fun backspace() { if (text.isNotEmpty()) text = text.dropLast(Character.charCount(text.codePointBefore(text.length))); lastEdit = Clock.now() }
    fun clear() { text = ""; lastEdit = Clock.now() }
    fun set(t: String) { text = t; lastEdit = Clock.now() }

    /** Updates [caretOn]: solid while typing, blinking once the user stops. Redraw ~4×/s to animate it. */
    fun blink(now: Long) {
        val since = now - lastEdit
        caretOn = since < 500 || (since / 530) % 2 == 0L
    }
}
