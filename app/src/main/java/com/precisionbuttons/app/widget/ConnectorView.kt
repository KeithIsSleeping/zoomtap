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
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(9f * density, 7f * density), 0f)
    }
    // Corners in a fixed order: TL, TR, BR, BL. Reused across draws.
    private val sx = FloatArray(4)
    private val sy = FloatArray(4)
    private val dx = FloatArray(4)
    private val dy = FloatArray(4)

    override fun onDraw(canvas: Canvas) {
        val links = provider()
        for (link in links) drawLink(canvas, link)
        // Keep the lines glued to boxes while they're dragged/resized. This view only exists in edit
        // mode, so the per-frame invalidate is bounded to that transient state.
        if (isAttachedToWindow && links.isNotEmpty()) postInvalidateOnAnimation()
    }

    private fun corners(r: RectF, xs: FloatArray, ys: FloatArray) {
        xs[0] = r.left; ys[0] = r.top       // TL
        xs[1] = r.right; ys[1] = r.top      // TR
        xs[2] = r.right; ys[2] = r.bottom   // BR
        xs[3] = r.left; ys[3] = r.bottom    // BL
    }

    private fun drawLink(canvas: Canvas, link: Link) {
        val s = link.src
        val d = link.dst
        val vx = d.centerX() - s.centerX()
        val vy = d.centerY() - s.centerY()
        if (vx * vx + vy * vy < 1f) return
        corners(s, sx, sy)
        corners(d, dx, dy)
        // Connect the two "silhouette" corners — those extreme along the axis perpendicular to the
        // centre-to-centre line — so the pair of lines never crosses and forms a clean trapezoid,
        // regardless of where the zone sits relative to its source. Both rects share orientation, so
        // the extreme source-corner indices are the matching zone-corner indices.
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
        paint.color = link.color
        canvas.drawLine(sx[iMin], sy[iMin], dx[iMin], dy[iMin], paint)
        canvas.drawLine(sx[iMax], sy[iMax], dx[iMax], dy[iMax], paint)
    }
}
