package dev.royaladvisor.app.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.royaladvisor.app.RoyalAdvisorApp
import dev.royaladvisor.core.catalog.RaJson
import dev.royaladvisor.core.deck.Deck
import dev.royaladvisor.core.deck.DeckContext
import dev.royaladvisor.core.model.CardId
import kotlinx.coroutines.launch
import java.util.UUID

class DeckListActivity : AppCompatActivity() {
    private val app get() = RoyalAdvisorApp.instance
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(scroll(column {
            title("Decks")
            text("Auto-detect picks the saved deck that contains all visible hand cards. 'Use' forces one deck.", 12f)
            button("+ New deck") { startActivity(Intent(this@DeckListActivity, DeckEditActivity::class.java)) }
            list = column(0) {}
            addView(list)
        }))
        lifecycleScope.launch { app.decks.decks.collect { render(it) } }
    }

    private fun render(decks: List<Deck>) {
        list.removeAllViews()
        val active = app.settings.activeDeckId
        for (d in decks) {
            list.text("${if (d.id == active) "★ " else ""}${d.name}  ·  avg %.2f".format(d.avgElixir(app.catalog)), 16f, bold = true)
            list.text(d.cards.joinToString(", ") { app.catalog.name(CardId(it)) }, 12f)
            list.row {
                button("Edit", 1f) { startActivity(Intent(this@DeckListActivity, DeckEditActivity::class.java).putExtra(DeckEditActivity.EXTRA_ID, d.id)) }
                button(if (d.id == active) "Auto" else "Use", 1f) {
                    app.settings.activeDeckId = if (d.id == active) null else d.id; render(app.decks.snapshot())
                }
                button("Delete", 1f) {
                    AlertDialog.Builder(this@DeckListActivity).setMessage("Delete ${d.name}?")
                        .setPositiveButton("Delete") { _, _ -> lifecycleScope.launch { app.decks.delete(d) } }
                        .setNegativeButton("Cancel", null).show()
                }
            }
        }
    }
}

/** Edit name, 8 cards, notes, win condition; counters/heatmap/weights as JSON (advanced). */
class DeckEditActivity : AppCompatActivity() {
    private val app get() = RoyalAdvisorApp.instance

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID)
        lifecycleScope.launch {
            val existing = id?.let { app.decks.get(it) }
            build(existing ?: Deck(UUID.randomUUID().toString(), "New deck", emptyList()))
        }
    }

    private fun build(deck: Deck) {
        val names = app.catalog.all.map { it.name }
        val byName = app.catalog.all.associateBy { it.name.lowercase() }
        lateinit var nameE: EditText
        lateinit var notesE: EditText
        lateinit var winE: AutoCompleteTextView
        lateinit var ctxE: EditText
        lateinit var levelsE: EditText
        val cardEs = ArrayList<AutoCompleteTextView>()
        setContentView(scroll(column {
            title("Edit deck")
            text("Name")
            nameE = EditText(context).apply { setText(deck.name) }.also { addView(it) }
            text("Cards (8)")
            for (i in 0 until 8) {
                cardEs += AutoCompleteTextView(context).apply {
                    setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, names))
                    threshold = 1
                    hint = "Card ${i + 1}"
                    setText(deck.cards.getOrNull(i)?.let { app.catalog.name(CardId(it)) } ?: "")
                }.also { addView(it) }
            }
            text("Win condition card")
            winE = AutoCompleteTextView(context).apply {
                setAdapter(ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, names)); threshold = 1
                setText(deck.context.winCondition?.card?.let { app.catalog.name(CardId(it)) } ?: "")
            }.also { addView(it) }
            text("Card levels (optional), e.g. hog_rider=14, cannon=13")
            levelsE = EditText(context).apply { setText(deck.levels.entries.joinToString(", ") { "${it.key}=${it.value}" }) }.also { addView(it) }
            text("Notes")
            notesE = EditText(context).apply { setText(deck.notes); minLines = 2 }.also { addView(it) }
            text("Counters are generated automatically for every enemy card. Advanced: override them here (JSON).", 13f, bold = true)
            text("counters: enemy card → [{card, tile{x,y}, lane, elixirThreshold, reason, priority}]. " +
                "Tiles: x 0–17 left→right, y 0 = your back row. lane: MIRROR_TO_THREAT | ON_THREAT | IN_FRONT | FIXED.", 11f)
            ctxE = EditText(context).apply {
                setText(RaJson.encodeToString(DeckContext.serializer(), deck.context))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                minLines = 6; textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE
            }.also { addView(it) }
            button("Save") {
                val cards = cardEs.map { e -> byName[e.text.toString().trim().lowercase()]?.key ?: e.text.toString().trim() }.filter { it.isNotEmpty() }
                val parsedCtx = runCatching { RaJson.decodeFromString(DeckContext.serializer(), ctxE.text.toString()) }
                if (parsedCtx.isFailure) { toast("Context JSON invalid: ${parsedCtx.exceptionOrNull()?.message}"); return@button }
                var c = parsedCtx.getOrThrow()
                val win = byName[winE.text.toString().trim().lowercase()]?.key
                if (win != null) c = c.copy(winCondition = (c.winCondition ?: dev.royaladvisor.core.deck.WinCondition("custom", win)).copy(card = win))
                val levels = levelsE.text.toString().split(",").mapNotNull { part ->
                    val kv = part.split("=").map { it.trim() }
                    if (kv.size != 2) null else {
                        val key = byName[kv[0].lowercase()]?.key ?: kv[0]
                        kv[1].toIntOrNull()?.takeIf { it in 1..16 }?.let { key to it }
                    }
                }.toMap()
                val d = deck.copy(name = nameE.text.toString().trim().ifEmpty { "Deck" }, cards = cards, notes = notesE.text.toString(), context = c, levels = levels)
                val errors = d.validate(app.catalog)
                if (errors.isNotEmpty()) { toast(errors.joinToString("\n")); return@button }
                lifecycleScope.launch { app.decks.save(d); toast("Saved (avg %.2f)".format(d.avgElixir(app.catalog))); finish() }
            }
        }))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object { const val EXTRA_ID = "id" }
}
