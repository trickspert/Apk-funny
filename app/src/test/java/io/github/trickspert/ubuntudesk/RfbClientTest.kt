package io.github.trickspert.ubuntudesk

import io.github.trickspert.ubuntudesk.vnc.RfbClient
import io.github.trickspert.ubuntudesk.vnc.RfbListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Drives RfbClient against a scripted RFB 3.8 server on a local socket. */
class RfbClientTest {

    private class Recorder : RfbListener {
        var w = 0; var h = 0; var name = ""
        val fb = IntArray(4 * 3)
        val updates = CountDownLatch(2)
        val disconnected = CountDownLatch(1)
        var clipboard = ""
        override fun onConnected(width: Int, height: Int, name: String) { w = width; h = height; this.name = name }
        override fun onResize(width: Int, height: Int) { w = width; h = height }
        override fun onRect(x: Int, y: Int, w: Int, h: Int, pixels: IntArray, stride: Int) {
            for (r in 0 until h) for (c in 0 until w) fb[(y + r) * 4 + x + c] = pixels[r * stride + c]
        }
        override fun onCopyRect(srcX: Int, srcY: Int, x: Int, y: Int, w: Int, h: Int) {
            val copy = fb.copyOf()
            for (r in 0 until h) for (c in 0 until w) fb[(y + r) * 4 + x + c] = copy[(srcY + r) * 4 + srcX + c]
        }
        override fun onUpdateEnd() { updates.countDown() }
        override fun onClipboard(text: String) { clipboard = text }
        override fun onDisconnected(error: Throwable?) { disconnected.countDown() }
    }

    @Test
    fun handshakeRawCopyRectInputAndClipboard() {
        val server = ServerSocket(0)
        val received = ArrayList<String>()
        val serverDone = CountDownLatch(1)
        thread {
            server.accept().use { s ->
                val i = DataInputStream(s.getInputStream()); val o = DataOutputStream(s.getOutputStream())
                o.write("RFB 003.008\n".toByteArray()); o.flush()
                val v = ByteArray(12); i.readFully(v); received += String(v).trim()
                o.writeByte(1); o.writeByte(1); o.flush()              // one security type: None
                received += "sec=${i.readUnsignedByte()}"
                o.writeInt(0); o.flush()                                // SecurityResult OK
                received += "shared=${i.readUnsignedByte()}"
                o.writeShort(4); o.writeShort(3); o.write(ByteArray(16))
                val name = "Test".toByteArray(); o.writeInt(name.size); o.write(name); o.flush()
                // SetPixelFormat (20 bytes)
                assertEquals(0, i.readUnsignedByte()); i.skipBytes(3)
                received += "bpp=${i.readUnsignedByte()} depth=${i.readUnsignedByte()} be=${i.readUnsignedByte()} tc=${i.readUnsignedByte()}"
                i.skipBytes(6)
                received += "shifts=${i.readUnsignedByte()},${i.readUnsignedByte()},${i.readUnsignedByte()}"
                i.skipBytes(3)
                // SetEncodings
                assertEquals(2, i.readUnsignedByte()); i.skipBytes(1)
                val n = i.readUnsignedShort(); received += "enc=" + (0 until n).map { i.readInt() }.joinToString(",")
                // FramebufferUpdateRequest (non-incremental)
                assertEquals(3, i.readUnsignedByte()); received += "inc=${i.readUnsignedByte()}"; i.skipBytes(8)

                // update 1: full raw frame, pixel k = 0x0000RRGG.. little endian B,G,R,X
                o.writeByte(0); o.writeByte(0); o.writeShort(1)
                o.writeShort(0); o.writeShort(0); o.writeShort(4); o.writeShort(3); o.writeInt(0)
                for (k in 0 until 12) { o.writeByte(k); o.writeByte(0x10 + k); o.writeByte(0x20 + k); o.writeByte(0) }
                o.flush()
                assertEquals(3, i.readUnsignedByte()); received += "inc=${i.readUnsignedByte()}"; i.skipBytes(8)
                // update 2: copy the top-left 2x1 to (2,2)
                o.writeByte(0); o.writeByte(0); o.writeShort(1)
                o.writeShort(2); o.writeShort(2); o.writeShort(2); o.writeShort(1); o.writeInt(1)
                o.writeShort(0); o.writeShort(0)
                // ServerCutText
                o.writeByte(3); o.write(ByteArray(3)); o.writeInt(5); o.write("hello".toByteArray())
                o.flush()
                assertEquals(3, i.readUnsignedByte()); i.skipBytes(9)
                // client input
                assertEquals(5, i.readUnsignedByte()); received += "ptr=${i.readUnsignedByte()},${i.readUnsignedShort()},${i.readUnsignedShort()}"
                assertEquals(4, i.readUnsignedByte()); val down = i.readUnsignedByte(); i.skipBytes(2)
                received += "key=${down},${Integer.toHexString(i.readInt())}"
                assertEquals(6, i.readUnsignedByte()); i.skipBytes(3)
                val len = i.readInt(); received += "cut=" + String(ByteArray(len).also { i.readFully(it) })
                serverDone.countDown()
            }
        }
        val rec = Recorder()
        val client = RfbClient(rec)
        client.connect("127.0.0.1", server.localPort)
        assertTrue(rec.updates.await(5, TimeUnit.SECONDS))
        client.sendPointer(RfbClient.BUTTON_RIGHT, 3, 2)
        client.sendKey(0xff0d, true)
        client.sendClipboard("hi")
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        client.close()
        assertTrue(rec.disconnected.await(5, TimeUnit.SECONDS))

        assertEquals(4, rec.w); assertEquals(3, rec.h); assertEquals("Test", rec.name)
        assertEquals(listOf(
            "RFB 003.008", "sec=1", "shared=1", "bpp=32 depth=24 be=0 tc=1", "shifts=16,8,0",
            "enc=1,0,-308,-223", "inc=0", "inc=1", "ptr=4,3,2", "key=1,ff0d", "cut=hi"), received)
        val expected = IntArray(12) { k -> (0xff shl 24) or ((0x20 + k) shl 16) or ((0x10 + k) shl 8) or k }
        expected[2 * 4 + 2] = expected[0]; expected[2 * 4 + 3] = expected[1]
        assertArrayEquals(expected, rec.fb)
        assertEquals("hello", rec.clipboard)
        server.close()
    }
}
