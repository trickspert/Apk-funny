package io.github.trickspert.ubuntudesk

import io.github.trickspert.ubuntudesk.vnc.KeySyms
import io.github.trickspert.ubuntudesk.vnc.RfbClient
import io.github.trickspert.ubuntudesk.vnc.RfbListener
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Optional end-to-end check against a running Ubuntu Desk session (TigerVNC):
 *   VNC_PORT=5901 VNC_SHOT=/tmp/shot.png ./gradlew :app:testDebugUnitTest --tests '*RfbLiveTest*'
 * Connects with the app's RFB client, opens a terminal with Ctrl+Alt+T, types a command,
 * right-clicks the desktop, and saves the framebuffer it decoded (binary PPM).
 */
class RfbLiveTest {
    @Test
    fun liveSession() {
        val port = System.getenv("VNC_PORT")?.toIntOrNull()
        assumeTrue(port != null)
        var fb = IntArray(0); var fw = 0; var fh = 0
        val updates = AtomicInteger()
        val lock = Any()
        val client = RfbClient(object : RfbListener {
            override fun onConnected(width: Int, height: Int, name: String) {
                synchronized(lock) { fb = IntArray(width * height); fw = width; fh = height }
            }
            override fun onResize(width: Int, height: Int) = onConnected(width, height, "")
            override fun onRect(x: Int, y: Int, w: Int, h: Int, pixels: IntArray, stride: Int) {
                synchronized(lock) { for (r in 0 until h) System.arraycopy(pixels, r * stride, fb, (y + r) * fw + x, w) }
            }
            override fun onCopyRect(srcX: Int, srcY: Int, x: Int, y: Int, w: Int, h: Int) {
                synchronized(lock) {
                    val buf = IntArray(w * h)
                    for (r in 0 until h) System.arraycopy(fb, (srcY + r) * fw + srcX, buf, r * w, w)
                    for (r in 0 until h) System.arraycopy(buf, r * w, fb, (y + r) * fw + x, w)
                }
            }
            override fun onUpdateEnd() { updates.incrementAndGet() }
            override fun onDisconnected(error: Throwable?) { error?.printStackTrace() }
        })
        client.connect("127.0.0.1", port!!)
        Thread.sleep(1500)
        assertTrue("no framebuffer update received", updates.get() > 0)
        fun tap(vararg syms: Int) { syms.forEach { client.sendKey(it, true) }; syms.reversed().forEach { client.sendKey(it, false) } }
        // terminal via the xfce shortcut
        tap(KeySyms.CONTROL_L, KeySyms.ALT_L, 't'.code)
        Thread.sleep(4000)
        "echo typed-by-android-client \$((6*7))".forEach { tap(KeySyms.forCodePoint(it.code)) }
        tap(KeySyms.RETURN)
        Thread.sleep(1500)
        // right click on the desktop background (bottom-left area) opens the desktop menu
        client.sendPointer(0, 200, 600); client.sendPointer(RfbClient.BUTTON_RIGHT, 200, 600); client.sendPointer(0, 200, 600)
        Thread.sleep(2000)
        client.flushPending()
        val out = File(System.getenv("VNC_SHOT") ?: "build/live-shot.ppm")
        synchronized(lock) {
            out.outputStream().buffered().use { o ->
                o.write("P6\n$fw $fh\n255\n".toByteArray())
                for (p in fb) { o.write(p shr 16 and 0xff); o.write(p shr 8 and 0xff); o.write(p and 0xff) }
            }
        }
        println("updates=${updates.get()} saved $out")
        client.close()
    }
}
