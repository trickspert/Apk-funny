package io.github.trickspert.ubuntudesk.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Inter, bundled (OFL-1.1). */
object Fonts {
    lateinit var regular: Typeface; private set
    lateinit var medium: Typeface; private set
    lateinit var semibold: Typeface; private set
    lateinit var bold: Typeface; private set
    lateinit var displayLight: Typeface; private set
    lateinit var displaySemibold: Typeface; private set
    private var ready = false

    fun init(ctx: Context) {
        if (ready) return
        val a = ctx.applicationContext.assets
        fun load(n: String) = try { Typeface.createFromAsset(a, "fonts/$n.otf") } catch (_: Exception) { Typeface.DEFAULT }
        regular = load("Inter-Regular"); medium = load("Inter-Medium"); semibold = load("Inter-SemiBold")
        bold = load("Inter-Bold"); displayLight = load("InterDisplay-Light"); displaySemibold = load("InterDisplay-SemiBold")
        ready = true
    }
}

/** Appearance shared by every glass surface. [level]: 0 = clear glass, 1 = tinted (macOS 27 slider). */
class GlassTheme(var dark: Boolean = false, var level: Float = 0.35f) {
    val accent = 0xFF0A84FF.toInt()
    val red = 0xFFFF453A.toInt()
    val green = 0xFF30D158.toInt()
    fun primaryText() = if (dark) 0xFFF5F5F7.toInt() else 0xFF1D1D1F.toInt()
    fun secondaryText() = if (dark) 0x99EBEBF5.toInt() else 0x993C3C43.toInt()
    fun tertiaryText() = if (dark) 0x4DEBEBF5 else 0x4D3C3C43
    fun separator() = if (dark) 0x26FFFFFF else 0x1F000000
    fun fill() = if (dark) 0x1FFFFFFF else 0x14000000
}

/**
 * What lies behind the glass: a downscaled, blurred copy of the screen content (the Linux
 * framebuffer, or the wallpaper before it connects) and the matrix that maps it onto the screen.
 */
class Backdrop {
    var light: Bitmap? = null; private set   // gently blurred
    var heavy: Bitmap? = null; private set   // strongly blurred (full-screen overlays)
    val lightMatrix = Matrix()
    val heavyMatrix = Matrix()
    var version = 0; private set
    /** Average luminance under the menu bar (0..1), for choosing its text colour. */
    var topLuminance = 0.6f
    internal var lightShader: BitmapShader? = null
    internal var lightShader2: BitmapShader? = null
    internal var heavyShader: BitmapShader? = null

    fun set(light: Bitmap, heavy: Bitmap, toScreenLight: Matrix, toScreenHeavy: Matrix) {
        this.light = light; this.heavy = heavy
        lightMatrix.set(toScreenLight); heavyMatrix.set(toScreenHeavy)
        lightShader = BitmapShader(light, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        lightShader2 = BitmapShader(light, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        heavyShader = BitmapShader(heavy, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        version++
    }

    /** The view moved (zoom/pan/keyboard) but the pixels did not. */
    fun remap(toScreenLight: Matrix, toScreenHeavy: Matrix) {
        lightMatrix.set(toScreenLight); heavyMatrix.set(toScreenHeavy); version++
    }

    val ready get() = light != null

    companion object {
        /** Builds the two blurred levels from a screen-sized source scaled down by [factor]. */
        fun blurLevels(small: Bitmap): Pair<Bitmap, Bitmap> {
            val w = small.width; val h = small.height
            val px = IntArray(w * h)
            small.getPixels(px, 0, w, 0, 0, w, h)
            Blur.boxBlur3(px, w, h, 2)
            val light = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            val hw = max(2, w / 3); val hh = max(2, h / 3)
            val tiny = Bitmap.createScaledBitmap(light, hw, hh, true)
            val px2 = IntArray(hw * hh)
            tiny.getPixels(px2, 0, hw, 0, 0, hw, hh)
            Blur.boxBlur3(px2, hw, hh, 2)
            val heavy = Bitmap.createBitmap(px2, hw, hh, Bitmap.Config.ARGB_8888)
            if (tiny !== light) tiny.recycle()
            return light to heavy
        }
    }
}

/**
 * Draws Liquid Glass surfaces: soft shadow, blurred and colour-boosted backdrop, refracted rim
 * (the backdrop magnified at the edges like a lens), tint, top sheen and a specular rim light.
 */
class GlassPainter(private val ctx: Context, val theme: GlassTheme, val backdrop: Backdrop) {
    val dp = ctx.resources.displayMetrics.density
    /** GPU refraction where supported (Android 13+); off = the 2D path everywhere. */
    var liquidEnabled = true

    private val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val refrPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val m = Matrix()
    private val tmp = RectF()
    private val shadows = ShadowCache()
    private var vibrancyDark: ColorMatrixColorFilter
    private var vibrancyLight: ColorMatrixColorFilter

    init {
        vibrancyLight = vibrancy(1.55f, 1.06f, 10f)
        vibrancyDark = vibrancy(1.4f, 0.82f, -6f)
    }

    private fun vibrancy(sat: Float, scale: Float, add: Float): ColorMatrixColorFilter {
        val cm = ColorMatrix().apply { setSaturation(sat) }
        val b = ColorMatrix(floatArrayOf(
            scale, 0f, 0f, 0f, add,
            0f, scale, 0f, 0f, add,
            0f, 0f, scale, 0f, add,
            0f, 0f, 0f, 1f, 0f))
        cm.postConcat(b)
        return ColorMatrixColorFilter(cm)
    }

    enum class Kind { PANEL, BAR, CONTROL, KEY, BUBBLE }

    /**
     * @param alpha overall opacity (for fades)
     * @param highlight 0..1 extra brightness (pressed / selected)
     * @param tint optional colour wash (e.g. accent for an active toggle)
     */
    fun draw(c: Canvas, r: RectF, radius: Float, kind: Kind = Kind.PANEL, alpha: Float = 1f,
             highlight: Float = 0f, tint: Int = 0, shadow: Boolean = true) {
        if (alpha <= 0.003f || r.width() < 1f || r.height() < 1f) return
        val dark = theme.dark
        val lvl = theme.level
        val a = alpha.coerceIn(0f, 1f)
        val rad = min(radius, min(r.width(), r.height()) / 2f)

        // 1. shadow
        if (shadow && kind != Kind.KEY) {
            val sa = when (kind) { Kind.BAR -> 0.10f; Kind.CONTROL -> 0.10f; else -> if (dark) 0.40f else 0.20f }
            shadows.draw(c, r, rad, (if (kind == Kind.PANEL || kind == Kind.BUBBLE) 18f else 8f) * dp, sa * a, dp * 3f)
        }

        // 2. backdrop: blurred and colour-boosted
        val sh = backdrop.lightShader
        val liquid = if (sh != null && kind != Kind.KEY && liquidEnabled && Build.VERSION.SDK_INT >= 33 && c.isHardwareAccelerated) LiquidShader.get() else null
        if (sh != null && liquid != null && Build.VERSION.SDK_INT >= 33) {
            // real refraction on the GPU (Android 13+)
            sh.setLocalMatrix(backdrop.lightMatrix)
            val minSide = min(r.width(), r.height())
            val bezel = when (kind) {
                Kind.CONTROL -> min(9f * dp, minSide * 0.32f)
                Kind.BAR -> min(10f * dp, minSide * 0.45f)
                else -> min(24f * dp, minSide * 0.32f)
            }.coerceAtLeast(1f)
            val strength = bezel * (if (kind == Kind.CONTROL) 1.0f else 1.35f)
            blurPaint.shader = liquid.configure(sh, r.left, r.top, r.right, r.bottom, rad, bezel, strength, 0.14f,
                if (dark) 0.32f else 0.55f)
            blurPaint.colorFilter = if (dark) vibrancyDark else vibrancyLight
            blurPaint.alpha = (255 * a).roundToInt()
            c.drawRoundRect(r, rad, rad, blurPaint)
            blurPaint.shader = null
        } else if (sh != null && kind != Kind.KEY) {
            sh.setLocalMatrix(backdrop.lightMatrix)
            blurPaint.shader = sh
            blurPaint.colorFilter = if (dark) vibrancyDark else vibrancyLight
            // the blur fully replaces what is behind (no sharp content bleeding through)
            blurPaint.alpha = (255 * a).roundToInt()
            c.drawRoundRect(r, rad, rad, blurPaint)

            // 3. refraction: the backdrop magnified around the centre, visible in a band along the rim
            val sh2 = backdrop.lightShader2
            if (sh2 != null && kind != Kind.CONTROL) {
                val band = min(10f * dp, min(r.width(), r.height()) * 0.22f)
                m.set(backdrop.lightMatrix)
                val z = 1f + band * 2.2f / max(r.width(), r.height())
                m.postScale(z, z, r.centerX(), r.centerY())
                sh2.setLocalMatrix(m)
                refrPaint.shader = sh2
                refrPaint.colorFilter = if (dark) vibrancyDark else vibrancyLight
                refrPaint.strokeWidth = band
                refrPaint.alpha = (255 * a * 0.9f).roundToInt()
                tmp.set(r); tmp.inset(band / 2f, band / 2f)
                c.drawRoundRect(tmp, max(0f, rad - band / 2f), max(0f, rad - band / 2f), refrPaint)
            }
        }

        // 4. tint
        val baseA = when (kind) {
            Kind.KEY -> if (dark) 0.30f else 0.86f
            Kind.CONTROL -> if (dark) 0.10f + 0.22f * lvl else 0.20f + 0.35f * lvl
            else -> if (dark) 0.26f + 0.46f * lvl else 0.16f + 0.50f * lvl
        }
        fillPaint.shader = null
        fillPaint.color = if (dark) Color.argb((255 * baseA * a).roundToInt(), 36, 36, 40)
                          else Color.argb((255 * baseA * a).roundToInt(), 255, 255, 255)
        c.drawRoundRect(r, rad, rad, fillPaint)
        if (tint != 0) {
            fillPaint.color = (tint and 0x00FFFFFF) or (((Color.alpha(tint) * a).roundToInt()) shl 24)
            c.drawRoundRect(r, rad, rad, fillPaint)
        }
        if (highlight > 0f) {
            fillPaint.color = Color.argb((255 * 0.22f * highlight * a).roundToInt(), 255, 255, 255)
            c.drawRoundRect(r, rad, rad, fillPaint)
        }

        // 5. sheen across the top
        fillPaint.shader = LinearGradient(0f, r.top, 0f, r.top + r.height() * 0.55f,
            Color.argb((255 * (if (dark) 0.08f else 0.20f) * a).roundToInt(), 255, 255, 255), 0, Shader.TileMode.CLAMP)
        c.drawRoundRect(r, rad, rad, fillPaint)
        // specular glint near the top-left corner
        if (kind == Kind.PANEL || kind == Kind.BUBBLE || kind == Kind.BAR) {
            val gr = max(r.width(), r.height()) * 0.45f
            fillPaint.shader = RadialGradient(r.left + rad * 0.8f, r.top + rad * 0.5f, gr,
                Color.argb((255 * (if (dark) 0.07f else 0.16f) * a).roundToInt(), 255, 255, 255), 0, Shader.TileMode.CLAMP)
            c.drawRoundRect(r, rad, rad, fillPaint)
        }
        fillPaint.shader = null

        // 6. rim light: bright top-left, quiet sides, a second catch light bottom-right
        val sw = if (kind == Kind.KEY) 0.8f * dp else 1.1f * dp
        rimPaint.strokeWidth = sw
        val hi = if (dark) 0.42f else 0.95f
        val lo = if (dark) 0.06f else 0.18f
        val mid = if (dark) 0.22f else 0.55f
        rimPaint.shader = LinearGradient(r.left, r.top, r.left + r.width() * 0.4f, r.bottom,
            intArrayOf(Color.argb((255 * hi * a).roundToInt(), 255, 255, 255),
                Color.argb((255 * lo * a).roundToInt(), 255, 255, 255),
                Color.argb((255 * mid * a).roundToInt(), 255, 255, 255)),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        tmp.set(r); tmp.inset(sw / 2f, sw / 2f)
        c.drawRoundRect(tmp, max(0f, rad - sw / 2f), max(0f, rad - sw / 2f), rimPaint)
        rimPaint.shader = null
        // hairline outer edge separates glass from bright backgrounds
        if (!dark && kind != Kind.KEY) {
            rimPaint.strokeWidth = 0.6f * dp
            rimPaint.color = Color.argb((255 * 0.10f * a).roundToInt(), 0, 0, 0)
            tmp.set(r); tmp.inset(-0.3f * dp, -0.3f * dp)
            c.drawRoundRect(tmp, rad + 0.3f * dp, rad + 0.3f * dp, rimPaint)
        }
    }

    /**
     * Window material (toolbars of app windows, like macOS): an almost opaque surface faintly
     * tinted by the blurred wallpaper behind the window, with a light top edge. No refraction:
     * what is behind a window is far away, not under a lens.
     */
    fun material(c: Canvas, r: RectF, tintAlpha: Float = 0.16f) {
        val dark = theme.dark
        fillPaint.shader = null
        fillPaint.color = if (dark) 0xFF2A2A2E.toInt() else 0xFFF4F4F7.toInt()
        c.drawRect(r, fillPaint)
        val sh = backdrop.heavyShader
        if (sh != null) {
            sh.setLocalMatrix(backdrop.heavyMatrix)
            blurPaint.shader = sh
            blurPaint.colorFilter = if (dark) vibrancyDark else vibrancyLight
            blurPaint.alpha = (255 * tintAlpha).roundToInt()
            c.drawRect(r, blurPaint)
            blurPaint.shader = null
        }
        fillPaint.shader = LinearGradient(0f, r.top, 0f, r.bottom,
            Color.argb(if (dark) 18 else 70, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        c.drawRect(r, fillPaint)
        fillPaint.shader = null
        fillPaint.color = Color.argb(if (dark) 40 else 200, 255, 255, 255)
        c.drawRect(r.left, r.top, r.right, r.top + 0.8f * dp, fillPaint)
    }

    /** A capsule control on a window material (address field, pressed toolbar buttons). */
    fun capsule(c: Canvas, r: RectF, radius: Float, pressed: Float = 0f) {
        val dark = theme.dark
        fillPaint.shader = null
        fillPaint.color = if (dark) Color.argb((255 * (0.08f + 0.08f * pressed)).roundToInt(), 255, 255, 255)
                          else Color.argb((255 * (0.06f + 0.06f * pressed)).roundToInt(), 0, 0, 0)
        c.drawRoundRect(r, radius, radius, fillPaint)
        rimPaint.shader = null
        rimPaint.strokeWidth = 0.8f * dp
        rimPaint.color = if (dark) Color.argb(30, 255, 255, 255) else Color.argb(150, 255, 255, 255)
        tmp.set(r); tmp.inset(0.4f * dp, 0.4f * dp)
        c.drawRoundRect(tmp, radius, radius, rimPaint)
    }

    /** Full-screen frosted layer (Launchpad, app switcher, modal dimming). */
    fun frost(c: Canvas, w: Float, h: Float, alpha: Float, dim: Float = 0.18f) {
        val sh = backdrop.heavyShader
        if (sh != null) {
            sh.setLocalMatrix(backdrop.heavyMatrix)
            blurPaint.shader = sh
            blurPaint.colorFilter = if (theme.dark) vibrancyDark else vibrancyLight
            blurPaint.alpha = (255 * alpha).roundToInt()
            c.drawRect(0f, 0f, w, h, blurPaint)
        }
        fillPaint.shader = null
        fillPaint.color = if (theme.dark) Color.argb((255 * (dim + 0.2f) * alpha).roundToInt(), 0, 0, 0)
                          else Color.argb((255 * dim * alpha).roundToInt(), 20, 20, 30)
        c.drawRect(0f, 0f, w, h, fillPaint)
    }

    // ------------------------------------------------------------------ text helpers

    fun text(size: Float, face: Typeface = Fonts.regular, color: Int = theme.primaryText()): TextPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = size * dp; typeface = face; this.color = color
        }

    /** [s] shortened with "…" to fit [width] (binary search on the measured width). */
    fun fit(s: CharSequence, p: TextPaint, width: Float): String {
        val str = s.toString()
        if (p.measureText(str) <= width) return str
        if (width <= p.measureText("…")) return ""
        var lo = 0; var hi = str.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (p.measureText(str, 0, mid) + p.measureText("…") <= width) lo = mid else hi = mid - 1
        }
        return str.substring(0, lo).trimEnd() + "…"
    }
}

/** Pre-rendered soft shadows (BlurMaskFilter needs a software canvas), cached by size. */
private class ShadowCache {
    private val cache = object : LinkedHashMap<Long, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Bitmap>?) = size > 40
    }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun draw(c: Canvas, r: RectF, radius: Float, blur: Float, alpha: Float, dy: Float) {
        if (alpha <= 0.01f) return
        val q = 4
        val w = ((r.width() / q).roundToInt() * q).coerceAtLeast(q)
        val h = ((r.height() / q).roundToInt() * q).coerceAtLeast(q)
        val b = blur.roundToInt().coerceIn(2, 64)
        val key = (w.toLong() shl 40) or (h.toLong() shl 20) or (radius.roundToInt().toLong() shl 8) or b.toLong()
        val bmp = cache.getOrPut(key) {
            val pad = b * 2
            val out = Bitmap.createBitmap(w + pad * 2, h + pad * 2, Bitmap.Config.ALPHA_8)
            val cv = Canvas(out)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { maskFilter = BlurMaskFilter(b.toFloat(), BlurMaskFilter.Blur.NORMAL) }
            cv.drawRoundRect(RectF(pad.toFloat(), pad.toFloat(), (pad + w).toFloat(), (pad + h).toFloat()), radius, radius, p)
            out
        }
        val pad = (bmp.width - w) / 2f
        paint.color = Color.argb((255 * alpha).roundToInt(), 0, 0, 0)
        c.save()
        c.translate(r.left - pad + (r.width() - w) / 2f, r.top - pad + dy + (r.height() - h) / 2f)
        c.drawBitmap(bmp, 0f, 0f, paint)
        c.restore()
    }
}
