package com.screenkeys.app.service

import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import com.screenkeys.app.IUserService
import kotlin.system.exitProcess

/**
 * Shizuku user service. Bound by Shizuku and therefore runs in a separate process with the
 * shell (ADB) UID, which holds the INJECT_EVENTS permission that normal apps cannot get.
 *
 * Key events are injected directly through the hidden `InputManager.injectInputEvent` API. This
 * is effectively instantaneous because it stays inside this already-running process. The older
 * approach of shelling out to the framework `input` command is kept only as a fallback, since
 * each `input` invocation spins up a fresh JVM (`app_process`) and adds ~0.5-1s of latency.
 *
 * Events are delivered to the foreground window regardless of whether any text field is focused.
 */
class InjectUserService : IUserService.Stub() {

    // Resolves a working injector across Android versions:
    // - API 34+ exposes injection on InputManagerGlobal
    // - older releases expose it on InputManager
    private val inject: ((InputEvent) -> Boolean)? by lazy { resolveInjector() }

    override fun destroy() {
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun injectKey(keyCode: Int): Boolean {
        if (injectKeyDirect(keyCode)) return true
        return runShell(arrayOf("input", "keyevent", keyCode.toString()))
    }

    override fun injectText(text: String): Boolean {
        if (injectTextDirect(text)) return true
        val encoded = text.replace(" ", "%s")
        return runShell(arrayOf("input", "text", encoded))
    }

    private fun injectKeyDirect(keyCode: Int): Boolean {
        val injector = inject ?: return false
        return try {
            val now = SystemClock.uptimeMillis()
            val down = keyEvent(now, KeyEvent.ACTION_DOWN, keyCode)
            val up = keyEvent(now, KeyEvent.ACTION_UP, keyCode)
            injector(down) && injector(up)
        } catch (e: Throwable) {
            false
        }
    }

    private fun injectTextDirect(text: String): Boolean {
        val injector = inject ?: return false
        return try {
            val kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
            val events = kcm.getEvents(text.toCharArray()) ?: return false
            var ok = true
            for (e in events) {
                val now = SystemClock.uptimeMillis()
                val ev = KeyEvent(
                    now, now, e.action, e.keyCode, e.repeatCount, e.metaState,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, e.scanCode,
                    e.flags or KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD
                )
                if (!injector(ev)) ok = false
            }
            ok
        } catch (e: Throwable) {
            false
        }
    }

    private fun keyEvent(time: Long, action: Int, keyCode: Int): KeyEvent = KeyEvent(
        time, time, action, keyCode, 0, 0,
        KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
        KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD
    )

    private fun resolveInjector(): ((InputEvent) -> Boolean)? {
        // INJECT_INPUT_EVENT_MODE_ASYNC = 0 (fire-and-forget, lowest latency)
        val classNames = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager"
        )
        for (name in classNames) {
            runCatching {
                val cls = Class.forName(name)
                val instance = cls.getMethod("getInstance").invoke(null)
                val method = cls.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                return { event -> method.invoke(instance, event, 0) as Boolean }
            }
        }
        return null
    }

    private fun runShell(cmd: Array<String>): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(cmd)
            process.waitFor() == 0
        } catch (e: Exception) {
            false
        }
    }
}
