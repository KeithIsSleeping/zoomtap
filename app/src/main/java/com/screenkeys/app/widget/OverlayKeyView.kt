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
            handle.visibility = if (value) VISIBLE else GONE
            applyConfig()
        }

    private var wm: WindowManager? = null
    var params: WindowManager.LayoutParams? = null
        private set

    private val density = resources.displayMetrics.density
    private val minSizePx = (64 * density).toInt()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handleSizePx = (28 * density).toInt()

    private val label = TextView(context)
    private val handle = View(context)

    init {
        label.gravity = Gravity.CENTER
        label.includeFontPadding = false
        addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        addView(
            handle,
            LayoutParams(handleSizePx, handleSizePx, Gravity.BOTTOM or Gravity.END)
        )
        handle.setBackgroundColor(0xAAFFFFFF.toInt())
        handle.visibility = GONE

        applyConfig()
        setupBodyTouch()
        setupHandleTouch()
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

    // --- Resizing via the corner handle ---
    private var resizeStartSize = 0
    private var resizeDownX = 0f
    private var resizeDownY = 0f

    private fun setupHandleTouch() {
        handle.setOnTouchListener { _, event ->
            val lp = params ?: return@setOnTouchListener false
            if (!editMode) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    resizeDownX = event.rawX
                    resizeDownY = event.rawY
                    resizeStartSize = config.size
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = max(event.rawX - resizeDownX, event.rawY - resizeDownY).toInt()
                    val newSize = max(minSizePx, resizeStartSize + delta)
                    config.size = newSize
                    lp.width = newSize
                    lp.height = newSize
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
