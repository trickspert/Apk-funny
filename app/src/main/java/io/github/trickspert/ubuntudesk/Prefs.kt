package io.github.trickspert.ubuntudesk

import android.content.Context
import android.content.res.Configuration
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("ubuntudesk", Context.MODE_PRIVATE)
    private val app = context.applicationContext

    /** "auto", "native" or "WxH". */
    var resolution: String
        get() = sp.getString("resolution", "auto") ?: "auto"
        set(v) = sp.edit().putString("resolution", v).apply()

    /** "Light" or "Dark". */
    var appearance: String
        get() = sp.getString("appearance", "Light") ?: "Light"
        set(v) = sp.edit().putString("appearance", v).apply()

    /** true: touch-first (tap where you touch, drag scrolls); false: the screen is a trackpad. */
    var touchMode: Boolean
        get() = sp.getBoolean("touch_mode", true)
        set(v) = sp.edit().putBoolean("touch_mode", v).apply()

    /** Liquid Glass look: 0 = clear, 1 = tinted (the macOS 27 slider). */
    var glassLevel: Float
        get() = sp.getFloat("glass_level", 0.35f)
        set(v) = sp.edit().putFloat("glass_level", v.coerceIn(0f, 1f)).apply()

    /** true: the built-in glass keyboard; false: the Android keyboard. */
    var builtInKeyboard: Boolean
        get() = sp.getBoolean("builtin_keyboard", true)
        set(v) = sp.edit().putBoolean("builtin_keyboard", v).apply()

    /** New windows open maximized (between the menu bar and the dock). Default on for phones. */
    var maximizeNew: Boolean
        get() = sp.getBoolean("maximize_new", !isTablet())
        set(v) = sp.edit().putBoolean("maximize_new", v).apply()

    var dockAutoHide: Boolean
        get() = sp.getBoolean("dock_autohide", false)
        set(v) = sp.edit().putBoolean("dock_autohide", v).apply()

    /** Dock items (desktop ids, "@apps", "@browser"); null = defaults. */
    var dockPins: List<String>?
        get() = sp.getString("dock_pins", null)?.split('\n')?.filter { it.isNotBlank() }
        set(v) = sp.edit().putString("dock_pins", v?.joinToString("\n")).apply()

    /** Screen brightness 0..1, or negative for the system setting. */
    var brightness: Float
        get() = sp.getFloat("brightness", -1f)
        set(v) = sp.edit().putFloat("brightness", v).apply()

    var keepScreenOn: Boolean
        get() = sp.getBoolean("keep_screen_on", true)
        set(v) = sp.edit().putBoolean("keep_screen_on", v).apply()

    var seenDesktopHint: Boolean
        get() = sp.getBoolean("seen_hint", false)
        set(v) = sp.edit().putBoolean("seen_hint", v).apply()

    /**
     * Desktop size in pixels for the first start. Uses the size of the window the desktop last had
     * (on Samsung DeX or an external display that is the monitor, not the phone), else the phone
     * screen in landscape. Once connected, the desktop follows the window ([desktopSizeFor]).
     */
    fun desktopSize(): Pair<Int, Int> {
        val lw = sp.getInt("last_view_w", 0); val lh = sp.getInt("last_view_h", 0)
        if (lw >= 320 && lh >= 240) return desktopSizeFor(lw, lh, sp.getBoolean("last_view_desk", false))
        val (long, short) = screenLandscape()
        return desktopSizeFor(long, short, false)
    }

    /** Remembers the desktop window size in pixels (and whether it was on a desktop monitor). */
    fun rememberViewSize(w: Int, h: Int, desk: Boolean) {
        sp.edit().putInt("last_view_w", w).putInt("last_view_h", h).putBoolean("last_view_desk", desk).apply()
    }

    /**
     * Desktop size for a window of [viewW]x[viewH] pixels. A fixed resolution keeps its value;
     * "native" is the window's pixels; "auto" scales a phone or tablet down for readable text, but
     * on a desktop monitor ([desk]: Samsung DeX, external display) it is the window's own pixels,
     * so everything is sharp (capped at 2560 px).
     */
    fun desktopSizeFor(viewW: Int, viewH: Int, desk: Boolean): Pair<Int, Int> {
        resolution.split('x').let { p ->
            if (p.size == 2) {
                val w = p[0].toIntOrNull(); val h = p[1].toIntOrNull()
                if (w != null && h != null && w >= 640 && h >= 480) return even(w) to even(h)
            }
        }
        return sizeFor(viewW, viewH, resolution, desk, isTablet())
    }

    /**
     * X window margins (top, bottom) in desktop pixels for a desktop [desktopWidth] wide, so
     * maximized windows sit between the shell's menu bar (30 dp) and dock. The shell sends exact
     * values once it is laid out; these are for the first frames.
     */
    fun initialMargins(desktopWidth: Int): Pair<Int, Int> {
        val long = sp.getInt("last_view_w", 0).takeIf { it >= 320 } ?: screenLandscape().first
        val k = desktopWidth.toFloat() / max(1, long)
        val d = app.resources.displayMetrics.density
        val dockDp = if (app.resources.configuration.smallestScreenWidthDp < 700) 76f else 82f
        val top = kotlin.math.ceil(30f * d * k).toInt()
        val bottom = if (dockAutoHide) 0 else kotlin.math.ceil(dockDp * d * k).toInt()
        return top to bottom
    }

    private fun screenLandscape(): Pair<Int, Int> {
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return max(dm.widthPixels, dm.heightPixels) to min(dm.widthPixels, dm.heightPixels)
    }

    private fun isTablet(): Boolean =
        app.resources.configuration.smallestScreenWidthDp >= 600 ||
            (app.resources.configuration.screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK) >= Configuration.SCREENLAYOUT_SIZE_LARGE

    companion object {
        private fun even(v: Int) = v and 1.inv()

        /** [desktopSizeFor] without a fixed resolution: pure, for tests. */
        fun sizeFor(viewW: Int, viewH: Int, mode: String, desk: Boolean, tablet: Boolean): Pair<Int, Int> {
            val long = max(viewW, viewH); val short = min(viewW, viewH)
            val (l, sh) = when {
                mode == "native" || desk -> {
                    val k = max(1.0, long / 2560.0)
                    even((long / k).roundToInt()) to even((short / k).roundToInt())
                }
                else -> autoSize(long, short, tablet)
            }
            return if (viewW >= viewH) l to sh else sh to l
        }

        /** Keeps the screen's aspect ratio and aims for a short side of 720 (phone) / 900 (tablet) px. */
        fun autoSize(long: Int, short: Int, tablet: Boolean): Pair<Int, Int> {
            val target = if (tablet) 900 else 720
            val scale = max(1.0, short.toDouble() / target)
            return even((long / scale).roundToInt()) to even((short / scale).roundToInt())
        }
    }
}
