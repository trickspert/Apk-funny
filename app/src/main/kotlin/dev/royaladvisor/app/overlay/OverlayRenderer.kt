package dev.royaladvisor.app.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import dev.royaladvisor.app.capture.Panels
import dev.royaladvisor.core.catalog.CardCatalog
import dev.royaladvisor.core.constants.GameConstants
import dev.royaladvisor.core.model.Box
import dev.royaladvisor.core.model.IRect
import dev.royaladvisor.core.model.Phase
import dev.royaladvisor.core.model.ScreenKind
import dev.royaladvisor.core.opponent.ArchetypeGuess
import dev.royaladvisor.core.pipeline.AdvisorOutput
import dev.royaladvisor.core.vision.ArenaGrid
import dev.royaladvisor.core.vision.Calibration
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Draws the three overlay layers onto any Canvas (in-app replay view or the live overlay window).
 * Input coordinates are frame pixels; [sx], [sy], [ox], [oy] map them to the canvas.
 * Returns the rects it drew, in FRAME pixels, so live capture can mask them out (docs §9.5).
 * No game art: cards are drawn as labelled chips.
 */
class OverlayRenderer(private val catalog: CardCatalog, private val density: Float) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12f * density }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 10f * density }
    private val panelBg = Color.argb(170, 15, 12, 30)

    private var sx = 1f; private var sy = 1f; private var ox = 0f; private var oy = 0f
    private val drawn = ArrayList<Box>()

    private fun X(x: Float) = ox + x * sx
    private fun Y(y: Float) = oy + y * sy
    private fun record(l: Float, t: Float, r: Float, b: Float) {
        drawn += Box((l - ox) / sx, (t - oy) / sy, (r - ox) / sx, (b - oy) / sy)
    }

    fun draw(
        c: Canvas, out: AdvisorOutput, cal: Calibration, viewport: IRect,
        sx: Float, sy: Float, ox: Float, oy: Float,
        panels: Panels, pulse: Float, showDiag: Boolean, showRegions: Boolean = false,
    ): List<Box> {
        this.sx = sx; this.sy = sy; this.ox = ox; this.oy = oy
        drawn.clear()
        if (showDiag) drawDiag(c, out)
        if (showRegions) drawRegions(c, cal, viewport)
        if (out.frame.screen != ScreenKind.MATCH || panels == Panels.OFF) return drawn.toList()
        val lay = cal.layout
        val hand0 = lay.handSlots[0].toPixels(viewport)
        drawElixir(c, out, hand0.top.toFloat(), viewport)
        if (panels == Panels.ELIXIR_ONLY) return drawn.toList()
        drawOpponent(c, out, lay.timer.toPixels(viewport).bottom.toFloat() + 4, viewport)
        if (panels == Panels.ALL) {
            drawReadings(c, out, cal, viewport)
            drawSuggestion(c, out, cal, viewport, pulse)
        }
        return drawn.toList()
    }

    // ---------------------------------------------------------------- readings: what it sees
    /** Card name above each hand slot ("?" while still learning) and a box + name on each detected unit. */
    private fun drawReadings(c: Canvas, out: AdvisorOutput, cal: Calibration, vp: IRect) {
        cal.layout.handSlots.forEachIndexed { i, fr ->
            val r = fr.toPixels(vp)
            val v = out.frame.hand.getOrNull(i) ?: return@forEachIndexed
            val id = v.value
            val label = when {
                id == null || !v.known -> return@forEachIndexed
                id.key.startsWith("unk:") -> "learning…"
                else -> catalog.name(id) + "  " + catalog.cost(id)
            }
            val w = minOf(small.measureText(label) + 8 * density, r.width * sx)
            val l = X(r.centerX.toFloat()) - w / 2; val b = Y(r.top.toFloat()) - 2 * density; val t = b - 14 * density
            fill.color = panelBg
            c.drawRoundRect(RectF(l, t, l + w, b), 4 * density, 4 * density, fill)
            c.drawText(ellipsize(label, small, w - 6 * density), l + 4 * density, b - 4 * density, small)
            record(l, t, l + w, b)
        }
        for (e in out.frame.entities) {
            val enemy = e.side == dev.royaladvisor.core.model.Side.ENEMY
            stroke.strokeWidth = 1.5f * density
            stroke.color = if (enemy) Color.argb(200, 255, 80, 80) else Color.argb(200, 80, 160, 255)
            val rf = RectF(X(e.box.l), Y(e.box.t), X(e.box.r), Y(e.box.b))
            c.drawRect(rf, stroke)
            val name = e.card?.let(catalog::name) ?: if (enemy) "enemy ?" else "mine ?"
            c.drawText(ellipsize(name, small, 90 * density), rf.left, rf.bottom + 11 * density, small)
            record(rf.left - 2, rf.top - 2, rf.right + 90 * density, rf.bottom + 14 * density)
        }
    }

    private fun drawRegions(c: Canvas, cal: Calibration, vp: IRect) {
        val l = cal.layout
        val rects = listOf(l.arena, l.nextSlot, l.elixirBar, l.elixirDigit, l.timer) + l.handSlots + l.towers.values
        stroke.strokeWidth = 1.5f * density; stroke.color = Color.argb(220, 0, 230, 255)
        for (fr in rects) {
            val r = fr.toPixels(vp)
            c.drawRect(X(r.left.toFloat()), Y(r.top.toFloat()), X(r.right.toFloat()), Y(r.bottom.toFloat()), stroke)
        }
        c.drawText("layout: ${l.source}", X(vp.left + 4f), Y(vp.top + 4f) + 12 * density, small)
    }

    // ---------------------------------------------------------------- (a) elixir
    private fun drawElixir(c: Canvas, out: AdvisorOutput, handTop: Float, vp: IRect) {
        val el = out.elixir
        if (!el.active) return
        val alpha = (80 + 175 * el.elixirConfidence).toInt().coerceIn(0, 255)
        val l = X(vp.left + vp.width * 0.18f); val r = X(vp.left + vp.width * 0.97f)
        val b = Y(handTop) - 4 * density; val t = b - 6 * density
        fill.color = Color.argb(alpha / 2, 0, 0, 0)
        c.drawRoundRect(RectF(l, t, r, b), 3 * density, 3 * density, fill)
        fill.color = when (el.phase) {
            Phase.TRIPLE -> Color.argb(alpha, 255, 200, 40)
            Phase.DOUBLE -> Color.argb(alpha, 240, 90, 200)
            else -> Color.argb(alpha, 255, 255, 255)
        }
        c.drawRoundRect(RectF(l, t, l + (r - l) * el.myElixir / GameConstants.ELIXIR_MAX, b), 3 * density, 3 * density, fill)
        val label = "%.1f  ⟳%.1fs".format(el.myElixir, el.secondsPerElixir.coerceAtMost(9.9f)) + if (el.leaked >= 1f) "  leak %.0f".format(el.leaked) else ""
        val tw = text.measureText(label)
        fill.color = panelBg
        c.drawRoundRect(RectF(l, t - 18 * density, l + tw + 10 * density, t - 2 * density), 4 * density, 4 * density, fill)
        c.drawText(label, l + 5 * density, t - 6 * density, text)
        record(l, t - 18 * density, r, b)
    }

    // ---------------------------------------------------------------- (b) opponent
    private fun drawOpponent(c: Canvas, out: AdvisorOutput, top: Float, vp: IRect) {
        val o = out.opponent
        val lines = ArrayList<String>()
        lines += when (val g = o.likelyArchetype) {
            is ArchetypeGuess.Deck -> "likely: ${g.deckName} (${(g.p * 100).toInt()}%)"
            is ArchetypeGuess.Mixed -> "likely: " + g.mass.entries.sortedByDescending { it.value }.take(2)
                .joinToString(" / ") { "${it.key.name.lowercase()} ${(it.value * 100).toInt()}%" }
            is ArchetypeGuess.Heuristic -> "archetype: ${g.archetype.name.lowercase()} (heuristic)"
            is ArchetypeGuess.Unknown -> "unknown" + (g.watchFor?.let { ", watch for ${catalog.name(it)}" } ?: "")
        }
        if (o.seenCards.isNotEmpty()) lines += "seen: " + o.seenCards.joinToString(", ") { catalog.name(it) }
        if (o.likelyRemaining.isNotEmpty() && o.seenCards.size >= 3)
            lines += "remaining: " + o.likelyRemaining.take(3).joinToString(", ") { catalog.name(it.first) }
        if (o.cycle.outOfHand.isNotEmpty()) lines += "out of hand: " + o.cycle.outOfHand.joinToString(", ") { catalog.name(it) }
        lines += if (o.opponentElixirBand > 3f) "Opp elixir: ?" else "Opp ≈ %.0f ±%.0f".format(o.opponentElixirEstimate, o.opponentElixirBand)

        val l = X(vp.left + 4f); val lh = 14 * density
        val w = lines.maxOf { small.measureText(it) } + 12 * density
        val t = Y(top); val b = t + lines.size * lh + 6 * density
        fill.color = panelBg
        c.drawRoundRect(RectF(l, t, l + w, b), 6 * density, 6 * density, fill)
        lines.forEachIndexed { i, s -> c.drawText(s, l + 6 * density, t + (i + 1) * lh, small) }
        record(l, t, l + w, b)
    }

    // ---------------------------------------------------------------- (c) suggestion
    private fun drawSuggestion(c: Canvas, out: AdvisorOutput, cal: Calibration, vp: IRect, pulse: Float) {
        val s = out.suggestion ?: return
        if (out.opening) return
        if (s.confidence < GameConstants.CONF_GATE) return
        if (!s.preHint && out.elixir.myElixir < s.cost) return
        val lay = cal.layout
        val grid = ArenaGrid(lay.arena.toPixels(vp), lay.gridCols, lay.gridRows)
        val (tx, ty) = grid.tileCenter(s.tile)
        val cx = X(tx); val cy = Y(ty)
        val half = 32 * density
        val alpha = if (s.preHint) 110 else 178     // 0.7 * 255

        // pulsing ring
        stroke.strokeWidth = 3 * density
        stroke.color = Color.argb(alpha, 255, 220, 80)
        c.drawCircle(cx, cy, half * (1.0f + 0.25f * pulse), stroke)

        // ghost chip (magenta outline: a colour the vision pre-filter can reject)
        fill.color = Color.argb(alpha, 40, 30, 80)
        val chip = RectF(cx - half, cy - half, cx + half, cy + half)
        c.drawRoundRect(chip, 8 * density, 8 * density, fill)
        stroke.strokeWidth = 2 * density; stroke.color = Color.argb(alpha, 255, 0, 255)
        c.drawRoundRect(chip, 8 * density, 8 * density, stroke)
        val name = catalog.name(s.card)
        drawCentered(c, name, cx, cy - 2 * density, text, 2 * half - 6 * density)
        // elixir badge
        val affordable = out.elixir.myElixir >= s.cost
        fill.color = if (affordable) Color.argb(230, 40, 170, 80) else Color.argb(230, 200, 50, 50)
        c.drawCircle(chip.right - 6 * density, chip.top + 6 * density, 10 * density, fill)
        drawCentered(c, s.cost.toString(), chip.right - 6 * density, chip.top + 10 * density, small, 20 * density)

        // arrow from hand slot
        if (s.handSlot in 0..3 && !s.preHint) {
            val hs = lay.handSlots[s.handSlot].toPixels(vp)
            drawArrow(c, X(hs.centerX.toFloat()), Y(hs.top.toFloat()), cx, cy + half)
        }
        // reason
        val reason = s.reason + (s.followUp?.let { "  → $it" } ?: "")
        val rw = minOf(small.measureText(reason) + 12 * density, c.width - 8 * density)
        val rl = (cx - rw / 2).coerceIn(4 * density, c.width - rw - 4 * density)
        val rt = chip.bottom + 6 * density
        fill.color = panelBg
        c.drawRoundRect(RectF(rl, rt, rl + rw, rt + 18 * density), 5 * density, 5 * density, fill)
        c.drawText(ellipsize(reason, small, rw - 10 * density), rl + 6 * density, rt + 13 * density, small)
        record(chip.left - half * 0.3f, chip.top - half * 0.3f, chip.right + half * 0.3f, rt + 18 * density)
    }

    private fun drawArrow(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float) {
        stroke.strokeWidth = 3 * density; stroke.color = Color.argb(160, 255, 255, 255)
        c.drawLine(x0, y0, x1, y1, stroke)
        val a = atan2(y1 - y0, x1 - x0); val h = 10 * density
        val p = Path().apply {
            moveTo(x1, y1)
            lineTo(x1 - h * cos(a - 0.4f), y1 - h * sin(a - 0.4f))
            lineTo(x1 - h * cos(a + 0.4f), y1 - h * sin(a + 0.4f))
            close()
        }
        fill.color = Color.argb(200, 255, 255, 255)
        c.drawPath(p, fill)
    }

    private fun drawDiag(c: Canvas, out: AdvisorOutput) {
        val d = out.diag
        val s = "vision %.0fms · engines %.1fms · dropped %d · %s · digits %d/10 · templates %d · %s"
            .format(d.visionMs, d.enginesMs, d.dropped, if (d.detectorAvailable) "detector" else "no detector",
                d.learnedDigits, d.handTemplates, out.mode.name)
        fill.color = Color.argb(150, 0, 0, 0)
        c.drawRect(0f, c.height - 16 * density, c.width.toFloat(), c.height.toFloat(), fill)
        c.drawText(ellipsize(s, small, c.width - 8 * density), 4 * density, c.height - 4 * density, small)
    }

    private fun drawCentered(c: Canvas, s: String, cx: Float, baseY: Float, p: Paint, maxW: Float) {
        val e = ellipsize(s, p, maxW)
        c.drawText(e, cx - p.measureText(e) / 2, baseY, p)
    }

    private fun ellipsize(s: String, p: Paint, maxW: Float): String {
        if (p.measureText(s) <= maxW) return s
        var n = s.length
        while (n > 1 && p.measureText(s, 0, n) + p.measureText("…") > maxW) n--
        return s.substring(0, n) + "…"
    }
}
