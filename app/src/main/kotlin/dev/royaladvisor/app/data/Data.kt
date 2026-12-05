package dev.royaladvisor.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Upsert
import dev.royaladvisor.core.catalog.RaJson
import dev.royaladvisor.core.deck.Deck
import dev.royaladvisor.core.deck.DeckContext
import dev.royaladvisor.core.deck.SampleDecks
import dev.royaladvisor.core.vision.Calibration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File

// ------------------------------------------------------------------ Room

@Entity(tableName = "decks")
data class DeckEntity(
    @PrimaryKey val deckId: String,
    val name: String,
    val cards: List<String>,          // exactly 8 card keys
    val notes: String,
    val winCondition: String,
    val contextJson: String,          // DeckContext: counters, heatmap, matchup weights…
    val updatedAt: Long,
) {
    fun toDeck() = Deck(deckId, name, cards, notes, RaJson.decodeFromString(DeckContext.serializer(), contextJson))

    companion object {
        fun from(d: Deck) = DeckEntity(
            d.id, d.name, d.cards, d.notes, d.context.winCondition?.card ?: "",
            RaJson.encodeToString(DeckContext.serializer(), d.context), System.currentTimeMillis(),
        )
    }
}

class Converters {
    private val ls = ListSerializer(String.serializer())
    @TypeConverter fun fromList(v: List<String>): String = RaJson.encodeToString(ls, v)
    @TypeConverter fun toList(v: String): List<String> = RaJson.decodeFromString(ls, v)
}

@Dao
interface DeckDao {
    @Query("SELECT * FROM decks ORDER BY updatedAt DESC") fun all(): Flow<List<DeckEntity>>
    @Query("SELECT COUNT(*) FROM decks") suspend fun count(): Int
    @Query("SELECT * FROM decks WHERE deckId = :id") suspend fun byId(id: String): DeckEntity?
    @Upsert suspend fun upsert(d: DeckEntity)
    @Delete suspend fun delete(d: DeckEntity)
}

@Database(entities = [DeckEntity::class], version = 1, exportSchema = false)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun decks(): DeckDao
}

/** Deck library. Seeds the 3 sample decks on first run; keeps a hot snapshot for the vision thread. */
class DeckRepository(ctx: Context, private val scope: CoroutineScope) {
    private val db = Room.databaseBuilder(ctx, AppDatabase::class.java, "royaladvisor.db").build()
    private val dao = db.decks()
    private val _decks = MutableStateFlow<List<Deck>>(emptyList())
    val decks: StateFlow<List<Deck>> = _decks

    /** Snapshot for engines (no suspend on the frame thread). */
    fun snapshot(): List<Deck> = _decks.value

    fun start() {
        scope.launch {
            if (dao.count() == 0) SampleDecks.load().forEach { dao.upsert(DeckEntity.from(it)) }
            dao.all().collect { list -> _decks.value = list.mapNotNull { runCatching { it.toDeck() }.getOrNull() } }
        }
    }

    suspend fun get(id: String): Deck? = dao.byId(id)?.toDeck()
    suspend fun save(d: Deck) = dao.upsert(DeckEntity.from(d))
    suspend fun delete(d: Deck) = dao.delete(DeckEntity.from(d))
}

// ------------------------------------------------------------------ Calibration (JSON file)

class CalibrationStore(ctx: Context) {
    private val file = File(ctx.filesDir, "calibration.json")
    private val _state = MutableStateFlow(load())
    val state: StateFlow<Calibration> = _state

    private fun load(): Calibration =
        runCatching { if (file.exists()) Calibration.fromJson(file.readText()) else null }.getOrNull() ?: Calibration()

    @Synchronized
    fun save(c: Calibration) {
        val tmp = File(file.parentFile, "calibration.json.tmp")
        tmp.writeText(c.toJson())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        _state.value = c
    }

    fun update(f: (Calibration) -> Calibration) = save(f(_state.value))

    fun reset() = save(Calibration())
}

// ------------------------------------------------------------------ Settings

class Settings(ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val versionCode = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** Live opt-in is tied to the installed version: every update asks again. */
    var liveOptIn: Boolean
        get() = p.getLong("live_opt_in_version", -1) == versionCode
        set(v) = p.edit().putLong("live_opt_in_version", if (v) versionCode else -1).apply()

    var activeDeckId: String?
        get() = p.getString("active_deck", null)
        set(v) = p.edit().putString("active_deck", v).apply()

    var consentSeen: Boolean
        get() = p.getBoolean("consent_seen", false)
        set(v) = p.edit().putBoolean("consent_seen", v).apply()
}
