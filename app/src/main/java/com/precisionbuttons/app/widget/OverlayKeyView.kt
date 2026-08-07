package com.precisionbuttons.app.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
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
import android.widget.ImageView
import android.widget.TextView
import com.precisionbuttons.app.data.KeyStore
import com.precisionbuttons.app.model.KeyConfig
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
        fun onKeyPressed(config: KeyConfig, fx: Float, fy: Float)
        fun onKeyLongPressed(view: OverlayKeyView, config: KeyConfig)
        /** Normal-mode long-press: pass a real long-press through to the mapped point (fx/fy of body). */
        fun onKeyLongPressPassthrough(config: KeyConfig, fx: Float, fy: Float)
        fun onMoveBlockedWhileLocked()
        /** Pinch on a magnify zone: multiply its zoom by [factor] (the service clamps it). Live only. */
        fun onKeyZoomBy(view: OverlayKeyView, config: KeyConfig, factor: Float)
        /** Pinch ended: persist the zone's new zoom and refresh its source outline. */
        fun onKeyZoomCommit(view: OverlayKeyView, config: KeyConfig)
    }

    var listener: Listener? = null

    /** When true, the active profile is locked: dragging/resizing is blocked and notifies once. */
    var locked: Boolean = false
        set(value) {
            field = value
            // Hide resize handles while locked (they appear only in edit mode and when unlocked).
            val v = if (editMode && !value) VISIBLE else GONE
            cornerHandle.visibility = v
            rightHandle.visibility = v
            bottomHandle.visibility = v
        }

    var editMode: Boolean = false
        set(value) {
            field = value
            val v = if (value && !locked) VISIBLE else GONE
            cornerHandle.visibility = v
            rightHandle.visibility = v
            bottomHandle.visibility = v
            // Window geometry and body margins are constant across modes (see applyWindowGeometry),
            // so toggling edit only shows/hides handles — no resize/reposition, hence no jump.
            applyConfig()
        }

    private var wm: WindowManager? = null
    var params: WindowManager.LayoutParams? = null
        private set

    /**
     * When true this key renders as a magnification zone: the label is hidden and [magImage] shows a
     * zoomed image of the source region (fed by the service). A tap is mapped to the source point.
     */
    var magnifyMode: Boolean = false
        set(value) {
            field = value
            label.visibility = if (value) GONE else VISIBLE
            magImage.visibility = if (value) VISIBLE else GONE
            applyConfig()
        }

    /** Pushes the latest zoomed source crop into the zone (magnify mode). Null clears it. */
    fun setMagnified(bmp: Bitmap?) {
        magImage.setImageBitmap(bmp)
    }

    // Double-buffered destination bitmaps for the live/continuous crop, so the per-frame path draws
    // into a reused buffer instead of allocating a new bitmap every frame (which caused GC churn at
    // 30-60fps). Two buffers ping-pong: we always draw into the one the ImageView is NOT currently
    // showing, so recreating a buffer on a size change never touches the displayed one.
    private var magBuf0: Bitmap? = null
    private var magBuf1: Bitmap? = null
    private var magUseBuf0 = false

    /**
     * Returns a reusable [w]x[h] destination bitmap for the next magnify frame (alternating between
     * two buffers). Recreated only when the size changes. The caller draws into it and passes it to
     * [setMagnified]; the previously returned buffer stays valid (it's the one on screen).
     */
    fun acquireMagBuffer(w: Int, h: Int): Bitmap {
        magUseBuf0 = !magUseBuf0
        val cur = if (magUseBuf0) magBuf0 else magBuf1
        if (cur != null && !cur.isRecycled && cur.width == w && cur.height == h) return cur
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        if (magUseBuf0) { magBuf0 = b } else { magBuf1 = b }
        return b
    }

    private fun recycleMagBuffers() {
        magImage.setImageBitmap(null)
        magBuf0?.recycle(); magBuf0 = null
        magBuf1?.recycle(); magBuf1 = null
    }

    /**
     * The exact screen-space source rectangle the currently-shown magnified image was cropped from.
     * The service sets this each frame so a tap can be mapped through the very same rect that was
     * rendered (identical clamping/rounding), keeping the tap point pixel-aligned with what the user
     * sees. Null until the first frame is applied.
     */
    var magSourceRect: android.graphics.RectF? = null

    private val density = resources.displayMetrics.density
    private val minSizePx = (64 * density).toInt()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // In edit mode the window is grown by [edgePadPx] on every side and the button body is inset by
    // the same amount, so the resize arrows can straddle the body's border (half in, half out)
    // instead of sitting inside it. A larger pad = a larger *invisible* grab margin around the
    // (unchanged) body: the arrows are drawn at a fixed size centred in each handle (see
    // DoubleArrowDrawable), so enlarging the handles grows only the touch target, never the visible
    // indicator. handleCrossPx = 2*pad keeps each edge handle centred exactly on the body edge.
    private val edgePadPx = (18 * density).toInt()
    private val handleCrossPx = edgePadPx * 2
    private val handleLenPx = (50 * density).toInt()
    private val cornerBoxPx = edgePadPx * 2

    private val body = FrameLayout(context)
    private val label = TextView(context)
    // In magnify mode this shows a zoomed-in live-ish image of the zone's source region; the tap on
    // it is mapped back to the matching source point and dispatched for real. GONE otherwise.
    private val magImage = ImageView(context)
    // A small, semi-transparent corner chip naming the zone in magnify mode (the full-body [label]
    // would cover the zoomed image, so it's hidden then). Non-intrusive: top-left, wrap-content,
    // rounded translucent backing so it stays readable over any content without obscuring it.
    private val magLabel = TextView(context)
    private val magLabelBg = GradientDrawable()
    private val cornerHandle = View(context)
    private val rightHandle = View(context)
    private val bottomHandle = View(context)
    // Reused so [applyConfig] (called continuously while dragging customize sliders) mutates one
    // drawable instead of allocating a new one each frame.
    private val bodyBg = GradientDrawable()
    // Drawn as the body's FOREGROUND (on top of the magnified image) so the magnify pair-colour
    // border is visible over the opaque zoomed bitmap, which fills the body and would otherwise
    // cover a background stroke.
    private val magBorder = GradientDrawable().apply { setColor(0x00000000) }

    init {
        label.gravity = Gravity.CENTER
        label.includeFontPadding = false
        body.background = bodyBg
        // Reject touches that pass through another app's overlay sitting on top of this button, so
        // a malicious window can't trick the user into dispatching an accessibility tap (tapjacking).
        body.filterTouchesWhenObscured = true
        magImage.scaleType = ImageView.ScaleType.FIT_XY
        magImage.visibility = GONE
        body.addView(magImage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        body.addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Name chip for magnify zones: a centred, rounded translucent pill placed over the image.
        // Its edge position (bottom/top/centre) and visibility are set per-zone in applyConfig.
        magLabel.includeFontPadding = false
        magLabel.maxLines = 1
        magLabel.gravity = Gravity.CENTER
        magLabel.setTypeface(magLabel.typeface, android.graphics.Typeface.BOLD)
        magLabel.ellipsize = android.text.TextUtils.TruncateAt.END
        magLabel.visibility = GONE
        magLabelBg.cornerRadius = 999f
        magLabelBg.setColor(0xB3000000.toInt())
        magLabel.background = magLabelBg
        val chipPadH = (10 * density).toInt()
        val chipPadV = (4 * density).toInt()
        magLabel.setPadding(chipPadH, chipPadV, chipPadH, chipPadV)
        body.addView(
            magLabel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                val m = (6 * density).toInt()
                setMargins(m, m, m, m)
            }
        )
        // Body is always inset by edgePadPx so the window size is identical in run and edit mode
        // (handles occupy the inset only while editing) — toggling never resizes/moves the window.
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            setMargins(edgePadPx, edgePadPx, edgePadPx, edgePadPx)
        })

        addView(rightHandle, LayoutParams(handleCrossPx, handleLenPx, Gravity.END or Gravity.CENTER_VERTICAL))
        addView(bottomHandle, LayoutParams(handleLenPx, handleCrossPx, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        addView(cornerHandle, LayoutParams(cornerBoxPx, cornerBoxPx, Gravity.BOTTOM or Gravity.END))

        clipChildren = false
        clipToPadding = false
        // Deliver every pointer of a gesture to the single child that caught the first touch. Without
        // this, Android splits pointers across children by location, so a pinch whose second finger
        // lands on a resize handle (a sibling of the body) never reaches the body's ScaleGesture
        // detector — the zone just drags. First-touch-wins keeps the whole pinch on the body.
        isMotionEventSplittingEnabled = false
        listOf(cornerHandle, rightHandle, bottomHandle).forEach { it.visibility = GONE }
        // Handle arrow drawables are fixed (density only), so create them once here, not per applyConfig.
        rightHandle.background = DoubleArrowDrawable(DoubleArrowDrawable.Orientation.HORIZONTAL, density)
        bottomHandle.background = DoubleArrowDrawable(DoubleArrowDrawable.Orientation.VERTICAL, density)
        cornerHandle.background = DoubleArrowDrawable(DoubleArrowDrawable.Orientation.DIAGONAL, density)

        applyConfig()
        setupBodyTouch()
        setupResizeHandles()
    }

    /** Sizes/positions the overlay window: always grown by [edgePadPx] all round (constant size). */
    private fun applyWindowGeometry() {
        val lp = params ?: return
        val pad = edgePadPx
        // At 90/270 the button's width/height swap so it keeps the same physical shape (and so a
        // stacked pair keeps the same gap) when the device is rotated a quarter turn.
        val turned = quarterTurned()
        val w = if (turned) config.height else config.width
        val h = if (turned) config.width else config.height
        lp.width = w + 2 * pad
        lp.height = h + 2 * pad
        // Place the body by mapping its natural-frame CORNERS into screen space and taking the
        // top-left, rather than mapping the centre and subtracting half the size. Mapping the centre
        // rounds twice (config.width/2 then w/2 with integer division), so for odd-dimension zones
        // 2*floor(w/2) != w and the button lands ~1px off after a rotation. Mapping the actual
        // corners is exact, so a key stays on the same physical pixels across orientations.
        val (ax, ay) = pointNaturalToScreen(config.x, config.y)
        val (bx, by) = pointNaturalToScreen(config.x + config.width, config.y + config.height)
        lp.x = minOf(ax, bx) - pad
        lp.y = minOf(ay, by) - pad
        if (isAttachedToWindow) runCatching { wm?.updateViewLayout(this, lp) }
    }

    /** Re-applies the window geometry from [config]; used after a display rotation. */
    fun reapplyGeometry() = applyWindowGeometry()

    /**
     * The visible button body's frame in screen coordinates. The window is grown by [edgePadPx] on
     * every side (for the resize handles) and the body is inset by the same amount, so the window
     * frame ([params]) is larger than the visible button. Menus anchor to this rect so they sit flush
     * against the button body, not its padded window.
     */
    fun bodyScreenRect(): android.graphics.Rect {
        val lp = params
        val pad = edgePadPx
        val turned = quarterTurned()
        val w = if (turned) config.height else config.width
        val h = if (turned) config.width else config.height
        val x = (lp?.x ?: 0) + pad
        val y = (lp?.y ?: 0) + pad
        return android.graphics.Rect(x, y, x + w, y + h)
    }

    fun attach(windowManager: WindowManager, lp: WindowManager.LayoutParams) {
        wm = windowManager
        params = lp
    }

    // Positions in [config] (x/y) are stored in the device's natural (rotation-independent) frame.
    // These convert a point between that natural frame and the current display's screen coordinates,
    // so a key maps to the same physical spot in any orientation. Injected by the service (identity
    // until set). [quarterTurned] is true at 90/270 rotations, where the button's width/height swap
    // so it keeps its physical shape and spacing (a portrait-stacked pair stays a pair when rotated).
    var pointNaturalToScreen: (Int, Int) -> Pair<Int, Int> = { x, y -> x to y }
    var pointScreenToNatural: (Int, Int) -> Pair<Int, Int> = { x, y -> x to y }
    var quarterTurned: () -> Boolean = { false }

    fun applyConfig() {
        // Opacity is owned solely by [config.opacity] (applied as body.alpha below), so render the
        // fill fully opaque regardless of any alpha stored in the colour. This keeps a key's look in
        // sync with the customize panel's opacity slider, including older saved keys whose colour
        // carried a translucent alpha.
        // In magnify mode the zoomed image fills the body and the pair colour is shown by the
        // foreground border, so keep the background TRANSPARENT: a missing/absent frame then shows
        // nothing (see-through) instead of a solid colour block that looks like a bug. Plain buttons
        // still use their configured background colour.
        bodyBg.setColor(if (magnifyMode) 0x00000000 else (config.backgroundColor or 0xFF000000.toInt()))
        bodyBg.cornerRadius = config.cornerRadius * density
        // The magnified image (an opaque child filling the body) would cover a background stroke, so
        // in magnify mode the pair-colour border is drawn as the body's FOREGROUND (on top of the
        // image). Edit mode still gets the white background stroke; plain buttons get none.
        val pair = (if (config.targetColor != 0) config.targetColor else config.backgroundColor) or 0xFF000000.toInt()
        if (editMode) bodyBg.setStroke((2 * density).toInt(), 0xFFFFFFFF.toInt())
        else bodyBg.setStroke(0, 0)
        if (magnifyMode) {
            magBorder.cornerRadius = config.cornerRadius * density
            magBorder.setStroke((3 * density).toInt(), pair)
            body.foreground = magBorder
        } else {
            body.foreground = null
        }
        // Magnify zones render an opaque image, so keep the body fully opaque regardless of the
        // per-key opacity slider (which governs a plain button's translucency).
        body.alpha = if (magnifyMode) 1f else (config.opacity.coerceIn(15, 100)) / 100f
        label.text = config.label
        label.setTextColor(config.textColor)
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, config.textSize.toFloat())
        // Magnify-zone name chip: shown in magnify mode when the zone is named and its label isn't
        // Hidden. Position (bottom/top/centre) is per-zone; kept bold + translucent so it reads over
        // the zoomed content without dominating it.
        val name = config.label.trim()
        val pos = config.labelPosition
        if (magnifyMode && name.isNotEmpty() && pos != KeyConfig.Companion.LabelPosition.HIDDEN) {
            magLabel.text = name
            magLabel.setTextColor(0xFFFFFFFF.toInt())
            // More prominent than the old corner hint, but still capped so it never swamps a small zone.
            magLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, config.textSize.coerceIn(12, 20).toFloat())
            (magLabel.layoutParams as LayoutParams).apply {
                gravity = when (pos) {
                    KeyConfig.Companion.LabelPosition.TOP -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    KeyConfig.Companion.LabelPosition.CENTER -> Gravity.CENTER
                    else -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                }
                magLabel.layoutParams = this
            }
            magLabel.visibility = VISIBLE
        } else {
            magLabel.visibility = GONE
        }
        positionCornerHandle()
    }

    /**
     * Replaces this key's [config] and re-applies both its window size/position and visual style.
     * Used by the in-overlay customize panel to live-preview edits (name, colour, opacity, corner
     * radius, text size, and width/height) directly on the on-screen key.
     */
    fun updateFromConfig(newConfig: KeyConfig) {
        config = newConfig
        applyWindowGeometry()
        applyConfig()
    }

    // --- Resize handle styling ---
    // Compact double-headed arrows drawn centred in each handle (created once in init). The handle is
    // positioned so its centre sits on the body edge, so the arrow straddles the border to signal that
    // the whole edge is draggable: left/right on the right edge (width), up/down on the bottom edge
    // (height) and a diagonal in the corner (both). White stroke over a soft dark outline.

    // The body has rounded corners, so its visible border at 45° is pulled inward from the square
    // bounding corner by radius*(1 - 1/√2). Nudge the corner handle in by the same amount so the
    // diagonal arrow straddles the rounded edge instead of floating outside it.
    private fun positionCornerHandle() {
        val radiusPx = config.cornerRadius * density
        val inset = (radiusPx * (1f - 0.70710677f)).toInt().coerceIn(0, edgePadPx)
        (cornerHandle.layoutParams as LayoutParams).apply {
            setMargins(0, 0, inset, inset)
            cornerHandle.layoutParams = this
        }
    }

    /** A small double-headed arrow (white stroke + soft dark outline) centred in its bounds. */
    private class DoubleArrowDrawable(
        private val orientation: Orientation,
        density: Float
    ) : Drawable() {
        enum class Orientation { HORIZONTAL, VERTICAL, DIAGONAL }

        private val shaft = 20f * density
        private val head = 5f * density
        private val path = Path()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x80000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 4.5f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onBoundsChange(bounds: Rect) = rebuild(bounds)

        private fun rebuild(b: Rect) {
            path.reset()
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val half = shaft / 2f
            when (orientation) {
                Orientation.HORIZONTAL -> {
                    val l = cx - half; val r = cx + half
                    path.moveTo(l, cy); path.lineTo(r, cy)
                    path.moveTo(l + head, cy - head); path.lineTo(l, cy); path.lineTo(l + head, cy + head)
                    path.moveTo(r - head, cy - head); path.lineTo(r, cy); path.lineTo(r - head, cy + head)
                }
                Orientation.VERTICAL -> {
                    val t = cy - half; val btm = cy + half
                    path.moveTo(cx, t); path.lineTo(cx, btm)
                    path.moveTo(cx - head, t + head); path.lineTo(cx, t); path.lineTo(cx + head, t + head)
                    path.moveTo(cx - head, btm - head); path.lineTo(cx, btm); path.lineTo(cx + head, btm - head)
                }
                Orientation.DIAGONAL -> {
                    val d = half * 0.7071f
                    val x1 = cx - d; val y1 = cy - d; val x2 = cx + d; val y2 = cy + d
                    path.moveTo(x1, y1); path.lineTo(x2, y2)
                    path.moveTo(x2 - head, y2); path.lineTo(x2, y2); path.lineTo(x2, y2 - head)
                    path.moveTo(x1 + head, y1); path.lineTo(x1, y1); path.lineTo(x1, y1 + head)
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
    private var lockNotified = false
    // Touch position within the body (as a fraction) at ACTION_DOWN, so a long-press that fires from
    // a scheduled runnable can pass through to the matching point (esp. a magnify zone's source).
    private var downFx = 0.5f
    private var downFy = 0.5f
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private var longPressed = false

    // Pinch-to-zoom (magnify zones only): two fingers on a zone adjust its zoom. `scaling` is true
    // while a pinch is actively in progress; `pinchLatched` stays true for the rest of the touch
    // sequence so the leftover finger can't move/tap the zone after the pinch. Handled manually
    // (not ScaleGestureDetector) so there's no minimum-span threshold and the pinch takes over the
    // instant the second finger lands, overriding the edit-mode drag.
    private var scaling = false
    private var pinchLatched = false
    private var pinchLastDist = 0f

    /** Distance between the first two pointers (view-local px); 0 if fewer than two are down. */
    private fun pointerSpacing(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        val dx = e.getX(0) - e.getX(1)
        val dy = e.getY(0) - e.getY(1)
        return kotlin.math.hypot(dx, dy)
    }

    private fun setupBodyTouch() {
        body.setOnTouchListener { _, event ->
            // Ignore stray events after detach (e.g. profile switched mid-drag) so a released
            // drag can't persist the old key's geometry into the newly-active profile.
            if (!isAttachedToWindow) return@setOnTouchListener false
            val lp = params ?: return@setOnTouchListener false
            val masked = event.actionMasked
            if (masked == MotionEvent.ACTION_DOWN) { pinchLatched = false; scaling = false }
            // A second finger on a magnify zone starts a pinch that adjusts its zoom. Editing action
            // only: allowed in edit mode, and never on a locked profile. In normal mode a two-finger
            // touch does nothing here (so a stray second finger can't change the zoom while using it).
            if (magnifyMode && editMode && !locked) {
                when (masked) {
                    MotionEvent.ACTION_POINTER_DOWN -> if (event.pointerCount >= 2) {
                        scaling = true
                        pinchLatched = true
                        clearLongPress()
                        pinchLastDist = pointerSpacing(event)
                        return@setOnTouchListener true
                    }
                    MotionEvent.ACTION_MOVE -> if (scaling && event.pointerCount >= 2) {
                        val d = pointerSpacing(event)
                        if (d > 0f && pinchLastDist > 0f) {
                            listener?.onKeyZoomBy(this, config, d / pinchLastDist)
                        }
                        pinchLastDist = d
                        return@setOnTouchListener true
                    }
                    MotionEvent.ACTION_POINTER_UP -> if (scaling && event.pointerCount <= 2) {
                        scaling = false
                        listener?.onKeyZoomCommit(this, config)
                        return@setOnTouchListener true
                    }
                }
            }
            if (scaling || pinchLatched) {
                clearLongPress()
                if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
                    if (scaling) { scaling = false; listener?.onKeyZoomCommit(this, config) }
                    pinchLatched = false
                    moved = false
                    longPressed = false
                }
                return@setOnTouchListener true
            }
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    longPressed = false
                    lockNotified = false
                    downFx = if (body.width > 0) (event.x / body.width).coerceIn(0f, 1f) else 0.5f
                    downFy = if (body.height > 0) (event.y / body.height).coerceIn(0f, 1f) else 0.5f
                    scheduleLongPress()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        moved = true
                        clearLongPress()
                    }
                    if (editMode && moved && !longPressed) {
                        if (locked) {
                            if (!lockNotified) { lockNotified = true; listener?.onMoveBlockedWhileLocked() }
                        } else {
                            lp.x = startX + dx
                            lp.y = startY + dy
                            runCatching { wm?.updateViewLayout(this, lp) }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    clearLongPress()
                    when {
                        longPressed -> Unit
                        editMode -> {
                            if (moved && !locked) {
                                // Convert the dragged window position (screen space) back into the
                                // natural-frame top-left we persist. Account for the W/H swap at 90/270.
                                val turned = quarterTurned()
                                val sw = if (turned) config.height else config.width
                                val sh = if (turned) config.width else config.height
                                val cxs = lp.x + edgePadPx + sw / 2
                                val cys = lp.y + edgePadPx + sh / 2
                                val (ncx, ncy) = pointScreenToNatural(cxs, cys)
                                config.x = ncx - config.width / 2
                                config.y = ncy - config.height / 2
                                listener?.onConfigChanged(this, config)
                            }
                        }
                        else -> {
                            // Normal mode: a release on the button is a tap even with a little finger
                            // movement (a fast tap often drifts past touch-slop). Only a release that
                            // has wandered well off the button — a deliberate swipe — is ignored, so
                            // quick repeated/alternating taps are never dropped.
                            val m = touchSlop * 2
                            val inside = event.x >= -m && event.y >= -m &&
                                event.x <= body.width + m && event.y <= body.height + m
                            if (inside) {
                                // Tap position as a fraction of the body, so a magnify zone can map
                                // it back to the matching point in its source region.
                                val fx = if (body.width > 0) (event.x / body.width).coerceIn(0f, 1f) else 0.5f
                                val fy = if (body.height > 0) (event.y / body.height).coerceIn(0f, 1f) else 0.5f
                                listener?.onKeyPressed(config, fx, fy)
                                vibrate()
                            }
                        }
                    }
                    longPressed = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    clearLongPress()
                    longPressed = false
                    true
                }
                else -> false
            }
        }
    }

    /**
     * A press held in place (without dragging) behaves differently by mode:
     *  - Edit mode: opens the key's action menu (the core editing action). Unchanged.
     *  - Normal mode: passes a real long-press through to the mapped point (a magnify zone's source
     *    point, or a plain key's tap target) — the long-press analogue of the tap pass-through. It
     *    never enters edit mode or opens a menu in normal mode.
     * The release that follows is suppressed by [longPressed] so it never also fires a tap.
     */
    private fun scheduleLongPress() {
        clearLongPress()
        postDelayed(longPressAction, longPressTimeout)
    }

    // Single reused runnable (avoids allocating one per press). Reads live fields when it fires.
    private val longPressAction = Runnable {
        // Guard against firing after the view was detached (e.g. profile switch / rotation
        // while the finger is still down), which would act on a stale/zero position.
        if (!moved && isAttachedToWindow) {
            longPressed = true
            vibrate()
            if (editMode) {
                listener?.onKeyLongPressed(this, config)
            } else {
                listener?.onKeyLongPressPassthrough(config, downFx, downFy)
            }
        }
    }

    private fun clearLongPress() {
        removeCallbacks(longPressAction)
    }

    override fun onDetachedFromWindow() {
        clearLongPress()
        recycleMagBuffers()
        super.onDetachedFromWindow()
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
            if (locked) {
                if (event.action == MotionEvent.ACTION_DOWN) listener?.onMoveBlockedWhileLocked()
                return@setOnTouchListener true
            }
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    resizeDownX = event.rawX
                    resizeDownY = event.rawY
                    resizeStartW = config.width
                    resizeStartH = config.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    // The window is grown by [edgePadPx]; at 90/270 the on-screen width maps to
                    // config.height and on-screen height to config.width (see applyWindowGeometry),
                    // so write the drag to the axis that will actually render — otherwise the size
                    // "jumps" on the next reapplyGeometry (rotation, or an add/duplicate reload).
                    val turned = quarterTurned()
                    val startHoriz = if (turned) resizeStartH else resizeStartW
                    val startVert = if (turned) resizeStartW else resizeStartH
                    if (changeW) {
                        val horiz = max(minSizePx, startHoriz + (event.rawX - resizeDownX).toInt())
                        if (turned) config.height = horiz else config.width = horiz
                        lp.width = horiz + 2 * edgePadPx
                    }
                    if (changeH) {
                        val vert = max(minSizePx, startVert + (event.rawY - resizeDownY).toInt())
                        if (turned) config.width = vert else config.height = vert
                        lp.height = vert + 2 * edgePadPx
                    }
                    runCatching { wm?.updateViewLayout(this, lp) }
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

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun vibrate() {
        if (!KeyStore.isHapticsEnabled(context)) return
        vibrator?.vibrate(VibrationEffect.createOneShot(20, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}
