package io.github.trickspert.ubuntudesk

import io.github.trickspert.ubuntudesk.shell.AgentProtocol
import io.github.trickspert.ubuntudesk.shell.AppEntry
import io.github.trickspert.ubuntudesk.shell.Calc
import io.github.trickspert.ubuntudesk.shell.KbKey
import io.github.trickspert.ubuntudesk.shell.KbLayout
import io.github.trickspert.ubuntudesk.shell.Search
import io.github.trickspert.ubuntudesk.ui.Blur
import io.github.trickspert.ubuntudesk.vnc.KeySyms
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellLogicTest {
    private fun app(id: String, name: String, generic: String = "", cat: String = "", kw: List<String> = emptyList()) =
        AppEntry(id, name, generic, cat, kw, null)

    private val apps = listOf(
        app("firefox.desktop", "Firefox Web Browser", "Web Browser", "Network;WebBrowser;", listOf("internet", "www")),
        app("xfce4-terminal.desktop", "Terminal", "Terminal Emulator", "System;TerminalEmulator;", listOf("shell", "command")),
        app("thunar.desktop", "Thunar File Manager", "File Manager", "System;FileManager;"),
        app("org.xfce.mousepad.desktop", "Mousepad", "Text Editor", "Utility;TextEditor;", listOf("notepad")),
        app("xfce4-taskmanager.desktop", "Task Manager", "", "System;Monitor;"),
    )

    @Test fun searchRanksPrefixFirst() {
        assertEquals("xfce4-terminal.desktop", Search.rankApps(apps, "ter").first().id)
        assertEquals("firefox.desktop", Search.rankApps(apps, "web").first().id)
        assertEquals("firefox.desktop", Search.rankApps(apps, "internet").first().id)
        assertEquals("org.xfce.mousepad.desktop", Search.rankApps(apps, "notepad").first().id)
        assertEquals("xfce4-taskmanager.desktop", Search.rankApps(apps, "tm").first().id) // initials
        assertTrue(Search.rankApps(apps, "zzzz").isEmpty())
        assertEquals(0, Search.score("Terminal", emptyList(), "   "))
    }

    @Test fun calculator() {
        assertEquals(4.0, Calc.eval("2+2")!!, 1e-9)
        assertEquals(14.0, Calc.eval("2 + 3 * 4")!!, 1e-9)
        assertEquals(20.0, Calc.eval("(2+3)*4")!!, 1e-9)
        assertEquals(1024.0, Calc.eval("2^10")!!, 1e-9)
        assertEquals(512.0, Calc.eval("2^3^2")!!, 1e-9)       // right-associative
        assertEquals(-6.0, Calc.eval("-2*3")!!, 1e-9)
        assertEquals(3.0, Calc.eval("sqrt(9)")!!, 1e-9)
        assertEquals(0.25, Calc.eval("1/4")!!, 1e-9)
        assertEquals(15.0, Calc.eval("150*10%")!!, 1e-9)      // percent
        assertEquals(1.0, Calc.eval("7%3")!!, 1e-9)           // modulo
        assertEquals(3.5, Calc.eval("1,5+2")!!, 1e-9)         // decimal comma
        assertEquals(6.0, Calc.eval("2*3=")!!, 1e-9)
        assertNull(Calc.eval("hello"))
        assertNull(Calc.eval("42"))                            // a bare number is not a sum
        assertNull(Calc.eval("2+"))
        assertNull(Calc.eval("1/0"))                           // infinite
        assertNull(Calc.eval("firefox"))
        assertEquals("1,234,567", Calc.format(1234567.0))
        assertEquals("0.5", Calc.format(0.5))
        assertEquals("0.3333333333", Calc.format(1 / 3.0))
        assertEquals("-2", Calc.format(-2.0))
    }

    @Test fun keyboardRowsFillTheWidth() {
        for ((pi, page) in KbLayout.pages.withIndex()) {
            assertEquals(4, page.size)
            for ((ri, row) in page.withIndex()) {
                assertEquals("page $pi row $ri", 10.0, row.sumOf { it.weight.toDouble() }, 0.01)
            }
            assertTrue(page[2].any { it.kind == KbKey.Kind.BACK })
            assertTrue(page[3].any { it.kind == KbKey.Kind.SPACE } && page[3].any { it.kind == KbKey.Kind.RETURN })
        }
        val letters = KbLayout.pages[0].flatten().filter { it.kind == KbKey.Kind.CHAR }.map { it.text }.joinToString("")
        for (c in 'a'..'z') assertTrue("missing $c", letters.contains(c))
        val mods = KbLayout.accessory.filter { it.kind == KbKey.Kind.MOD }.map { it.sym }
        assertEquals(listOf(KeySyms.CONTROL_L, KeySyms.ALT_L, KeySyms.SUPER_L), mods)
        assertTrue(KbLayout.accessory.any { it.sym == KeySyms.ESCAPE } && KbLayout.accessory.any { it.sym == KeySyms.TAB })
        assertEquals("Q", KbLayout.shifted("q", true))
        assertEquals("q", KbLayout.shifted("q", false))
        // every character key maps to an X keysym
        for (k in KbLayout.pages.flatten().flatten().filter { it.kind == KbKey.Kind.CHAR }) {
            assertTrue(k.text, KeySyms.forCodePoint(k.text.codePointAt(0)) != 0)
        }
    }

    @Test fun agentWindowsAndMenus() {
        val w = JSONObject("""{"ev":"windows","active":42,"app_name":"Mousepad","list":[
            {"xid":42,"title":"Untitled","app":"org.xfce.mousepad.desktop","cls":"Mousepad","x":0,"y":24,"w":1280,"h":626,
             "cx":0,"cy":52,"cw":1280,"ch":598,"min":false,"max":true,"active":true,"z":3}]}""")
        val list = AgentProtocol.windows(w)
        assertEquals(1, list.size)
        val e = list[0]
        assertEquals(42L, e.xid); assertTrue(e.maximized && e.active)
        // (frame/titleBar are android.graphics.Rect, a field-less stub in JVM tests: not checked here)
        assertEquals("org.xfce.mousepad.desktop", e.app); assertEquals("Untitled", e.title); assertEquals(3, e.z)

        val m = AgentProtocol.menu(JSONArray("""[{"id":1,"label":"_File","submenu":true,"children":[
            {"id":2,"label":"New","shortcut":"Ctrl+N"},{"id":3,"type":"separator"},
            {"id":4,"label":"Word Wrap","toggle":"checkmark","state":1,"enabled":false}]}]"""))
        assertEquals("_File", m[0].label); assertTrue(m[0].submenu)
        val kids = m[0].children
        assertEquals(3, kids.size)
        assertEquals("Ctrl+N", kids[0].shortcut); assertTrue(kids[1].separator)
        assertEquals("checkmark", kids[2].toggle); assertEquals(1, kids[2].state); assertTrue(!kids[2].enabled)

        val n = AgentProtocol.notice(JSONObject("""{"nid":7,"app":"Firefox","summary":"Download complete","body":"file.zip",
            "actions":[["default","Open"],["show","Show in Folder"]],"timeout":-1,"urgency":1}""")) { null }
        assertEquals(7L, n.nid); assertEquals(2, n.actions.size); assertEquals("show" to "Show in Folder", n.actions[1])
    }

    @Test fun blurKeepsFlatImageAndMeasuresLuminance() {
        val w = 16; val h = 8
        val px = IntArray(w * h) { 0xFF808080.toInt() }
        Blur.boxBlur3(px, w, h, 2)
        assertTrue(px.all { it == 0xFF808080.toInt() })
        val white = IntArray(w * h) { -1 }
        assertEquals(1f, Blur.luminance(white, w, 0, 0, w, h), 0.02f)
        val black = IntArray(w * h) { 0xFF000000.toInt() }
        assertEquals(0f, Blur.luminance(black, w, 0, 0, w, h), 0.02f)
    }
}
