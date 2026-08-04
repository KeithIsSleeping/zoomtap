package com.precisionbuttons.app.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Full-screen, non-touchable overlay that draws dotted "zoom indicator" lines linking each
 * magnification source box to its paired clickable zone — like the connector lines a matplotlib
 * inset draws between a region and its zoomed axes — so in edit mode it's obvious which source
 * feeds which zone. Shown only while editing; the lines are read live each draw so they stay glued
 * to the boxes as they're dragged or resized.
 */
@SuppressLint("ViewConstructor")
class ConnectorView(context: Context) : View(context) {

    /** One source→zone pairing to connect. [src]/[dst] are screen-space rects (same coordinate space). */
    class Link(val src: RectF, val dst: RectF, val color: Int)

    /** Supplies the current links each draw, read live so the lines track boxes as they move. */
    var provider: () -> List<Link> = { emptyList() }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 6f * density), 0f)
    }

    override fun onDraw(canvas: Canvas) {
        val links = provider()
        for (link in links) drawLink(canvas, link)
        // Keep the lines glued to boxes while they're dragged/resized. This view only exists in edit
        // mode, so the per-frame invalidate is bounded to that transient state.
        if (isAttachedToWindow && links.isNotEmpty()) postInvalidateOnAnimation()
    }

    /**
     * Draws ONE subtle line per pair, spanning only the gap between the source box and its zone: we
     * take the centre-to-centre direction and clip the segment to each rect's boundary, so the line
     * starts at the edge of the source and ends at the edge of the zone (never crossing over either
     * box's interior). One thin, semi-transparent line keeps it readable even with several pairs.
     */
    private fun drawLink(canvas: Canvas, link: Link) {
        val s = link.src
        val d = link.dst
        val cx1 = s.centerX(); val cy1 = s.centerY()
        val cx2 = d.centerX(); val cy2 = d.centerY()
        val dx = cx2 - cx1; val dy = cy2 - cy1
        if (dx * dx + dy * dy < 1f) return
        // Exit point on the source-box boundary toward the zone.
        val s1 = boundaryScale(s.width() / 2f, s.height() / 2f, dx, dy)
        val startX = cx1 + dx * s1; val startY = cy1 + dy * s1
        // Entry point on the zone boundary from the source side.
        val s2 = boundaryScale(d.width() / 2f, d.height() / 2f, dx, dy)
        val endX = cx2 - dx * s2; val endY = cy2 - dy * s2
        // If the two boundary points have crossed, the boxes overlap/abut — no gap to draw.
        val gx = endX - startX; val gy = endY - startY
        if (gx * dx + gy * dy <= 0f) return
        paint.color = (link.color and 0x00FFFFFF) or (0xB0 shl 24)
        canvas.drawLine(startX, startY, endX, endY, paint)
    }

    /**
     * Fraction of the centre→direction vector at which it exits an axis-aligned rect with the given
     * half-extents (so centre + scale*(dx,dy) lands on the rect's boundary).
     */
    private fun boundaryScale(hw: Float, hh: Float, dx: Float, dy: Float): Float {
        val tx = if (dx != 0f) hw / kotlin.math.abs(dx) else Float.MAX_VALUE
        val ty = if (dy != 0f) hh / kotlin.math.abs(dy) else Float.MAX_VALUE
        return minOf(tx, ty)
    }
}
