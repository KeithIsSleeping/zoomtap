package com.screenkeys.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * The engine behind no-setup key actions. Once the user enables this service in
 * Settings > Accessibility, it can:
 *  - [tap] anywhere on screen (including over other apps/games) via gesture dispatch, and
 *  - [typeText] into the currently focused editable field.
 *
 * Neither requires root or Shizuku. It cannot, however, inject hardware key events to an
 * unfocused window — that capability is reserved for privileged apps by Android.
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

    /** Appends [text] to the currently focused editable field. Returns false if none is focused. */
    fun typeText(text: String): Boolean {
        if (text.isEmpty()) return false
        val node = findFocusedEditable() ?: return false
        val existing = node.text?.toString() ?: ""
        val combined = existing + text
        val setArgs = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                combined
            )
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        if (ok) {
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, combined.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, combined.length)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        }
        return ok
    }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        val byInput = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (byInput != null && byInput.isEditable) return byInput
        val root = rootInActiveWindow ?: return null
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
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
