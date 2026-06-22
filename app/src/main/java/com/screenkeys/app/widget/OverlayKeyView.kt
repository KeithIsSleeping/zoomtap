package com.screenkeys.app.widget

import android.annotation.SuppressLint
import android.content.Context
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
    private val handleSizePx = (28 * density).toInt()
    private val edgeThickPx = (18 * density).toInt()
    private val edgeLongPx = (52 * density).toInt()

    private val label = TextView(context)
    private val cornerHandle = View(context)
    private val rightHandle = View(context)
    private val bottomHandle = View(context)

    init {
        label.gravity = Gravity.CENTER
        label.includeFontPadding = false
        addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        addView(rightHandle, LayoutParams(edgeThickPx, edgeLongPx, Gravity.END or Gravity.CENTER_VERTICAL))
        addView(bottomHandle, LayoutParams(edgeLongPx, edgeThickPx, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        addView(cornerHandle, LayoutParams(handleSizePx, handleSizePx, Gravity.BOTTOM or Gravity.END))

        listOf(cornerHandle, rightHandle, bottomHandle).forEach {
            it.background = GradientDrawable().apply {
                setColor(0xCCFFFFFF.toInt())
                cornerRadius = 6 * density
                setStroke((1 * density).toInt(), 0x66000000)
            }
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
