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

    // Corners in a fixed order: TL, TR, BR, BL. Reused across draws.
    private val sx = FloatArray(4)
    private val sy = FloatArray(4)
    private val dx = FloatArray(4)
    private val dy = FloatArray(4)

    private fun corners(r: RectF, xs: FloatArray, ys: FloatArray) {
        xs[0] = r.left; ys[0] = r.top       // TL
        xs[1] = r.right; ys[1] = r.top      // TR
        xs[2] = r.right; ys[2] = r.bottom   // BR
        xs[3] = r.left; ys[3] = r.bottom    // BL
    }

    /**
     * Draws TWO thin lines linking the source box to its zone, corner-to-corner — like a matplotlib
     * inset connector. We pick the two "silhouette" corners of the source (the pair extreme along the
     * axis perpendicular to the centre-to-centre line) and connect each to the matching corner of the
     * zone; both rects share orientation, so those are the same corner indices. This forms a clean,
     * non-crossing cone at any relative position. Kept subtle (thin, faint, fine dashes).
     */
    private fun drawLink(canvas: Canvas, link: Link) {
        val s = link.src
        val d = link.dst
        val vx = d.centerX() - s.centerX()
        val vy = d.centerY() - s.centerY()
        if (vx * vx + vy * vy < 1f) return
        corners(s, sx, sy)
        corners(d, dx, dy)
        // Silhouette corners: extreme projections onto the normal (-vy, vx) of the connection axis.
        val nx = -vy
        val ny = vx
        var iMin = 0
        var iMax = 0
        var pMin = Float.MAX_VALUE
        var pMax = -Float.MAX_VALUE
        for (i in 0..3) {
            val p = sx[i] * nx + sy[i] * ny
            if (p < pMin) { pMin = p; iMin = i }
            if (p > pMax) { pMax = p; iMax = i }
        }
        paint.color = (link.color and 0x00FFFFFF) or (0xB0 shl 24)
        canvas.drawLine(sx[iMin], sy[iMin], dx[iMin], dy[iMin], paint)
        canvas.drawLine(sx[iMax], sy[iMax], dx[iMax], dy[iMax], paint)
    }
}
