package io.github.trickspert.ubuntudesk.web

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import io.github.trickspert.ubuntudesk.Dex
import io.github.trickspert.ubuntudesk.shell.MItem
import io.github.trickspert.ubuntudesk.shell.NativeApp
import io.github.trickspert.ubuntudesk.shell.ShellView
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Fonts
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The built-in browser: a Liquid Glass window over the Linux desktop, drawn by Android with the
 * phone's own WebView (Chromium). It uses Android's network directly, so it works wherever the
 * phone has Wi-Fi or mobile data, independent of the Linux side.
 *
 * Tabs, address field (search or URL), back/forward/reload, downloads to the phone's Download
 * folder, file uploads, full-screen video, links that open other apps, desktop or mobile sites,
 * and recovery when a page's renderer process is killed (instead of the app going down with it).
 */
@SuppressLint("ViewConstructor", "SetJavaScriptEnabled")
class WebBrowser(
    private val activity: AppCompatActivity,
    private val shell: ShellView,
    private val overlayParent: ViewGroup,
) : FrameLayout(activity), NativeApp {

    override val id = "@web"
    override val name = "Web"
    override val icon: Bitmap by lazy { WebIcon.make(192) }

    private val dp = resources.displayMetrics.density
    private val prefs = activity.getSharedPreferences("web", Context.MODE_PRIVATE)

    private inner class Tab(var web: WebView) {
        var title = ""
        var url: String? = null
        var progress = 100
        var loading = false
    }

    private val tabs = ArrayList<Tab>()
    private var cur = -1
    private val current get() = tabs.getOrNull(cur)

    private enum class State { CLOSED, MINIMIZED, OPEN }
    private var state = State.CLOSED
    private var maximized = true
    private var normal = RectF()
    private var imeInset = 0
    private var restored = false
    private var lastClosed: List<String> = emptyList()

    override var focused = false; private set
    override val isOpen get() = state != State.CLOSED

    private var desktopSites: Boolean = prefs.getString("sites", "auto").let {
        when (it) { "desktop" -> true; "mobile" -> false; else -> Dex.isDesk(activity) || resources.configuration.smallestScreenWidthDp >= 600 }
    }
    private var engine: String = prefs.getString("engine", "google") ?: "google"
    private val searchUrl get() = when (engine) {
        "duckduckgo" -> "https://duckduckgo.com/?q="
        "bing" -> "https://www.bing.com/search?q="
        else -> WebUrls.SEARCH
    }

    private val win = Window()
    private val chrome = Chrome()
    private val content = FrameLayout(activity)
    private val addr = EditText(activity)
    private val grip = Grip()
    private val radius = 14f * dp
    private val toolbarH = 52f * dp
    private val stripH = 34f * dp
    private val chromeH get() = toolbarH + if (tabs.size > 1) stripH else 0f

    private var fullView: View? = null
    private var fullCb: WebChromeClient.CustomViewCallback? = null
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var pendingDownload: DownloadManager.Request? = null
    private var pendingName = ""

    private val picker = activity.activityResultRegistry.register("ud-web-files", ActivityResultContracts.StartActivityForResult()) { r ->
        fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data)); fileCb = null
    }
    private val storagePermission = activity.activityResultRegistry.register("ud-web-storage", ActivityResultContracts.RequestPermission()) { ok ->
        val req = pendingDownload; pendingDownload = null
        if (ok && req != null) enqueue(req, pendingName) else if (req != null) shell.showToast("Downloads need permission to use the phone's storage")
    }

    private val desktopUa: String by lazy {
        val def = try { WebSettings.getDefaultUserAgent(activity) } catch (_: Exception) { "" }
        val chrome = Regex("Chrome/[\\d.]+").find(def)?.value ?: "Chrome/124.0.0.0"
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $chrome Safari/537.36"
    }

    init {
        clipChildren = false
        win.visibility = GONE
        win.clipToOutline = true
        win.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setRoundRect(0, 0, v.width, v.height, radius) }
        }
        win.elevation = 24f * dp
        win.setBackgroundColor(Color.WHITE)
        win.addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        win.addView(chrome, LayoutParams(LayoutParams.MATCH_PARENT, toolbarH.toInt()))
        addr.apply {
            visibility = GONE
            background = null
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            typeface = Fonts.regular
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), 0)
            hint = "Search or enter website name"
            setSelectAllOnFocus(true)
            setOnEditorActionListener { _, action, ev ->
                if (action == EditorInfo.IME_ACTION_GO || ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    val t = text.toString(); stopEditing(); load(WebUrls.resolve(t).let { u -> if (u.startsWith(WebUrls.SEARCH)) searchUrl + u.removePrefix(WebUrls.SEARCH) else u }); true
                } else false
            }
            setOnFocusChangeListener { _, has -> if (!has) stopEditing() }
        }
        win.addView(addr, LayoutParams(0, 0))
        win.addView(grip, LayoutParams((26 * dp).toInt(), (26 * dp).toInt(), Gravity.BOTTOM or Gravity.END))
        addView(win, LayoutParams(0, 0))
    }

    // ------------------------------------------------------------------ geometry

    /** Free space between the menu bar and the dock (or the keyboard). */
    private fun area(): RectF {
        val top = shell.menuBarHeight
        val bottom = height - max(shell.dockReserve, imeInset.toFloat())
        return RectF(0f, top, width.toFloat(), max(top + 220f * dp, bottom))
    }

    private fun targetRect(): RectF {
        val a = area()
        if (maximized) return RectF(a.left, a.top, a.right, a.bottom - 2f * dp)
        if (normal.isEmpty) {
            val w = min(a.width() * 0.78f, 1280f * dp); val h = min(a.height() * 0.88f, 900f * dp)
            normal = RectF(a.centerX() - w / 2, a.top + (a.height() - h) / 2, a.centerX() + w / 2, a.top + (a.height() + h) / 2)
        }
        val r = RectF(normal)
        val w = min(r.width(), a.width()); val h = min(r.height(), a.height())
        val l = r.left.coerceIn(a.left, a.right - w); val t = r.top.coerceIn(a.top, a.bottom - h)
        return RectF(l, t, l + w, t + h)
    }

    private fun applyRect(r: RectF) {
        val lp = win.layoutParams as LayoutParams
        val w = r.width().toInt(); val h = r.height().toInt(); val l = r.left.toInt(); val t = r.top.toInt()
        if (lp.width == w && lp.height == h && lp.leftMargin == l && lp.topMargin == t) return
        lp.width = w; lp.height = h; lp.leftMargin = l; lp.topMargin = t; lp.gravity = Gravity.TOP or Gravity.START
        win.layoutParams = lp
    }

    private fun relayoutChrome() {
        (chrome.layoutParams as LayoutParams).height = chromeH.toInt()
        (content.layoutParams as LayoutParams).topMargin = chromeH.toInt()
        chrome.requestLayout(); content.requestLayout()
        grip.visibility = if (maximized) GONE else VISIBLE
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (state == State.OPEN) post { applyRect(targetRect()) }
    }

    /** The Android keyboard's height, so the page stays above it. */
    fun setImeInset(px: Int) {
        if (px == imeInset) return
        imeInset = px
        if (state == State.OPEN) applyRect(targetRect())
    }

    /** The dock or menu bar changed size. */
    fun shellLayoutChanged() { if (state == State.OPEN && width > 0) applyRect(targetRect()) }

    private fun screenRect(): RectF {
        val lp = win.layoutParams as LayoutParams
        return RectF(lp.leftMargin.toFloat(), lp.topMargin.toFloat(), (lp.leftMargin + lp.width).toFloat(), (lp.topMargin + lp.height).toFloat())
    }

    /** Is (x, y) on the browser window (screen coordinates)? */
    fun claims(x: Float, y: Float) = state == State.OPEN && win.visibility == VISIBLE && screenRect().contains(x, y)

    override fun windowRect(): RectF? = if (state == State.OPEN) screenRect() else null

    // ------------------------------------------------------------------ window state

    fun setFocus(f: Boolean) {
        if (f == focused) return
        focused = f
        if (!f && addr.visibility == VISIBLE) stopEditing()
        chrome.invalidate()
        shell.nativeFocusChanged()
    }

    override fun activate() {
        when (state) {
            State.CLOSED -> openWindow()
            State.MINIMIZED -> { state = State.OPEN; animateIn() }
            State.OPEN -> {}
        }
        setFocus(true)
        shell.dock.nativeChanged()
    }

    private fun openWindow() {
        if (width == 0) { post { openWindow() }; return }
        maximized = width / dp < 1000f
        if (!restored) {
            restored = true
            val saved = prefs.getString("tabs", "")!!.split('\n').filter { it.isNotBlank() }
            if (saved.isNotEmpty()) {
                saved.forEach { newTab(it, select = false) }
                select(prefs.getInt("cur", 0).coerceIn(0, tabs.size - 1))
            }
        }
        if (tabs.isEmpty()) newTab(WebUrls.START)
        state = State.OPEN
        relayoutChrome()
        animateIn()
    }

    override fun hide() {
        if (state != State.OPEN) return
        state = State.MINIMIZED
        setFocus(false)
        animateOut { win.visibility = GONE }
        shell.dock.nativeChanged()
    }

    override fun yieldToLinux() {
        if (state == State.OPEN && maximized && focused) hide() else setFocus(false)
    }

    /** Closes the window and its tabs (they can be reopened from History). */
    fun closeWindow() {
        if (state == State.CLOSED) return
        lastClosed = tabs.mapNotNull { it.url }.filter { it != WebUrls.START }
        state = State.CLOSED
        setFocus(false)
        animateOut {
            win.visibility = GONE
            for (t in tabs) destroy(t.web)
            tabs.clear(); cur = -1
            content.removeAllViews()
            saveTabs()
        }
        shell.dock.nativeChanged()
    }

    override fun quit() = closeWindow()

    fun toggleZoom() {
        val from = screenRect()
        if (!maximized) normal = RectF(from)
        maximized = !maximized
        relayoutChrome()
        val to = targetRect()
        applyRect(to)
        morph(from, to)
    }

    fun tile(how: String) {
        val a = area()
        val from = screenRect()
        maximized = false
        normal = when (how) {
            "left" -> RectF(a.left + 4 * dp, a.top + 4 * dp, a.centerX() - 2 * dp, a.bottom - 2 * dp)
            "right" -> RectF(a.centerX() + 2 * dp, a.top + 4 * dp, a.right - 4 * dp, a.bottom - 2 * dp)
            else -> { val w = a.width() * 0.7f; val h = a.height() * 0.84f; RectF(a.centerX() - w / 2, a.centerY() - h / 2, a.centerX() + w / 2, a.centerY() + h / 2) }
        }
        relayoutChrome()
        val to = targetRect(); applyRect(to); morph(from, to)
    }

    // ------------------------------------------------------------------ animation

    private fun animateIn() {
        val r = targetRect()
        relayoutChrome()
        applyRect(r)
        win.visibility = VISIBLE
        win.animate().cancel()
        val icon = shell.dock.iconRect(id)
        win.pivotX = 0f; win.pivotY = 0f
        if (icon != null) {
            win.scaleX = icon.width() / r.width(); win.scaleY = icon.height() / r.height()
            win.translationX = icon.left - r.left; win.translationY = icon.top - r.top
            win.alpha = 0.3f
        } else {
            win.scaleX = 0.94f; win.scaleY = 0.94f
            win.translationX = r.width() * 0.03f; win.translationY = r.height() * 0.03f; win.alpha = 0f
        }
        win.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f).alpha(1f)
            .setDuration(420).setInterpolator(Ease.emphasized).withEndAction(null).start()
    }

    private fun animateOut(end: () -> Unit) {
        val r = screenRect()
        val icon = shell.dock.iconRect(id)
        win.animate().cancel()
        win.pivotX = 0f; win.pivotY = 0f
        val a = win.animate().setDuration(340).setInterpolator(Ease.emphasized)
        if (icon != null && r.width() > 0) {
            a.scaleX(icon.width() / r.width()).scaleY(icon.height() / r.height())
                .translationX(icon.left - r.left).translationY(icon.top - r.top).alpha(0f)
        } else a.scaleX(0.94f).scaleY(0.94f).translationX(r.width() * 0.03f).translationY(r.height() * 0.03f).alpha(0f)
        a.withEndAction {
            end()
            win.scaleX = 1f; win.scaleY = 1f; win.translationX = 0f; win.translationY = 0f; win.alpha = 1f
        }.start()
    }

    /** Window moved from [from] to [to] (already applied): play the change as a smooth zoom. */
    private fun morph(from: RectF, to: RectF) {
        if (to.width() <= 0 || to.height() <= 0) return
        win.animate().cancel()
        win.pivotX = 0f; win.pivotY = 0f
        win.scaleX = from.width() / to.width(); win.scaleY = from.height() / to.height()
        win.translationX = from.left - to.left; win.translationY = from.top - to.top
        win.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f).setDuration(320).setInterpolator(Ease.emphasized).start()
    }

    // ------------------------------------------------------------------ tabs

    private fun newWebView(): WebView = WebView(activity).apply {
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = true
            userAgentString = if (desktopSites) desktopUa else null
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        isFocusable = true; isFocusableInTouchMode = true
        setBackgroundColor(Color.WHITE)
        webViewClient = PageClient()
        webChromeClient = UiClient()
        setDownloadListener { url, ua, disposition, mime, _ -> download(url, ua, disposition, mime) }
        setOnLongClickListener { v -> linkMenu(v as WebView) }
    }

    private fun startUrl() = WebUrls.START + if (shell.theme.dark) "?dark=1" else ""

    private fun newTab(url: String, select: Boolean = true): Tab {
        val t = Tab(newWebView())
        tabs += t
        t.url = url
        if (url.startsWith(WebUrls.START)) t.web.loadUrl(startUrl()) else t.web.loadUrl(url)
        if (select || cur < 0) select(tabs.size - 1)
        relayoutChrome(); chrome.invalidate()
        return t
    }

    private fun select(i: Int) {
        if (i !in tabs.indices) return
        cur = i
        content.removeAllViews()
        val w = tabs[i].web
        (w.parent as? ViewGroup)?.removeView(w)
        content.addView(w, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        chrome.invalidate()
        if (focused) shell.nativeFocusChanged()
        saveTabs()
    }

    private fun closeTab(i: Int) {
        if (i !in tabs.indices) return
        if (tabs.size == 1) { closeWindow(); return }
        val t = tabs.removeAt(i)
        if (t.web.parent != null) content.removeView(t.web)
        destroy(t.web)
        select(if (i <= cur) max(0, cur - 1) else cur)
        relayoutChrome(); chrome.invalidate()
    }

    private fun destroy(w: WebView) {
        try { (w.parent as? ViewGroup)?.removeView(w); w.stopLoading(); w.destroy() } catch (_: Exception) {}
    }

    private fun tabOf(v: WebView?) = tabs.firstOrNull { it.web === v }

    fun load(url: String) {
        val t = current ?: newTab(url).also { return }
        t.url = url
        if (url.startsWith(WebUrls.START)) t.web.loadUrl(startUrl()) else t.web.loadUrl(url)
        t.web.requestFocus()
        chrome.invalidate()
    }

    /** Where the Linux file system lives on the phone, for file:// links opened inside Linux. */
    var linuxRoot: java.io.File? = null

    override fun openUrl(link: String) {
        val root = linuxRoot
        val url = if (root != null && link.startsWith("file:///") && !link.startsWith("file:///android_asset/") &&
            !link.startsWith("file://" + root.absolutePath)) "file://" + root.absolutePath + link.removePrefix("file://") else link
        val wasOpen = state == State.OPEN
        if (state == State.CLOSED) { restored = true; maximized = width / dp < 1000f }
        val t = current
        if (t != null && (t.url == null || t.url!!.startsWith(WebUrls.START)) && !t.loading) load(url) else newTab(url)
        if (!wasOpen) { state = State.OPEN; animateIn() }
        setFocus(true)
        shell.dock.nativeChanged()
    }

    private fun saveTabs() {
        prefs.edit().putString("tabs", tabs.mapNotNull { it.url }.filter { !it.startsWith(WebUrls.START) }.joinToString("\n"))
            .putInt("cur", max(0, cur)).apply()
    }

    fun onPause() { saveTabs() }

    // ------------------------------------------------------------------ address field

    fun startEditing() {
        if (state != State.OPEN) return
        val p = chrome.pill
        val lp = addr.layoutParams as LayoutParams
        lp.width = p.width().toInt(); lp.height = p.height().toInt(); lp.leftMargin = p.left.toInt(); lp.topMargin = p.top.toInt()
        lp.gravity = Gravity.TOP or Gravity.START
        addr.layoutParams = lp
        addr.setTextColor(shell.theme.primaryText()); addr.setHintTextColor(shell.theme.tertiaryText())
        addr.setText(WebUrls.editable(current?.url))
        addr.visibility = VISIBLE
        addr.requestFocus()
        addr.selectAll()
        chrome.invalidate()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        addr.post { imm.showSoftInput(addr, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun stopEditing() {
        if (addr.visibility != VISIBLE) return
        addr.visibility = GONE
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(addr.windowToken, 0)
        chrome.invalidate()
    }

    // ------------------------------------------------------------------ actions

    private fun reload() { current?.let { if (it.loading) it.web.stopLoading() else it.web.reload() } }
    private fun back() { current?.web?.takeIf { it.canGoBack() }?.goBack() }
    private fun forward() { current?.web?.takeIf { it.canGoForward() }?.goForward() }

    private fun share() {
        val u = current?.url?.takeIf { !it.startsWith(WebUrls.START) } ?: return
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, u).putExtra(Intent.EXTRA_SUBJECT, current?.title)
        try { activity.startActivity(Intent.createChooser(i, "Share")) } catch (_: Exception) { copyLink() }
    }

    private fun copyLink() {
        val u = current?.url?.takeIf { !it.startsWith(WebUrls.START) } ?: return
        (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Link", u))
        shell.showToast("Link copied")
    }

    private fun pasteAndGo() {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val t = try { cm.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString() } catch (_: Exception) { null }
        if (!t.isNullOrBlank()) load(WebUrls.resolve(t))
    }

    private fun setDesktopSites(on: Boolean) {
        desktopSites = on
        prefs.edit().putString("sites", if (on) "desktop" else "mobile").apply()
        for (t in tabs) t.web.settings.userAgentString = if (on) desktopUa else null
        current?.web?.reload()
        shell.showToast(if (on) "Showing desktop websites" else "Showing mobile websites")
    }

    private fun setEngine(e: String) { engine = e; prefs.edit().putString("engine", e).apply() }

    private fun clearData() {
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies(null)
        for (t in tabs) { t.web.clearHistory(); t.web.clearCache(true) }
        lastClosed = emptyList()
        shell.showToast("History and website data cleared")
    }

    private fun showTabsMenu(anchor: RectF) {
        val items = ArrayList<MItem>()
        items += MItem.header("Tabs")
        for ((i, t) in tabs.withIndex()) items += MItem(t.title.ifEmpty { WebUrls.display(t.url).ifEmpty { "Start Page" } }, checked = i == cur) { select(i) }
        items += MItem.sep()
        items += MItem("New Tab", "⌘T") { newTab(WebUrls.START); startEditing() }
        if (tabs.size > 1) items += MItem("Close Other Tabs") { val keep = current; for (t in tabs.toList()) if (t !== keep) closeTab(tabs.indexOf(t)) }
        shell.closeAll(except = shell.menus)
        shell.menus.open(items, anchor, owner = this)
        shell.invalidate()
    }

    /** Long press on a link or image: open in a new tab, copy, share. */
    private fun linkMenu(w: WebView): Boolean {
        val hit = w.hitTestResult
        val extra = hit.extra ?: return false
        val link = when (hit.type) {
            WebView.HitTestResult.SRC_ANCHOR_TYPE, WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE, WebView.HitTestResult.IMAGE_TYPE -> extra
            else -> return false
        }
        val x = lastTouch[0]; val y = lastTouch[1]
        val items = arrayListOf(
            MItem.header(WebUrls.display(link).ifEmpty { link }),
            MItem("Open in New Tab") { newTab(link) },
            MItem("Open in Background") { newTab(link, select = false) },
            MItem("Copy Link") {
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Link", link))
                shell.showToast("Link copied")
            },
            MItem("Share…") { try { activity.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), "Share")) } catch (_: Exception) {} },
        )
        if (hit.type != WebView.HitTestResult.SRC_ANCHOR_TYPE) items += MItem("Download Image") { download(link, w.settings.userAgentString, null, null) }
        shell.closeAll(except = shell.menus)
        shell.menus.open(items, RectF(x, y, x + 1, y + 1), owner = this)
        shell.invalidate()
        return true
    }

    private val lastTouch = FloatArray(2)

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) { lastTouch[0] = ev.rawX; lastTouch[1] = ev.rawY }
        return super.dispatchTouchEvent(ev)
    }

    // ------------------------------------------------------------------ downloads

    private fun download(url: String, ua: String?, disposition: String?, mime: String?) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            shell.showToast("This kind of download is not supported here: try \"Request Desktop Website\" off or another site")
            return
        }
        val name = URLUtil.guessFileName(url, disposition, mime)
        val req = try {
            DownloadManager.Request(Uri.parse(url)).apply {
                if (!mime.isNullOrEmpty()) setMimeType(mime)
                if (!ua.isNullOrEmpty()) addRequestHeader("User-Agent", ua)
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                setTitle(name)
                setDescription("Web")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            }
        } catch (e: Exception) { shell.showToast("Download failed: ${e.message}"); return }
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingDownload = req; pendingName = name
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        enqueue(req, name)
    }

    private fun enqueue(req: DownloadManager.Request, name: String) {
        try {
            (activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            shell.showToast("Downloading $name to Download")
        } catch (e: Exception) {
            if (e is SecurityException && pendingDownload == null) {
                pendingDownload = req; pendingName = name
                storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else shell.showToast("Download failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ WebView callbacks

    private inner class PageClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val u = request.url
            return when (u.scheme?.lowercase()) {
                "http", "https", "file", "about", "data", "blob", "javascript" -> false
                "intent" -> {
                    try {
                        val i = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME).addCategory(Intent.CATEGORY_BROWSABLE)
                        i.component = null; i.selector = null
                        try { activity.startActivity(i) } catch (_: Exception) {
                            i.getStringExtra("browser_fallback_url")?.let { view.loadUrl(it) }
                        }
                    } catch (_: Exception) {}
                    true
                }
                else -> {
                    try { activity.startActivity(Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE)) }
                    catch (_: Exception) { shell.showToast("No app can open this link") }
                    true
                }
            }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            tabOf(view)?.let { t ->
                t.loading = true
                if (url != null && !url.startsWith("data:")) t.url = if (url.startsWith(WebUrls.START)) WebUrls.START else url
            }
            chrome.invalidate()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            tabOf(view)?.let { t ->
                t.loading = false; t.progress = 100
                if (url != null && !url.startsWith("data:")) t.url = if (url.startsWith(WebUrls.START)) WebUrls.START else url
                t.title = view.title?.takeIf { it.isNotBlank() && !it.startsWith("file:") } ?: ""
            }
            chrome.invalidate()
            if (focused) shell.nativeFocusChanged()
            saveTabs()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            val url = request.url.toString()
            val offline = !shell.host.network().connected
            view.loadDataWithBaseURL(null, errorPage(
                if (offline) "You're not connected to the internet" else "Web can't open this page",
                if (offline) "Turn on Wi-Fi or mobile data in Control Center, then try again."
                else "${WebUrls.display(url)}: ${error.description}", url), "text/html", "utf-8", url)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // The page's renderer was killed (low memory) or crashed: replace only that tab's view.
            val t = tabOf(view)
            destroy(view)
            if (t != null) {
                val url = t.url
                t.web = newWebView()
                t.loading = false
                t.web.loadDataWithBaseURL(null, errorPage("This page stopped working",
                    "Android closed it to free memory. Reload to open it again.", url ?: ""), "text/html", "utf-8", url)
                if (tabs.indexOf(t) == cur) select(cur)
            }
            chrome.invalidate()
            return true
        }
    }

    private inner class UiClient : WebChromeClient() {
        override fun onProgressChanged(view: WebView, p: Int) { tabOf(view)?.progress = p; chrome.invalidate() }
        override fun onReceivedTitle(view: WebView, title: String?) {
            tabOf(view)?.title = title?.takeIf { !it.startsWith("file:") && !it.startsWith("data:") } ?: ""
            chrome.invalidate()
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
            if (!isUserGesture) return false
            val t = Tab(newWebView())
            tabs += t
            select(tabs.size - 1)
            relayoutChrome()
            (resultMsg.obj as WebView.WebViewTransport).webView = t.web
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) { tabOf(window)?.let { closeTab(tabs.indexOf(it)) } }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (fullView != null) { callback.onCustomViewHidden(); return }
            fullView = view; fullCb = callback
            view.setBackgroundColor(Color.BLACK)
            overlayParent.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        override fun onHideCustomView() { exitFullscreen() }

        override fun onShowFileChooser(webView: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fileCb?.onReceiveValue(null)
            fileCb = cb
            return try { picker.launch(params.createIntent()); true } catch (_: Exception) { fileCb = null; false }
        }
    }

    private fun exitFullscreen() {
        val v = fullView ?: return
        overlayParent.removeView(v)
        fullView = null
        fullCb?.onCustomViewHidden(); fullCb = null
    }

    private fun errorPage(title: String, detail: String, url: String): String {
        val dark = shell.theme.dark
        val bg = if (dark) "#1c1c1f" else "#f5f5f7"; val fg = if (dark) "#f5f5f7" else "#1d1d1f"; val fg2 = if (dark) "#98989f" else "#6e6e73"
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        return """<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width, initial-scale=1"><style>
            body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:$bg;color:$fg;font:16px system-ui,sans-serif;text-align:center}
            main{max-width:520px;padding:24px} h1{font-size:24px;font-weight:600;margin:16px 0 8px} p{color:$fg2;line-height:1.45;word-break:break-word}
            a{display:inline-block;margin-top:18px;padding:11px 22px;border-radius:999px;background:#0a84ff;color:#fff;text-decoration:none;font-weight:600}
            svg{opacity:.45}</style></head><body><main>
            <svg width="64" height="64" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="12" r="9.5"/><path d="M2.5 12h19M12 2.5c3 3.2 3 15.8 0 19M12 2.5c-3 3.2-3 15.8 0 19"/></svg>
            <h1>${esc(title)}</h1><p>${esc(detail)}</p><a href="${esc(url)}">Try Again</a></main></body></html>"""
    }

    // ------------------------------------------------------------------ keys & back

    /** Hardware keyboard shortcuts while the browser has the focus. @return true if handled. */
    fun handleKey(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) return false
        val mod = e.isCtrlPressed || e.isMetaPressed
        when {
            mod && e.keyCode == KeyEvent.KEYCODE_L -> startEditing()
            mod && e.keyCode == KeyEvent.KEYCODE_T -> { newTab(WebUrls.START); startEditing() }
            mod && e.keyCode == KeyEvent.KEYCODE_W -> closeTab(cur)
            mod && e.keyCode == KeyEvent.KEYCODE_R -> reload()
            mod && e.keyCode == KeyEvent.KEYCODE_LEFT_BRACKET -> back()
            mod && e.keyCode == KeyEvent.KEYCODE_RIGHT_BRACKET -> forward()
            mod && e.keyCode == KeyEvent.KEYCODE_TAB -> if (tabs.isNotEmpty()) select((cur + if (e.isShiftPressed) tabs.size - 1 else 1) % tabs.size)
            mod && (e.keyCode == KeyEvent.KEYCODE_EQUALS || e.keyCode == KeyEvent.KEYCODE_PLUS) -> current?.web?.zoomIn()
            mod && e.keyCode == KeyEvent.KEYCODE_MINUS -> current?.web?.zoomOut()
            e.isAltPressed && e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> back()
            e.isAltPressed && e.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> forward()
            e.keyCode == KeyEvent.KEYCODE_ESCAPE && fullView != null -> exitFullscreen()
            else -> return false
        }
        return true
    }

    /** The Back key: leave full screen, the address field, or go back a page. */
    fun onBack(): Boolean {
        if (fullView != null) { exitFullscreen(); return true }
        if (addr.visibility == VISIBLE) { stopEditing(); return true }
        if (!focused || state != State.OPEN) return false
        val w = current?.web ?: return false
        if (w.canGoBack()) { w.goBack(); return true }
        return false
    }

    fun showKeyboard() {
        val w = current?.web ?: return
        w.requestFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(w, InputMethodManager.SHOW_IMPLICIT)
    }

    fun glassChanged() { chrome.invalidate(); grip.invalidate() }

    fun destroyAll() {
        exitFullscreen()
        saveTabs()
        for (t in tabs) destroy(t.web)
        tabs.clear()
        picker.unregister(); storagePermission.unregister()
    }

    // ------------------------------------------------------------------ menu bar

    override fun menus(): List<Pair<String, () -> List<MItem>>> = listOf(
        name to {
            listOf(
                MItem("About Web") {
                    val v = Regex("Chrome/([\\d.]+)").find(desktopUa)?.groupValues?.get(1) ?: "?"
                    shell.showToast("Web · built-in browser using Android System WebView $v")
                },
                MItem.sep(),
                MItem("Search Engine", children = listOf(
                    MItem("Google", checked = engine == "google") { setEngine("google") },
                    MItem("DuckDuckGo", checked = engine == "duckduckgo") { setEngine("duckduckgo") },
                    MItem("Bing", checked = engine == "bing") { setEngine("bing") },
                )),
                MItem("Clear History and Website Data…") { clearData() },
                MItem.sep(),
                MItem("Hide Web", "⌘H") { hide() },
                MItem("Quit Web", "⌘Q") { quit() },
            )
        },
        "File" to {
            listOf(
                MItem("New Tab", "⌘T") { activate(); newTab(WebUrls.START); startEditing() },
                MItem("Open Location…", "⌘L") { activate(); startEditing() },
                MItem.sep(),
                MItem("Close Tab", "⌘W", enabled = tabs.isNotEmpty()) { closeTab(cur) },
                MItem("Close Window", enabled = isOpen) { closeWindow() },
                MItem.sep(),
                MItem("Share…", enabled = current?.url?.startsWith("http") == true) { share() },
            )
        },
        "Edit" to {
            listOf(
                MItem("Copy Page Address", enabled = current?.url?.startsWith("http") == true) { copyLink() },
                MItem("Paste and Go") { pasteAndGo() },
            )
        },
        "View" to {
            listOf(
                MItem(if (current?.loading == true) "Stop" else "Reload Page", "⌘R") { reload() },
                MItem.sep(),
                MItem("Zoom In", "⌘+") { current?.web?.zoomIn() },
                MItem("Zoom Out", "⌘−") { current?.web?.zoomOut() },
                MItem.sep(),
                MItem("Request Desktop Website", checked = desktopSites) { setDesktopSites(!desktopSites) },
            )
        },
        "History" to {
            val items = arrayListOf(
                MItem("Back", "⌘[", enabled = current?.web?.canGoBack() == true) { back() },
                MItem("Forward", "⌘]", enabled = current?.web?.canGoForward() == true) { forward() },
                MItem("Start Page") { load(WebUrls.START) },
            )
            if (lastClosed.isNotEmpty()) items += MItem("Reopen Closed Window") { val l = lastClosed; lastClosed = emptyList(); activate(); l.forEach { newTab(it) } }
            val list = current?.web?.copyBackForwardList()
            if (list != null && list.size > 1) {
                items += MItem.sep()
                for (k in (list.size - 1) downTo max(0, list.size - 12)) {
                    val h = list.getItemAtIndex(k) ?: continue
                    if (h.url.startsWith("file:") || h.url.startsWith("data:")) continue
                    val steps = k - list.currentIndex
                    items += MItem(h.title?.takeIf { it.isNotBlank() } ?: WebUrls.display(h.url), checked = steps == 0) { current?.web?.goBackOrForward(steps) }
                }
            }
            items
        },
        "Bookmarks" to {
            FAVOURITES.map { (n, u) -> MItem(n) { activate(); load(u) } }
        },
        "Window" to {
            val items = arrayListOf(
                MItem("Minimize", "⌘M") { hide() },
                MItem(if (maximized) "Restore Size" else "Zoom") { toggleZoom() },
                MItem.sep(),
                MItem("Fill") { if (!maximized) toggleZoom() },
                MItem("Left Half") { tile("left") },
                MItem("Right Half") { tile("right") },
                MItem("Center") { tile("center") },
            )
            if (tabs.isNotEmpty()) {
                items += MItem.sep()
                for ((i, t) in tabs.withIndex()) items += MItem(t.title.ifEmpty { WebUrls.display(t.url).ifEmpty { "Start Page" } }, checked = i == cur) { select(i) }
            }
            items
        },
    )

    override fun dockMenu(): List<MItem> {
        val items = ArrayList<MItem>()
        for ((i, t) in tabs.withIndex()) items += MItem(t.title.ifEmpty { WebUrls.display(t.url).ifEmpty { "Start Page" } }, checked = i == cur && state == State.OPEN) { activate(); select(i) }
        if (tabs.isNotEmpty()) items += MItem.sep()
        items += MItem("New Tab") { activate(); newTab(WebUrls.START); startEditing() }
        return items
    }

    // ------------------------------------------------------------------ views

    /** The window: catches a touch anywhere on it to take the focus. */
    private inner class Window : FrameLayout(activity) {
        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) setFocus(true)
            return false
        }
    }

    /** Resize handle in the bottom-right corner (windowed mode). */
    private inner class Grip : View(activity) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.4f * dp; strokeCap = Paint.Cap.ROUND }
        private var sx = 0f; private var sy = 0f; private var start = RectF()
        override fun onDraw(c: Canvas) {
            p.color = 0x55808080
            val w = width.toFloat(); val h = height.toFloat()
            c.drawLine(w - 7 * dp, h - 16 * dp, w - 16 * dp, h - 7 * dp, p)
            c.drawLine(w - 7 * dp, h - 11 * dp, w - 11 * dp, h - 7 * dp, p)
        }
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; start = screenRect(); setFocus(true) }
                MotionEvent.ACTION_MOVE -> {
                    val a = area()
                    val r = RectF(start.left, start.top, (start.right + e.rawX - sx).coerceIn(start.left + 360 * dp, a.right),
                        (start.bottom + e.rawY - sy).coerceIn(start.top + 260 * dp, a.bottom))
                    normal = r; applyRect(r)
                }
            }
            return true
        }
    }

    /** Toolbar and tab strip, drawn as Liquid Glass. */
    private inner class Chrome : View(activity) {
        val pill = RectF()
        private val lights = Array(3) { RectF() }
        private val bBack = RectF(); private val bFwd = RectF(); private val bReload = RectF()
        private val bShare = RectF(); private val bNew = RectF(); private val bTabs = RectF()
        private val tabRects = ArrayList<RectF>()
        private val tabClose = ArrayList<RectF>()
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()
        private val loc = IntArray(2)
        private var pressed: Any? = null
        private var downX = 0f; private var downY = 0f; private var dragging = false
        private var lastTap = 0L
        private var winStart = RectF()

        private fun layoutParts() {
            val w = width.toFloat()
            val cy = toolbarH / 2
            val ld = 12.5f * dp
            for (i in 0..2) { val x = 16 * dp + i * (ld + 8 * dp); lights[i].set(x, cy - ld / 2, x + ld, cy + ld / 2) }
            val bs = 34f * dp
            var x = lights[2].right + 14 * dp
            bBack.set(x, cy - bs / 2, x + bs, cy + bs / 2); x += bs + 2 * dp
            bFwd.set(x, cy - bs / 2, x + bs, cy + bs / 2); x += bs + 10 * dp
            var rx = w - 10 * dp
            bTabs.set(rx - bs, cy - bs / 2, rx, cy + bs / 2); rx -= bs + 2 * dp
            bNew.set(rx - bs, cy - bs / 2, rx, cy + bs / 2); rx -= bs + 2 * dp
            bShare.set(rx - bs, cy - bs / 2, rx, cy + bs / 2); rx -= bs + 10 * dp
            val avail = max(80 * dp, rx - x)
            val pw = min(avail, 640 * dp)
            // centred in the window when there is room, like Safari
            val left = (w / 2 - pw / 2).coerceIn(x, rx - pw)
            val ph = 36f * dp
            pill.set(left, cy - ph / 2, left + pw, cy + ph / 2)
            bReload.set(pill.right - ph, pill.top, pill.right, pill.bottom)
            tabRects.clear(); tabClose.clear()
            if (tabs.size > 1) {
                val m = 10 * dp; val g = 6 * dp
                val tw = (w - 2 * m - g * (tabs.size - 1)) / tabs.size
                for (i in tabs.indices) {
                    val l = m + i * (tw + g)
                    val r = RectF(l, toolbarH, l + tw, toolbarH + stripH - 6 * dp)
                    tabRects += r
                    tabClose += RectF(r.left + 4 * dp, r.top + 3 * dp, r.left + 4 * dp + r.height() - 6 * dp, r.bottom - 3 * dp)
                }
            }
        }

        override fun onDraw(c: Canvas) {
            layoutParts()
            val g = shell.glass
            val th = shell.theme
            val w = width.toFloat(); val h = height.toFloat()
            // window material, faintly tinted by the wallpaper behind the window
            getLocationInWindow(loc)
            c.save()
            c.translate(-loc[0].toFloat(), -loc[1].toFloat())
            g.material(c, RectF(loc[0].toFloat(), loc[1].toFloat(), loc[0] + w, loc[1] + h))
            c.restore()
            p.style = Paint.Style.FILL
            p.color = th.separator()
            c.drawRect(0f, h - 0.7f * dp, w, h, p)

            // traffic lights
            val cols = intArrayOf(0xFFFF5F57.toInt(), 0xFFFEBC2E.toInt(), 0xFF28C840.toInt())
            val showGlyphs = pressed is Int && (pressed as Int) in 0..2
            for (i in 0..2) {
                val r = lights[i]
                p.style = Paint.Style.FILL
                p.color = if (focused) cols[i] else if (th.dark) 0xFF4A4A4E.toInt() else 0xFFCFCFD3.toInt()
                c.drawCircle(r.centerX(), r.centerY(), r.width() / 2, p)
                p.style = Paint.Style.STROKE; p.strokeWidth = 0.6f * dp; p.color = 0x22000000
                c.drawCircle(r.centerX(), r.centerY(), r.width() / 2, p)
                if (showGlyphs) {
                    p.color = 0x99000000.toInt(); p.strokeWidth = 1.3f * dp; p.strokeCap = Paint.Cap.ROUND
                    val s = r.width() * 0.22f; val cx = r.centerX(); val cy = r.centerY()
                    when (i) {
                        0 -> { c.drawLine(cx - s, cy - s, cx + s, cy + s, p); c.drawLine(cx - s, cy + s, cx + s, cy - s, p) }
                        1 -> c.drawLine(cx - s * 1.2f, cy, cx + s * 1.2f, cy, p)
                        else -> { c.drawLine(cx - s * 1.2f, cy, cx + s * 1.2f, cy, p); c.drawLine(cx, cy - s * 1.2f, cx, cy + s * 1.2f, p) }
                    }
                }
            }

            val fg = th.primaryText()
            val dim = th.tertiaryText()
            val t = current
            button(c, bBack, "back"); chevron(c, bBack, -1, if (t?.web?.canGoBack() == true) fg else dim)
            button(c, bFwd, "fwd"); chevron(c, bFwd, 1, if (t?.web?.canGoForward() == true) fg else dim)
            button(c, bShare, "share"); shareGlyph(c, bShare, fg)
            button(c, bNew, "new"); plusGlyph(c, bNew, fg)
            button(c, bTabs, "tabs"); tabsGlyph(c, bTabs, fg)

            // address pill
            g.capsule(c, pill, pill.height() / 2, if (pressed == "pill") 1f else 0f)
            if (addr.visibility != VISIBLE) {
                val shown = WebUrls.display(t?.url)
                val tp = g.text(14.5f, if (shown.isEmpty()) Fonts.regular else Fonts.medium, if (shown.isEmpty()) th.secondaryText() else fg)
                val label = g.fit(shown.ifEmpty { "Search or enter website name" }, tp, pill.width() - pill.height() * 2.4f)
                val lw = tp.measureText(label)
                val secure = WebUrls.isSecure(t?.url)
                val lockW = if (secure) 14 * dp else 0f
                var x = pill.centerX() - (lw + lockW) / 2
                if (secure) { lockGlyph(c, x + 5 * dp, pill.centerY(), th.secondaryText()); x += lockW }
                c.drawText(label, x, pill.centerY() + 5 * dp, tp)
                if (t?.loading == true) stopGlyph(c, bReload, th.secondaryText()) else reloadGlyph(c, bReload, th.secondaryText())
            }
            // progress along the bottom of the pill
            if (t != null && t.loading && t.progress < 100) {
                p.style = Paint.Style.FILL; p.color = th.accent
                val pw = (pill.width() - pill.height()) * (t.progress.coerceAtLeast(6) / 100f)
                c.drawRoundRect(pill.left + pill.height() / 2, pill.bottom - 2.6f * dp, pill.left + pill.height() / 2 + pw, pill.bottom - 0.6f * dp, dp, dp, p)
            }

            // tab strip
            for ((i, r) in tabRects.withIndex()) {
                val tab = tabs.getOrNull(i) ?: continue
                val active = i == cur
                if (active) g.capsule(c, r, r.height() / 2, 0.6f)
                else if (pressed == i + 100) { p.style = Paint.Style.FILL; p.color = th.fill(); c.drawRoundRect(r, r.height() / 2, r.height() / 2, p) }
                val tp = g.text(12.5f, if (active) Fonts.medium else Fonts.regular, if (active) fg else th.secondaryText())
                val title = tab.title.ifEmpty { WebUrls.display(tab.url).ifEmpty { "Start Page" } }
                val label = g.fit(title, tp, r.width() - r.height() * 2)
                c.drawText(label, r.centerX() - tp.measureText(label) / 2, r.centerY() + 4.5f * dp, tp)
                if (active || pressed == i + 200) {
                    val cr = tabClose[i]
                    p.style = Paint.Style.STROKE; p.strokeWidth = 1.3f * dp; p.strokeCap = Paint.Cap.ROUND; p.color = th.secondaryText()
                    val s = 3.6f * dp
                    c.drawLine(cr.centerX() - s, cr.centerY() - s, cr.centerX() + s, cr.centerY() + s, p)
                    c.drawLine(cr.centerX() - s, cr.centerY() + s, cr.centerX() + s, cr.centerY() - s, p)
                }
            }
        }

        private fun button(c: Canvas, r: RectF, key: String) {
            if (pressed == key) shell.glass.capsule(c, r, r.height() / 2, 1f)
        }

        private fun stroke(color: Int, w: Float = 1.8f) {
            p.style = Paint.Style.STROKE; p.strokeWidth = w * dp; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND; p.color = color
        }

        private fun chevron(c: Canvas, r: RectF, dir: Int, color: Int) {
            stroke(color, 2.1f)
            val s = 5.5f * dp; val cx = r.centerX() - dir * 1.5f * dp; val cy = r.centerY()
            path.reset(); path.moveTo(cx - dir * s * 0.1f, cy - s); path.lineTo(cx + dir * s * 0.75f, cy); path.lineTo(cx - dir * s * 0.1f, cy + s)
            c.drawPath(path, p)
        }

        private fun plusGlyph(c: Canvas, r: RectF, color: Int) {
            stroke(color, 1.9f); val s = 6.5f * dp
            c.drawLine(r.centerX() - s, r.centerY(), r.centerX() + s, r.centerY(), p)
            c.drawLine(r.centerX(), r.centerY() - s, r.centerX(), r.centerY() + s, p)
        }

        private fun tabsGlyph(c: Canvas, r: RectF, color: Int) {
            stroke(color, 1.6f); val s = 5.5f * dp; val o = 2.5f * dp
            c.drawRoundRect(r.centerX() - s + o, r.centerY() - s - o, r.centerX() + s + o, r.centerY() + s - o, 2.5f * dp, 2.5f * dp, p)
            p.style = Paint.Style.FILL; p.color = 0
            stroke(color, 1.6f)
            c.drawRoundRect(r.centerX() - s - o, r.centerY() - s + o, r.centerX() + s - o, r.centerY() + s + o, 2.5f * dp, 2.5f * dp, p)
        }

        private fun shareGlyph(c: Canvas, r: RectF, color: Int) {
            stroke(color, 1.6f)
            val cx = r.centerX(); val cy = r.centerY() + 1 * dp; val s = 6f * dp
            path.reset()
            path.moveTo(cx - s * 0.45f, cy - s * 0.35f); path.lineTo(cx - s, cy - s * 0.35f); path.lineTo(cx - s, cy + s)
            path.lineTo(cx + s, cy + s); path.lineTo(cx + s, cy - s * 0.35f); path.lineTo(cx + s * 0.45f, cy - s * 0.35f)
            c.drawPath(path, p)
            c.drawLine(cx, cy - s * 1.45f, cx, cy + s * 0.3f, p)
            path.reset(); path.moveTo(cx - s * 0.5f, cy - s * 0.95f); path.lineTo(cx, cy - s * 1.45f); path.lineTo(cx + s * 0.5f, cy - s * 0.95f)
            c.drawPath(path, p)
        }

        private fun reloadGlyph(c: Canvas, r: RectF, color: Int) {
            stroke(color, 1.6f); val rad = 5.5f * dp
            val o = RectF(r.centerX() - rad, r.centerY() - rad, r.centerX() + rad, r.centerY() + rad)
            c.drawArc(o, -60f, 300f, false, p)
            p.style = Paint.Style.FILL
            val ax = r.centerX() + rad * 0.5f; val ay = r.centerY() - rad * 0.87f
            path.reset(); path.moveTo(ax + 3.2f * dp, ay); path.lineTo(ax - 1.2f * dp, ay - 2.8f * dp); path.lineTo(ax - 0.8f * dp, ay + 2.6f * dp); path.close()
            c.drawPath(path, p)
        }

        private fun stopGlyph(c: Canvas, r: RectF, color: Int) {
            stroke(color, 1.7f); val s = 4.5f * dp
            c.drawLine(r.centerX() - s, r.centerY() - s, r.centerX() + s, r.centerY() + s, p)
            c.drawLine(r.centerX() - s, r.centerY() + s, r.centerX() + s, r.centerY() - s, p)
        }

        private fun lockGlyph(c: Canvas, x: Float, y: Float, color: Int) {
            p.style = Paint.Style.FILL; p.color = color
            c.drawRoundRect(x - 4.2f * dp, y - 1.2f * dp, x + 4.2f * dp, y + 5f * dp, 1.4f * dp, 1.4f * dp, p)
            stroke(color, 1.4f)
            c.drawArc(RectF(x - 2.8f * dp, y - 6.2f * dp, x + 2.8f * dp, y + 0.8f * dp), 180f, 180f, false, p)
            c.drawLine(x - 2.8f * dp, y - 2.7f * dp, x - 2.8f * dp, y - 0.8f * dp, p)
            c.drawLine(x + 2.8f * dp, y - 2.7f * dp, x + 2.8f * dp, y - 0.8f * dp, p)
        }

        private fun target(x: Float, y: Float): Any? {
            for (i in 0..2) { val r = RectF(lights[i]); r.inset(-5 * dp, -10 * dp); if (r.contains(x, y)) return i }
            if (bBack.contains(x, y)) return "back"
            if (bFwd.contains(x, y)) return "fwd"
            if (bShare.contains(x, y)) return "share"
            if (bNew.contains(x, y)) return "new"
            if (bTabs.contains(x, y)) return "tabs"
            if (bReload.contains(x, y)) return "reload"
            if (pill.contains(x, y)) return "pill"
            for ((i, r) in tabRects.withIndex()) {
                if (i == cur && tabClose[i].contains(x, y)) return i + 200
                if (r.contains(x, y)) return i + 100
            }
            return null
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    setFocus(true)
                    pressed = target(e.x, e.y); downX = e.rawX; downY = e.rawY; dragging = false
                    winStart = screenRect()
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pressed == null && !maximized) {
                        val dx = e.rawX - downX; val dy = e.rawY - downY
                        if (dragging || abs(dx) + abs(dy) > 8 * dp) {
                            dragging = true
                            win.translationX = dx; win.translationY = dy
                        }
                    } else if (pressed != null && target(e.x, e.y) != pressed) { pressed = null; invalidate() }
                }
                MotionEvent.ACTION_UP -> {
                    val pr = pressed
                    pressed = null
                    if (dragging) {
                        dragging = false
                        val a = area()
                        val r = RectF(winStart); r.offset(win.translationX, win.translationY)
                        r.offset(0f, max(0f, a.top - r.top))
                        win.translationX = 0f; win.translationY = 0f
                        normal = r; applyRect(targetRect())
                    } else if (pr != null && target(e.x, e.y) == pr) {
                        shell.haptic()
                        tap(pr)
                    } else if (pr == null) {
                        val now = System.currentTimeMillis()
                        if (now - lastTap < 350) toggleZoom()
                        lastTap = now
                    }
                    invalidate()
                }
                MotionEvent.ACTION_CANCEL -> { pressed = null; dragging = false; win.translationX = 0f; win.translationY = 0f; invalidate() }
            }
            return true
        }

        private fun tap(t: Any) {
            when (t) {
                0 -> closeWindow()
                1 -> hide()
                2 -> toggleZoom()
                "back" -> back()
                "fwd" -> forward()
                "reload" -> reload()
                "pill" -> startEditing()
                "share" -> share()
                "new" -> { newTab(WebUrls.START); startEditing() }
                "tabs" -> { getLocationInWindow(loc); showTabsMenu(RectF(bTabs).apply { offset(loc[0].toFloat(), loc[1].toFloat()) }) }
                is Int -> if (t >= 200) closeTab(t - 200) else if (t >= 100) select(t - 100)
            }
        }
    }

    companion object {
        val FAVOURITES = listOf(
            "Google" to "https://www.google.com", "YouTube" to "https://m.youtube.com", "Wikipedia" to "https://www.wikipedia.org",
            "Reddit" to "https://www.reddit.com", "GitHub" to "https://github.com", "Gmail" to "https://mail.google.com",
            "Maps" to "https://maps.google.com", "News" to "https://news.google.com", "Weather" to "https://weather.com",
        )
    }
}
