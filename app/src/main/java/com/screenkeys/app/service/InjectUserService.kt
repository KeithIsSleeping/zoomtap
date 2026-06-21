package com.screenkeys.app.service

import com.screenkeys.app.IUserService
import kotlin.system.exitProcess

/**
 * Shizuku user service. Bound by Shizuku and therefore runs in a separate process with the
 * shell (ADB) UID, which holds the INJECT_EVENTS permission that normal apps cannot get.
 *
 * Injection is performed by shelling out to the framework `input` command (the same one
 * `adb shell input ...` uses), which delivers events to the foreground window — regardless of
 * whether any text field is focused.
 */
class InjectUserService : IUserService.Stub() {

    override fun destroy() {
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun injectKey(keyCode: Int): Boolean {
        return runShell(arrayOf("input", "keyevent", keyCode.toString()))
    }

    override fun injectText(text: String): Boolean {
        // `input text` uses spaces as token separators, so encode them as %s.
        val encoded = text.replace(" ", "%s")
        return runShell(arrayOf("input", "text", encoded))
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
