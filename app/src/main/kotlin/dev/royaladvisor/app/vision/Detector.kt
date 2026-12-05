package dev.royaladvisor.app.vision

import android.content.Context
import android.net.Uri
import android.util.Log
import dev.royaladvisor.core.constants.GameConstants
import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.Detection
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.vision.Detector
import dev.royaladvisor.core.vision.NoDetector
import dev.royaladvisor.core.vision.RgbaFrame
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * Detector source, in priority order:
 *  1. a model the user imported (`filesDir/model/model.tflite` + `labels.txt`);
 *  2. the built-in model shipped in assets (`assets/detector/`), trained with tools/detector on the public
 *     Clash-Royale-Detection-Dataset; absent when the APK was built without it.
 * Labels are catalog card keys; the side (mine / enemy) comes from the health-bar colour, not the model.
 */
class ModelStore(private val ctx: Context) {
    private val dir = File(ctx.filesDir, "model").apply { mkdirs() }
    val modelFile = File(dir, "model.tflite")
    val labelsFile = File(dir, "labels.txt")
    private val bundledDir = File(ctx.filesDir, "model-bundled")

    /** A user-imported model is present. */
    val installed get() = modelFile.exists() && labelsFile.exists()

    /** The APK carries a built-in model. */
    val bundled: Boolean by lazy { runCatching { ctx.assets.list(ASSET_DIR)?.toSet()?.containsAll(listOf("model.tflite", "labels.txt")) == true }.getOrDefault(false) }

    val description get() = when {
        installed -> "imported model"
        bundled -> "built-in model"
        else -> "none (health-bar fallback in live mode)"
    }

    fun import(uri: Uri, target: File) {
        ctx.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    /** Removes the imported model; the built-in one (if any) takes over again. */
    fun remove() { modelFile.delete(); labelsFile.delete() }

    /** Copies the asset model to a file once per app version (the interpreter memory-maps a file). */
    private fun bundledFiles(): Pair<File, File>? {
        if (!bundled) return null
        val stamp = File(bundledDir, "version")
        val ver = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode.toString() }.getOrDefault("0")
        val m = File(bundledDir, "model.tflite"); val l = File(bundledDir, "labels.txt")
        if (!m.exists() || !l.exists() || !stamp.exists() || stamp.readText() != ver) {
            bundledDir.mkdirs()
            for ((name, f) in listOf("model.tflite" to m, "labels.txt" to l))
                ctx.assets.open("$ASSET_DIR/$name").use { i -> f.outputStream().use { i.copyTo(it) } }
            stamp.writeText(ver)
        }
        return m to l
    }

    /** Returns NoDetector when no model is available or it fails validation. */
    fun loadDetector(): Pair<Detector, String> {
        val (model, labelsF, kind) = when {
            installed -> Triple(modelFile, labelsFile, "Imported")
            else -> bundledFiles()?.let { Triple(it.first, it.second, "Built-in") }
                ?: return NoDetector to "No detector model (live mode falls back to health-bar detection)."
        }
        return try {
            val labels = labelsF.readLines().map { it.trim() }.filter { it.isNotEmpty() }
            val d = TfliteDetector(model, labels)
            d to "$kind detector: ${labels.size} classes, ${d.inputSize}px, ${if (d.usingGpu) "GPU" else "CPU"}"
        } catch (t: Throwable) {
            Log.e("RA", "model load failed", t)
            NoDetector to "Model failed to load: ${t.message}"
        }
    }

    companion object { const val ASSET_DIR = "detector" }
}

/**
 * YOLOv8-style TFLite detector. Output [1, 4+C, N] (or transposed [1, N, 4+C]); boxes cx,cy,w,h either
 * normalised (0..1) or in input pixels; detected at load time from the tensor shape and at run time from
 * the value range. Class-aware NMS at IoU 0.45.
 */
class TfliteDetector(model: File, private val labels: List<String>) : Detector, Closeable {
    private val gpu: GpuDelegate?
    private val interpreter: Interpreter
    val inputSize: Int
    private val channelsFirst: Boolean
    private lateinit var planes: FloatArray
    private val inputType: DataType
    private val input: ByteBuffer
    private val outShape: IntArray
    private val transposed: Boolean
    private val out: Array<Array<FloatArray>>
    val usingGpu: Boolean
    override val available = true

    init {
        val opts = Interpreter.Options().setNumThreads(4)
        var g: GpuDelegate? = null
        try {
            val compat = CompatibilityList()
            if (compat.isDelegateSupportedOnThisDevice) { g = GpuDelegate(compat.bestOptionsForThisDevice); opts.addDelegate(g) }
        } catch (t: Throwable) { g = null }
        gpu = g; usingGpu = g != null
        interpreter = Interpreter(map(model), opts)
        val inT = interpreter.getInputTensor(0)
        val inShape = inT.shape()   // [1, H, W, 3] (TF/onnx2tf export) or [1, 3, H, W] (LiteRT-Torch export)
        require(inShape.size == 4) { "unexpected input shape ${inShape.contentToString()}" }
        channelsFirst = inShape[1] == 3 && inShape[2] == inShape[3]
        require(channelsFirst || (inShape[3] == 3 && inShape[1] == inShape[2])) { "unexpected input shape ${inShape.contentToString()}" }
        inputSize = if (channelsFirst) inShape[2] else inShape[1]
        inputType = inT.dataType()
        val bytesPerChannel = if (inputType == DataType.FLOAT32) 4 else 1
        input = ByteBuffer.allocateDirect(inputSize * inputSize * 3 * bytesPerChannel).order(ByteOrder.nativeOrder())
        require(interpreter.getOutputTensor(0).dataType() == DataType.FLOAT32) {
            "quantized output tensors are not supported: export with float32 outputs (int8 weights are fine)"
        }
        outShape = interpreter.getOutputTensor(0).shape()
        require(outShape.size == 3 && outShape[0] == 1) { "unexpected output shape ${outShape.contentToString()}" }
        transposed = when {
            outShape[1] == 4 + labels.size -> false
            outShape[2] == 4 + labels.size -> true
            else -> error("model has ${outShape.contentToString()} outputs but labels.txt has ${labels.size} classes (need 4+C)")
        }
        out = Array(1) { Array(outShape[1]) { FloatArray(outShape[2]) } }
    }

    private fun map(f: File): MappedByteBuffer = FileInputStream(f).use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length()) }

    override fun detect(frame: RgbaFrame, roi: IRect): List<Detection> {
        val r = roi.clampTo(frame.width, frame.height)
        if (r.isEmpty) return emptyList()
        // Letterbox ROI into a square input.
        val scale = min(inputSize.toFloat() / r.width, inputSize.toFloat() / r.height)
        val nw = (r.width * scale).toInt(); val nh = (r.height * scale).toInt()
        val padX = (inputSize - nw) / 2; val padY = (inputSize - nh) / 2
        input.rewind()
        val q = inputType != DataType.FLOAT32
        val signed = inputType == DataType.INT8
        val plane = inputSize * inputSize
        if (channelsFirst && !q && (!::planes.isInitialized || planes.size != plane * 3)) planes = FloatArray(plane * 3)
        for (y in 0 until inputSize) for (x in 0 until inputSize) {
            val sx = x - padX; val sy = y - padY
            val c = if (sx in 0 until nw && sy in 0 until nh)
                frame.argb(r.left + (sx / scale).toInt().coerceAtMost(r.width - 1), r.top + (sy / scale).toInt().coerceAtMost(r.height - 1))
            else 0xFF727272.toInt()
            val rr = c shr 16 and 0xFF; val gg = c shr 8 and 0xFF; val bb = c and 0xFF
            if (q) {
                val off = if (signed) 128 else 0
                if (channelsFirst) {
                    val i = y * inputSize + x
                    input.put(i, (rr - off).toByte()); input.put(plane + i, (gg - off).toByte()); input.put(2 * plane + i, (bb - off).toByte())
                } else { input.put((rr - off).toByte()); input.put((gg - off).toByte()); input.put((bb - off).toByte()) }
            } else if (channelsFirst) {
                val i = y * inputSize + x
                planes[i] = rr / 255f; planes[plane + i] = gg / 255f; planes[2 * plane + i] = bb / 255f
            } else { input.putFloat(rr / 255f); input.putFloat(gg / 255f); input.putFloat(bb / 255f) }
        }
        input.rewind()
        if (channelsFirst && !q) { input.asFloatBuffer().put(planes); input.rewind() }
        interpreter.run(input, out)

        val o = out[0]
        val n = if (transposed) outShape[1] else outShape[2]
        fun v(ch: Int, i: Int) = if (transposed) o[i][ch] else o[ch][i]
        var maxCoord = 0f
        for (i in 0 until min(n, 64)) maxCoord = max(maxCoord, max(v(0, i), v(1, i)))
        val coordScale = if (maxCoord <= 2f) inputSize.toFloat() else 1f

        val raw = ArrayList<Detection>()
        for (i in 0 until n) {
            var best = -1; var bs = 0f
            for (c in labels.indices) { val s = v(4 + c, i); if (s > bs) { bs = s; best = c } }
            if (best < 0 || bs < GameConstants.DET_SCORE_MIN) continue
            val cx = v(0, i) * coordScale; val cy = v(1, i) * coordScale
            val w = v(2, i) * coordScale; val h = v(3, i) * coordScale
            // back to frame pixels
            val l = (cx - w / 2 - padX) / scale + r.left; val t = (cy - h / 2 - padY) / scale + r.top
            val rr = (cx + w / 2 - padX) / scale + r.left; val b = (cy + h / 2 - padY) / scale + r.top
            raw += Detection(labels[best], Box(l, t, rr, b), bs)
        }
        return nms(raw, GameConstants.NMS_IOU)
    }

    private fun nms(d: List<Detection>, iou: Float): List<Detection> {
        val keep = ArrayList<Detection>()
        for ((_, group) in d.groupBy { it.label }) {
            val sorted = group.sortedByDescending { it.score }.toMutableList()
            while (sorted.isNotEmpty()) {
                val top = sorted.removeAt(0); keep += top
                sorted.removeAll { it.box.iou(top.box) > iou }
            }
        }
        return keep
    }

    override fun close() { interpreter.close(); gpu?.close() }
}
