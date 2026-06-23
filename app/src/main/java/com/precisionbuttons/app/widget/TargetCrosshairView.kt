package com.precisionbuttons.app.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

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
    private val mini: Boolean = false
) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val color = tint or 0xFF000000.toInt()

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

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val ring = if (mini) dp(7f) else dp(26f)
        val tickOuter = if (mini) dp(13f) else dp(42f)

        // Transparent ring around the target (outline only, so the spot stays visible)
        canvas.drawCircle(cx, cy, ring, haloPaint)
        canvas.drawCircle(cx, cy, ring, outlinePaint)
        canvas.drawCircle(cx, cy, ring, ringPaint)

        // Ticks reaching outward from the ring on each axis
        drawTick(canvas, cx, cy - ring, cx, cy - tickOuter)
        drawTick(canvas, cx, cy + ring, cx, cy + tickOuter)
        drawTick(canvas, cx - ring, cy, cx - tickOuter, cy)
        drawTick(canvas, cx + ring, cy, cx + tickOuter, cy)

        // Centre dot marks the exact target pixel
        val dotOuter = if (mini) dp(2.6f) else dp(4.5f)
        val dotInner = if (mini) dp(1.6f) else dp(3f)
        canvas.drawCircle(cx, cy, dotOuter, dotOutlinePaint)
        canvas.drawCircle(cx, cy, dotInner, dotPaint)

        // Label pill, offset below the centre so it never obscures the point
        if (!mini && label.isNotBlank()) {
            val tw = labelPaint.measureText(label)
            val padH = dp(8f)
            val padV = dp(4f)
            val baseline = cy + tickOuter + dp(16f)
            val rect = RectF(
                cx - tw / 2 - padH,
                baseline - dp(12f) - padV,
                cx + tw / 2 + padH,
                baseline + padV
            )
            canvas.drawRoundRect(rect, dp(7f), dp(7f), labelBgPaint)
            canvas.drawText(label, cx, baseline, labelPaint)
        }
    }

    private fun drawTick(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        canvas.drawLine(x1, y1, x2, y2, haloPaint)
        canvas.drawLine(x1, y1, x2, y2, outlinePaint)
        canvas.drawLine(x1, y1, x2, y2, tickPaint)
    }
}
