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

    // The view's origin on screen. The box windows report absolute screen coordinates, but this
    // full-screen overlay's content can be inset (e.g. below the status bar), so we translate by
    // -origin to make screen-space drawing land correctly. Reused each draw.
    private val originOnScreen = IntArray(2)

    override fun onDraw(canvas: Canvas) {
        val links = provider()
        if (links.isEmpty()) return
        canvas.save()
        // Map absolute screen coordinates (what the box windows use) into this view's canvas, in case
        // the overlay window's content origin isn't at screen (0,0) (status-bar/cutout inset).
        getLocationOnScreen(originOnScreen)
        canvas.translate(-originOnScreen[0].toFloat(), -originOnScreen[1].toFloat())
        // Render the lines UNDER every box: clip out each source box and zone rect so a line is only
        // painted in the gaps between boxes (it appears to pass behind them, not over them). Even
        // though this connector window sits on top, the clip makes the lines tuck under our elements.
        for (link in links) {
            canvas.clipOutRect(link.src)
            canvas.clipOutRect(link.dst)
        }
        for (link in links) drawLink(canvas, link)
        canvas.restore()
        // Keep the lines glued to boxes while they're dragged/resized. This view only exists in edit
        // mode, so the per-frame invalidate is bounded to that transient state.
        if (isAttachedToWindow) postInvalidateOnAnimation()
    }

    // Scratch buffers for the 8 corner points (4 source + 4 zone) and the convex-hull walk. Reused
    // each draw so the edit-mode 60fps redraw allocates nothing.
    private val ptX = FloatArray(8)
    private val ptY = FloatArray(8)
    private val ptSrc = BooleanArray(8)   // true = source-box corner, false = zone corner
    private val order = IntArray(8)
    private val hull = IntArray(9)

    private fun setCorners(base: Int, r: RectF, isSrc: Boolean) {
        // TL, TR, BR, BL
        ptX[base] = r.left;  ptY[base] = r.top;    ptSrc[base] = isSrc
        ptX[base + 1] = r.right; ptY[base + 1] = r.top;    ptSrc[base + 1] = isSrc
        ptX[base + 2] = r.right; ptY[base + 2] = r.bottom; ptSrc[base + 2] = isSrc
        ptX[base + 3] = r.left;  ptY[base + 3] = r.bottom; ptSrc[base + 3] = isSrc
    }

    private fun cross(o: Int, a: Int, b: Int): Float =
        (ptX[a] - ptX[o]) * (ptY[b] - ptY[o]) - (ptY[a] - ptY[o]) * (ptX[b] - ptX[o])

    /**
     * Draws the TWO outer-tangent lines linking the source box to its zone — the two edges of the
     * convex hull of the two rectangles that bridge from a source corner to a zone corner. These are
     * exactly the corner-to-corner lines that hug the outside: they never cross either box and never
     * cross each other, at any relative position (diagonal, side-by-side, stacked). Subtle styling.
     */
    private fun drawLink(canvas: Canvas, link: Link) {
        setCorners(0, link.src, true)
        setCorners(4, link.dst, false)
        // Order the 8 points by (x, then y) via a tiny insertion sort into `order`.
        for (i in 0 until 8) order[i] = i
        for (i in 1 until 8) {
            val v = order[i]
            var j = i - 1
            while (j >= 0 && (ptX[order[j]] > ptX[v] ||
                    (ptX[order[j]] == ptX[v] && ptY[order[j]] > ptY[v]))) {
                order[j + 1] = order[j]; j--
            }
            order[j + 1] = v
        }
        // Andrew's monotone chain → CCW hull vertices in `hull` (count = hn).
        var k = 0
        for (idx in 0 until 8) {
            val p = order[idx]
            while (k >= 2 && cross(hull[k - 2], hull[k - 1], p) <= 0f) k--
            hull[k++] = p
        }
        val lower = k + 1
        for (idx in 6 downTo 0) {
            val p = order[idx]
            while (k >= lower && cross(hull[k - 2], hull[k - 1], p) <= 0f) k--
            hull[k++] = p
        }
        val hn = k - 1 // last point repeats the first
        if (hn < 2) return
        paint.color = (link.color and 0x00FFFFFF) or (0xB0 shl 24)
        // A hull edge that goes from a source corner to a zone corner (or vice-versa) is a tangent.
        for (i in 0 until hn) {
            val a = hull[i]
            val b = hull[(i + 1) % hn]
            if (ptSrc[a] != ptSrc[b]) {
                canvas.drawLine(ptX[a], ptY[a], ptX[b], ptY[b], paint)
            }
        }
    }
}
