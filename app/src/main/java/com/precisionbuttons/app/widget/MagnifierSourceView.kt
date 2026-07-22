package com.precisionbuttons.app.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * The on-screen outline of a magnify zone's SOURCE region — the part of the screen that the paired
 * zone shows zoomed-in. It is drawn in the zone's pair colour so it is obvious which source feeds
 * which zone. In normal use it is a display-only outline (the service makes its window
 * non-touchable); while editing it gains a corner resize handle and its window is touchable so the
 * user can drag it (move the source) or resize it (change the zoom).
 *
 * The window is grown by [pad] on every side so the resize handle can straddle the box's corner;
 * the outline itself is drawn inset by [pad], so it sits on the exact same pixels in both modes
 * (no jump when toggling edit).
 */
@SuppressLint("ViewConstructor")
class MagnifierSourceView(
    context: Context,
    var color: Int,
    private val pad: Float
) : View(context) {

    var editing: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density

    // The corner resize handle scales with the box so it stays proportional on tiny sources (an
    // absolute size would swallow a small box). Clamped so it's neither invisible nor oversized.
    private val minHandle = 4f * density
    private val maxHandle = 16f * density

    /** Radius of the drawn (visible) corner handle, sized from the current box. */
    fun handleRadius(): Float {
        val r = cropRect()
        val minInner = minOf(r.width(), r.height()).coerceAtLeast(0f)
        return (minInner * 0.32f).coerceIn(minHandle, maxHandle)
    }

    /**
     * Radius of the corner resize *hit* area — deliberately larger than the drawn handle so it's
     * easy to grab with a thumb, without enlarging the visible handle. Grows inward into the box
     * (where there's room) and is capped at half the box so the opposite corner stays grabbable to
     * move the source.
     */
    private fun handleHitRadius(): Float {
        val r = cropRect()
        val visual = handleRadius()
        val maxByBox = (minOf(r.width(), r.height()) * 0.5f).coerceAtLeast(visual)
        return (visual * 2f).coerceAtLeast(22f * density).coerceAtMost(maxByBox)
    }

    // A dashed stroke distinguishes the SOURCE region (a "selection" being picked up) from the solid
    // border of the paired click/magnify zone that shows the zoomed result.
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(11f * density, 7f * density), 0f)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleArrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val cornerRadius = 8f * density

    // Reused across draws/hit-tests so we don't allocate RectFs each time (values re-set per call).
    private val cropRectTmp = RectF()
    private val outlineRectTmp = RectF()

    /** The inner rectangle that exactly matches the captured source region (window inset by [pad]). */
    private fun cropRect(): RectF = cropRectTmp.apply { set(pad, pad, width - pad, height - pad) }

    // The outline is drawn just OUTSIDE the crop rect by this gap, so it hugs the real magnified
    // region (they line up on screen) while keeping every outline pixel out of the captured area —
    // otherwise the dashed border would be mirrored into the zone (live capture) or baked into a
    // screenshot. A tight gap (a hair over the stroke width) keeps the drawn box aligned with what
    // the zone actually shows at any zoom.
    private val outlineGap = strokePaint.strokeWidth

    /** The rectangle the dashed outline is drawn on: the crop rect expanded outward by [outlineGap]. */
    private fun outlineRect(): RectF {
        val o = (pad - outlineGap).coerceAtLeast(0f)
        return outlineRectTmp.apply { set(o, o, width - o, height - o) }
    }

    /** True if a local point falls in the bottom-right resize handle (only meaningful while editing). */
    fun inResizeHandle(x: Float, y: Float): Boolean {
        if (!editing) return false
        val r = outlineRect()
        val hr = handleHitRadius()
        return x >= r.right - hr && x <= r.right + hr &&
            y >= r.bottom - hr && y <= r.bottom + hr
    }

    override fun onDraw(canvas: Canvas) {
        val r = outlineRect()
        val c = color or 0xFF000000.toInt()
        // The outline sits in the padding ring, OUTSIDE the captured crop rect, so nothing we draw
        // bleeds into the zoomed image (and no per-frame hide is needed). While editing, a faint
        // tint helps read a small source region; skip it otherwise so busy content stays clear.
        strokePaint.color = c
        if (editing) {
            fillPaint.color = (c and 0x00FFFFFF) or (0x22 shl 24)
            canvas.drawRoundRect(cropRect(), cornerRadius, cornerRadius, fillPaint)
        }
        canvas.drawRoundRect(r, cornerRadius, cornerRadius, strokePaint)

        if (!editing) return

        // Corner resize handle straddling the bottom-right corner, sized to the box.
        handlePaint.color = c
        val hx = r.right
        val hy = r.bottom
        val hr = handleRadius()
        canvas.drawCircle(hx, hy, hr, handlePaint)
        val d = hr * 0.42f
        val head = d * 0.5f
        handleArrow.strokeWidth = (hr * 0.14f).coerceAtLeast(1f)
        // Diagonal double-arrow suggesting resize.
        canvas.drawLine(hx - d, hy - d, hx + d, hy + d, handleArrow)
        canvas.drawLine(hx + d, hy + d, hx + d - head, hy + d, handleArrow)
        canvas.drawLine(hx + d, hy + d, hx + d, hy + d - head, handleArrow)
        canvas.drawLine(hx - d, hy - d, hx - d + head, hy - d, handleArrow)
        canvas.drawLine(hx - d, hy - d, hx - d, hy - d + head, handleArrow)
    }
}
