package io.github.trickspert.ubuntudesk.shell

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import io.github.trickspert.ubuntudesk.ui.Clock
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Fonts
import io.github.trickspert.ubuntudesk.ui.GlassPainter
import io.github.trickspert.ubuntudesk.ui.Glyphs
import io.github.trickspert.ubuntudesk.ui.Tween
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The menu bar: transparent like macOS 26 (text adapts to the wallpaper), turning into a glass
 * bar as the Liquid Glass slider moves toward "tinted". Left: system menu, the active app's name
 * and its real menus (exported by the app through ud-agent), plus a Window menu. Right: keyboard,
 * Wi-Fi, battery, Spotlight, Control Center and the clock.
 */
class MenuBarLayer(s: ShellView) : Layer(s) {
    data class TitleKey(val index: Int)

    private class Title(val label: String, val bold: Boolean, val isOrb: Boolean, val build: () -> List<MItem>) {
        val rect = RectF()
    }

    private enum class Status { KEYBOARD, WIFI, BATTERY, SEARCH, CONTROL, CLOCK }

    private val dp = s.dp
    private var titles = listOf<Title>()
    private val statusRects = LinkedHashMap<Status, RectF>()
    private var openIndex = -1
    private var pressedStatus: Status? = null
    private val press = Tween(0f)
    private val bg = Tween(0f)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clockFmt = SimpleDateFormat("EEE MMM d", Locale.getDefault())
    private val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
    private var nextTick = 0L
    private var downX = 0f
    private var downIndex = -1
    private var movedIntoMenu = false
    private var openedOnDown = false
    /** Ids of agent menu items -> rows, to drop lazily loaded submenus in place. */
    private val byId = HashMap<Int, MItem>()

    override val visible get() = true

    init {
        s.menus.onClosed = { openIndex = -1; s.invalidate() }
        rebuildTitles()
    }

    fun activeChanged() { if (!s.menus.isOpen) rebuildTitles() }
    fun menuChanged() { if (!s.menus.isOpen) rebuildTitles() }

    fun submenuLoaded(xid: Long, parent: Int, items: List<MenuEntry>) {
        if (xid != s.model.menuXid) return
        val item = byId[parent] ?: return
        s.menus.replaceChildren(item, convert(items, xid))
    }

    // ------------------------------------------------------------------ menus

    private fun convert(entries: List<MenuEntry>, xid: Long): List<MItem> {
        val out = ArrayList<MItem>()
        for (e in entries) {
            if (!e.visible) continue
            if (e.separator) { if (out.isNotEmpty() && !out.last().separator) out += MItem.sep(); continue }
            if (e.label.isEmpty() && !e.submenu) continue
            val item = MItem(
                label = e.label, shortcut = e.shortcut, enabled = e.enabled,
                checked = e.toggle.isNotEmpty() && e.state == 1,
                children = if (e.submenu) convert(e.children, xid) else null,
                onOpen = if (e.submenu) ({ s.host.agent?.cmd("menu_open", "xid" to xid, "item" to e.id) }) else null,
                key = e.id,
                action = { s.host.agent?.cmd("menu_click", "xid" to xid, "item" to e.id) },
            )
            byId[e.id] = item
            out += item
        }
        while (out.isNotEmpty() && out.last().separator) out.removeAt(out.size - 1)
        return out
    }

    private fun systemMenu(): List<MItem> = listOf(
        MItem("About This Desktop") { s.showToast(s.host.about()) },
        MItem.sep(),
        MItem("System Settings…") { s.launch("xfce-settings-manager.desktop") },
        MItem("Mission Control", "⌃↑") { s.switcher.open() },
        MItem("Spotlight Search", "⌘Space") { s.spotlight.open() },
        MItem("Apps") { s.launchpad.open() },
        MItem.sep(),
        MItem("Force Quit ${s.model.appName.ifEmpty { "App" }}", enabled = s.model.activeWindow != null) {
            s.model.activeWindow?.let { w -> s.host.agent?.cmd("quit", "app" to w.app); if (w.app.isEmpty()) s.windowCmd("close", w.xid) }
        },
        MItem.sep(),
        MItem("Leave Desktop") { s.host.leaveDesktop() },
        MItem("Restart Desktop…") { s.host.restartDesktop() },
        MItem("Shut Down Ubuntu…") { s.host.shutDown() },
    )

    private fun appMenu(): List<MItem> {
        val w = s.model.activeWindow
        val name = s.model.appName.ifEmpty { "Desktop" }
        if (w == null) return listOf(
            MItem("New File Manager Window") { s.launch("thunar.desktop") },
            MItem("Apps") { s.launchpad.open() },
            MItem.sep(),
            MItem("Change Wallpaper…") { s.launch("xfce-backdrop-settings.desktop") },
        )
        val app = w.app
        return listOfNotNull(
            if (app.isNotEmpty()) MItem("New $name Window", "⌘N") { s.launch(app) } else null,
            MItem.sep(),
            MItem("Hide $name", "⌘H") { s.model.windowsOf(app.ifEmpty { "\u0000" }).ifEmpty { listOf(w) }.forEach { s.windowCmd("minimize", it.xid) } },
            MItem.sep(),
            MItem("Quit $name", "⌘Q") { if (app.isNotEmpty()) s.host.agent?.cmd("quit", "app" to app) else s.windowCmd("close", w.xid) },
        )
    }

    private fun windowMenu(): List<MItem> {
        val w = s.model.activeWindow
        val on = w != null
        val items = arrayListOf(
            MItem("Minimize", "⌘M", enabled = on) { s.windowCmd("minimize") },
            MItem(if (w?.maximized == true) "Restore Size" else "Zoom", enabled = on) { s.windowCmd("maximize") },
            MItem.sep(),
            MItem("Fill", "⌃⌥F", enabled = on) { s.windowCmd("tile", extra = arrayOf("how" to "fill")) },
            MItem("Left Half", "⌃⌥←", enabled = on) { s.windowCmd("tile", extra = arrayOf("how" to "left")) },
            MItem("Right Half", "⌃⌥→", enabled = on) { s.windowCmd("tile", extra = arrayOf("how" to "right")) },
            MItem("Center", enabled = on) { s.windowCmd("tile", extra = arrayOf("how" to "center")) },
            MItem.sep(),
            MItem("Close Window", "⌘W", enabled = on) { s.windowCmd("close") },
            MItem.sep(),
            MItem("Mission Control") { s.switcher.open() },
        )
        val all = s.model.windows.sortedByDescending { it.z }
        if (all.isNotEmpty()) {
            items += MItem.sep()
            for (x in all.take(10)) items += MItem(x.title.ifEmpty { s.appName(x.app) }, checked = x.active,
                icon = s.iconFor(x.app)) { s.activateWindow(x.xid) }
        }
        return items
    }

    private fun rebuildTitles() {
        byId.clear()
        val na = s.nativeApp
        if (na != null && na.focused) {
            titles = listOf(Title("", false, true) { systemMenu() }) +
                na.menus().mapIndexed { i, (label, build) -> Title(label, i == 0, false, build) }
            s.invalidate()
            return
        }
        val xid = s.model.menuXid
        val app = s.model.menu.filter { it.visible && !it.separator && it.label.isNotEmpty() }
        val list = arrayListOf(
            Title("", false, true) { systemMenu() },
            Title(s.model.appName.ifEmpty { "Desktop" }, true, false) { appMenu() },
        )
        for (m in app) {
            list += Title(m.label, false, false) {
                val kids = convert(m.children, xid)
                if (kids.isEmpty()) {
                    s.host.agent?.cmd("menu_open", "xid" to xid, "item" to m.id)
                    listOf(MItem("Loading…", enabled = false))
                } else kids
            }
        }
        if (app.none { it.label.equals("Window", true) }) list += Title("Window", false, false) { windowMenu() }
        if (app.none { it.label.equals("Help", true) } && app.isEmpty()) list += Title("Help", false, false) {
            listOf(MItem("Touch Gestures") { s.showToast(TOUCH_HELP) },
                MItem("Keyboard Shortcuts") { s.showToast(KEY_HELP) })
        }
        titles = list
        s.invalidate()
    }

    private fun openTitle(i: Int) {
        val t = titles.getOrNull(i) ?: return
        openIndex = i
        val items = t.build()
        if (t.label == "Window" || t.isOrb || t.bold) Unit
        s.closeAll(except = s.menus)
        s.menus.open(items, t.rect, owner = TitleKey(i))
        s.menus.onClosed = { openIndex = -1; s.invalidate() }
        s.haptic()
    }

    // ------------------------------------------------------------------ input

    override fun hit(x: Float, y: Float) = y <= s.menuBarHeight

    private fun titleAt(x: Float, y: Float): Int = if (y > s.menuBarHeight + 4f * dp) -1 else titles.indexOfFirst {
        x >= it.rect.left - 2f * dp && x <= it.rect.right + 2f * dp
    }

    private fun statusAt(x: Float, y: Float): Status? =
        if (y > s.menuBarHeight) null else statusRects.entries.firstOrNull { x >= it.value.left && x <= it.value.right }?.key

    override fun touch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; movedIntoMenu = false; openedOnDown = false
                val st = statusAt(e.x, e.y)
                if (st != null) { pressedStatus = st; press.snap(0f); press.to(1f, 120); downIndex = -1; return true }
                val i = titleAt(e.x, e.y)
                downIndex = i
                if (i < 0) return true
                if (s.menus.isOpen && openIndex == i) { s.menus.dismiss(); return true }
                openTitle(i); openedOnDown = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressedStatus != null) return true
                val i = titleAt(e.x, e.y)
                if (i >= 0 && i != openIndex && s.menus.isOpen) openTitle(i)
                else if (e.y > s.menuBarHeight && s.menus.isOpen) { movedIntoMenu = true; s.menus.track(e.x, e.y) }
            }
            MotionEvent.ACTION_UP -> {
                pressedStatus?.let { st ->
                    pressedStatus = null; press.to(0f, 200)
                    if (statusAt(e.x, e.y) == st) statusTap(st)
                    return true
                }
                if (movedIntoMenu && s.menus.isOpen) s.menus.release(e.x, e.y)
            }
            MotionEvent.ACTION_CANCEL -> { pressedStatus = null; press.to(0f, 150) }
        }
        return true
    }

    private fun statusTap(st: Status) {
        s.haptic()
        when (st) {
            Status.KEYBOARD -> s.host.toggleKeyboard()
            Status.WIFI, Status.BATTERY, Status.CONTROL -> s.controlCenter.toggle()
            Status.SEARCH -> s.spotlight.open()
            Status.CLOCK -> s.notificationCenter.toggle()
        }
    }

    // ------------------------------------------------------------------ drawing

    override fun draw(c: Canvas, now: Long): Boolean {
        var anim = false
        val w = s.width.toFloat()
        val h = s.menuBarHeight
        val g = s.glass
        val theme = s.theme
        // background: transparent when clear, glass when tinted
        bg.to(if (theme.level > 0.55f || s.anyModal && s.launchpad.visible) 1f else 0f, 300, Ease.smooth, now)
        if (bg.step(now)) anim = true
        val lightBackdrop = s.backdrop.topLuminance > 0.58f
        val onGlass = bg.value > 0.5f
        val fg = when {
            onGlass -> theme.primaryText()
            lightBackdrop -> 0xFF1D1D1F.toInt()
            else -> 0xFFFFFFFF.toInt()
        }
        if (bg.value > 0.01f) g.draw(c, RectF(0f, 0f, w, h), 0f, GlassPainter.Kind.BAR, alpha = bg.value, shadow = false)
        else if (!lightBackdrop) {
            fill.shader = LinearGradient(0f, 0f, 0f, h * 1.4f, 0x2A000000, 0, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, h * 1.4f, fill); fill.shader = null
        }
        val shadow = !onGlass && !lightBackdrop

        // left: titles
        val tp = g.text(13.5f, Fonts.regular, fg)
        val bp = g.text(13.5f, Fonts.bold, fg)
        if (shadow) { tp.setShadowLayer(3f * dp, 0f, 0.5f * dp, 0x55000000); bp.setShadowLayer(3f * dp, 0f, 0.5f * dp, 0x55000000) }
        var x = 8f * dp
        val baseline = h * 0.5f + 4.8f * dp
        val rightReserve = 330f * dp
        for ((i, t) in titles.withIndex()) {
            val tw = if (t.isOrb) 18f * dp else (if (t.bold) bp else tp).measureText(t.label)
            val padX = 9f * dp
            if (x + tw + padX * 2 > w - rightReserve && i > 1) { t.rect.setEmpty(); continue }
            t.rect.set(x, 3f * dp, x + tw + padX * 2, h - 3f * dp)
            if (i == openIndex) g.draw(c, t.rect, t.rect.height() / 2, GlassPainter.Kind.CONTROL, alpha = 1f, highlight = 0.4f, shadow = false)
            if (t.isOrb) Glyphs.orb(c, t.rect.centerX(), h / 2, 17f * dp, fg)
            else c.drawText(t.label, x + padX, baseline, if (t.bold) bp else tp)
            x = t.rect.right
        }

        // right: status items, laid out right to left
        statusRects.clear()
        var rx = w - 10f * dp
        val now2 = Date()
        val clock = clockFmt.format(now2) + "  " + timeFmt.format(now2)
        val cw = tp.measureText(clock) + 14f * dp
        statusRects[Status.CLOCK] = RectF(rx - cw, 3f * dp, rx, h - 3f * dp); rx -= cw
        val iconW = 30f * dp
        statusRects[Status.CONTROL] = RectF(rx - iconW, 3f * dp, rx, h - 3f * dp); rx -= iconW
        statusRects[Status.SEARCH] = RectF(rx - iconW, 3f * dp, rx, h - 3f * dp); rx -= iconW
        val bat = s.host.battery()
        val pct = "${(bat.level * 100).roundToInt()}%"
        val pctW = if (bat.present) tp.measureText(pct) + 4f * dp else 0f
        if (bat.present) { statusRects[Status.BATTERY] = RectF(rx - iconW - pctW, 3f * dp, rx, h - 3f * dp); rx -= iconW + pctW }
        statusRects[Status.WIFI] = RectF(rx - iconW, 3f * dp, rx, h - 3f * dp); rx -= iconW
        statusRects[Status.KEYBOARD] = RectF(rx - iconW, 3f * dp, rx, h - 3f * dp)

        val pressedAlpha = if (press.step(now)) { anim = true; press.value } else press.value
        for ((st, r) in statusRects) {
            val active = (st == Status.CONTROL && s.controlCenter.visible) || (st == Status.CLOCK && s.notificationCenter.visible) ||
                (st == Status.KEYBOARD && s.host.keyboardVisible) || (st == Status.SEARCH && s.spotlight.visible)
            val hl = if (st == pressedStatus) pressedAlpha else 0f
            if (active || hl > 0.01f) g.draw(c, r, r.height() / 2, GlassPainter.Kind.CONTROL, alpha = if (active) 1f else hl, highlight = 0.4f, shadow = false)
            val cx = r.centerX(); val cy = h / 2
            val isz = 17f * dp
            if (shadow && st != Status.CLOCK) {
                // soft dark halo behind white symbols on bright patches
                fill.color = 0x22000000; c.drawCircle(cx, cy, isz * 0.62f, fill)
            }
            when (st) {
                Status.CLOCK -> c.drawText(clock, r.left + 7f * dp, baseline, tp)
                Status.CONTROL -> Glyphs.controlCenter(c, cx, cy, isz, fg)
                Status.SEARCH -> Glyphs.search(c, cx, cy, isz, fg)
                Status.KEYBOARD -> Glyphs.keyboard(c, cx, cy, isz, fg)
                Status.WIFI -> {
                    val n = s.host.network()
                    when {
                        !n.connected -> Glyphs.noNetwork(c, cx, cy, isz, fg)
                        n.wifi -> Glyphs.wifi(c, cx, cy + 1f * dp, isz, fg, n.bars.coerceIn(1, 3))
                        else -> Glyphs.cellular(c, cx, cy, isz, fg)
                    }
                }
                Status.BATTERY -> {
                    c.drawText(pct, r.left + 2f * dp, baseline, tp)
                    Glyphs.battery(c, r.right - iconW / 2, cy, isz * 1.05f, fg, bat.level, bat.charging, theme.red)
                }
            }
        }
        // repaint when the minute changes
        val t = System.currentTimeMillis()
        if (t >= nextTick) {
            nextTick = (t / 60000 + 1) * 60000
            s.postDelayed({ s.invalidate() }, nextTick - t + 50)
        }
        return anim
    }

    companion object {
        const val TOUCH_HELP = "Tap = click · double tap = double click · long press = right click · " +
            "drag a title bar to move a window · drag elsewhere to scroll · tap then drag to select or drag files · " +
            "pinch = zoom · three-finger swipe up = Mission Control"
        const val KEY_HELP = "⌘Space Spotlight · ⌘Tab switch apps (in Linux: Alt+Tab) · ⌃⌥←/→ tile windows · " +
            "the keyboard key in the menu bar opens the built-in keyboard"
    }
}
