package dev.royaladvisor.core.vision

import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.constants.GameConstants
import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.CardId
import dev.royaladvisor.core.model.Conf
import dev.royaladvisor.core.model.FrameState
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.model.Side
import dev.royaladvisor.core.model.TowerSlot
import kotlin.math.floor

/**
 * Pixels → FrameState. Pure Kotlin; the Android side only converts Image/Bitmap to [RgbaFrame].
 * Detector runs every [detectEvery]-th call; cheap reads (hand, elixir, timer, towers) run every call.
 */
class VisionEngine(
    calibration: Calibration,
    private val catalog: CardCatalog,
    private val detector: Detector = NoDetector,
    private val detectEvery: Int = 2,
) {
    var calibration: Calibration = calibration
        private set
    private var hand = HandMatcher(calibration.handTemplates)
    val digits = DigitBank(calibration.digitTemplates)
    private val vpDetector = ViewportDetector()
    private val tracker = IouTracker()
    private var frameNo = 0L
    private var lastMatchMs = -1L
    private val hsvTmp = FloatArray(3)

    /** Restrict hand matching to the active deck once known (fewer confusions). */
    var restrictHandTo: Set<CardId>? = null

    fun updateCalibration(c: Calibration) {
        calibration = c
        hand = HandMatcher(c.handTemplates)
        vpDetector.reset()
    }

    /** Learned digit templates, if changed since the last export (the app persists them). */
    fun exportDigitsIfDirty(): List<DigitTemplate>? = if (digits.dirty) digits.export() else null

    fun viewport(f: RgbaFrame): IRect = vpDetector.viewport(f)

    fun analyze(f: RgbaFrame): FrameState {
        frameNo++
        val t = f.tMs
        val lay = calibration.layout
        val vp = vpDetector.viewport(f)

        val handConf = lay.handSlots.map { hand.match(f, it.toPixels(vp), restrictHandTo) }
        val next = hand.match(f, lay.nextSlot.toPixels(vp), restrictHandTo)
        val bar = barFill(f, lay.elixirBar.toPixels(vp))

        val knownHand = handConf.count { it.known }
        val barLooksLikeMatch = bar.p >= 0.5f
        val isMatch = if (hand.isEmpty) barLooksLikeMatch else knownHand >= 2 || (knownHand >= 1 && barLooksLikeMatch)
        if (!isMatch) {
            // Short dropouts (a spell flash over the hand) don't end the match.
            if (lastMatchMs < 0 || t - lastMatchMs > 1500) {
                tracker.reset()
                return FrameState.nonMatch(t, f.width, f.height)
            }
        } else lastMatchMs = t

        val digitRect = lay.elixirDigit.toPixels(vp)
        val ocr = digits.readInt(f, digitRect, 0..10)
        autoLearnDigits(f, digitRect, bar)
        val timer = digits.readClock(f, lay.timer.toPixels(vp))
        val towers = lay.towers.mapValues { (slot, r) -> towerHp(f, r.toPixels(vp), slot) }

        val arenaRect = lay.arena.toPixels(vp)
        val grid = ArenaGrid(arenaRect, lay.gridCols, lay.gridRows)
        val (entities, spawns) = if (detector.available && frameNo % detectEvery == 0L) {
            val dets = detector.detect(f, arenaRect).filter { it.score >= GameConstants.DET_SCORE_MIN && !it.label.startsWith("tower") }
            tracker.update(
                dets, t, grid,
                sideOf = { b -> sideOf(f, b, arenaRect) },
                cardOf = catalog::cardForLabel,
                instant = { l -> catalog.cardForLabel(l)?.let(catalog::isSpell) == true },
            )
        } else if (detector.available) {
            tracker.current(t, grid, catalog::cardForLabel) to emptyList()
        } else emptyList<dev.royaladvisor.core.model.Entity>() to emptyList()

        return FrameState(t, ScreenKind.MATCH, handConf, next, ocr, bar, timer, towers, entities, spawns, f.width, f.height)
    }

    /**
     * Continuous elixir from the bar: lit fraction × 10 along the bar's centre row.
     * Confidence is high when lit pixels form one contiguous run from the left edge.
     */
    fun barFill(f: RgbaFrame, r0: IRect): Conf<Float> {
        val r = r0.clampTo(f.width, f.height)
        if (r.isEmpty) return Conf.unknown()
        val hue = calibration.elixirHue
        val rows = listOf(r.top + r.height / 3, r.centerY, r.top + 2 * r.height / 3).distinct()
        var bestFill = 0f; var bestContig = 0f; var anyLit = false
        for (y in rows) {
            var lit = 0; var rightmost = -1
            for (x in r.left until r.right) {
                hsv(f.argb(x, y), hsvTmp)
                if (hsvTmp[1] > 0.35f && hsvTmp[2] > 0.35f && hueDistance(hsvTmp[0], hue) < 25f) { lit++; rightmost = x }
            }
            if (lit > 0) anyLit = true
            val span = if (rightmost < 0) 0 else rightmost - r.left + 1
            val contig = if (span == 0) 1f else lit.toFloat() / span
            val fill = span.toFloat() / r.width * 10f
            if (fill > bestFill) { bestFill = fill; bestContig = contig }
        }
        if (!anyLit) return Conf(0f, 0.55f)     // empty bar or not a match screen: low but not zero
        val p = if (bestContig >= 0.85f) 0.9f else 0.5f
        return Conf(bestFill.coerceIn(0f, 10f), p)
    }

    /**
     * Self-labelling OCR: when the bar is confidently a little past an integer (frac in 0.15..0.45),
     * floor and round agree, so the visible digit(s) must equal floor(bar). Learn those glyphs.
     */
    private fun autoLearnDigits(f: RgbaFrame, r: IRect, bar: Conf<Float>) {
        val v = bar.value ?: return
        if (bar.p < 0.85f) return
        val k = floor(v).toInt()
        val frac = v - k
        if (frac !in 0.15f..0.45f || k !in 0..9) return
        val g = digits.glyphs(f, r)
        if (g.size == 1) digits.learn(k, g[0])
    }

    private fun towerHp(f: RgbaFrame, r0: IRect, slot: TowerSlot): Conf<Float> {
        val r = r0.clampTo(f.width, f.height)
        if (r.isEmpty) return Conf.unknown()
        val mine = slot.name.startsWith("MY")
        val hue = if (mine) calibration.myBarHue else calibration.enemyBarHue
        val y = r.centerY
        var lit = 0
        for (x in r.left until r.right) {
            hsv(f.argb(x, y), hsvTmp)
            if (hsvTmp[1] > 0.4f && hsvTmp[2] > 0.4f && hueDistance(hsvTmp[0], hue) < 22f) lit++
        }
        val frac = lit.toFloat() / r.width
        // No bar visible: tower at full HP (bar hidden) or destroyed. Unknown either way.
        return if (frac < 0.03f) Conf.unknown() else Conf(frac.coerceIn(0f, 1f), 0.8f)
    }

    /** Health-bar colour just above the unit decides the side; fall back to screen half. */
    private fun sideOf(f: RgbaFrame, b: Box, arena: IRect): Side {
        val top = (b.t - b.h * 0.35f).toInt().coerceAtLeast(0)
        val bottom = b.t.toInt().coerceIn(0, f.height)
        var blue = 0; var red = 0
        for (y in top until bottom) {
            var x = b.l.toInt().coerceAtLeast(0)
            while (x < b.r.toInt().coerceAtMost(f.width)) {
                hsv(f.argb(x, y), hsvTmp)
                if (hsvTmp[1] > 0.45f && hsvTmp[2] > 0.45f) {
                    if (hueDistance(hsvTmp[0], calibration.myBarHue) < 25f) blue++
                    else if (hueDistance(hsvTmp[0], calibration.enemyBarHue) < 20f) red++
                }
                x += 2
            }
        }
        if (blue + red >= 4) return if (blue >= red) Side.MINE else Side.ENEMY
        return if (b.cy < arena.centerY) Side.ENEMY else Side.MINE
    }
}
