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

    /** Half-extent of the square corner hit area (used by the service to pick drag vs resize). */
    val handleRadius = 20f * density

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

    private fun boxRect(): RectF = RectF(pad, pad, width - pad, height - pad)

    /** True if a local point falls in the bottom-right resize handle (only meaningful while editing). */
    fun inResizeHandle(x: Float, y: Float): Boolean {
        if (!editing) return false
        val r = boxRect()
        return x >= r.right - handleRadius && x <= r.right + handleRadius &&
            y >= r.bottom - handleRadius && y <= r.bottom + handleRadius
    }

    override fun onDraw(canvas: Canvas) {
        val r = boxRect()
        val c = color or 0xFF000000.toInt()
        // Faint tint of the pair colour so the region reads even over busy content, plus a solid
        // outline in the pair colour.
        fillPaint.color = (c and 0x00FFFFFF) or (0x22 shl 24)
        strokePaint.color = c
        canvas.drawRoundRect(r, cornerRadius, cornerRadius, fillPaint)
        canvas.drawRoundRect(r, cornerRadius, cornerRadius, strokePaint)

        if (!editing) return

        // Corner resize handle straddling the bottom-right corner.
        handlePaint.color = c
        val hx = r.right
        val hy = r.bottom
        canvas.drawCircle(hx, hy, handleRadius, handlePaint)
        val d = handleRadius * 0.42f
        val head = d * 0.5f
        // Diagonal double-arrow suggesting resize.
        canvas.drawLine(hx - d, hy - d, hx + d, hy + d, handleArrow)
        canvas.drawLine(hx + d, hy + d, hx + d - head, hy + d, handleArrow)
        canvas.drawLine(hx + d, hy + d, hx + d, hy + d - head, handleArrow)
        canvas.drawLine(hx - d, hy - d, hx - d + head, hy - d, handleArrow)
        canvas.drawLine(hx - d, hy - d, hx - d, hy - d + head, handleArrow)
    }
}
