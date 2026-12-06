package io.github.trickspert.ubuntudesk

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.trickspert.ubuntudesk.databinding.ActivityDesktopBinding
import io.github.trickspert.ubuntudesk.linux.LinuxService
import io.github.trickspert.ubuntudesk.linux.LinuxState
import io.github.trickspert.ubuntudesk.linux.Phase
import io.github.trickspert.ubuntudesk.vnc.KeySyms
import io.github.trickspert.ubuntudesk.vnc.RfbClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DesktopActivity : AppCompatActivity(), DesktopView.Callbacks {

    private lateinit var b: ActivityDesktopBinding
    private lateinit var prefs: Prefs
    private var connecting = false
    private var lastClipboard: String? = null
    private val stickyButtons = HashMap<Int, Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityDesktopBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (prefs.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        // edge-to-edge: lift the extra-keys bar (and shrink the desktop) above the soft keyboard ourselves
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(0, 0, 0, ime.bottom)
            insets
        }

        b.desktop.callbacks = this
        b.desktop.trackpadMode = prefs.trackpadMode
        setupToolbar()
        setupExtraKeys()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LinuxState.phase.collect { onPhase(it) }
            }
        }
        if (LinuxState.phase.value !is Phase.Running) LinuxService.send(this, LinuxService.ACTION_START)
    }

    private fun onPhase(p: Phase) {
        when (p) {
            is Phase.Running -> { status("Connecting…"); connect() }
            is Phase.Starting -> status("Starting Ubuntu… (first start can take a minute)")
            is Phase.Failed -> { status("Could not start: ${p.message}"); b.statusProgress.isVisible = false }
            else -> {}
        }
    }

    private fun status(text: String?) {
        b.statusBox.isVisible = text != null
        b.statusProgress.isVisible = true
        b.statusText.text = text ?: ""
    }

    private fun connect() {
        if (connecting || b.desktop.client?.isConnected == true) return
        connecting = true
        lifecycleScope.launch {
            var lastError: Throwable? = null
            for (attempt in 1..30) {
                val client = RfbClient(b.desktop)
                val ok = withContext(Dispatchers.IO) {
                    try { client.connect("127.0.0.1", LinuxService.PORT); true } catch (t: Throwable) { lastError = t; false }
                }
                if (ok) {
                    b.desktop.client = client
                    connecting = false
                    return@launch
                }
                if (LinuxState.phase.value !is Phase.Running) break
                delay(500)
            }
            connecting = false
            status("Could not connect: ${lastError?.message}")
            b.statusProgress.isVisible = false
        }
    }

    // ------------------------------------------------------------------ DesktopView.Callbacks

    override fun onConnected(width: Int, height: Int) {
        status(null)
        b.desktop.requestFocus()
        syncClipboardToRemote()
        if (!prefs.seenDesktopHint) {
            prefs.seenDesktopHint = true
            Toast.makeText(this, getString(R.string.desktop_hint), Toast.LENGTH_LONG).show()
        }
    }

    override fun onDisconnected(error: Throwable?) {
        b.desktop.client = null
        if (isFinishing) return
        if (LinuxState.phase.value is Phase.Running) {
            status("Reconnecting…"); connect()
        } else {
            Toast.makeText(this, "The desktop session ended", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onRemoteClipboard(text: String) {
        lastClipboard = text
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Ubuntu", text))
    }

    override fun onStickyModifiersChanged(active: Set<Int>) {
        stickyButtons.forEach { (sym, btn) -> btn.isSelected = sym in active; btn.alpha = if (sym in active) 1f else 0.85f }
    }

    private fun syncClipboardToRemote() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = try { cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() } catch (_: Exception) { null }
        if (text != null && text != lastClipboard) {
            lastClipboard = text
            b.desktop.client?.sendClipboard(text)
        }
    }

    // ------------------------------------------------------------------ toolbar

    private fun setupToolbar() {
        b.toolbarHandle.setOnClickListener { toggleToolbar() }
        b.btnKeyboard.setOnClickListener { toggleSoftKeyboard() }
        b.btnKeys.setOnClickListener { b.extraKeys.isVisible = !b.extraKeys.isVisible }
        updateModeButton()
        b.btnMode.setOnClickListener {
            prefs.trackpadMode = !prefs.trackpadMode
            b.desktop.trackpadMode = prefs.trackpadMode
            updateModeButton()
            Toast.makeText(this, if (prefs.trackpadMode) R.string.mode_trackpad_hint else R.string.mode_touch_hint, Toast.LENGTH_SHORT).show()
        }
        b.btnZoom.setOnClickListener { b.desktop.resetZoom() }
        b.btnCapture.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 26) {
                b.desktop.requestFocus()
                b.desktop.requestPointerCapture()
                Toast.makeText(this, R.string.capture_hint, Toast.LENGTH_LONG).show()
                toggleToolbar(false)
            }
        }
        b.btnStop.setOnClickListener {
            LinuxService.send(this, LinuxService.ACTION_STOP)
            finish()
        }
        b.btnClose.setOnClickListener { finish() }
    }

    private fun updateModeButton() {
        b.btnMode.text = getString(if (prefs.trackpadMode) R.string.mode_trackpad else R.string.mode_touch)
    }

    private fun toggleToolbar(show: Boolean = !b.toolbar.isVisible) {
        b.toolbar.isVisible = show
    }

    private fun toggleSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        b.desktop.requestFocus()
        @Suppress("DEPRECATION")
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
        b.extraKeys.isVisible = true
    }

    private fun setupExtraKeys() {
        val keys = listOf(
            "Esc" to KeySyms.ESCAPE, "Tab" to KeySyms.TAB,
            "Ctrl" to KeySyms.CONTROL_L, "Alt" to KeySyms.ALT_L, "Super" to KeySyms.SUPER_L, "Shift" to KeySyms.SHIFT_L,
            "←" to KeySyms.LEFT, "↑" to KeySyms.UP, "↓" to KeySyms.DOWN, "→" to KeySyms.RIGHT,
            "Home" to KeySyms.HOME, "End" to KeySyms.END, "PgUp" to KeySyms.PAGE_UP, "PgDn" to KeySyms.PAGE_DOWN,
            "Del" to KeySyms.DELETE, "Ins" to KeySyms.INSERT,
        ) + (1..12).map { "F$it" to KeySyms.F1 + it - 1 }
        val row = b.extraKeysRow
        val dp = resources.displayMetrics.density
        for ((label, sym) in keys) {
            val btn = Button(this, null, 0, R.style.ExtraKey)
            btn.text = label
            btn.isAllCaps = false
            btn.gravity = Gravity.CENTER
            btn.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (40 * dp).toInt()).apply {
                marginEnd = (4 * dp).toInt()
            }
            btn.minWidth = (48 * dp).toInt()
            btn.setOnClickListener {
                b.desktop.tapKeysym(sym)
                b.desktop.requestFocus()
            }
            if (KeySyms.isModifier(sym)) stickyButtons[sym] = btn
            row.addView(btn)
        }
        val paste = Button(this, null, 0, R.style.ExtraKey).apply {
            text = getString(R.string.paste_text)
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (40 * dp).toInt())
            setOnClickListener {
                // types the Android clipboard (works in apps that ignore the shared clipboard)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.primaryClip?.getItemAt(0)?.coerceToText(this@DesktopActivity)?.let { b.desktop.typeText(it) }
            }
        }
        row.addView(paste)
    }

    // ------------------------------------------------------------------ keys

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            val src = event.source
            if (src and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE) {
                // secondary mouse button reported as BACK
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) b.desktop.mouseBackKey(true)
                if (event.action == KeyEvent.ACTION_UP) b.desktop.mouseBackKey(false)
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                if (b.extraKeys.isVisible && !b.toolbar.isVisible) b.extraKeys.isVisible = false else toggleToolbar()
            }
            return true
        }
        if (b.desktop.client != null && b.desktop.handleKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { hideSystemBars(); syncClipboardToRemote() } else b.desktop.releaseAll()
    }

    override fun onResume() {
        super.onResume()
        b.desktop.client?.requestFullUpdate()
    }

    override fun onPause() {
        b.desktop.releaseAll()
        super.onPause()
    }

    override fun onDestroy() {
        b.desktop.client?.let { c -> b.desktop.client = null; c.close() }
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
