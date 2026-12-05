package dev.royaladvisor.core.deck

import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.catalog.RaJson
import dev.royaladvisor.core.catalog.resourceText
import dev.royaladvisor.core.model.Archetype
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.model.Tile
import kotlinx.serialization.Serializable

/** How a rule's tile is placed relative to the threat. */
@Serializable
enum class Lane {
    /** Tile is written for the LEFT lane; mirrored when the threat is in the right lane. */
    MIRROR_TO_THREAT,
    /** Exactly on the threat (spells). */
    ON_THREAT,
    /** One tile in front of the threat, towards my towers. */
    IN_FRONT,
    /** Exactly the given tile. */
    FIXED,
}

@Serializable
data class CounterRule(
    val card: String,
    val tile: Tile = Tile(-1, -1),
    val lane: Lane = Lane.MIRROR_TO_THREAT,
    val elixirThreshold: Int,
    val reason: String,
    val priority: Int = 0,
)

@Serializable
data class WinCondition(
    val type: String,
    val card: String,
    val cycleCards: List<String> = emptyList(),
    val pushTiming: String = "",
)

@Serializable
data class DeckContext(
    val counters: Map<String, List<CounterRule>> = emptyMap(),
    /** cols*rows row-major preference weights for my-side placements; empty = none. */
    val placementHeatmap: List<Float> = emptyList(),
    val winCondition: WinCondition? = null,
    val hardCounters: List<String> = emptyList(),
    val weakTo: List<Archetype> = emptyList(),
    val matchupWeights: Map<Archetype, Float> = emptyMap(),
)

@Serializable
data class Deck(
    val id: String,
    val name: String,
    val cards: List<String>,
    val notes: String = "",
    val context: DeckContext = DeckContext(),
    /** My card levels (optional), card key → level. Used to prefer higher-level counters. */
    val levels: Map<String, Int> = emptyMap(),
) {
    val cardSet: Set<CardId> get() = cards.map(::CardId).toSet()
    fun avgElixir(c: CardCatalog) = cards.sumOf { c.cost(CardId(it)) } / 8.0

    fun validate(c: CardCatalog): List<String> = buildList {
        if (cards.size != 8) add("deck needs 8 cards (has ${cards.size})")
        if (cards.toSet().size != cards.size) add("duplicate cards")
        cards.filterNot { c.contains(CardId(it)) }.forEach { add("unknown card: $it") }
        context.counters.values.flatten().filter { it.card !in cards }.forEach { add("counter uses card not in deck: ${it.card}") }
        context.winCondition?.let { if (it.card !in cards) add("win condition not in deck: ${it.card}") }
    }
}

@Serializable
data class DeckFile(val decks: List<Deck>)

object SampleDecks {
    fun load(): List<Deck> = RaJson.decodeFromString(DeckFile.serializer(), resourceText("/royaladvisor/sample_decks.json")).decks
}

data class ActiveDeckContext(
    val deck: Deck?,
    val needsUserPick: Boolean = false,
    val ambiguous: List<Deck> = emptyList(),
)

/**
 * Picks the active deck from visible hand + next cards: the unique saved deck containing all of them.
 * Ambiguous → ask once per session; the user's answer is locked for the session.
 */
class DeckContextEngine(private val decks: () -> List<Deck>) {
    private var locked: Deck? = null
    private var asked = false
    var manualOverride: Deck? = null

    fun resetSession() { locked = null; asked = false }

    fun userPicked(d: Deck) { locked = d }

    fun update(fs: FrameState): ActiveDeckContext {
        manualOverride?.let { return ActiveDeckContext(it) }
        locked?.let { l ->
            // Re-verify: if two visible cards are not in the locked deck, drop the lock (deck changed).
            val visible = (fs.hand + fs.next).filter { it.known }.mapNotNull { it.value }.filterNot { it.key.startsWith("unk:") }
            if (visible.count { it !in l.cardSet } >= 2) locked = null else return ActiveDeckContext(l)
        }
        if (fs.screen != ScreenKind.MATCH) return ActiveDeckContext(null)
        val all = decks()
        if (all.size == 1) return ActiveDeckContext(all[0]).also { locked = all[0] }
        val visible = (fs.hand + fs.next).filter { it.known }.mapNotNull { it.value }.filterNot { it.key.startsWith("unk:") }.toSet()
        if (visible.size < 3) return ActiveDeckContext(null)
        val candidates = all.filter { d -> visible.all { it in d.cardSet } }
        return when (candidates.size) {
            0 -> ActiveDeckContext(null)
            1 -> { locked = candidates[0]; ActiveDeckContext(candidates[0]) }
            else -> {
                val ask = !asked
                asked = true
                ActiveDeckContext(null, needsUserPick = ask, ambiguous = candidates)
            }
        }
    }
}
