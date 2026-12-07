package io.github.trickspert.ubuntudesk

import android.view.KeyEvent
import io.github.trickspert.ubuntudesk.vnc.KeySyms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrefsAndKeysTest {
    @Test
    fun desktopFollowsTheWindow() {
        // phone, auto: scaled down for readable text, landscape kept
        assertEquals(1600 to 720, Prefs.sizeFor(2400, 1080, "auto", desk = false, tablet = false))
        // DeX / monitor: the window's own pixels, any shape
        assertEquals(1920 to 1080, Prefs.sizeFor(1920, 1080, "auto", desk = true, tablet = false))
        assertEquals(1200 to 1600, Prefs.sizeFor(1200, 1600, "auto", desk = true, tablet = false))
        assertEquals(1280 to 674, Prefs.sizeFor(1281, 675, "native", desk = false, tablet = false))
        // 4K monitor: capped at 2560 wide
        assertEquals(2560 to 1440, Prefs.sizeFor(3840, 2160, "auto", desk = true, tablet = false))
    }

    @Test
    fun autoSizeKeepsAspectAndTargetsShortSide() {
        assertEquals(1600 to 720, Prefs.autoSize(2400, 1080, tablet = false))
        assertEquals(1440 to 900, Prefs.autoSize(2560, 1600, tablet = true))
        assertEquals(1280 to 720, Prefs.autoSize(1280, 720, tablet = false))
        assertEquals(1024 to 600, Prefs.autoSize(1024, 600, tablet = false)) // never upscales
    }

    @Test
    fun keysyms() {
        assertEquals(0xff0d, KeySyms.forKeyCode(KeyEvent.KEYCODE_ENTER))
        assertEquals(0xffbe + 11, KeySyms.forKeyCode(KeyEvent.KEYCODE_F12))
        assertEquals(0xffeb, KeySyms.forKeyCode(KeyEvent.KEYCODE_META_LEFT))
        assertNull(KeySyms.forKeyCode(KeyEvent.KEYCODE_A))
        assertEquals('a'.code, KeySyms.forCodePoint('a'.code))
        assertEquals(0xe9, KeySyms.forCodePoint('é'.code))
        assertEquals(0x01000416, KeySyms.forCodePoint('Ж'.code))
        assertEquals(0xff0d, KeySyms.forCodePoint('\n'.code))
    }
}
