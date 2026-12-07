package io.github.trickspert.ubuntudesk

import io.github.trickspert.ubuntudesk.vnc.RfbClient
import io.github.trickspert.ubuntudesk.vnc.RfbListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Optional check against a running session (TigerVNC Xvnc): the client resizes the remote screen
 * the way the app does when a DeX window changes size, then puts it back.
 *   VNC_PORT=5901 ./gradlew :app:testDebugUnitTest --tests '*RfbResizeLiveTest*'
 */
class RfbResizeLiveTest {
    @Test
    fun resizeRemoteScreen() {
        val port = System.getenv("VNC_PORT")?.toIntOrNull()
        assumeTrue(port != null)
        val sizes = LinkedBlockingQueue<Pair<Int, Int>>()
        val client = RfbClient(object : RfbListener {
            override fun onConnected(width: Int, height: Int, name: String) {}
            override fun onResize(width: Int, height: Int) { sizes.put(width to height) }
            override fun onRect(x: Int, y: Int, w: Int, h: Int, pixels: IntArray, stride: Int) {}
            override fun onCopyRect(srcX: Int, srcY: Int, x: Int, y: Int, w: Int, h: Int) {}
            override fun onUpdateEnd() {}
            override fun onResizeRefused(status: Int) { sizes.put(-status to -status) }
            override fun onDisconnected(error: Throwable?) {}
        })
        client.connect("127.0.0.1", port!!)
        val start = System.currentTimeMillis()
        while (!client.canResize && System.currentTimeMillis() - start < 5000) Thread.sleep(50)
        assertTrue("server did not announce ExtendedDesktopSize", client.canResize)
        val ow = client.width; val oh = client.height
        println("RESIZE-LIVE start ${ow}x$oh")
        client.setDesktopSize(1600, 900)
        assertEquals(1600 to 900, sizes.poll(5, TimeUnit.SECONDS))
        println("RESIZE-LIVE now ${client.width}x${client.height}")
        client.setDesktopSize(ow, oh)
        assertEquals(ow to oh, sizes.poll(5, TimeUnit.SECONDS))
        println("RESIZE-LIVE back ${client.width}x${client.height}")
        client.close()
    }
}
