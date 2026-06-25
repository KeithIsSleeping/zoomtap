package com.precisionbuttons.app.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.precisionbuttons.app.model.KeyConfig.Companion.TargetStyle

/**
 * A draggable crosshair that marks the exact point a Tap button will click. The view's centre is
 * the target pixel: a transparent (outline-only) ring keeps the underlying content visible, with
 * short ticks and a centre dot pinpointing the spot. The crosshair is tinted to match its button so
 * it's obvious which target belongs to which button, and the label sits in a pill below the centre
 * so it never covers the point.
 *
 * @param tint the button's background colour, forced opaque for clarity.
 */
@SuppressLint("ViewConstructor")
class TargetCrosshairView(
    context: Context,
    private val label: String,
    tint: Int,
    private val mini: Boolean = false,
    private val style: Int = TargetStyle.CROSSHAIR,
    private val scale: Float = 1f,
    private val opacityPct: Int = 100
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density * scale

    private val color = tint or 0xFF000000.toInt()

    init {
        alpha = (opacityPct.coerceIn(0, 100)) / 100f
    }

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFFFFFF.toInt()
        strokeWidth = if (mini) dp(2.5f) else dp(6f)
        strokeCap = Paint.Cap.ROUND
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xAA000000.toInt()
        strokeWidth = if (mini) dp(3.5f) else dp(7.5f)
        strokeCap = Paint.Cap.ROUND
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = this@TargetCrosshairView.color
        strokeWidth = if (mini) dp(2f) else dp(4f)
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = this@TargetCrosshairView.color
        strokeWidth = if (mini) dp(2f) else dp(4f)
        strokeCap = Paint.Cap.ROUND
    }
    private val dotOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = this@TargetCrosshairView.color
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(13f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = this@TargetCrosshairView.color
        style = Paint.Style.FILL
    }
    private val labelRect = RectF()

    /**
     * The visible graphic's extents (positive px distances from the centre: left, top, right,
     * bottom), accounting for style and the label pill below. Menus anchor to this so they sit flush
     * against the crosshair instead of its large, mostly-empty 150dp window.
     */
    fun contentExtents(): RectF {
        val graphic = when (style) {
            TargetStyle.RING -> dp(26f) + ringPaint.strokeWidth / 2f
            TargetStyle.DOT -> dp(4.5f) * 1.7f + dp(1.5f)
            else -> dp(42f) + outlinePaint.strokeWidth / 2f
        }
        var side = graphic
        var bottom = graphic
        if (!mini && label.isNotBlank()) {
            val tw = labelPaint.measureText(label)
            side = maxOf(side, tw / 2f + dp(8f))
            // Label pill sits at baseline = centre + tickOuter(42) + 16, extending padV(4) below it.
            bottom = maxOf(bottom, dp(42f) + dp(16f) + dp(4f))
        }
        return RectF(side, graphic, side, bottom)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val ring = if (mini) dp(7f) else dp(26f)
        val tickOuter = if (mini) dp(13f) else dp(42f)
        val dotOuter = if (mini) dp(2.6f) else dp(4.5f)
        val dotInner = if (mini) dp(1.6f) else dp(3f)

        val drawRing = style == TargetStyle.CROSSHAIR || style == TargetStyle.RING ||
            style == TargetStyle.RETICLE
        val drawTicks = style == TargetStyle.CROSSHAIR || style == TargetStyle.RETICLE
        val drawDot = style != TargetStyle.RING
        // RETICLE leaves a scope-like gap between the ring and the ticks; others touch the ring.
        val tickInner = if (style == TargetStyle.RETICLE) ring + dp(6f) else ring

        if (drawRing) {
            canvas.drawCircle(cx, cy, ring, haloPaint)
            canvas.drawCircle(cx, cy, ring, outlinePaint)
            canvas.drawCircle(cx, cy, ring, ringPaint)
        }

        if (drawTicks) {
            drawTick(canvas, cx, cy - tickInner, cx, cy - tickOuter)
            drawTick(canvas, cx, cy + tickInner, cx, cy + tickOuter)
            drawTick(canvas, cx - tickInner, cy, cx - tickOuter, cy)
            drawTick(canvas, cx + tickInner, cy, cx + tickOuter, cy)
        }

        if (drawDot) {
            // A standalone dot reads better a bit larger than the crosshair's centre pip.
            val outer = if (style == TargetStyle.DOT) dotOuter * 1.7f else dotOuter
            val inner = if (style == TargetStyle.DOT) dotInner * 1.7f else dotInner
            canvas.drawCircle(cx, cy, outer, dotOutlinePaint)
            canvas.drawCircle(cx, cy, inner, dotPaint)
        }

        // Label pill, offset below the centre so it never obscures the point
        if (!mini && label.isNotBlank()) {
            val tw = labelPaint.measureText(label)
            val padH = dp(8f)
            val padV = dp(4f)
            val baseline = cy + tickOuter + dp(16f)
            labelRect.set(
                cx - tw / 2 - padH,
                baseline - dp(12f) - padV,
                cx + tw / 2 + padH,
                baseline + padV
            )
            canvas.drawRoundRect(labelRect, dp(7f), dp(7f), labelBgPaint)
            canvas.drawText(label, cx, baseline, labelPaint)
        }
    }

    private fun drawTick(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        canvas.drawLine(x1, y1, x2, y2, haloPaint)
        canvas.drawLine(x1, y1, x2, y2, outlinePaint)
        canvas.drawLine(x1, y1, x2, y2, tickPaint)
    }
}
