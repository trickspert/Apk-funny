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
import io.github.trickspert.ubuntudesk.ui.Tween
import io.github.trickspert.ubuntudesk.vnc.KeySyms
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** One key of the built-in keyboard. Pure data, so layouts can be unit-tested. */
data class KbKey(val kind: Kind, val label: String = "", val text: String = "", val sym: Int = 0, val weight: Float = 1f, val page: Int = 0) {
    enum class Kind { CHAR, SHIFT, BACK, RETURN, SPACE, PAGE, SYM, MOD, HIDE, PASTE, GAP }
}

/** The keyboard's pages: 0 letters, 1 numbers, 2 symbols, plus the accessory row. */
object KbLayout {
    private fun chars(s: String, w: Float = 1f) = s.split(' ').map { KbKey(KbKey.Kind.CHAR, it, it, weight = w) }

    private val bottomLetters = listOf(KbKey(KbKey.Kind.PAGE, "123", page = 1, weight = 1.5f), KbKey(KbKey.Kind.CHAR, ",", ","),
        KbKey(KbKey.Kind.SPACE, "space", " ", weight = 5f), KbKey(KbKey.Kind.CHAR, ".", "."), KbKey(KbKey.Kind.RETURN, "return", weight = 1.5f))
    private fun bottomOther() = listOf(KbKey(KbKey.Kind.PAGE, "ABC", page = 0, weight = 1.5f), KbKey(KbKey.Kind.CHAR, ",", ","),
        KbKey(KbKey.Kind.SPACE, "space", " ", weight = 5f), KbKey(KbKey.Kind.CHAR, ".", "."), KbKey(KbKey.Kind.RETURN, "return", weight = 1.5f))

    val pages: List<List<List<KbKey>>> = listOf(
        listOf(
            chars("q w e r t y u i o p"),
            listOf(KbKey(KbKey.Kind.GAP, weight = 0.5f)) + chars("a s d f g h j k l") + KbKey(KbKey.Kind.GAP, weight = 0.5f),
            listOf(KbKey(KbKey.Kind.SHIFT, weight = 1.5f)) + chars("z x c v b n m") + KbKey(KbKey.Kind.BACK, weight = 1.5f),
            bottomLetters,
        ),
        listOf(
            chars("1 2 3 4 5 6 7 8 9 0"),
            chars("- / : ; ( ) $ & @ \""),
            listOf(KbKey(KbKey.Kind.PAGE, "#+=", page = 2, weight = 1.5f)) + chars("_ ? ! ' `", 1.4f) + KbKey(KbKey.Kind.BACK, weight = 1.5f),
            bottomOther(),
        ),
        listOf(
            chars("[ ] { } # % ^ * + ="),
            chars("\\ | ~ < > € £ ¥ •") + KbKey(KbKey.Kind.CHAR, "°", "°"),
            listOf(KbKey(KbKey.Kind.PAGE, "123", page = 1, weight = 1.5f)) + chars("§ ¿ ¡ ’ …", 1.4f) + KbKey(KbKey.Kind.BACK, weight = 1.5f),
            bottomOther(),
        ),
    )

    val accessory = listOf(
        KbKey(KbKey.Kind.SYM, "esc", sym = KeySyms.ESCAPE), KbKey(KbKey.Kind.SYM, "tab", sym = KeySyms.TAB),
        KbKey(KbKey.Kind.MOD, "ctrl", sym = KeySyms.CONTROL_L), KbKey(KbKey.Kind.MOD, "alt", sym = KeySyms.ALT_L),
        KbKey(KbKey.Kind.MOD, "⌘", sym = KeySyms.SUPER_L),
        KbKey(KbKey.Kind.SYM, "←", sym = KeySyms.LEFT), KbKey(KbKey.Kind.SYM, "↑", sym = KeySyms.UP),
        KbKey(KbKey.Kind.SYM, "↓", sym = KeySyms.DOWN), KbKey(KbKey.Kind.SYM, "→", sym = KeySyms.RIGHT),
        KbKey(KbKey.Kind.PASTE, "paste", weight = 1.3f), KbKey(KbKey.Kind.HIDE, weight = 1.1f),
    )

    /** What a CHAR key types with Shift applied. */
    fun shifted(s: String, shift: Boolean) = if (shift) s.uppercase() else s
}

/**
 * The built-in Liquid Glass keyboard for phones without a hardware keyboard: letters / numbers /
 * symbols pages, an accessory row with esc, tab, ctrl, alt, ⌘ and arrows (sticky modifiers),
 * key previews, haptics, auto-repeat, and a trackpad space bar (slide to move the text cursor).
 * Types into the shell when Spotlight/Apps search is open, otherwise into Linux.
 */
class KeyboardLayer(s: ShellView) : Layer(s) {
    private class Hit(val key: KbKey, val rect: RectF)
    private class Touch(val hit: Hit, val x0: Float) { var lastStep = 0; var consumed = false; val down = Clock.now() }

    private val dp = s.dp
    private val t = Tween(0f)
    var shown = false; private set
    private var page = 0
    private var shift = false
    private var caps = false
    private var lastShiftTap = 0L
    private val hits = ArrayList<Hit>()
    private val touches = HashMap<Int, Touch>()
    private val sheet = RectF()
    private val press = HashMap<KbKey, Long>()

    override val visible get() = shown || t.value > 0.001f

    private val accH get() = 38f * dp
    private val rowH get() = ((s.height * 0.42f - accH - 22f * dp) / 4f).coerceIn(34f * dp, 50f * dp)
    /** Height on screen when fully shown. */
    val fullHeight get() = accH + rowH * 4 + 6f * dp * 5 + 14f * dp
    /** Current height (animated). */
    val heightPx get() = fullHeight * t.value

    fun show(on: Boolean) {
        if (on == shown) return
        shown = on
        if (on) { page = 0; shift = false; caps = false }
        t.to(if (on) 1f else 0f, if (on) 360 else 260, if (on) Ease.emphasized else Ease.accelerate)
        s.host.keyboardHeightChanged(if (on) fullHeight.toInt() else 0)
        s.invalidate()
    }

    override fun hit(x: Float, y: Float) = shown && y >= sheet.top

    // ------------------------------------------------------------------ output

    private val toShell get() = s.textLayer().let { it != null && it !== this }

    private fun typeChar(str: String) {
        if (toShell) s.typeText(str) else s.host.sendText(str)
        if (shift && !caps) shift = false
    }

    private fun keysym(sym: Int) {
        if (toShell) {
            val code = when (sym) {
                KeySyms.BACKSPACE -> KeyEvent.KEYCODE_DEL; KeySyms.RETURN -> KeyEvent.KEYCODE_ENTER
                KeySyms.ESCAPE -> KeyEvent.KEYCODE_ESCAPE; KeySyms.TAB -> KeyEvent.KEYCODE_TAB
                KeySyms.UP -> KeyEvent.KEYCODE_DPAD_UP; KeySyms.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
                KeySyms.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT; KeySyms.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
                else -> 0
            }
            if (code != 0) s.keyCode(code)
        } else s.host.sendKeysym(sym)
    }

    private fun commit(k: KbKey) {
        when (k.kind) {
            KbKey.Kind.CHAR -> typeChar(KbLayout.shifted(k.text, shift || caps))
            KbKey.Kind.SPACE -> typeChar(" ")
            KbKey.Kind.RETURN -> keysym(KeySyms.RETURN)
            KbKey.Kind.BACK -> keysym(KeySyms.BACKSPACE)
            KbKey.Kind.SYM -> keysym(k.sym)
            KbKey.Kind.MOD -> s.host.toggleSticky(k.sym)
            KbKey.Kind.PAGE -> { page = k.page; shift = false }
            KbKey.Kind.SHIFT -> {
                val now = Clock.now()
                if (caps) { caps = false; shift = false }
                else if (now - lastShiftTap < 320) { caps = true; shift = true }
                else shift = !shift
                lastShiftTap = now
            }
            KbKey.Kind.HIDE -> s.host.toggleKeyboard(false)
            KbKey.Kind.PASTE -> s.host.pasteClipboard()
            KbKey.Kind.GAP -> {}
        }
    }

    private fun repeats(k: KbKey) = k.kind == KbKey.Kind.BACK || (k.kind == KbKey.Kind.SYM && k.sym in intArrayOf(KeySyms.LEFT, KeySyms.RIGHT, KeySyms.UP, KeySyms.DOWN))

    private val repeater = object : Runnable {
        override fun run() {
            val now = Clock.now()
            var any = false
            for (tc in touches.values) if (repeats(tc.hit.key) && now - tc.down > 420) { commit(tc.hit.key); tc.consumed = true; any = true }
            if (any || touches.values.any { repeats(it.hit.key) }) s.postDelayed(this, 55)
            s.invalidate()
        }
    }

    // ------------------------------------------------------------------ input

    override fun touch(e: MotionEvent): Boolean {
        val idx = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = e.getX(idx); val y = e.getY(idx)
                val h = nearest(x, y) ?: return true
                touches[e.getPointerId(idx)] = Touch(h, x)
                press[h.key] = Clock.now()
                s.haptic(HapticFeedbackConstants.KEYBOARD_TAP)
                if (repeats(h.key)) { s.removeCallbacks(repeater); s.postDelayed(repeater, 430) }
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                val tc = touches[e.getPointerId(i)] ?: continue
                if (tc.hit.key.kind == KbKey.Kind.SPACE) {
                    // slide on the space bar: move the text cursor
                    val steps = ((e.getX(i) - tc.x0) / (14f * dp)).toInt()
                    while (tc.lastStep < steps) { keysym(KeySyms.RIGHT); tc.lastStep++; tc.consumed = true; s.haptic() }
                    while (tc.lastStep > steps) { keysym(KeySyms.LEFT); tc.lastStep--; tc.consumed = true; s.haptic() }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val tc = touches.remove(e.getPointerId(idx))
                if (tc != null && !tc.consumed) commit(tc.hit.key)
                tc?.let { press[it.hit.key] = -Clock.now() }
                if (touches.isEmpty()) s.removeCallbacks(repeater)
            }
            MotionEvent.ACTION_CANCEL -> { touches.clear(); s.removeCallbacks(repeater) }
        }
        s.invalidate()
        return true
    }

    /** The key under the finger, or the closest one (fat-finger friendly). */
    private fun nearest(x: Float, y: Float): Hit? {
        hits.firstOrNull { it.rect.contains(x, y) }?.let { return it }
        return hits.filter { it.key.kind != KbKey.Kind.GAP }.minByOrNull {
            val dx = max(0f, max(it.rect.left - x, x - it.rect.right)); val dy = max(0f, max(it.rect.top - y, y - it.rect.bottom))
            dx * dx + dy * dy
        }?.takeIf { abs(it.rect.centerY() - y) < rowH }
    }

    // ------------------------------------------------------------------ drawing

    private val keyShade = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun draw(c: Canvas, now: Long): Boolean {
        var anim = t.step(now)
        val v = t.value
        if (v <= 0.001f) { hits.clear(); sheet.setEmpty(); return anim }
        val g = s.glass
        val full = fullHeight
        val top = s.height - full * v
        val maxW = 960f * dp
        val w = min(s.width.toFloat(), maxW)
        val left = (s.width - w) / 2
        sheet.set(0f, top, s.width.toFloat(), top + full + 40f * dp)
        val tray = RectF(-2f * dp, top, s.width + 2f * dp, s.height + 30f * dp)
        g.draw(c, tray, 26f * dp, GlassPainter.Kind.BAR, alpha = 1f)
        // a grey wash on the tray so the white letter keys stand out (like the iPad keyboard)
        keyShade.color = if (s.theme.dark) 0x30000000 else 0x2E5A6070
        c.drawRoundRect(tray, 26f * dp, 26f * dp, keyShade)
        hits.clear()

        val gap = 6f * dp
        val pad = 6f * dp
        val fg = s.theme.primaryText()
        val labelP = g.text(20f, Fonts.regular)
        val smallP = g.text(14f, Fonts.medium)
        val sticky = s.host.stickyMods

        fun drawKey(k: KbKey, r: RectF) {
            if (k.kind == KbKey.Kind.GAP) return
            hits += Hit(k, r)
            val pt = press[k] ?: 0L
            val p = when {
                pt > 0 -> 1f
                pt < 0 -> (1f - (now + pt) / 160f).coerceIn(0f, 1f).also { if (it > 0f) anim = true }
                else -> 0f
            }
            val func = k.kind !in setOf(KbKey.Kind.CHAR, KbKey.Kind.SPACE)
            val on = (k.kind == KbKey.Kind.SHIFT && (shift || caps)) || (k.kind == KbKey.Kind.MOD && k.sym in sticky)
            val tint = when {
                on -> 0xD90A84FF.toInt()
                k.kind == KbKey.Kind.RETURN && s.textLayer().let { it != null && it !== this } -> 0xD90A84FF.toInt()
                func -> if (s.theme.dark) 0x22000000 else 0x14000000
                else -> 0
            }
            val rad = min(9f * dp, r.height() / 2)
            // the key's lower edge shadow gives it depth
            keyShade.color = if (s.theme.dark) 0x66000000 else 0x45000000
            c.drawRoundRect(r.left, r.top + 1.2f * dp, r.right, r.bottom + 1.2f * dp, rad, rad, keyShade)
            g.draw(c, r, rad, GlassPainter.Kind.KEY, alpha = 1f, highlight = p, tint = tint)
            val col = if (on || tint == 0xD90A84FF.toInt()) 0xFFFFFFFF.toInt() else fg
            val cx = r.centerX(); val cy = r.centerY()
            when (k.kind) {
                KbKey.Kind.CHAR -> {
                    val txt = KbLayout.shifted(k.label, (shift || caps) && page == 0)
                    labelP.color = col
                    c.drawText(txt, cx - labelP.measureText(txt) / 2, cy + 7f * dp, labelP)
                }
                KbKey.Kind.SHIFT -> Glyphs.shift(c, cx, cy, 20f * dp, col, shift || caps, caps)
                KbKey.Kind.BACK -> Glyphs.backspace(c, cx, cy, 22f * dp, col)
                KbKey.Kind.HIDE -> Glyphs.hideKeyboard(c, cx, cy, 20f * dp, col)
                KbKey.Kind.RETURN -> if (r.width() > 70f * dp) { smallP.color = col; c.drawText(k.label, cx - smallP.measureText(k.label) / 2, cy + 5f * dp, smallP) }
                                     else Glyphs.returnKey(c, cx, cy, 20f * dp, col)
                else -> {
                    smallP.color = col
                    val txt = k.label
                    c.drawText(txt, cx - smallP.measureText(txt) / 2, cy + 5f * dp, smallP)
                }
            }
        }

        // accessory row
        var y = top + pad
        layoutRow(KbLayout.accessory, left + pad, w - pad * 2, y, accH - 4f * dp, gap) { k, r -> drawKey(k, r) }
        y += accH + 2f * dp
        val rows = KbLayout.pages[page]
        for (row in rows) {
            layoutRow(row, left + pad, w - pad * 2, y, rowH, gap) { k, r -> drawKey(k, r) }
            y += rowH + gap
        }

        // previews: a glass bubble above each pressed character key
        for (tc in touches.values) {
            val k = tc.hit.key
            if (k.kind != KbKey.Kind.CHAR) continue
            val r = tc.hit.rect
            val bw = max(r.width() * 1.5f, 48f * dp); val bh = r.height() * 1.25f
            val br = RectF(r.centerX() - bw / 2, r.top - bh - 6f * dp, r.centerX() + bw / 2, r.top - 6f * dp)
            br.offset(when { br.left < 2f * dp -> 2f * dp - br.left; br.right > s.width - 2f * dp -> s.width - 2f * dp - br.right; else -> 0f }, 0f)
            g.draw(c, br, 14f * dp, GlassPainter.Kind.BUBBLE, highlight = 0.4f)
            val bp = g.text(30f, Fonts.regular)
            val txt = KbLayout.shifted(k.label, (shift || caps) && page == 0)
            c.drawText(txt, br.centerX() - bp.measureText(txt) / 2, br.centerY() + 10f * dp, bp)
        }
        return anim
    }

    private inline fun layoutRow(row: List<KbKey>, x0: Float, width: Float, y: Float, h: Float, gap: Float, each: (KbKey, RectF) -> Unit) {
        val units = row.sumOf { it.weight.toDouble() }.toFloat()
        val unit = (width - gap * (row.size - 1)) / units
        var x = x0
        for (k in row) {
            val kw = unit * k.weight + (if (k.kind == KbKey.Kind.GAP) -gap / 2 else 0f)
            each(k, RectF(x, y, x + kw, y + h))
            x += kw + gap + (if (k.kind == KbKey.Kind.GAP) -gap / 2 else 0f)
        }
    }
}
