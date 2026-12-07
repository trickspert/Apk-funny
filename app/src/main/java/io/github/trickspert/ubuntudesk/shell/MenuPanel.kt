package io.github.trickspert.ubuntudesk.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import io.github.trickspert.ubuntudesk.ui.Clock
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Fonts
import io.github.trickspert.ubuntudesk.ui.Glyphs
import io.github.trickspert.ubuntudesk.ui.Tween
import kotlin.math.max
import kotlin.math.min

/** A menu row. [children] non-null makes it a submenu; [onOpen] lets it load lazily. */
class MItem(
    val label: String,
    val shortcut: String = "",
    val enabled: Boolean = true,
    val separator: Boolean = false,
    val checked: Boolean = false,
    val header: Boolean = false,
    var children: List<MItem>? = null,
    val onOpen: (() -> Unit)? = null,
    val icon: Bitmap? = null,
    val key: Any? = null,
    val action: (() -> Unit)? = null,
) {
    companion object {
        fun sep() = MItem("", separator = true)
        fun header(t: String) = MItem(t, header = true, enabled = false)
    }
}

/**
 * Cascading glass menus. Supports tap-to-open, press-drag-release (like a Mac), submenus that
 * open beside their row, and the brief selection flash before an item runs.
 */
class MenuPanelLayer(s: ShellView) : Layer(s) {
    private inner class Panel(val items: List<MItem>, val rect: RectF, val originX: Float, val originY: Float, val parentRow: Int) {
        val t = Tween(0f).apply { to(1f, 220, Ease.emphasized) }
        var sel = -1
        var closing = false
        fun rowTop(i: Int): Float {
            var y = rect.top + pad
            for (k in 0 until i) y += rowH(items[k])
            return y
        }
        fun rowAt(x: Float, y: Float): Int {
            if (!rect.contains(x, y)) return -1
            var top = rect.top + pad
            for ((k, it) in items.withIndex()) {
                val h = rowH(it)
                if (y >= top && y < top + h) return k
                top += h
            }
            return -1
        }
    }

    private val panels = ArrayList<Panel>()
    private val dying = ArrayList<Panel>()
    private val dp = s.dp
    private val pad = 6f * dp
    private val itemH = 30f * dp
    private val sepH = 11f * dp
    private val headerH = 26f * dp
    private val radius = 14f * dp
    private val labelP get() = s.glass.text(13.5f, Fonts.regular)
    private val headerP get() = s.glass.text(11.5f, Fonts.semibold, s.theme.secondaryText())
    private val shortP get() = s.glass.text(13f, Fonts.regular, s.theme.secondaryText())
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private var flashUntil = 0L
    private var pendingAction: (() -> Unit)? = null
    private var touchDown = 0L
    private var downOnTitle = false
    var owner: Any? = null; private set
    /** Called after the menus closed (the menu bar un-highlights its title). */
    var onClosed: (() -> Unit)? = null

    override val modal get() = panels.isNotEmpty()
    override val visible get() = panels.isNotEmpty() || dying.isNotEmpty()
    val isOpen get() = panels.isNotEmpty()

    private fun rowH(it: MItem) = when { it.separator -> sepH; it.header -> headerH; else -> itemH }

    private fun measure(items: List<MItem>): Pair<Float, Float> {
        var w = 200f * dp
        var h = pad * 2
        val lp = labelP; val sp = shortP
        for (it in items) {
            h += rowH(it)
            if (!it.separator) {
                val tw = lp.measureText(it.label) + (if (it.shortcut.isNotEmpty()) sp.measureText(it.shortcut) + 28f * dp else 0f) +
                    (if (it.children != null) 24f * dp else 0f) + (if (it.icon != null) 26f * dp else 0f) + 56f * dp
                w = max(w, tw)
            }
        }
        return min(w, 380f * dp) to h
    }

    /**
     * Opens a top-level menu. [anchor]: the title or icon it belongs to. [above]: open upward
     * (dock menus). [owner] identifies who opened it (menu bar title index, dock item...).
     */
    fun open(items: List<MItem>, anchor: RectF, above: Boolean = false, owner: Any? = null) {
        val now = Clock.now()
        for (p in panels) { p.closing = true; p.t.to(0f, 90, Ease.accelerate, now); dying += p }
        panels.clear()
        this.owner = owner
        val (w, h0) = measure(items)
        val maxH = s.height - s.menuBarHeight - 16f * dp
        val h = min(h0, maxH)
        var x = if (above) anchor.centerX() - w / 2 else anchor.left
        x = x.coerceIn(8f * dp, s.width - w - 8f * dp)
        val y = if (above) anchor.top - h - 8f * dp else anchor.bottom + 4f * dp
        val r = RectF(x, max(s.menuBarHeight + 2f * dp, y), x + w, max(s.menuBarHeight + 2f * dp, y) + h)
        panels += Panel(items, r, if (above) anchor.centerX() else anchor.left, if (above) r.bottom else r.top, -1)
        s.invalidate()
    }

    private fun openSub(parent: Panel, row: Int) {
        val item = parent.items[row]
        val kids = item.children ?: return
        // drop deeper panels
        val idx = panels.indexOf(parent)
        while (panels.size > idx + 1) { val p = panels.removeAt(panels.size - 1); p.closing = true; p.t.to(0f, 90); dying += p }
        if (kids.isEmpty()) item.onOpen?.invoke()
        val list = kids.ifEmpty { listOf(MItem("Loading…", enabled = false)) }
        val (w, h0) = measure(list)
        val h = min(h0, s.height - s.menuBarHeight - 16f * dp)
        val top = parent.rowTop(row) - pad
        var x = parent.rect.right - 4f * dp
        if (x + w > s.width - 6f * dp) x = parent.rect.left - w + 4f * dp
        val y = top.coerceIn(s.menuBarHeight + 2f * dp, s.height - h - 8f * dp)
        panels += Panel(list, RectF(x, y, x + w, y + h), if (x > parent.rect.left) x else x + w, y, row)
        s.haptic()
    }

    /** A lazily loaded submenu arrived: refresh it if it is open. */
    fun replaceChildren(item: MItem, kids: List<MItem>) {
        item.children = kids
        for ((i, p) in panels.withIndex()) {
            val row = p.items.indexOf(item)
            if (row >= 0 && i + 1 < panels.size && panels[i + 1].parentRow == row) {
                val sel = p.sel
                while (panels.size > i + 1) panels.removeAt(panels.size - 1)
                openSub(p, row); p.sel = sel
                panels.last().t.snap(1f)
                break
            }
        }
        s.invalidate()
    }

    override fun dismiss() {
        val now = Clock.now()
        for (p in panels) { p.closing = true; p.t.to(0f, 140, Ease.accelerate, now); dying += p }
        panels.clear()
        owner = null
        onClosed?.invoke()
        s.invalidate()
    }

    // ------------------------------------------------------------------ input

    private fun locate(x: Float, y: Float): Pair<Panel, Int>? {
        for (p in panels.asReversed()) {
            val r = p.rowAt(x, y)
            if (p.rect.contains(x, y)) return p to r
        }
        return null
    }

    private fun highlight(x: Float, y: Float) {
        val hit = locate(x, y) ?: return
        val (p, row) = hit
        val it = p.items.getOrNull(row)
        val newSel = if (it == null || it.separator || it.header) -1 else row
        if (newSel != p.sel) {
            p.sel = newSel
            if (newSel >= 0 && it?.enabled == true) s.haptic()
            if (it?.children != null && it.enabled) openSub(p, row)
            else {
                val idx = panels.indexOf(p)
                while (panels.size > idx + 1) { val d = panels.removeAt(panels.size - 1); d.closing = true; d.t.to(0f, 90); dying += d }
            }
        }
    }

    /** Finger lifted at (x, y): run the item under it, if any. @return true if something ran. */
    fun release(x: Float, y: Float, minHoldMs: Long = 0): Boolean {
        val hit = locate(x, y) ?: return false
        val (p, row) = hit
        val it = p.items.getOrNull(row) ?: return false
        if (it.separator || it.header || !it.enabled || it.children != null) return false
        if (Clock.now() - touchDown < minHoldMs) return false
        p.sel = row
        flashUntil = Clock.now() + 150
        pendingAction = it.action
        s.postDelayed({
            val a = pendingAction; pendingAction = null
            dismiss()
            a?.invoke()
        }, 150)
        s.invalidate()
        return true
    }

    fun track(x: Float, y: Float) = highlight(x, y)

    override fun touch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDown = Clock.now()
                downOnTitle = false
                if (locate(e.x, e.y) == null) {
                    // another title in the menu bar: switch menus
                    if (owner is MenuBarLayer.TitleKey && s.menuBar.hit(e.x, e.y)) {
                        downOnTitle = true
                        return s.menuBar.touch(e)
                    }
                    return false
                }
                highlight(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> if (downOnTitle) s.menuBar.touch(e) else highlight(e.x, e.y)
            MotionEvent.ACTION_UP -> if (downOnTitle) s.menuBar.touch(e) else release(e.x, e.y)
            MotionEvent.ACTION_CANCEL -> if (downOnTitle) s.menuBar.touch(e)
        }
        return true
    }

    // ------------------------------------------------------------------ drawing

    override fun draw(c: Canvas, now: Long): Boolean {
        var anim = false
        val it = dying.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.t.step(now)) anim = true
            if (p.t.value <= 0.001f) it.remove() else drawPanel(c, p, now)
        }
        for (p in panels) { if (p.t.step(now)) anim = true; drawPanel(c, p, now) }
        if (now < flashUntil) anim = true
        return anim
    }

    private fun drawPanel(c: Canvas, p: Panel, now: Long) {
        val t = p.t.value
        val g = s.glass
        c.save()
        val sc = 0.93f + 0.07f * t
        c.scale(sc, sc, p.originX, p.originY)
        c.translate(0f, (1f - t) * -4f * dp * (if (p.originY >= p.rect.bottom - 1f) -1f else 1f))
        g.draw(c, p.rect, radius, alpha = t)
        c.save()
        c.clipRect(p.rect)
        val lp = labelP; val sp = shortP; val hp = headerP
        val flashOff = now < flashUntil && ((flashUntil - now) / 50) % 2 == 1L
        var y = p.rect.top + pad
        for ((i, item) in p.items.withIndex()) {
            val h = rowH(item)
            if (item.separator) {
                fill.color = s.theme.separator()
                fill.alpha = (fill.alpha * t).toInt()
                c.drawRect(p.rect.left + 12f * dp, y + h / 2 - 0.5f * dp, p.rect.right - 12f * dp, y + h / 2 + 0.5f * dp, fill)
                y += h; continue
            }
            if (item.header) {
                hp.alpha = (hp.alpha * t).toInt()
                c.drawText(g.fit(item.label, hp, p.rect.width() - 28f * dp), p.rect.left + 14f * dp, y + h * 0.68f, hp)
                y += h; continue
            }
            val selected = i == p.sel && item.enabled && !flashOff
            if (selected) {
                fill.color = s.theme.accent
                fill.alpha = (255 * t).toInt()
                c.drawRoundRect(p.rect.left + 5f * dp, y + 1f * dp, p.rect.right - 5f * dp, y + h - 1f * dp, 8f * dp, 8f * dp, fill)
            }
            val fg = when { selected -> 0xFFFFFFFF.toInt(); item.enabled -> s.theme.primaryText(); else -> s.theme.tertiaryText() }
            lp.color = fg; lp.alpha = (android.graphics.Color.alpha(fg) * t).toInt()
            var x = p.rect.left + 26f * dp
            if (item.checked) Glyphs.check(c, p.rect.left + 14f * dp, y + h / 2, 12f * dp, lp.color)
            item.icon?.let { b ->
                val isz = 18f * dp
                c.drawBitmap(b, null, RectF(x, y + (h - isz) / 2, x + isz, y + (h + isz) / 2), fill.apply { alpha = (255 * t).toInt() })
                x += isz + 8f * dp
            }
            val right = p.rect.right - 14f * dp
            var labelMax = right - x - 8f * dp
            if (item.shortcut.isNotEmpty()) {
                sp.color = if (selected) 0xDDFFFFFF.toInt() else s.theme.secondaryText()
                sp.alpha = (android.graphics.Color.alpha(sp.color) * t).toInt()
                val sw = sp.measureText(item.shortcut)
                c.drawText(item.shortcut, right - sw, y + h * 0.66f, sp)
                labelMax -= sw + 12f * dp
            }
            if (item.children != null) {
                Glyphs.chevronRight(c, right - 4f * dp, y + h / 2, 11f * dp, lp.color)
                labelMax -= 18f * dp
            }
            c.drawText(g.fit(item.label, lp, labelMax), x, y + h * 0.66f, lp)
            y += h
        }
        c.restore()
        c.restore()
    }
}
