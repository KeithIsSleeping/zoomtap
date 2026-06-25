package com.precisionbuttons.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.provider.Settings
import android.text.TextUtils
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
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Dispatches a single tap at the given absolute screen coordinates. */
    fun tap(x: Float, y: Float, durationMs: Long = 40L): Boolean {
        if (x < 0 || y < 0) return false
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        return runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
    }

    /** Collapses the notification shade (e.g. after a notification action runs). API 31+. */
    fun collapseNotificationShade() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            runCatching { performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }
        }
    }

    companion object {
        @Volatile
        var instance: KeyAccessibilityService? = null
            private set

        /** True while the service is connected and able to act. */
        fun isRunning(): Boolean = instance != null

        /** True if the user has enabled this accessibility service in system settings. */
        fun isEnabled(context: Context): Boolean {
            val expected = "${context.packageName}/${KeyAccessibilityService::class.java.name}"
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            for (component in splitter) {
                if (component.equals(expected, ignoreCase = true)) return true
            }
            return false
        }
    }
}
