package com.screenkeys.app.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.screenkeys.app.MainActivity
import com.screenkeys.app.R
import com.screenkeys.app.data.KeyStore
import com.screenkeys.app.databinding.DialogKeyEditorBinding
import com.screenkeys.app.model.KeyConfig
import com.screenkeys.app.widget.DragHandleView
import com.screenkeys.app.widget.OverlayKeyView
import com.screenkeys.app.widget.TargetCrosshairView
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max

/**
 * Foreground service that renders the on-screen keys and a floating control handle on top of
 * every other app. Receives commands through intent actions (see companion constants).
 */
@SuppressLint("ClickableViewAccessibility")
class OverlayService : Service(), OverlayKeyView.Listener {

    private lateinit var wm: WindowManager
    private val keyViews = mutableListOf<OverlayKeyView>()
    private val tempEditIds = mutableSetOf<String>()
    private var controlHandle: TextView? = null
    private var controlHandleParams: WindowManager.LayoutParams? = null
    private var handleAnimator: ValueAnimator? = null
    private var handleOnRight = false
    private var handleY = 0
    private var dismissScrim: View? = null
    private var dismissScrimParams: WindowManager.LayoutParams? = null
    private var editMode = false
    private var injecting = false
    private var hidden = false
    private var restoreHandle: TextView? = null
    private var restoreHandleParams: WindowManager.LayoutParams? = null

    private var recordingKeyId: String? = null
    private var recordBar: View? = null
    private var captureLayer: View? = null

    private val targetMarkers = mutableListOf<TargetMarker>()
    private val viewMarkers = mutableListOf<View>()
    private var editToolbar: View? = null
    private var keyMenu: View? = null
    private var customizePanel: View? = null

    // The edge control handle is a drawer: a thin tab flush to the screen edge that widens
    // (anchored to that edge) into an expanded tab while editing, then collapses back into the side.
    private val handleCollapsedW get() = (20 * resources.displayMetrics.density).toInt()
    private val handleExpandedW get() = (52 * resources.displayMetrics.density).toInt()
    private val handleH get() = (72 * resources.displayMetrics.density).toInt()

    private class TargetMarker(
        val view: TargetCrosshairView,
        val lp: WindowManager.LayoutParams,
        val config: KeyConfig,
        val size: Int
    )

    private var activeMarker: TargetMarker? = null
    private var markerDownX = 0f
    private var markerDownY = 0f
    private var markerStartX = 0
    private var markerStartY = 0
    private var markerMoved = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        isRunning = true
        instance = this
        startInForeground()
        addDismissScrim()
        addControlHandle()
        reloadKeys()
        pendingEdit?.let {
            enterKeyEdit(it)
            pendingEdit = null
        }
        pendingRecord?.let {
            startRecording(it)
            pendingRecord = null
        }
        if (pendingEnterEdit) {
            setEditMode(true)
            pendingEnterEdit = false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH -> reloadKeys()
            ACTION_TOGGLE_EDIT -> setEditMode(!editMode)
            ACTION_ENTER_EDIT -> {
                if (hidden) setHidden(false)
                reloadKeys()
                setEditMode(true)
            }
            ACTION_OPEN -> openApp()
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The screen dimensions change on rotation (e.g. games that force landscape). Re-clamp every
        // overlay into the new bounds so keys saved in one orientation aren't left off-screen in
        // another. The control handle is posted as well to catch the settled display metrics.
        relayoutWithinBounds()
        controlHandle?.post {
            relayoutWithinBounds()
            applyHandleAppearance()
            refreshTargetMarkers()
            refreshViewMarkers()
        }
    }

    override fun onDestroy() {
        cleanupRecordViews()
        removeKeyMenu()
        removeCustomizePanel()
        removeTargetMarkers()
        removeViewMarkers()
        editToolbar?.let { runCatching { wm.removeView(it) } }
        editToolbar = null
        removeRestoreHandle()
        removeAllKeyViews()
        controlHandle?.let { runCatching { wm.removeView(it) } }
        controlHandle = null
        controlHandleParams = null
        dismissScrim?.let { runCatching { wm.removeView(it) } }
        dismissScrim = null
        dismissScrimParams = null
        isRunning = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    // --- Keys -----------------------------------------------------------------

    private fun reloadKeys() {
        injecting = false
        removeAllKeyViews()
        KeyStore.load(this).filter { it.enabled }.forEach { addKeyView(it) }
        setEditMode(editMode)
        if (hidden) keyViews.forEach { it.visibility = View.GONE }
    }

    /** Returns the current display size in pixels for the active rotation. */
    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    /**
     * Clamps every overlay so it stays fully on screen in the current orientation. Key views are
     * positioned from their saved config (the stored position is never mutated, so rotating back
     * restores the original layout); the control handle is clamped from its live position.
     */
    private fun relayoutWithinBounds() {
        val (sw, sh) = screenSize()
        keyViews.forEach { v ->
            val lp = v.params ?: return@forEach
            lp.x = v.config.x.coerceIn(0, max(0, sw - lp.width))
            lp.y = v.config.y.coerceIn(0, max(0, sh - lp.height))
            runCatching { wm.updateViewLayout(v, lp) }
        }
        val handle = controlHandle
        val handleLp = controlHandleParams
        if (handle != null && handleLp != null) {
            handleLp.x = handleLp.x.coerceIn(0, max(0, sw - handleLp.width))
            handleLp.y = handleLp.y.coerceIn(0, max(0, sh - handleLp.height))
            runCatching { wm.updateViewLayout(handle, handleLp) }
        }
        val pill = restoreHandle
        val pillLp = restoreHandleParams
        if (pill != null && pillLp != null) {
            pillLp.x = if (handleOnRight) sw - pillLp.width else 0
            pillLp.y = handleY.coerceIn(0, max(0, sh - pillLp.height))
            runCatching { wm.updateViewLayout(pill, pillLp) }
        }
    }

    private fun addKeyView(config: KeyConfig) {
        val view = OverlayKeyView(this, config)
        val (sw, sh) = screenSize()
        val lp = WindowManager.LayoutParams(
            config.width,
            config.height,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = config.x.coerceIn(0, max(0, sw - config.width))
            y = config.y.coerceIn(0, max(0, sh - config.height))
        }
        view.attach(wm, lp)
        view.listener = this
        view.editMode = editMode
        runCatching { wm.addView(view, lp) }
        keyViews.add(view)
    }

    private fun removeAllKeyViews() {
        keyViews.forEach { runCatching { wm.removeView(it) } }
        keyViews.clear()
    }

    override fun onConfigChanged(view: OverlayKeyView, config: KeyConfig) {
        KeyStore.upsert(this, config)
    }

    /**
     * Applies an in-memory preview of [config] to the matching live key view without persisting,
     * so visual edits in the app are reflected on the overlay immediately. The key's on-screen
     * position and size are owned by the overlay (drag to move, corner-drag to resize) and are
     * never overridden here, so any geometry the user sets is always respected. No-op if the key
     * isn't shown.
     */
    private fun applyPreview(config: KeyConfig) {
        val view = keyViews.firstOrNull { it.config.id == config.id } ?: return
        val live = view.config
        val preserved = config.copy(x = live.x, y = live.y, width = live.width, height = live.height)
        view.config = preserved
        view.applyConfig()
    }

    /**
     * Temporarily surfaces [config] as a moveable key while the user edits it in the app, even when
     * the overlay isn't in global edit mode. If the key isn't currently shown (e.g. it's disabled),
     * a temporary view is added so it can be seen and repositioned. Paired with [exitKeyEdit].
     */
    private fun enterKeyEdit(config: KeyConfig) {
        var view = keyViews.firstOrNull { it.config.id == config.id }
        if (view == null) {
            addKeyView(config)
            view = keyViews.lastOrNull { it.config.id == config.id }
            tempEditIds.add(config.id)
        }
        view?.editMode = true
    }

    /**
     * Reverts the temporary edit state started by [enterKeyEdit]: removes a view that was only
     * shown for editing, or restores a normally-visible key to the current global edit mode.
     * Position/size changes made during editing are already persisted via [onConfigChanged].
     */
    private fun exitKeyEdit(config: KeyConfig) {
        val view = keyViews.firstOrNull { it.config.id == config.id }
        if (tempEditIds.remove(config.id)) {
            view?.let {
                runCatching { wm.removeView(it) }
                keyViews.remove(it)
            }
        } else {
            view?.editMode = editMode
        }
    }

    override fun onKeyPressed(config: KeyConfig) {
        performTap(config)
        sendBroadcast(Intent(ACTION_KEY_PRESSED).apply {
            setPackage(packageName)
            putExtra(EXTRA_KEY_ID, config.id)
            putExtra(EXTRA_KEY_LABEL, config.label)
        })
    }

    override fun onKeyLongPressed(view: OverlayKeyView, config: KeyConfig) {
        showKeyMenu(view, config)
    }

    /**
     * Injects a tap. If the key has a recorded target it taps there; otherwise it taps the
     * button's own location (briefly making the button non-touchable so the synthetic tap
     * falls through to whatever app is beneath it).
     */
    private fun performTap(config: KeyConfig) {
        val service = KeyAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, "Enable ScreenKeys accessibility in Settings", Toast.LENGTH_SHORT).show()
            return
        }
        if (config.targetX >= 0 && config.targetY >= 0) {
            service.tap(config.targetX.toFloat(), config.targetY.toFloat())
            return
        }
        if (injecting) return
        val view = keyViews.firstOrNull { it.config.id == config.id } ?: return
        val lp = view.params ?: return
        injecting = true
        val cx = (lp.x + lp.width / 2).toFloat()
        val cy = (lp.y + lp.height / 2).toFloat()
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { wm.updateViewLayout(view, lp) }
        view.postDelayed({
            service.tap(cx, cy)
            view.postDelayed({
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                runCatching { wm.updateViewLayout(view, lp) }
                injecting = false
            }, 90)
        }, 35)
    }

    // --- Record tap target ----------------------------------------------------

    private fun startRecording(keyId: String) {
        cleanupRecordViews()
        recordingKeyId = keyId
        showRecordBar()
    }

    private fun showRecordBar() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xEE1A1A1A.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val label = TextView(this).apply {
            text = "Open your app, then tap Capture"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val capture = Button(this).apply {
            text = "Capture"
            setOnClickListener { showCaptureLayer() }
        }
        val cancel = Button(this).apply {
            text = "Cancel"
            setOnClickListener { cancelRecording() }
        }
        bar.addView(label)
        bar.addView(capture)
        bar.addView(cancel)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP }

        recordBar = bar
        runCatching { wm.addView(bar, lp) }
    }

    private fun showCaptureLayer() {
        recordBar?.let { runCatching { wm.removeView(it) } }
        recordBar = null

        val density = resources.displayMetrics.density
        val layer = FrameLayout(this).apply { setBackgroundColor(0x66000000) }
        val hint = TextView(this).apply {
            text = "Tap the exact spot you want this button to tap"
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xCC000000.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
        }
        layer.addView(
            hint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = (48 * density).toInt() }
        )
        layer.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) finishRecording(e.rawX, e.rawY)
            true
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        captureLayer = layer
        runCatching { wm.addView(layer, lp) }
    }

    private fun finishRecording(x: Float, y: Float) {
        val keyId = recordingKeyId
        cleanupRecordViews()
        recordingKeyId = null
        if (keyId == null) return
        val list = KeyStore.load(this)
        val key = list.firstOrNull { it.id == keyId } ?: return
        key.targetX = x.toInt()
        key.targetY = y.toInt()
        KeyStore.save(this, list)
        reloadKeys()
        Toast.makeText(this, "Target set \u2713", Toast.LENGTH_SHORT).show()
    }

    private fun cancelRecording() {
        cleanupRecordViews()
        recordingKeyId = null
        Toast.makeText(this, "Recording cancelled", Toast.LENGTH_SHORT).show()
    }

    private fun cleanupRecordViews() {
        recordBar?.let { runCatching { wm.removeView(it) } }
        recordBar = null
        captureLayer?.let { runCatching { wm.removeView(it) } }
        captureLayer = null
    }

    // --- Edit mode + control handle ------------------------------------------

    private fun setEditMode(enabled: Boolean) {
        editMode = enabled
        if (!enabled) {
            removeKeyMenu()
            removeCustomizePanel()
        }
        keyViews.forEach { it.editMode = enabled }
        applyHandleAppearance()
        updateDismissScrim()
        refreshTargetMarkers()
        refreshViewMarkers()
        refreshEditToolbar()
        updateNotification()
    }

    /**
     * Hides every key and all overlay chrome (control tab, crosshairs, edit UI) so the screen is
     * completely clear, leaving only a small translucent "eye" pill docked to the edge. Tapping the
     * pill restores everything. The hidden flag lives only in memory, so restarting the overlay
     * always comes back visible.
     */
    private fun setHidden(enabled: Boolean) {
        if (hidden == enabled) return
        hidden = enabled
        if (enabled) {
            if (editMode) setEditMode(false)
            removeKeyMenu()
            removeCustomizePanel()
            removeViewMarkers()
            keyViews.forEach { it.visibility = View.GONE }
            controlHandle?.visibility = View.GONE
            showRestoreHandle()
            Toast.makeText(this, "Buttons hidden \u2014 tap the eye to show them", Toast.LENGTH_SHORT).show()
        } else {
            removeRestoreHandle()
            keyViews.forEach { it.visibility = View.VISIBLE }
            controlHandle?.visibility = View.VISIBLE
            refreshViewMarkers()
        }
        updateNotification()
    }

    /** Small translucent pill that re-shows everything after [setHidden]; docked like the tab. */
    private fun showRestoreHandle() {
        removeRestoreHandle()
        val density = resources.displayMetrics.density
        val w = (30 * density).toInt()
        val h = (44 * density).toInt()
        val (sw, sh) = screenSize()
        val r = 12 * density
        val radii = if (handleOnRight)
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        else
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        val pill = TextView(this).apply {
            gravity = Gravity.CENTER
            text = "\uD83D\uDC41"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            alpha = 0.5f
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xCC222228.toInt())
                cornerRadii = radii
                setStroke((1 * density).toInt(), 0x55FFFFFF)
            }
            setOnClickListener { setHidden(false) }
        }
        val lp = WindowManager.LayoutParams(
            w, h,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (handleOnRight) sw - w else 0
            y = handleY.coerceIn(0, max(0, sh - h))
        }
        restoreHandle = pill
        restoreHandleParams = lp
        runCatching { wm.addView(pill, lp) }
    }

    private fun removeRestoreHandle() {
        restoreHandle?.let { runCatching { wm.removeView(it) } }
        restoreHandle = null
        restoreHandleParams = null
    }

    /**
     * Full-screen, transparent window kept beneath every interactive overlay (added first in
     * [onCreate]). It is touchable only while editing, so a tap that misses a key, target crosshair
     * or the toolbar lands here and exits edit mode. Outside edit mode it is non-touchable, letting
     * taps pass straight through to the app below.
     */
    private fun addDismissScrim() {
        val scrim = View(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        scrim.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                when {
                    keyMenu != null -> removeKeyMenu()
                    customizePanel != null -> removeCustomizePanel()
                    editMode -> setEditMode(false)
                }
            }
            true
        }

        dismissScrim = scrim
        dismissScrimParams = lp
        runCatching { wm.addView(scrim, lp) }
    }

    private fun updateDismissScrim() {
        val scrim = dismissScrim ?: return
        val lp = dismissScrimParams ?: return
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        lp.flags = if (editMode) base else base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { wm.updateViewLayout(scrim, lp) }
    }

    // --- In-overlay editing: target crosshairs + add toolbar -----------------

    private fun refreshTargetMarkers() {
        removeTargetMarkers()
        if (!editMode) return
        keyViews.forEach { addTargetMarker(it) }
    }

    private fun removeViewMarkers() {
        viewMarkers.forEach { runCatching { wm.removeView(it) } }
        viewMarkers.clear()
    }

    /**
     * Small, non-interactive crosshairs pinned over each key's recorded tap target while the edit
     * overlay is hidden, so the user can always see where a button will tap. They are non-touchable
     * (the synthetic tap and any real touch pass straight through) and only shown for keys that have
     * a target set. Full, draggable crosshairs replace these in edit mode.
     */
    private fun refreshViewMarkers() {
        removeViewMarkers()
        if (editMode || hidden) return
        val density = resources.displayMetrics.density
        val size = (38 * density).toInt()
        val (sw, sh) = screenSize()
        keyViews.forEach { kv ->
            val c = kv.config
            if (c.targetX < 0 || c.targetY < 0) return@forEach
            val marker = TargetCrosshairView(this, "", c.backgroundColor, mini = true)
            val lp = WindowManager.LayoutParams(
                size, size,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (c.targetX - size / 2).coerceIn(0, max(0, sw - size))
                y = (c.targetY - size / 2).coerceIn(0, max(0, sh - size))
            }
            viewMarkers.add(marker)
            runCatching { wm.addView(marker, lp) }
        }
    }

    private fun removeTargetMarkers() {
        targetMarkers.forEach { runCatching { wm.removeView(it.view) } }
        targetMarkers.clear()
        activeMarker = null
    }

    /**
     * When several crosshairs overlap, a touch is delivered only to the top-most window. Pick the
     * marker whose centre is nearest the touch (among those the touch lands inside) so the user can
     * grab an underlying target by tapping closer to its centre.
     */
    private fun selectClosestMarker(rawX: Float, rawY: Float): TargetMarker? {
        var best: TargetMarker? = null
        var bestDist = Float.MAX_VALUE
        for (m in targetMarkers) {
            val left = m.lp.x.toFloat()
            val top = m.lp.y.toFloat()
            val cx = left + m.size / 2f
            val cy = top + m.size / 2f
            val contains = !(rawX < left || rawX > left + m.size || rawY < top || rawY > top + m.size)
            if (!contains) continue
            val dist = (rawX - cx) * (rawX - cx) + (rawY - cy) * (rawY - cy)
            if (dist < bestDist) {
                bestDist = dist
                best = m
            }
        }
        return best
    }

    private fun addTargetMarker(keyView: OverlayKeyView) {
        val config = keyView.config
        val density = resources.displayMetrics.density
        val size = (150 * density).toInt()
        val keyLp = keyView.params

        val marker = TargetCrosshairView(this, config.label, config.backgroundColor)

        val (sw, sh) = screenSize()
        val centerX = if (config.targetX >= 0) config.targetX
            else (keyLp?.let { it.x + it.width / 2 } ?: config.x)
        val centerY = if (config.targetY >= 0) config.targetY
            else (keyLp?.let { it.y + it.height + size / 2 } ?: (config.y + config.height + size / 2))

        val lp = WindowManager.LayoutParams(
            size, size,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (centerX - size / 2).coerceIn(0, max(0, sw - size))
            y = (centerY - size / 2).coerceIn(0, max(0, sh - size))
        }

        val slop = 8 * density
        val entry = TargetMarker(marker, lp, config, size)

        marker.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val chosen = selectClosestMarker(event.rawX, event.rawY) ?: entry
                    activeMarker = chosen
                    markerDownX = event.rawX; markerDownY = event.rawY
                    markerStartX = chosen.lp.x; markerStartY = chosen.lp.y
                    markerMoved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val chosen = activeMarker
                    if (chosen != null) {
                        val dx = event.rawX - markerDownX
                        val dy = event.rawY - markerDownY
                        if (abs(dx) > slop || abs(dy) > slop) markerMoved = true
                        if (markerMoved) {
                            chosen.lp.x = markerStartX + dx.toInt()
                            chosen.lp.y = markerStartY + dy.toInt()
                            runCatching { wm.updateViewLayout(chosen.view, chosen.lp) }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val chosen = activeMarker
                    if (chosen != null && markerMoved) {
                        chosen.config.targetX = chosen.lp.x + chosen.size / 2
                        chosen.config.targetY = chosen.lp.y + chosen.size / 2
                        KeyStore.upsert(this, chosen.config)
                    }
                    activeMarker = null
                }
            }
            true
        }

        targetMarkers.add(entry)
        runCatching { wm.addView(marker, lp) }
    }

    private fun refreshEditToolbar() {
        if (editMode) {
            if (editToolbar == null) addEditToolbar()
        } else {
            editToolbar?.let { runCatching { wm.removeView(it) } }
            editToolbar = null
        }
    }

    private fun addEditToolbar() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xEE1A1A1A.toInt())
            setPadding(0, dp(6), dp(8), dp(6))
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        val dragHandle = DragHandleView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                dp(38),
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        val divider = View(this).apply {
            setBackgroundColor(0x55FFFFFF)
            layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
                marginEnd = dp(8)
            }
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val slop = 8 * density
        dragHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = lp.x; startY = lp.y; dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(bar, lp) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        val (sw, sh) = screenSize()
                        lp.x = lp.x.coerceIn(0, max(0, sw - bar.width))
                        lp.y = lp.y.coerceIn(0, max(0, sh - bar.height))
                        runCatching { wm.updateViewLayout(bar, lp) }
                        KeyStore.saveToolbarPosition(this, lp.x, lp.y)
                    }
                }
            }
            true
        }

        fun toolbarButton(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text
            isAllCaps = false
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            textSize = 13f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        }

        bar.addView(dragHandle)
        bar.addView(divider)
        bar.addView(toolbarButton("\u2795 Add") { addKeyFromOverlay() })
        bar.addView(toolbarButton("\uD83D\uDE48 Hide") { setHidden(true) })
        bar.addView(toolbarButton("\u2630 Controls") { openApp() }
            .apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = 0 })

        val saved = KeyStore.loadToolbarPosition(this)
        if (saved != null) {
            lp.x = saved.first
            lp.y = saved.second
        } else {
            lp.y = dp(40)
        }

        editToolbar = bar
        runCatching { wm.addView(bar, lp) }

        // The bar's width is only known after layout; center it (first run) and clamp into bounds.
        bar.post {
            val (sw, sh) = screenSize()
            if (saved == null) lp.x = max(0, (sw - bar.width) / 2)
            lp.x = lp.x.coerceIn(0, max(0, sw - bar.width))
            lp.y = lp.y.coerceIn(0, max(0, sh - bar.height))
            runCatching { wm.updateViewLayout(bar, lp) }
        }
    }

    private fun addKeyFromOverlay() {
        val (sw, sh) = screenSize()
        val size = 160
        val existing = KeyStore.load(this)
        val key = KeyConfig(
            label = KeyConfig.nextLabel(existing),
            x = sw / 2 - size / 2,
            y = sh / 2 - size / 2,
            width = size,
            height = size,
            enabled = true,
            backgroundColor = KeyConfig.nextColor(existing)
        )
        KeyStore.upsert(this, key)
        reloadKeys()
        Toast.makeText(this, "Button added \u2014 drag it and its \u2316 target into place", Toast.LENGTH_SHORT).show()
    }

    // --- Per-key action menu (long-press) ------------------------------------

    private fun removeKeyMenu() {
        keyMenu?.let { runCatching { wm.removeView(it) } }
        keyMenu = null
    }

    /** Translucent ripple for menu rows / panel taps, clipped to a rounded rect. */
    private fun rippleBackground(): Drawable {
        val density = resources.displayMetrics.density
        val mask = GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt())
            cornerRadius = 10 * density
        }
        return RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, mask)
    }

    /**
     * Compact rounded card anchored to a key while editing, opened by long-pressing the key. Lists
     * the per-button actions (Customize / Duplicate / Set target / Delete) so everything can be done
     * from the overlay without opening the app.
     */
    private fun showKeyMenu(keyView: OverlayKeyView, config: KeyConfig) {
        removeKeyMenu()
        removeCustomizePanel()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xF21F1F24.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(10).toFloat()
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }

        val header = TextView(this).apply {
            text = config.label.ifBlank { "Button" }
            setTextColor(0xFFBBBBBB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.06f
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        card.addView(header)

        fun item(glyph: String, text: String, destructive: Boolean, onClick: () -> Unit) {
            val row = TextView(this).apply {
                this.text = "$glyph\u2002\u2002$text"
                setTextColor(if (destructive) 0xFFFF6B6B.toInt() else 0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(13), dp(36), dp(13))
                isClickable = true
                background = rippleBackground()
                setOnClickListener {
                    removeKeyMenu()
                    onClick()
                }
            }
            card.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        item("\u270E", "Customize", false) { showCustomizePanel(config) }
        item("\u29C9", "Duplicate", false) { duplicateKey(config) }
        item("\u2316", if (config.targetX >= 0) "Move tap target" else "Set tap target", false) {
            startRecording(config.id)
        }
        item("\u2715", "Delete", true) { deleteKey(config) }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        card.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) {
                removeKeyMenu()
            }
            false
        }

        keyMenu = card
        runCatching { wm.addView(card, lp) }

        card.post {
            val (sw, sh) = screenSize()
            val klp = keyView.params
            val kx = klp?.x ?: config.x
            val ky = klp?.y ?: config.y
            val kw = klp?.width ?: config.width
            val kh = klp?.height ?: config.height
            var x = kx + kw / 2 - card.width / 2
            var y = ky + kh + dp(8)
            if (y + card.height > sh - dp(8)) y = ky - card.height - dp(8)
            x = x.coerceIn(dp(8), max(dp(8), sw - card.width - dp(8)))
            y = y.coerceIn(dp(8), max(dp(8), sh - card.height - dp(8)))
            lp.x = x
            lp.y = y
            runCatching { wm.updateViewLayout(card, lp) }
        }
    }

    private fun duplicateKey(config: KeyConfig) {
        val existing = KeyStore.load(this)
        val (sw, sh) = screenSize()
        val copy = config.copy(
            id = UUID.randomUUID().toString(),
            label = KeyConfig.nextLabel(existing),
            x = (config.x + (40 * resources.displayMetrics.density).toInt())
                .coerceIn(0, max(0, sw - config.width)),
            y = (config.y + (40 * resources.displayMetrics.density).toInt())
                .coerceIn(0, max(0, sh - config.height)),
            targetX = -1,
            targetY = -1
        )
        KeyStore.upsert(this, copy)
        reloadKeys()
        Toast.makeText(this, "Duplicated \u2014 drag the copy into place", Toast.LENGTH_SHORT).show()
    }

    private fun deleteKey(config: KeyConfig) {
        KeyStore.delete(this, config.id)
        reloadKeys()
        Toast.makeText(this, "Deleted \u201C${config.label}\u201D", Toast.LENGTH_SHORT).show()
    }

    // --- In-overlay customize panel ------------------------------------------

    private val swatchPalette = listOf(
        0xCC3F51B5.toInt(), 0xCCF44336.toInt(), 0xCC4CAF50.toInt(),
        0xCCFF9800.toInt(), 0xCC9C27B0.toInt(), 0xCC00BCD4.toInt(),
        0xFF000000.toInt(), 0xFFFFFFFF.toInt()
    )

    private fun removeCustomizePanel() {
        customizePanel?.let { runCatching { wm.removeView(it) } }
        customizePanel = null
    }

    /**
     * Bottom-docked panel for editing a single key (name, colours, opacity, corner radius, text
     * size) entirely on the overlay, with live preview on the on-screen key. "Set tap target"
     * hands off to the existing record flow; "Done" persists and closes.
     */
    private fun showCustomizePanel(config: KeyConfig) {
        removeKeyMenu()
        removeCustomizePanel()
        val keyView = keyViews.firstOrNull { it.config.id == config.id }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        // Base the working draft on the live key so its current dragged position/size is preserved.
        val draft = (keyView?.config ?: config).copy()
        fun preview() {
            val kv = keyView ?: return
            val live = kv.config
            kv.updateFromConfig(draft.copy(x = live.x, y = live.y, width = live.width, height = live.height))
        }

        val binding = DialogKeyEditorBinding.inflate(LayoutInflater.from(this))

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFA17171B.toInt())
                cornerRadii = floatArrayOf(
                    dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
            elevation = dp(16).toFloat()
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(12), dp(6))
        }
        val title = TextView(this).apply {
            text = "Customize"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = TextView(this).apply {
            text = "\u2715"
            setTextColor(0xFFBBBBBB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            isClickable = true
            background = rippleBackground()
            setOnClickListener { commitCustomize(draft); removeCustomizePanel() }
        }
        header.addView(title)
        header.addView(close)
        container.addView(header)

        // The editor content (a ScrollView) flexes to fill, so it scrolls if the panel is capped.
        container.addView(
            binding.root,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        val done = Button(this).apply {
            text = "Done"
            isAllCaps = false
            setOnClickListener { commitCustomize(draft); removeCustomizePanel() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        footer.addView(done)
        container.addView(footer)

        // --- Wire the editor controls to the draft + live preview ---
        binding.tapHint.setTextColor(0xFF9A9AA0.toInt())
        binding.targetStatus.setTextColor(0xFFE0E0E0.toInt())
        binding.targetStatus.text = if (draft.targetX >= 0 && draft.targetY >= 0)
            "Tap target set (${draft.targetX}, ${draft.targetY})"
        else "Taps where the button sits"
        binding.recordButton.text = if (draft.targetX >= 0) "Move tap target" else "Set tap target"
        binding.recordButton.setOnClickListener {
            draft.label = binding.labelInput.text.toString()
            commitCustomize(draft)
            removeCustomizePanel()
            startRecording(draft.id)
        }

        binding.labelInput.setText(draft.label)
        binding.labelInput.setTextColor(0xFFFFFFFF.toInt())
        binding.labelInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                draft.label = s?.toString().orEmpty()
                preview()
            }
        })

        binding.textSizeBar.progress = draft.textSize
        binding.textSizeValue.setTextColor(0xFFE0E0E0.toInt())
        binding.textSizeValue.text = "Text size: ${draft.textSize}sp"
        binding.textSizeBar.setOnSeekBarChangeListener(seekListener {
            val v = max(8, it)
            draft.textSize = v
            binding.textSizeValue.text = "Text size: ${v}sp"
            preview()
        })

        binding.radiusBar.progress = draft.cornerRadius
        binding.radiusValue.setTextColor(0xFFE0E0E0.toInt())
        binding.radiusValue.text = "Corner radius: ${draft.cornerRadius}dp"
        binding.radiusBar.setOnSeekBarChangeListener(seekListener {
            draft.cornerRadius = it
            binding.radiusValue.text = "Corner radius: ${it}dp"
            preview()
        })

        binding.opacityBar.progress = draft.opacity
        binding.opacityValue.setTextColor(0xFFE0E0E0.toInt())
        binding.opacityValue.text = "Opacity: ${draft.opacity}%"
        binding.opacityBar.setOnSeekBarChangeListener(seekListener {
            val v = max(15, it)
            draft.opacity = v
            binding.opacityValue.text = "Opacity: ${v}%"
            preview()
        })

        buildSwatches(binding.bgColorRow, draft.backgroundColor) { draft.backgroundColor = it; preview() }
        buildSwatches(binding.textColorRow, draft.textColor) { draft.textColor = it; preview() }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        container.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) {
                commitCustomize(draft)
                removeCustomizePanel()
            }
            false
        }

        customizePanel = container
        runCatching { wm.addView(container, lp) }

        // Cap the panel so tall content scrolls instead of covering the whole screen.
        container.post {
            val sh = screenSize().second
            val maxH = (sh * 0.72f).toInt()
            if (container.height > maxH) {
                val svParams = binding.root.layoutParams
                svParams.height = (maxH - header.height - footer.height).coerceAtLeast(dp(120))
                binding.root.layoutParams = svParams
                lp.height = maxH
                binding.root.requestLayout()
                runCatching { wm.updateViewLayout(container, lp) }
            }
        }
    }

    private fun commitCustomize(draft: KeyConfig) {
        val live = keyViews.firstOrNull { it.config.id == draft.id }?.config
        val merged = if (live != null)
            draft.copy(x = live.x, y = live.y, width = live.width, height = live.height) else draft
        KeyStore.upsert(this, merged)
        keyViews.firstOrNull { it.config.id == merged.id }?.updateFromConfig(merged.copy())
        refreshTargetMarkers()
        refreshViewMarkers()
    }

    private fun buildSwatches(row: LinearLayout, selected: Int, onPick: (Int) -> Unit) {
        row.removeAllViews()
        val density = resources.displayMetrics.density
        val sizePx = (40 * density).toInt()
        val marginPx = (6 * density).toInt()
        val swatches = mutableListOf<View>()

        fun refresh(picked: Int) {
            swatches.forEachIndexed { i, v ->
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(swatchPalette[i])
                    val isPicked = swatchPalette[i] == picked
                    val strokeColor = if (isPicked) 0xFFFFFFFF.toInt() else 0x33FFFFFF
                    setStroke((if (isPicked) 3 else 1).times(density).toInt(), strokeColor)
                }
            }
        }

        swatchPalette.forEach { color ->
            val v = View(this)
            v.layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply { marginEnd = marginPx }
            v.setOnClickListener { onPick(color); refresh(color) }
            row.addView(v)
            swatches.add(v)
        }
        refresh(selected)
    }

    private fun seekListener(onChange: (Int) -> Unit) =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) = onChange(progress)
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }

    private fun addControlHandle() {
        val density = resources.displayMetrics.density
        val handle = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
        }

        val lp = WindowManager.LayoutParams(
            handleCollapsedW, handleH,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        controlHandle = handle
        controlHandleParams = lp

        val saved = KeyStore.loadHandlePosition(this)
        if (saved != null) {
            handleOnRight = saved.first == 1
            handleY = saved.second
        } else {
            handleOnRight = false
            handleY = (120 * density).toInt()
        }

        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                setEditMode(!editMode)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                openApp()
            }
        })

        // Two drag modes, chosen once the finger passes the slop:
        //  - EXPAND: a mostly-horizontal pull away from the docked edge widens the tab in place
        //    (like opening a drawer) and, if pulled far enough, drops into edit mode. Outside edit
        //    mode only; in edit mode the same axis collapses it shut.
        //  - MOVE: any other drag freely repositions the tab and re-docks it to the nearest edge,
        //    so it can be moved up/down or carried to the other side.
        val modeNone = 0; val modeExpand = 1; val modeMove = 2
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var mode = modeNone
        var dockedRightAtDown = false
        val slop = 8 * density
        val openThreshold = 24 * density

        handle.setOnTouchListener { _, event ->
            val (sw, sh) = screenSize()
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    mode = modeNone
                    dockedRightAtDown = handleOnRight
                    handleAnimator?.cancel()
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (mode == modeNone && (abs(dx) > slop || abs(dy) > slop)) {
                        val inward = if (dockedRightAtDown) dx < 0 else dx > 0
                        mode = if (abs(dx) > abs(dy) && inward) modeExpand else modeMove
                    }
                    when (mode) {
                        modeExpand -> {
                            // Grow the tab inward from the edge; width tracks the pull distance.
                            val pull = if (dockedRightAtDown) -dx else dx
                            val w = (handleCollapsedW + pull.toInt())
                                .coerceIn(handleCollapsedW, handleExpandedW)
                            lp.width = w
                            lp.x = if (dockedRightAtDown) sw - w else 0
                            lp.y = startY
                            runCatching { wm.updateViewLayout(handle, lp) }
                        }
                        modeMove -> {
                            lp.x = startX + dx.toInt()
                            lp.y = startY + dy.toInt()
                            runCatching { wm.updateViewLayout(handle, lp) }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    when (mode) {
                        modeExpand -> {
                            val pull = if (dockedRightAtDown) -(event.rawX - downX) else (event.rawX - downX)
                            if (!editMode && pull > openThreshold) {
                                setEditMode(true)
                            } else {
                                // Snap back to the collapsed tab on the same edge.
                                applyHandleAppearance()
                            }
                        }
                        modeMove -> {
                            handleOnRight = (lp.x + lp.width / 2) >= sw / 2
                            handleY = lp.y.coerceIn(0, max(0, sh - lp.height))
                            KeyStore.saveHandlePosition(this, if (handleOnRight) 1 else 0, handleY)
                            applyHandleAppearance()
                        }
                    }
                }
            }
            gestures.onTouchEvent(event)
            true
        }

        runCatching { wm.addView(handle, lp) }
        applyHandleAppearance()
    }

    /**
     * Renders the control handle as an edge-docked drawer. Outside edit mode it is a thin
     * translucent tab flush to the nearest screen edge (a tap or inward pull opens edit mode). In
     * edit mode it widens in place into an opaque tab, still flush to the same edge, showing a check
     * to finish editing. Only the width changes between states so it visually expands/collapses into
     * the side. The docked side and vertical position are remembered between sessions.
     */
    private fun applyHandleAppearance() {
        val handle = controlHandle ?: return
        val lp = controlHandleParams ?: return
        val density = resources.displayMetrics.density
        val sh = screenSize().second
        lp.height = handleH
        val r = 12 * density
        // Round only the inner side so the tab reads as attached to the edge it docks against.
        val radii = if (handleOnRight)
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        else
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        val targetW: Int
        if (editMode) {
            targetW = handleExpandedW
            handle.alpha = 1f
            handle.text = "\u2713"
            handle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            handle.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFF4CAF50.toInt())
                cornerRadii = radii
                setStroke((1 * density).toInt(), 0x66FFFFFF)
            }
        } else {
            targetW = handleCollapsedW
            handle.alpha = 0.75f
            handle.text = if (handleOnRight) "\u2039" else "\u203A"
            handle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            handle.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xCC3F51B5.toInt())
                cornerRadii = radii
                setStroke((1 * density).toInt(), 0x55FFFFFF)
            }
        }
        lp.y = handleY.coerceIn(0, max(0, sh - handleH))
        animateHandleWidth(targetW)
    }

    /** Slides the handle open/closed by animating only its width, keeping it flush to its edge. */
    private fun animateHandleWidth(targetW: Int) {
        val handle = controlHandle ?: return
        val lp = controlHandleParams ?: return
        handleAnimator?.cancel()
        val (sw, _) = screenSize()
        fun place(w: Int) {
            lp.width = w
            lp.x = if (handleOnRight) sw - w else 0
            runCatching { wm.updateViewLayout(handle, lp) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                handle.systemGestureExclusionRects = listOf(Rect(0, 0, w, handle.height))
            }
        }
        val startW = lp.width
        if (startW == targetW || !handle.isAttachedToWindow) {
            place(targetW)
            return
        }
        handleAnimator = ValueAnimator.ofInt(startW, targetW).apply {
            duration = 160
            addUpdateListener { place(it.animatedValue as Int) }
            start()
        }
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        startActivity(intent)
    }

    // --- Notification ---------------------------------------------------------

    private fun overlayType(): Int =
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun startInForeground() {
        createChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.overlay_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun action(actionName: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, OverlayService::class.java).setAction(actionName)
        return PendingIntent.getService(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 100,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val editLabel = if (editMode) R.string.action_done else R.string.action_edit
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(editLabel), action(ACTION_TOGGLE_EDIT, 1))
            .addAction(0, getString(R.string.action_open), action(ACTION_OPEN, 2))
            .addAction(0, getString(R.string.action_stop), action(ACTION_STOP, 3))
            .build()
    }

    companion object {
        @Volatile
        var isRunning = false

        @Volatile
        private var instance: OverlayService? = null

        @Volatile
        private var pendingEdit: KeyConfig? = null

        @Volatile
        private var pendingRecord: String? = null

        @Volatile
        private var pendingEnterEdit = false

        /** Live-preview [config] on the overlay (in place, not persisted). */
        fun preview(config: KeyConfig) {
            instance?.applyPreview(config)
        }

        /**
         * Starts the two-step "record tap target" flow for the key with [keyId]: a floating bar
         * lets the user open their app and then arm a full-screen capture that records the tapped
         * coordinates onto the key. Starts the overlay first if needed (and permitted).
         */
        fun record(context: Context, keyId: String) {
            val svc = instance
            if (svc != null) {
                svc.startRecording(keyId)
            } else if (Settings.canDrawOverlays(context)) {
                pendingRecord = keyId
                start(context)
            }
        }

        /**
         * Temporarily show and unlock [config] for editing, regardless of global edit mode. If the
         * overlay isn't running yet, it is started (when overlay permission is granted) so the key
         * becomes visible while editing. Pair with [endEdit]; the caller is responsible for stopping
         * an overlay that it started only for editing.
         */
        fun beginEdit(context: Context, config: KeyConfig) {
            val svc = instance
            if (svc != null) {
                svc.enterKeyEdit(config)
            } else if (Settings.canDrawOverlays(context)) {
                pendingEdit = config
                start(context)
            }
        }

        /** End the temporary edit started by [beginEdit], restoring the prior overlay state. */
        fun endEdit(config: KeyConfig) {
            pendingEdit = null
            instance?.exitKeyEdit(config)
        }

        const val CHANNEL_ID = "screenkeys_overlay"
        const val NOTIF_ID = 42

        const val ACTION_REFRESH = "com.screenkeys.app.REFRESH"
        const val ACTION_TOGGLE_EDIT = "com.screenkeys.app.TOGGLE_EDIT"
        const val ACTION_ENTER_EDIT = "com.screenkeys.app.ENTER_EDIT"
        const val ACTION_OPEN = "com.screenkeys.app.OPEN"
        const val ACTION_STOP = "com.screenkeys.app.STOP"

        const val ACTION_KEY_PRESSED = "com.screenkeys.app.KEY_PRESSED"
        const val EXTRA_KEY_ID = "key_id"
        const val EXTRA_KEY_LABEL = "key_label"

        fun start(context: Context) {
            context.startForegroundService(
                Intent(context, OverlayService::class.java)
            )
        }

        fun refresh(context: Context) {
            context.startService(
                Intent(context, OverlayService::class.java).setAction(ACTION_REFRESH)
            )
        }

        /**
         * Brings the overlay into edit mode, starting it first if needed (overlay permission
         * required). Reloads keys so a freshly-activated profile is reflected.
         */
        fun enterEdit(context: Context) {
            if (isRunning) {
                context.startService(
                    Intent(context, OverlayService::class.java).setAction(ACTION_ENTER_EDIT)
                )
            } else if (Settings.canDrawOverlays(context)) {
                pendingEnterEdit = true
                start(context)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, OverlayService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
