package dev.royaladvisor.app.capture

import android.app.Notification
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import dev.royaladvisor.app.R
import dev.royaladvisor.app.RoyalAdvisorApp
import dev.royaladvisor.app.overlay.OverlayService

/**
 * LIVE mode only (replay never uses MediaProjection). Android 14 ordering:
 *  1. startForeground(type = mediaProjection) BEFORE getMediaProjection()
 *  2. registerCallback BEFORE createVirtualDisplay()
 *  3. one createVirtualDisplay per consent token; resize via VirtualDisplay.resize
 *  4. onStop → full teardown (single shutdown path)
 */
class CaptureService : LifecycleService() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var pipeline: FramePipeline? = null
    private var stopped = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) { shutdown(); return START_NOT_STICKY }
        val app = RoyalAdvisorApp.instance
        if (!app.settings.liveOptIn) { Log.w("RA", "live mode without opt-in"); stopSelf(); return START_NOT_STICKY }

        ServiceCompat.startForeground(this, NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        if (data == null || projection != null) return START_NOT_STICKY

        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(resultCode, data) ?: run { shutdown(); return START_NOT_STICKY }
            projection = p
            val ht = HandlerThread("ra-capture").apply { start() }; thread = ht
            val h = Handler(ht.looper)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { h.post { shutdown() } }
            }, h)

            val (detector, msg) = app.models.loadDetector()
            LiveBus.status.value = msg
            val pipe = FramePipeline(detector, { LiveBus.drawnRects }, autoLearn = true, onOutput = { out, frame ->
                LiveBus.output.value = out
                if (LiveBus.snapshotRequested) { LiveBus.snapshotRequested = false; saveSnapshot(frame) }
            })
            pipeline = pipe

            val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            val (w, hgt) = FrameConvert.fit(bounds.width(), bounds.height())
            val r = ImageReader.newInstance(w, hgt, PixelFormat.RGBA_8888, 2)
            reader = r
            r.setOnImageAvailableListener({ ir ->
                val img = try { ir.acquireLatestImage() } catch (e: IllegalStateException) { null } ?: return@setOnImageAvailableListener
                try {
                    val f = FrameConvert.fromRgbaImage(img, img.timestamp / 1_000_000, null)
                    pipe.offer(f)
                } finally { img.close() }   // ALWAYS release
            }, h)
            display = p.createVirtualDisplay("ra-capture", w, hgt, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h)

            startForegroundService(Intent(this, OverlayService::class.java))
        } catch (t: Throwable) {
            Log.e("RA", "capture start failed", t)
            LiveBus.status.value = "Capture failed: ${t.message}"
            shutdown()
        }
        return START_NOT_STICKY
    }

    /** Saves the user's own captured frame (app-private) for the calibration screen. */
    private fun saveSnapshot(f: dev.royaladvisor.core.vision.RgbaFrame) {
        runCatching {
            val dir = java.io.File(filesDir, "snapshots").apply { mkdirs() }
            val bmp = FrameConvert.toBitmap(f, null)
            java.io.File(dir, "last.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            LiveBus.status.value = "Snapshot saved: open Calibrate → last live snapshot"
        }.onFailure { Log.e("RA", "snapshot", it) }
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(this, 3, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, RoyalAdvisorApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Screen analysis running")
            .setContentText("Live mode may violate game ToS. Replay mode is recommended.")
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
    }

    /** Single teardown path: onStop, ACTION_STOP, errors and onDestroy. Idempotent. */
    private fun shutdown() {
        if (stopped) return
        stopped = true
        runCatching { display?.release() }; display = null
        runCatching { reader?.setOnImageAvailableListener(null, null); reader?.close() }; reader = null
        runCatching { projection?.stop() }; projection = null
        runCatching { pipeline?.close() }; pipeline = null
        thread?.quitSafely(); thread = null
        LiveBus.output.value = null
        stopService(Intent(this, OverlayService::class.java))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { shutdown(); super.onDestroy() }
    override fun onBind(intent: Intent): IBinder? { super.onBind(intent); return null }

    companion object {
        const val EXTRA_RESULT_CODE = "rc"
        const val EXTRA_RESULT_DATA = "rd"
        const val ACTION_STOP = "dev.royaladvisor.STOP_CAPTURE"
        private const val NOTIF_ID = 41
    }
}
