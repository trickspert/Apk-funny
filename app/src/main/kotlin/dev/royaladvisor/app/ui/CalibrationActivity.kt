package dev.royaladvisor.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.royaladvisor.app.RoyalAdvisorApp
import dev.royaladvisor.app.capture.FrameConvert
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.model.TowerSlot
import dev.royaladvisor.core.vision.Calibration
import dev.royaladvisor.core.vision.FRect
import dev.royaladvisor.core.vision.HandMatcher
import dev.royaladvisor.core.vision.LayoutProfile
import dev.royaladvisor.core.vision.RgbaFrame
import dev.royaladvisor.core.vision.ViewportDetector
import dev.royaladvisor.core.vision.hsv
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Calibration on the user's own recording (docs §10.4):
 *  - drag a box for each ROI,
 *  - capture hand-card templates (assign each slot a card),
 *  - learn the elixir / tower-bar colours.
 * Everything is stored in app-private storage; nothing ships with the APK.
 */
class CalibrationActivity : AppCompatActivity() {
    private val app get() = RoyalAdvisorApp.instance
    private val retriever = MediaMetadataRetriever()
    private lateinit var calView: CalibView
    private lateinit var info: TextView
    private var frame: RgbaFrame? = null
    private var bitmap: Bitmap? = null
    private var vp = IRect(0, 0, 1, 1)
    private var cal: Calibration = app.calibration.state.value
    private var layout: LayoutProfile = cal.layout
    private var target = 0
    private var isImage = false
    private var imageUri: android.net.Uri? = null

    private val targets: List<String> = listOf("Arena", "Hand 1", "Hand 2", "Hand 3", "Hand 4", "Next card", "Elixir bar", "Elixir digit", "Timer") +
        TowerSlot.entries.map { "Tower ${it.name.lowercase()}" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data ?: run { finish(); return }
        val mime = contentResolver.getType(uri) ?: ""
        isImage = mime.startsWith("image/") || uri.path?.endsWith(".png") == true || uri.path?.endsWith(".jpg") == true
        val durMs = if (isImage) 0L else {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        }
        imageUri = uri

        calView = CalibView(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(calView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(column(8) {
            info = text("Scrub to a frame inside a match. Pick a region, then drag a box on the image.", 12f)
            val seek = SeekBar(context).apply { max = durMs.toInt().coerceAtLeast(1) }
            if (!isImage) addView(seek)
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {}
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) { loadFrame(s!!.progress.toLong()) }
            })
            val sp = Spinner(context).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, targets)
                onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) { target = pos; calView.invalidate() }
                    override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
                }
            }
            addView(sp)
            row {
                button("Auto-find", 1f) { autoFind() }
                button("Capture hand", 1f) { captureHandDialog() }
                button("Learn colours", 1f) { learnColours() }
            }
            row {
                button("Save", 1f) { save() }
                button("Clear templates", 1f) { cal = cal.copy(handTemplates = emptyList()); app.calibration.save(cal.copy(layout = layout)); status() }
            }
        })
        setContentView(root)
        loadFrame(durMs / 2)
    }

    override fun onDestroy() { runCatching { retriever.release() }; super.onDestroy() }

    private fun loadFrame(ms: Long) {
        lifecycleScope.launch(Dispatchers.IO) {
            val b = runCatching {
                if (isImage) contentResolver.openInputStream(imageUri!!)!!.use { android.graphics.BitmapFactory.decodeStream(it) }
                else if (Build.VERSION.SDK_INT >= 27) retriever.getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST, 720, 1600)
                else retriever.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
            }.getOrNull() ?: return@launch
            val f = FrameConvert.fromBitmap(b, ms)
            val v = ViewportDetector().viewport(f)
            withContext(Dispatchers.Main) { bitmap = b; frame = f; vp = v; calView.invalidate(); status() }
        }
    }

    private fun rectFor(i: Int): FRect = when (i) {
        0 -> layout.arena
        in 1..4 -> layout.handSlots[i - 1]
        5 -> layout.nextSlot
        6 -> layout.elixirBar
        7 -> layout.elixirDigit
        8 -> layout.timer
        else -> layout.towers.getValue(TowerSlot.entries[i - 9])
    }

    private fun setRect(i: Int, r: FRect) {
        layout = when (i) {
            0 -> layout.copy(arena = r)
            in 1..4 -> layout.copy(handSlots = layout.handSlots.toMutableList().also { it[i - 1] = r })
            5 -> layout.copy(nextSlot = r)
            6 -> layout.copy(elixirBar = r)
            7 -> layout.copy(elixirDigit = r)
            8 -> layout.copy(timer = r)
            else -> layout.copy(towers = layout.towers + (TowerSlot.entries[i - 9] to r))
        }
    }

    private fun captureHandDialog() {
        val f = frame ?: return
        val decks = app.decks.snapshot()
        if (decks.isEmpty()) { Toast.makeText(this, "Add a deck first", Toast.LENGTH_SHORT).show(); return }
        val ctx = this
        var deckIdx = 0
        val spinners = ArrayList<Spinner>()
        val content = column(8) {
            text("Deck:")
            val deckSp = Spinner(context).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, decks.map { it.name }) }
            addView(deckSp)
            fun fill() {
                val names = listOf("(skip)") + decks[deckIdx].cards.map { app.catalog.name(CardId(it)) }
                spinners.forEach { it.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, names) }
            }
            deckSp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) { deckIdx = pos; fill() }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
            listOf("Slot 1", "Slot 2", "Slot 3", "Slot 4", "Next").forEach { label ->
                text(label, 13f)
                spinners += Spinner(context).also { addView(it) }
            }
            fill()
        }
        AlertDialog.Builder(this).setTitle("Which card is in each slot?").setView(scroll(content))
            .setPositiveButton("Capture") { _, _ ->
                val deck = decks[deckIdx]
                val rects = layout.handSlots + layout.nextSlot
                val newT = spinners.mapIndexedNotNull { i, s ->
                    val pos = s.selectedItemPosition
                    if (pos <= 0) null else HandMatcher.template(CardId(deck.cards[pos - 1]), f, rects[i].toPixels(vp))
                }
                cal = cal.copy(handTemplates = cal.handTemplates + newT)
                app.calibration.save(cal.copy(layout = layout))
                Toast.makeText(this, "Captured ${newT.size} templates", Toast.LENGTH_SHORT).show()
                status()
            }.setNegativeButton("Cancel", null).show()
    }

    /** Dominant saturated hue inside a rect: elixir bar → elixirHue, my/enemy tower bars → bar hues. */
    private fun learnColours() {
        val f = frame ?: return
        fun peakHue(r: IRect): Float? {
            val hist = IntArray(36); val t = FloatArray(3)
            val rr = r.clampTo(f.width, f.height)
            for (y in rr.top until rr.bottom) for (x in rr.left until rr.right) {
                hsv(f.argb(x, y), t)
                if (t[1] > 0.4f && t[2] > 0.4f) hist[(t[0] / 10).toInt().coerceIn(0, 35)]++
            }
            val i = hist.indices.maxBy { hist[it] }
            return if (hist[i] < 10) null else i * 10f + 5f
        }
        val e = peakHue(layout.elixirBar.toPixels(vp))
        val my = peakHue(layout.towers.getValue(TowerSlot.MY_LEFT).toPixels(vp))
        val en = peakHue(layout.towers.getValue(TowerSlot.ENEMY_LEFT).toPixels(vp))
        cal = cal.copy(elixirHue = e ?: cal.elixirHue, myBarHue = my ?: cal.myBarHue, enemyBarHue = en ?: cal.enemyBarHue)
        Toast.makeText(this, "elixir ${e ?: "?"}°, my bar ${my ?: "?"}°, enemy bar ${en ?: "?"}° (needs a partly filled bar and damaged towers)", Toast.LENGTH_LONG).show()
        status()
    }

    /** Same bar-anchored auto layout the live engine uses; refine boxes by dragging afterwards. */
    private fun autoFind() {
        val f = frame ?: return
        val r = dev.royaladvisor.core.vision.AutoLayout.find(f, vp, layout)
        if (r == null) { Toast.makeText(this, "Elixir bar not found: pick a frame inside a match with ≥2 elixir", Toast.LENGTH_LONG).show(); return }
        layout = r.layout; cal = cal.copy(elixirHue = r.elixirHue)
        calView.invalidate(); status()
        Toast.makeText(this, "Found (confidence ${(r.confidence * 100).toInt()}%). Check the boxes, then Save.", Toast.LENGTH_LONG).show()
    }

    private fun save() {
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        layout = layout.copy(source = "calibrated:${Build.MODEL}:$stamp")
        cal = cal.copy(layout = layout)
        app.calibration.save(cal)
        Toast.makeText(this, "Calibration saved", Toast.LENGTH_SHORT).show()
        status()
    }

    private fun status() {
        info.text = "Viewport ${vp.width}x${vp.height} · ${cal.handTemplates.size} templates (${cal.handTemplates.map { it.card }.toSet().size} cards) · " +
            "elixir hue ${cal.elixirHue.toInt()}° · ${layout.source}"
    }

    /** Shows the frame + ROI boxes; dragging draws a new box for the selected ROI. Own UI, not the overlay. */
    @SuppressLint("ClickableViewAccessibility")
    private inner class CalibView(ctx: Context) : View(ctx) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
        private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 11f * resources.displayMetrics.density }
        private var s = 1f; private var ox = 0f; private var oy = 0f
        private var dragStart: Pair<Float, Float>? = null
        private var dragNow: Pair<Float, Float>? = null

        init {
            setBackgroundColor(Color.BLACK)
            setOnTouchListener { _, e ->
                val b = bitmap ?: return@setOnTouchListener false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { dragStart = e.x to e.y; dragNow = dragStart }
                    MotionEvent.ACTION_MOVE -> dragNow = e.x to e.y
                    MotionEvent.ACTION_UP -> {
                        val a = dragStart ?: return@setOnTouchListener true
                        val l = ((minOf(a.first, e.x) - ox) / s).toInt().coerceIn(0, b.width)
                        val t = ((minOf(a.second, e.y) - oy) / s).toInt().coerceIn(0, b.height)
                        val r = ((maxOf(a.first, e.x) - ox) / s).toInt().coerceIn(0, b.width)
                        val bt = ((maxOf(a.second, e.y) - oy) / s).toInt().coerceIn(0, b.height)
                        if (r - l >= 3 && bt - t >= 2) setRect(target, FRect.fromPixels(IRect(l, t, r, bt), vp))
                        dragStart = null; dragNow = null
                    }
                }
                invalidate(); true
            }
        }

        override fun onDraw(c: Canvas) {
            val b = bitmap ?: return
            s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
            ox = (width - b.width * s) / 2; oy = (height - b.height * s) / 2
            c.drawBitmap(b, Rect(0, 0, b.width, b.height), RectF(ox, oy, ox + b.width * s, oy + b.height * s), null)
            targets.indices.forEach { i ->
                val r = rectFor(i).toPixels(vp)
                p.color = if (i == target) Color.YELLOW else Color.argb(160, 0, 220, 255)
                p.strokeWidth = if (i == target) 4f else 2f
                val rf = RectF(ox + r.left * s, oy + r.top * s, ox + r.right * s, oy + r.bottom * s)
                c.drawRect(rf, p)
                if (i == target) c.drawText(targets[i], rf.left, rf.top - 4, tp)
            }
            val a = dragStart; val n = dragNow
            if (a != null && n != null) { p.color = Color.MAGENTA; c.drawRect(minOf(a.first, n.first), minOf(a.second, n.second), maxOf(a.first, n.first), maxOf(a.second, n.second), p) }
        }
    }
}
