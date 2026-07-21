package com.precisionbuttons.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.accessibility.AccessibilityEvent

/**
 * The engine behind no-setup tap actions. Once the user enables this service in
 * Settings > Accessibility, it can [tap] anywhere on screen (including over other apps/games)
 * via gesture dispatch — no root or Shizuku required. It cannot inject hardware key events to an
 * unfocused window; that capability is reserved for privileged apps by Android.
 */
class KeyAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* not needed */ }

    override fun onInterrupt() { /* not needed */ }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        tapQueue.clear()
        dispatching = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    private val handler = Handler(Looper.getMainLooper())

    // Only one accessibility gesture can be in flight at a time; a second dispatch while one is
    // still running is rejected (or the prior one is cancelled), which silently dropped rapid taps
    // — e.g. quickly alternating between two buttons. Taps are queued and dispatched one at a time,
    // each fired the instant the previous gesture reports completion/cancellation, so none are lost.
    private data class PendingTap(val x: Float, val y: Float, val durationMs: Long, val attempts: Int = 0)
    private val tapQueue = ArrayDeque<PendingTap>()
    private var dispatching = false
    private var dispatchGen = 0

    /** Enqueues a single tap at the given absolute screen coordinates. */
    fun tap(x: Float, y: Float, durationMs: Long = 40L): Boolean {
        if (x < 0 || y < 0) return false
        tapQueue.addLast(PendingTap(x, y, durationMs))
        // Cap the backlog so a burst of mashing can't pile up an unbounded queue of stale taps.
        while (tapQueue.size > 8) tapQueue.removeFirst()
        pumpTapQueue()
        return true
    }

    private fun pumpTapQueue() {
        if (dispatching) return
        val tap = tapQueue.removeFirstOrNull() ?: return
        dispatching = true
        val gen = ++dispatchGen
        val path = Path().apply { moveTo(tap.x, tap.y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, tap.durationMs))
            .build()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (dispatchGen == gen) { dispatching = false; pumpTapQueue() }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (dispatchGen == gen) { dispatching = false; pumpTapQueue() }
            }
        }
        val dispatched = runCatching { dispatchGesture(gesture, callback, handler) }.getOrDefault(false)
        if (!dispatched) {
            // The framework refused the dispatch (still busy); retry this tap shortly, up to a cap.
            dispatching = false
            if (tap.attempts < 5) {
                tapQueue.addFirst(tap.copy(attempts = tap.attempts + 1))
                handler.postDelayed({ pumpTapQueue() }, 16L)
            } else {
                // Give up on this tap, but keep the queue moving so later taps aren't stranded.
                pumpTapQueue()
            }
        } else {
            // Watchdog: if the completion callback never arrives, don't let the queue stall forever.
            handler.postDelayed({
                if (dispatching && dispatchGen == gen) { dispatching = false; pumpTapQueue() }
            }, tap.durationMs + 200L)
        }
    }

    /** Collapses the notification shade (e.g. after a notification action runs). API 31+. */
    fun collapseNotificationShade() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            runCatching { performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }
        }
    }

    // --- Screen capture (for magnification zones) -----------------------------
    // Uses the accessibility service's own takeScreenshot capability (canTakeScreenshot=true), so
    // there is NO MediaProjection "Start recording?" prompt and no recording notification. It is
    // rate-limited by the framework (a too-soon call fails with an interval error), so we guard with
    // a minimum interval and a single-in-flight flag and simply report null when we must skip.
    private var lastShotAt = 0L
    @Volatile private var shotInFlight = false

    /**
     * Grabs a one-off screenshot of the default display and returns a software ARGB_8888 [Bitmap]
     * on the main thread, or null on failure / too-soon / unsupported (< API 30). The caller owns
     * the returned bitmap.
     */
    fun captureScreen(minIntervalMs: Long = 300L, onResult: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { onResult(null); return }
        if (shotInFlight) { onResult(null); return }
        val now = SystemClock.uptimeMillis()
        if (now - lastShotAt < minIntervalMs) { onResult(null); return }
        shotInFlight = true
        lastShotAt = now
        val done = { bmp: Bitmap? -> shotInFlight = false; onResult(bmp) }
        val ok = runCatching {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val bmp = runCatching {
                        val hb = screenshot.hardwareBuffer
                        val soft = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                            ?.copy(Bitmap.Config.ARGB_8888, false)
                        hb.close()
                        soft
                    }.getOrNull()
                    done(bmp)
                }

                override fun onFailure(errorCode: Int) {
                    // Most commonly ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT; back off a touch.
                    lastShotAt = SystemClock.uptimeMillis()
                    done(null)
                }
            })
            true
        }.getOrDefault(false)
        if (!ok) done(null)
    }

    companion object {
        @Volatile
        var instance: KeyAccessibilityService? = null
            private set

        /** True while the service is connected and able to act. */
        fun isRunning(): Boolean = instance != null

        /** True if the user has enabled this accessibility service in system settings. */
        fun isEnabled(context: Context): Boolean {
            // 1) The strongest signal: the service is connected in THIS process/user right now.
            if (instance != null) return true

            val myPkg = context.packageName
            val myClass = KeyAccessibilityService::class.java.name

            // 2) Ask AccessibilityManager for the services enabled in the app's own user context.
            //    This avoids parsing the raw settings string (fragile across users / name formats).
            runCatching {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                        as? android.view.accessibility.AccessibilityManager
                val list = am?.getEnabledAccessibilityServiceList(
                    android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
                ).orEmpty()
                for (info in list) {
                    val si = info.resolveInfo?.serviceInfo ?: continue
                    if (si.packageName == myPkg && si.name == myClass) return true
                }
            }

            // 3) Last resort: parse the secure setting, tolerating short (relative) class forms.
            val expectedFull = "$myPkg/$myClass"
            val expectedShort = "$myPkg/${myClass.removePrefix(myPkg)}" // e.g. pkg/.service.Foo
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            if (enabled.isNullOrEmpty()) return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            for (component in splitter) {
                if (component.equals(expectedFull, ignoreCase = true) ||
                    component.equals(expectedShort, ignoreCase = true)
                ) return true
            }
            return false
        }
    }
}
