package io.github.trickspert.ubuntudesk

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.view.Display
import android.view.KeyEvent

/**
 * Samsung DeX and other "desktop" setups (a monitor, mouse and keyboard on a phone).
 *
 * Samsung's APIs are reached by reflection, so the app builds without the Samsung SDK and every
 * call is a no-op on other phones. The names (Configuration.semDesktopModeEnabled,
 * SemWindowManager.requestMetaKeyEvent / requestSystemKeyEvent) are the ones other Linux-on-Android
 * apps use for DeX. They are not verified on a device from this project.
 */
object Dex {
    /** Samsung DeX is on (on a monitor or on the phone's own screen). */
    fun isDexMode(ctx: Context): Boolean = try {
        val c = ctx.resources.configuration
        val cls = c.javaClass
        val on = cls.getField("SEM_DESKTOP_MODE_ENABLED").getInt(null)
        cls.getField("semDesktopModeEnabled").getInt(c) == on
    } catch (_: Throwable) { false }

    /** Shown on a display other than the phone's own (DeX on a monitor, a cast or desktop-mode display). */
    fun onExternalDisplay(activity: Activity): Boolean = try {
        val id = if (Build.VERSION.SDK_INT >= 30) activity.display?.displayId else {
            @Suppress("DEPRECATION") activity.windowManager.defaultDisplay.displayId
        }
        id != null && id != Display.DEFAULT_DISPLAY
    } catch (_: Throwable) { false }

    /** Treat the screen like a desktop monitor: sharp 1:1 pixels, any window shape, no forced landscape. */
    fun isDesk(activity: Activity): Boolean =
        isDexMode(activity) || onExternalDisplay(activity) ||
            (Build.VERSION.SDK_INT >= 24 && activity.isInMultiWindowMode && hasMouseAndKeyboard(activity))

    fun hasHardwareKeyboard(ctx: Context): Boolean {
        val c = ctx.resources.configuration
        return c.keyboard == Configuration.KEYBOARD_QWERTY && c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    }

    private fun hasMouseAndKeyboard(ctx: Context): Boolean =
        hasHardwareKeyboard(ctx) && ctx.resources.configuration.navigation != Configuration.NAVIGATION_NONAV

    /** Landscape on a phone; any orientation and free resizing in DeX or on a monitor. */
    fun applyOrientation(activity: Activity) {
        val want = if (isDesk(activity)) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                   else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (activity.requestedOrientation != want) activity.requestedOrientation = want
    }

    /**
     * Asks DeX to deliver the Meta (Windows) key and system shortcuts such as Alt+Tab to the app
     * instead of opening the DeX start menu or switcher, so they reach the Linux desktop.
     * Returns whether Samsung's API was found.
     */
    fun captureSystemKeys(activity: Activity, capture: Boolean): Boolean = try {
        val cls = Class.forName("com.samsung.android.view.SemWindowManager")
        val wm = cls.getMethod("getInstance").invoke(null)
        val cn = ComponentName(activity, activity.javaClass)
        cls.getDeclaredMethod("requestMetaKeyEvent", ComponentName::class.java, Boolean::class.javaPrimitiveType)
            .invoke(wm, cn, capture)
        try {
            val sys = cls.getDeclaredMethod("requestSystemKeyEvent", Int::class.javaPrimitiveType,
                ComponentName::class.java, Boolean::class.javaPrimitiveType)
            for (key in intArrayOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_SPACE,
                    KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT)) {
                sys.invoke(wm, key, cn, capture)
            }
        } catch (_: Throwable) {}
        true
    } catch (_: Throwable) { false }
}
