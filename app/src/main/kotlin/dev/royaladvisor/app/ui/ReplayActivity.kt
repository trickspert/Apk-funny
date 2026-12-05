package dev.royaladvisor.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import dev.royaladvisor.app.RoyalAdvisorApp
import dev.royaladvisor.app.capture.FrameConvert
import dev.royaladvisor.app.capture.FramePipeline
import dev.royaladvisor.app.capture.Panels
import dev.royaladvisor.app.capture.VideoDecoder
import dev.royaladvisor.app.overlay.OverlayRenderer
import dev.royaladvisor.core.pipeline.AdvisorOutput
import dev.royaladvisor.core.replay.DemoScenario
import dev.royaladvisor.core.vision.Calibration
import dev.royaladvisor.core.vision.RgbaFrame
import java.io.Closeable

/**
 * REPLAY_MODE: plays a recording (or the synthetic demo) and draws the overlay inside the app.
 * No SYSTEM_ALERT_WINDOW and no MediaProjection are needed here.
 */
class ReplayActivity : AppCompatActivity() {
    private val app get() = RoyalAdvisorApp.instance
    private lateinit var view: ReplayView
    private lateinit var info: TextView
    private lateinit var seek: SeekBar
    private var pipeline: FramePipeline? = null
    private var decoder: VideoDecoder? = null
    private var demo: DemoRunner? = null
    private var calibration: Calibration = app.calibration.state.value
    private var panels = Panels.ALL
    private var speed = 1f
    private var paused = false
    private var userSeeking = false
    private var showRegions = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val isDemo = intent.getBooleanExtra(EXTRA_DEMO, false)
        val demoScenario = if (isDemo) DemoScenario() else null
        if (demoScenario != null) calibration = demoScenario.calibration

        view = ReplayView(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(column(8) {
            info = text("", 12f)
            seek = SeekBar(context).also { addView(it) }
            row {
                button("⏯", 1f) { paused = !paused; decoder?.paused = paused; demo?.paused = paused }
                button("Step", 1f) { paused = true; decoder?.paused = true; decoder?.step(); demo?.paused = true; demo?.step() }
                val sp = button("1×", 1f) {}
                sp.setOnClickListener { speed = when (speed) { 0.25f -> 0.5f; 0.5f -> 1f; 1f -> 2f; 2f -> 4f; else -> 0.25f }
                    sp.text = "${if (speed < 1f) speed.toString() else speed.toInt().toString()}×"; decoder?.speed = speed; demo?.speed = speed }
                val rb = button("Regions", 1f) {}
                rb.setOnClickListener { showRegions = !showRegions; view.invalidate() }
                val pb = button("Panels: all", 1f) {}
                pb.setOnClickListener { panels = Panels.entries[(panels.ordinal + 1) % Panels.entries.size]; pb.text = "Panels: ${panels.name.lowercase()}"; view.invalidate() }
            }
            val decks = listOf("Deck: auto-detect") + app.decks.snapshot().map { it.name }
            val spinner = Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, decks)
                val active = app.settings.activeDeckId
                setSelection(app.decks.snapshot().indexOfFirst { it.id == active }.let { if (it < 0) 0 else it + 1 })
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        val deckId = if (pos == 0) null else app.decks.snapshot()[pos - 1].id
                        app.settings.activeDeckId = deckId
                        pipeline?.setManualDeck(deckId)
                    }
                    override fun onNothingSelected(p: AdapterView<*>?) {}
                }
            }
            addView(spinner)
        })
        setContentView(root)

        val (detector, msg) = demoScenario?.let { it.detector to "Demo: scripted detector" } ?: app.models.loadDetector()
        info.text = msg
        val pipe = FramePipeline(detector, calibration = calibration, persistLearning = demoScenario == null,
            autoLearn = demoScenario == null,
            onOutput = { out, frame -> view.publish(frame, out) })
        pipeline = pipe

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(s: SeekBar?) { userSeeking = true }
            override fun onStopTrackingTouch(s: SeekBar?) { userSeeking = false; decoder?.seek(s!!.progress.toLong()); demo?.seek(s!!.progress.toLong()) }
        })
        val onProgress: (Long, Long) -> Unit = { pos, dur ->
            runOnUiThread { if (!userSeeking) { seek.max = dur.toInt().coerceAtLeast(1); seek.progress = pos.toInt() } }
        }
        if (demoScenario != null) {
            demo = DemoRunner(demoScenario, { f, stepping -> pipe.offer(f, blocking = stepping) }, onProgress).also { it.start() }
        } else {
            val uri = intent.data ?: run { finish(); return }
            decoder = VideoDecoder(this, uri, { f, stepping -> pipe.offer(f, blocking = stepping) }, onProgress, {
                runOnUiThread { info.text = "${info.text}\nEnd of recording." }
            }).also { it.start() }
        }
    }

    override fun onDestroy() {
        decoder?.close(); demo?.close(); pipeline?.close()
        super.onDestroy()
    }

    /** Plays the synthetic DemoScenario at 10 fps with the same controls as a video. */
    private class DemoRunner(
        private val s: DemoScenario,
        private val sink: (RgbaFrame, Boolean) -> Unit,
        private val onProgress: (Long, Long) -> Unit,
    ) : Closeable {
        @Volatile var paused = false
        @Volatile var speed = 1f
        @Volatile private var steps = 0
        @Volatile private var t = 0L
        @Volatile private var running = true
        private val thread = Thread({
            while (running) {
                if (paused && steps == 0) { Thread.sleep(15); continue }
                val stepping = paused
                sink(s.frame(t), stepping)
                onProgress(t, s.durationMs)
                if (stepping) steps--
                t += 100
                if (t > s.durationMs) t = 0
                if (!stepping) Thread.sleep((100 / speed).toLong())
            }
        }, "ra-demo")
        fun start() = thread.start()
        fun step() { steps++ }
        fun seek(ms: Long) { t = ms }
        override fun close() { running = false; thread.join(500) }
    }

    /** Draws the latest frame (fit-centre) plus the overlay layers on top. */
    private inner class ReplayView(ctx: Context) : View(ctx) {
        private val renderer = OverlayRenderer(app.catalog, resources.displayMetrics.density)
        private val lock = Any()
        private var bmp: Bitmap? = null
        private var spare: Bitmap? = null
        private var out: AdvisorOutput? = null
        private var viewport: dev.royaladvisor.core.model.IRect? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { invalidate() }
        }

        init { setBackgroundColor(Color.BLACK) }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
        override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

        /** Called on the vision thread. Double-buffered bitmaps avoid allocation per frame. */
        fun publish(f: RgbaFrame, o: AdvisorOutput) {
            val b = FrameConvert.toBitmap(f, spare)
            val vp = pipeline?.vision?.viewport(f)
            synchronized(lock) { spare = bmp; bmp = b; out = o; viewport = vp }
            postInvalidateOnAnimation()
        }

        override fun onDraw(c: Canvas) {
            val (b, o, vp) = synchronized(lock) { Triple(bmp, out, viewport) }
            b ?: return
            val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
            val dw = b.width * s; val dh = b.height * s
            val ox = (width - dw) / 2; val oy = (height - dh) / 2
            c.drawBitmap(b, Rect(0, 0, b.width, b.height), RectF(ox, oy, ox + dw, oy + dh), paint)
            if (o != null && vp != null) {
                renderer.draw(c, o, pipeline?.vision?.calibration ?: calibration, vp, s, s, ox, oy, panels, anim.animatedValue as Float,
                    showDiag = true, showRegions = showRegions)
            }
        }
    }

    companion object { const val EXTRA_DEMO = "demo" }
}
