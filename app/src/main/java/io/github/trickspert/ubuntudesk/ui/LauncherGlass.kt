package io.github.trickspert.ubuntudesk.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Shared look for the launcher screens: the wallpaper's blurred copy and one painter. */
object LauncherGlass {
    var wallpaper: Bitmap? = null; private set
    val backdrop = Backdrop()
    private var painter: GlassPainter? = null
    private var theme: GlassTheme? = null
    /** Where the wallpaper is drawn, in window coordinates. */
    val wallRect = RectF()
    private val light = Matrix(); private val heavy = Matrix()

    fun painter(ctx: Context): GlassPainter {
        val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val t = theme ?: GlassTheme(dark, 0.45f).also { theme = it }
        t.dark = dark
        return painter ?: GlassPainter(ctx.applicationContext, t, backdrop).also { Fonts.init(ctx); painter = it }
    }

    fun load(ctx: Context) {
        if (wallpaper != null) return
        val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val name = if (dark) "linux/wallpaper-silk-dark.jpg" else "linux/wallpaper-silk.jpg"
        val bmp = try {
            ctx.assets.open(name).use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 }) }
        } catch (_: Exception) { null } ?: return
        wallpaper = bmp
        val small = Bitmap.createScaledBitmap(bmp, 240, max(2, 240 * bmp.height / bmp.width), true)
        val (l, h) = Backdrop.blurLevels(small)
        backdrop.set(l, h, Matrix(), Matrix())
    }

    /** Maps the blurred images onto [wallRect], shifted by -([x],[y]) for a view at that window position. */
    fun remapFor(x: Float, y: Float) {
        val l = backdrop.light ?: return; val h = backdrop.heavy ?: return
        light.setScale(wallRect.width() / l.width, wallRect.height() / l.height)
        light.postTranslate(wallRect.left - x, wallRect.top - y)
        heavy.setScale(wallRect.width() / h.width, wallRect.height() / h.height)
        heavy.postTranslate(wallRect.left - x, wallRect.top - y)
        backdrop.remap(light, heavy)
    }
}

/** The launcher background: the silk wallpaper with slow, softly drifting light. */
class LiquidBackgroundView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val blob = Paint(Paint.ANTI_ALIAS_FLAG)
    private val start = Clock.now()
    private val loc = IntArray(2)

    init { LauncherGlass.load(ctx) }

    override fun onDraw(c: Canvas) {
        val wp = LauncherGlass.wallpaper
        getLocationInWindow(loc)
        if (wp != null) {
            val s = max(width.toFloat() / wp.width, height.toFloat() / wp.height) * 1.06f
            val t = (Clock.now() - start) / 1000f
            // a slow parallax drift, like a live wallpaper
            val dx = sin(t * 0.07f) * width * 0.02f; val dy = cos(t * 0.05f) * height * 0.015f
            val w = wp.width * s; val h = wp.height * s
            val r = RectF((width - w) / 2 + dx, (height - h) / 2 + dy, (width + w) / 2 + dx, (height + h) / 2 + dy)
            c.drawBitmap(wp, null, r, paint)
            LauncherGlass.wallRect.set(r.left + loc[0], r.top + loc[1], r.right + loc[0], r.bottom + loc[1])
            val colors = intArrayOf(0x40FFFFFF, 0x305AC8FA, 0x28FF9FD5)
            for (i in 0..2) {
                val a = t * (0.11f + i * 0.04f) + i * 2.1f
                val cx = width * (0.5f + 0.38f * cos(a)); val cy = height * (0.4f + 0.3f * sin(a * 1.3f))
                val rad = max(width, height) * (0.35f + 0.05f * i)
                blob.shader = RadialGradient(cx, cy, rad, colors[i], 0, Shader.TileMode.CLAMP)
                c.drawCircle(cx, cy, rad, blob)
            }
        }
        postInvalidateDelayed(40)
    }
}

/** A Liquid Glass card for the launcher (children are laid out on top of the glass). */
class GlassCard @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : FrameLayout(ctx, attrs) {
    private val loc = IntArray(2)
    private val r = RectF()
    var radius = 26f * ctx.resources.displayMetrics.density
    var kind = GlassPainter.Kind.PANEL

    init { setWillNotDraw(false); clipToPadding = false }

    override fun onDraw(c: Canvas) {
        getLocationInWindow(loc)
        LauncherGlass.remapFor(loc[0].toFloat(), loc[1].toFloat())
        r.set(0f, 0f, width.toFloat(), height.toFloat())
        LauncherGlass.painter(context).draw(c, r, radius, kind)
        super.onDraw(c)
        postInvalidateDelayed(40) // follow the drifting wallpaper behind
    }
}
