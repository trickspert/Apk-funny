package io.github.trickspert.ubuntudesk.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import io.github.trickspert.ubuntudesk.ui.Clock
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Fonts
import io.github.trickspert.ubuntudesk.ui.GlassPainter
import io.github.trickspert.ubuntudesk.ui.Glyphs
import io.github.trickspert.ubuntudesk.ui.Spring
import io.github.trickspert.ubuntudesk.ui.Tween
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * The Dock: a Liquid Glass slab with app icons. Touch or hover magnifies the icons around the
 * finger (spring-smoothed), a launch makes the icon bounce until its window appears, running apps
 * get a dot, a long press opens the icon's menu. Ends with Downloads and the Trash, like a Mac.
 */
class DockLayer(s: ShellView) : Layer(s) {
    sealed class Kind {
        data class App(val id: String) : Kind()
        object Apps : Kind()
        data class Folder(val uri: String, val icon: String, val name: String) : Kind()
        object Trash : Kind()
        object Divider : Kind()
    }

    inner class Item(val kind: Kind, val pinned: Boolean) {
        val scale = Spring(1f, 520f, 0.8f)
        val bounce = Spring(0f, 300f, 0.42f)
        val appear = Tween(0f).apply { to(1f, 360, Ease.emphasized) }
        var bounceUntil = 0L
        var lastBounce = 0L
        val rect = RectF()
        val id get() = (kind as? Kind.App)?.id
    }

    private val dp = s.dp
    private val iconBase get() = (if (s.width > 0 && s.width / dp < 700f) 46f else 52f) * dp
    private val padX = 10f * dp
    private val padY = 8f * dp
    private val gap = 7f * dp
    private val bottomGap = 7f * dp
    private var items = ArrayList<Item>()
    private var fingerX = -1f
    private val magnify = Tween(0f)
    private val hide = Tween(0f)
    private var pressed: Item? = null
    private var downX = 0f; private var downY = 0f; private var downAt = 0L
    private var longFired = false
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val slab = RectF()
    private var tipItem: Item? = null
    private val tip = Tween(0f)
    private val launching = HashMap<String, Long>()

    override val visible get() = true

    val reserveHeight get() = iconBase + padY * 2 + bottomGap * 2

    private val defaultPins = listOf("thunar.desktop", "@apps", "@browser", "xfce4-terminal.desktop", "org.xfce.mousepad.desktop",
        "org.xfce.ristretto.desktop", "galculator.desktop", "xfce4-taskmanager.desktop", "xfce-settings-manager.desktop")

    private val longPress = Runnable {
        val p = pressed ?: return@Runnable
        if (abs(fingerX - downX) > 24f * dp) return@Runnable
        longFired = true
        s.haptic(HapticFeedbackConstants.LONG_PRESS)
        openMenu(p)
    }

    // ------------------------------------------------------------------ model

    private fun pins(): List<String> = s.host.savedDock() ?: defaultPins

    fun rebuild() {
        val old = items.associateBy { it.kind }
        val out = ArrayList<Item>()
        fun add(k: Kind, pinned: Boolean) { out += old[k]?.let { o -> Item(k, pinned).also { copyAnim(o, it) } } ?: Item(k, pinned) }
        val pinnedIds = HashSet<String>()
        for (p in pins()) {
            when (p) {
                "@apps" -> add(Kind.Apps, true)
                "@browser" -> (s.nativeApp?.id ?: s.model.browser.takeIf { it.isNotEmpty() })?.let { if (pinnedIds.add(it)) add(Kind.App(it), true) }
                else -> if ((s.model.appsById.containsKey(p) || s.model.apps.isEmpty()) && pinnedIds.add(p)) add(Kind.App(p), true)
            }
        }
        val running = (s.model.windows.map { it.app } + listOfNotNull(s.nativeApp?.takeIf { it.isOpen }?.id))
            .filter { it.isNotEmpty() && it !in pinnedIds }.distinct()
        if (running.isNotEmpty()) {
            add(Kind.Divider, false)
            for (r in running) add(Kind.App(r), false)
        }
        add(Kind.Divider, false)
        add(Kind.Folder("file:///home/user/Downloads", "folder-download", "Downloads"), true)
        add(Kind.Trash, true)
        // merge identical consecutive dividers
        items = ArrayList(out.filterIndexed { i, it -> !(it.kind == Kind.Divider && out.getOrNull(i - 1)?.kind == Kind.Divider) })
        s.invalidate()
    }

    private fun copyAnim(from: Item, to: Item) {
        to.scale.snap(from.scale.value); to.appear.snap(1f)
        to.bounce.snap(from.bounce.value); to.bounceUntil = from.bounceUntil
    }

    fun windowsChanged() {
        val running = (s.model.windows.map { it.app } + listOfNotNull(s.nativeApp?.takeIf { it.isOpen }?.id)).filter { it.isNotEmpty() }.toSet()
        val shown = items.mapNotNull { it.id }.toSet()
        if (running.any { it !in shown } || items.any { !it.pinned && it.id != null && it.id !in running }) rebuild()
    }

    /** A window of a launching app appeared: stop its bounce. */
    fun landed(apps: Set<String>) {
        for (a in apps) if (launching.remove(a) != null) items.firstOrNull { it.id == a }?.bounceUntil = 0L
    }

    fun bounce(appId: String) {
        launching[appId] = Clock.now()
        items.firstOrNull { it.id == appId }?.let { it.bounceUntil = Clock.now() + 2600; it.lastBounce = 0L }
        s.invalidate()
    }

    private fun activate(it: Item) {
        when (val k = it.kind) {
            is Kind.App -> s.activateApp(k.id)
            Kind.Apps -> s.launchpad.toggle()
            is Kind.Folder -> { s.openUri(k.uri); it.bounceUntil = Clock.now() + 900; it.lastBounce = 0L }
            Kind.Trash -> { s.openUri("trash:///"); it.bounceUntil = Clock.now() + 900; it.lastBounce = 0L }
            Kind.Divider -> {}
        }
    }

    private fun nameOf(it: Item): String = when (val k = it.kind) {
        is Kind.App -> s.appName(k.id)
        Kind.Apps -> "Apps"
        is Kind.Folder -> k.name
        Kind.Trash -> "Trash"
        Kind.Divider -> ""
    }

    private fun openMenu(it: Item) {
        val anchor = RectF(it.rect)
        val list = ArrayList<MItem>()
        when (val k = it.kind) {
            is Kind.App -> if (k.id == s.nativeApp?.id) {
                val n = s.nativeApp!!
                list += MItem.header(n.name)
                list += n.dockMenu()
                list += MItem.sep()
                val pinned = isPinned(k.id)
                list += MItem(if (pinned) "Remove from Dock" else "Keep in Dock") { togglePin(k.id, !pinned) }
                if (n.isOpen) { list += MItem("Hide") { n.hide() }; list += MItem("Quit") { n.quit() } }
            } else {
                val wins = s.model.windowsOf(k.id)
                list += MItem.header(s.appName(k.id))
                for (w in wins) list += MItem(w.title.ifEmpty { s.appName(k.id) }, checked = w.active) { s.activateWindow(w.xid) }
                if (wins.isNotEmpty()) list += MItem.sep()
                list += MItem("New Window") { s.launch(k.id) }
                list += MItem.sep()
                val pinned = isPinned(k.id)
                list += MItem(if (pinned) "Remove from Dock" else "Keep in Dock") { togglePin(k.id, !pinned) }
                if (wins.isNotEmpty()) {
                    list += MItem("Hide") { wins.forEach { w -> s.windowCmd("minimize", w.xid) } }
                    list += MItem("Quit") { s.host.agent?.cmd("quit", "app" to k.id) }
                }
            }
            Kind.Apps -> { list += MItem("Open Apps") { s.launchpad.open() }; list += MItem("Spotlight Search") { s.spotlight.open() } }
            is Kind.Folder -> { list += MItem("Open ${k.name}") { s.openUri(k.uri) } }
            Kind.Trash -> { list += MItem("Open Trash") { s.openUri("trash:///") }; list += MItem("Empty Trash…") {
                s.host.agent?.cmd("launch", "cmd_line" to "gio trash --empty"); s.showToast("Trash emptied") } }
            Kind.Divider -> return
        }
        s.closeAll(except = s.dockMenu)
        s.dockMenu.open(list, anchor, above = true, owner = this)
    }

    private fun isBrowser(id: String) = id == (s.nativeApp?.id ?: s.model.browser)

    fun isPinned(id: String) = pins().contains(id) || (isBrowser(id) && pins().contains("@browser"))

    /** Where an app's icon sits (for window open/minimize animations). */
    fun iconRect(id: String): RectF? = items.firstOrNull { it.id == id }?.rect?.takeIf { !it.isEmpty }?.let { RectF(it) }

    /** The built-in app opened or closed: show or drop its running icon. */
    fun nativeChanged() { rebuild() }

    fun setPinned(id: String, pin: Boolean) = togglePin(id, pin)

    private fun togglePin(id: String, pin: Boolean) {
        val cur = pins().toMutableList()
        val key = if (isBrowser(id) && cur.contains("@browser")) "@browser" else id
        if (pin) { if (!cur.contains(key)) cur.add(cur.size, key) } else cur.remove(key)
        s.host.persistDock(cur)
        rebuild()
    }

    // ------------------------------------------------------------------ layout & input

    private fun bitmapFor(it: Item): Bitmap? = when (val k = it.kind) {
        is Kind.App -> s.iconFor(k.id)
        is Kind.Folder -> s.namedIcon(k.icon)
        Kind.Trash -> s.namedIcon("user-trash")
        else -> null
    }

    private fun widthOf(it: Item) = if (it.kind == Kind.Divider) 12f * dp else iconBase * it.scale.value

    private fun layout() {
        val h = iconBase + padY * 2
        var total = padX * 2
        val visibleItems = items
        for ((i, it) in visibleItems.withIndex()) { total += widthOf(it); if (i > 0) total += gap }
        val baseTotal = padX * 2 + visibleItems.sumOf { (if (it.kind == Kind.Divider) 12f * dp else iconBase).toDouble() }.toFloat() + gap * (visibleItems.size - 1)
        val cx = s.width / 2f
        // auto-hide, or the keyboard sliding up over it
        val hideOff = max(hide.value * (h + bottomGap * 2), min(h + bottomGap * 2, s.keyboard.heightPx))
        val bottom = s.height - bottomGap + hideOff
        slab.set(cx - baseTotal / 2, bottom - h, cx + baseTotal / 2, bottom)
        var x = cx - total / 2 + padX
        for ((i, it) in visibleItems.withIndex()) {
            if (i > 0) x += gap
            val w = widthOf(it)
            it.rect.set(x, bottom - padY - w, x + w, bottom - padY)
            x += w
        }
    }

    override fun hit(x: Float, y: Float): Boolean {
        if (s.host.dockAutoHide && hide.value > 0.5f) return y > s.height - 14f * dp && abs(x - s.width / 2f) < s.width * 0.3f
        return y >= slab.top - 6f * dp && x >= slab.left - 12f * dp && x <= slab.right + 12f * dp
    }

    private fun itemAt(x: Float): Item? = items.firstOrNull { it.kind != Kind.Divider && x >= it.rect.left - gap / 2 && x <= it.rect.right + gap / 2 }

    override fun touch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (s.host.dockAutoHide && hide.value > 0.5f) { hide.to(0f, 320, Ease.emphasized); s.invalidate(); pressed = null; return true }
                downX = e.x; downY = e.y; downAt = Clock.now(); longFired = false
                fingerX = e.x
                magnify.to(1f, 160)
                pressed = itemAt(e.x)
                tipItem = pressed; tip.to(1f, 160)
                s.postDelayed(longPress, 480)
            }
            MotionEvent.ACTION_MOVE -> {
                fingerX = e.x
                val it = itemAt(e.x)
                if (it !== pressed) {
                    pressed = it; tipItem = it
                    if (it != null) s.haptic()
                    s.removeCallbacks(longPress)
                    if (!longFired) s.postDelayed(longPress, 480)
                }
            }
            MotionEvent.ACTION_UP -> {
                s.removeCallbacks(longPress)
                val it = pressed
                if (!longFired && it != null && e.y > slab.top - 80f * dp) {
                    s.haptic(HapticFeedbackConstants.VIRTUAL_KEY)
                    activate(it)
                }
                end()
            }
            MotionEvent.ACTION_CANCEL -> { s.removeCallbacks(longPress); end() }
        }
        s.invalidate()
        return true
    }

    private fun end() {
        pressed = null; magnify.to(0f, 260, Ease.smooth); tip.to(0f, 160)
    }

    /** Mouse hover over the dock (physical mouse): magnify like a Mac. */
    fun hover(x: Float, y: Float, inside: Boolean) {
        if (inside) { fingerX = x; magnify.to(1f, 140); tipItem = itemAt(x); tip.to(1f, 140) }
        else { magnify.to(0f, 220); tip.to(0f, 120) }
        s.invalidate()
    }

    fun autoHideChanged() { hide.to(if (s.host.dockAutoHide) 1f else 0f, 320, Ease.emphasized); s.invalidate() }

    // ------------------------------------------------------------------ drawing

    override fun draw(c: Canvas, now: Long): Boolean {
        if (s.width == 0) return false
        var anim = false
        if (magnify.step(now)) anim = true
        if (tip.step(now)) anim = true
        if (hide.step(now)) anim = true
        if (s.host.dockAutoHide && pressed == null && !s.dockMenu.isOpen && hide.target == 0f && magnify.value == 0f &&
            s.model.windows.any { it.maximized && !it.minimized }) {
            s.postDelayed({ if (pressed == null) { hide.to(1f, 420, Ease.emphasized); s.invalidate() } }, 1800)
        }
        // magnification: cosine falloff around the finger, up to +55%
        val reach = iconBase * 2.6f
        for (it in items) {
            val target = if (magnify.value > 0f && it.kind != Kind.Divider) {
                val cx = it.rect.centerX().takeIf { w -> w != 0f } ?: 0f
                val d = abs(fingerX - cx)
                if (d < reach) 1f + 0.55f * magnify.value * ((cos(d / reach * PI) + 1) / 2).toFloat() else 1f
            } else 1f
            it.scale.target = target
            if (it.scale.step(now)) anim = true
            if (it.appear.step(now)) anim = true
            // launch bounce: a hop every 650 ms until the window shows
            if (it.bounceUntil > now) {
                if (now - it.lastBounce > 650) { it.lastBounce = now; it.bounce.velocity = -9f; it.bounce.wake(now) }
                anim = true
            }
            if (it.bounce.step(now)) anim = true
        }
        layout()
        if (hide.value >= 0.999f) return anim

        s.glass.draw(c, slab, min(24f * dp, slab.height() / 2), GlassPainter.Kind.PANEL)

        for (it in items) {
            val r = it.rect
            if (it.kind == Kind.Divider) {
                fill.color = s.theme.separator(); fill.alpha = 90
                c.drawRect(r.centerX() - 0.5f * dp, slab.top + 12f * dp, r.centerX() + 0.5f * dp, slab.bottom - 12f * dp, fill)
                continue
            }
            val a = it.appear.value
            val hop = it.bounce.value * iconBase * 0.55f
            c.save()
            c.translate(0f, hop)
            val sc = 0.6f + 0.4f * a
            c.scale(sc, sc, r.centerX(), r.bottom)
            val pressedNow = it === pressed && magnify.value > 0f
            iconPaint.alpha = (255 * a).toInt()
            val bmp = bitmapFor(it)
            if (it.kind == Kind.Apps) drawAppsIcon(c, r)
            else if (bmp != null) c.drawBitmap(bmp, null, r, iconPaint)
            else {
                s.glass.draw(c, r, r.width() * 0.23f, GlassPainter.Kind.CONTROL)
                Glyphs.folder(c, r.centerX(), r.centerY(), r.width() * 0.5f, s.theme.primaryText())
            }
            if (pressedNow) { fill.color = 0x33000000; c.drawRoundRect(r, r.width() * 0.22f, r.width() * 0.22f, fill) }
            c.restore()
            // running indicator
            val id = it.id
            if (id != null && s.isRunning(id)) {
                fill.color = if (s.theme.dark || s.backdrop.topLuminance < 0.5f) 0xE6FFFFFF.toInt() else 0xCC1D1D1F.toInt()
                c.drawCircle(r.centerX(), slab.bottom - 3.5f * dp, 2.2f * dp, fill)
            }
        }

        // name bubble above the icon under the finger
        val ti = tipItem
        if (ti != null && tip.value > 0.01f && (magnify.value > 0.5f || tip.target == 0f)) {
            val name = nameOf(ti)
            val p = s.glass.text(13f, Fonts.medium)
            val tw = p.measureText(name) + 22f * dp
            val bx = (ti.rect.centerX() - tw / 2).coerceIn(6f * dp, s.width - tw - 6f * dp)
            val by = ti.rect.top - 40f * dp - 6f * dp * (1f - tip.value)
            val br = RectF(bx, by, bx + tw, by + 28f * dp)
            s.glass.draw(c, br, 14f * dp, GlassPainter.Kind.BUBBLE, alpha = tip.value)
            p.alpha = (255 * tip.value).toInt()
            c.drawText(name, bx + 11f * dp, by + 19f * dp, p)
        }
        return anim
    }

    private fun drawAppsIcon(c: Canvas, r: RectF) {
        val rad = r.width() * 0.23f
        s.glass.draw(c, r, rad, GlassPainter.Kind.CONTROL, highlight = 0.3f)
        val cols = intArrayOf(0xFFFF6B6B.toInt(), 0xFFFFC542.toInt(), 0xFF4CD964.toInt(), 0xFF5AC8FA.toInt(), 0xFF007AFF.toInt(),
            0xFFAF52DE.toInt(), 0xFFFF9500.toInt(), 0xFF34C759.toInt(), 0xFFFF2D55.toInt())
        val g = r.width() * 0.22f; val d = r.width() * 0.17f
        var k = 0
        for (j in -1..1) for (i in -1..1) {
            fill.color = cols[k++]
            c.drawRoundRect(r.centerX() + i * g - d / 2, r.centerY() + j * g - d / 2, r.centerX() + i * g + d / 2, r.centerY() + j * g + d / 2, d * 0.32f, d * 0.32f, fill)
        }
    }

    /** Top of the dock on screen (for placing toasts above it). */
    val top get() = if (hide.value > 0.5f) s.height.toFloat() else slab.top

    @Suppress("unused") private fun maxScale() = max(1f, items.maxOfOrNull { it.scale.value } ?: 1f)
}
