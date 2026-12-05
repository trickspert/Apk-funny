package dev.royaladvisor.app.capture

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import dev.royaladvisor.core.vision.RgbaFrame
import java.io.Closeable

/**
 * REPLAY_MODE source: decodes a local video with MediaCodec (ByteBuffer mode + getOutputImage, which is
 * supported for every decoder via COLOR_FormatYUV420Flexible) and paces frames by PTS / speed.
 * Supports pause, single-step, speed and seek. Runs on its own thread.
 */
class VideoDecoder(
    private val ctx: Context,
    private val uri: Uri,
    private val sink: (RgbaFrame, stepping: Boolean) -> Unit,
    private val onProgress: (posMs: Long, durMs: Long) -> Unit,
    private val onEnd: () -> Unit,
) : Closeable {
    @Volatile var speed = 1f
    @Volatile var paused = false
    @Volatile private var stepRequests = 0
    @Volatile private var seekToMs = -1L
    @Volatile private var running = true
    var durationMs = 0L; private set
    private var thread: Thread? = null

    fun start() {
        thread = Thread({ runCatching { loop() }.onFailure { Log.e("RA", "decoder", it) }; onEnd() }, "ra-decoder").apply { start() }
    }

    fun step() { stepRequests++ }
    fun seek(ms: Long) { seekToMs = ms }

    private fun loop() {
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ?: error("no video track")
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        durationMs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) / 1000 else 0
        val rotation = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
        val mime = fmt.getString(MediaFormat.KEY_MIME)!!
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(fmt, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var wallStart = -1L; var ptsStart = -1L
        try {
            while (running) {
                val seek = seekToMs
                if (seek >= 0) {
                    seekToMs = -1
                    ex.seekTo(seek * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    codec.flush(); inputDone = false; wallStart = -1
                }
                if (paused && stepRequests == 0) { Thread.sleep(15); wallStart = -1; continue }
                if (!inputDone) {
                    val ii = codec.dequeueInputBuffer(5_000)
                    if (ii >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(ii)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 5_000)
                if (oi < 0) continue
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { codec.releaseOutputBuffer(oi, false); break }
                val ptsMs = info.presentationTimeUs / 1000
                val stepping = paused
                if (!stepping) {
                    if (wallStart < 0) { wallStart = SystemClock.elapsedRealtime(); ptsStart = ptsMs }
                    val due = wallStart + ((ptsMs - ptsStart) / speed).toLong()
                    val wait = due - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait)
                }
                val img = codec.getOutputImage(oi)
                if (img != null) {
                    try {
                        val (w, h) = FrameConvert.fit(img.cropRect.width(), img.cropRect.height())
                        var f = FrameConvert.fromYuvImage(img, w, h, ptsMs)
                        if (rotation != 0) f = rotate(f, rotation)
                        sink(f, stepping)
                    } finally { img.close() }
                }
                codec.releaseOutputBuffer(oi, false)
                if (stepping && stepRequests > 0) stepRequests--
                onProgress(ptsMs, durationMs)
            }
        } finally {
            runCatching { codec.stop() }; codec.release(); ex.release()
        }
    }

    private fun rotate(f: RgbaFrame, deg: Int): RgbaFrame {
        val w = f.width; val h = f.height
        return when ((deg % 360 + 360) % 360) {
            90 -> RgbaFrame(h, w, IntArray(w * h).also { o -> for (y in 0 until h) for (x in 0 until w) o[x * h + (h - 1 - y)] = f.px[y * w + x] }, f.tMs)
            180 -> RgbaFrame(w, h, IntArray(w * h) { f.px[w * h - 1 - it] }, f.tMs)
            270 -> RgbaFrame(h, w, IntArray(w * h).also { o -> for (y in 0 until h) for (x in 0 until w) o[(w - 1 - x) * h + y] = f.px[y * w + x] }, f.tMs)
            else -> f
        }
    }

    override fun close() { running = false; thread?.join(1500) }
}
