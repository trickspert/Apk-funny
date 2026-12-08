package io.github.trickspert.ubuntudesk

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.net.ConnectivityManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.trickspert.ubuntudesk.linux.Distro
import io.github.trickspert.ubuntudesk.linux.LinuxEnv
import io.github.trickspert.ubuntudesk.linux.LinuxService
import io.github.trickspert.ubuntudesk.linux.LinuxState
import io.github.trickspert.ubuntudesk.linux.Phase
import io.github.trickspert.ubuntudesk.shell.AgentClient
import io.github.trickspert.ubuntudesk.shell.AgentListener
import io.github.trickspert.ubuntudesk.shell.BatteryState
import io.github.trickspert.ubuntudesk.shell.NetState
import io.github.trickspert.ubuntudesk.shell.ShellHost
import io.github.trickspert.ubuntudesk.shell.ShellView
import io.github.trickspert.ubuntudesk.shell.StatusLayer
import io.github.trickspert.ubuntudesk.vnc.RfbClient
import io.github.trickspert.ubuntudesk.web.WebBrowser
import android.view.MotionEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/**
 * The desktop: the Linux framebuffer (DesktopView) under the Android-drawn Liquid Glass shell
 * (ShellView: menu bar, dock, Spotlight, Control Center, keyboard...). Both talk to the session
 * over Unix sockets inside the app's private storage.
 */
class DesktopActivity : AppCompatActivity(), DesktopView.Callbacks, ShellHost {

    private lateinit var prefs: Prefs
    private lateinit var env: LinuxEnv
    private lateinit var desktop: DesktopView
    private lateinit var shell: ShellView
    /** The built-in browser (null if the phone has no working WebView). */
    private var web: WebBrowser? = null
    private var connecting = false
    private var lastClipboard: String? = null
    override var agent: AgentClient? = null; private set
    private var imeHeight = 0
    private var restarting = false
    private var lastBack = 0L
    private var net = NetState(false, false, false, 0, "Offline")
    private var bat = BatteryState(1f, false, false)
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Dex.applyOrientation(this)
        prefs = Prefs(this)
        env = LinuxEnv(this)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (prefs.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (prefs.brightness >= 0f) applyBrightness(prefs.brightness)

        desktop = DesktopView(this)
        shell = ShellView(this, this)
        // a touch outside the browser window (and not on the shell) gives the focus back to Linux
        val root = object : FrameLayout(this) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) web?.let { w ->
                    if (!shell.overShell(ev.x, ev.y)) w.setFocus(w.claims(ev.x, ev.y))
                }
                return super.dispatchTouchEvent(ev)
            }
        }
        root.addView(desktop, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        web = try { WebBrowser(this, shell, root) } catch (e: Throwable) { android.util.Log.w("Desktop", "no WebView", e); null }
        web?.linuxRoot = env.rootfs
        web?.let { root.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)) }
        root.addView(shell, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        shell.nativeApp = web
        setContentView(root)
        hideSystemBars()

        shell.theme.dark = prefs.appearance == "Dark"
        shell.theme.level = prefs.glassLevel
        desktop.callbacks = this
        desktop.touchMode = prefs.touchMode
        desktop.acceptIme = !prefs.builtInKeyboard
        loadWallpaper()

        // the Android keyboard (when chosen) overlays the desktop, which lifts what you type into above it
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            if (ime != imeHeight) {
                imeHeight = ime
                if (!prefs.builtInKeyboard) desktop.setKeyboardInset(ime)
                web?.setImeInset(ime)
                shell.invalidate()
            }
            insets
        }
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) { sendMargins(); scheduleFitToWindow() }
        }

        startAgent()
        watchNetwork()
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LinuxState.phase.collect { onPhase(it) }
            }
        }
        if (LinuxState.phase.value !is Phase.Running) LinuxService.send(this, LinuxService.ACTION_START)
    }

    private fun loadWallpaper() {
        lifecycleScope.launch {
            val name = if (prefs.appearance == "Dark") "linux/wallpaper-silk-dark.jpg" else "linux/wallpaper-silk.jpg"
            val bmp = withContext(Dispatchers.IO) {
                try {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    assets.open(name).use { BitmapFactory.decodeStream(it, null, opts) }
                } catch (_: Exception) { null }
            }
            desktop.placeholder = bmp
        }
    }

    // ------------------------------------------------------------------ session state

    private fun onPhase(p: Phase) {
        when (p) {
            is Phase.Running -> { if (!desktop.hasFramebuffer) shell.status.show("Connecting…", "Opening the desktop"); connect() }
            is Phase.Starting -> shell.status.show("Starting Ubuntu", "The first start takes a little longer.")
            is Phase.Installing -> shell.status.show("Updating the desktop", p.text, p.progress)
            is Phase.Failed -> shell.status.show("Ubuntu could not start", p.message, error = true, actions = listOf(
                StatusLayer.Action("Back") { finish() },
                StatusLayer.Action("Try Again", primary = true) { LinuxService.send(this, LinuxService.ACTION_START) },
            ))
            is Phase.Installed -> if (restarting) {
                restarting = false
                LinuxService.send(this, LinuxService.ACTION_START)
            } else if (!desktop.hasFramebuffer) shell.status.show("Ubuntu is stopped", "", error = true, actions = listOf(
                StatusLayer.Action("Back") { finish() },
                StatusLayer.Action("Start", primary = true) { LinuxService.send(this, LinuxService.ACTION_START) },
            ))
            else -> {}
        }
    }

    private fun connect() {
        if (connecting || desktop.client?.isConnected == true) return
        connecting = true
        lifecycleScope.launch {
            var lastError: Throwable? = null
            for (attempt in 1..40) {
                val client = RfbClient(desktop)
                val ok = withContext(Dispatchers.IO) {
                    val s = LocalSocket()
                    try {
                        s.connect(LocalSocketAddress(env.vncSocket.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                        client.connect(s.inputStream, s.outputStream, s)
                        true
                    } catch (t: Throwable) {
                        lastError = t
                        try { s.close() } catch (_: Exception) {}
                        false
                    }
                }
                if (ok) { desktop.client = client; connecting = false; return@launch }
                if (LinuxState.phase.value !is Phase.Running) break
                delay(500)
            }
            connecting = false
            shell.status.show("Could not connect", lastError?.message ?: "The desktop did not answer.", error = true, actions = listOf(
                StatusLayer.Action("Back") { finish() },
                StatusLayer.Action("Restart", primary = true) { restartDesktop() },
            ))
        }
    }

    private fun startAgent() {
        val listener = object : AgentListener by shell {
            override fun onAgentConnected(browser: String) {
                shell.onAgentConnected(browser)
                sendMargins()
                agent?.cmd("prefs", "maximize_new" to prefs.maximizeNew)
            }
        }
        agent = AgentClient(env.agentSocket, listener).also {
            it.iconSize = (64 * resources.displayMetrics.density).toInt().coerceIn(96, 192)
            it.start()
        }
    }

    private val fitToWindow = Runnable { fitToWindow() }

    /** Resizes the Linux screen to the window once the window stops changing (DeX windows can be dragged). */
    private fun scheduleFitToWindow(delayMs: Long = 400) {
        desktop.removeCallbacks(fitToWindow)
        desktop.postDelayed(fitToWindow, delayMs)
    }

    private fun fitToWindow() {
        val w = desktop.width; val h = desktop.height
        if (w < 320 || h < 240) return
        if (imeHeight > 0) return // the Android keyboard is up: not a real window change
        val desk = Dex.isDesk(this)
        prefs.rememberViewSize(w, h, desk)
        val c = desktop.client ?: return
        if (!c.canResize) { if (c.isConnected) scheduleFitToWindow(800); return }
        val (tw, th) = prefs.desktopSizeFor(w, h, desk)
        val (fw, fh) = desktop.framebufferSize
        if (tw != fw || th != fh) c.setDesktopSize(tw, th)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Dex.applyOrientation(this)
        scheduleFitToWindow()
    }

    override fun onFramebufferResized(width: Int, height: Int) {
        sendMargins()
        shell.invalidate()
    }

    /** Keeps maximized X windows between the menu bar and the dock. */
    private fun sendMargins() {
        val (fw, _) = desktop.framebufferSize
        if (fw == 0 || shell.width == 0) return
        val k = desktop.fbPerViewPx
        val top = ceil(shell.menuBarHeight * k).toInt()
        val bottom = ceil(shell.dockReserve * k).toInt()
        agent?.cmd("margins", "top" to top, "bottom" to bottom)
        web?.shellLayoutChanged()
    }

    // ------------------------------------------------------------------ DesktopView.Callbacks

    override fun onConnected(width: Int, height: Int) {
        shell.status.hide()
        desktop.requestFocus()
        syncClipboardToRemote()
        sendMargins()
        scheduleFitToWindow(300)
        if (!prefs.seenDesktopHint) {
            prefs.seenDesktopHint = true
            shell.postDelayed({ shell.toast.show("Tap to click · drag to scroll · long-press for the right-click menu", 6000) }, 900)
        }
    }

    override fun onDisconnected(error: Throwable?) {
        desktop.client = null
        if (isFinishing) return
        if (LinuxState.phase.value is Phase.Running) {
            shell.status.show("Reconnecting…", "")
            connect()
        } else {
            desktop.clearFramebuffer()
            if (!restarting) shell.status.show("The desktop session ended", "", error = true, actions = listOf(
                StatusLayer.Action("Back") { finish() },
                StatusLayer.Action("Start Again", primary = true) { LinuxService.send(this, LinuxService.ACTION_START) },
            ))
        }
    }

    override fun onRemoteClipboard(text: String) {
        lastClipboard = text
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Ubuntu", text))
    }

    override fun onStickyModifiersChanged(active: Set<Int>) { shell.invalidate() }

    override fun onTapFeedback(x: Float, y: Float, right: Boolean) { shell.ripple.at(x, y, right) }

    override fun onThreeFingerSwipeUp() { shell.switcher.open() }

    override fun onBackdrop(light: Bitmap, heavy: Bitmap, toScreenLight: Matrix, toScreenHeavy: Matrix, topLuminance: Float) {
        shell.backdrop.set(light, heavy, toScreenLight, toScreenHeavy)
        shell.backdrop.topLuminance = topLuminance
        shell.invalidate()
        web?.glassChanged()
    }

    override fun onTransformChanged(toScreenLight: Matrix, toScreenHeavy: Matrix) {
        shell.backdrop.remap(toScreenLight, toScreenHeavy)
        shell.invalidate()
        web?.glassChanged()
    }

    override fun isTitleBar(fbX: Int, fbY: Int): Boolean {
        val top = shell.model.windows.filter { !it.minimized && it.frame.contains(fbX, fbY) }.maxByOrNull { it.z } ?: return false
        return top.titleBar.contains(fbX, fbY) && !top.maximized
    }

    private fun syncClipboardToRemote() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = try { cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() } catch (_: Exception) { null }
        if (text != null && text != lastClipboard) {
            lastClipboard = text
            desktop.client?.sendClipboard(text)
        }
    }

    // ------------------------------------------------------------------ ShellHost

    override val keyboardVisible get() = if (prefs.builtInKeyboard) shell.keyboard.shown else imeHeight > 0
    override val builtInKeyboard get() = prefs.builtInKeyboard
    override val touchMode get() = prefs.touchMode
    override val maximizeNew get() = prefs.maximizeNew
    override val dockAutoHide get() = prefs.dockAutoHide

    override fun toggleKeyboard(show: Boolean?) {
        val want = show ?: !keyboardVisible
        web?.takeIf { it.focused }?.let { w ->
            if (want) w.showKeyboard()
            else (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(w.windowToken, 0)
            return
        }
        if (prefs.builtInKeyboard) { shell.keyboard.show(want); shell.invalidate(); return }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val target = if (shell.wantsText) shell else desktop
        if (want) {
            target.requestFocus()
            imm.restartInput(target)
            imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        } else imm.hideSoftInputFromWindow(target.windowToken, 0)
    }

    override fun setDark(dark: Boolean) {
        prefs.appearance = if (dark) "Dark" else "Light"
        shell.theme.dark = dark
        web?.glassChanged()
        agent?.cmd("appearance", "mode" to prefs.appearance)
        if (!desktop.hasFramebuffer) loadWallpaper()
        shell.invalidate()
    }

    override fun setGlass(level: Float) {
        shell.theme.level = level.coerceIn(0f, 1f)
        prefs.glassLevel = shell.theme.level
        shell.invalidate()
    }

    override fun setTouchMode(touch: Boolean) { prefs.touchMode = touch; desktop.touchMode = touch; shell.invalidate() }

    override fun setBuiltInKeyboard(builtIn: Boolean) {
        val wasShown = keyboardVisible
        toggleKeyboard(false)
        prefs.builtInKeyboard = builtIn
        desktop.acceptIme = !builtIn
        desktop.setKeyboardInset(0)
        if (wasShown) shell.postDelayed({ toggleKeyboard(true) }, 200)
        shell.invalidate()
    }

    override fun setMaximizeNew(on: Boolean) { prefs.maximizeNew = on; agent?.cmd("prefs", "maximize_new" to on); shell.invalidate() }

    override fun setDockAutoHide(on: Boolean) { prefs.dockAutoHide = on; sendMargins(); shell.invalidate() }

    override fun brightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0f) return b
        return try { Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f } catch (_: Exception) { 0.6f }
    }

    override fun setBrightness(v: Float) { applyBrightness(v); prefs.brightness = v; shell.invalidate() }

    private fun applyBrightness(v: Float) {
        window.attributes = window.attributes.apply { screenBrightness = v.coerceIn(0.02f, 1f) }
    }

    override fun openWifiSettings() {
        val i = if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_WIFI_SETTINGS)
        try { startActivity(i) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
    }

    override fun network() = net
    override fun battery() = bat
    override fun resetZoom() = desktop.resetZoom()
    override fun leaveDesktop() { finish() }

    override fun shutDown() {
        LinuxService.send(this, LinuxService.ACTION_STOP)
        finish()
    }

    override fun restartDesktop() {
        restarting = true
        shell.status.show("Restarting the desktop", "")
        desktop.client?.let { c -> desktop.client = null; c.close() }
        desktop.clearFramebuffer()
        LinuxService.send(this, LinuxService.ACTION_STOP)
    }

    override fun about() = "Ubuntu Desk ${BuildConfig.VERSION_NAME} · ${Distro.NAME}"

    override fun fbToView(r: Rect): RectF = desktop.fbToView(r)
    override fun cropFramebuffer(r: Rect, maxSide: Int): Bitmap? = desktop.cropFramebuffer(r, maxSide)
    override fun dockLayoutChanged() = sendMargins()
    override fun persistDock(ids: List<String>) { prefs.dockPins = ids }
    override fun savedDock(): List<String>? = prefs.dockPins

    override fun sendKeysym(sym: Int) = desktop.tapKeysym(sym)
    override fun sendText(t: String) = desktop.typeText(t)
    override fun toggleSticky(sym: Int) = desktop.toggleSticky(sym)
    override val stickyMods: Set<Int> get() = desktop.stickyModifiers

    override fun pasteClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: return
        if (shell.wantsText) shell.typeText(text.replace('\n', ' ')) else desktop.typeText(text)
    }

    override fun keyboardHeightChanged(px: Int) { desktop.setKeyboardInset(px) }

    // ------------------------------------------------------------------ Wi-Fi and battery

    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(caps)
            override fun onLost(network: Network) = runOnUiThread {
                net = NetState(false, false, false, 0, "Offline"); shell.invalidate()
            }
            private fun update(caps: NetworkCapabilities) {
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                var bars = 3
                if (wifi) try {
                    @Suppress("DEPRECATION")
                    val rssi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo.rssi
                    @Suppress("DEPRECATION")
                    bars = WifiManager.calculateSignalLevel(rssi, 4).coerceIn(1, 3)
                } catch (_: Exception) {}
                val label = when { wifi -> "Wi-Fi"; cell -> "Mobile data"; online -> "Connected"; else -> "Offline" }
                runOnUiThread { net = NetState(online, wifi, cell, bars, label); shell.invalidate() }
            }
        }
        try { cm.registerDefaultNetworkCallback(cb); netCallback = cb } catch (_: Exception) {}
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val present = i.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true) && level >= 0
            bat = BatteryState(if (scale > 0) level / scale.toFloat() else 1f,
                status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL, present)
            shell.invalidate()
        }
    }

    // ------------------------------------------------------------------ keys

    private fun isShortcutSpace(e: KeyEvent) = e.keyCode == KeyEvent.KEYCODE_SPACE && (e.isMetaPressed || e.isCtrlPressed && !e.isAltPressed)
    private var swallowUp = -1

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.source and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE) {
                // secondary mouse button reported as BACK
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) desktop.mouseBackKey(true)
                if (event.action == KeyEvent.ACTION_UP) desktop.mouseBackKey(false)
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) onBackKey()
            return true
        }
        if (event.action == KeyEvent.ACTION_UP && event.keyCode == swallowUp) { swallowUp = -1; return true }
        if (event.action == KeyEvent.ACTION_DOWN) {
            // ⌘Space / Ctrl+Space: Spotlight. Ctrl+↑: Mission Control.
            if (isShortcutSpace(event)) { swallowUp = event.keyCode; shell.spotlight.open(); return true }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && event.isCtrlPressed && !event.isAltPressed) {
                swallowUp = event.keyCode; shell.switcher.open(); return true
            }
        }
        // shell text fields (Spotlight, Apps search) and keyboard navigation in overlays
        if (shell.wantsText || shell.switcher.visible) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val code = event.keyCode
                val handled = when (code) {
                    KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_TAB,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT ->
                        shell.keyCode(if (code == KeyEvent.KEYCODE_NUMPAD_ENTER) KeyEvent.KEYCODE_ENTER else code)
                    else -> {
                        val uc = event.unicodeChar
                        if (uc != 0 && !event.isCtrlPressed && !event.isMetaPressed) shell.typeText(String(Character.toChars(uc))) else false
                    }
                }
                if (handled) { swallowUp = code; return true }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ESCAPE && shell.anyModal) {
            shell.closeAll(); swallowUp = event.keyCode; return true
        }
        // the browser has the focus: keys go to the page (and its shortcuts), not to Linux
        web?.takeIf { it.focused }?.let { w -> if (w.handleKey(event)) return true; return super.dispatchKeyEvent(event) }
        if (desktop.client != null && desktop.handleKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun onBackKey() {
        when {
            prefs.builtInKeyboard && shell.keyboard.shown -> shell.keyboard.show(false)
            shell.anyModal -> shell.closeAll()
            web?.onBack() == true -> {}
            System.currentTimeMillis() - lastBack < 2000 -> finish()
            else -> { lastBack = System.currentTimeMillis(); shell.showToast("Press Back again to leave the desktop (it keeps running)") }
        }
        shell.invalidate()
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { hideSystemBars(); syncClipboardToRemote() } else desktop.releaseAll()
    }

    override fun onResume() {
        super.onResume()
        desktop.client?.requestFullUpdate()
        // DeX: the Windows/Meta key and Alt+Tab go to Linux instead of the DeX start menu
        Dex.captureSystemKeys(this, true)
    }

    override fun onPause() {
        web?.onPause()
        Dex.captureSystemKeys(this, false)
        desktop.releaseAll()
        super.onPause()
    }

    override fun onDestroy() {
        desktop.client?.let { c -> desktop.client = null; c.close() }
        agent?.stop(); agent = null
        web?.destroyAll(); web = null
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        netCallback?.let { try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {} }
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

}
