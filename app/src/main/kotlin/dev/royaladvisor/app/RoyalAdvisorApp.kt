package dev.royaladvisor.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import dev.royaladvisor.app.data.CalibrationStore
import dev.royaladvisor.app.data.DeckRepository
import dev.royaladvisor.app.data.Settings
import dev.royaladvisor.app.vision.ModelStore
import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.catalog.MetaDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Process-wide singletons. No DI framework: the graph is small. */
class RoyalAdvisorApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val catalog: CardCatalog by lazy { CardCatalog.fromResources() }
    val metaDb: MetaDb by lazy { MetaDb.fromResources(catalog) }
    val decks: DeckRepository by lazy { DeckRepository(this, appScope) }
    val calibration: CalibrationStore by lazy { CalibrationStore(this) }
    val settings: Settings by lazy { Settings(this) }
    val models: ModelStore by lazy { ModelStore(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Advisor status", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while capture or the overlay is running"
            },
        )
        decks.start()
    }

    companion object {
        const val CHANNEL_STATUS = "ra_status"
        lateinit var instance: RoyalAdvisorApp
            private set
    }
}
