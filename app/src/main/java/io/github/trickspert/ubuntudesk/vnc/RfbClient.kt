package io.github.trickspert.ubuntudesk.vnc

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Receives decoded framebuffer data. Called on the client's reader thread. */
interface RfbListener {
    fun onConnected(width: Int, height: Int, name: String)
    fun onResize(width: Int, height: Int)
    /** [pixels] are opaque ARGB ints, row-major with [stride] ints per row. */
    fun onRect(x: Int, y: Int, w: Int, h: Int, pixels: IntArray, stride: Int)
    fun onCopyRect(srcX: Int, srcY: Int, x: Int, y: Int, w: Int, h: Int)
    fun onUpdateEnd()
    fun onBell() {}
    fun onClipboard(text: String) {}
    /** The server refused a [RfbClient.setDesktopSize] request (status from the RFB spec). */
    fun onResizeRefused(status: Int) {}
    fun onDisconnected(error: Throwable?)
}

class RfbException(message: String) : IOException(message)

/**
 * Minimal RFB 3.3/3.7/3.8 client for a VNC server on localhost (TigerVNC Xvnc).
 * Security: None only. Encodings: Raw, CopyRect, DesktopSize, ExtendedDesktopSize (so the client can
 * resize the remote screen with SetDesktopSize). Pixel format: 32 bpp, little endian,
 * R<<16 | G<<8 | B, which is Android's ARGB_8888 int layout once alpha is set.
 * The server renders the cursor into the framebuffer (no cursor pseudo-encoding).
 */
class RfbClient(private val listener: RfbListener) {

    @Volatile var width = 0; private set
    @Volatile var height = 0; private set
    @Volatile var desktopName = ""; private set
    /** True once the server announced ExtendedDesktopSize: [setDesktopSize] then works. */
    @Volatile var canResize = false; private set
    @Volatile private var screenId = 0L
    @Volatile private var screenFlags = 0L

    private var transport: java.io.Closeable? = null
    private lateinit var input: DataInputStream
    private lateinit var output: DataOutputStream
    private val writeLock = Any()
    @Volatile private var closed = false
    private var reader: Thread? = null
    /** All client->server messages go through one thread: callers may be on Android's UI thread. */
    private val sender: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rfb-writer").apply { isDaemon = true }
    }

    private var rawBytes = ByteArray(0)
    private var rawInts = IntArray(0)

    /** TCP (tests, host harness). Handshake on the calling thread, then the reader thread starts. */
    fun connect(host: String, port: Int, timeoutMs: Int = 5000) {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), timeoutMs)
        s.soTimeout = 0
        connect(s.getInputStream(), s.getOutputStream(), s)
    }

    /** Any byte stream, e.g. an Android LocalSocket on the server's Unix socket. */
    fun connect(inStream: InputStream, outStream: OutputStream, closeable: java.io.Closeable) {
        transport = closeable
        input = DataInputStream(BufferedInputStream(inStream, 1 shl 17))
        output = DataOutputStream(BufferedOutputStream(outStream, 8192))
        try {
            handshake()
        } catch (e: Throwable) {
            closeQuietly(); throw e
        }
        listener.onConnected(width, height, desktopName)
        reader = Thread({ readLoop() }, "rfb-reader").apply { isDaemon = true; start() }
    }

    private fun handshake() {
        val ver = ByteArray(12)
        input.readFully(ver)
        val verStr = String(ver, Charsets.US_ASCII)
        val m = Regex("""RFB (\d{3})\.(\d{3})\n""").matchEntire(verStr)
            ?: throw RfbException("not an RFB server: ${verStr.trim()}")
        val major = m.groupValues[1].toInt()
        val minor = m.groupValues[2].toInt()
        val use = when {
            major > 3 || (major == 3 && minor >= 8) -> 8
            major == 3 && minor == 7 -> 7
            else -> 3
        }
        output.write("RFB 003.00$use\n".toByteArray(Charsets.US_ASCII)); output.flush()

        if (use == 3) {
            when (val type = input.readInt()) {
                0 -> throw RfbException("server refused: ${readReason()}")
                1 -> {}
                else -> throw RfbException("server requires security type $type (only None is supported)")
            }
        } else {
            val n = input.readUnsignedByte()
            if (n == 0) throw RfbException("server refused: ${readReason()}")
            val types = ByteArray(n).also { input.readFully(it) }
            if (types.none { it.toInt() == 1 }) {
                throw RfbException("server offers security types ${types.joinToString { (it.toInt() and 0xff).toString() }}, need None")
            }
            output.writeByte(1); output.flush()
            if (use == 8) {
                if (input.readInt() != 0) throw RfbException("security handshake failed: ${readReason()}")
            }
        }
        output.writeByte(1); output.flush() // ClientInit: shared

        width = input.readUnsignedShort()
        height = input.readUnsignedShort()
        input.skipBytes(16) // server pixel format; we set our own
        val nameLen = input.readInt()
        if (nameLen < 0 || nameLen > 1 shl 16) throw RfbException("bad desktop name length $nameLen")
        desktopName = String(ByteArray(nameLen).also { input.readFully(it) }, Charsets.UTF_8)

        synchronized(writeLock) {
            // SetPixelFormat
            output.writeByte(0); output.write(ByteArray(3))
            output.writeByte(32); output.writeByte(24); output.writeByte(0); output.writeByte(1)
            output.writeShort(255); output.writeShort(255); output.writeShort(255)
            output.writeByte(16); output.writeByte(8); output.writeByte(0)
            output.write(ByteArray(3))
            // SetEncodings: CopyRect, Raw, DesktopSize, ExtendedDesktopSize
            val encodings = intArrayOf(ENC_COPYRECT, ENC_RAW, ENC_EXTENDED_DESKTOP_SIZE, ENC_DESKTOP_SIZE)
            output.writeByte(2); output.writeByte(0); output.writeShort(encodings.size)
            encodings.forEach { output.writeInt(it) }
            writeUpdateRequest(false)
            output.flush()
        }
    }

    private fun readReason(): String = try {
        val len = input.readInt()
        if (len in 0..4096) String(ByteArray(len).also { input.readFully(it) }, Charsets.UTF_8) else "(no reason)"
    } catch (e: IOException) { "(no reason)" }

    private fun readLoop() {
        var error: Throwable? = null
        try {
            while (!closed) {
                when (val type = input.readUnsignedByte()) {
                    0 -> readFramebufferUpdate()
                    1 -> { // SetColourMapEntries (unused with true colour)
                        input.skipBytes(1); input.readUnsignedShort()
                        val n = input.readUnsignedShort(); input.skipBytes(n * 6)
                    }
                    2 -> listener.onBell()
                    3 -> {
                        input.skipBytes(3)
                        val len = input.readInt()
                        if (len < 0 || len > 16 shl 20) throw RfbException("bad clipboard length $len")
                        val bytes = ByteArray(len).also { input.readFully(it) }
                        listener.onClipboard(String(bytes, Charsets.ISO_8859_1))
                    }
                    else -> throw RfbException("unknown server message $type")
                }
            }
        } catch (t: Throwable) {
            if (!closed) error = t
        } finally {
            closeQuietly()
            listener.onDisconnected(error)
        }
    }

    private fun readFramebufferUpdate() {
        input.skipBytes(1)
        val n = input.readUnsignedShort()
        for (i in 0 until n) {
            val x = input.readUnsignedShort(); val y = input.readUnsignedShort()
            val w = input.readUnsignedShort(); val h = input.readUnsignedShort()
            when (val enc = input.readInt()) {
                ENC_RAW -> readRaw(x, y, w, h)
                ENC_COPYRECT -> {
                    val sx = input.readUnsignedShort(); val sy = input.readUnsignedShort()
                    listener.onCopyRect(sx, sy, x, y, w, h)
                }
                ENC_DESKTOP_SIZE -> {
                    width = w; height = h
                    listener.onResize(w, h)
                }
                ENC_EXTENDED_DESKTOP_SIZE -> {
                    // x = reason (1 = our own request), y = status (0 = ok); w/h are the current size
                    val n = input.readUnsignedByte(); input.skipBytes(3)
                    for (k in 0 until n) {
                        val id = input.readInt().toLong() and 0xffffffffL
                        input.skipBytes(8)
                        val flags = input.readInt().toLong() and 0xffffffffL
                        if (k == 0) { screenId = id; screenFlags = flags }
                    }
                    canResize = true
                    if (x == 1 && y != 0) listener.onResizeRefused(y)
                    if (w != width || h != height) {
                        width = w; height = h
                        listener.onResize(w, h)
                    }
                }
                else -> throw RfbException("unsupported encoding $enc")
            }
        }
        listener.onUpdateEnd()
        synchronized(writeLock) { writeUpdateRequest(true); output.flush() }
    }

    private fun readRaw(x: Int, y: Int, w: Int, h: Int) {
        if (w == 0 || h == 0) return
        // decode in bands so a full-screen update never needs a huge buffer
        val bandRows = maxOf(1, minOf(h, (1 shl 20) / (w * 4)))
        val bytesNeeded = w * bandRows * 4
        if (rawBytes.size < bytesNeeded) { rawBytes = ByteArray(bytesNeeded); rawInts = IntArray(w * bandRows) }
        if (rawInts.size < w * bandRows) rawInts = IntArray(w * bandRows)
        var row = 0
        while (row < h) {
            val rows = minOf(bandRows, h - row)
            val count = w * rows
            input.readFully(rawBytes, 0, count * 4)
            decodePixels(rawBytes, rawInts, count)
            listener.onRect(x, y + row, w, rows, rawInts, w)
            row += rows
        }
    }

    private fun writeUpdateRequest(incremental: Boolean) {
        output.writeByte(3); output.writeByte(if (incremental) 1 else 0)
        output.writeShort(0); output.writeShort(0); output.writeShort(width); output.writeShort(height)
    }

    /**
     * Asks the server to change the remote screen to [w]x[h] (TigerVNC adds a RandR mode for it).
     * The new size arrives as an ExtendedDesktopSize update; [RfbListener.onResize] follows.
     */
    fun setDesktopSize(w: Int, h: Int) = send {
        if (!canResize) return@send
        output.writeByte(251); output.writeByte(0)
        output.writeShort(w); output.writeShort(h)
        output.writeByte(1); output.writeByte(0)
        output.writeInt(screenId.toInt()); output.writeShort(0); output.writeShort(0)
        output.writeShort(w); output.writeShort(h); output.writeInt(screenFlags.toInt())
    }

    /** Asks for a full (non-incremental) refresh, e.g. after the view was recreated. */
    fun requestFullUpdate() = send { writeUpdateRequest(false) }

    fun sendPointer(buttonMask: Int, x: Int, y: Int) = send {
        output.writeByte(5); output.writeByte(buttonMask and 0xff)
        output.writeShort(x.coerceIn(0, maxOf(0, width - 1))); output.writeShort(y.coerceIn(0, maxOf(0, height - 1)))
    }

    fun sendKey(keysym: Int, down: Boolean) = send {
        output.writeByte(4); output.writeByte(if (down) 1 else 0); output.writeShort(0); output.writeInt(keysym)
    }

    /** RFB clipboard is Latin-1; characters outside it become '?'. */
    fun sendClipboard(text: String) = send {
        val bytes = text.map { if (it.code in 0..255) it.code.toByte() else '?'.code.toByte() }.toByteArray()
        output.writeByte(6); output.write(ByteArray(3)); output.writeInt(bytes.size); output.write(bytes)
    }

    private fun send(block: () -> Unit) {
        if (closed) return
        try {
            sender.execute {
                if (closed) return@execute
                try {
                    synchronized(writeLock) { block(); output.flush() }
                } catch (e: IOException) {
                    closeQuietly()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    /** Waits until queued messages were written (tests and orderly shutdown). */
    fun flushPending(timeoutMs: Long = 2000) {
        val latch = java.util.concurrent.CountDownLatch(1)
        try { sender.execute { latch.countDown() } } catch (_: java.util.concurrent.RejectedExecutionException) { return }
        latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    val isConnected: Boolean get() = !closed && transport != null

    fun close() {
        closeQuietly()
    }

    private fun closeQuietly() {
        closed = true
        sender.shutdown()
        try { transport?.close() } catch (_: IOException) {}
    }

    companion object {
        const val ENC_RAW = 0
        const val ENC_COPYRECT = 1
        const val ENC_DESKTOP_SIZE = -223
        const val ENC_EXTENDED_DESKTOP_SIZE = -308

        const val BUTTON_LEFT = 1
        const val BUTTON_MIDDLE = 2
        const val BUTTON_RIGHT = 4
        const val WHEEL_UP = 8
        const val WHEEL_DOWN = 16
        const val WHEEL_LEFT = 32
        const val WHEEL_RIGHT = 64

        /** Little-endian B,G,R,X bytes to opaque ARGB ints. */
        fun decodePixels(src: ByteArray, dst: IntArray, count: Int) {
            ByteBuffer.wrap(src, 0, count * 4).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(dst, 0, count)
            for (i in 0 until count) dst[i] = dst[i] or -0x1000000
        }
    }
}
