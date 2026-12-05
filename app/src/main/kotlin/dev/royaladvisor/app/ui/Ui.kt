package dev.royaladvisor.app.ui

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Tiny programmatic-layout helpers: keeps every screen in one Kotlin file, no XML layouts. */
fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.column(pad: Int = 16, block: LinearLayout.() -> Unit): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        block()
    }

fun Context.scroll(child: View) = ScrollView(this).apply { isFillViewport = true; addView(child) }

fun LinearLayout.row(block: LinearLayout.() -> Unit): LinearLayout {
    val r = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; block() }
    addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    return r
}

fun LinearLayout.title(s: String) = text(s, 22f, bold = true)

fun LinearLayout.text(s: String, size: Float = 15f, bold: Boolean = false): TextView {
    val t = TextView(context).apply {
        text = s; textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, context.dp(4), 0, context.dp(4))
    }
    addView(t)
    return t
}

fun LinearLayout.button(s: String, weight: Float = 0f, onClick: () -> Unit): Button {
    val b = Button(context).apply { text = s; isAllCaps = false; setOnClickListener { onClick() } }
    if (weight > 0f) addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight))
    else addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    return b
}
