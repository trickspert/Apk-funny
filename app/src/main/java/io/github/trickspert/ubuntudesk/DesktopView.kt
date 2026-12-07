package io.github.trickspert.ubuntudesk

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.text.InputType
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import io.github.trickspert.ubuntudesk.ui.Backdrop
import io.github.trickspert.ubuntudesk.ui.Blur
import io.github.trickspert.ubuntudesk.ui.Clock
import io.github.trickspert.ubuntudesk.ui.Ease
import io.github.trickspert.ubuntudesk.ui.Tween
import io.github.trickspert.ubuntudesk.vnc.KeySyms
import io.github.trickspert.ubuntudesk.vnc.RfbClient
import io.github.trickspert.ubuntudesk.vnc.RfbListener
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shows the Linux framebuffer and turns Android input into X pointer and key events.
 *
 * Touch mode (default, made for phones without a mouse):
 *   tap = click where you tap · tap then drag = drag/select · long press = right click ·
 *   drag a title bar = move the window · drag elsewhere = scroll, with momentum ·
 *   two fingers: pinch = zoom, drag = pan (zoomed) or scroll, tap = right click ·
 *   three fingers: swipe up = Mission Control, tap = middle click.
 * Trackpad mode: the screen is a laptop trackpad (drag moves the pointer, tap clicks).
 * A physical mouse and keyboard always work directly.
 *
 * Also produces the blurred "what is behind the glass" images for the shell ([Backdrop]).
 */
class DesktopView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs), RfbListener {

    interface Callbacks {
        fun onConnected(width: Int, height: Int)
        fun onDisconnected(error: Throwable?)
        fun onRemoteClipboard(text: String)
        fun onStickyModifiersChanged(active: Set<Int>) {}
        /** A tap or right click landed at view coordinates (touch feedback). */
        fun onTapFeedback(x: Float, y: Float, right: Boolean) {}
        fun onThreeFingerSwipeUp() {}
        /** New blurred backdrop images, already mapped to the screen. */
        fun onBackdrop(light: Bitmap, heavy: Bitmap, toScreenLight: Matrix, toScreenHeavy: Matrix, topLuminance: Float) {}
        /** The desktop moved on screen (zoom, pan, keyboard lift) without new pixels. */
        fun onTransformChanged(toScreenLight: Matrix, toScreenHeavy: Matrix) {}
        /** Is this framebuffer point on a window title bar (touch drag moves the window)? */
        fun isTitleBar(fbX: Int, fbY: Int): Boolean = false
        /** A physical-mouse hover at view coordinates (the dock magnifies). */
        fun onMouseHover(x: Float, y: Float) {}
        /** The Linux screen changed size (it follows the window, e.g. in DeX). */
        fun onFramebufferResized(width: Int, height: Int) {}
    }

    var callbacks: Callbacks? = null
    @Volatile var client: RfbClient? = null
    /** true: touch-first (tap where you touch); false: trackpad. */
    var touchMode = true

    private val dp = resources.displayMetrics.density

    // ---- framebuffer (written by the RFB reader thread, drawn on the UI thread)
    private val fbLock = Any()
    private var fb: Bitmap? = null
    private var fbCanvas: Canvas? = null
    @Volatile private var fbW = 0
    @Volatile private var fbH = 0
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    /** Shown until the framebuffer arrives (the wallpaper). */
    var placeholder: Bitmap? = null
        set(v) { field = v; backdropDirty = true; scheduleBackdrop(0); invalidate() }

    // ---- view transform
    private var zoom = 1f
    private var offX = 0f
    private var offY = 0f
    /** The desktop slides up by this much so what you type into stays above the keyboard. */
    private val lift = Tween(0f)
    private var keyboardInset = 0
    private var focusViewY = 0f

    // ---- pointer state, in framebuffer pixels
    private var cursorX = 0f
    private var cursorY = 0f
    private var buttons = 0

    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // ---- backdrop production
    private val worker = HandlerThread("backdrop").apply { start() }
    private val workerHandler = Handler(worker.looper)
    @Volatile private var backdropDirty = true
    private var backdropScheduled = false
    private var lastBackdrop = 0L
    private var backdropBusy = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.BLACK)
    }

    // ===================================================================== RfbListener

    override fun onConnected(width: Int, height: Int, name: String) {
        allocate(width, height)
        post {
            cursorX = width / 2f; cursorY = height / 2f
            resetZoom()
            callbacks?.onConnected(width, height)
            backdropDirty = true; scheduleBackdrop(0)
        }
    }

    override fun onResize(width: Int, height: Int) {
        allocate(width, height)
        post { resetZoom(); backdropDirty = true; scheduleBackdrop(0); callbacks?.onFramebufferResized(width, height) }
    }

    private fun allocate(w: Int, h: Int) = synchronized(fbLock) {
        if (fb?.width == w && fb?.height == h) return
        fb?.recycle()
        fb = Bitmap.createBitmap(max(1, w), max(1, h), Bitmap.Config.ARGB_8888).also {
            it.eraseColor(Color.BLACK); fbCanvas = Canvas(it)
        }
        fbW = w; fbH = h
    }

    override fun onRect(x: Int, y: Int, w: Int, h: Int, pixels: IntArray, stride: Int) {
        synchronized(fbLock) {
            val b = fb ?: return
            if (x + w > b.width || y + h > b.height) return
            b.setPixels(pixels, 0, stride, x, y, w, h)
        }
    }

    override fun onCopyRect(srcX: Int, srcY: Int, x: Int, y: Int, w: Int, h: Int) {
        synchronized(fbLock) {
            val b = fb ?: return
            if (srcX + w > b.width || srcY + h > b.height || x + w > b.width || y + h > b.height) return
            val tmp = Bitmap.createBitmap(b, srcX, srcY, w, h)
            fbCanvas?.drawBitmap(tmp, x.toFloat(), y.toFloat(), null)
            tmp.recycle()
        }
    }

    override fun onUpdateEnd() {
        backdropDirty = true
        post { scheduleBackdrop(140) }
        postInvalidateOnAnimation()
    }

    override fun onClipboard(text: String) { post { callbacks?.onRemoteClipboard(text) } }

    override fun onDisconnected(error: Throwable?) { post { callbacks?.onDisconnected(error) } }

    val hasFramebuffer get() = synchronized(fbLock) { fb != null }

    /** Drops the framebuffer (session ended): the placeholder shows again. */
    fun clearFramebuffer() {
        synchronized(fbLock) { fb?.recycle(); fb = null; fbCanvas = null; fbW = 0; fbH = 0 }
        backdropDirty = true; scheduleBackdrop(0); invalidate()
    }

    // ===================================================================== transform

    private fun baseScale(): Float =
        if (fbW == 0 || fbH == 0 || width == 0 || height == 0) 1f else min(width.toFloat() / fbW, height.toFloat() / fbH)

    private fun scale() = baseScale() * zoom

    fun resetZoom() {
        zoom = 1f
        clampOffsets(center = true)
        transformChanged()
        invalidate()
    }

    val isZoomed get() = zoom > 1.01f
    val framebufferSize get() = fbW to fbH

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clampOffsets(center = zoom <= 1f)
        if (!touchMode) ensureCursorVisible()
        backdropDirty = true; scheduleBackdrop(0)
    }

    private fun clampOffsets(center: Boolean = false) {
        val s = scale()
        val cw = fbW * s; val ch = fbH * s
        offX = if (cw <= width || center && zoom <= 1f) (width - cw) / 2f else offX.coerceIn(width - cw, 0f)
        offY = if (ch <= height || center && zoom <= 1f) (height - ch) / 2f else offY.coerceIn(height - ch, 0f)
    }

    /** Keyboard height in px (0 = hidden). The desktop lifts so the last touched spot stays visible. */
    fun setKeyboardInset(px: Int) {
        keyboardInset = px
        val want = if (px <= 0) 0f else (focusViewY + 56f * dp - (height - px)).coerceIn(0f, px.toFloat())
        lift.to(want, 320, Ease.emphasized)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val animating = lift.step(Clock.now())
        if (animating) transformChanged()
        synchronized(fbLock) {
            val b = fb
            if (b == null) {
                placeholder?.let { p -> canvas.drawBitmap(p, null, placeholderRect(p), paint) }
            } else {
                val s = scale()
                paint.isFilterBitmap = abs(s - 1f) > 0.01f
                canvas.save()
                canvas.translate(offX, offY - lift.value)
                canvas.scale(s, s)
                canvas.drawBitmap(b, 0f, 0f, paint)
                canvas.restore()
            }
        }
        if (animating) postInvalidateOnAnimation()
    }

    private fun placeholderRect(p: Bitmap): RectF {
        val s = max(width.toFloat() / p.width, height.toFloat() / p.height)
        val w = p.width * s; val h = p.height * s
        return RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    private fun toFbX(vx: Float) = ((vx - offX) / scale()).coerceIn(0f, max(0, fbW - 1).toFloat())
    private fun toFbY(vy: Float) = ((vy + lift.value - offY) / scale()).coerceIn(0f, max(0, fbH - 1).toFloat())

    /** Framebuffer rect -> view rect. */
    fun fbToView(r: Rect): RectF {
        val s = scale(); val dy = offY - lift.value
        return RectF(offX + r.left * s, dy + r.top * s, offX + r.right * s, dy + r.bottom * s)
    }

    /** View point -> framebuffer pixel (for placing X windows under shell UI). */
    fun viewToFb(x: Float, y: Float) = toFbX(x).toInt() to toFbY(y).toInt()

    /** X pixels per view pixel (1 / scale), to convert shell sizes in dp into X margins. */
    val fbPerViewPx get() = 1f / max(0.01f, baseScale())

    /** A scaled copy of part of the framebuffer (window thumbnails). */
    fun cropFramebuffer(r: Rect, maxSide: Int): Bitmap? = synchronized(fbLock) {
        val b = fb ?: return null
        val x = r.left.coerceIn(0, b.width - 1); val y = r.top.coerceIn(0, b.height - 1)
        val w = min(r.width(), b.width - x); val h = min(r.height(), b.height - y)
        if (w < 4 || h < 4) return null
        val k = min(1f, maxSide.toFloat() / max(w, h))
        try {
            val m = Matrix().apply { setScale(k, k) }
            Bitmap.createBitmap(b, x, y, w, h, m, true)
        } catch (_: Exception) { null }
    }

    private fun setZoom(z: Float, focusX: Float, focusY: Float) {
        val fx = (focusX - offX) / scale(); val fy = (focusY - offY) / scale()
        zoom = z.coerceIn(1f, 5f)
        val s = scale()
        offX = focusX - fx * s; offY = focusY - fy * s
        clampOffsets()
        transformChanged()
        invalidate()
    }

    /** Follows the cursor with the viewport when zoomed in. */
    private fun ensureCursorVisible() {
        if (zoom <= 1f) return
        val s = scale(); val m = 48f
        val vx = offX + cursorX * s; val vy = offY + cursorY * s
        if (vx < m) offX += m - vx else if (vx > width - m) offX -= vx - (width - m)
        if (vy < m) offY += m - vy else if (vy > height - m) offY -= vy - (height - m)
        clampOffsets(); transformChanged(); invalidate()
    }

    // ===================================================================== backdrop for the glass

    private var smallW = 0; private var smallH = 0
    private var srcRect = RectF()
    private var heavyW = 0; private var heavyH = 0

    private fun matrices(): Pair<Matrix, Matrix> {
        // the source occupies `content` on screen; the small bitmap covers the whole source
        val content = synchronized(fbLock) {
            if (fb != null) { val s = scale(); RectF(offX, offY - lift.value, offX + fbW * s, offY - lift.value + fbH * s) }
            else placeholder?.let { placeholderRect(it) } ?: RectF(0f, 0f, width.toFloat(), height.toFloat())
        }
        val ml = Matrix().apply {
            setScale(content.width() / max(1, smallW), content.height() / max(1, smallH)); postTranslate(content.left, content.top)
        }
        val mh = Matrix().apply {
            setScale(content.width() / max(1, heavyW), content.height() / max(1, heavyH)); postTranslate(content.left, content.top)
        }
        return ml to mh
    }

    private fun transformChanged() {
        if (smallW == 0) return
        val (ml, mh) = matrices()
        callbacks?.onTransformChanged(ml, mh)
    }

    private val backdropRunnable = Runnable { backdropScheduled = false; makeBackdrop() }

    private fun scheduleBackdrop(delayMs: Long) {
        if (backdropScheduled || width == 0) return
        backdropScheduled = true
        val wait = max(delayMs, 160 - (Clock.now() - lastBackdrop))
        postDelayed(backdropRunnable, max(0L, wait))
    }

    private fun makeBackdrop() {
        if (!backdropDirty || backdropBusy || width == 0) return
        backdropDirty = false
        backdropBusy = true
        lastBackdrop = Clock.now()
        // shrink on the UI thread under the lock (cheap), blur on the worker
        val small: Bitmap? = synchronized(fbLock) {
            val src = fb ?: placeholder
            if (src == null) null else {
                val tw = (src.width / 6).coerceIn(96, 360)
                val th = max(2, (tw.toLong() * src.height / src.width).toInt())
                try { Bitmap.createScaledBitmap(src, tw, th, true) } catch (_: Exception) { null }
            }
        }
        if (small == null) { backdropBusy = false; return }
        val menuFrac = (30f * dp) / max(1, height)
        workerHandler.post {
            val (light, heavy) = Backdrop.blurLevels(small)
            val px = IntArray(light.width * max(1, (light.height * menuFrac).roundToInt().coerceAtMost(light.height)))
            val rows = px.size / light.width
            light.getPixels(px, 0, light.width, 0, 0, light.width, rows)
            val lum = Blur.luminance(px, light.width, 0, 0, light.width, rows)
            if (small !== light) small.recycle()
            post {
                smallW = light.width; smallH = light.height; heavyW = heavy.width; heavyH = heavy.height
                val (ml, mh) = matrices()
                callbacks?.onBackdrop(light, heavy, ml, mh, lum)
                backdropBusy = false
                if (backdropDirty) scheduleBackdrop(160)
            }
        }
    }

    // ===================================================================== pointer output

    private fun sendPointer() {
        client?.sendPointer(buttons, cursorX.toInt(), cursorY.toInt())
    }

    private fun click(button: Int) {
        val c = client ?: return
        c.sendPointer(buttons or button, cursorX.toInt(), cursorY.toInt())
        c.sendPointer(buttons, cursorX.toInt(), cursorY.toInt())
    }

    private fun wheel(mask: Int, times: Int = 1) {
        repeat(times.coerceAtMost(20)) { click(mask) }
    }

    fun releaseAll() {
        stopFling()
        if (buttons != 0) { buttons = 0; sendPointer() }
        releaseKeys()
    }

    // ===================================================================== mouse

    private fun isMouse(e: MotionEvent) =
        e.isFromSource(InputDevice.SOURCE_MOUSE) || e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE

    private fun maskOf(state: Int): Int {
        var m = 0
        if (state and (MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) m = m or RfbClient.BUTTON_LEFT
        if (state and MotionEvent.BUTTON_TERTIARY != 0) m = m or RfbClient.BUTTON_MIDDLE
        if (state and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) m = m or RfbClient.BUTTON_RIGHT
        return m
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon =
        // the X server draws its own cursor into the framebuffer: hide Android's over the desktop
        PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (!isMouse(e) && !e.isFromSource(InputDevice.SOURCE_TOUCHPAD)) return super.onGenericMotionEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER -> {
                cursorX = toFbX(e.x); cursorY = toFbY(e.y); sendPointer()
                callbacks?.onMouseHover(e.x, e.y)
            }
            MotionEvent.ACTION_SCROLL -> mouseWheel(e)
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                cursorX = toFbX(e.x); cursorY = toFbY(e.y)
                buttons = maskOf(e.buttonState); sendPointer()
            }
            else -> return super.onGenericMotionEvent(e)
        }
        return true
    }

    private var wheelAccV = 0f
    private var wheelAccH = 0f

    private fun mouseWheel(e: MotionEvent) {
        wheelAccV += e.getAxisValue(MotionEvent.AXIS_VSCROLL)
        wheelAccH += e.getAxisValue(MotionEvent.AXIS_HSCROLL)
        val v = wheelAccV.toInt(); val h = wheelAccH.toInt()
        if (v != 0) { wheel(if (v > 0) RfbClient.WHEEL_UP else RfbClient.WHEEL_DOWN, abs(v)); wheelAccV -= v }
        if (h != 0) { wheel(if (h > 0) RfbClient.WHEEL_RIGHT else RfbClient.WHEEL_LEFT, abs(h)); wheelAccH -= h }
    }

    private fun mouseTouch(e: MotionEvent): Boolean {
        cursorX = toFbX(e.x); cursorY = toFbY(e.y)
        focusViewY = e.y
        buttons = when (e.actionMasked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 0
            MotionEvent.ACTION_DOWN -> maskOf(e.buttonState).takeIf { it != 0 } ?: RfbClient.BUTTON_LEFT
            else -> maskOf(e.buttonState).let { if (it == 0 && e.actionMasked == MotionEvent.ACTION_MOVE) buttons else it }
        }
        sendPointer()
        return true
    }

    /** Mouse in pointer-capture mode: relative motion. */
    override fun onCapturedPointerEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL -> { mouseWheel(e); return true }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> buttons = maskOf(e.buttonState)
        }
        var dx = 0f; var dy = 0f
        for (i in 0 until e.historySize) { dx += e.getHistoricalX(i); dy += e.getHistoricalY(i) }
        dx += e.x; dy += e.y
        cursorX = (cursorX + dx).coerceIn(0f, max(0, fbW - 1).toFloat())
        cursorY = (cursorY + dy).coerceIn(0f, max(0, fbH - 1).toFloat())
        if (e.actionMasked != MotionEvent.ACTION_BUTTON_PRESS && e.actionMasked != MotionEvent.ACTION_BUTTON_RELEASE) {
            buttons = maskOf(e.buttonState)
        }
        sendPointer()
        ensureCursorVisible()
        return true
    }

    /** Mouse BACK button arrives as KEYCODE_BACK on many devices: treat as right button. */
    fun mouseBackKey(down: Boolean) {
        buttons = if (down) buttons or RfbClient.BUTTON_RIGHT else buttons and RfbClient.BUTTON_RIGHT.inv()
        sendPointer()
    }

    // ===================================================================== touch gestures

    private enum class Multi { NONE, UNDECIDED, SCROLL, PINCH, PAN }
    private enum class One { UNDECIDED, SCROLL, DRAG, POINTER }

    private var downX = 0f; private var downY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var downTime = 0L
    private var moved = false
    private var maxPointers = 0
    private var multi = Multi.NONE
    private var one = One.UNDECIDED
    private var startDist = 0f; private var startZoom = 1f
    private var lastMidX = 0f; private var lastMidY = 0f
    private var startMidX = 0f; private var startMidY = 0f
    private var scrollAccX = 0f; private var scrollAccY = 0f
    private var dragging = false
    private var lastTapUp = 0L
    private var lastTapX = 0f; private var lastTapY = 0f
    private var longPressFired = false
    private var threeStartY = 0f
    private var threeFired = false
    private var velocity: VelocityTracker? = null

    private val longPress = Runnable {
        if (!moved && maxPointers == 1 && !dragging) {
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (touchMode) { cursorX = toFbX(downX); cursorY = toFbY(downY) }
            click(RfbClient.BUTTON_RIGHT)
            callbacks?.onTapFeedback(if (touchMode) downX else viewXOfCursor(), if (touchMode) downY else viewYOfCursor(), true)
        }
    }

    private fun viewXOfCursor() = offX + cursorX * scale()
    private fun viewYOfCursor() = offY - lift.value + cursorY * scale()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (isMouse(e)) return mouseTouch(e)
        if (hasPointerCapture()) { releasePointerCapture(); return true }
        if (client == null) return true
        val now = e.eventTime
        if (velocity == null) velocity = VelocityTracker.obtain()
        velocity?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling()
                requestFocus()
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downTime = now
                moved = false; maxPointers = 1; multi = Multi.NONE; longPressFired = false; one = One.UNDECIDED
                focusViewY = e.y
                if (now - lastTapUp < 320 && hypot(e.x - lastTapX, e.y - lastTapY) < slop * 4) {
                    // tap, then touch again: press and hold the left button (drag / select / double click)
                    dragging = true; one = One.DRAG
                    if (touchMode) { cursorX = toFbX(e.x); cursorY = toFbY(e.y) }
                    buttons = buttons or RfbClient.BUTTON_LEFT; sendPointer()
                } else if (touchMode) {
                    // hover first: menus highlight, and scrolling goes to the widget under the finger
                    cursorX = toFbX(e.x); cursorY = toFbY(e.y); sendPointer()
                }
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                removeCallbacks(longPress)
                maxPointers = max(maxPointers, e.pointerCount)
                if (dragging) { dragging = false; buttons = 0; sendPointer() }
                if (e.pointerCount == 2) {
                    multi = Multi.UNDECIDED
                    startDist = dist(e); startZoom = zoom
                    startMidX = midX(e); startMidY = midY(e); lastMidX = startMidX; lastMidY = startMidY
                    scrollAccX = 0f; scrollAccY = 0f
                }
                if (e.pointerCount == 3) { threeStartY = avgY(e); threeFired = false }
            }
            MotionEvent.ACTION_MOVE -> {
                if (maxPointers >= 3 && e.pointerCount >= 3) {
                    if (!threeFired && threeStartY - avgY(e) > 70f * dp) {
                        threeFired = true
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        callbacks?.onThreeFingerSwipeUp()
                    }
                } else if (multi != Multi.NONE) {
                    if (e.pointerCount >= 2) multiMove(e)
                } else oneMove(e)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val quick = now - downTime < 350
                if (maxPointers >= 2) {
                    if (multi == Multi.UNDECIDED && quick && !threeFired) {
                        click(if (maxPointers == 2) RfbClient.BUTTON_RIGHT else RfbClient.BUTTON_MIDDLE)
                        callbacks?.onTapFeedback(viewXOfCursor(), viewYOfCursor(), true)
                    } else if (multi == Multi.SCROLL) startFling()
                } else if (!longPressFired) {
                    if (dragging) {
                        buttons = buttons and RfbClient.BUTTON_LEFT.inv(); sendPointer()
                        // a quick second tap without movement is a double click (the press above was the 2nd click)
                    } else if (!moved && quick) {
                        if (touchMode) { cursorX = toFbX(e.x); cursorY = toFbY(e.y) }
                        click(RfbClient.BUTTON_LEFT)
                        callbacks?.onTapFeedback(if (touchMode) e.x else viewXOfCursor(), if (touchMode) e.y else viewYOfCursor(), false)
                        lastTapUp = now; lastTapX = e.x; lastTapY = e.y
                    } else if (one == One.SCROLL) startFling()
                }
                dragging = false; multi = Multi.NONE; maxPointers = 0
                velocity?.recycle(); velocity = null
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (dragging || buttons != 0) { buttons = 0; sendPointer() }
                dragging = false; multi = Multi.NONE; maxPointers = 0
                velocity?.recycle(); velocity = null
            }
        }
        return true
    }

    private fun oneMove(e: MotionEvent) {
        val dx = e.x - lastX; val dy = e.y - lastY
        if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
            moved = true
            removeCallbacks(longPress)
            if (one == One.UNDECIDED) {
                one = when {
                    !touchMode -> One.POINTER
                    longPressFired -> One.POINTER
                    callbacks?.isTitleBar(toFbX(downX).toInt(), toFbY(downY).toInt()) == true -> One.DRAG
                    else -> One.SCROLL
                }
                if (one == One.DRAG && !dragging) {
                    // press where the finger went down, then drag (moving a window by its title bar)
                    cursorX = toFbX(downX); cursorY = toFbY(downY)
                    buttons = buttons or RfbClient.BUTTON_LEFT; dragging = true; sendPointer()
                }
                scrollAccX = 0f; scrollAccY = 0f
            }
        }
        if (moved) {
            when (one) {
                One.POINTER -> if (touchMode) { cursorX = toFbX(e.x); cursorY = toFbY(e.y); sendPointer() } else {
                    val speed = 1.25f / scale()
                    val accel = 1f + min(2f, hypot(dx, dy) / 25f)
                    cursorX = (cursorX + dx * speed * accel).coerceIn(0f, max(0, fbW - 1).toFloat())
                    cursorY = (cursorY + dy * speed * accel).coerceIn(0f, max(0, fbH - 1).toFloat())
                    ensureCursorVisible()
                    sendPointer()
                }
                One.DRAG -> { cursorX = toFbX(e.x); cursorY = toFbY(e.y); sendPointer() }
                One.SCROLL -> scrollBy(dx, dy)
                One.UNDECIDED -> {}
            }
        }
        lastX = e.x; lastY = e.y
    }

    private val wheelStep get() = 34f * dp

    /** Natural scrolling: fingers up = content up = wheel down. */
    private fun scrollBy(dx: Float, dy: Float) {
        val step = wheelStep
        scrollAccY += dy; scrollAccX += dx
        while (scrollAccY <= -step) { wheel(RfbClient.WHEEL_DOWN); scrollAccY += step }
        while (scrollAccY >= step) { wheel(RfbClient.WHEEL_UP); scrollAccY -= step }
        while (scrollAccX <= -step) { wheel(RfbClient.WHEEL_RIGHT); scrollAccX += step }
        while (scrollAccX >= step) { wheel(RfbClient.WHEEL_LEFT); scrollAccX -= step }
    }

    // ---- momentum after a scroll gesture

    private var flingVx = 0f; private var flingVy = 0f
    private var flingLast = 0L
    private val flingFrame = object : Runnable {
        override fun run() {
            val now = Clock.now()
            val dt = (now - flingLast).coerceIn(1, 50).toFloat()
            flingLast = now
            scrollBy(flingVx * dt / 1000f, flingVy * dt / 1000f)
            val decay = exp(-dt / 325f)
            flingVx *= decay; flingVy *= decay
            if (hypot(flingVx, flingVy) > 60f * dp) postOnAnimation(this) else stopFling()
        }
    }

    private fun startFling() {
        val vt = velocity ?: return
        vt.computeCurrentVelocity(1000, 8000f * dp)
        flingVx = vt.xVelocity; flingVy = vt.yVelocity
        if (abs(flingVx) < abs(flingVy) * 0.5f) flingVx = 0f
        if (abs(flingVy) < abs(flingVx) * 0.5f) flingVy = 0f
        if (hypot(flingVx, flingVy) < 300f * dp) return
        flingLast = Clock.now()
        postOnAnimation(flingFrame)
    }

    private fun stopFling() { removeCallbacks(flingFrame); flingVx = 0f; flingVy = 0f }

    private fun multiMove(e: MotionEvent) {
        val d = dist(e); val mx = midX(e); val my = midY(e)
        if (multi == Multi.UNDECIDED) {
            multi = when {
                abs(d - startDist) > slop * 2.5f -> Multi.PINCH
                hypot(mx - startMidX, my - startMidY) > slop -> if (touchMode && isZoomed) Multi.PAN else Multi.SCROLL
                else -> Multi.UNDECIDED
            }
        }
        when (multi) {
            Multi.PINCH -> if (startDist > 0) setZoom(startZoom * d / startDist, mx, my)
            Multi.PAN -> { offX += mx - lastMidX; offY += my - lastMidY; clampOffsets(); transformChanged(); invalidate() }
            Multi.SCROLL -> scrollBy(mx - lastMidX, my - lastMidY)
            else -> {}
        }
        lastMidX = mx; lastMidY = my
    }

    private fun dist(e: MotionEvent) = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    private fun midX(e: MotionEvent) = (e.getX(0) + e.getX(1)) / 2f
    private fun midY(e: MotionEvent) = (e.getY(0) + e.getY(1)) / 2f
    private fun avgY(e: MotionEvent): Float { var s = 0f; for (i in 0 until e.pointerCount) s += e.getY(i); return s / e.pointerCount }

    // ===================================================================== keyboard

    private val pressed = HashMap<Int, Int>() // Android keycode -> keysym sent on key down
    private val sticky = LinkedHashSet<Int>()  // modifiers armed from the keyboard's accessory row
    private var stickyInUse = false

    /** Arms (or disarms) a one-shot modifier for the next key. */
    fun toggleSticky(keysym: Int) {
        if (!sticky.remove(keysym)) sticky += keysym
        callbacks?.onStickyModifiersChanged(sticky.toSet())
    }

    val stickyModifiers: Set<Int> get() = sticky

    private fun stickyDown() {
        if (sticky.isEmpty() || stickyInUse) return
        sticky.forEach { client?.sendKey(it, true) }
        stickyInUse = true
    }

    private fun stickyUp() {
        if (!stickyInUse) return
        sticky.reversed().forEach { client?.sendKey(it, false) }
        sticky.clear(); stickyInUse = false
        callbacks?.onStickyModifiersChanged(emptySet())
    }

    /** Sends one key press and release (glass keyboard, IME text). */
    fun tapKeysym(keysym: Int) {
        val c = client ?: return
        if (KeySyms.isModifier(keysym)) { toggleSticky(keysym); return }
        stickyDown()
        c.sendKey(keysym, true); c.sendKey(keysym, false)
        stickyUp()
    }

    /** Presses [mods], taps [keysym], releases (keyboard shortcuts from the shell). */
    fun chord(mods: List<Int>, keysym: Int) {
        val c = client ?: return
        mods.forEach { c.sendKey(it, true) }
        c.sendKey(keysym, true); c.sendKey(keysym, false)
        mods.reversed().forEach { c.sendKey(it, false) }
    }

    fun typeText(text: CharSequence) {
        var i = 0
        val s = text.toString()
        while (i < s.length) {
            val cp = s.codePointAt(i)
            tapKeysym(if (cp == '\n'.code) KeySyms.RETURN else KeySyms.forCodePoint(cp))
            i += Character.charCount(cp)
        }
    }

    /** @return true if the event was consumed. */
    fun handleKey(e: KeyEvent): Boolean {
        val c = client ?: return false
        val kc = e.keyCode
        when (kc) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH -> return false
        }
        when (e.action) {
            KeyEvent.ACTION_MULTIPLE -> {
                if (kc == KeyEvent.KEYCODE_UNKNOWN) e.characters?.let { typeText(it) }
                else repeat(e.repeatCount) { handleKey(KeyEvent(KeyEvent.ACTION_DOWN, kc)); handleKey(KeyEvent(KeyEvent.ACTION_UP, kc)) }
                return true
            }
            KeyEvent.ACTION_DOWN -> {
                var sym = KeySyms.forKeyCode(kc)
                if (sym == null) {
                    // the character the key types with Shift/Caps applied; Ctrl/Alt/Meta stay held separately
                    var uc = e.getUnicodeChar(e.metaState and (KeyEvent.META_SHIFT_MASK or KeyEvent.META_CAPS_LOCK_ON))
                    if (uc == 0) uc = e.unicodeChar
                    if (uc == 0) return true
                    if (uc and android.view.KeyCharacterMap.COMBINING_ACCENT != 0) return true
                    sym = KeySyms.forCodePoint(uc)
                }
                if (KeySyms.isModifier(sym)) {
                    pressed[kc] = sym; c.sendKey(sym, true); return true
                }
                stickyDown()
                pressed[kc] = sym
                c.sendKey(sym, true)
                return true
            }
            KeyEvent.ACTION_UP -> {
                val sym = pressed.remove(kc) ?: return true
                c.sendKey(sym, false)
                if (!KeySyms.isModifier(sym)) stickyUp()
                return true
            }
        }
        return false
    }

    private fun releaseKeys() {
        val c = client
        pressed.values.forEach { c?.sendKey(it, false) }
        pressed.clear()
        if (stickyInUse) stickyUp()
    }

    // ---- Android soft keyboard (when the built-in glass keyboard is switched off)

    var acceptIme = true

    override fun onCheckIsTextEditor() = acceptIme

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!acceptIme) return null
        // TYPE_NULL: most keyboards then send plain key events, which map 1:1 to X keys
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                typeText(text); return true
            }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength) { tapKeysym(KeySyms.BACKSPACE) }
                repeat(afterLength) { tapKeysym(KeySyms.DELETE) }
                return true
            }
            override fun setComposingText(text: CharSequence, newCursorPosition: Int) = true
            override fun finishComposingText() = true
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopFling()
        worker.quitSafely()
    }
}
