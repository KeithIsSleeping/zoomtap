package com.precisionbuttons.app.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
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
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.text.InputType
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
import com.precisionbuttons.app.ProjectionRequestActivity
import com.precisionbuttons.app.R
import com.precisionbuttons.app.data.KeyStore
import com.precisionbuttons.app.databinding.DialogKeyEditorBinding
import com.precisionbuttons.app.model.KeyConfig
import com.precisionbuttons.app.model.Profile
import com.precisionbuttons.app.widget.OverlayKeyView
import com.precisionbuttons.app.widget.ConnectorView
import com.precisionbuttons.app.widget.MagnifierSourceView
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

    // --- Magnify zones --------------------------------------------------------
    // When on, each key renders a zoomed snapshot of its source region and a tap on it is mapped to
    // the matching source point. This is FREEZE-FRAME: we capture once and hold the image, only
    // re-capturing on discrete events (start, a short beat after a pass-through tap, rotation, or
    // un-hiding). No continuous timer means no repeated hide/redraw, so nothing flickers while the
    // user aims; a non-overlapping layout never blinks at all.
    private var magnifyMode = false
    private var magnifyActive = false
    private var magnifyRefreshScheduled = false
    // Zoom bounds for a magnify zone (source = zone / zoom). Also bound the source-box resize.
    private val MIN_ZOOM = 1.2f
    private val MAX_ZOOM = 32f
    // Hold duration for a pass-through long-press: comfortably beyond the system long-press timeout
    // so the app below reliably registers a long-press.
    private val LONG_PRESS_HOLD_MS = (ViewConfiguration.getLongPressTimeout() + 250).toLong()
    // Delay before re-capturing after a pass-through tap, so the app below has a moment to visually
    // react (ripple, state change) — a 0ms grab would snapshot the pre-reaction frame.
    private val POST_TAP_REFRESH_MS = 50L
    // Zones start invisible and are revealed only once the first frame is applied, so their first
    // appearance is already populated (a clean fade-in, never a blank-then-fill blink).
    private var magnifyNeedsReveal = false
    private val magnifyCaptureRunnable = Runnable { captureMagnifyOnce() }
    // Continuous "live-ish" refresh for the screenshot-interval mode: each completed capture
    // immediately schedules the next, so zones update as fast as the screenshot rate limiter allows.
    // NOTE: measured on a Pixel 10, the framework screenshot floor is ~500ms, so this tops out near
    // ~2 fps — smoother than event-driven, but not video. True live video needs MediaProjection.
    // Target gap between continuous captures; set just above the measured framework floor so each
    // scheduled attempt actually lands (rather than being rejected as "too soon" and doubling).
    private val liveIntervalMs = 500L

    // --- Live video (MediaProjection) -----------------------------------------
    // When live video is enabled and consent is granted, zones are fed by a continuous projection
    // feed (30-60fps) instead of the ~2fps screenshot loop. liveVideoWanted reflects the setting;
    // liveCapturer is non-null while a projection session is running.
    private var liveVideoWanted = false
    private var liveCapturer: LiveCapturer? = null
    private var projectionRequested = false
    // True while live-video mode has lost (or been denied) screen capture. In this state we do NOT
    // fall back to screenshots or show empty zones — the zones are hidden and the notification offers
    // a one-tap resume. Cleared once capture is granted again.
    private var capturePaused = false
    // True once onDestroy has begun tearing the service down. Guards async callbacks (notably the
    // MediaProjection onStop, which is posted to the main thread and can fire AFTER onDestroy) so
    // they don't re-post the foreground notification as a zombie after the service is gone.
    @Volatile private var destroyed = false
    private val liveActive: Boolean get() = liveCapturer?.isRunning == true
    // While a capture is in flight the specific overlay windows a source sits under are momentarily
    // hidden so the screenshot contains only the real screen there (never our zones), preventing the
    // loupe from magnifying our own UI. A failsafe restores them if a capture callback never arrives.
    private var captureHidden = false
    private val captureRestoreFailsafe = Runnable { restoreCaptureHidden() }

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
    private var profileLocked = false
    // Watches for the Home key/gesture so the buttons can auto-minimise into the hub (opt-out
    // setting). Only registered while the overlay is live. True while the fly-into-hub animation
    // runs, so a second Home press mid-animation can't start it twice.
    private var homeWatcher: BroadcastReceiver? = null
    private var hideAnimating = false
    private var controlHub: View? = null
    private var controlHubParams: WindowManager.LayoutParams? = null
    // The hub's centre, stored in the natural (rotation-0) frame so it stays on the same physical
    // spot across orientation changes, just like the keys.
    private var hubNaturalCx = 0
    private var hubNaturalCy = 0

    private val targetMarkers = mutableListOf<TargetMarker>()
    private val viewMarkers = mutableListOf<ViewMarker>()
    // One colored source-region outline per magnify zone (see MagnifierSourceView). Shown whenever
    // magnify mode is on; draggable/resizable only while editing.
    private val sourceBoxes = mutableListOf<SourceBox>()
    // Invisible margin around a source box's window: enough to hold the corner resize handle just
    // outside the tightly-hugging outline. The outline (and crop) sit [magSourcePadPx] inside the
    // window, so this must exceed the max drawn handle radius (16dp) plus the outline gap.
    private val magSourcePadPx by lazy { 20f * resources.displayMetrics.density }
    // Edit-mode dotted "zoom indicator" lines linking each source box to its paired zone.
    private var connectorOverlay: ConnectorView? = null
    private var keyMenu: View? = null
    private var customizePanel: View? = null
    private var nameDialog: View? = null
    private var confirmDialog: View? = null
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

    private class SourceBox(
        val view: MagnifierSourceView,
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
    private var lockNotified = false
    private var markerLongPressRunnable: Runnable? = null

    // Source-box (magnify) drag/resize state.
    private var activeSourceBox: SourceBox? = null
    private var sbDownX = 0f
    private var sbDownY = 0f
    private var sbStartX = 0
    private var sbStartY = 0
    private var sbStartW = 0
    private var sbStartH = 0
    private var sbResizing = false
    private var sbMoved = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        destroyed = false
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
        registerHomeWatcher()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH -> reloadKeys()
            ACTION_TOGGLE_EDIT -> setEditMode(!editMode)
            ACTION_ENTER_EDIT -> {
                // Clear the hidden flag first so reloadKeys and setEditMode share a consistent state
                // and don't each add the zones (which previously produced duplicate windows).
                buttonsHidden = false
                reloadKeys()
                setEditMode(true)
            }
            ACTION_OPEN -> openApp()
            ACTION_HIDE -> {
                KeyAccessibilityService.instance?.collapseNotificationShade()
                if (editMode) setEditMode(false)
                setButtonsHidden(!buttonsHidden)
            }
            ACTION_RESUME_CAPTURE -> {
                KeyAccessibilityService.instance?.collapseNotificationShade()
                resumeCapture()
            }
            ACTION_USE_SCREENSHOTS -> {
                KeyAccessibilityService.instance?.collapseNotificationShade()
                continueInScreenshotMode()
            }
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
            ACTION_PROJECTION_GRANTED -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (data != null) onProjectionGranted(code, data) else onProjectionDenied()
            }
            ACTION_PROJECTION_DENIED -> onProjectionDenied()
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
     * Cheap per-frame guard (called from the live crop) that detects a rotation change the framework
     * callbacks may have missed — notably a 180° flip between the two landscape orientations, where
     * the screen dimensions don't change so onConfigurationChanged/onDisplayChanged often don't fire.
     * If the rotation moved since the last handled one, run the same relayout the callbacks would.
     */
    private fun syncRotationIfChanged() {
        val r = displayRotation()
        if (r == lastRotation) return
        lastRotation = r
        handleDisplayChange()
    }

    /**
     * Re-applies overlay geometry for the current rotation. Keys and the live-screen crosshairs are
     * repositioned in place (updateViewLayout) so they never flicker; the draggable edit crosshairs
     * (shown only while editing) are rebuilt, which is uncommon during rotation.
     */
    private fun applyDisplayChange() {
        relayoutWithinBounds()
        repositionViewMarkers()
        repositionControlHub()
        if (editMode) refreshTargetMarkers()
        // Zones moved with the rotation, so the held magnified frame and source outlines are now
        // stale — reposition the source boxes and re-capture once.
        refreshSourceBoxes()
        // The live capture's VirtualDisplay was created at the pre-rotation size; recreate it at the
        // new screen size so live frames mirror the current orientation cleanly (see resize). The
        // crop's content dims now come from each frame, so nothing to update here besides the size.
        if (liveActive) {
            val (sw, sh) = screenSize()
            liveCapturer?.resize(sw, sh, resources.displayMetrics.densityDpi)
        }
        requestMagnifyRefresh(180L)
    }

    /**
     * Keeps the hub glued to the same physical spot across a rotation by re-deriving its screen
     * position from the stored natural-frame centre (exactly like the keys), then clamping on screen.
     */
    private fun repositionControlHub() {
        val hub = controlHub ?: return
        val lp = controlHubParams ?: return
        placeHubFromNatural()
        if (hub.isAttachedToWindow) runCatching { wm.updateViewLayout(hub, lp) }
    }

    /** Moves each live-screen target crosshair to its target's new screen position, in place. */
    private fun repositionViewMarkers() {
        if (viewMarkers.isEmpty()) return
        viewMarkers.forEach { m ->
            val size = m.lp.width
            val (scx, scy) = naturalToScreen(m.config.targetX, m.config.targetY)
            m.lp.x = scx - size / 2
            m.lp.y = scy - size / 2
            if (m.view.isAttachedToWindow) runCatching { wm.updateViewLayout(m.view, m.lp) }
        }
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        magnifyActive = false
        stopLive()
        unregisterHomeWatcher()
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        cleanupRecordViews()
        removeKeyMenu()
        removeCustomizePanel()
        removeNameDialog()
        removeConfirmDialog()
        compositeScrim?.let { runCatching { wm.removeView(it) } }
        compositeScrim = null
        removeTargetMarkers()
        removeViewMarkers()
        removeSourceBoxes()
        removeControlHub()
        removeAllKeyViews()
        dismissScrim?.let { runCatching { wm.removeView(it) } }
        dismissScrim = null
        dismissScrimParams = null
        // Drop the foreground notification and cancel it explicitly, so nothing (incl. a late async
        // callback) can leave a lingering notification after the service is gone.
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION") stopForeground(true)
            }
        }
        runCatching { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID) }
        isRunning = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    // --- Keys -----------------------------------------------------------------

    private fun reloadKeys() {
        injecting = false
        profileLocked = KeyStore.isActiveLocked(this)
        // This app is magnify-only: every zone is a magnification loupe that forwards taps to its
        // source point. The old plain coloured tap-button mode has been removed.
        magnifyMode = true
        removeAllKeyViews()
        // While the buttons are hidden, keep no zone views on screen and don't disturb a live feed
        // that's intentionally kept running (its frames are ignored while hidden) so re-showing needs
        // no re-consent. Callers that want the zones visible clear buttonsHidden first (edit mode does
        // so in setEditMode). This also keeps buttonsHidden and keyViews consistent, so a later
        // setEditMode can't double-add the zones.
        if (!buttonsHidden) {
            KeyStore.load(this).filter { it.enabled }.forEach { addKeyView(it) }
        }
        setEditMode(editMode)
        if (!buttonsHidden) startMagnify()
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

    /** Status-bar height in px, so a top-docked panel can clear the clock/icons. */
    private fun statusBarHeightPx(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else (24 * resources.displayMetrics.density).toInt()
    }

    /**
     * Width for a top-docked popup panel: capped so it doesn't stretch to a full, hard-to-scan line
     * on wide/landscape screens, but never wider than the screen (portrait keeps it near-full-width).
     */
    private fun panelWidthPx(): Int {
        val screenW = screenSize().first
        val maxW = (460 * resources.displayMetrics.density).toInt()
        return minOf(screenW, maxW)
    }

    // --- Rotation mapping -----------------------------------------------------
    // 0 and 180 share the portrait frame (buttons stay in the same relative spot upside-down);
    // 90 and 270 physically rotate the display in opposite directions, so a portrait point maps to
    // its rotated screen location differently for each. Sizes fixed; width/height swap at 90/270.

    private fun displayRotation(): Int {
        @Suppress("DEPRECATION")
        return wm.defaultDisplay.rotation
    }

    /** Portrait reference size (short edge x long edge). */
    private fun naturalDims(): Pair<Int, Int> {
        val (cw, ch) = screenSize()
        return minOf(cw, ch) to maxOf(cw, ch)
    }

    private fun naturalToScreen(xn: Int, yn: Int): Pair<Int, Int> {
        val (wn, hn) = naturalDims()
        return when (displayRotation()) {
            // 90 and 270 are 180 apart, so they must use opposite mappings (sharing one flips one
            // landscape orientation to the wrong side). wn = short edge, hn = long edge.
            Surface.ROTATION_90 -> yn to (wn - xn)
            Surface.ROTATION_270 -> (hn - yn) to xn
            else -> xn to yn
        }
    }

    private fun screenToNatural(xs: Int, ys: Int): Pair<Int, Int> {
        val (wn, hn) = naturalDims()
        return when (displayRotation()) {
            // Inverses of the naturalToScreen cases above.
            Surface.ROTATION_90 -> (wn - ys) to xs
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
            gravity = Gravity.TOP or Gravity.LEFT
            val (scx, scy) = naturalToScreen(config.x + config.width / 2, config.y + config.height / 2)
            x = scx - config.width / 2
            y = scy - config.height / 2
        }
        view.attach(wm, lp)
        view.pointNaturalToScreen = { xn, yn -> naturalToScreen(xn, yn) }
        view.pointScreenToNatural = { xs, ys -> screenToNatural(xs, ys) }
        view.quarterTurned = { quarterTurned() }
        view.listener = this
        view.locked = profileLocked
        view.magnifyMode = magnifyMode
        view.editMode = editMode
        // In magnify mode a zone starts invisible and is revealed only once its first held frame is
        // applied (see revealMagnifyZones), so it never flashes empty. Exception: while editing the
        // user needs to see and drag the zones, so keep them visible then.
        if (magnifyMode && !editMode) view.visibility = View.INVISIBLE
        view.reapplyGeometry()
        runCatching { wm.addView(view, lp) }
        keyViews.add(view)
    }

    /** True at 90/270: a key's width/height swap so its shape and the gap between keys stay consistent. */
    private fun quarterTurned(): Boolean =
        displayRotation() == Surface.ROTATION_90 || displayRotation() == Surface.ROTATION_270

    private fun removeAllKeyViews() {
        keyViews.forEach { runCatching { wm.removeView(it) } }
        keyViews.clear()
    }

    // --- Magnify-zone capture (live video, else screenshot) -------------------

    /**
     * Activates magnify mode. There are two explicit, user-selected sources and NO automatic
     * fallback between them (a fallback would look like a bug): live video (MediaProjection) or a
     * screenshot interval. Whichever the setting selects is the only path used.
     */
    private fun startMagnify() {
        magnifyActive = true
        magnifyNeedsReveal = true
        capturePaused = false
        liveVideoWanted = KeyStore.isLiveVideoEnabled(this)
        // Switching to (or already in) screenshot mode: make sure no live feed is left running from a
        // previous session, so the two modes never overlap.
        if (!liveVideoWanted && liveActive) stopLive()
        refreshSourceBoxes()
        // Nothing to magnify yet (e.g. a brand-new/empty profile, or the last zone was deleted): don't
        // start any capture, and tear down anything left running. In particular, don't hold a live
        // MediaProjection feed (the system recording indicator + battery drain would linger over an
        // empty profile) and don't request consent. Capture (re)starts the moment a zone is added,
        // since that goes through reloadKeys -> startMagnify again.
        if (keyViews.none { it.magnifyMode }) {
            if (liveActive) stopLive()
            handler.removeCallbacks(magnifyCaptureRunnable)
            magnifyRefreshScheduled = false
            projectionRequested = false
            capturePaused = false
            updateNotification()
            return
        }
        if (liveVideoWanted) {
            // Live-video mode: the ONLY source is the projection feed. No screenshot gap-fill — zones
            // stay hidden until the first real frame arrives. Request consent if not already granted.
            if (liveActive) revealMagnifyZones() else requestProjection()
        } else {
            // Screenshot-interval mode (explicit choice): the ONLY source is periodic screenshots.
            requestMagnifyRefresh(0L)
        }
    }

    private fun stopMagnify() {
        magnifyActive = false
        magnifyRefreshScheduled = false
        magnifyNeedsReveal = false
        capturePaused = false
        handler.removeCallbacks(magnifyCaptureRunnable)
        handler.removeCallbacks(captureRestoreFailsafe)
        restoreCaptureHidden()
        removeSourceBoxes()
        stopLive()
        // Leaving magnify mode: zones become plain buttons, so make sure they're visible and drop any
        // held image.
        keyViews.forEach { it.visibility = View.VISIBLE; it.setMagnified(null) }
    }

    // --- Live video (MediaProjection) -----------------------------------------

    /** Kicks off the consent flow once per session; the granted token arrives via [onProjectionGranted]. */
    private fun requestProjection() {
        if (destroyed || projectionRequested || liveActive) return
        projectionRequested = true
        ProjectionRequestActivity.request(this)
    }

    /** Called after the user grants projection: promote the FGS type, start the feed, stop screenshots. */
    private fun onProjectionGranted(resultCode: Int, data: Intent) {
        projectionRequested = false
        if (destroyed || !magnifyActive || !liveVideoWanted) return
        // Android 14+: the service must be a mediaProjection-typed FGS before getMediaProjection.
        promoteForegroundForProjection()
        val (sw, sh) = screenSize()
        val dpi = resources.displayMetrics.densityDpi
        val cap = LiveCapturer(
            this,
            onFrame = { bmp, contentW, contentH ->
                if (magnifyActive && !buttonsHidden) {
                    // Use the exact content dims that produced this frame (not the service-side
                    // liveCaptureW/H, which can lag during an async rotation resize).
                    applyFrame(bmp, contentW, contentH)
                    // A live frame is showing, so the zones must be visible (they may have been left
                    // invisible from the pre-first-frame state or a reload). Idempotent + cheap.
                    ensureMagnifyZonesVisible()
                }
            },
            onStopped = { onProjectionStopped() }
        )
        val ok = cap.start(resultCode, data, sw, sh, dpi)
        if (ok) {
            liveCapturer = cap
            capturePaused = false
            // The live feed is the only source in this mode; ensure no screenshot loop is pending.
            handler.removeCallbacks(magnifyCaptureRunnable)
            // Restore the source outlines (removed while paused) and reveal on the first frame.
            refreshSourceBoxes()
            revealMagnifyZones()
            updateNotification()
        } else {
            // Couldn't start the projection feed. No screenshot fallback (live mode is explicit):
            // pause the zones and let the user resume from the notification.
            enterCapturePaused()
        }
    }

    private fun onProjectionDenied() {
        projectionRequested = false
        // User declined consent. Live-video mode has no screenshot fallback: pause + offer resume.
        if (magnifyActive && magnifyMode && liveVideoWanted) enterCapturePaused()
    }

    private fun onProjectionStopped() {
        // The projection's onStop is delivered asynchronously on the main thread and can arrive
        // after onDestroy has already stopped the service (Exit tears down the live feed, which stops
        // the projection). If we're gone, do nothing — otherwise updateNotification() below would
        // re-post the foreground notification as a lingering "zombie" after the service is dead.
        if (destroyed) return
        stopLive()
        // Projection ended mid-session (expired, revoked, or the user stopped casting). No screenshot
        // fallback: pause the zones and let the user resume from the notification.
        if (magnifyActive && magnifyMode && liveVideoWanted) enterCapturePaused()
        updateNotification()
    }

    /**
     * Enters the "capture paused" state used when live-video mode loses or is denied screen capture.
     * We deliberately do NOT fall back to screenshots or leave empty zones on screen — the magnify
     * zones and their source outlines are hidden, and the notification offers a one-tap resume that
     * re-requests consent. This keeps the failure explicit instead of a confusing silent degrade.
     */
    private fun enterCapturePaused() {
        projectionRequested = false
        magnifyNeedsReveal = true
        val wasPaused = capturePaused
        capturePaused = true
        // Never leave a zone showing a stale/empty frame; hide the zones and their outlines.
        keyViews.forEach { if (it.magnifyMode) { it.setMagnified(null); it.visibility = View.INVISIBLE } }
        removeSourceBoxes()
        updateNotification()
        if (!wasPaused) {
            Toast.makeText(
                this,
                "Screen capture ended \u2014 tap Resume, or Use screenshots to magnify while recording",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Resumes live capture after a pause by re-requesting projection consent. */
    private fun resumeCapture() {
        if (!magnifyActive || !magnifyMode) return
        if (!liveVideoWanted) return
        capturePaused = false
        updateNotification()
        if (liveActive) {
            refreshSourceBoxes()
            revealMagnifyZones()
        } else {
            requestProjection()
        }
    }

    /**
     * Continues magnifying with the accessibility SCREENSHOT source instead of live video, for the
     * current run only (the saved Live-video preference is left untouched). This is offered from the
     * capture-paused notification so the magnifier can keep working when live video isn't available —
     * most importantly ALONGSIDE Android's screen recorder, which uses the same single MediaProjection
     * slot as live video and so can't run at the same time as it. Screenshot capture uses no
     * projection, so it coexists with a recording. User-initiated (never an automatic switch).
     */
    private fun continueInScreenshotMode() {
        if (!magnifyActive || !magnifyMode) return
        // Session-only override: don't persist, so the next Start honours the user's saved mode.
        liveVideoWanted = false
        capturePaused = false
        stopLive()
        magnifyNeedsReveal = true
        refreshSourceBoxes()
        requestMagnifyRefresh(0L)
        updateNotification()
        Toast.makeText(
            this,
            "Magnifying with screenshots \u2014 works alongside screen recording",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun stopLive() {
        liveCapturer?.stop()
        liveCapturer = null
    }

    /**
     * Schedules a single screenshot capture after [delayMs], coalescing rapid requests. No-op while
     * magnify mode is off, the buttons are hidden, or a live feed is active (which supersedes it).
     */
    private fun requestMagnifyRefresh(delayMs: Long) {
        // Screenshot path only. Never runs in live-video mode (no fallback), nor while inactive,
        // hidden, or when the live feed is already delivering frames.
        if (!magnifyActive || buttonsHidden || liveActive || liveVideoWanted) return
        // Debounce: always cancel any pending capture and reschedule. During a rapid tap burst each
        // tap pushes the capture out, so we capture once after tapping settles instead of hitching
        // mid-burst (a capture hides the source boxes and does per-zone bitmap work).
        magnifyRefreshScheduled = true
        handler.removeCallbacks(magnifyCaptureRunnable)
        handler.postDelayed(magnifyCaptureRunnable, delayMs)
    }

    /**
     * Captures one screenshot and pushes a fresh zoomed crop into each zone. This is the pixel source
     * for the explicit "screenshot interval" mode ONLY (never a fallback for live-video mode).
     */
    private fun captureMagnifyOnce() {
        magnifyRefreshScheduled = false
        // Screenshot-interval mode only; live-video mode never takes screenshots.
        if (!magnifyActive || liveActive || liveVideoWanted) return
        val svc = KeyAccessibilityService.instance
        val active = magnifyMode && !buttonsHidden && svc != null && keyViews.any { it.magnifyMode }
        if (!active) { revealMagnifyZones(); return }
        // Hide only what would otherwise bake into a zone: overlay windows a source sits under, plus
        // source boxes ONLY in edit mode (there they draw a fill + resize handle over the crop). In
        // normal mode the source outline is drawn in the padding ring, outside the crop, so nothing
        // needs hiding — which is what lets continuous refresh run without strobing the source boxes.
        val toHide = overlappedOverlayViews() + if (editMode) sourceBoxes.map { it.view } else emptyList()
        val hideForClean = toHide.isNotEmpty()
        if (hideForClean) applyCaptureHidden(toHide)
        val reschedule = {
            if (magnifyActive && !buttonsHidden && !editMode && !liveActive && !liveVideoWanted) {
                magnifyRefreshScheduled = true
                handler.removeCallbacks(magnifyCaptureRunnable)
                handler.postDelayed(magnifyCaptureRunnable, liveIntervalMs)
            }
        }
        // Let the compositor present a hidden frame before grabbing the shot; when nothing is hidden
        // (the common continuous case) capture immediately.
        handler.postDelayed({
            if (!magnifyActive) { restoreCaptureHidden(); revealMagnifyZones(); return@postDelayed }
            svc!!.captureScreen(minIntervalMs = 450L) { bmp ->
                restoreCaptureHidden()
                if (bmp != null) {
                    runCatching { applyMagnifyFrame(bmp) }
                    bmp.recycle()
                    // Reveal only after a real frame is in place (never an empty zone).
                    revealMagnifyZones()
                }
                reschedule()
            }
        }, if (hideForClean) 33L else 0L)
    }

    /** Reveals the zones once the first held frame is in place (a clean fade-in, never a blank flash). */
    private fun revealMagnifyZones() {
        if (!magnifyNeedsReveal) return
        magnifyNeedsReveal = false
        keyViews.forEach { if (it.magnifyMode) it.visibility = View.VISIBLE }
    }

    /** Unconditionally makes magnify zones visible (used by the live path once frames are flowing). */
    private fun ensureMagnifyZonesVisible() {
        magnifyNeedsReveal = false
        keyViews.forEach { if (it.magnifyMode && !buttonsHidden) it.visibility = View.VISIBLE }
    }

    /**
     * The subset of our own overlay windows (magnify zone bodies + the control hub) that a zone's
     * source region currently sits under. Only these need hiding for a clean capture; hiding just
     * them keeps every non-conflicting overlay perfectly steady (no whole-screen flicker).
     */
    private fun overlappedOverlayViews(): List<View> {
        val zones = keyViews.filter { it.magnifyMode }
        if (zones.isEmpty()) return emptyList()
        val (sw, sh) = screenSize()
        val sources = zones.mapNotNull { z -> magSourceRectFor(z, sw, sh) }
            .map { rf -> Rect().also { rf.round(it) } }
        if (sources.isEmpty()) return emptyList()
        val result = mutableListOf<View>()
        zones.forEach { z ->
            val dest = z.bodyScreenRect()
            if (sources.any { Rect.intersects(it, dest) }) result.add(z)
        }
        val hub = controlHub
        val hubLp = controlHubParams
        if (hub != null && hubLp != null) {
            val hr = Rect(hubLp.x, hubLp.y, hubLp.x + hubLp.width, hubLp.y + hubLp.height)
            if (sources.any { Rect.intersects(it, hr) }) result.add(hub)
        }
        // A composition scrim (only present with an open popup) is full-screen, so it always covers
        // sources; hide it too while it exists.
        compositeScrim?.let { result.add(it) }
        return result
    }

    // Exactly the views made INVISIBLE for the in-flight capture, so we restore precisely those.
    private val hiddenForCapture = mutableListOf<View>()

    /** Hides just [views] for the capture and arms the failsafe restore. */
    private fun applyCaptureHidden(views: List<View>) {
        restoreCaptureHidden()
        if (views.isEmpty()) return
        hiddenForCapture.addAll(views)
        views.forEach { it.visibility = View.INVISIBLE }
        captureHidden = true
        handler.removeCallbacks(captureRestoreFailsafe)
        handler.postDelayed(captureRestoreFailsafe, 800L)
    }

    /** Restores exactly the views hidden for the last capture. Safe to call when nothing is hidden. */
    private fun restoreCaptureHidden() {
        handler.removeCallbacks(captureRestoreFailsafe)
        if (hiddenForCapture.isNotEmpty()) {
            hiddenForCapture.forEach { it.visibility = View.VISIBLE }
            hiddenForCapture.clear()
        }
        captureHidden = false
    }

    private val magnifyPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    /**
     * The screen-space source rectangle a zone magnifies: the destination rect divided by the zoom,
     * centred on the target (or screen centre if unset), with its size capped to the capture bounds
     * and its position clamped fully on-screen. Rendering, the source outline, and the tap mapping
     * all go through this so what is shown and where a tap lands always agree (at very low zoom the
     * uncapped source could exceed the screen, which previously left taps mapping past the last
     * visible pixel).
     */
    private fun magSourceRectFor(view: OverlayKeyView, sw: Int, sh: Int): android.graphics.RectF? {
        val rect = view.bodyScreenRect()
        return magSourceRectFor(view, sw, sh, rect.width(), rect.height())
    }

    /** As above, but reusing an already-computed destination size (avoids a second bodyScreenRect). */
    private fun magSourceRectFor(view: OverlayKeyView, sw: Int, sh: Int, destW: Int, destH: Int): android.graphics.RectF? {
        if (destW <= 0 || destH <= 0) return null
        val cfg = view.config
        val zoom = cfg.zoom.coerceAtLeast(1.1f)
        val (cxs, cys) = if (cfg.targetX >= 0 && cfg.targetY >= 0) {
            naturalToScreen(cfg.targetX, cfg.targetY)
        } else {
            (sw / 2) to (sh / 2)
        }
        val srcWs = (destW / zoom).coerceAtMost(sw.toFloat())
        val srcHs = (destH / zoom).coerceAtMost(sh.toFloat())
        val slx = (cxs - srcWs / 2f).coerceIn(0f, (sw - srcWs).coerceAtLeast(0f))
        val sty = (cys - srcHs / 2f).coerceIn(0f, (sh - srcHs).coerceAtLeast(0f))
        return android.graphics.RectF(slx, sty, slx + srcWs, sty + srcHs)
    }

    // --- Source boxes: the colored source-region outlines paired with each magnify zone ----------

    /** The pair colour of a zone: an explicit [KeyConfig.targetColor], or its auto-assigned bg colour. */
    private fun pairColor(config: KeyConfig): Int =
        (if (config.targetColor != 0) config.targetColor else config.backgroundColor) or 0xFF000000.toInt()

    private fun removeSourceBoxes() {
        sourceBoxes.forEach { runCatching { wm.removeView(it.view) } }
        sourceBoxes.clear()
        removeConnectors()
    }

    // --- Connector lines: dotted "zoom indicator" links between source boxes and their zones -------

    private fun removeConnectors() {
        connectorOverlay?.let { runCatching { wm.removeView(it) } }
        connectorOverlay = null
    }

    /** The current source→zone links, read live so the connector lines track boxes as they move. */
    private fun buildConnectorLinks(): List<ConnectorView.Link> {
        val padPx = magSourcePadPx
        val links = ArrayList<ConnectorView.Link>(sourceBoxes.size)
        sourceBoxes.forEach { box ->
            val kv = keyViews.firstOrNull { it.config.id == box.config.id && it.magnifyMode }
                ?: return@forEach
            val src = android.graphics.RectF(
                box.lp.x + padPx,
                box.lp.y + padPx,
                box.lp.x + box.lp.width - padPx,
                box.lp.y + box.lp.height - padPx
            )
            val zr = kv.bodyScreenRect()
            val dst = android.graphics.RectF(zr.left.toFloat(), zr.top.toFloat(), zr.right.toFloat(), zr.bottom.toFloat())
            links.add(ConnectorView.Link(src, dst, pairColor(kv.config)))
        }
        return links
    }

    /**
     * Shows the dotted connector lines while editing magnify zones (so it's clear which source feeds
     * which zone), and removes them otherwise. The overlay reads positions live each frame, so the
     * lines stay glued to boxes as they're dragged/resized.
     */
    private fun refreshConnectors() {
        // While capture is paused the zones are hidden; don't show connectors pointing at hidden
        // zones (they'd dangle with no zoomed view at the other end).
        val show = editMode && magnifyMode && !buttonsHidden && !capturePaused && sourceBoxes.isNotEmpty()
        if (!show) { removeConnectors(); return }
        if (connectorOverlay != null) return
        val view = ConnectorView(this).apply { provider = { buildConnectorLinks() } }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }
        connectorOverlay = view
        runCatching { wm.addView(view, lp) }
    }

    /**
     * Rebuilds the colored source-region outlines, one per magnify zone. Shown whenever magnify mode
     * is on and the buttons aren't hidden. Each box sits exactly on the zone's source rect (screen
     * space); while editing it is touchable (drag to move the source, corner-drag to change zoom),
     * otherwise it's a display-only outline that taps pass straight through.
     */
    private fun refreshSourceBoxes() {
        removeSourceBoxes()
        // Not while magnify is off, the buttons are hidden, or capture is paused. In the paused
        // state the magnify zones are hidden (no live/held frame), so their source outlines and the
        // connector lines must be hidden too — otherwise a later refresh (rotation, entering edit,
        // lock change) would re-show a source box + dotted connector with no visible zone at the
        // other end. removeSourceBoxes() above already tore down any connectors.
        if (!magnifyMode || buttonsHidden || capturePaused) return
        val (sw, sh) = screenSize()
        val padPx = magSourcePadPx
        keyViews.forEach { kv ->
            if (!kv.magnifyMode) return@forEach
            val src = magSourceRectFor(kv, sw, sh) ?: return@forEach
            val box = MagnifierSourceView(this, pairColor(kv.config), padPx)
            box.editing = editMode
            val w = (src.width() + 2 * padPx).toInt()
            val h = (src.height() + 2 * padPx).toInt()
            val touchable = editMode && !profileLocked
            var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            val lp = WindowManager.LayoutParams(w, h, overlayType(), flags, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                // Position so the drawn box (inset by pad) lands exactly on the source rect.
                x = (src.left - padPx).toInt()
                y = (src.top - padPx).toInt()
                // Display mode: keep the window's occluding opacity below the tapjacking threshold
                // (~0.8) so an injected magnify tap at the source point is NOT dropped and can take
                // the fast, unserialised dispatch path (crucial for rapid alternating taps). The
                // saturated dashed border stays clearly visible at this alpha. In edit mode the box
                // is touchable and no tap is injected, so render it fully opaque for easy grabbing.
                alpha = if (editMode) 1f else 0.6f
            }
            val entry = SourceBox(box, lp, kv.config)
            if (touchable) attachSourceBoxTouch(entry, kv)
            sourceBoxes.add(entry)
            runCatching { wm.addView(box, lp) }
        }
        // Add/refresh the edit-mode connector lines now that the boxes exist.
        refreshConnectors()
    }

    /** Wires drag (move source) and corner-resize (change zoom) for an editable source box. */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachSourceBoxTouch(box: SourceBox, zone: OverlayKeyView) {
        val density = resources.displayMetrics.density
        val slop = 8 * density
        val padPx = magSourcePadPx
        box.view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    activeSourceBox = box
                    sbDownX = event.rawX; sbDownY = event.rawY
                    sbStartX = box.lp.x; sbStartY = box.lp.y
                    sbStartW = box.lp.width; sbStartH = box.lp.height
                    sbResizing = box.view.inResizeHandle(event.x, event.y)
                    sbMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activeSourceBox !== box) return@setOnTouchListener true
                    val dx = event.rawX - sbDownX
                    val dy = event.rawY - sbDownY
                    if (abs(dx) > slop || abs(dy) > slop) sbMoved = true
                    if (profileLocked) {
                        if (!lockNotified) { lockNotified = true; onMoveBlockedWhileLocked() }
                        return@setOnTouchListener true
                    }
                    if (sbResizing) {
                        // Resize keeps the zone's aspect ratio: derive a new box width from the drag,
                        // clamp to a sane zoom range, and set height to match the zone's shape.
                        val zoneRect = zone.bodyScreenRect()
                        val aspect = if (zoneRect.height() != 0) zoneRect.width().toFloat() / zoneRect.height() else 1f
                        val minBoxW = (zoneRect.width() / MAX_ZOOM) + 2 * padPx
                        val maxBoxW = (zoneRect.width() / MIN_ZOOM) + 2 * padPx
                        val newW = (sbStartW + dx).coerceIn(minBoxW, maxBoxW)
                        val innerW = newW - 2 * padPx
                        val innerH = innerW / aspect
                        box.lp.width = newW.toInt()
                        box.lp.height = (innerH + 2 * padPx).toInt()
                        runCatching { wm.updateViewLayout(box.view, box.lp) }
                        applySourceBoxLive(box, zone, padPx)
                    } else if (sbMoved) {
                        // Clamp so the inner source rect stays fully on-screen, matching the crop
                        // clamp in magSourceRectFor. Without this the box could be dragged off-screen
                        // (and out of reach) while the actual magnified crop stays pinned at the
                        // screen edge — the outline and what's shown would silently diverge.
                        val (sw, sh) = screenSize()
                        val pad = padPx.toInt()
                        val innerW = box.lp.width - 2 * pad
                        val innerH = box.lp.height - 2 * pad
                        val maxX = (sw - innerW - pad).coerceAtLeast(-pad)
                        val maxY = (sh - innerH - pad).coerceAtLeast(-pad)
                        box.lp.x = (sbStartX + dx.toInt()).coerceIn(-pad, maxX)
                        box.lp.y = (sbStartY + dy.toInt()).coerceIn(-pad, maxY)
                        runCatching { wm.updateViewLayout(box.view, box.lp) }
                        applySourceBoxLive(box, zone, padPx)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (activeSourceBox === box && sbMoved && !profileLocked) {
                        commitSourceBox(box, zone, padPx)
                    }
                    activeSourceBox = null
                    lockNotified = false
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Live-applies a source box's CURRENT position/size to the paired zone's config (in memory only,
     * not persisted) so the zone's magnified preview tracks the drag in real time — you can position
     * the source region by watching the zoomed content in the zone, not just on release. In live-video
     * mode applyFrame re-crops every frame from zone.config, so this is instant; in screenshot mode it
     * nudges a refresh (rate-limited, so it lags there — screenshot mode can't do true live tracking).
     */
    private fun applySourceBoxLive(box: SourceBox, zone: OverlayKeyView, padPx: Float) {
        val innerLeft = box.lp.x + padPx
        val innerTop = box.lp.y + padPx
        val innerW = box.lp.width - 2 * padPx
        val innerH = box.lp.height - 2 * padPx
        val centerXs = (innerLeft + innerW / 2f).toInt()
        val centerYs = (innerTop + innerH / 2f).toInt()
        val (nx, ny) = screenToNatural(centerXs, centerYs)
        zone.config.targetX = nx
        zone.config.targetY = ny
        val zoneW = zone.bodyScreenRect().width().toFloat()
        if (innerW > 0f) zone.config.zoom = (zoneW / innerW).coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (!liveActive) requestMagnifyRefresh(0L)
    }

    /** Persists a source box's new position (target centre) and size (zoom) back to its zone config. */
    private fun commitSourceBox(box: SourceBox, zone: OverlayKeyView, padPx: Float) {
        val innerLeft = box.lp.x + padPx
        val innerTop = box.lp.y + padPx
        val innerW = box.lp.width - 2 * padPx
        val innerH = box.lp.height - 2 * padPx
        val centerXs = (innerLeft + innerW / 2f).toInt()
        val centerYs = (innerTop + innerH / 2f).toInt()
        val (nx, ny) = screenToNatural(centerXs, centerYs)
        val list = KeyStore.load(this)
        val cfg = list.firstOrNull { it.id == box.config.id } ?: return
        cfg.targetX = nx
        cfg.targetY = ny
        // Zoom is defined by how much smaller the source is than the zone (screen space).
        val zoneW = zone.bodyScreenRect().width().toFloat()
        if (innerW > 0f) cfg.zoom = (zoneW / innerW).coerceIn(MIN_ZOOM, MAX_ZOOM)
        KeyStore.save(this, list)
        // Reflect the change on the live zone config too, so the held frame + tap map use it at once.
        zone.config.targetX = nx
        zone.config.targetY = ny
        zone.config.zoom = cfg.zoom
        requestMagnifyRefresh(0L)
    }

    /** Crops each magnify zone's source region out of [full] and pushes the zoomed result in. */
    private fun applyMagnifyFrame(full: Bitmap) {
        // The screenshot's usable content is its full bitmap.
        applyFrame(full, full.width, full.height)
    }

    /**
     * Crops each magnify zone's source region out of [full] and pushes the zoomed result into the
     * zone. [contentW]/[contentH] are the usable capture dimensions within [full] (a live-projection
     * frame may be padded on the right, so its usable content is narrower than the bitmap width).
     */
    private fun applyFrame(full: Bitmap, contentW: Int, contentH: Int) {
        if (contentW <= 0 || contentH <= 0) return
        // The live crop reads the current rotation every frame, but the source-box windows and key
        // positions only move on a display-change callback. A 180° flip (e.g. landscape 90↔270)
        // keeps the screen dimensions identical, so onConfigurationChanged/onDisplayChanged may not
        // fire — which would leave the boxes at the old orientation while the crop silently follows
        // the new one (crop right, box stale). Poll here so any rotation change repositions overlays.
        syncRotationIfChanged()
        val (sw, sh) = screenSize()
        // Map screen coordinates into the captured content's pixel space.
        val scaleX = contentW.toFloat() / sw
        val scaleY = contentH.toFloat() / sh
        keyViews.forEach { view ->
            if (!view.magnifyMode) return@forEach
            val rect = view.bodyScreenRect()
            val destW = rect.width()
            val destH = rect.height()
            if (destW <= 0 || destH <= 0) return@forEach
            // One shared source rect (screen px) drives both the crop and the tap mapping. Reuse the
            // dest size we already have so bodyScreenRect isn't computed twice per zone per frame.
            val src = magSourceRectFor(view, sw, sh, destW, destH) ?: return@forEach
            view.magSourceRect = src
            // Convert that screen-space rect into capture pixels for the crop (clamped to content,
            // not the padded bitmap width).
            val l = (src.left * scaleX).toInt().coerceIn(0, (contentW - 2).coerceAtLeast(0))
            val t = (src.top * scaleY).toInt().coerceIn(0, (contentH - 2).coerceAtLeast(0))
            val bw = (src.width() * scaleX).toInt().coerceIn(2, contentW - l)
            val bh = (src.height() * scaleY).toInt().coerceIn(2, contentH - t)
            // Draw into a reused per-zone buffer with a reused Canvas (no per-frame allocation).
            val dst = view.acquireMagBuffer(destW, destH)
            val ok = runCatching {
                srcRectTmp.set(l, t, l + bw, t + bh)
                dstRectTmp.set(0, 0, destW, destH)
                magCanvas.setBitmap(dst)
                magCanvas.drawBitmap(full, srcRectTmp, dstRectTmp, magnifyPaint)
                true
            }.getOrDefault(false)
            if (ok) view.setMagnified(dst)
        }
        magCanvas.setBitmap(null)
    }

    // Reused across zones/frames so the hot crop loop allocates no Rects or Canvas.
    private val srcRectTmp = Rect()
    private val dstRectTmp = Rect()
    private val magCanvas = Canvas()

    override fun onConfigChanged(view: OverlayKeyView, config: KeyConfig) {
        KeyStore.upsert(this, config)
        // The zone moved/resized: its source region (size depends on the zone) shifted, so update the
        // paired source box and re-grab the held frame.
        if (magnifyMode) {
            refreshSourceBoxes()
            requestMagnifyRefresh(60L)
        }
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

    override fun onKeyPressed(config: KeyConfig, fx: Float, fy: Float) {
        performTap(config, fx, fy)
        // Refresh the zoom shortly after the tap — enough for the app below to visually react — so
        // the result of the tap is reflected. (In live mode this also re-arms the continuous loop.)
        if (magnifyMode) requestMagnifyRefresh(POST_TAP_REFRESH_MS)
    }

    override fun onKeyLongPressPassthrough(config: KeyConfig, fx: Float, fy: Float) {
        // Normal-mode long-press: dispatch a REAL long-press (a held gesture) at the same mapped
        // point a tap would use — the source point for a magnify zone, or the key's target/location.
        performTap(config, fx, fy, durationMs = LONG_PRESS_HOLD_MS)
        // Wait past the hold plus a short settle so the long-press reaction (menu/selection) is shown.
        if (magnifyMode) requestMagnifyRefresh(LONG_PRESS_HOLD_MS + POST_TAP_REFRESH_MS)
    }

    override fun onKeyLongPressed(view: OverlayKeyView, config: KeyConfig) {
        if (!editMode) setEditMode(true)
        showKeyMenu(view, config)
    }

    override fun onMoveBlockedWhileLocked() {
        Toast.makeText(this, "Zones locked \u2014 unlock from the hub menu to move them", Toast.LENGTH_SHORT).show()
    }

    override fun onKeyZoomBy(view: OverlayKeyView, config: KeyConfig, factor: Float) {
        if (!view.magnifyMode || profileLocked) return
        // Pinch changes ONLY the magnification (zoom); the click/button zone keeps the size and
        // position the user placed it at. Since magnification = zone size / source size and the zone
        // is fixed, a higher zoom samples a SMALLER source area — so the dotted magnification box
        // shrinks (and grows when zooming out). That box resizing is exactly what a zoom change looks
        // like on the source side.
        val newZoom = (config.zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (newZoom == config.zoom) return
        config.zoom = newZoom
        // Move/resize the dotted magnification box in place so it tracks the new zoom in real time
        // (and stays aligned with what the zone shows) instead of only snapping on release.
        updateSourceBoxGeometryFor(view)
        // Live frames re-crop every frame, so the zoomed content magnifies immediately; on the
        // screenshot fallback, kick a refresh.
        if (!liveActive) requestMagnifyRefresh(0L)
    }

    /** Repositions/resizes a zone's dotted magnification box to its current source rect, in place. */
    private fun updateSourceBoxGeometryFor(view: OverlayKeyView) {
        val entry = sourceBoxes.firstOrNull { it.config.id == view.config.id } ?: return
        val (sw, sh) = screenSize()
        val src = magSourceRectFor(view, sw, sh) ?: return
        val padPx = magSourcePadPx
        entry.lp.width = (src.width() + 2 * padPx).toInt()
        entry.lp.height = (src.height() + 2 * padPx).toInt()
        entry.lp.x = (src.left - padPx).toInt()
        entry.lp.y = (src.top - padPx).toInt()
        if (entry.view.isAttachedToWindow) runCatching { wm.updateViewLayout(entry.view, entry.lp) }
    }

    override fun onKeyZoomCommit(view: OverlayKeyView, config: KeyConfig) {
        if (!view.magnifyMode || profileLocked) return
        // Persist only the pinched zoom (the click zone size/position is unchanged).
        val list = KeyStore.load(this)
        list.firstOrNull { it.id == config.id }?.let {
            it.zoom = config.zoom
            KeyStore.save(this, list)
        }
        if (magnifyMode) {
            refreshSourceBoxes()
            requestMagnifyRefresh(0L)
        }
    }

    /**
     * Injects a tap. In magnify mode the tap lands at the source point matching where the finger
     * touched inside the zoomed zone ([fx]/[fy] are the touch position as a fraction of the zone);
     * otherwise it taps the key's recorded target, or the key's own location if none. Either way the
     * synthetic tap passes under our own overlay windows, so any of ours sitting over the tap point
     * are briefly cleared first — else Android's tapjacking protection drops it before it lands.
     */
    private fun performTap(config: KeyConfig, fx: Float = 0.5f, fy: Float = 0.5f, durationMs: Long = 40L) {
        val service = KeyAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, "Enable ZoomTap accessibility in Settings", Toast.LENGTH_SHORT).show()
            return
        }
        val cx: Float
        val cy: Float
        if (magnifyMode) {
            // Map the touch fraction within the zoomed zone back to the matching source point.
            // Use the exact source rect the current frame was cropped from, so the tap lands on the
            // same pixel the user sees. Fall back to deriving it if no frame has been shown yet.
            val view = keyViews.firstOrNull { it.config.id == config.id } ?: return
            val src = view.magSourceRect ?: run {
                val (sw, sh) = screenSize()
                magSourceRectFor(view, sw, sh) ?: return
            }
            cx = src.left + fx * src.width()
            cy = src.top + fy * src.height()
        } else if (config.targetX >= 0 && config.targetY >= 0) {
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
            service.tap(cx, cy, durationMs)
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
            service.tap(cx, cy, durationMs)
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
        // Source boxes are intentionally NOT included: in display mode their window opacity is held
        // below the tapjacking threshold (see refreshSourceBoxes), so they don't occlude an injected
        // magnify tap. Excluding them lets magnify taps take the fast, unserialised path — essential
        // for rapid alternating taps, which the slow occlusion dance would drop.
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
        val layer = FrameLayout(this).apply {
            setBackgroundColor(0x66000000)
            // Don't record a target coordinate through another app's overlay (tapjacking).
            filterTouchesWhenObscured = true
        }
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
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }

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
        val wasEnabled = editMode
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
        if (magnifyMode) {
            if (enabled) {
                // Editing needs the zones visible to drag/resize; cancel any pending reveal/hide.
                magnifyNeedsReveal = false
                handler.removeCallbacks(magnifyCaptureRunnable)
                magnifyRefreshScheduled = false
                restoreCaptureHidden()
                keyViews.forEach { if (it.magnifyMode) it.visibility = View.VISIBLE }
            } else {
                // Left edit: a source/zone may have moved, so re-capture the held frame.
                requestMagnifyRefresh(120L)
            }
        }
        updateDismissScrim()
        refreshTargetMarkers()
        refreshViewMarkers()
        refreshSourceBoxes()
        refreshControlHub()
        updateNotification()
        if (enabled && !wasEnabled) {
            Toast.makeText(
                this,
                "Editing \u2014 drag to move/resize. Tap the hub for options, or tap empty space when done.",
                Toast.LENGTH_LONG
            ).show()
        }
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
            removeSourceBoxes()
        } else {
            reloadKeys()
            refreshViewMarkers()
        }
        refreshControlHub()
        updateNotification()
    }

    // --- Auto-hide on Home ----------------------------------------------------

    /**
     * Listens for the Home key/gesture via the system's ACTION_CLOSE_SYSTEM_DIALOGS broadcast (the
     * classic, permission-free way to notice Home without expanding the accessibility service's
     * scope — it stays a pure tap dispatcher). Only registered while the overlay is live.
     */
    private fun registerHomeWatcher() {
        if (homeWatcher != null) return
        // The constant is deprecated for SENDING (apps can't broadcast it since API 31), but the
        // system still broadcasts it on Home/Recents and a registered receiver may still listen.
        @Suppress("DEPRECATION")
        val action = Intent.ACTION_CLOSE_SYSTEM_DIALOGS
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != action) return
                // "homekey" = Home pressed/swiped; ignore "recentapps", "globalactions", etc.
                if (intent.getStringExtra("reason") == "homekey") onHomeGesture()
            }
        }
        val filter = IntentFilter(action)
        // ACTION_CLOSE_SYSTEM_DIALOGS is a protected system broadcast; NOT_EXPORTED is correct and
        // it is still delivered by the system on API 33+ (which requires an export flag).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        homeWatcher = receiver
    }

    private fun unregisterHomeWatcher() {
        homeWatcher?.let { runCatching { unregisterReceiver(it) } }
        homeWatcher = null
    }

    /** Home pressed: if enabled and buttons are showing, minimise them into the hub. */
    private fun onHomeGesture() {
        if (!KeyStore.isHideOnHomeEnabled(this)) return
        if (buttonsHidden || editMode || hideAnimating) return
        hideButtonsToHub()
    }

    /**
     * Minimises the visible buttons (and their live tap-target crosshairs) by animating each one
     * shrinking, fading and flying into the control hub, then hiding them — making it obvious they
     * were tucked into the hub and can be re-shown from its menu. Falls back to an instant hide if
     * anything the animation needs is unavailable.
     */
    private fun hideButtonsToHub() {
        val hubLp = controlHubParams
        if (hubLp == null || keyViews.isEmpty()) {
            setButtonsHidden(true)
            return
        }
        val hubCx = hubLp.x + hubLp.width / 2f
        val hubCy = hubLp.y + hubLp.height / 2f

        class Flyer(val view: View, val lp: WindowManager.LayoutParams, val startX: Int, val startY: Int)
        val flyers = ArrayList<Flyer>()
        fun collect(view: View, lp: WindowManager.LayoutParams) {
            flyers.add(Flyer(view, lp, lp.x, lp.y))
        }
        keyViews.forEach { kv -> kv.params?.let { collect(kv, it) } }
        viewMarkers.forEach { collect(it.view, it.lp) }
        sourceBoxes.forEach { collect(it.view, it.lp) }

        hideAnimating = true
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300L
            interpolator = AccelerateInterpolator(1.5f)
            addUpdateListener { a ->
                val f = a.animatedFraction
                val scale = 1f - 0.85f * f
                val alpha = 1f - f
                flyers.forEach { fl ->
                    val destX = (hubCx - fl.lp.width / 2f).toInt()
                    val destY = (hubCy - fl.lp.height / 2f).toInt()
                    fl.lp.x = (fl.startX + (destX - fl.startX) * f).toInt()
                    fl.lp.y = (fl.startY + (destY - fl.startY) * f).toInt()
                    fl.view.scaleX = scale
                    fl.view.scaleY = scale
                    fl.view.alpha = alpha
                    runCatching { wm.updateViewLayout(fl.view, fl.lp) }
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = finishHideToHub()
                override fun onAnimationCancel(animation: Animator) = finishHideToHub()
            })
        }
        animator.start()
    }

    private fun finishHideToHub() {
        if (!hideAnimating) return
        hideAnimating = false
        // Remove the (now shrunken/faded) key and marker windows and switch the hub to its hidden look.
        setButtonsHidden(true)
        // A quick "pop" on the hub so it reads as having caught the buttons.
        controlHub?.let { hub ->
            hub.animate().cancel()
            hub.scaleX = 0.78f
            hub.scaleY = 0.78f
            hub.animate().scaleX(1f).scaleY(1f)
                .setDuration(240L)
                .setInterpolator(OvershootInterpolator(3.5f))
                .start()
        }
    }

    /**
     * Locks/unlocks the active profile: while locked, dragging or resizing a button does nothing and
     * shows a brief toast, so a layout can't be nudged by accident. Persisted on the profile.
     */
    private fun setProfileLocked(locked: Boolean) {
        profileLocked = locked
        KeyStore.setActiveLocked(this, locked)
        keyViews.forEach { it.locked = locked }
        // Locking implies "I'm done arranging", so leave edit mode (which also hides resize handles).
        if (locked && editMode) {
            setEditMode(false) // rebuilds the source boxes with the new (non-)touchability
        } else if (magnifyMode) {
            // Source-box touchability is decided when the boxes are built (touchable only while
            // editing AND unlocked). A lock change that doesn't pass through setEditMode must rebuild
            // them, else e.g. unlocking mid-edit would leave the source outlines non-draggable.
            refreshSourceBoxes()
        }
        val msg = if (locked) "Zones locked" else "Zones unlocked"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** Tears the overlay down completely; invoked by the hub menu's Close overlay action. */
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
            gravity = Gravity.TOP or Gravity.LEFT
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
        // Magnify zones use draggable/resizable source boxes instead of crosshair targets.
        if (magnifyMode) return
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
        // In magnify mode the source is shown live inside each zone, so a live-screen crosshair at
        // every source is redundant — and worse, it would sit over the exact region we capture,
        // forcing us to hide overlays (and flicker) on every frame. Suppress them here; the source
        // is still adjustable in edit mode via the draggable target markers.
        if (magnifyMode) return
        val density = resources.displayMetrics.density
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
                gravity = Gravity.TOP or Gravity.LEFT
                val (scx, scy) = naturalToScreen(c.targetX, c.targetY)
                // Centre exactly on the target; do not clamp (window may run off-screen) so the
                // crosshair sits on the same pixel as the 150dp edit marker — no jump on edit/run.
                x = scx - size / 2
                y = scy - size / 2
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
            gravity = Gravity.TOP or Gravity.LEFT
            // Centre exactly on the target; do not clamp (the larger edit window may run off-screen)
            // so the crosshair sits on the same pixel as the run-mode marker — no jump on edit/run.
            x = centerX - size / 2
            y = centerY - size / 2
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
                    lockNotified = false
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
                            if (profileLocked) {
                                if (!lockNotified) { lockNotified = true; onMoveBlockedWhileLocked() }
                            } else {
                                chosen.lp.x = markerStartX + dx.toInt()
                                chosen.lp.y = markerStartY + dy.toInt()
                                runCatching { wm.updateViewLayout(chosen.view, chosen.lp) }
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    clearMarkerLongPress()
                    val chosen = activeMarker
                    if (chosen != null && markerMoved && !markerLongPressed && !profileLocked) {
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

    // --- Floating control hub -------------------------------------------------

    /**
     * Shows the always-available control hub whenever the overlay is live (normal, hidden or edit
     * mode). It is the single, discoverable on-screen control: tap it for a menu to show/hide
     * buttons, edit, add, open the app or close the overlay. It is only suppressed while recording a
     * target, which takes over the full screen. Its appearance reflects the current mode.
     */
    private fun refreshControlHub() {
        val shouldShow = isRunning && recordingKeyId == null && captureLayer == null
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

    /**
     * Reflects the current mode on the hub so its state reads at a glance: an amber ring while
     * editing (with a pencil glyph) or while the buttons are hidden, and a neutral ring with the
     * grid glyph in the normal state.
     */
    private fun updateHubAppearance() {
        val hub = (controlHub as? ImageView) ?: return
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val accent = editMode || buttonsHidden
        hub.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xCC1A1A1A.toInt())
            setStroke(if (accent) dp(2) else dp(1), if (accent) 0xFFFFB300.toInt() else 0x55FFFFFF)
        }
        hub.setImageDrawable(getDrawable(if (editMode) R.drawable.ic_pencil else R.drawable.ic_hub))
        hub.contentDescription = when {
            editMode -> "ZoomTap \u2014 editing"
            buttonsHidden -> "ZoomTap \u2014 zones hidden"
            else -> "ZoomTap controls"
        }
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
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }

        // The hub centre is stored in the natural (rotation-0) frame, like the keys, so it stays on
        // the same physical spot across orientation. Default: near the right edge, ~30% down.
        val saved = KeyStore.loadHubPosition(this)
        if (saved != null) {
            hubNaturalCx = saved.first
            hubNaturalCy = saved.second
        } else {
            val (nw, nh) = naturalDims()
            hubNaturalCx = nw - sizePx / 2 - dp(8)
            hubNaturalCy = (nh * 0.30f).toInt()
        }

        controlHub = hub
        controlHubParams = lp
        placeHubFromNatural()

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
                        lp.x = lp.x.coerceIn(0, max(0, w - sizePx))
                        lp.y = lp.y.coerceIn(0, max(0, h - sizePx))
                        runCatching { wm.updateViewLayout(hub, lp) }
                        // Convert the dragged screen centre back into the natural frame and remember it.
                        val (ncx, ncy) = screenToNatural(lp.x + sizePx / 2, lp.y + sizePx / 2)
                        hubNaturalCx = ncx
                        hubNaturalCy = ncy
                        KeyStore.saveHubPosition(this, ncx, ncy)
                    } else {
                        showHubMenu()
                    }
                    true
                }
                else -> false
            }
        }

        updateHubAppearance()
        runCatching { wm.addView(hub, lp) }
    }

    /** Positions the hub window from its natural-frame centre, translated to the current rotation. */
    private fun placeHubFromNatural() {
        val lp = controlHubParams ?: return
        val size = lp.width
        val (sw, sh) = screenSize()
        val (scx, scy) = naturalToScreen(hubNaturalCx, hubNaturalCy)
        lp.x = (scx - size / 2).coerceIn(0, max(0, sw - size))
        lp.y = (scy - size / 2).coerceIn(0, max(0, sh - size))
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

        val activeName = KeyStore.activeProfile(this).name
        val header = TextView(this).apply {
            text = if (editMode) "Editing \u00B7 $activeName" else activeName
            setTextColor(if (editMode) 0xFFFFB300.toInt() else 0xFF00E5FF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.06f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        card.addView(header)

        fun item(glyph: String, text: String, destructive: Boolean, iconRes: Int? = null, onClick: () -> Unit) {
            val row = TextView(this).apply {
                val tint = if (destructive) 0xFFFF6B6B.toInt() else 0xFFFFFFFF.toInt()
                this.text = if (iconRes != null) text else "$glyph\u2002$text"
                setTextColor(tint)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(13), dp(34), dp(13))
                isClickable = true
                background = rippleBackground()
                if (iconRes != null) {
                    // A real vector icon (no emoji) rendered inline, sized to match the glyph rows.
                    val d = androidx.core.content.ContextCompat.getDrawable(this@OverlayService, iconRes)
                        ?.mutate()
                    val s = (textSize * 1.05f).toInt()
                    d?.setBounds(0, 0, s, s)
                    d?.setTint(tint)
                    setCompoundDrawables(d, null, null, null)
                    compoundDrawablePadding = dp(9)
                }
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

        fun divider() {
            // Subtle separator so related actions read as a group, without taking label space.
            card.addView(View(this).apply {
                setBackgroundColor(0x1AFFFFFF)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                    .apply { topMargin = dp(5); bottomMargin = dp(5) }
            })
        }

        if (editMode) {
            item("\u2713", "Done", false) { setEditMode(false) }
            item("\uFF0B", "Add", false) { addKeyFromOverlay() }
            // A profile can be locked while still in edit mode (e.g. long-pressing a button to open
            // its menu forces edit mode on without unlocking), so reflect the real lock state here
            // rather than assuming editing always implies unlocked.
            if (profileLocked) {
                item("", "Unlock", false, R.drawable.ic_unlocked) { setProfileLocked(false) }
            } else {
                item("", "Lock", false, R.drawable.ic_locked) { setProfileLocked(true) }
            }
            divider()
            item("\u2197\uFE0E", "Open app", false) { openApp() }
            item("\u2715", "Exit", true) {
                showConfirmDialog(
                    "Stop ZoomTap",
                    "This hides all zones and stops the overlay. Your profiles are kept.",
                    "Stop"
                ) { exitOverlay() }
            }
        } else {
            // Buttons: visibility + which set
            if (buttonsHidden) {
                item("\u25CE", "Show", false) { setButtonsHidden(false) }
            } else {
                item("\u2298", "Hide", false) { setButtonsHidden(true) }
            }
            item("\u21C4", "Switch profile", false) { showProfileSwitcher() }
            divider()
            if (profileLocked) {
                // Locked hides the editing tools; unlocking is the only way back to them.
                item("", "Unlock", false, R.drawable.ic_unlocked) { setProfileLocked(false) }
            } else {
                item("\u270E", "Edit", false) { setEditMode(true) }
                item("\uFF0B", "Add", false) {
                    setEditMode(true)
                    addKeyFromOverlay()
                }
                item("", "Lock", false, R.drawable.ic_locked) { setProfileLocked(true) }
            }
            divider()
            item("\u2197\uFE0E", "Open app", false) { openApp() }
            item("\u2715", "Exit", true) {
                showConfirmDialog(
                    "Stop ZoomTap",
                    "This hides all zones and stops the overlay. Your profiles are kept.",
                    "Stop"
                ) { exitOverlay() }
            }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }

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

    /** Profile picker, opened from the hub menu, to switch the active button set without the app. */
    private fun showProfileSwitcher() {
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
            text = "Switch profile"
            setTextColor(0xFFBBBBBB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.06f
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        card.addView(header)

        val activeId = KeyStore.activeProfileId(this)
        KeyStore.loadProfiles(this).forEach { profile ->
            val active = profile.id == activeId
            val row = TextView(this).apply {
                text = (if (active) "\u2713\u2002" else "\u2002\u2002") + profile.name
                setTextColor(if (active) 0xFF4CAF50.toInt() else 0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(13), dp(34), dp(13))
                isClickable = true
                background = rippleBackground()
                setOnClickListener {
                    removeKeyMenu()
                    if (!active) switchToProfile(profile.id)
                }
            }
            card.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        // Separator + create-new action so a fresh profile can be made without opening the app.
        card.addView(View(this).apply {
            setBackgroundColor(0x1AFFFFFF)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
                .apply { topMargin = dp(5); bottomMargin = dp(5) }
        })
        val newRow = TextView(this).apply {
            text = "\uFF0B\u2002New profile"
            setTextColor(0xFF00E5FF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(13), dp(34), dp(13))
            isClickable = true
            background = rippleBackground()
            setOnClickListener {
                removeKeyMenu()
                promptNewProfileName()
            }
        }
        card.addView(newRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }
        card.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) removeKeyMenu()
            false
        }
        keyMenu = card
        addCompositeScrim()
        val hubLp = controlHubParams
        val ax = hubLp?.x ?: 0; val ay = hubLp?.y ?: 0
        val aw = hubLp?.width ?: dp(46); val ah = hubLp?.height ?: dp(46)
        positionMenuOnLayout(card, lp) { cw, ch -> placeMenuAvoiding(cw, ch, ax, ay, aw, ah) }
        card.alpha = 0f
        runCatching { wm.addView(card, lp) }
    }

    /** Activates [profileId], reloading the overlay's keys to the new set. */
    private fun switchToProfile(profileId: String) {
        if (editMode) setEditMode(false)
        KeyStore.setActiveProfile(this, profileId)
        buttonsHidden = false
        reloadKeys()
        refreshViewMarkers()
        Toast.makeText(this, "Switched to \u201C${KeyStore.activeProfile(this).name}\u201D", Toast.LENGTH_SHORT).show()
    }

    private fun removeNameDialog() {
        nameDialog?.let { runCatching { wm.removeView(it) } }
        nameDialog = null
    }

    /** Focusable in-overlay prompt to name and create a new profile, then activate it. */
    private fun promptNewProfileName() {
        removeNameDialog()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val suggested = Profile.nextName(KeyStore.loadProfiles(this))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xF21F1F24.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(12).toFloat()
            setPadding(dp(20), dp(18), dp(20), dp(12))
        }

        card.addView(TextView(this).apply {
            text = "New profile"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
        })

        val input = EditText(this).apply {
            setText(suggested)
            setSelection(text.length)
            setSingleLine()
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF888888.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFF2C2C3D.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0x3300E5FF)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        card.addView(input, LinearLayout.LayoutParams(dp(250), LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(14) })

        val create = {
            val name = input.text.toString().trim().ifBlank { suggested }
            val profile = KeyStore.createProfile(this, name)
            removeNameDialog()
            if (editMode) setEditMode(false)
            buttonsHidden = false
            reloadKeys()
            refreshViewMarkers()
            Toast.makeText(this, "Created \u201C${profile.name}\u201D", Toast.LENGTH_SHORT).show()
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { create(); true } else false
        }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        fun textButton(label: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
            text = label
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.04f
            isClickable = true
            background = rippleBackground()
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { onClick() }
        }
        buttons.addView(textButton("Cancel", 0xFFBBBBBB.toInt()) { removeNameDialog() })
        buttons.addView(textButton("Create", 0xFF00E5FF.toInt()) { create() })
        card.addView(buttons, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(4) })

        // Back key dismisses the dialog (after the IME closes on the first press).
        card.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                event.action == android.view.KeyEvent.ACTION_UP) {
                removeNameDialog(); true
            } else false
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.55f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        nameDialog = card
        runCatching { wm.addView(card, lp) }
        input.requestFocus()
        input.post {
            (getSystemService(Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager)
                ?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun removeConfirmDialog() {
        confirmDialog?.let { runCatching { wm.removeView(it) } }
        confirmDialog = null
    }

    /** Focusable in-overlay confirm dialog for destructive actions (Delete / Clear / Exit). */
    private fun showConfirmDialog(
        title: String,
        message: String,
        confirmLabel: String,
        onConfirm: () -> Unit
    ) {
        removeKeyMenu()
        removeConfirmDialog()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xF21F1F24.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(12).toFloat()
            setPadding(dp(20), dp(18), dp(20), dp(12))
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
        })
        card.addView(TextView(this).apply {
            text = message
            setTextColor(0xFFB0B0C0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }, LinearLayout.LayoutParams(dp(250), LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(10) })

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        fun textButton(label: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
            text = label
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = true
            letterSpacing = 0.04f
            isClickable = true
            background = rippleBackground()
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { onClick() }
        }
        buttons.addView(textButton("Cancel", 0xFFBBBBBB.toInt()) { removeConfirmDialog() })
        buttons.addView(textButton(confirmLabel, 0xFFFF6B6B.toInt()) {
            removeConfirmDialog()
            onConfirm()
        })
        card.addView(buttons, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(8) })

        card.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                event.action == android.view.KeyEvent.ACTION_UP) {
                removeConfirmDialog(); true
            } else false
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.55f
        }
        confirmDialog = card
        runCatching { wm.addView(card, lp) }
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
        Toast.makeText(this, "Zone added \u2014 drag it into place, then set its source", Toast.LENGTH_SHORT).show()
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
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }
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
            text = config.label.ifBlank { "Zone" }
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
        item("\u2316", if (config.targetX >= 0) "Move target" else "Target", false) {
            startRecording(config.id)
        }
        item("\u2715", "Delete", true) {
            showConfirmDialog(
                "Delete zone",
                "Delete \u201C${config.label.ifBlank { "this zone" }}\u201D and its source region?",
                "Delete"
            ) { deleteKey(config) }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }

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
        item("\u2316", "Clear", true) {
            showConfirmDialog(
                "Clear target",
                "Remove this button's tap target? You can set a new one afterward.",
                "Clear"
            ) { clearTarget(config) }
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.LEFT }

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
        // Keep the duplicate tapping exactly where the original did, so a crosshair appears on that
        // spot. Reuse the original's explicit target if it has one; otherwise the original taps its
        // own centre, so pin the copy's target to the original button's centre (natural frame).
        val srcTargetX = if (config.targetX >= 0) config.targetX else config.x + config.width / 2
        val srcTargetY = if (config.targetY >= 0) config.targetY else config.y + config.height / 2
        val copy = config.copy(
            id = UUID.randomUUID().toString(),
            label = KeyConfig.nextLabel(existing),
            x = (config.x + (40 * resources.displayMetrics.density).toInt())
                .coerceIn(0, max(0, sw - config.width)),
            y = (config.y + (40 * resources.displayMetrics.density).toInt())
                .coerceIn(0, max(0, sh - config.height)),
            targetX = srcTargetX,
            targetY = srcTargetY
        )
        KeyStore.upsert(this, copy)
        reloadKeys()
        Toast.makeText(this, "Duplicated \u2014 taps the same spot; drag the copy into place", Toast.LENGTH_SHORT).show()
    }

    private fun deleteKey(config: KeyConfig) {
        removeKeyMenu()
        KeyStore.delete(this, config.id)
        reloadKeys()
        Toast.makeText(this, "Deleted \u201C${config.label}\u201D \u2014 add a new one from the hub or notification", Toast.LENGTH_SHORT).show()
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
                // Top-docked: square top edge (flush with the screen top), rounded bottom corners.
                cornerRadii = floatArrayOf(
                    0f, 0f, 0f, 0f,
                    dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat()
                )
                setColor(0xFA17171B.toInt())
            }
            elevation = dp(16).toFloat()
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Extra top padding clears the status bar so the title isn't under the clock/icons.
            setPadding(dp(20), statusBarHeightPx() + dp(10), dp(12), dp(6))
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

        // A live sample button mirrors the draft; it lives at the TOP of the scrollable editor (not
        // pinned), so the panel keeps full height for controls while the sample is still visible.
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
        // Insert the sample at the top of the scroll content so it scrolls with the editor.
        (binding.root.getChildAt(0) as? LinearLayout)?.addView(sampleArea, 0)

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

        // --- Numeric pixel dimensions: the magnify zone (click/display area) and, in magnify mode,
        // its source region. The source is aspect-locked to the zone, so typing a source dimension
        // just sets the zoom (source = zone / zoom); both source fields therefore describe the same
        // zoom and update together. All values are in the natural (portrait) pixel frame, matching
        // how zones are stored and corner-resized.
        run {
            val controls = binding.root.getChildAt(0) as? LinearLayout ?: return@run
            val (dsw, dsh) = screenSize()
            val maxDim = maxOf(dsw, dsh)
            val minZonePx = (64 * density).toInt()
            var syncing = false

            fun sectionLabel(text: String) = TextView(this).apply {
                this.text = text
                setTextColor(0xFFE0E0E0.toInt())
                setPadding(0, dp(14), 0, dp(2))
            }
            fun numField(initial: Int) = EditText(this).apply {
                setText(initial.toString())
                inputType = InputType.TYPE_CLASS_NUMBER
                setTextColor(0xFFFFFFFF.toInt())
                setHintTextColor(0xFF888888.toInt())
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            }
            fun caption(text: String) = TextView(this).apply {
                this.text = text
                setTextColor(0xFFAAAAAA.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            fun col(cap: String, field: EditText) = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(8) }
                addView(caption(cap))
                addView(field)
            }
            fun row(a: View, b: View) = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(a); addView(b)
            }
            // Commit a field's value on IME "Done" or when it loses focus, so mid-typing digits are
            // never clamped (e.g. typing "50" isn't snapped while "5" is on screen).
            fun commitOnDone(field: EditText, apply: (Int) -> Unit) {
                val run = { field.text.toString().toIntOrNull()?.let { apply(it) } }
                field.setOnEditorActionListener { _, id, _ ->
                    if (id == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { run(); field.clearFocus(); true } else false
                }
                field.setOnFocusChangeListener { _, has -> if (!has) run() }
            }

            val zoneW = numField(draft.width)
            val zoneH = numField(draft.height)
            val srcW = numField(((draft.width / draft.zoom) + 0.5f).toInt())
            val srcH = numField(((draft.height / draft.zoom) + 0.5f).toInt())

            fun syncFields() {
                syncing = true
                zoneW.setText(draft.width.toString())
                zoneH.setText(draft.height.toString())
                srcW.setText(((draft.width / draft.zoom) + 0.5f).toInt().toString())
                srcH.setText(((draft.height / draft.zoom) + 0.5f).toInt().toString())
                syncing = false
            }

            // Apply the draft's zone size to the live key and re-lay-out its window + source box.
            fun applyZoneSize() {
                keyView?.let { kv ->
                    kv.config.width = draft.width
                    kv.config.height = draft.height
                    kv.reapplyGeometry()
                    kv.applyConfig()
                }
                refreshSourceBoxes()
                requestMagnifyRefresh(0L)
                refreshSample()
            }

            // Apply the draft's zoom to the live key + source box.
            fun applyZoom() {
                keyView?.config?.zoom = draft.zoom
                refreshSourceBoxes()
                requestMagnifyRefresh(0L)
            }

            commitOnDone(zoneW) {
                if (syncing) return@commitOnDone
                draft.width = it.coerceIn(minZonePx, maxDim)
                applyZoneSize(); syncFields()
            }
            commitOnDone(zoneH) {
                if (syncing) return@commitOnDone
                draft.height = it.coerceIn(minZonePx, maxDim)
                applyZoneSize(); syncFields()
            }
            commitOnDone(srcW) {
                if (syncing) return@commitOnDone
                val v = it.coerceAtLeast(1)
                draft.zoom = (draft.width.toFloat() / v).coerceIn(MIN_ZOOM, MAX_ZOOM)
                applyZoom(); syncFields()
            }
            commitOnDone(srcH) {
                if (syncing) return@commitOnDone
                val v = it.coerceAtLeast(1)
                draft.zoom = (draft.height.toFloat() / v).coerceIn(MIN_ZOOM, MAX_ZOOM)
                applyZoom(); syncFields()
            }

            controls.addView(sectionLabel(if (magnifyMode) "Magnify zone size (px)" else "Button size (px)"))
            controls.addView(row(col("Width", zoneW), col("Height", zoneH)))
            if (magnifyMode) {
                controls.addView(sectionLabel("Source region size (px)"))
                controls.addView(row(col("Width", srcW), col("Height", srcH)))

                // Label position: a segmented picker (Bottom / Top / Center / Hidden) over the zone.
                controls.addView(sectionLabel("Label position"))
                val posRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val posOptions = KeyConfig.Companion.LabelPosition.ALL
                val posChips = mutableListOf<TextView>()
                fun styleChip(chip: TextView, selected: Boolean) {
                    chip.setTextColor(if (selected) 0xFF0B0B0F.toInt() else 0xFFE0E0E0.toInt())
                    chip.background = GradientDrawable().apply {
                        cornerRadius = dp(18).toFloat()
                        setColor(if (selected) 0xFF22D3EE.toInt() else 0xFF2A2A33.toInt())
                    }
                }
                posOptions.forEachIndexed { idx, pos ->
                    val chip = TextView(this).apply {
                        text = KeyConfig.Companion.LabelPosition.name(pos)
                        gravity = Gravity.CENTER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setPadding(dp(6), dp(9), dp(6), dp(9))
                        isClickable = true
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { if (idx > 0) marginStart = dp(6) }
                        setOnClickListener {
                            draft.labelPosition = pos
                            posChips.forEachIndexed { i, c -> styleChip(c, posOptions[i] == pos) }
                            preview()
                        }
                    }
                    styleChip(chip, pos == draft.labelPosition)
                    posChips.add(chip)
                    posRow.addView(chip)
                }
                controls.addView(posRow)
            }
        }

        val lp = WindowManager.LayoutParams(
            panelWidthPx(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Docked to the TOP of the screen (reclaims that real estate), centered and width-capped
            // so it doesn't stretch full-width on landscape.
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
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
            val maxH = (sh * 0.82f).toInt()
            if (container.height > maxH) {
                val svParams = binding.root.layoutParams
                svParams.height = (maxH - header.height - footer.height)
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

        // Applies the draft to storage once (called on close); per-tick previews stay in memory only.
        fun commitTargetDraft() {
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
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(0xFA17171B.toInt())
                // Top-docked: square top edge, rounded bottom corners.
                cornerRadii = floatArrayOf(
                    0f, 0f, 0f, 0f,
                    dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat(), dp(22).toFloat()
                )
            }
            elevation = dp(16).toFloat()
            // Extra top padding clears the status bar so the title isn't under the clock/icons.
            setPadding(dp(20), statusBarHeightPx() + dp(8), dp(20), dp(16))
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
            setOnClickListener { commitTargetDraft(); removeCustomizePanel() }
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

        // Applies the draft to the live key in memory (drives the on-screen preview) but does NOT
        // touch disk — persisting on every slider tick was writing the full profile JSON dozens of
        // times per drag. commitTargetDraft() flushes to storage once when the panel closes.
        fun previewTarget() {
            updateTargetSample()
            keyViews.firstOrNull { it.config.id == config.id }?.config?.apply {
                targetStyle = draft.targetStyle
                targetSize = draft.targetSize
                targetColor = draft.targetColor
                targetOpacity = draft.targetOpacity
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
            setOnClickListener { commitTargetDraft(); removeCustomizePanel() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        container.addView(done)

        updateTargetSample()

        val lp = WindowManager.LayoutParams(
            panelWidthPx(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL }

        container.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE) { commitTargetDraft(); removeCustomizePanel() }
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
        when {
            // FOREGROUND_SERVICE_TYPE_SPECIAL_USE (and the "specialUse" manifest enum) only exist
            // on API 34+. Passing that type bit on API 29-33 throws IllegalArgumentException.
            Build.VERSION.SDK_INT >= 34 ->
                startForeground(
                    NOTIF_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                startForeground(NOTIF_ID, buildNotification(), 0)
            else ->
                startForeground(NOTIF_ID, buildNotification())
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    /**
     * Re-declares the foreground service to include the mediaProjection type, required (API 29+)
     * before obtaining a MediaProjection, and mandatory on API 34+. Keeps the specialUse type too.
     */
    private fun promoteForegroundForProjection() {
        runCatching {
            when {
                Build.VERSION.SDK_INT >= 34 ->
                    startForeground(
                        NOTIF_ID,
                        buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    startForeground(
                        NOTIF_ID,
                        buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                else ->
                    startForeground(NOTIF_ID, buildNotification())
            }
        }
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
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setOngoing(true)
        if (capturePaused) {
            // Live capture was lost/denied: make the failure explicit and offer a one-tap resume
            // (tapping the notification body or the Resume action re-requests screen capture).
            builder.setContentText(getString(R.string.notification_capture_paused))
                .setContentIntent(action(ACTION_RESUME_CAPTURE, 5))
                .addAction(0, getString(R.string.action_resume), action(ACTION_RESUME_CAPTURE, 5))
                .addAction(0, getString(R.string.action_use_screenshots), action(ACTION_USE_SCREENSHOTS, 6))
                .addAction(0, getString(R.string.action_stop), action(ACTION_STOP, 3))
        } else {
            val editLabel = if (editMode) R.string.action_done else R.string.action_edit
            val hideLabel = if (buttonsHidden) R.string.action_show else R.string.action_hide
            builder.setContentText(getString(R.string.notification_text))
                .setContentIntent(openIntent)
                .addAction(0, getString(editLabel), action(ACTION_TOGGLE_EDIT, 1))
                .addAction(0, getString(hideLabel), action(ACTION_HIDE, 4))
                .addAction(0, getString(R.string.action_stop), action(ACTION_STOP, 3))
        }
        return builder.build()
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
        const val ACTION_HIDE = "com.precisionbuttons.app.HIDE"
        const val ACTION_ADD = "com.precisionbuttons.app.ADD"
        const val ACTION_STOP = "com.precisionbuttons.app.STOP"
        const val ACTION_RESUME_CAPTURE = "com.precisionbuttons.app.RESUME_CAPTURE"
        const val ACTION_USE_SCREENSHOTS = "com.precisionbuttons.app.USE_SCREENSHOTS"
        const val ACTION_PROJECTION_GRANTED = "com.precisionbuttons.app.PROJECTION_GRANTED"
        const val ACTION_PROJECTION_DENIED = "com.precisionbuttons.app.PROJECTION_DENIED"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        /** Called by [ProjectionRequestActivity] after consent is granted; forwards to the service. */
        fun deliverProjection(context: Context, resultCode: Int, data: Intent) {
            val i = Intent(context, OverlayService::class.java)
                .setAction(ACTION_PROJECTION_GRANTED)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            context.startService(i)
        }

        /** Called by [ProjectionRequestActivity] when consent is declined/unavailable. */
        fun deliverProjectionDenied(context: Context) {
            val i = Intent(context, OverlayService::class.java).setAction(ACTION_PROJECTION_DENIED)
            context.startService(i)
        }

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
