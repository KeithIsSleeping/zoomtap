package com.screenkeys.app.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.screenkeys.app.model.KeyConfig
import kotlin.math.abs
import kotlin.math.max

/**
 * A single on-screen key rendered in its own overlay window.
 *
 * Normal mode: the key is stationary; a tap fires [Listener.onKeyPressed].
 * Edit mode: the key body can be dragged to reposition and a bottom-right handle resizes it.
 * Any move/resize is reported through [Listener.onConfigChanged] so it can be persisted.
 */
@SuppressLint("ClickableViewAccessibility")
class OverlayKeyView(
    context: Context,
    var config: KeyConfig
) : FrameLayout(context) {

    interface Listener {
        fun onConfigChanged(view: OverlayKeyView, config: KeyConfig)
        fun onKeyPressed(config: KeyConfig)
    }

    var listener: Listener? = null

    var editMode: Boolean = false
        set(value) {
            field = value
            val v = if (value) VISIBLE else GONE
            cornerHandle.visibility = v
            rightHandle.visibility = v
            bottomHandle.visibility = v
            applyConfig()
        }

    private var wm: WindowManager? = null
    var params: WindowManager.LayoutParams? = null
        private set

    private val density = resources.displayMetrics.density
    private val minSizePx = (64 * density).toInt()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val cornerTouchPx = (38 * density).toInt()
    private val edgeThickTouchPx = (34 * density).toInt()
    private val edgeLongTouchPx = (46 * density).toInt()

    private val label = TextView(context)
    private val cornerHandle = View(context)
    private val rightHandle = View(context)
    private val bottomHandle = View(context)

    init {
        label.gravity = Gravity.CENTER
        label.includeFontPadding = false
        addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        addView(rightHandle, LayoutParams(edgeLongTouchPx, edgeThickTouchPx, Gravity.END or Gravity.CENTER_VERTICAL))
        addView(bottomHandle, LayoutParams(edgeThickTouchPx, edgeLongTouchPx, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        addView(cornerHandle, LayoutParams(cornerTouchPx, cornerTouchPx, Gravity.BOTTOM or Gravity.END))

        clipChildren = false
        clipToPadding = false
        listOf(cornerHandle, rightHandle, bottomHandle).forEach {
            it.visibility = GONE
        }

        applyConfig()
        setupBodyTouch()
        setupResizeHandles()
    }

    fun attach(windowManager: WindowManager, lp: WindowManager.LayoutParams) {
        wm = windowManager
        params = lp
    }

    fun applyConfig() {
        background = GradientDrawable().apply {
            setColor(config.backgroundColor)
            cornerRadius = config.cornerRadius * density
            if (editMode) setStroke((2 * density).toInt(), 0xFFFFFFFF.toInt())
        }
        alpha = (config.opacity.coerceIn(15, 100)) / 100f
        label.text = config.label
        label.setTextColor(config.textColor)
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, config.textSize.toFloat())
        styleHandles()
    }

    // --- Resize handle styling ---
    // Each handle is a clean double-headed arrow pointing along its resize axis: a left/right arrow
    // on the right edge (width), an up/down arrow on the bottom edge (height) and a diagonal arrow
    // in the corner (both). Drawn white with a soft dark outline so they read on any button colour.
    private fun styleHandles() {
        rightHandle.background = DoubleArrowDrawable(DoubleArrowDrawable.Orientation.HORIZONTAL, density)
        bottomHandle.background = DoubleArrowDrawable(DoubleArrowDrawable.Orientation.VERTICAL, density)
        cornerHandle.background = DoubleArrowDrawable(DoubleArrowDrawable.Orientation.DIAGONAL, density)
    }

    /** A crisp double-headed arrow (white stroke + soft dark outline) used for the resize handles. */
    private class DoubleArrowDrawable(
        private val orientation: Orientation,
        density: Float
    ) : Drawable() {
        enum class Orientation { HORIZONTAL, VERTICAL, DIAGONAL }

        private val head = 7f * density
        private val inset = 6f * density
        private val path = Path()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x70000000
            style = Paint.Style.STROKE
            strokeWidth = 5.5f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onBoundsChange(bounds: Rect) = rebuild(bounds)

        private fun rebuild(b: Rect) {
            path.reset()
            val l = b.left + inset
            val t = b.top + inset
            val r = b.right - inset
            val btm = b.bottom - inset
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            when (orientation) {
                Orientation.HORIZONTAL -> {
                    path.moveTo(l, cy); path.lineTo(r, cy)
                    path.moveTo(l + head, cy - head); path.lineTo(l, cy); path.lineTo(l + head, cy + head)
                    path.moveTo(r - head, cy - head); path.lineTo(r, cy); path.lineTo(r - head, cy + head)
                }
                Orientation.VERTICAL -> {
                    path.moveTo(cx, t); path.lineTo(cx, btm)
                    path.moveTo(cx - head, t + head); path.lineTo(cx, t); path.lineTo(cx + head, t + head)
                    path.moveTo(cx - head, btm - head); path.lineTo(cx, btm); path.lineTo(cx + head, btm - head)
                }
                Orientation.DIAGONAL -> {
                    path.moveTo(l, t); path.lineTo(r, btm)
                    path.moveTo(l + head, t); path.lineTo(l, t); path.lineTo(l, t + head)
                    path.moveTo(r - head, btm); path.lineTo(r, btm); path.lineTo(r, btm - head)
                }
            }
        }

        override fun draw(canvas: Canvas) {
            if (path.isEmpty) rebuild(bounds)
            canvas.drawPath(path, outline)
            canvas.drawPath(path, fill)
        }

        override fun setAlpha(alpha: Int) {
            fill.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fill.colorFilter = colorFilter
        }

        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    // --- Dragging the key body ---
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var moved = false

    private fun setupBodyTouch() {
        setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                    if (editMode && moved) {
                        lp.x = startX + dx
                        lp.y = startY + dy
                        wm?.updateViewLayout(this, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (!editMode) {
                            vibrate()
                            listener?.onKeyPressed(config)
                        }
                    } else if (editMode) {
                        config.x = lp.x
                        config.y = lp.y
                        listener?.onConfigChanged(this, config)
                    }
                    true
                }
                else -> false
            }
        }
    }

    // --- Resizing via edge/corner handles ---
    private var resizeStartW = 0
    private var resizeStartH = 0
    private var resizeDownX = 0f
    private var resizeDownY = 0f

    private fun setupResizeHandles() {
        attachResize(cornerHandle, changeW = true, changeH = true)
        attachResize(rightHandle, changeW = true, changeH = false)
        attachResize(bottomHandle, changeW = false, changeH = true)
    }

    private fun attachResize(handle: View, changeW: Boolean, changeH: Boolean) {
        handle.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            if (!editMode) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    resizeDownX = event.rawX
                    resizeDownY = event.rawY
                    resizeStartW = config.width
                    resizeStartH = config.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (changeW) {
                        val w = max(minSizePx, resizeStartW + (event.rawX - resizeDownX).toInt())
                        config.width = w
                        lp.width = w
                    }
                    if (changeH) {
                        val h = max(minSizePx, resizeStartH + (event.rawY - resizeDownY).toInt())
                        config.height = h
                        lp.height = h
                    }
                    wm?.updateViewLayout(this, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    listener?.onConfigChanged(this, config)
                    true
                }
                else -> false
            }
        }
    }

    private fun vibrate() {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        vibrator?.vibrate(VibrationEffect.createOneShot(20, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}
