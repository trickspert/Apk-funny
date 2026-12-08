package io.github.trickspert.ubuntudesk.shell

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import io.github.trickspert.ubuntudesk.ui.Backdrop
import io.github.trickspert.ubuntudesk.ui.Clock
import io.github.trickspert.ubuntudesk.ui.Fonts
import io.github.trickspert.ubuntudesk.ui.GlassPainter
import io.github.trickspert.ubuntudesk.ui.GlassTheme

/** What the shell needs from the activity hosting it. */
interface ShellHost {
    val agent: AgentClient?
    val keyboardVisible: Boolean
    val builtInKeyboard: Boolean
    val touchMode: Boolean
    val maximizeNew: Boolean
    val dockAutoHide: Boolean
    fun toggleKeyboard(show: Boolean? = null)
    fun setDark(dark: Boolean)
    fun setGlass(level: Float)
    fun setTouchMode(touch: Boolean)
    fun setBuiltInKeyboard(builtIn: Boolean)
    fun setMaximizeNew(on: Boolean)
    fun setDockAutoHide(on: Boolean)
    fun brightness(): Float
    fun setBrightness(v: Float)
    fun openWifiSettings()
    fun network(): NetState
    fun battery(): BatteryState
    fun resetZoom()
    fun leaveDesktop()
    fun shutDown()
    fun restartDesktop()
    fun about(): String
    /** Framebuffer rect (X pixels) -> on-screen rect. */
    fun fbToView(r: Rect): RectF
    /** A copy of part of the framebuffer, scaled to at most [maxSide] px. */
    fun cropFramebuffer(r: Rect, maxSide: Int): Bitmap?
    fun dockLayoutChanged()
    fun persistDock(ids: List<String>)
    fun savedDock(): List<String>?
    /** Built-in keyboard output into Linux. */
    fun sendKeysym(sym: Int)
    fun sendText(t: String)
    fun toggleSticky(sym: Int)
    val stickyMods: Set<Int>
    fun pasteClipboard()
    /** The built-in keyboard's height changed (0 = hidden): lift the desktop. */
    fun keyboardHeightChanged(px: Int)
}

data class NetState(val connected: Boolean, val wifi: Boolean, val cellular: Boolean, val bars: Int, val label: String)
data class BatteryState(val level: Float, val charging: Boolean, val present: Boolean)

/** Everything the agent told us about the Linux session. */
class ShellModel {
    var apps: List<AppEntry> = emptyList()
    var appsById: Map<String, AppEntry> = emptyMap()
    var windows: List<WinEntry> = emptyList()
    var activeXid = 0L
    var appName = ""
    var menu: List<MenuEntry> = emptyList()
    var menuXid = 0L
    var browser = ""
    var agentUp = false
    val icons = HashMap<String, Bitmap?>()
    val thumbs = HashMap<Long, Bitmap>()

    val activeWindow get() = windows.firstOrNull { it.xid == activeXid }
    fun windowsOf(app: String) = windows.filter { it.app == app }.sortedByDescending { it.z }
    fun isRunning(app: String) = windows.any { it.app == app }
}

/** A piece of shell UI drawn on the shared canvas. */
abstract class Layer(val s: ShellView) {
    open val modal get() = false
    abstract val visible: Boolean
    /** @return true while animating. */
    abstract fun draw(c: Canvas, now: Long): Boolean
    /** Touch in view coordinates. Return true to consume. */
    open fun touch(e: MotionEvent): Boolean = false
    /** Does a touch at (x, y) belong to this layer (non-modal layers)? */
    open fun hit(x: Float, y: Float): Boolean = false
    open fun dismiss() {}
    open fun wantsText() = false
    open fun text(t: String) {}
    open fun key(code: Int): Boolean = false
}

/**
 * The macOS-style shell drawn by Android on top of the Linux framebuffer: menu bar with the app's
 * real menus, dock, Spotlight, Apps, Control Center, notifications and window overview.
 * All surfaces are Liquid Glass over a blurred copy of what is underneath.
 */
@SuppressLint("ViewConstructor")
class ShellView(context: Context, val host: ShellHost) : View(context), AgentListener {
    val dp = resources.displayMetrics.density
    val theme = GlassTheme()
    val backdrop = Backdrop()
    val glass: GlassPainter
    val model = ShellModel()
    /** The built-in browser (null in tests and if WebView is missing). */
    var nativeApp: NativeApp? = null
        set(v) { field = v; onApps(agentApps); dock.rebuild() }
    private var agentApps: List<AppEntry> = emptyList()

    val ripple: RippleLayer
    val dock: DockLayer
    val menuBar: MenuBarLayer
    val notifications: NotificationsLayer
    val switcher: SwitcherLayer
    val launchpad: LaunchpadLayer
    val dockMenu: MenuPanelLayer
    val menus: MenuPanelLayer
    val controlCenter: ControlCenterLayer
    val notificationCenter: NotificationCenterLayer
    val spotlight: SpotlightLayer
    val toast: ToastLayer
    val status: StatusLayer
    val keyboard: KeyboardLayer

    /** Bottom-to-top drawing order; touches go top-to-bottom. */
    private val layers: List<Layer>
    private var touchOwner: Layer? = null
    private var swallow = false

    init {
        Fonts.init(context)
        glass = GlassPainter(context, theme, backdrop)
        // menu panels first: the menu bar and dock hook into them while being built
        dockMenu = MenuPanelLayer(this)
        menus = MenuPanelLayer(this)
        ripple = RippleLayer(this)
        dock = DockLayer(this)
        menuBar = MenuBarLayer(this)
        notifications = NotificationsLayer(this)
        switcher = SwitcherLayer(this)
        launchpad = LaunchpadLayer(this)
        controlCenter = ControlCenterLayer(this)
        notificationCenter = NotificationCenterLayer(this)
        spotlight = SpotlightLayer(this)
        toast = ToastLayer(this)
        status = StatusLayer(this)
        keyboard = KeyboardLayer(this)
        // the keyboard is on top so typing never dismisses Spotlight
        layers = listOf(ripple, switcher, launchpad, dock, menuBar, notifications, notificationCenter,
            controlCenter, dockMenu, menus, spotlight, toast, status, keyboard)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    val menuBarHeight get() = 30f * dp
    /** Height kept free at the bottom of the X screen for the dock (0 when it hides itself). */
    val dockReserve get() = if (host.dockAutoHide) 0f else dock.reserveHeight

    fun anim() = postInvalidateOnAnimation()

    fun haptic(kind: Int = HapticFeedbackConstants.CLOCK_TICK) { performHapticFeedback(kind) }

    fun closeAll(except: Layer? = null) {
        for (l in layers) if (l !== except && l.modal && l.visible) l.dismiss()
    }

    val anyModal get() = layers.any { it.modal && it.visible }

    override fun onDraw(c: Canvas) {
        val now = Clock.now()
        var animating = false
        for (l in layers) {
            if (!l.visible) continue
            if (l.draw(c, now)) animating = true
        }
        if (animating) postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------------ touch routing

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            touchOwner = null; swallow = false
            for (l in layers.asReversed()) {
                if (!l.visible) continue
                if (l.modal) {
                    if (l.touch(e)) { touchOwner = l } else { l.dismiss(); swallow = true }
                    invalidate()
                    return true
                }
                if (l.hit(e.x, e.y) && l.touch(e)) { touchOwner = l; invalidate(); return true }
            }
            return false
        }
        if (swallow) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) swallow = false
            return true
        }
        val o = touchOwner ?: return false
        o.touch(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) touchOwner = null
        invalidate()
        return true
    }

    // ------------------------------------------------------------------ physical mouse

    private var hoveringDock = false

    /** Over shell UI the Android arrow shows (the X cursor is only drawn on the desktop). */
    fun overShell(x: Float, y: Float) = anyModal || layers.any { it.visible && !it.modal && it !== ripple && it.hit(x, y) }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        val inDock = dock.hit(e.x, e.y) && e.actionMasked != MotionEvent.ACTION_HOVER_EXIT
        if (inDock || hoveringDock) { dock.hover(e.x, e.y, inDock); hoveringDock = inDock }
        return overShell(e.x, e.y)
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): android.view.PointerIcon? =
        if (overShell(event.getX(pointerIndex), event.getY(pointerIndex))) android.view.PointerIcon.getSystemIcon(context, android.view.PointerIcon.TYPE_ARROW) else null

    // ------------------------------------------------------------------ text input (Spotlight, Apps search)

    fun textLayer(): Layer? = layers.asReversed().firstOrNull { it.visible && it.wantsText() && (it !is KeyboardLayer) }
    val wantsText get() = textLayer() != null

    /** From the built-in keyboard or a hardware keyboard. @return true if consumed. */
    fun typeText(t: String): Boolean { val l = textLayer() ?: return false; l.text(t); invalidate(); return true }
    fun keyCode(code: Int): Boolean { val l = textLayer() ?: return false; val r = l.key(code); invalidate(); return r }

    override fun onCheckIsTextEditor() = wantsText && !host.builtInKeyboard

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!wantsText) return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean { typeText(text.toString()); return true }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength) { keyCode(KeyEvent.KEYCODE_DEL) }; return true
            }
            override fun performEditorAction(actionCode: Int): Boolean { keyCode(KeyEvent.KEYCODE_ENTER); return true }
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (event.unicodeChar != 0 && event.keyCode != KeyEvent.KEYCODE_ENTER && event.keyCode != KeyEvent.KEYCODE_DEL) {
                        typeText(String(Character.toChars(event.unicodeChar)))
                    } else keyCode(event.keyCode)
                }
                return true
            }
        }
    }

    // ------------------------------------------------------------------ actions used by several layers

    fun launch(appId: String) {
        nativeApp?.let { n -> if (appId == n.id) { n.activate(); return }; n.yieldToLinux() }
        val a = host.agent ?: return
        a.cmd("launch", "app" to appId)
        dock.bounce(appId)
    }

    fun openUri(uri: String) {
        val n = nativeApp
        if (n != null && (uri.startsWith("http://") || uri.startsWith("https://"))) { n.openUrl(uri); return }
        host.agent?.cmd("launch", "uri" to uri)
    }

    /** Brings a Linux window forward (the built-in browser steps aside). */
    fun activateWindow(xid: Long) {
        nativeApp?.yieldToLinux()
        host.agent?.cmd("activate", "xid" to xid)
    }

    /** The built-in app gained or lost the focus. */
    fun nativeFocusChanged() { menuBar.activeChanged(); invalidate() }

    fun isRunning(appId: String): Boolean = nativeApp?.takeIf { it.id == appId }?.isOpen ?: model.isRunning(appId)

    fun activateApp(appId: String) {
        nativeApp?.let { n -> if (appId == n.id) { n.activate(); return } }
        val wins = model.windowsOf(appId)
        if (wins.isEmpty()) { launch(appId); return }
        val active = wins.firstOrNull { it.active && !it.minimized }
        val target = if (active != null && wins.size > 1) wins.last() else (active ?: wins.first())
        nativeApp?.yieldToLinux()
        if (active != null && wins.size == 1) return
        host.agent?.cmd("activate", "xid" to target.xid)
    }

    fun windowCmd(cmd: String, xid: Long = model.activeXid, vararg extra: Pair<String, Any?>) {
        if (xid == 0L) return
        host.agent?.cmd(cmd, "xid" to xid, *extra)
    }

    fun iconFor(appId: String): Bitmap? = model.appsById[appId]?.icon

    /** Named theme icons (folders, trash) fetched once from the agent. */
    fun namedIcon(name: String): Bitmap? {
        if (!model.icons.containsKey(name)) {
            model.icons[name] = null
            host.agent?.icon(name, 128) { b -> model.icons[name] = b; invalidate() }
        }
        return model.icons[name]
    }

    fun appName(appId: String) = model.appsById[appId]?.name ?: appId.removeSuffix(".desktop").substringAfterLast('.')

    fun showToast(text: String) = toast.show(text)

    // ------------------------------------------------------------------ agent events

    override fun onAgentConnected(browser: String) {
        model.browser = browser; model.agentUp = true
        dock.rebuild(); invalidate()
    }

    override fun onAgentLost() { model.agentUp = false; invalidate() }

    override fun onApps(apps: List<AppEntry>) {
        agentApps = apps
        val n = nativeApp
        val all = if (n == null) apps else listOf(AppEntry(n.id, n.name, "Web Browser", "Network;WebBrowser;",
            listOf("browser", "internet", "web", "safari", "chrome", "google", "www"), n.icon)) + apps
        model.apps = all; model.appsById = all.associateBy { it.id }
        dock.rebuild(); launchpad.appsChanged(); invalidate()
    }

    override fun onAppsChanged() { host.agent?.cmd("apps", "size" to 128) }

    override fun onWindows(active: Long, appName: String, list: List<WinEntry>) {
        val prevActive = model.activeXid
        model.windows = list; model.activeXid = active; model.appName = appName
        val live = list.map { it.xid }.toSet()
        model.thumbs.keys.retainAll(live)
        dock.windowsChanged()
        dock.landed(list.map { it.app }.toSet())
        switcher.windowsChanged()
        if (active != prevActive) menuBar.activeChanged()
        if (active != 0L) postDelayed({ captureThumb(active) }, 450)
        invalidate()
    }

    fun captureThumb(xid: Long) {
        val w = model.windows.firstOrNull { it.xid == xid && it.active && !it.minimized } ?: return
        host.cropFramebuffer(w.frame, (360 * dp).toInt())?.let { model.thumbs[xid] = it }
    }

    override fun onMenu(xid: Long, parent: Int?, items: List<MenuEntry>) {
        if (parent == null) {
            if (xid == model.activeXid || xid == 0L) { model.menu = items; model.menuXid = xid }
            menuBar.menuChanged()
        } else menuBar.submenuLoaded(xid, parent, items)
        invalidate()
    }

    override fun onNotify(n: Notice) { notifications.post(n); invalidate() }

    override fun onNotifyClosed(nid: Long) { notifications.closed(nid); invalidate() }

    override fun onOpenUrl(url: String) {
        val n = nativeApp
        if (n != null) n.openUrl(url) else host.agent?.cmd("launch", "uri" to url)
    }
}
