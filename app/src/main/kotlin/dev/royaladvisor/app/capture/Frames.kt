package dev.royaladvisor.app.capture

import android.graphics.Bitmap
import android.media.Image
import dev.royaladvisor.app.RoyalAdvisorApp
import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.pipeline.AdvisorCore
import dev.royaladvisor.core.pipeline.AdvisorOutput
import dev.royaladvisor.core.vision.Calibration
import dev.royaladvisor.core.vision.Detector
import dev.royaladvisor.core.vision.RgbaFrame
import dev.royaladvisor.core.vision.VisionEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/** Image / Bitmap → [RgbaFrame]. All conversions copy, so the source can be released immediately. */
object FrameConvert {
    /** Keep aspect ratio, short side = 720 (or smaller if the source is smaller). */
    fun fit(w: Int, h: Int, shortSide: Int = 720): Pair<Int, Int> {
        val s = minOf(1f, shortSide.toFloat() / minOf(w, h))
        fun even(v: Float) = max(2, (v.roundToInt() / 2) * 2)
        return even(w * s) to even(h * s)
    }

    /** RGBA_8888 ImageReader image (rowStride-safe). Image is RGBA in memory; frame wants ARGB ints. */
    fun fromRgbaImage(img: Image, tMs: Long, reuse: IntArray? = null): RgbaFrame {
        val plane = img.planes[0]
        val w = img.width; val h = img.height
        val ps = plane.pixelStride; val rs = plane.rowStride
        val buf = plane.buffer
        val px = reuse?.takeIf { it.size == w * h } ?: IntArray(w * h)
        val row = ByteArray(rs)
        for (y in 0 until h) {
            buf.position(y * rs)
            buf.get(row, 0, minOf(rs, buf.remaining()))
            var o = y * w
            var i = 0
            for (x in 0 until w) {
                val r = row[i].toInt() and 0xFF; val g = row[i + 1].toInt() and 0xFF; val b = row[i + 2].toInt() and 0xFF
                px[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                i += ps
            }
        }
        return RgbaFrame(w, h, px, tMs)
    }

    /** YUV_420_888 decoder image → ARGB, nearest-neighbour scaled to (dw, dh), honouring cropRect. */
    fun fromYuvImage(img: Image, dw: Int, dh: Int, tMs: Long): RgbaFrame {
        val crop = img.cropRect
        val sw = crop.width(); val sh = crop.height()
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
        val yRs = yP.rowStride; val yPs = yP.pixelStride
        val uRs = uP.rowStride; val uPs = uP.pixelStride
        val vRs = vP.rowStride; val vPs = vP.pixelStride
        val px = IntArray(dw * dh)
        val xs = IntArray(dw) { crop.left + it * sw / dw }
        for (dy in 0 until dh) {
            val sy = crop.top + dy * sh / dh
            val yRow = sy * yRs; val uvRowU = (sy / 2) * uRs; val uvRowV = (sy / 2) * vRs
            var o = dy * dw
            for (dx in 0 until dw) {
                val sx = xs[dx]
                val yy = (yB.get(yRow + sx * yPs).toInt() and 0xFF) - 16
                val u = (uB.get(uvRowU + (sx / 2) * uPs).toInt() and 0xFF) - 128
                val v = (vB.get(uvRowV + (sx / 2) * vPs).toInt() and 0xFF) - 128
                val c = 1192 * max(0, yy)
                val r = ((c + 1634 * v) shr 10).coerceIn(0, 255)
                val g = ((c - 833 * v - 400 * u) shr 10).coerceIn(0, 255)
                val b = ((c + 2066 * u) shr 10).coerceIn(0, 255)
                px[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return RgbaFrame(dw, dh, px, tMs)
    }

    fun fromBitmap(bmp: Bitmap, tMs: Long): RgbaFrame {
        val b = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return RgbaFrame(b.width, b.height, px, tMs)
    }

    fun toBitmap(f: RgbaFrame, reuse: Bitmap?): Bitmap {
        val b = reuse?.takeIf { it.width == f.width && it.height == f.height && it.isMutable }
            ?: Bitmap.createBitmap(f.width, f.height, Bitmap.Config.ARGB_8888)
        b.setPixels(f.px, 0, f.width, 0, 0, f.width, f.height)
        return b
    }
}

/** Panel visibility, cycled by the bubble or notification. */
enum class Panels { ALL, ELIXIR_OPP, ELIXIR_ONLY, OFF }

/** In-process bus between the capture pipeline and the overlay service (live mode). */
object LiveBus {
    val output = MutableStateFlow<AdvisorOutput?>(null)
    val panels = MutableStateFlow(Panels.ALL)
    val status = MutableStateFlow("idle")
    /** Rects (frame pixels) the overlay drew last frame; masked out before analysis (docs §9.5). */
    @Volatile var drawnRects: List<Box> = emptyList()
    /** Draw ROI boxes + raw readings (setup check). */
    val showRegions = MutableStateFlow(false)
    /** Save the next analysed frame as a calibration snapshot. */
    @Volatile var snapshotRequested = false
}

/**
 * Single-thread analysis with drop-if-busy. Frames arrive from any thread; if the worker is still on the
 * previous frame, the new one is dropped (and counted). Step mode passes blocking = true.
 */
/** A hand card the live enroller saw but couldn't name yet. */
class TeachHand(val clusterId: Int, val hash: Long, val patch: FloatArray, val thumb: IntArray, val w: Int, val h: Int, val costEstimate: Int?)

/** An enemy unit crop the health-bar detector couldn't identify yet. */
class TeachUnit(val id: Long, val patch: FloatArray, val hist: FloatArray, val thumb: IntArray, val w: Int, val h: Int)

/** In-process store for the Teach screen. Labels go straight into the persisted calibration. */
object TeachStore {
    val hands = MutableStateFlow<List<TeachHand>>(emptyList())
    val units = MutableStateFlow<List<TeachUnit>>(emptyList())

    fun labelHand(item: TeachHand, card: String) {
        val app = RoyalAdvisorApp.instance
        app.calibration.update { c ->
            c.copy(handTemplates = c.handTemplates + dev.royaladvisor.core.vision.HandTemplate(card, item.hash, item.patch.toList()))
        }
        hands.value = hands.value.filterNot { it.clusterId == item.clusterId }
        dismissedHands += item.clusterId
    }

    fun labelUnit(item: TeachUnit, card: String) {
        RoyalAdvisorApp.instance.calibration.update { c ->
            c.copy(unitExemplars = c.unitExemplars + dev.royaladvisor.core.vision.UnitExemplar(card, item.patch.toList(), item.hist.toList()))
        }
        discardUnit(item)
    }

    fun discardUnit(item: TeachUnit) { units.value = units.value.filterNot { it.id == item.id }; dismissedUnits += item.id }

    internal val dismissedHands = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    internal val dismissedUnits = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
}

/**
 * Single-thread analysis with drop-if-busy. Frames arrive from any thread; if the worker is still on the
 * previous frame, the new one is dropped (and counted). Step mode passes blocking = true.
 * With [autoLearn] (live and real recordings): auto-layout, live hand learning, health-bar unit detection;
 * everything learned is persisted to the calibration store.
 */
class FramePipeline(
    detector: Detector,
    private val maskRects: () -> List<Box> = { emptyList() },
    calibration: Calibration = RoyalAdvisorApp.instance.calibration.state.value,
    private val persistLearning: Boolean = true,
    autoLearn: Boolean = false,
    private val onOutput: (AdvisorOutput, RgbaFrame) -> Unit,
) : Closeable {
    private val app = RoyalAdvisorApp.instance
    val vision = VisionEngine(calibration, app.catalog, detector, autoLearn = autoLearn)
    val core = AdvisorCore(app.catalog, app.metaDb, vision, app.decks::snapshot)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "ra-vision").apply { priority = Thread.NORM_PRIORITY + 1 } }
    private val busy = AtomicBoolean(false)
    private val dropped = AtomicLong(0)
    private var lastDigitSave = 0L
    private var lastTeachPublish = 0L
    @Volatile private var closed = false
    @Volatile private var pendingCalibration: Calibration? = null
    private val calListener: kotlinx.coroutines.Job?

    init {
        app.settings.activeDeckId?.let { id -> app.decks.snapshot().firstOrNull { it.id == id }?.let { core.deckEngine.manualOverride = it } }
        core.onHandLearned = { templates ->
            if (persistLearning) app.calibration.update { c ->
                c.copy(handTemplates = c.handTemplates + templates.filter { t -> c.handTemplates.none { it.card == t.card && it.hash == t.hash } })
            }
        }
        // Labels from the Teach screen / calibration edits flow back into the running engine (applied on the worker).
        calListener = if (persistLearning) app.appScope.launch {
            app.calibration.state.collect { c -> if (c !== vision.calibration) pendingCalibration = c }
        } else null
    }

    fun setManualDeck(id: String?) {
        core.deckEngine.manualOverride = id?.let { i -> app.decks.snapshot().firstOrNull { it.id == i } }
    }

    fun offer(frame: RgbaFrame, blocking: Boolean = false): Boolean {
        if (closed) return false
        if (!busy.compareAndSet(false, true)) {
            if (!blocking) { dropped.incrementAndGet(); return false }
            while (!busy.compareAndSet(false, true)) Thread.sleep(2)
        }
        val task = Runnable {
            try {
                pendingCalibration?.let { c ->
                    pendingCalibration = null
                    // Keep a layout the engine found itself if the stored one is still the unverified default.
                    val keep = vision.calibration
                    vision.updateCalibration(if (!c.layoutCalibrated && keep.layoutCalibrated) c.copy(layout = keep.layout, elixirHue = keep.elixirHue) else c)
                }
                val masked = frame.masked(maskRects())
                val out = core.process(masked, dropped.get())
                onOutput(out, frame)
                persist(frame.tMs)
            } catch (t: Throwable) {
                android.util.Log.e("RA", "pipeline error", t)
            } finally { busy.set(false) }
        }
        if (blocking) worker.submit(task).get() else worker.execute(task)
        return true
    }

    private fun persist(t: Long) {
        if (!persistLearning) return
        if (vision.layoutAutoUpdated) {
            vision.layoutAutoUpdated = false
            val c = vision.calibration
            app.calibration.update { it.copy(layout = c.layout, elixirHue = c.elixirHue) }
        }
        if (kotlin.math.abs(t - lastTeachPublish) >= 2000) {
            lastTeachPublish = t
            TeachStore.hands.value = vision.enroller.clusters
                .filter { it.label == null && it.seen >= 5 && it.id !in TeachStore.dismissedHands }
                .map { TeachHand(it.id, it.hash, it.patch.copyOf(), it.thumb, it.thumbW, it.thumbH, it.costEstimate()) }
            vision.healthBars?.let { hb ->
                if (hb.unknownsChanged) {
                    hb.unknownsChanged = false
                    TeachStore.units.value = hb.unknowns.filter { it.id !in TeachStore.dismissedUnits }
                        .map { TeachUnit(it.id, it.patch, it.hist, it.thumb, it.w, it.h) }
                }
            }
        }
        if (kotlin.math.abs(t - lastDigitSave) < 5000) return
        lastDigitSave = t
        vision.exportDigitsIfDirty()?.let { d -> app.calibration.update { it.copy(digitTemplates = d) } }
    }

    override fun close() {
        closed = true
        calListener?.cancel()
        worker.shutdown()
    }
}
