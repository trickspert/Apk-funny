package dev.royaladvisor.app.ui

import android.graphics.Bitmap
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.royaladvisor.app.RoyalAdvisorApp
import dev.royaladvisor.app.capture.TeachHand
import dev.royaladvisor.app.capture.TeachStore
import dev.royaladvisor.app.capture.TeachUnit
import dev.royaladvisor.core.model.CardId
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * One-tap labelling of what the live engine couldn't name by itself:
 *  - hand cards whose cost is shared by several deck cards (cost-based auto-naming was ambiguous);
 *  - enemy units found by their health bar but not yet identified.
 * Every label is learned permanently (stored on-device as templates / exemplars from your own screen).
 */
class TeachActivity : AppCompatActivity() {
    private val app get() = RoyalAdvisorApp.instance
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(scroll(column {
            title("Teach cards")
            text("Cards the advisor saw but couldn't name yet. Label each once; it remembers. Open this while the live overlay runs or right after a match.", 12f)
            list = column(0) {}
            addView(list)
        }))
        lifecycleScope.launch { TeachStore.hands.combine(TeachStore.units) { h, u -> h to u }.collect { (h, u) -> render(h, u) } }
    }

    private fun thumbView(px: IntArray, w: Int, h: Int) = ImageView(this).apply {
        setImageBitmap(Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888))
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = LinearLayout.LayoutParams(dp(72), dp(88))
    }

    private fun render(hands: List<TeachHand>, units: List<TeachUnit>) {
        list.removeAllViews()
        val deck = app.settings.activeDeckId?.let { id -> app.decks.snapshot().firstOrNull { it.id == id } }
        if (hands.isEmpty() && units.isEmpty()) list.text("Nothing to label right now.", 14f)
        if (hands.isNotEmpty()) list.text("Your hand cards", 16f, bold = true)
        for (h in hands) {
            val options = (deck?.cards ?: app.catalog.all.map { it.key })
                .filter { k -> h.costEstimate == null || app.catalog.cost(CardId(k)) == h.costEstimate }
            list.row {
                addView(thumbView(h.thumb, h.w, h.h))
                addView(column(4) {
                    text(h.costEstimate?.let { "Cost seen: $it elixir" } ?: "Cost not measured yet", 12f)
                    row { options.take(4).forEach { k -> button(app.catalog.name(CardId(k)), 1f) { TeachStore.labelHand(h, k); toast(k) } } }
                    if (options.size > 4) row { options.drop(4).take(4).forEach { k -> button(app.catalog.name(CardId(k)), 1f) { TeachStore.labelHand(h, k); toast(k) } } }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
        if (units.isNotEmpty()) list.text("Enemy units", 16f, bold = true)
        val names = app.catalog.all.filter { !it.isSpell }.map { it.name }
        val byName = app.catalog.all.associateBy { it.name.lowercase() }
        for (u in units.reversed()) {
            list.row {
                addView(thumbView(u.thumb, u.w, u.h))
                addView(column(4) {
                    val input = AutoCompleteTextView(context).apply {
                        setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, names)); threshold = 1; hint = "Which card?"
                    }
                    addView(input)
                    row {
                        button("Save", 1f) {
                            val c = byName[input.text.toString().trim().lowercase()]
                            if (c == null) toast("Pick a card from the list") else { TeachStore.labelUnit(u, c.key); toast(c.name) }
                        }
                        button("Not a unit", 1f) { TeachStore.discardUnit(u) }
                    }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, "Learned: $s", Toast.LENGTH_SHORT).show()
}
