package com.precisionbuttons.app.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * The conventional "grip" drag affordance: two short columns of dots that signal the attached
 * element can be dragged. It fills its container's height and draws the dots vertically centred, so
 * it reads as a left-aligned grip column next to the toolbar's buttons.
 */
class DragHandleView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD8D8D8.toInt()
    }

    private val rows = 4
    private val dotRadius = dp(1.6f)
    private val colGap = dp(6f)
    private val rowGap = dp(6f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val totalHeight = (rows - 1) * rowGap
        val startY = height / 2f - totalHeight / 2f
        val leftX = cx - colGap / 2f
        val rightX = cx + colGap / 2f
        for (i in 0 until rows) {
            val y = startY + i * rowGap
            canvas.drawCircle(leftX, y, dotRadius, dotPaint)
            canvas.drawCircle(rightX, y, dotRadius, dotPaint)
        }
    }
}
