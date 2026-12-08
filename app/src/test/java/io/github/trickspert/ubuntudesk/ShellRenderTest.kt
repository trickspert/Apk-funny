package io.github.trickspert.ubuntudesk

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import io.github.trickspert.ubuntudesk.shell.AgentClient
import io.github.trickspert.ubuntudesk.shell.AgentProtocol
import io.github.trickspert.ubuntudesk.shell.BatteryState
import io.github.trickspert.ubuntudesk.shell.NetState
import io.github.trickspert.ubuntudesk.shell.Notice
import io.github.trickspert.ubuntudesk.shell.ShellHost
import io.github.trickspert.ubuntudesk.shell.ShellView
import io.github.trickspert.ubuntudesk.ui.Backdrop
import io.github.trickspert.ubuntudesk.ui.Blur
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration
import java.util.Base64
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import io.github.trickspert.ubuntudesk.web.WebBrowser
import org.robolectric.Robolectric

/**
 * Renders the real shell (menu bar, dock, Spotlight, Control Center...) over a real frame of the
 * Linux session, with app data captured from the real agent (test resources), to PNG files in
 * docs/screenshots. Run: ./gradlew :app:testDebugUnitTest --tests '*ShellRenderTest*' -Pshots
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class ShellRenderTest {
    private lateinit var shell: ShellView
    private lateinit var frame: Bitmap
    private val outDir = File(System.getProperty("ud.shotsDir") ?: "build/shots")
    private val host = FakeHost()

    private inner class FakeHost : ShellHost {
        override val agent: AgentClient? = null
        override var keyboardVisible = false
        private var kb = true; private var touch = true; private var maxNew = true; private var autoHide = false
        override val builtInKeyboard get() = kb
        override val touchMode get() = touch
        override val maximizeNew get() = maxNew
        override val dockAutoHide get() = autoHide
        override fun toggleKeyboard(show: Boolean?) { shell.keyboard.show(show ?: !shell.keyboard.shown); keyboardVisible = shell.keyboard.shown }
        override fun setDark(dark: Boolean) { shell.theme.dark = dark }
        override fun setGlass(level: Float) { shell.theme.level = level }
        override fun setTouchMode(touch: Boolean) { this.touch = touch }
        override fun setBuiltInKeyboard(builtIn: Boolean) { kb = builtIn }
        override fun setMaximizeNew(on: Boolean) { maxNew = on }
        override fun setDockAutoHide(on: Boolean) { autoHide = on }
        override fun brightness() = 0.7f
        override fun setBrightness(v: Float) {}
        override fun openWifiSettings() {}
        override fun network() = NetState(true, true, false, 3, "Wi-Fi")
        override fun battery() = BatteryState(0.82f, false, true)
        override fun resetZoom() {}
        override fun leaveDesktop() {}
        override fun shutDown() {}
        override fun restartDesktop() {}
        override fun about() = "Ubuntu Desk"
        override fun fbToView(r: Rect): RectF { val k = shell.width / 1280f; return RectF(r.left * k, r.top * k, r.right * k, r.bottom * k) }
        override fun cropFramebuffer(r: Rect, maxSide: Int): Bitmap? = try { Bitmap.createBitmap(frame, r.left, r.top, r.width(), r.height()) } catch (_: Exception) { null }
        override fun dockLayoutChanged() {}
        override fun persistDock(ids: List<String>) {}
        override fun savedDock(): List<String>? = null
        override fun sendKeysym(sym: Int) {}
        override fun sendText(t: String) {}
        override fun toggleSticky(sym: Int) {}
        override val stickyMods: Set<Int> = setOf(0xffe3)
        override fun pasteClipboard() {}
        override fun keyboardHeightChanged(px: Int) {}
    }

    private fun res(name: String) = javaClass.classLoader!!.getResourceAsStream(name)!!

    private fun icon(b64: String?): Bitmap? = b64?.let {
        val bytes = Base64.getMimeDecoder().decode(it)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    @Before fun setUp() {
        assumeTrue("screenshots only with -Pshots", System.getProperty("ud.shots") == "1")
        outDir.mkdirs()
        val ctx = RuntimeEnvironment.getApplication()
        frame = res("desktop-frame.png").use { BitmapFactory.decodeStream(it) }
        shell = ShellView(ctx, host)
        val w = 1920; val h = 1080
        shell.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        shell.layout(0, 0, w, h)

        // backdrop exactly as DesktopView makes it
        val small = Bitmap.createScaledBitmap(frame, 320, 180, true)
        val (light, heavy) = Backdrop.blurLevels(small)
        val ml = Matrix().apply { setScale(w / light.width.toFloat(), h / light.height.toFloat()) }
        val mh = Matrix().apply { setScale(w / heavy.width.toFloat(), h / heavy.height.toFloat()) }
        shell.backdrop.set(light, heavy, ml, mh)
        val px = IntArray(light.width * 5); light.getPixels(px, 0, light.width, 0, 0, light.width, 5)
        shell.backdrop.topLuminance = Blur.luminance(px, light.width, 0, 0, light.width, 5)

        // the session as the real agent described it
        val fx = JSONObject(res("agent-fixture.json").bufferedReader().readText())
        shell.onAgentConnected(fx.getJSONObject("hello").optString("browser"))
        val icons = fx.getJSONObject("icons")
        for (k in icons.keys()) shell.model.icons[k] = icon(icons.getJSONObject(k).optString("png"))
        shell.onApps(AgentProtocol.apps(fx.getJSONObject("apps"), ::icon))
        val win = fx.getJSONObject("windows")
        // the frame shows Thunar in front of Mousepad
        val list = AgentProtocol.windows(win).distinctBy { it.title }
        shell.onWindows(list.first { it.app == "thunar.desktop" }.xid, "Thunar File Manager", list)
        shell.onMenu(0L, null, AgentProtocol.menu(fx.getJSONObject("menu").optJSONArray("items")))
        settle()
    }

    private fun settle(ms: Long = 900) {
        repeat((ms / 100).toInt()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            render() // drive the animations frame by frame
        }
    }

    private fun render(): Bitmap {
        val out = Bitmap.createBitmap(shell.width, shell.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawBitmap(frame, null, RectF(0f, 0f, shell.width.toFloat(), shell.height.toFloat()), null)
        shell.draw(c)
        return out
    }

    private fun save(name: String) {
        settle()
        File(outDir, "$name.png").outputStream().use { render().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun tap(x: Float, y: Float) {
        val t = SystemClock.uptimeMillis()
        shell.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        shell.dispatchTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0))
    }

    @Test fun desktop() { save("01-desktop") }

    @Test fun appMenu() {
        // "File" is the third title (after the logo and the bold app name)
        tap(150f * shell.dp, 15f * shell.dp)
        save("02-menu")
    }

    @Test fun spotlight() {
        shell.spotlight.open()
        shell.typeText("te")
        save("03-spotlight")
    }

    @Test fun controlCenter() { shell.controlCenter.open(); save("04-control-center") }

    @Test fun controlCenterDark() {
        shell.theme.dark = true; shell.theme.level = 0.8f
        shell.controlCenter.open(); save("05-control-center-dark-tinted")
    }

    @Test fun apps() { shell.launchpad.open(); save("06-apps") }

    @Test fun missionControl() { shell.switcher.open(); save("07-mission-control") }

    @Test fun keyboard() { host.toggleKeyboard(true); save("08-keyboard") }

    @Test fun notification() {
        shell.onNotify(Notice(1, "Firefox", "Download complete", "ubuntu-24.04-desktop.iso finished downloading.", null,
            listOf("default" to "Open", "show" to "Show in Folder"), -1, 1))
        save("09-notification")
    }

    @Test fun notificationCenter() {
        shell.notifications.post(Notice(2, "Terminal", "Command finished", "sudo apt upgrade completed in 2 minutes.", null, emptyList(), -1, 1))
        shell.notificationCenter.open(); save("10-notification-center")
    }

    /** The built-in browser window over the desktop (the page itself is blank under Robolectric). */
    @Test fun browser() {
        val ctl = Robolectric.buildActivity(AppCompatActivity::class.java)
        ctl.get().setTheme(androidx.appcompat.R.style.Theme_AppCompat_Light_NoActionBar)
        val act = ctl.setup().get()
        val root = FrameLayout(act)
        val web = WebBrowser(act, shell, root)
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val w = shell.width; val h = shell.height
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        shell.nativeApp = web
        web.openUrl("https://www.wikipedia.org/")
        web.openUrl("https://news.ycombinator.com/")
        repeat(12) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
        }
        settle()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawBitmap(frame, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), null)
        root.draw(c)
        shell.draw(c)
        File(outDir, "12-browser.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun dockMenu() {
        shell.dock.hover(shell.width / 2f, shell.height - 30f * shell.dp, true)
        save("11-dock-magnify")
    }
}
