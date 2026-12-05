package dev.royaladvisor.core.catalog

import dev.royaladvisor.core.model.Archetype
import dev.royaladvisor.core.model.CardId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val RaJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

@Serializable
data class CardInfo(
    val key: String,
    val name: String,
    val cost: Int,
    val type: String,                     // troop | spell | building
    val roles: List<String> = emptyList(),
    val units: Int = 1,
    /** Flying unit (only air-hitting cards and spells can touch it). */
    val air: Boolean = false,
    /** Can damage air units. */
    val hitsAir: Boolean = false,
    /** ground | air_ground | buildings | area (spells). */
    val targets: String = "ground",
) {
    val id get() = CardId(key)
    val isSpell get() = type == "spell"
    val isBuilding get() = type == "building"
    val buildingTargeter get() = targets == "buildings"
    fun has(role: String) = role in roles
}

@Serializable
data class CardFile(val source: String = "", val cards: List<CardInfo>)

class CardCatalog(cards: List<CardInfo>) {
    private val byKey = cards.associateBy { it.key }
    val all: List<CardInfo> = cards.sortedBy { it.name }

    operator fun get(id: CardId): CardInfo? = byKey[id.key]
    fun contains(id: CardId) = byKey.containsKey(id.key)
    fun cost(id: CardId): Int = byKey[id.key]?.cost ?: 0
    fun roles(id: CardId): List<String> = byKey[id.key]?.roles.orEmpty()
    fun isSpell(id: CardId) = byKey[id.key]?.isSpell == true
    fun info(id: CardId): CardInfo? = byKey[id.key]
    fun name(id: CardId) = byKey[id.key]?.name ?: id.key

    /** Detector label → card. Labels that are not card keys (towers, golemites…) map to null. */
    fun cardForLabel(label: String): CardId? = if (byKey.containsKey(label)) CardId(label) else null

    companion object {
        fun parse(json: String) = CardCatalog(RaJson.decodeFromString(CardFile.serializer(), json).cards)
        fun fromResources(): CardCatalog = parse(resourceText("/royaladvisor/cards.json"))
    }
}

@Serializable
data class MetaDeck(
    val id: String,
    val name: String,
    val cards: List<String>,
    val archetype: Archetype,
    val winCondition: String,
    val keyCards: List<String> = emptyList(),
    val hardCounters: List<String> = emptyList(),
    val weakTo: List<Archetype> = emptyList(),
    val popularity: Double = 0.01,
) {
    val cardSet: Set<CardId> by lazy { cards.map(::CardId).toSet() }
}

@Serializable
data class MetaFile(val version: Int, val source: String = "", val decks: List<MetaDeck>)

class MetaDb(val decks: List<MetaDeck>, val catalog: CardCatalog) {
    fun avgElixir(d: MetaDeck) = d.cards.sumOf { catalog.cost(CardId(it)) } / 8.0

    /** Empty list = valid. */
    fun validate(): List<String> = buildList {
        val ids = HashSet<String>()
        for (d in decks) {
            if (!ids.add(d.id)) add("${d.id}: duplicate id")
            if (d.cards.size != 8) add("${d.id}: ${d.cards.size} cards")
            if (d.cards.toSet().size != d.cards.size) add("${d.id}: duplicate card")
            d.cards.filterNot { catalog.contains(CardId(it)) }.forEach { add("${d.id}: unknown card $it") }
            if (!catalog.contains(CardId(d.winCondition))) add("${d.id}: unknown win condition ${d.winCondition}")
            if (d.popularity <= 0.0) add("${d.id}: popularity must be > 0")
        }
    }

    companion object {
        fun parse(json: String, catalog: CardCatalog) =
            MetaDb(RaJson.decodeFromString(MetaFile.serializer(), json).decks, catalog)

        fun fromResources(catalog: CardCatalog) = parse(resourceText("/royaladvisor/meta_decks.json"), catalog)
    }
}

internal fun resourceText(path: String): String =
    (CardCatalog::class.java.getResourceAsStream(path) ?: error("missing resource $path"))
        .bufferedReader().use { it.readText() }
