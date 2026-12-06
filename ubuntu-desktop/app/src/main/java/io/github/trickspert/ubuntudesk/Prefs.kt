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

    /** true: the touch screen acts as a trackpad; false: direct touch (tap where you touch). */
    var trackpadMode: Boolean
        get() = sp.getBoolean("trackpad", true)
        set(v) = sp.edit().putBoolean("trackpad", v).apply()

    var keepScreenOn: Boolean
        get() = sp.getBoolean("keep_screen_on", true)
        set(v) = sp.edit().putBoolean("keep_screen_on", v).apply()

    var seenDesktopHint: Boolean
        get() = sp.getBoolean("seen_hint", false)
        set(v) = sp.edit().putBoolean("seen_hint", v).apply()

    /** Desktop size in pixels for the current device, landscape. */
    fun desktopSize(): Pair<Int, Int> {
        resolution.split('x').let { p ->
            if (p.size == 2) {
                val w = p[0].toIntOrNull(); val h = p[1].toIntOrNull()
                if (w != null && h != null && w >= 640 && h >= 480) return even(w) to even(h)
            }
        }
        val (long, short) = screenLandscape()
        if (resolution == "native") return even(long) to even(short)
        return autoSize(long, short, isTablet())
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

        /** Keeps the screen's aspect ratio and aims for a short side of 720 (phone) / 900 (tablet) px. */
        fun autoSize(long: Int, short: Int, tablet: Boolean): Pair<Int, Int> {
            val target = if (tablet) 900 else 720
            val scale = max(1.0, short.toDouble() / target)
            return even((long / scale).roundToInt()) to even((short / scale).roundToInt())
        }
    }
}
