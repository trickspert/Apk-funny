package dev.royaladvisor.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.royaladvisor.app.capture.Panels
import dev.royaladvisor.app.overlay.OverlayRenderer
import dev.royaladvisor.app.ui.DeckListActivity
import dev.royaladvisor.app.ui.MainActivity
import dev.royaladvisor.app.ui.ReplayActivity
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.pipeline.AdvisorCore
import dev.royaladvisor.core.replay.DemoScenario
import dev.royaladvisor.core.vision.VisionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SmokeTest {
    private val app get() = ApplicationProvider.getApplicationContext<RoyalAdvisorApp>()

    private fun waitFor(timeoutMs: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
    }

    @Test fun mainActivityStartsAndSeedsSampleDecks() {
        app.settings.consentSeen = true
        Robolectric.buildActivity(MainActivity::class.java).setup().use { assertNotNull(it.get()) }
        waitFor { app.decks.snapshot().size >= 3 }
        assertEquals(setOf("sample_hog26", "sample_logbait", "sample_golem"), app.decks.snapshot().map { it.id }.toSet())
    }

    @Test fun deckListActivityStarts() {
        Robolectric.buildActivity(DeckListActivity::class.java).setup().use { assertNotNull(it.get()) }
    }

    @Test fun replayDemoRunsWithoutCrashing() {
        waitFor { app.decks.snapshot().size >= 3 }
        val i = Intent(app, ReplayActivity::class.java).putExtra(ReplayActivity.EXTRA_DEMO, true)
        Robolectric.buildActivity(ReplayActivity::class.java, i).setup().use { c ->
            val end = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < end) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(30) }
            assertNotNull(c.get())
        }
    }

    @Test fun calibrationRoundTripsThroughStore() {
        val demo = DemoScenario()
        app.calibration.save(demo.calibration)
        val loaded = dev.royaladvisor.core.vision.Calibration.fromJson(java.io.File(app.filesDir, "calibration.json").readText())
        assertEquals(demo.calibration.handTemplates.size, loaded.handTemplates.size)
        app.calibration.reset()
    }

    @Test fun overlayRendererDrawsDemoSuggestionAndReportsMaskRects() {
        waitFor { app.decks.snapshot().size >= 3 }
        val demo = DemoScenario()
        val core = AdvisorCore(app.catalog, app.metaDb, VisionEngine(demo.calibration, app.catalog, demo.detector), app.decks::snapshot, true)
        val outs = (0 until 110).map { core.process(demo.frame(it * 100L)) }
        val withSug = outs.last { it.suggestion != null }
        val bmp = Bitmap.createBitmap(demo.width, demo.height, Bitmap.Config.ARGB_8888)
        val rects = OverlayRenderer(app.catalog, 1f).draw(Canvas(bmp), withSug, demo.calibration,
            IRect(0, 0, demo.width, demo.height), 1f, 1f, 0f, 0f, Panels.ALL, 0.5f, showDiag = true)
        assertEquals("knight", withSug.suggestion!!.card.key)
        assertTrue("expected elixir, opponent and suggestion rects, got ${rects.size}", rects.size >= 3)
    }

    @Test fun teachScreenLabelsPersistIntoCalibration() {
        val h = dev.royaladvisor.app.capture.TeachHand(7, 0x1234L, FloatArray(256) { (it % 7).toFloat() }, IntArray(40 * 50) { -1 }, 40, 50, 3)
        val u = dev.royaladvisor.app.capture.TeachUnit(9L, FloatArray(144), FloatArray(12), IntArray(48 * 48) { -1 }, 48, 48)
        dev.royaladvisor.app.capture.TeachStore.hands.value = listOf(h)
        dev.royaladvisor.app.capture.TeachStore.units.value = listOf(u)
        Robolectric.buildActivity(dev.royaladvisor.app.ui.TeachActivity::class.java).setup().use { assertNotNull(it.get()) }
        dev.royaladvisor.app.capture.TeachStore.labelHand(h, "cannon")
        dev.royaladvisor.app.capture.TeachStore.labelUnit(u, "mini_pekka")
        val c = app.calibration.state.value
        assertTrue(c.handTemplates.any { it.card == "cannon" && it.hash == 0x1234L })
        assertTrue(c.unitExemplars.any { it.card == "mini_pekka" })
        assertTrue(dev.royaladvisor.app.capture.TeachStore.hands.value.isEmpty())
        app.calibration.reset()
    }
}
