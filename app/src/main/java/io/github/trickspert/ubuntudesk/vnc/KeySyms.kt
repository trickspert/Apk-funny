package io.github.trickspert.ubuntudesk.vnc

import android.view.KeyEvent

/** X11 keysyms and the Android keycode -> keysym table for non-printing keys. */
object KeySyms {
    const val BACKSPACE = 0xff08
    const val TAB = 0xff09
    const val RETURN = 0xff0d
    const val PAUSE = 0xff13
    const val SCROLL_LOCK = 0xff14
    const val SYS_REQ = 0xff15
    const val ESCAPE = 0xff1b
    const val HOME = 0xff50
    const val LEFT = 0xff51
    const val UP = 0xff52
    const val RIGHT = 0xff53
    const val DOWN = 0xff54
    const val PAGE_UP = 0xff55
    const val PAGE_DOWN = 0xff56
    const val END = 0xff57
    const val PRINT = 0xff61
    const val INSERT = 0xff63
    const val MENU = 0xff67
    const val NUM_LOCK = 0xff7f
    const val KP_ENTER = 0xff8d
    const val KP_MULTIPLY = 0xffaa
    const val KP_ADD = 0xffab
    const val KP_SEPARATOR = 0xffac
    const val KP_SUBTRACT = 0xffad
    const val KP_DECIMAL = 0xffae
    const val KP_DIVIDE = 0xffaf
    const val KP_0 = 0xffb0
    const val KP_EQUAL = 0xffbd
    const val F1 = 0xffbe
    const val SHIFT_L = 0xffe1
    const val SHIFT_R = 0xffe2
    const val CONTROL_L = 0xffe3
    const val CONTROL_R = 0xffe4
    const val CAPS_LOCK = 0xffe5
    const val ALT_L = 0xffe9
    const val ALT_R = 0xffea
    const val SUPER_L = 0xffeb
    const val SUPER_R = 0xffec
    const val DELETE = 0xffff

    private val special: Map<Int, Int> = buildMap {
        put(KeyEvent.KEYCODE_ENTER, RETURN)
        put(KeyEvent.KEYCODE_DEL, BACKSPACE)
        put(KeyEvent.KEYCODE_FORWARD_DEL, DELETE)
        put(KeyEvent.KEYCODE_TAB, TAB)
        put(KeyEvent.KEYCODE_ESCAPE, ESCAPE)
        put(KeyEvent.KEYCODE_DPAD_UP, UP)
        put(KeyEvent.KEYCODE_DPAD_DOWN, DOWN)
        put(KeyEvent.KEYCODE_DPAD_LEFT, LEFT)
        put(KeyEvent.KEYCODE_DPAD_RIGHT, RIGHT)
        put(KeyEvent.KEYCODE_MOVE_HOME, HOME)
        put(KeyEvent.KEYCODE_MOVE_END, END)
        put(KeyEvent.KEYCODE_PAGE_UP, PAGE_UP)
        put(KeyEvent.KEYCODE_PAGE_DOWN, PAGE_DOWN)
        put(KeyEvent.KEYCODE_INSERT, INSERT)
        put(KeyEvent.KEYCODE_SHIFT_LEFT, SHIFT_L)
        put(KeyEvent.KEYCODE_SHIFT_RIGHT, SHIFT_R)
        put(KeyEvent.KEYCODE_CTRL_LEFT, CONTROL_L)
        put(KeyEvent.KEYCODE_CTRL_RIGHT, CONTROL_R)
        put(KeyEvent.KEYCODE_ALT_LEFT, ALT_L)
        put(KeyEvent.KEYCODE_ALT_RIGHT, ALT_R)
        put(KeyEvent.KEYCODE_META_LEFT, SUPER_L)
        put(KeyEvent.KEYCODE_META_RIGHT, SUPER_R)
        put(KeyEvent.KEYCODE_CAPS_LOCK, CAPS_LOCK)
        put(KeyEvent.KEYCODE_NUM_LOCK, NUM_LOCK)
        put(KeyEvent.KEYCODE_SCROLL_LOCK, SCROLL_LOCK)
        put(KeyEvent.KEYCODE_SYSRQ, PRINT)
        put(KeyEvent.KEYCODE_BREAK, PAUSE)
        put(KeyEvent.KEYCODE_MENU, MENU)
        put(KeyEvent.KEYCODE_NUMPAD_ENTER, KP_ENTER)
        put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, KP_MULTIPLY)
        put(KeyEvent.KEYCODE_NUMPAD_ADD, KP_ADD)
        put(KeyEvent.KEYCODE_NUMPAD_COMMA, KP_SEPARATOR)
        put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, KP_SUBTRACT)
        put(KeyEvent.KEYCODE_NUMPAD_DOT, KP_DECIMAL)
        put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, KP_DIVIDE)
        put(KeyEvent.KEYCODE_NUMPAD_EQUALS, KP_EQUAL)
        for (i in 0..9) put(KeyEvent.KEYCODE_NUMPAD_0 + i, KP_0 + i)
        for (i in 0..11) put(KeyEvent.KEYCODE_F1 + i, F1 + i)
        put(KeyEvent.KEYCODE_SPACE, 0x20)
    }

    /** Keysym for a non-printing key, or null if the key produces a character instead. */
    fun forKeyCode(keyCode: Int): Int? = special[keyCode]

    /** Keysym for a Unicode code point (Latin-1 maps directly, the rest via the 0x01000000 range). */
    fun forCodePoint(cp: Int): Int = when {
        cp == '\n'.code || cp == '\r'.code -> RETURN
        cp == '\t'.code -> TAB
        cp == 0x08 -> BACKSPACE
        cp == 0x1b -> ESCAPE
        cp in 0x20..0x7e || cp in 0xa0..0xff -> cp
        else -> 0x01000000 or cp
    }

    fun isModifier(keysym: Int): Boolean = keysym in SHIFT_L..SUPER_R
}
