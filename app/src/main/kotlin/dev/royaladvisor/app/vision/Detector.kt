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
 * The detector is not bundled: no trained model exists for this game. The user trains one on their own
 * replays (docs §10.5) and imports `model.tflite` + `labels.txt` here.
 */
class ModelStore(private val ctx: Context) {
    private val dir = File(ctx.filesDir, "model").apply { mkdirs() }
    val modelFile = File(dir, "model.tflite")
    val labelsFile = File(dir, "labels.txt")

    val installed get() = modelFile.exists() && labelsFile.exists()

    fun import(uri: Uri, target: File) {
        ctx.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    fun remove() { modelFile.delete(); labelsFile.delete() }

    /** Returns NoDetector when nothing is installed or the model fails validation. */
    fun loadDetector(): Pair<Detector, String> {
        if (!installed) return NoDetector to "No detector model imported (hand/elixir/timer still work)."
        return try {
            val labels = labelsFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }
            val d = TfliteDetector(modelFile, labels)
            d to "Detector loaded: ${labels.size} classes, ${d.inputSize}px, ${if (d.usingGpu) "GPU" else "CPU"}"
        } catch (t: Throwable) {
            Log.e("RA", "model load failed", t)
            NoDetector to "Model failed to load: ${t.message}"
        }
    }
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
        val inShape = inT.shape()   // [1, H, W, 3]
        require(inShape.size == 4 && inShape[3] == 3 && inShape[1] == inShape[2]) { "unexpected input shape ${inShape.contentToString()}" }
        inputSize = inShape[1]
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
        for (y in 0 until inputSize) for (x in 0 until inputSize) {
            val sx = x - padX; val sy = y - padY
            val c = if (sx in 0 until nw && sy in 0 until nh)
                frame.argb(r.left + (sx / scale).toInt().coerceAtMost(r.width - 1), r.top + (sy / scale).toInt().coerceAtMost(r.height - 1))
            else 0xFF727272.toInt()
            val rr = c shr 16 and 0xFF; val gg = c shr 8 and 0xFF; val bb = c and 0xFF
            if (q) {
                val off = if (signed) 128 else 0
                input.put((rr - off).toByte()); input.put((gg - off).toByte()); input.put((bb - off).toByte())
            }
            else { input.putFloat(rr / 255f); input.putFloat(gg / 255f); input.putFloat(bb / 255f) }
        }
        input.rewind()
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
