package io.github.trickspert.ubuntudesk.shell

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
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
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Ranking used by Spotlight and Apps search (pure). */
object Search {
    /** 0 = no match, higher is better. */
    fun score(name: String, extra: List<String>, q: String): Int {
        val n = name.lowercase(Locale.ROOT); val k = q.lowercase(Locale.ROOT).trim()
        if (k.isEmpty()) return 0
        return when {
            n == k -> 100
            n.startsWith(k) -> 90
            n.split(' ', '-', '_').any { it.startsWith(k) } -> 75
            initials(n).startsWith(k) && k.length >= 2 -> 65
            n.contains(k) -> 55
            extra.any { it.lowercase(Locale.ROOT).startsWith(k) } -> 40
            extra.any { it.lowercase(Locale.ROOT).contains(k) } && k.length >= 3 -> 25
            subsequence(n, k) && k.length >= 3 -> 15
            else -> 0
        }
    }

    private fun initials(n: String) = n.split(' ', '-', '_').filter { it.isNotEmpty() }.joinToString("") { it.take(1) }

    private fun subsequence(n: String, k: String): Boolean {
        var i = 0
        for (ch in n) if (i < k.length && ch == k[i]) i++
        return i == k.length
    }

    fun rankApps(apps: List<AppEntry>, q: String): List<AppEntry> =
        apps.map { it to score(it.name, it.keywords + it.generic + it.categories.split(';') + it.id.removeSuffix(".desktop"), q) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<AppEntry, Int>> { it.second }.thenBy { it.first.name.length })
            .map { it.first }
}

/** Calculator for Spotlight: + - * / % ^, parentheses, functions, pi/e. Pure. */
object Calc {
    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun eat(c: Char): Boolean { ws(); if (i < s.length && s[i] == c) { i++; return true }; return false }
        fun expr(): Double {
            var v = term()
            while (true) v = when { eat('+') -> v + term(); eat('-') -> v - term(); else -> return v }
        }
        fun term(): Double {
            var v = factor()
            while (true) {
                v = when {
                    eat('*') || eat('×') -> v * factor()
                    eat('/') || eat('÷') -> v / factor()
                    eat('%') -> { ws(); if (i >= s.length || s[i] == ')' || s[i] in "+-*/") v / 100.0 else v % factor() }
                    else -> return v
                }
            }
        }
        fun factor(): Double {
            val b = unary()
            return if (eat('^')) b.pow(factor()) else b
        }
        fun unary(): Double = when { eat('-') -> -unary(); eat('+') -> unary(); else -> atom() }
        fun atom(): Double {
            ws()
            if (eat('(')) { val v = expr(); if (!eat(')')) throw IllegalArgumentException("paren"); return v }
            val st = i
            if (i < s.length && (s[i].isDigit() || s[i] == '.')) {
                while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == '_' )) i++
                if (i < s.length && (s[i] == 'e' || s[i] == 'E') && i + 1 < s.length && (s[i + 1].isDigit() || s[i + 1] == '-' || s[i + 1] == '+')) {
                    i += 2; while (i < s.length && s[i].isDigit()) i++
                }
                return s.substring(st, i).replace("_", "").toDouble()
            }
            while (i < s.length && s[i].isLetter()) i++
            val name = s.substring(st, i).lowercase(Locale.ROOT)
            return when (name) {
                "pi", "π" -> Math.PI
                "e" -> Math.E
                "" -> throw IllegalArgumentException("atom")
                else -> {
                    val a = if (eat('(')) { val v = expr(); if (!eat(')')) throw IllegalArgumentException("paren"); v } else unary()
                    when (name) {
                        "sqrt" -> Math.sqrt(a); "sin" -> Math.sin(a); "cos" -> Math.cos(a); "tan" -> Math.tan(a)
                        "ln" -> Math.log(a); "log" -> Math.log10(a); "abs" -> abs(a); "exp" -> Math.exp(a)
                        "round" -> Math.round(a).toDouble(); "floor" -> Math.floor(a); "ceil" -> Math.ceil(a)
                        else -> throw IllegalArgumentException("fn")
                    }
                }
            }
        }
    }

    /** @return the value, or null when [q] is not a calculation. */
    fun eval(q: String): Double? {
        val t = q.trim().removeSuffix("=").trim().replace(',', '.')
        if (t.isEmpty() || t.none { it.isDigit() } && !t.contains("pi")) return null
        if (t.all { it.isDigit() || it == '.' }) return null          // a bare number is not a sum
        if (!t.any { it in "+-*/×÷%^(" } && !Regex("^[a-z]+\\(").containsMatchIn(t)) return null
        return try {
            val p = P(t)
            val v = p.expr()
            p.ws()
            if (p.i != t.length || v.isNaN() || v.isInfinite()) null else v
        } catch (_: Exception) { null }
    }

    fun format(v: Double): String {
        if (abs(v) >= 1e15 || (abs(v) < 1e-6 && v != 0.0)) return String.format(Locale.ROOT, "%.6g", v)
        val r = (v * 1e10).roundToLong() / 1e10
        return if (r == Math.floor(r)) String.format(Locale.ROOT, "%,d", r.toLong()) else
            String.format(Locale.ROOT, "%,.10f", r).trimEnd('0').trimEnd('.')
    }

    private fun Double.roundToLong() = Math.round(this)
}

/**
 * Spotlight: a floating glass search bar with results grouped like macOS 26 — Top Hit,
 * Applications, Menu Items of the front app, Actions, Files, the calculator and web search.
 */
class SpotlightLayer(s: ShellView) : Layer(s) {
    private class Row(val title: String, val subtitle: String, val icon: Bitmap?, val glyph: Int, val section: String, val run: () -> Unit)

    private val dp = s.dp
    private val t = Tween(0f)
    private val grow = Spring(0f, 340f, 0.86f)
    private var shown = false
    private val query = TextQuery()
    private var rows = listOf<Row>()
    private var files = listOf<Row>()
    private var filesFor = ""
    private var sel = 0
    private var mode = 0          // 0 all, 1 apps, 2 files, 3 actions
    private val bar = RectF()
    private val list = RectF()
    private val rowRects = ArrayList<RectF>()
    private val chipRects = ArrayList<RectF>()
    private var pressed = -1
    private var pressedChip = -1
    private var downY = 0f
    private var scroll = 0f
    private var lastY = 0f
    private var moved = false
    private val bmp = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rowH get() = 44f * dp
    private val chips = listOf("Apps", "Files", "Actions")

    override val modal get() = shown
    override val visible get() = shown || t.value > 0.001f
    override fun wantsText() = shown

    companion object {
        const val G_NONE = 0; const val G_GLOBE = 1; const val G_CALC = 2; const val G_DOC = 3; const val G_FOLDER = 4
        const val G_GEAR = 5; const val G_WINDOWS = 6; const val G_TERMINAL = 7; const val G_SCREENSHOT = 8
        const val G_MOON = 9; const val G_MENU = 10
    }

    fun open(initialMode: Int = 0) {
        if (shown) { dismiss(); return }
        s.closeAll(except = this)
        shown = true
        query.clear(); mode = initialMode; sel = 0; scroll = 0f
        rebuild()
        t.to(1f, 340, Ease.emphasized)
        grow.snap(0f)
        if (!s.host.keyboardVisible && s.host.touchMode && !io.github.trickspert.ubuntudesk.Dex.hasHardwareKeyboard(s.context)) s.host.toggleKeyboard(true)
        s.haptic(HapticFeedbackConstants.CONTEXT_CLICK)
        s.invalidate()
    }

    override fun dismiss() {
        if (!shown) return
        shown = false
        t.to(0f, 200, Ease.accelerate)
        if (s.host.keyboardVisible) s.host.toggleKeyboard(false)
        s.invalidate()
    }

    override fun text(t: String) { query.type(t); sel = 0; scroll = 0f; rebuild() }

    override fun key(code: Int): Boolean {
        when (code) {
            KeyEvent.KEYCODE_DEL -> { if (query.text.isEmpty()) { if (mode != 0) mode = 0 else return true } else query.backspace(); sel = 0; rebuild() }
            KeyEvent.KEYCODE_ESCAPE -> if (query.text.isNotEmpty() || mode != 0) { query.clear(); mode = 0; rebuild() } else dismiss()
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_TAB -> { sel = min(rows.size - 1, sel + 1); ensureVisible() }
            KeyEvent.KEYCODE_DPAD_UP -> { sel = max(0, sel - 1); ensureVisible() }
            KeyEvent.KEYCODE_ENTER -> rows.getOrNull(sel)?.let { runRow(it) }
            else -> return false
        }
        s.invalidate()
        return true
    }

    private fun ensureVisible() {
        val top = sel * rowH + sectionsBefore(sel) * 26f * dp
        val h = list.height() - 12f * dp
        if (top < scroll) scroll = top
        if (top + rowH > scroll + h) scroll = top + rowH - h
    }

    private fun sectionsBefore(i: Int): Int {
        var n = 0; var last = ""
        for (k in 0..min(i, rows.size - 1)) if (rows[k].section != last) { n++; last = rows[k].section }
        return n
    }

    private fun runRow(r: Row) {
        s.haptic(HapticFeedbackConstants.VIRTUAL_KEY)
        dismiss()
        r.run()
    }

    // ------------------------------------------------------------------ results

    private fun actions(): List<Row> {
        val a = ArrayList<Row>()
        fun add(t: String, sub: String, g: Int, run: () -> Unit) { a += Row(t, sub, null, g, "Actions", run) }
        add("Mission Control", "Show all windows", G_WINDOWS) { s.switcher.open() }
        add("Show Desktop", "Hide every window", G_WINDOWS) { s.model.windows.forEach { s.windowCmd("minimize", it.xid) } }
        add("New Terminal Window", "Terminal", G_TERMINAL) { s.host.agent?.cmd("launch", "app" to "xfce4-terminal.desktop") }
        add("Take Screenshot", "Saved to Pictures", G_SCREENSHOT) { s.host.agent?.cmd("launch", "cmd_line" to "xfce4-screenshooter -f -s /home/user/Pictures") ; s.showToast("Screenshot saved to Pictures") }
        add(if (s.theme.dark) "Turn Dark Mode Off" else "Turn Dark Mode On", "Appearance", G_MOON) { s.host.setDark(!s.theme.dark) }
        add("Wi-Fi Settings", "Android settings", G_GLOBE) { s.host.openWifiSettings() }
        add("Open Home Folder", "Files", G_FOLDER) { s.openUri("file:///home/user") }
        add("Open Downloads", "Files", G_FOLDER) { s.openUri("file:///home/user/Downloads") }
        add("System Settings", "Linux settings", G_GEAR) { s.host.agent?.cmd("launch", "app" to "xfce-settings-manager.desktop") }
        add("Fit Desktop to Screen", "Reset zoom", G_WINDOWS) { s.host.resetZoom() }
        add("Restart Desktop", "Restart the Linux session", G_GEAR) { s.host.restartDesktop() }
        return a
    }

    private fun menuRows(q: String): List<Row> {
        val out = ArrayList<Row>()
        val xid = s.model.menuXid
        val app = s.model.appName
        fun walk(es: List<MenuEntry>, path: String) {
            for (e in es) {
                if (!e.visible || e.separator || e.label.isEmpty()) continue
                val label = e.label.replace("_", "")
                if (e.children.isNotEmpty()) walk(e.children, if (path.isEmpty()) label else "$path › $label")
                else if (e.enabled && Search.score(label, emptyList(), q) >= 55) {
                    out += Row(label, if (path.isEmpty()) app else "$app › $path", null, G_MENU, "Menu Items") {
                        s.host.agent?.cmd("menu_click", "xid" to xid, "item" to e.id)
                    }
                }
            }
        }
        walk(s.model.menu, "")
        return out.take(5)
    }

    private fun rebuild() {
        val q = query.text.trim()
        val out = ArrayList<Row>()
        fun appRow(a: AppEntry, sec: String) = Row(a.name, if (s.model.isRunning(a.id)) "Open" else a.generic.ifEmpty { "Application" }, a.icon, G_NONE, sec) { s.activateApp(a.id) }
        if (q.isEmpty()) {
            when (mode) {
                1 -> s.model.apps.sortedBy { it.name.lowercase() }.forEach { out += appRow(it, "Applications") }
                3 -> out += actions()
                2 -> out += files
                else -> {
                    // suggestions: running apps, then the dock's favourites
                    val running = s.model.windows.map { it.app }.distinct().mapNotNull { s.model.appsById[it] }
                    running.forEach { out += appRow(it, "Open Apps") }
                    val more = listOf("thunar.desktop", s.model.browser, "xfce4-terminal.desktop", "org.xfce.mousepad.desktop")
                        .mapNotNull { s.model.appsById[it] }.filter { it !in running }
                    more.forEach { out += appRow(it, "Suggestions") }
                }
            }
        } else {
            Calc.eval(q)?.let { v ->
                val res = Calc.format(v)
                out += Row(res, "$q =", null, G_CALC, "Calculator") { s.showToast("= $res") }
            }
            if (mode == 0 || mode == 1) {
                val apps = Search.rankApps(s.model.apps, q)
                apps.take(if (mode == 1) 30 else 6).forEachIndexed { i, a -> out += appRow(a, if (i == 0 && mode == 0) "Top Hit" else "Applications") }
            }
            if (mode == 0 || mode == 3) {
                out += actions().filter { Search.score(it.title, listOf(it.subtitle), q) >= 40 }.take(if (mode == 3) 20 else 3)
            }
            if (mode == 0) out += menuRows(q)
            if ((mode == 0 || mode == 2) && filesFor == q) out += files.take(if (mode == 2) 30 else 5)
            if (mode == 0 && filesFor != q && q.length >= 2) requestFiles(q)
            if (mode == 2 && filesFor != q) requestFiles(q)
            if (mode == 0) {
                val looksLikeUrl = !q.contains(' ') && q.contains('.') && !q.endsWith('.')
                if (looksLikeUrl) out += Row(q, "Open website", null, G_GLOBE, "Web") { s.openUri(if (q.contains("://")) q else "https://$q") }
                out += Row("Search the web for “$q”", "Web search", null, G_GLOBE, "Web") {
                    s.openUri("https://duckduckgo.com/?q=" + URLEncoder.encode(q, "UTF-8"))
                }
            }
        }
        rows = out
        sel = sel.coerceIn(0, max(0, rows.size - 1))
        grow.target = if (rows.isEmpty()) 0f else 1f
        s.invalidate()
    }

    private fun requestFiles(q: String) {
        val a = s.host.agent ?: return
        a.searchFiles(q) { list ->
            if (query.text.trim() != q) return@searchFiles
            files = list.map { (path, name, icon) ->
                Row(name, path.replace("/home/user", "~"), icon, if (icon == null) G_DOC else G_NONE, "Files") { s.openUri(path) }
            }
            filesFor = q
            rebuild()
        }
    }

    // ------------------------------------------------------------------ input

    override fun touch(e: MotionEvent): Boolean {
        if (!shown) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val inside = bar.contains(e.x, e.y) || (grow.value > 0.1f && list.contains(e.x, e.y))
                if (!inside) return false
                downY = e.y; lastY = e.y; moved = false
                pressedChip = chipRects.indexOfFirst { it.contains(e.x, e.y) }
                pressed = if (pressedChip >= 0) -1 else rowRects.indexOfFirst { it.contains(e.x, e.y) }
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(e.y - downY) > 8f * dp) { moved = true; pressed = -1 }
                if (moved) { scroll = (scroll - (e.y - lastY)).coerceIn(0f, maxScroll()); lastY = e.y }
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    when {
                        pressedChip >= 0 -> { mode = if (mode == pressedChip + 1) 0 else pressedChip + 1; sel = 0; scroll = 0f; if (mode == 2 && query.text.isEmpty()) files = emptyList(); rebuild(); s.haptic() }
                        pressed >= 0 -> rows.getOrNull(pressed)?.let { runRow(it) }
                        bar.contains(e.x, e.y) && !s.host.keyboardVisible -> s.host.toggleKeyboard(true)
                    }
                }
                pressed = -1; pressedChip = -1
            }
            MotionEvent.ACTION_CANCEL -> { pressed = -1; pressedChip = -1 }
        }
        s.invalidate()
        return true
    }

    private fun maxScroll(): Float {
        val content = rows.size * rowH + sectionsBefore(rows.size - 1) * 26f * dp + 12f * dp
        return max(0f, content - list.height())
    }

    // ------------------------------------------------------------------ drawing

    override fun draw(c: Canvas, now: Long): Boolean {
        var anim = t.step(now)
        if (grow.step(now)) anim = true
        query.blink(now)
        if (shown) s.postInvalidateDelayed(265)
        val v = t.value
        val g = s.glass
        val w = s.width.toFloat()
        val bw = min(640f * dp, w - 32f * dp)
        val kbTop = s.height.toFloat()
        val kb = s.keyboard.heightPx
        val top = if (kb > 0f) s.menuBarHeight + 12f * dp else max(s.menuBarHeight + 12f * dp, min(s.height * 0.2f, kbTop * 0.18f))
        val sc = 0.94f + 0.06f * v
        c.save()
        c.scale(sc, sc, w / 2, top + 26f * dp)

        // the bar
        bar.set(w / 2 - bw / 2, top, w / 2 + bw / 2, top + 54f * dp)
        g.draw(c, bar, 27f * dp, GlassPainter.Kind.PANEL, alpha = v)
        val fg = s.theme.primaryText()
        Glyphs.search(c, bar.left + 28f * dp, bar.centerY(), 22f * dp, s.theme.secondaryText())
        val qp = g.text(22f, Fonts.displayLight, if (query.text.isEmpty()) s.theme.secondaryText() else fg).also { it.alpha = (it.alpha * v).toInt() }
        val placeholder = when (mode) { 1 -> "Search Apps"; 2 -> "Search Files"; 3 -> "Search Actions"; else -> "Spotlight Search" }
        val textX = bar.left + 50f * dp
        // chips: quick filters on the right (macOS 26)
        chipRects.clear()
        val cp = g.text(12.5f, Fonts.medium)
        var cx = bar.right - 12f * dp
        val chipW = chips.map { cp.measureText(it) + 22f * dp }
        val showChips = bw > 420f * dp
        if (showChips) {
            for (i in chips.indices.reversed()) {
                val r = RectF(cx - chipW[i], bar.centerY() - 14f * dp, cx, bar.centerY() + 14f * dp)
                val on = mode == i + 1
                g.draw(c, r, 14f * dp, GlassPainter.Kind.CONTROL, alpha = v, tint = if (on) 0xCC0A84FF.toInt() else 0,
                    highlight = if (pressedChip == i) 1f else 0f, shadow = false)
                val tp = g.text(12.5f, Fonts.medium, if (on) 0xFFFFFFFF.toInt() else fg).also { it.alpha = (255 * v).toInt() }
                c.drawText(chips[i], r.left + 11f * dp, r.centerY() + 4.3f * dp, tp)
                chipRects.add(0, r)
                cx = r.left - 6f * dp
            }
        }
        val textRight = if (showChips) cx - 8f * dp else bar.right - 20f * dp
        val shownText = g.fit(query.text.ifEmpty { placeholder }, qp, textRight - textX)
        c.drawText(shownText, textX, bar.centerY() + 8f * dp, qp)
        if (query.caretOn && shown) {
            val x = textX + (if (query.text.isEmpty()) 0f else qp.measureText(shownText)) + 1f * dp
            fill.color = s.theme.accent; fill.alpha = (255 * v).toInt()
            c.drawRoundRect(x, bar.centerY() - 13f * dp, x + 2.2f * dp, bar.centerY() + 13f * dp, 1f * dp, 1f * dp, fill)
        }

        // results
        rowRects.clear()
        val gv = grow.value.coerceIn(0f, 1.05f)
        if (gv > 0.01f && rows.isNotEmpty()) {
            val avail = s.height - bar.bottom - 24f * dp - s.keyboard.heightPx
            val content = rows.size * rowH + sectionsBefore(rows.size - 1) * 26f * dp + 12f * dp
            val lh = min(max(120f * dp, avail), content) * gv
            list.set(bar.left, bar.bottom + 8f * dp, bar.right, bar.bottom + 8f * dp + lh)
            g.draw(c, list, 24f * dp, GlassPainter.Kind.PANEL, alpha = v * min(1f, gv))
            c.save()
            c.clipRect(list.left, list.top + 4f * dp, list.right, list.bottom - 4f * dp)
            var y = list.top + 6f * dp - scroll
            var last = ""
            val secP = g.text(11.5f, Fonts.semibold, s.theme.secondaryText()).also { it.alpha = (it.alpha * v).toInt() }
            val titleP = g.text(14.5f, Fonts.medium)
            val subP = g.text(12f, Fonts.regular, s.theme.secondaryText())
            for ((i, r) in rows.withIndex()) {
                if (r.section != last) {
                    c.drawText(r.section, list.left + 18f * dp, y + 18f * dp, secP)
                    y += 26f * dp; last = r.section
                }
                val rr = RectF(list.left + 8f * dp, y, list.right - 8f * dp, y + rowH)
                rowRects += rr
                val selected = i == sel
                if (selected || i == pressed) {
                    fill.color = if (selected) s.theme.accent else s.theme.fill()
                    fill.alpha = ((if (selected) 235 else 60) * v).toInt()
                    c.drawRoundRect(rr, 12f * dp, 12f * dp, fill)
                }
                val tc = if (selected) 0xFFFFFFFF.toInt() else fg
                val ir = RectF(rr.left + 10f * dp, rr.centerY() - 14f * dp, rr.left + 38f * dp, rr.centerY() + 14f * dp)
                if (r.icon != null) { bmp.alpha = (255 * v).toInt(); c.drawBitmap(r.icon, null, ir, bmp) }
                else drawGlyph(c, r.glyph, ir, tc)
                titleP.color = tc; titleP.alpha = (255 * v).toInt()
                subP.color = if (selected) 0xCCFFFFFF.toInt() else s.theme.secondaryText(); subP.alpha = (subP.alpha * v).toInt()
                val tx = ir.right + 12f * dp
                val subW = min(subP.measureText(r.subtitle), rr.width() * 0.4f)
                c.drawText(g.fit(r.title, titleP, rr.right - tx - subW - 20f * dp), tx, rr.centerY() + 5f * dp, titleP)
                c.drawText(g.fit(r.subtitle, subP, subW + 1f), rr.right - 12f * dp - subW, rr.centerY() + 4.5f * dp, subP)
                y += rowH
            }
            c.restore()
        } else list.setEmpty()
        c.restore()
        return anim
    }

    private fun drawGlyph(c: Canvas, g: Int, r: RectF, color: Int) {
        val cx = r.centerX(); val cy = r.centerY(); val sz = r.width() * 0.8f
        when (g) {
            G_GLOBE -> Glyphs.globe(c, cx, cy, sz, color)
            G_CALC -> Glyphs.calculator(c, cx, cy, sz, color)
            G_DOC -> Glyphs.doc(c, cx, cy, sz, color)
            G_FOLDER -> Glyphs.folder(c, cx, cy, sz, color)
            G_GEAR -> Glyphs.gear(c, cx, cy, sz, color)
            G_WINDOWS -> Glyphs.windows(c, cx, cy, sz, color)
            G_TERMINAL -> Glyphs.terminal(c, cx, cy, sz, color)
            G_SCREENSHOT -> Glyphs.screenshot(c, cx, cy, sz, color)
            G_MOON -> Glyphs.moon(c, cx, cy, sz, color)
            G_MENU -> Glyphs.appsGrid(c, cx, cy, sz * 0.8f, color)
            else -> Glyphs.search(c, cx, cy, sz * 0.8f, color)
        }
    }
}
