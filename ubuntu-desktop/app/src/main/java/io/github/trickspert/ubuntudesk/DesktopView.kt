package io.github.trickspert.ubuntudesk

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.InputType
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import io.github.trickspert.ubuntudesk.vnc.KeySyms
import io.github.trickspert.ubuntudesk.vnc.RfbClient
import io.github.trickspert.ubuntudesk.vnc.RfbListener
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Shows the remote framebuffer and turns Android input into RFB pointer/key events.
 *  - Physical mouse: absolute position, all buttons, wheel; optional pointer capture (relative).
 *  - Touch, trackpad mode: drag moves the cursor, tap = click, double-tap-hold = drag,
 *    two-finger tap = right click, three-finger tap = middle click, two-finger drag = scroll,
 *    long press = right click, pinch = zoom.
 *  - Touch, direct mode: the cursor jumps to the finger; drag = left drag; otherwise as above.
 *  - Keyboard: hardware keys map to X keysyms; the soft keyboard works through an InputConnection.
 */
class DesktopView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs), RfbListener {

    interface Callbacks {
        fun onConnected(width: Int, height: Int)
        fun onDisconnected(error: Throwable?)
        fun onRemoteClipboard(text: String)
        fun onStickyModifiersChanged(active: Set<Int>)
    }

    var callbacks: Callbacks? = null
    @Volatile var client: RfbClient? = null
    var trackpadMode = true

    // ---- framebuffer (written by the RFB reader thread, drawn on the UI thread)
    private val fbLock = Any()
    private var fb: Bitmap? = null
    private var fbCanvas: Canvas? = null
    private var fbW = 0
    private var fbH = 0
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    // ---- view transform
    private var zoom = 1f
    private var offX = 0f
    private var offY = 0f

    // ---- pointer state, in framebuffer pixels
    private var cursorX = 0f
    private var cursorY = 0f
    private var buttons = 0

    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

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
        }
    }

    override fun onResize(width: Int, height: Int) {
        allocate(width, height)
        post { resetZoom() }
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

    override fun onUpdateEnd() = postInvalidateOnAnimation()

    override fun onClipboard(text: String) { post { callbacks?.onRemoteClipboard(text) } }

    override fun onDisconnected(error: Throwable?) { post { callbacks?.onDisconnected(error) } }

    // ===================================================================== drawing

    private fun baseScale(): Float =
        if (fbW == 0 || fbH == 0 || width == 0 || height == 0) 1f else min(width.toFloat() / fbW, height.toFloat() / fbH)

    private fun scale() = baseScale() * zoom

    fun resetZoom() {
        zoom = 1f
        clampOffsets(center = true)
        invalidate()
    }

    val isZoomed get() = zoom > 1.01f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clampOffsets(center = zoom <= 1f)
        if (trackpadMode) ensureCursorVisible()
    }

    private fun clampOffsets(center: Boolean = false) {
        val s = scale()
        val cw = fbW * s; val ch = fbH * s
        offX = if (cw <= width || center && zoom <= 1f) (width - cw) / 2f else offX.coerceIn(width - cw, 0f)
        offY = if (ch <= height || center && zoom <= 1f) (height - ch) / 2f else offY.coerceIn(height - ch, 0f)
    }

    override fun onDraw(canvas: Canvas) {
        synchronized(fbLock) {
            val b = fb ?: return
            val s = scale()
            paint.isFilterBitmap = abs(s - 1f) > 0.01f
            canvas.save()
            canvas.translate(offX, offY)
            canvas.scale(s, s)
            canvas.drawBitmap(b, 0f, 0f, paint)
            canvas.restore()
        }
    }

    private fun toFbX(vx: Float) = ((vx - offX) / scale()).coerceIn(0f, max(0, fbW - 1).toFloat())
    private fun toFbY(vy: Float) = ((vy - offY) / scale()).coerceIn(0f, max(0, fbH - 1).toFloat())

    private fun setZoom(z: Float, focusX: Float, focusY: Float) {
        val fx = (focusX - offX) / scale(); val fy = (focusY - offY) / scale()
        zoom = z.coerceIn(1f, 5f)
        val s = scale()
        offX = focusX - fx * s; offY = focusY - fy * s
        clampOffsets()
        invalidate()
    }

    /** Follows the cursor with the viewport when zoomed in. */
    private fun ensureCursorVisible() {
        if (zoom <= 1f) return
        val s = scale(); val m = 48f
        val vx = offX + cursorX * s; val vy = offY + cursorY * s
        if (vx < m) offX += m - vx else if (vx > width - m) offX -= vx - (width - m)
        if (vy < m) offY += m - vy else if (vy > height - m) offY -= vy - (height - m)
        clampOffsets(); invalidate()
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
        // the server draws the cursor into the framebuffer: hide Android's
        PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (!isMouse(e) && !e.isFromSource(InputDevice.SOURCE_TOUCHPAD)) return super.onGenericMotionEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_ENTER -> {
                cursorX = toFbX(e.x); cursorY = toFbY(e.y); sendPointer()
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

    private var downX = 0f; private var downY = 0f
    private var lastX = 0f; private var lastY = 0f
    private var downTime = 0L
    private var moved = false
    private var maxPointers = 0
    private var multi = Multi.NONE
    private var startDist = 0f; private var startZoom = 1f
    private var lastMidX = 0f; private var lastMidY = 0f
    private var startMidX = 0f; private var startMidY = 0f
    private var scrollAccX = 0f; private var scrollAccY = 0f
    private var dragging = false
    private var lastTapUp = 0L
    private var lastTapX = 0f; private var lastTapY = 0f
    private var longPressFired = false

    private val longPress = Runnable {
        if (!moved && maxPointers == 1 && !dragging) {
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (!trackpadMode) { cursorX = toFbX(downX); cursorY = toFbY(downY) }
            click(RfbClient.BUTTON_RIGHT)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (isMouse(e)) return mouseTouch(e)
        if (hasPointerCapture()) { releasePointerCapture(); return true }
        if (client == null) return true
        val now = e.eventTime
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; downTime = now
                moved = false; maxPointers = 1; multi = Multi.NONE; longPressFired = false
                if (trackpadMode && now - lastTapUp < 300 && hypot(e.x - lastTapX, e.y - lastTapY) < slop * 4) {
                    // tap, then touch again: press and hold the left button (drag / double click)
                    dragging = true
                    buttons = buttons or RfbClient.BUTTON_LEFT; sendPointer()
                } else if (!trackpadMode) {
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
            }
            MotionEvent.ACTION_MOVE -> {
                if (multi != Multi.NONE) {
                    if (e.pointerCount >= 2) multiMove(e)
                } else {
                    val dx = e.x - lastX; val dy = e.y - lastY
                    if (!moved && hypot(e.x - downX, e.y - downY) > slop) {
                        moved = true
                        removeCallbacks(longPress)
                        if (!trackpadMode && !longPressFired) {
                            // direct mode: press where the finger went down, then drag
                            cursorX = toFbX(downX); cursorY = toFbY(downY)
                            buttons = buttons or RfbClient.BUTTON_LEFT; dragging = true; sendPointer()
                        }
                    }
                    if (moved) {
                        if (trackpadMode) {
                            val speed = 1.25f / scale()
                            val accel = 1f + min(2f, hypot(dx, dy) / 25f)
                            cursorX = (cursorX + dx * speed * accel).coerceIn(0f, max(0, fbW - 1).toFloat())
                            cursorY = (cursorY + dy * speed * accel).coerceIn(0f, max(0, fbH - 1).toFloat())
                            ensureCursorVisible()
                        } else {
                            cursorX = toFbX(e.x); cursorY = toFbY(e.y)
                        }
                        sendPointer()
                    }
                    lastX = e.x; lastY = e.y
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val quick = now - downTime < 350
                if (maxPointers >= 2) {
                    if (multi == Multi.UNDECIDED && quick) click(if (maxPointers == 2) RfbClient.BUTTON_RIGHT else RfbClient.BUTTON_MIDDLE)
                } else if (!longPressFired) {
                    if (dragging) {
                        buttons = buttons and RfbClient.BUTTON_LEFT.inv(); sendPointer()
                    } else if (!moved && quick) {
                        if (!trackpadMode) { cursorX = toFbX(e.x); cursorY = toFbY(e.y) }
                        click(RfbClient.BUTTON_LEFT)
                        lastTapUp = now; lastTapX = e.x; lastTapY = e.y
                    }
                }
                dragging = false; multi = Multi.NONE; maxPointers = 0
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (dragging || buttons != 0) { buttons = 0; sendPointer() }
                dragging = false; multi = Multi.NONE; maxPointers = 0
            }
        }
        return true
    }

    private fun multiMove(e: MotionEvent) {
        val d = dist(e); val mx = midX(e); val my = midY(e)
        if (multi == Multi.UNDECIDED) {
            multi = when {
                abs(d - startDist) > slop * 2.5f -> Multi.PINCH
                hypot(mx - startMidX, my - startMidY) > slop -> if (!trackpadMode && isZoomed) Multi.PAN else Multi.SCROLL
                else -> Multi.UNDECIDED
            }
        }
        when (multi) {
            Multi.PINCH -> if (startDist > 0) setZoom(startZoom * d / startDist, mx, my)
            Multi.PAN -> { offX += mx - lastMidX; offY += my - lastMidY; clampOffsets(); invalidate() }
            Multi.SCROLL -> {
                val step = 28f * resources.displayMetrics.density / 2.5f + 12f
                scrollAccY += my - lastMidY; scrollAccX += mx - lastMidX
                // natural scrolling: fingers up = content up = wheel down
                while (scrollAccY <= -step) { wheel(RfbClient.WHEEL_DOWN); scrollAccY += step }
                while (scrollAccY >= step) { wheel(RfbClient.WHEEL_UP); scrollAccY -= step }
                while (scrollAccX <= -step) { wheel(RfbClient.WHEEL_RIGHT); scrollAccX += step }
                while (scrollAccX >= step) { wheel(RfbClient.WHEEL_LEFT); scrollAccX -= step }
            }
            else -> {}
        }
        lastMidX = mx; lastMidY = my
    }

    private fun dist(e: MotionEvent) = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    private fun midX(e: MotionEvent) = (e.getX(0) + e.getX(1)) / 2f
    private fun midY(e: MotionEvent) = (e.getY(0) + e.getY(1)) / 2f

    // ===================================================================== keyboard

    private val pressed = HashMap<Int, Int>() // Android keycode -> keysym sent on key down
    private val sticky = LinkedHashSet<Int>()  // modifiers armed from the extra-keys bar
    private var stickyInUse = false

    /** Arms (or disarms) a one-shot modifier for the next key. */
    fun toggleSticky(keysym: Int) {
        if (!sticky.remove(keysym)) sticky += keysym
        callbacks?.onStickyModifiersChanged(sticky.toSet())
    }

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

    /** Sends one key press and release (extra-keys bar, IME text). */
    fun tapKeysym(keysym: Int) {
        val c = client ?: return
        if (KeySyms.isModifier(keysym)) { toggleSticky(keysym); return }
        stickyDown()
        c.sendKey(keysym, true); c.sendKey(keysym, false)
        stickyUp()
    }

    fun typeText(text: CharSequence) {
        var i = 0
        val s = text.toString()
        while (i < s.length) {
            val cp = s.codePointAt(i)
            tapKeysym(KeySyms.forCodePoint(cp))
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

    // ---- soft keyboard

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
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
}
