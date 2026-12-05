package dev.royaladvisor.app.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.royaladvisor.app.R
import dev.royaladvisor.app.RoyalAdvisorApp
import dev.royaladvisor.app.capture.CaptureService
import dev.royaladvisor.app.capture.LiveBus
import dev.royaladvisor.app.capture.Panels
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.pipeline.AdvisorOutput
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Live overlay: two windows.
 *  1. Render layer: full screen, FLAG_NOT_TOUCHABLE, alpha 0.8, no touch listener. Touches pass to the game.
 *  2. Bubble: 48 dp, handles only its own drag/tap/long-press (cycle panels / stop). Nothing is injected.
 */
class OverlayService : LifecycleService() {
    private lateinit var wm: WindowManager
    private var render: RenderView? = null
    private var bubble: View? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_CYCLE -> { cyclePanels(); return START_NOT_STICKY }
            ACTION_STOP -> { stopAll(); return START_NOT_STICKY }
            ACTION_REGIONS -> { LiveBus.showRegions.value = !LiveBus.showRegions.value; return START_NOT_STICKY }
            ACTION_SNAPSHOT -> { LiveBus.snapshotRequested = true; return START_NOT_STICKY }
        }
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
        ServiceCompat.startForeground(this, NOTIF_ID, notification(), type)
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (render == null) addWindows()
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        fun pi(action: String, code: Int) = PendingIntent.getService(this, code, Intent(this, OverlayService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, RoyalAdvisorApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Live overlay active — may violate game ToS")
            .setContentText("Read-only overlay. Tap Stop to end.")
            .setOngoing(true)
            .addAction(0, "Panels", pi(ACTION_CYCLE, 1))
            .addAction(0, "Regions", pi(ACTION_REGIONS, 4))
            .addAction(0, "Snapshot", pi(ACTION_SNAPSHOT, 5))
            .addAction(0, "Stop", pi(ACTION_STOP, 2))
            .build()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addWindows() {
        val rv = RenderView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Android 12+: a non-touchable overlay passes touches through only if alpha ≤ 0.8.
            alpha = 0.8f
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "RoyalAdvisor-render"
        }
        wm.addView(rv, lp)
        render = rv

        // Bubble: its own small window; handles only its own gestures.
        val size = (48 * resources.displayMetrics.density).toInt()
        val b = BubbleView(this)
        val blp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = 0; y = size * 4; title = "RoyalAdvisor-bubble" }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var downAt = 0L; var moved = false
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = blp.x; startY = blp.y; downAt = e.eventTime; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (abs(dx) + abs(dy) > size / 4) moved = true
                    if (moved) { blp.x = startX + dx.toInt(); blp.y = startY + dy.toInt(); wm.updateViewLayout(v, blp) }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {   // snap to nearest edge
                        val w = resources.displayMetrics.widthPixels
                        blp.x = if (blp.x + size / 2 < w / 2) 0 else w - size
                        wm.updateViewLayout(v, blp)
                    } else if (e.eventTime - downAt > 600) stopAll() else cyclePanels()
                }
            }
            true
        }
        wm.addView(b, blp)
        bubble = b

        lifecycleScope.launch { LiveBus.output.collect { rv.post(it) } }
        lifecycleScope.launch { LiveBus.panels.collect { rv.invalidate(); b.invalidate() } }
        lifecycleScope.launch { LiveBus.showRegions.collect { rv.invalidate() } }
    }

    private fun cyclePanels() {
        LiveBus.panels.value = Panels.entries[(LiveBus.panels.value.ordinal + 1) % Panels.entries.size]
    }

    private fun stopAll() {
        startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        stopSelf()
    }

    override fun onDestroy() {
        render?.let { runCatching { wm.removeView(it) } }; render = null
        bubble?.let { runCatching { wm.removeView(it) } }; bubble = null
        LiveBus.drawnRects = emptyList()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? { super.onBind(intent); return null }

    /** Non-interactive render layer. No listeners, not clickable, not focusable. */
    private inner class RenderView(ctx: Context) : View(ctx) {
        private val app = RoyalAdvisorApp.instance
        private val renderer = OverlayRenderer(app.catalog, resources.displayMetrics.density)
        @Volatile private var out: AdvisorOutput? = null
        private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { if (out?.suggestion != null) invalidate() }
        }

        init { isClickable = false; isFocusable = false; setWillNotDraw(false) }

        fun post(o: AdvisorOutput?) { out = o; postInvalidateOnAnimation() }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
        override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

        override fun onDraw(c: Canvas) {
            val o = out ?: return
            val fw = o.frame.frameWidth; val fh = o.frame.frameHeight
            if (fw <= 0 || fh <= 0) return
            // Capture is the full display scaled down; this window is full screen too.
            val loc = IntArray(2); getLocationOnScreen(loc)
            val sx = resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(width.toFloat()) / fw
            val sy = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(height.toFloat()) / fh
            val vp = IRect(0, 0, fw, fh)
            LiveBus.drawnRects = renderer.draw(c, o, app.calibration.state.value, vp, sx, sy, -loc[0].toFloat(), -loc[1].toFloat(),
                LiveBus.panels.value, anim.animatedValue as Float, showDiag = LiveBus.showRegions.value, showRegions = LiveBus.showRegions.value)
        }
    }

    private class BubbleView(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            val r = width / 2f
            p.color = Color.argb(200, 40, 30, 90); c.drawCircle(r, r, r, p)
            p.color = when (LiveBus.panels.value) { Panels.OFF -> Color.GRAY; Panels.ALL -> Color.rgb(224, 65, 143); else -> Color.WHITE }
            c.drawCircle(r, r, r * 0.35f, p)
        }
    }

    companion object {
        const val NOTIF_ID = 42
        const val ACTION_CYCLE = "dev.royaladvisor.CYCLE"
        const val ACTION_STOP = "dev.royaladvisor.STOP_OVERLAY"
        const val ACTION_REGIONS = "dev.royaladvisor.REGIONS"
        const val ACTION_SNAPSHOT = "dev.royaladvisor.SNAPSHOT"
    }
}
