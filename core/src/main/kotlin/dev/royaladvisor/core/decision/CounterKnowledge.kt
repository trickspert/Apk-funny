package dev.royaladvisor.core.decision

import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.catalog.CardInfo
import dev.royaladvisor.core.deck.CounterRule
import dev.royaladvisor.core.deck.Deck
import dev.royaladvisor.core.deck.Lane
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Tile

/**
 * Generic counter knowledge for ANY enemy card vs ANY deck, derived from card traits
 * (air / hitsAir / targets / roles / units / cost). Used when the deck has no hand-written rule
 * for the threat. Placements are left-lane tiles mirrored to the threat's lane (unverified; tune in replay).
 */
class CounterKnowledge(private val catalog: CardCatalog) {

    data class Scored(val rule: CounterRule, val fit: Float)

    /** Ranked counters from [deck] for [threat] (null = unidentified enemy unit). */
    fun counters(threat: CardId?, deck: Deck): List<Scored> {
        val t = threat?.let(catalog::info)
        val mine = deck.cards.mapNotNull { catalog.info(CardId(it)) }
        val out = mine.mapNotNull { c -> score(t, c)?.let { (fit, rule) -> Scored(rule, fit * levelFactor(deck, c)) } }
        return out.sortedByDescending { it.fit }
    }

    private fun levelFactor(deck: Deck, c: CardInfo): Float {
        val lv = deck.levels[c.key] ?: return 1f
        val avg = deck.levels.values.average().toFloat()
        return (1f + 0.04f * (lv - avg)).coerceIn(0.8f, 1.2f)
    }

    /** Returns fit 0..1 and the placement rule, or null if [c] cannot answer [t]. */
    private fun score(t: CardInfo?, c: CardInfo): Pair<Float, CounterRule>? {
        if (t == null) return unknownThreat(c)
        val name = c.name
        val tn = t.name
        // Can it even touch the threat?
        if (t.air && !c.hitsAir) return null
        if (t.isSpell) return spellThreat(t, c)
        val swarm = t.units >= 3 || t.has("swarm")
        val tank = t.has("tank") || t.cost >= 6
        val cheapCycle = c.cost <= 2
        var fit = 0f
        var lane = Lane.IN_FRONT
        var tile = Tile(-1, -1)
        var why: String

        when {
            // Swarms: splash troops and small/medium spells.
            swarm && c.isSpell && (c.has("small_spell") || c.has("medium_spell")) && (!t.air || c.hitsAir) -> {
                fit = if (c.cost <= t.cost) 1f else 0.6f; lane = Lane.ON_THREAT
                why = "$name the $tn, +${t.cost - c.cost}."
            }
            swarm && (c.has("splash") || c.has("anti_swarm")) && !c.isSpell -> {
                fit = 0.85f; lane = Lane.IN_FRONT
                why = "$name splashes $tn."
            }
            // Building-targeters (hog, giant, golem, balloon…): centre buildings pull, tank killers / swarms kill.
            t.buildingTargeter && c.isBuilding && (!t.air || c.hitsAir) -> {
                fit = 0.95f; lane = Lane.MIRROR_TO_THREAT; tile = Tile(8, 9)
                why = "$name centre pulls $tn."
            }
            t.buildingTargeter && (c.has("tank_killer") || c.has("swarm")) && !c.isSpell -> {
                fit = if (tank) 0.9f else 0.8f; lane = if (c.has("swarm")) Lane.ON_THREAT else Lane.IN_FRONT
                why = "$name on $tn at the tower."
            }
            // Tanks: tank killers, swarms, buildings to pull.
            tank && c.has("tank_killer") && !c.isSpell -> {
                fit = 0.95f; lane = Lane.IN_FRONT
                why = "$name melts $tn."
            }
            tank && c.has("swarm") && !t.has("splash") && !c.isSpell -> {
                fit = 0.75f; lane = Lane.ON_THREAT
                why = "$name swarms $tn."
            }
            tank && c.isBuilding -> {
                fit = 0.6f; lane = Lane.MIRROR_TO_THREAT; tile = Tile(8, 9)
                why = "$name centre pull vs $tn."
            }
            // Splash units (MK, valk, wizard): single-target dps / mini tanks, avoid swarms.
            t.has("splash") && (c.has("tank_killer") || c.has("mini_tank")) && !c.isSpell -> {
                fit = 0.8f; lane = Lane.MIRROR_TO_THREAT; tile = Tile(8, 9)
                why = "$name pulls $tn to centre."
            }
            // Air support (minions, baby dragon…): air hitters, spells if cheap trade.
            t.air && c.hitsAir && !c.isSpell -> {
                fit = if (c.has("anti_air")) 0.85f else 0.65f; lane = Lane.IN_FRONT
                why = "$name shoots $tn."
            }
            t.air && c.isSpell && c.cost <= t.cost -> {
                fit = 0.6f; lane = Lane.ON_THREAT
                why = "$name on $tn."
            }
            // Ranged support behind tanks: spells for value, assassins.
            !t.air && c.isSpell && c.cost < t.cost && t.cost <= 5 -> {
                fit = 0.55f; lane = Lane.ON_THREAT
                why = "$name the $tn, +${t.cost - c.cost}."
            }
            // Generic ground defence: mini tanks / tanks in front, cheap cycle to distract.
            !t.air && (c.has("mini_tank") || c.has("tank")) && !c.isSpell -> {
                fit = 0.6f; lane = Lane.IN_FRONT
                why = "$name tanks $tn."
            }
            !t.air && cheapCycle && !c.isSpell && !c.buildingTargeter -> {
                fit = 0.4f; lane = Lane.IN_FRONT
                why = "$name distracts $tn."
            }
            else -> return null
        }
        // Units that only hit buildings are never defenders.
        if (c.buildingTargeter && !c.isBuilding) return null
        val trade = (t.cost - c.cost).coerceIn(-4, 4)
        fit *= 1f + 0.06f * trade
        return fit.coerceIn(0f, 1.3f) to CounterRule(c.key, tile, lane, c.cost, why.take(48))
    }

    private fun spellThreat(t: CardInfo, c: CardInfo): Pair<Float, CounterRule>? {
        // Goblin Barrel / Graveyard style: area spells and splash on the spot.
        val wc = t.has("win_condition")
        return when {
            wc && c.isSpell && c.has("small_spell") -> 1f to CounterRule(c.key, lane = Lane.ON_THREAT, elixirThreshold = c.cost, reason = "${c.name} the ${t.name}, +${t.cost - c.cost}.")
            wc && (c.has("splash") || c.has("anti_swarm")) && !c.isSpell -> 0.7f to CounterRule(c.key, lane = Lane.ON_THREAT, elixirThreshold = c.cost, reason = "${c.name} on ${t.name}.")
            else -> null
        }
    }

    private fun unknownThreat(c: CardInfo): Pair<Float, CounterRule>? = when {
        c.isBuilding && !c.has("pump") && !c.has("siege") ->
            0.7f to CounterRule(c.key, Tile(8, 9), Lane.MIRROR_TO_THREAT, c.cost, "Enemy push: ${c.name} centre pull.")
        (c.has("mini_tank") || c.has("tank")) && !c.isSpell && !c.buildingTargeter ->
            0.6f to CounterRule(c.key, lane = Lane.IN_FRONT, elixirThreshold = c.cost, reason = "Enemy push: ${c.name} in front.")
        c.cost <= 2 && !c.isSpell && !c.buildingTargeter ->
            0.45f to CounterRule(c.key, lane = Lane.IN_FRONT, elixirThreshold = c.cost, reason = "Enemy push: ${c.name} to distract.")
        else -> null
    }
}
