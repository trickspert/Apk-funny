package io.github.trickspert.ubuntudesk.shell

import android.graphics.Bitmap
import android.graphics.RectF

/**
 * An app drawn by Android itself (the Web browser) that lives in the shell next to the Linux
 * windows: it has a dock icon, owns the menu bar while focused and shows up in Apps and Spotlight.
 */
interface NativeApp {
    /** Dock / Apps id, e.g. "@web". */
    val id: String
    val name: String
    val icon: Bitmap?
    /** A window exists (it may be minimized). */
    val isOpen: Boolean
    /** It has the focus: the menu bar shows its menus. */
    val focused: Boolean
    /** Open, restore or bring to front, and focus. */
    fun activate()
    /** Something in Linux was brought forward: get out of its way. */
    fun yieldToLinux()
    fun hide()
    fun quit()
    fun openUrl(url: String)
    /** Menu bar titles after the system menu: the first one is the bold app menu. */
    fun menus(): List<Pair<String, () -> List<MItem>>>
    /** Extra rows for its dock icon's menu (window list, new tab...). */
    fun dockMenu(): List<MItem>
    /** Screen rect of its window for Mission Control, null when hidden. */
    fun windowRect(): RectF?
}
