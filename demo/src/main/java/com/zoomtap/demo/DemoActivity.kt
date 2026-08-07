package com.zoomtap.demo

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.floor

/**
 * Standalone demo screen for showcasing ZoomTap. It deliberately packs the screen with SMALL,
 * hard-to-hit controls and fine print — exactly the content a magnifier zone makes usable. Tapping a
 * target lights it and bumps a hit counter, so a forwarded (magnified) tap visibly lands on the exact
 * tiny target, demonstrating both magnification and click accuracy.
 */
class DemoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        setContentView(DemoView(this))
    }
}

private const val BG_TOP = 0xFF0D0D12.toInt()
private const val BG_BOT = 0xFF15151F.toInt()
private const val SURFACE = 0xFF1B1B26.toInt()
private const val SURFACE_HI = 0xFF23232F.toInt()
private const val OUTLINE = 0xFF2E2E3C.toInt()
private const val CYAN = 0xFF22D3EE.toInt()
private const val CYAN_DK = 0xFF06222B.toInt()
private const val MAGENTA = 0xFFFF2D78.toInt()
private const val TEXT = 0xFFF3F3F7.toInt()
private const val MUTED = 0xFF9096A6.toInt()
private const val FAINT = 0xFF5B6072.toInt()

@SuppressLint("ViewConstructor")
private class DemoView(activity: Activity) : View(activity) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }
    private val textBold = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val mono = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private class Target(val rect: RectF, val n: Int, var lit: Boolean, val boss: Boolean)
    private class Row(val rect: RectF, val label: String, val value: String, var on: Boolean)

    private val targets = ArrayList<Target>()
    private val rows = ArrayList<Row>()
    private var hits = 0
    private var targetsCardTitleY = 0f
    private var finePrintCardTitleY = 0f

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        layoutContent(w, h)
    }

    private fun layoutContent(w: Int, h: Int) {
        targets.clear(); rows.clear()
        val pad = dp(16f)
        val top = dp(52f) // clear the status bar
        val headerH = dp(58f)
        var y = top + headerH + dp(6f)

        // --- Precision targets card: a dense grid of small numbered targets ---
        val cardL = pad
        val cardR = w - pad
        val cardW = cardR - cardL
        targetsCardTitleY = y
        val gridTop = y + dp(30f)

        val cell = dp(46f)          // intentionally small tap targets
        val gap = dp(12f)
        val cols = maxOf(3, floor(((cardW - dp(28f)) + gap) / (cell + gap)).toInt())
        // Let the grid take ~46% of the remaining height, fine print gets the rest.
        val remaining = h - gridTop - pad
        val gridH = remaining * 0.52f
        val rowsN = maxOf(2, floor((gridH + gap) / (cell + gap)).toInt())
        val gridInnerW = cols * cell + (cols - 1) * gap
        val gridStartX = cardL + (cardW - gridInnerW) / 2f
        var n = 1
        val bossIndex = cols * rowsN / 2 + 1
        for (r in 0 until rowsN) {
            for (c in 0 until cols) {
                val x0 = gridStartX + c * (cell + gap)
                val y0 = gridTop + r * (cell + gap)
                val boss = n == bossIndex
                // A scattered-but-deterministic set starts lit, so the screen reads as "in use".
                val lit = !boss && ((n * 7 + 3) % 5 == 0)
                targets.add(Target(RectF(x0, y0, x0 + cell, y0 + cell), n, lit, boss))
                n++
            }
        }
        hits = targets.count { it.lit }
        val gridBottom = gridTop + rowsN * cell + (rowsN - 1) * gap

        // --- Fine print card: tiny setting rows with small toggles ---
        y = gridBottom + dp(22f)
        finePrintCardTitleY = y
        var ry = y + dp(26f)
        val rowH = dp(34f)
        val labels = listOf(
            "Sub-pixel snapping" to "on",
            "Telemetry sample rate" to "240 Hz",
            "Anti-alias glyph cache" to "2048",
            "Haptic dwell threshold" to "18 ms",
            "Coalesce input events" to "on",
            "Pointer capture region" to "auto",
            "Gamma-correct blending" to "on",
            "Predictive touch model" to "v3"
        )
        val maxRows = maxOf(2, floor((h - pad - ry) / rowH).toInt())
        for (i in 0 until minOf(labels.size, maxRows)) {
            val (lab, v) = labels[i]
            rows.add(Row(RectF(cardL + dp(14f), ry, cardR - dp(14f), ry + rowH), lab, v, i % 3 != 1))
            ry += rowH
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        fill.shader = LinearGradient(0f, 0f, 0f, h, BG_TOP, BG_BOT, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = null

        val pad = dp(16f)

        // Header
        textBold.color = TEXT
        textBold.textSize = dp(21f)
        canvas.drawText("ZoomTap Demo", pad, dp(52f) + dp(24f), textBold)
        text.color = MUTED
        text.textSize = dp(12f)
        canvas.drawText("Tiny targets & fine print \u2014 tap the small stuff precisely.", pad, dp(52f) + dp(42f), text)
        // Hits HUD chip (top-right)
        val hud = "\u2605  Hits $hits"
        textBold.textSize = dp(13f)
        val hudW = textBold.measureText(hud) + dp(24f)
        val hudR = RectF(w - pad - hudW, dp(52f) + dp(4f), w - pad, dp(52f) + dp(4f) + dp(30f))
        fill.color = CYAN_DK
        canvas.drawRoundRect(hudR, dp(15f), dp(15f), fill)
        stroke.color = CYAN; stroke.strokeWidth = dp(1.2f)
        canvas.drawRoundRect(hudR, dp(15f), dp(15f), stroke)
        textBold.color = CYAN
        canvas.drawText(hud, hudR.left + dp(12f), hudR.centerY() + dp(4.6f), textBold)

        // Targets card background
        if (targets.isNotEmpty()) {
            val cardTop = targetsCardTitleY - dp(12f)
            val cardBottom = targets.last().rect.bottom + dp(16f)
            drawCard(canvas, pad, cardTop, w - pad, cardBottom)
            drawSectionTitle(canvas, "PRECISION TARGETS", pad + dp(14f), targetsCardTitleY + dp(6f))
        }

        // Targets
        for (t in targets) {
            val col = if (t.boss) MAGENTA else CYAN
            if (t.lit || t.boss) {
                fill.color = if (t.boss) MAGENTA else CYAN
                canvas.drawRoundRect(t.rect, dp(9f), dp(9f), fill)
                // crosshair on lit target
                stroke.color = 0x66000000
                stroke.strokeWidth = dp(1.2f)
                val cx = t.rect.centerX(); val cy = t.rect.centerY()
                canvas.drawLine(cx - dp(7f), cy, cx + dp(7f), cy, stroke)
                canvas.drawLine(cx, cy - dp(7f), cx, cy + dp(7f), stroke)
                mono.color = if (t.boss) 0xFF2A0010.toInt() else CYAN_DK
            } else {
                fill.color = SURFACE_HI
                canvas.drawRoundRect(t.rect, dp(9f), dp(9f), fill)
                stroke.color = OUTLINE; stroke.strokeWidth = dp(1f)
                canvas.drawRoundRect(t.rect, dp(9f), dp(9f), stroke)
                mono.color = FAINT
            }
            mono.textSize = dp(12f)
            val s = t.n.toString()
            canvas.drawText(s, t.rect.centerX() - mono.measureText(s) / 2f, t.rect.centerY() + dp(4.2f), mono)
            if (t.boss) {
                text.color = MAGENTA; text.textSize = dp(8.5f)
                val lbl = "BOSS"
                canvas.drawText(lbl, t.rect.centerX() - text.measureText(lbl) / 2f, t.rect.bottom + dp(11f), text)
            }
        }

        // Fine print card
        if (rows.isNotEmpty()) {
            val cardTop = finePrintCardTitleY - dp(12f)
            val cardBottom = rows.last().rect.bottom + dp(10f)
            drawCard(canvas, pad, cardTop, w - pad, cardBottom)
            drawSectionTitle(canvas, "FINE PRINT", pad + dp(14f), finePrintCardTitleY + dp(6f))
        }
        for (r in rows) {
            text.color = MUTED; text.textSize = dp(11.5f)
            canvas.drawText(r.label, r.rect.left, r.rect.centerY() + dp(4f), text)
            // tiny toggle
            val tw = dp(30f); val th = dp(17f)
            val tr = RectF(r.rect.right - tw, r.rect.centerY() - th / 2f, r.rect.right, r.rect.centerY() + th / 2f)
            fill.color = if (r.on) CYAN else 0xFF3A3A48.toInt()
            canvas.drawRoundRect(tr, th / 2f, th / 2f, fill)
            fill.color = if (r.on) CYAN_DK else 0xFF9A9AB0.toInt()
            val knobR = th / 2f - dp(2.5f)
            val knobCx = if (r.on) tr.right - th / 2f else tr.left + th / 2f
            canvas.drawCircle(knobCx, tr.centerY(), knobR, fill)
            // value text
            text.color = FAINT; text.textSize = dp(10.5f)
            canvas.drawText(r.value, tr.left - dp(8f) - text.measureText(r.value), r.rect.centerY() + dp(4f), text)
            // divider
            stroke.color = OUTLINE; stroke.strokeWidth = dp(0.8f)
            canvas.drawLine(r.rect.left, r.rect.bottom, r.rect.right, r.rect.bottom, stroke)
        }
    }

    private fun drawCard(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        fill.color = SURFACE
        val rc = RectF(l, t, r, b)
        canvas.drawRoundRect(rc, dp(18f), dp(18f), fill)
        stroke.color = OUTLINE; stroke.strokeWidth = dp(1f)
        canvas.drawRoundRect(rc, dp(18f), dp(18f), stroke)
    }

    private fun drawSectionTitle(canvas: Canvas, s: String, x: Float, y: Float) {
        textBold.color = MUTED
        textBold.textSize = dp(11f)
        textBold.letterSpacing = 0.14f
        canvas.drawText(s, x, y, textBold)
        textBold.letterSpacing = 0f
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            val x = event.x; val y = event.y
            for (t in targets) {
                if (t.rect.contains(x, y)) {
                    if (!t.lit) { t.lit = true; hits++ } else { t.lit = false; hits = maxOf(0, hits - 1) }
                    invalidate()
                    return true
                }
            }
            for (r in rows) {
                if (r.rect.contains(x, y)) { r.on = !r.on; invalidate(); return true }
            }
        }
        return true
    }
}
