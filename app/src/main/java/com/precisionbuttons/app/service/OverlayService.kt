package com.precisionbuttons.app.service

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
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.precisionbuttons.app.MainActivity
import com.precisionbuttons.app.R
import com.precisionbuttons.app.data.KeyStore
import com.precisionbuttons.app.databinding.DialogKeyEditorBinding
import com.precisionbuttons.app.model.KeyConfig
import com.precisionbuttons.app.widget.DragHandleView
import com.precisionbuttons.app.widget.OverlayKeyView
import com.precisionbuttons.app.widget.TargetCrosshairView
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max

/**
 * Foreground service that renders the on-screen keys and the in-overlay edit chrome on top of
 * every other app. Receives commands through intent actions (see companion constants).
 */
@SuppressLint("ClickableViewAccessibility")
class OverlayService : Service(), OverlayKeyView.Listener {

    private lateinit var wm: WindowManager
    private val keyViews = mutableListOf<OverlayKeyView>()
    private val tempEditIds = mutableSetOf<String>()
    private var dismissScrim: View? = null
    private var dismissScrimParams: WindowManager.LayoutParams? = null
    private var editMode = false
    private var injecting = false
    private var lastAddMs = 0L
    private val handler = Handler(Looper.getMainLooper())

    // Rotation can settle a frame or two after onConfigurationChanged, and some devices only fire a
    // display change (not a config change) for a 180 flip. A DisplayListener re-lays-out the overlay
    // the moment the rotation is actually applied, so keys/targets land on the right physical spot.
    private val displayManager by lazy {
        getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
    }
    private var lastRotation = -1
    private val displayListener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != android.view.Display.DEFAULT_DISPLAY) return
            val r = displayRotation()
            if (r == lastRotation) return
            lastRotation = r
            handleDisplayChange()
        }
    }

    private var recordingKeyId: String? = null
    private var recordBar: View? = null
    private var captureLayer: View? = null

    // When true the buttons are temporarily hidden (the service keeps running and the control hub
    // stays on screen), so the user can interact with what's underneath without tearing the overlay
    // down. Toggled from the hub menu.
    private var buttonsHidden = false
    private var controlHub: View? = null
    private var controlHubParams: WindowManager.LayoutParams? = null

    private val targetMarkers = mutableListOf<TargetMarker>()
    private val viewMarkers = mutableListOf<ViewMarker>()
    private var editToolbar: View? = null
    private var keyMenu: View? = null
    private var customizePanel: View? = null
    // A full-screen, barely-visible window placed above the keys but below an open popup. A
    // translucent layer covering the whole screen forces the compositor to GPU-composite every key
    // beneath it, preventing this device from promoting a recently touched key to a hardware overlay
    // plane that would otherwise bleed on top of the popup for a few seconds.
    private var compositeScrim: View? = null

    private class TargetMarker(
        val view: TargetCrosshairView,
        val lp: WindowManager.LayoutParams,
        val config: KeyConfig,
        val size: Int
    )

    private class ViewMarker(
        val view: TargetCrosshairView,
        val lp: WindowManager.LayoutParams,
        val config: KeyConfig
    )

    private class DimmedWindow(
        val view: View,
        val lp: WindowManager.LayoutParams,
        val alpha: Float,
        val flags: Int
    )

    private var activeMarker: TargetMarker? = null
    private var markerDownX = 0f
    private var markerDownY = 0f
    private var markerStartX = 0
    private var markerStartY = 0
    private var markerMoved = false
    private var markerLongPressed = false
    private var markerLongPressRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        isRunning = true
        instance = this
        lastRotation = displayRotation()
        displayManager.registerDisplayListener(displayListener, handler)
        startInForeground()
        addDismissScrim()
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
        refreshControlHub()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH -> reloadKeys()
            ACTION_TOGGLE_EDIT -> setEditMode(!editMode)
            ACTION_ENTER_EDIT -> {
                reloadKeys()
                setEditMode(true)
            }
            ACTION_OPEN -> openApp()
            ACTION_ADD -> {
                // Notification actions can occasionally double-deliver; debounce so one tap adds one
                // key (otherwise two keys land stacked at the same spot).
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastAddMs > 700) {
                    lastAddMs = now
                    KeyAccessibilityService.instance?.collapseNotificationShade()
                    if (!editMode) setEditMode(true)
                    addKeyFromOverlay()
                }
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        handleDisplayChange()
    }

    /**
     * Re-applies every overlay's geometry for the current rotation. Called from both
     * [onConfigurationChanged] and the display listener (whichever fires first), and again on a short
     * delay because the display metrics (size/rotation) can settle a frame or two after the callback
     * — re-laying-out too early would place keys against stale dimensions and leave them displaced.
     */
    private fun handleDisplayChange() {
        applyDisplayChange()
        // Coalesce: both onConfigurationChanged and the DisplayListener can fire for one rotation,
        // and the metrics can settle a frame or two after the callback. Re-post a single settled
        // pass (replacing any pending one) so the final positions are always against the settled
        // display without rebuilding overlays several times.
        handler.removeCallbacks(settleRelayout)
        handler.postDelayed(settleRelayout, 150)
    }

    private val settleRelayout = Runnable { applyDisplayChange() }

    /**
     * Re-applies overlay geometry for the current rotation. Keys and the live-screen crosshairs are
     * repositioned in place (updateViewLayout) so they never flicker; the draggable edit crosshairs
     * (shown only while editing) are rebuilt, which is uncommon during rotation.
     */
    private fun applyDisplayChange() {
        relayoutWithinBounds()
        repositionViewMarkers()
        if (editMode) refreshTargetMarkers()
    }

    /** Moves each live-screen target crosshair to its target's new screen position, in place. */
    private fun repositionViewMarkers() {
        if (viewMarkers.isEmpty()) return
        val (sw, sh) = screenSize()
        viewMarkers.forEach { m ->
            val size = m.lp.width
            val (scx, scy) = naturalToScreen(m.config.targetX, m.config.targetY)
            m.lp.x = (scx - size / 2).coerceIn(0, max(0, sw - size))
            m.lp.y = (scy - size / 2).coerceIn(0, max(0, sh - size))
            if (m.view.isAttachedToWindow) runCatching { wm.updateViewLayout(m.view, m.lp) }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        cleanupRecordViews()
        removeKeyMenu()
        removeCustomizePanel()
        compositeScrim?.let { runCatching { wm.removeView(it) } }
        compositeScrim = null
        removeTargetMarkers()
        removeViewMarkers()
        editToolbar?.let { runCatching { wm.removeView(it) } }
        editToolbar = null
        removeControlHub()
        removeAllKeyViews()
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

    // --- Rotation-independent coordinates -------------------------------------
    // Key/target positions are stored in the device's natural (rotation-0) frame, which is glued to
    // the hardware, so a button maps to the exact same physical spot on the glass in any orientation.
    // These translate a point between that natural frame and the current display's screen coordinates
    // for the live rotation. Window sizes are not rotated (a button keeps its pixel dimensions).

    private fun displayRotation(): Int {
        @Suppress("DEPRECATION")
        return wm.defaultDisplay.rotation
    }

    /** The display size in its natural (rotation-0) orientation. */
    private fun naturalDims(): Pair<Int, Int> {
        val (cw, ch) = screenSize()
        return when (displayRotation()) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> ch to cw
            else -> cw to ch
        }
    }

    private fun naturalToScreen(xn: Int, yn: Int): Pair<Int, Int> {
        val (wn, hn) = naturalDims()
        return when (displayRotation()) {
            Surface.ROTATION_90 -> yn to (wn - xn)
            Surface.ROTATION_180 -> (wn - xn) to (hn - yn)
            Surface.ROTATION_270 -> (hn - yn) to xn
            else -> xn to yn
        }
    }

    private fun screenToNatural(xs: Int, ys: Int): Pair<Int, Int> {
        val (wn, hn) = naturalDims()
        return when (displayRotation()) {
            Surface.ROTATION_90 -> (wn - ys) to xs
            Surface.ROTATION_180 -> (wn - xs) to (hn - ys)
            Surface.ROTATION_270 -> ys to (hn - xs)
            else -> xs to ys
        }
    }

    /**
     * Clamps every overlay so it stays fully on screen in the current orientation. Key views are
     * positioned from their saved config (the stored position is never mutated, so rotating back
     * restores the original layout).
     */
    private fun relayoutWithinBounds() {
        // Positions are stored in the natural frame; re-applying geometry translates them into the
        // current rotation so each key stays on the same physical spot (no orientation-specific shift).
        keyViews.forEach { it.reapplyGeometry() }
    }

    private fun addKeyView(config: KeyConfig) {
        val view = OverlayKeyView(this, config)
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
            val (scx, scy) = naturalToScreen(config.x + config.width / 2, config.y + config.height / 2)
            x = scx - config.width / 2
            y = scy - config.height / 2
        }
        view.attach(wm, lp)
        view.pointNaturalToScreen = { xn, yn -> naturalToScreen(xn, yn) }
        view.pointScreenToNatural = { xs, ys -> screenToNatural(xs, ys) }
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
    }

    override fun onKeyLongPressed(view: OverlayKeyView, config: KeyConfig) {
        if (!editMode) setEditMode(true)
        showKeyMenu(view, config)
    }

    /**
     * Injects a tap. If the key has a recorded target it taps there; otherwise it taps the
     * button's own location. Either way the synthetic tap passes under our own overlay windows,
     * so [suppressOcclusion] first clears any of them sitting over the tap point — otherwise
     * Android's tapjacking protection drops the event before it reaches the app below.
     */
    private fun performTap(config: KeyConfig) {
        val service = KeyAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, "Enable Precision Buttons accessibility in Settings", Toast.LENGTH_SHORT).show()
            return
        }
        val cx: Float
        val cy: Float
        if (config.targetX >= 0 && config.targetY >= 0) {
            // Targets are stored in the natural frame; translate to current screen coords for the tap.
            val (sx, sy) = naturalToScreen(config.targetX, config.targetY)
            cx = sx.toFloat()
            cy = sy.toFloat()
        } else {
            val view = keyViews.firstOrNull { it.config.id == config.id } ?: return
            val lp = view.params ?: return
            cx = lp.x + lp.width / 2f
            cy = lp.y + lp.height / 2f
        }
        val covering = windowsCovering(cx, cy)
        if (covering.isEmpty()) {
            // Nothing of ours covers the tap point (the common case for a recorded target, whose
            // live crosshair is non-touchable): dispatch immediately, with no occlusion dance and no
            // serialization, so rapid taps (incl. alternating between buttons) all land.
            service.tap(cx, cy)
            return
        }
        // An opaque/touchable window of ours sits over the tap point (e.g. tapping the button's own
        // location). Only this slow path needs serialization; skip if one is mid-cycle so the dim/
        // restore of window state can't interleave. (The fast path above is never gated.)
        if (injecting) return
        injecting = true
        val dimmed = dimWindows(covering)
        // The windows were just set to alpha 0 + non-touchable; wait one short beat for that change
        // to land before tapping, else the tapjacking guard drops it or the window swallows it.
        handler.postDelayed({
            service.tap(cx, cy)
            handler.postDelayed({
                restoreOcclusion(dimmed)
                injecting = false
            }, 120L)
        }, 60L)
    }

    /**
     * Android drops an injected tap when the overlay windows it passes under add up to more
     * occlusion opacity than the system allows (0.8) — a tapjacking guard — and a touchable overlay
     * window would also swallow the injected tap before it reached the app. For every one of our
     * windows covering the tap point, briefly drop to alpha 0 (zero occlusion) and make it
     * non-touchable, returning them so [restoreOcclusion] can put them back. The dismiss scrim is
     * kept at alpha 0 already, so it never contributes. Live-screen target crosshairs are already
     * non-touchable and display-only, so they pass a synthetic tap through untouched and are not
     * considered here — which is what lets a recorded-target tap dispatch with no delay.
     */
    private fun windowsCovering(x: Float, y: Float): List<Pair<View, WindowManager.LayoutParams>> {
        val covering = mutableListOf<Pair<View, WindowManager.LayoutParams>>()
        keyViews.forEach { kv ->
            val lp = kv.params ?: return@forEach
            if (!kv.isAttachedToWindow) return@forEach
            // Already alpha 0 + non-touchable contributes nothing, so it needn't be dimmed.
            if (lp.alpha == 0f && lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0) return@forEach
            if (windowContains(lp, x, y)) covering += kv as View to lp
        }
        // The control hub is touchable, so if it sits over a tap point it would swallow the injected
        // tap; dim it for the duration like a key. (Users can also just drag it out of the way.)
        controlHub?.let { hub ->
            val lp = controlHubParams
            if (lp != null && hub.isAttachedToWindow && windowContains(lp, x, y)) covering += hub to lp
        }
        return covering
    }

    private fun dimWindows(covering: List<Pair<View, WindowManager.LayoutParams>>): List<DimmedWindow> {
        val dimmed = mutableListOf<DimmedWindow>()
        covering.forEach { (view, lp) ->
            dimmed += DimmedWindow(view, lp, lp.alpha, lp.flags)
            lp.alpha = 0f
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            runCatching { wm.updateViewLayout(view, lp) }
        }
        return dimmed
    }

    private fun restoreOcclusion(dimmed: List<DimmedWindow>) {
        dimmed.forEach { d ->
            d.lp.alpha = d.alpha
            d.lp.flags = d.flags
            if (d.view.isAttachedToWindow) runCatching { wm.updateViewLayout(d.view, d.lp) }
        }
    }

    private fun windowContains(lp: WindowManager.LayoutParams, x: Float, y: Float): Boolean {
        if (lp.width <= 0 || lp.height <= 0) return true
        return x >= lp.x && x < lp.x + lp.width && y >= lp.y && y < lp.y + lp.height
    }

    // --- Record tap target ----------------------------------------------------

    private fun startRecording(keyId: String) {
        cleanupRecordViews()
        recordingKeyId = keyId
        refreshControlHub()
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
        captureLayer?.let { runCatching { wm.removeView(it) } }
        captureLayer = null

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
        // The capture point is in current screen coords; store it in the natural frame.
        val (nx, ny) = screenToNatural(x.toInt(), y.toInt())
        key.targetX = nx
        key.targetY = ny
        KeyStore.save(this, list)
        reloadKeys()
        Toast.makeText(this, "Target set \u2713", Toast.LENGTH_SHORT).show()
    }

    private fun cancelRecording() {
        cleanupRecordViews()
        recordingKeyId = null
        refreshControlHub()
        Toast.makeText(this, "Recording cancelled", Toast.LENGTH_SHORT).show()
    }

    private fun cleanupRecordViews() {
        recordBar?.let { runCatching { wm.removeView(it) } }
        recordBar = null
        captureLayer?.let { runCatching { wm.removeView(it) } }
        captureLayer = null
    }

    // --- Edit mode ------------------------------------------------------------

    private fun setEditMode(enabled: Boolean) {
        editMode = enabled
        if (enabled && buttonsHidden) {
            // Editing implies the buttons are visible; re-add them (they were removed while hidden).
            buttonsHidden = false
            KeyStore.load(this).filter { it.enabled }.forEach { addKeyView(it) }
        }
        if (!enabled) {
            removeKeyMenu()
            removeCustomizePanel()
        }
        keyViews.forEach { it.editMode = enabled }
        updateDismissScrim()
        refreshTargetMarkers()
        refreshViewMarkers()
        refreshEditToolbar()
        refreshControlHub()
        updateNotification()
    }

    /**
     * Temporarily hides or restores the buttons without stopping the service. While hidden, only the
     * control hub stays on screen so the user can interact with what's underneath, then bring the
     * buttons back. No-op while editing (edit mode always shows the buttons).
     */
    private fun setButtonsHidden(hidden: Boolean) {
        if (buttonsHidden == hidden || editMode) return
        buttonsHidden = hidden
        if (hidden) {
            removeAllKeyViews()
            removeViewMarkers()
        } else {
            reloadKeys()
            refreshViewMarkers()
        }
        refreshControlHub()
        updateNotification()
    }

    /** Tears the overlay down completely; invoked by the toolbar Exit button. */
    private fun exitOverlay() {
        stopSelf()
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
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // The scrim renders nothing, so keep its window fully transparent. At any visible alpha
            // it would occlude injected taps everywhere and Android's tapjacking guard would drop
            // them before they reached the app below.
            alpha = 0f
        }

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
        viewMarkers.forEach { runCatching { wm.removeView(it.view) } }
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
        if (editMode) return
        val density = resources.displayMetrics.density
        val (sw, sh) = screenSize()
        keyViews.forEach { kv ->
            val c = kv.config
            if (c.targetX < 0 || c.targetY < 0) return@forEach
            // A Hidden target shows nothing over the live screen (the tap still happens).
            if (c.targetStyle == KeyConfig.Companion.TargetStyle.HIDDEN) return@forEach
            val size = (38 * density * targetScale(c)).toInt()
            val marker = TargetCrosshairView(
                this, "", targetTint(c),
                mini = true, style = c.targetStyle, scale = targetScale(c), opacityPct = c.targetOpacity
            )
            // The live-screen crosshair is display-only and non-touchable: a synthetic tap passes
            // straight through it with no per-tap window change, so targeted taps fire instantly
            // (no occlusion-suppression delay). The target is customised via the button's long-press
            // menu or by entering edit mode (where a full, draggable crosshair replaces this one).
            val lp = WindowManager.LayoutParams(
                size, size,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                val (scx, scy) = naturalToScreen(c.targetX, c.targetY)
                x = (scx - size / 2).coerceIn(0, max(0, sw - size))
                y = (scy - size / 2).coerceIn(0, max(0, sh - size))
            }
            viewMarkers.add(ViewMarker(marker, lp, c))
            runCatching { wm.addView(marker, lp) }
        }
    }

    private fun removeTargetMarkers() {
        clearMarkerLongPress()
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

    private fun targetScale(config: KeyConfig): Float = config.targetSize.coerceIn(50, 160) / 100f

    /** The crosshair colour: an explicit [KeyConfig.targetColor], or the button's colour when unset (0). */
    private fun targetTint(config: KeyConfig): Int =
        (if (config.targetColor == 0) config.backgroundColor else config.targetColor) or 0xFF000000.toInt()

    private fun addTargetMarker(keyView: OverlayKeyView) {
        val config = keyView.config
        val density = resources.displayMetrics.density
        val scale = targetScale(config)
        val size = (150 * density * scale).toInt()
        val keyLp = keyView.params

        // While editing, a Hidden target is shown as a faint crosshair ghost so it can still be
        // grabbed, moved and customised; over the live screen (refreshViewMarkers) it draws nothing.
        val hidden = config.targetStyle == KeyConfig.Companion.TargetStyle.HIDDEN
        val drawStyle = if (hidden) KeyConfig.Companion.TargetStyle.CROSSHAIR else config.targetStyle
        val drawOpacity = if (hidden) 45 else config.targetOpacity

        val marker = TargetCrosshairView(
            this, config.label, targetTint(config),
            mini = false, style = drawStyle, scale = scale, opacityPct = drawOpacity
        )

        val (sw, sh) = screenSize()
        // Targets are stored in the natural frame; translate to current screen coords for placement.
        // For an unset target, fall back to just below the (screen-space) key.
        val (centerX, centerY) = if (config.targetX >= 0 && config.targetY >= 0) {
            naturalToScreen(config.targetX, config.targetY)
        } else {
            val fx = keyLp?.let { it.x + it.width / 2 } ?: config.x
            val fy = keyLp?.let { it.y + it.height + size / 2 } ?: (config.y + config.height + size / 2)
            fx to fy
        }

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
                    markerLongPressed = false
                    scheduleMarkerLongPress(chosen)
                }
                MotionEvent.ACTION_MOVE -> {
                    val chosen = activeMarker
                    if (chosen != null) {
                        val dx = event.rawX - markerDownX
                        val dy = event.rawY - markerDownY
                        if (abs(dx) > slop || abs(dy) > slop) {
                            markerMoved = true
                            clearMarkerLongPress()
                        }
                        if (markerMoved && !markerLongPressed) {
                            chosen.lp.x = markerStartX + dx.toInt()
                            chosen.lp.y = markerStartY + dy.toInt()
                            runCatching { wm.updateViewLayout(chosen.view, chosen.lp) }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    clearMarkerLongPress()
                    val chosen = activeMarker
                    if (chosen != null && markerMoved && !markerLongPressed) {
                        // Convert the dragged screen centre back into the natural frame for storage.
                        val (nx, ny) = screenToNatural(chosen.lp.x + chosen.size / 2, chosen.lp.y + chosen.size / 2)
                        chosen.config.targetX = nx
                        chosen.config.targetY = ny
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

    private fun scheduleMarkerLongPress(marker: TargetMarker) {
        clearMarkerLongPress()
        val r = Runnable {
            if (!markerMoved && editMode && marker.view.isAttachedToWindow) {
                markerLongPressed = true
                marker.view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onTargetLongPressed(marker.config)
            }
        }
        markerLongPressRunnable = r
        handler.postDelayed(r, android.view.ViewConfiguration.getLongPressTimeout().toLong())
    }

    private fun clearMarkerLongPress() {
        markerLongPressRunnable?.let { handler.removeCallbacks(it) }
        markerLongPressRunnable = null
    }

    private fun refreshEditToolbar() {
        if (editMode) {
            if (editToolbar == null) addEditToolbar()
        } else {
            editToolbar?.let { runCatching { wm.removeView(it) } }
            editToolbar = null
        }
    }

    // --- Floating control hub -------------------------------------------------

    /**
     * Shows the always-available control hub whenever the overlay is live and not in a mode that
     * already owns the screen (editing has its own toolbar; recording takes over full-screen). The
     * hub is the single, discoverable on-screen entry point for showing/hiding buttons, editing,
     * adding, opening the app and closing the overlay.
     */
    private fun refreshControlHub() {
        val shouldShow = isRunning && !editMode && recordingKeyId == null && captureLayer == null
        if (shouldShow) {
            if (controlHub == null) addControlHub() else updateHubAppearance()
        } else {
            removeControlHub()
        }
    }

    private fun removeControlHub() {
        controlHub?.let { runCatching { wm.removeView(it) } }
        controlHub = null
        controlHubParams = null
    }

    /** Tints the hub's ring amber while the buttons are hidden, so its state reads at a glance. */
    private fun updateHubAppearance() {
        val hub = controlHub ?: return
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val hidden = buttonsHidden
        hub.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xCC1A1A1A.toInt())
            setStroke(if (hidden) dp(2) else dp(1), if (hidden) 0xFFFFB300.toInt() else 0x55FFFFFF)
        }
        hub.contentDescription = if (hidden) "Precision Buttons \u2014 buttons hidden" else "Precision Buttons controls"
    }

    private fun addControlHub() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val sizePx = dp(46)

        val hub = ImageView(this).apply {
            setImageDrawable(getDrawable(R.drawable.ic_hub))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(11)
            setPadding(pad, pad, pad, pad)
            elevation = dp(6).toFloat()
        }

        val lp = WindowManager.LayoutParams(
            sizePx, sizePx,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        val (sw, sh) = screenSize()
        val saved = KeyStore.loadHubPosition(this)
        if (saved != null) {
            lp.x = saved.first.coerceIn(0, max(0, sw - sizePx))
            lp.y = saved.second.coerceIn(0, max(0, sh - sizePx))
        } else {
            lp.x = sw - sizePx - dp(8)
            lp.y = (sh * 0.30f).toInt()
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val slop = 8 * density
        hub.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y; dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) {
                        lp.x = startX + dx.toInt()
                        lp.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(hub, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        val (w, h) = screenSize()
                        // Snap to the nearest side edge and clamp vertically, then remember it.
                        lp.x = if (lp.x + sizePx / 2 < w / 2) dp(8) else w - sizePx - dp(8)
                        lp.y = lp.y.coerceIn(dp(8), max(dp(8), h - sizePx - dp(8)))
                        runCatching { wm.updateViewLayout(hub, lp) }
                        KeyStore.saveHubPosition(this, lp.x, lp.y)
                    } else {
                        showHubMenu()
                    }
                    true
                }
                else -> false
            }
        }

        controlHub = hub
        controlHubParams = lp
        updateHubAppearance()
        runCatching { wm.addView(hub, lp) }
    }

    /** Compact controls menu opened by tapping the hub, anchored beside it. */
    private fun showHubMenu() {
        removeKeyMenu()
        removeCustomizePanel()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xF21F1F24.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(10).toFloat()
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }

        val header = TextView(this).apply {
            text = "Precision Buttons"
            setTextColor(0xFFBBBBBB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.06f
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        card.addView(header)

        fun item(glyph: String, text: String, destructive: Boolean, onClick: () -> Unit) {
            val row = TextView(this).apply {
                this.text = "$glyph\u2002$text"
                setTextColor(if (destructive) 0xFFFF6B6B.toInt() else 0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(13), dp(34), dp(13))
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

        if (buttonsHidden) {
            item("\u25CE", "Show buttons", false) { setButtonsHidden(false) }
        } else {
            item("\u2298", "Hide buttons", false) { setButtonsHidden(true) }
        }
        item("\u270E", "Edit buttons", false) { setEditMode(true) }
        item("\uFF0B", "Add button", false) {
            setEditMode(true)
            addKeyFromOverlay()
        }
        item("\u2197\uFE0E", "Open app", false) { openApp() }
        item("\u2715", "Close overlay", true) { exitOverlay() }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        card.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) removeKeyMenu()
            false
        }

        keyMenu = card
        addCompositeScrim()
        val hubLp = controlHubParams
        val ax = hubLp?.x ?: 0
        val ay = hubLp?.y ?: 0
        val aw = hubLp?.width ?: dp(46)
        val ah = hubLp?.height ?: dp(46)
        positionMenuOnLayout(card, lp) { cw, ch ->
            placeMenuAvoiding(cw, ch, anchorX = ax, anchorY = ay, anchorW = aw, anchorH = ah)
        }
        card.alpha = 0f
        runCatching { wm.addView(card, lp) }
    }

    private fun addEditToolbar() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        // The whole toolbar lives in a vertical container: an "EDITING" status badge on top, with
        // the controls row beneath it, so it's always obvious the overlay is in edit mode.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            // One uniform panel: the EDITING header and the controls row share this single background.
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(0xEE1A1A1A.toInt())
            }
        }

        val accent = 0xFFFFB300.toInt() // amber — signals "edit mode", distinct from the green Done
        val badge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(6), dp(12), dp(6))
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(7) }
        }
        val badgeText = TextView(this).apply {
            text = "EDITING"
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.14f
            includeFontPadding = false
        }
        badge.addView(dot)
        badge.addView(badgeText)
        root.addView(badge, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // Hairline separating the header from the controls, so they read as one panel (no gap).
        val headerDivider = View(this).apply {
            setBackgroundColor(0x22FFFFFF)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        }
        root.addView(headerDivider)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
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
        val dragListener = View.OnTouchListener { _, event ->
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
                        runCatching { wm.updateViewLayout(root, lp) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        val (sw, sh) = screenSize()
                        lp.x = lp.x.coerceIn(0, max(0, sw - root.width))
                        lp.y = lp.y.coerceIn(0, max(0, sh - root.height))
                        runCatching { wm.updateViewLayout(root, lp) }
                        KeyStore.saveToolbarPosition(this, lp.x, lp.y)
                    }
                }
            }
            true
        }
        dragHandle.setOnTouchListener(dragListener)
        // The EDITING header is also a drag surface, so the panel can be moved by its top bar.
        badge.setOnTouchListener(dragListener)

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
        bar.addView(toolbarButton("Add") { addKeyFromOverlay() })
        bar.addView(toolbarButton("Open") { openApp() })
        bar.addView(toolbarButton("Close") { exitOverlay() })

        // A green check in its own column on the right confirms the edits and returns to the normal
        // (read-only) keys. Tapping empty space does the same, but this makes "I'm done" obvious.
        val rightDivider = View(this).apply {
            setBackgroundColor(0x55FFFFFF)
            layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                topMargin = dp(2)
                bottomMargin = dp(2)
                marginStart = dp(2)
                marginEnd = dp(8)
            }
        }
        val doneCheck = ImageView(this).apply {
            setImageDrawable(getDrawable(R.drawable.ic_check))
            imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFF4CAF50.toInt())
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isClickable = true
            contentDescription = "Done editing"
            setOnClickListener { setEditMode(false) }
            // MATCH_PARENT height, inset by the same ~6dp the Material buttons reserve top/bottom, so
            // the green fill lines up with the buttons' visible (inset) fill rather than towering over it.
            layoutParams = LinearLayout.LayoutParams(dp(36), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        }
        bar.addView(rightDivider)
        bar.addView(doneCheck)
        root.addView(bar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val saved = KeyStore.loadToolbarPosition(this)
        if (saved != null) {
            lp.x = saved.first
            lp.y = saved.second
        } else {
            lp.y = dp(40)
        }

        editToolbar = root
        runCatching { wm.addView(root, lp) }

        // The bar's width is only known after layout; center it (first run) and clamp into bounds.
        root.post {
            val (sw, sh) = screenSize()
            if (saved == null) lp.x = max(0, (sw - root.width) / 2)
            lp.x = lp.x.coerceIn(0, max(0, sw - root.width))
            lp.y = lp.y.coerceIn(0, max(0, sh - root.height))
            runCatching { wm.updateViewLayout(root, lp) }
        }
    }

    private fun addKeyFromOverlay() {
        val (sw, sh) = screenSize()
        val size = 160
        val existing = KeyStore.load(this)
        val density = resources.displayMetrics.density
        // Cascade each new key from screen centre so successive adds never stack invisibly.
        val step = (28 * density).toInt()
        val offset = (existing.size % 6) * step
        val (ncx, ncy) = screenToNatural(sw / 2 + offset, sh / 2 + offset)
        val key = KeyConfig(
            label = KeyConfig.nextLabel(existing),
            x = ncx - size / 2,
            y = ncy - size / 2,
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
        removeCompositeScrimIfIdle()
    }

    /**
     * Adds the full-screen composition scrim above the current windows (so a subsequently added
     * popup sits above it). No-op if already present. See [compositeScrim]. The tiny 1/255 black
     * tint is imperceptible but makes it a real blending layer that forces GPU composition below.
     */
    private fun addCompositeScrim() {
        if (compositeScrim != null) return
        val scrim = View(this).apply { setBackgroundColor(0x01000000) }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        compositeScrim = scrim
        runCatching { wm.addView(scrim, lp) }
    }

    /** Removes the composition scrim once no popup (menu or customize panel) needs it. */
    private fun removeCompositeScrimIfIdle() {
        if (keyMenu != null || customizePanel != null) return
        compositeScrim?.let { runCatching { wm.removeView(it) } }
        compositeScrim = null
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
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(10).toFloat()
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }

        val header = TextView(this).apply {
            text = config.label.ifBlank { "Button" }
            setTextColor(0xFFBBBBBB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.06f
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        card.addView(header)

        fun item(glyph: String, text: String, destructive: Boolean, onClick: () -> Unit) {
            val row = TextView(this).apply {
                this.text = "$glyph\u2002$text"
                setTextColor(if (destructive) 0xFFFF6B6B.toInt() else 0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(13), dp(34), dp(13))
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
        item("\u2316", if (config.targetX >= 0) "Move target" else "Set target", false) {
            startRecording(config.id)
        }
        item("\u2715", "Delete", true) { deleteKey(config) }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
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
        addCompositeScrim()
        // Anchor to the visible button body, not the padded edit-mode window, so the menu sits flush.
        val r = keyView.bodyScreenRect()
        positionMenuOnLayout(card, lp) { cw, ch ->
            placeMenuAvoiding(cw, ch,
                anchorX = r.left, anchorY = r.top,
                anchorW = r.width(), anchorH = r.height())
        }
        card.alpha = 0f
        runCatching { wm.addView(card, lp) }
    }

    /**
     * Keeps an alpha-0 popup [card] correctly positioned as its WRAP_CONTENT window settles: a
     * global-layout listener recomputes [compute] (given the card's current width/height) whenever
     * the height changes, so the final (taller) layout repositions it instead of leaving it placed
     * from a stale, too-short first measurement. Reveals the card once positioned.
     */
    private fun positionMenuOnLayout(
        card: View,
        lp: WindowManager.LayoutParams,
        compute: (cw: Int, ch: Int) -> Pair<Int, Int>
    ) {
        var lastH = -1
        val listener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (!card.isAttachedToWindow) return
                val h = card.height
                if (h <= 0 || h == lastH) return
                lastH = h
                val (x, y) = compute(card.width, h)
                lp.x = x
                lp.y = y
                runCatching { wm.updateViewLayout(card, lp) }
                card.post { card.alpha = 1f }
            }
        }
        card.viewTreeObserver.addOnGlobalLayoutListener(listener)
        // Remove the listener when the menu detaches, otherwise it stays registered on the window's
        // ViewTreeObserver and leaks the detached card (and this service) every time a menu is shown.
        card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                runCatching { card.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
                card.removeOnAttachStateChangeListener(this)
            }
        })
    }

    /**
     * Positions a popup card next to an anchor rectangle (a button or target, screen coords) without
     * covering it, and clearly connected to it. Tries below, above, right, then left — each centred
     * on the anchor and clamped onto screen — and uses the first that fits fully; if none fits, it
     * uses whichever needs the least clamping. Centring on the anchor keeps it obvious which element
     * the menu belongs to (overlapping a neighbouring button is preferable to drifting away).
     */
    private fun placeMenuAvoiding(
        cw: Int, ch: Int, anchorX: Int, anchorY: Int, anchorW: Int, anchorH: Int
    ): Pair<Int, Int> {
        val (sw, sh) = screenSize()
        val gap = 0
        val m = (8 * resources.displayMetrics.density).toInt()
        val maxX = max(m, sw - cw - m)
        val maxY = max(m, sh - ch - m)
        fun clampX(v: Int) = v.coerceIn(m, maxX)
        fun clampY(v: Int) = v.coerceIn(m, maxY)
        val acx = anchorX + anchorW / 2
        val acy = anchorY + anchorH / 2

        // Candidate placements, each centred on the anchor on its cross axis.
        data class Cand(val x: Int, val y: Int, val fits: Boolean)
        val below = Cand(clampX(acx - cw / 2), anchorY + anchorH + gap, anchorY + anchorH + gap + ch <= sh - m)
        val above = Cand(clampX(acx - cw / 2), anchorY - gap - ch, anchorY - gap - ch >= m)
        val right = Cand(anchorX + anchorW + gap, clampY(acy - ch / 2), anchorX + anchorW + gap + cw <= sw - m)
        val left = Cand(anchorX - gap - cw, clampY(acy - ch / 2), anchorX - gap - cw >= m)

        val ordered = listOf(below, above, right, left)
        ordered.firstOrNull { it.fits }?.let { return it.x to it.y }
        // Nothing fits fully: prefer above/below (kept horizontally centred on the anchor), clamped.
        return clampX(acx - cw / 2) to clampY(if (acy > sh / 2) anchorY - gap - ch else anchorY + anchorH + gap)
    }

    /** Long-pressing a target enters edit mode (like a button) then opens the target action menu. */
    private fun onTargetLongPressed(config: KeyConfig) {
        if (!editMode) setEditMode(true)
        showTargetMenu(config)
    }

    /**
     * Compact action menu for a tap target, mirroring the per-button menu: opened by long-pressing
     * the crosshair, it lists Customize (style/size/colour/opacity) and Clear tap target. Anchored
     * to the target point and reusing [keyMenu] so only one menu shows at a time.
     */
    private fun showTargetMenu(config: KeyConfig) {
        removeKeyMenu()
        removeCustomizePanel()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xF21F1F24.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(10).toFloat()
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }

        val header = TextView(this).apply {
            text = "Target"
            setTextColor(0xFFBBBBBB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.06f
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        card.addView(header)

        fun item(glyph: String, text: String, destructive: Boolean, onClick: () -> Unit) {
            val row = TextView(this).apply {
                this.text = "$glyph\u2002$text"
                setTextColor(if (destructive) 0xFFFF6B6B.toInt() else 0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(13), dp(34), dp(13))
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

        item("\u270E", "Customize", false) { showTargetCustomizePanel(config) }
        item("\u2316", "Clear target", true) { clearTarget(config) }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        card.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) removeKeyMenu()
            false
        }

        keyMenu = card
        addCompositeScrim()
        val (sw, sh) = screenSize()
        val live = keyViews.firstOrNull { it.config.id == config.id }?.config ?: config
        val (anchorX, anchorY) = if (live.targetX >= 0 && live.targetY >= 0)
            naturalToScreen(live.targetX, live.targetY) else (sw / 2 to sh / 2)
        // Anchor to the visible crosshair bounds (not its large empty window) so the menu sits flush.
        val markerView = targetMarkers.firstOrNull { it.config.id == config.id }?.view
        val ext = markerView?.contentExtents()
        positionMenuOnLayout(card, lp) { cw, ch ->
            if (ext != null) {
                placeMenuAvoiding(cw, ch,
                    anchorX = (anchorX - ext.left).toInt(), anchorY = (anchorY - ext.top).toInt(),
                    anchorW = (ext.left + ext.right).toInt(), anchorH = (ext.top + ext.bottom).toInt())
            } else {
                val r = (24 * resources.displayMetrics.density).toInt()
                placeMenuAvoiding(cw, ch, anchorX - r, anchorY - r, r * 2, r * 2)
            }
        }
        card.alpha = 0f
        runCatching { wm.addView(card, lp) }
    }

    /** Clears a key's recorded tap target so it taps where the button sits. */
    private fun clearTarget(config: KeyConfig) {
        val live = keyViews.firstOrNull { it.config.id == config.id }?.config ?: config
        live.targetX = -1
        live.targetY = -1
        KeyStore.upsert(this, live)
        refreshTargetMarkers()
        refreshViewMarkers()
        Toast.makeText(this, "Tap target cleared \u2014 taps where the button sits", Toast.LENGTH_SHORT).show()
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
        if (KeyStore.load(this).size <= 1) {
            Toast.makeText(
                this,
                "Can\u2019t delete the last button \u2014 a profile needs at least one",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        KeyStore.delete(this, config.id)
        reloadKeys()
        Toast.makeText(this, "Deleted \u201C${config.label}\u201D", Toast.LENGTH_SHORT).show()
    }

    // --- In-overlay customize panel ------------------------------------------

    private val swatchPalette = listOf(
        0xFF3F51B5.toInt(), 0xFFF44336.toInt(), 0xFF4CAF50.toInt(),
        0xFFFF9800.toInt(), 0xFF9C27B0.toInt(), 0xFF00BCD4.toInt(),
        0xFF000000.toInt(), 0xFFFFFFFF.toInt()
    )

    private fun removeCustomizePanel() {
        customizePanel?.let { runCatching { wm.removeView(it) } }
        customizePanel = null
        removeCompositeScrimIfIdle()
    }

    /**
     * Bottom-docked panel for editing a single key (name, colours, opacity, corner radius, text
     * size) entirely on the overlay, with a live sample button at the top and live preview on the
     * on-screen key. "Set tap target" hands off to the existing record flow; "Done" persists and
     * closes.
     */
    private fun showCustomizePanel(config: KeyConfig) {
        removeKeyMenu()
        removeCustomizePanel()
        val keyView = keyViews.firstOrNull { it.config.id == config.id }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        // Base the working draft on the live key so its current dragged position/size is preserved.
        val draft = (keyView?.config ?: config).copy()
        // Assigned once the in-panel sample exists; preview() drives both the real key and the sample.
        var refreshSample: () -> Unit = {}
        fun preview() {
            refreshSample()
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

        // A live sample button sits above the editor so changes are visible even when the real key
        // is behind the panel or off elsewhere. It mirrors the draft and shrinks to fit the strip.
        val sample = TextView(this).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        val sampleArea = FrameLayout(this).apply {
            setPadding(0, dp(2), 0, dp(12))
            addView(sample, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
        }
        container.addView(sampleArea)

        fun updateButtonSample() {
            val maxH = dp(88)
            val factor = (maxH.toFloat() / draft.height.coerceAtLeast(1)).coerceAtMost(1f)
            val w = (draft.width * factor).toInt().coerceIn(dp(48), dp(220))
            val h = (draft.height * factor).toInt().coerceIn(dp(40), maxH)
            sample.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
            sample.background = GradientDrawable().apply {
                setColor(draft.backgroundColor or 0xFF000000.toInt())
                cornerRadius = draft.cornerRadius * density * factor
            }
            sample.alpha = draft.opacity.coerceIn(15, 100) / 100f
            sample.text = draft.label
            sample.setTextColor(draft.textColor)
            sample.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                draft.textSize * resources.displayMetrics.scaledDensity * factor
            )
            sample.requestLayout()
        }
        refreshSample = ::updateButtonSample
        updateButtonSample()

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
        addCompositeScrim()
        // Hidden until the post pass raises it above the keys (see showKeyMenu for why this device
        // needs an explicit updateViewLayout to lift a window), avoiding a flash beneath bottom keys.
        container.alpha = 0f
        runCatching { wm.addView(container, lp) }

        // Cap the panel so tall content scrolls instead of covering the whole screen, then raise +
        // reveal it.
        container.post {
            val sh = screenSize().second
            val maxH = (sh * 0.72f).toInt()
            if (container.height > maxH) {
                val svParams = binding.root.layoutParams
                svParams.height = (maxH - header.height - footer.height - sampleArea.height)
                    .coerceAtLeast(dp(120))
                binding.root.layoutParams = svParams
                lp.height = maxH
                binding.root.requestLayout()
            }
            runCatching { wm.updateViewLayout(container, lp) }
            container.post { container.alpha = 1f }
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

    /** Lifts the open customize/target panel back above any windows added after it (e.g. rebuilt
     *  markers). On this device updateViewLayout raises a window to the top of its layer. */
    private fun raiseCustomizePanel() {
        val p = customizePanel ?: return
        val lp = p.layoutParams as? WindowManager.LayoutParams ?: return
        if (p.isAttachedToWindow) runCatching { wm.updateViewLayout(p, lp) }
    }

    /**
     * Bottom-docked panel for customising a key's tap target (crosshair) via long-press: style
     * (incl. Hidden), size, colour and opacity, with a live sample at the top and a live preview on
     * the on-screen crosshair. Persists immediately as the user edits (the marker reflects the live
     * config), so "Done" simply closes.
     */
    private fun showTargetCustomizePanel(config: KeyConfig) {
        removeKeyMenu()
        removeCustomizePanel()
        // Enter edit mode first (like long-pressing a button), so the live mini-crosshair is replaced
        // by the larger draggable edit marker — which is added before this panel and therefore stays
        // behind it — and so the target can also be repositioned while customizing.
        if (!editMode) setEditMode(true)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val draft = config.copy()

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
            setPadding(dp(20), dp(8), dp(20), dp(16))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(2))
        }
        val title = TextView(this).apply {
            text = "Target"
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
            setOnClickListener { removeCustomizePanel() }
        }
        header.addView(title)
        header.addView(close)
        container.addView(header)

        // Live sample, drawn on a dark tile so any colour reads. Recreated on every change because
        // the crosshair view's style/size/colour/opacity are fixed at construction.
        val sampleArea = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF101014.toInt())
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(132)
            ).apply { topMargin = dp(6); bottomMargin = dp(12) }
        }
        container.addView(sampleArea)

        fun updateTargetSample() {
            sampleArea.removeAllViews()
            val hidden = draft.targetStyle == KeyConfig.Companion.TargetStyle.HIDDEN
            val sampleScale = (draft.targetSize.coerceIn(50, 160) / 100f) * 0.62f
            val tcv = TargetCrosshairView(
                this, "", targetTint(draft),
                mini = false,
                style = if (hidden) KeyConfig.Companion.TargetStyle.CROSSHAIR else draft.targetStyle,
                scale = sampleScale,
                opacityPct = if (hidden) 40 else draft.targetOpacity
            )
            sampleArea.addView(tcv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
            if (hidden) {
                val cap = TextView(this).apply {
                    text = "Hidden \u2014 no marker shown on screen"
                    setTextColor(0xFFBBBBBB.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    gravity = Gravity.CENTER
                }
                sampleArea.addView(cap, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                ).apply { bottomMargin = dp(8) })
            }
        }

        fun previewTarget() {
            updateTargetSample()
            val liveCfg = keyViews.firstOrNull { it.config.id == config.id }?.config
            if (liveCfg != null) {
                liveCfg.targetStyle = draft.targetStyle
                liveCfg.targetSize = draft.targetSize
                liveCfg.targetColor = draft.targetColor
                liveCfg.targetOpacity = draft.targetOpacity
                KeyStore.upsert(this, liveCfg)
            } else {
                KeyStore.upsert(this, draft)
            }
            refreshTargetMarkers()
            refreshViewMarkers()
            raiseCustomizePanel()
        }

        // --- Scrollable controls (so the panel never clips on short/landscape screens) ---
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        container.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // --- Style picker ---
        content.addView(sectionLabel("Style"))
        val styleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val styleChips = mutableMapOf<Int, TextView>()
        fun refreshStyleChips() {
            styleChips.forEach { (style, chip) ->
                val sel = style == draft.targetStyle
                chip.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(9).toFloat()
                    setColor(if (sel) 0xFF3F51B5.toInt() else 0x22FFFFFF)
                    setStroke(dp(if (sel) 2 else 1), if (sel) 0xFFFFFFFF.toInt() else 0x33FFFFFF)
                }
                chip.setTextColor(if (sel) 0xFFFFFFFF.toInt() else 0xFFCCCCCC.toInt())
            }
        }
        KeyConfig.Companion.TargetStyle.ALL.forEach { style ->
            val chip = TextView(this).apply {
                text = KeyConfig.Companion.TargetStyle.name(style)
                isAllCaps = false
                maxLines = 1
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                isClickable = true
                setOnClickListener {
                    draft.targetStyle = style
                    refreshStyleChips()
                    previewTarget()
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(5) }
            }
            styleChips[style] = chip
            styleRow.addView(chip)
        }
        content.addView(styleRow)
        refreshStyleChips()

        // --- Size ---
        val sizeValue = sectionLabel("Size: ${draft.targetSize}%")
        content.addView(sizeValue)
        content.addView(SeekBar(this).apply {
            max = 160
            progress = draft.targetSize
            setOnSeekBarChangeListener(seekListener {
                val v = max(50, it)
                draft.targetSize = v
                sizeValue.text = "Size: ${v}%"
                previewTarget()
            })
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })

        // --- Opacity ---
        val opacityValue = sectionLabel("Opacity: ${draft.targetOpacity}%")
        content.addView(opacityValue)
        content.addView(SeekBar(this).apply {
            max = 100
            progress = draft.targetOpacity
            setOnSeekBarChangeListener(seekListener {
                val v = max(15, it)
                draft.targetOpacity = v
                opacityValue.text = "Opacity: ${v}%"
                previewTarget()
            })
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })

        // --- Colour (with a "follow button" option) ---
        content.addView(sectionLabel("Color"))
        val colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        content.addView(colorRow)
        buildTargetSwatches(colorRow, draft.targetColor, config.backgroundColor) {
            draft.targetColor = it
            previewTarget()
        }

        val done = Button(this).apply {
            text = "Done"
            isAllCaps = false
            setOnClickListener { removeCustomizePanel() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        container.addView(done)

        updateTargetSample()

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM }

        container.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) removeCustomizePanel()
            false
        }

        customizePanel = container
        addCompositeScrim()
        container.alpha = 0f
        runCatching { wm.addView(container, lp) }
        container.post {
            // Cap total height so the scrollable controls shrink instead of pushing Done off-screen.
            val sh = screenSize().second
            val maxH = (sh * 0.78f).toInt()
            if (container.height > maxH) {
                val overflow = container.height - maxH
                val sp = scroll.layoutParams
                sp.height = (scroll.height - overflow).coerceAtLeast(dp(120))
                scroll.layoutParams = sp
                lp.height = maxH
                scroll.requestLayout()
            }
            runCatching { wm.updateViewLayout(container, lp) }
            container.post { container.alpha = 1f }
        }
    }

    /** A left-aligned section label used by the target panel. */
    private fun sectionLabel(text: String): TextView {
        val density = resources.displayMetrics.density
        return TextView(this).apply {
            this.text = text
            setTextColor(0xFFE0E0E0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, (10 * density).toInt(), 0, (6 * density).toInt())
        }
    }

    /**
     * Builds the target colour row: a leading "follow button" chip (value 0, drawn in the button's
     * colour with an A badge) followed by the standard palette. [selected] 0 highlights the follow
     * chip; otherwise the matching swatch.
     */
    private fun buildTargetSwatches(row: LinearLayout, selected: Int, buttonColor: Int, onPick: (Int) -> Unit) {
        row.removeAllViews()
        val density = resources.displayMetrics.density
        val sizePx = (40 * density).toInt()
        val marginPx = (6 * density).toInt()
        val values = listOf(0) + swatchPalette
        val chips = mutableListOf<View>()

        fun refresh(picked: Int) {
            chips.forEachIndexed { i, v ->
                val value = values[i]
                val shown = if (value == 0) buttonColor or 0xFF000000.toInt() else value
                val sel = if (value == 0) picked == 0
                    else picked != 0 && (value and 0xFFFFFF) == (picked and 0xFFFFFF)
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(shown)
                    setStroke((if (sel) 3 else 1).times(density).toInt(),
                        if (sel) 0xFFFFFFFF.toInt() else 0x33FFFFFF)
                }
            }
        }

        values.forEach { value ->
            val v = TextView(this).apply {
                if (value == 0) {
                    text = "A"
                    gravity = Gravity.CENTER
                    setTextColor(0xFFFFFFFF.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                }
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply { marginEnd = marginPx }
                isClickable = true
                setOnClickListener { onPick(value); refresh(value) }
            }
            row.addView(v)
            chips.add(v)
        }
        refresh(selected)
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
                    val isPicked = (swatchPalette[i] and 0xFFFFFF) == (picked and 0xFFFFFF)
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
            .addAction(0, getString(R.string.action_add), action(ACTION_ADD, 4))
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

        const val CHANNEL_ID = "precisionbuttons_overlay"
        const val NOTIF_ID = 42

        const val ACTION_REFRESH = "com.precisionbuttons.app.REFRESH"
        const val ACTION_TOGGLE_EDIT = "com.precisionbuttons.app.TOGGLE_EDIT"
        const val ACTION_ENTER_EDIT = "com.precisionbuttons.app.ENTER_EDIT"
        const val ACTION_OPEN = "com.precisionbuttons.app.OPEN"
        const val ACTION_ADD = "com.precisionbuttons.app.ADD"
        const val ACTION_STOP = "com.precisionbuttons.app.STOP"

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
