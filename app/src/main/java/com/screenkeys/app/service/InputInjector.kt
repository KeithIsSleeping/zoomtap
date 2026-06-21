package com.screenkeys.app.service

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.screenkeys.app.BuildConfig
import com.screenkeys.app.IUserService
import rikka.shizuku.Shizuku

/**
 * Bridges the app to the privileged [InjectUserService] over Shizuku.
 *
 * Lifecycle: ensure Shizuku is installed + running, request the Shizuku permission, then bind
 * the user service. Once bound, [injectKey] / [injectText] run with shell privileges.
 */
object InputInjector {

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    const val PERMISSION_REQUEST_CODE = 4711

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Invoked on the main thread whenever the bound state changes (connect/disconnect). */
    @Volatile
    var onStateChanged: (() -> Unit)? = null

    @Volatile
    private var service: IUserService? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(
                BuildConfig.APPLICATION_ID,
                InjectUserService::class.java.name
            )
        )
            .daemon(false)
            .processNameSuffix("inject")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = if (binder != null && binder.pingBinder()) {
                IUserService.Stub.asInterface(binder)
            } else null
            notifyStateChanged()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            notifyStateChanged()
        }
    }

    private fun notifyStateChanged() {
        mainHandler.post { onStateChanged?.invoke() }
    }

    /** True if the Shizuku app is installed. */
    fun isShizukuInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** True if the Shizuku service is running and its binder is alive. */
    fun isShizukuRunning(): Boolean = Shizuku.pingBinder()

    /** True if the user has granted this app Shizuku permission. */
    fun hasPermission(): Boolean =
        isShizukuRunning() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

    /** True once the privileged user service is bound and ready to inject. */
    fun isReady(): Boolean = service != null

    /**
     * Requests Shizuku permission. The result is delivered to listeners registered via
     * [Shizuku.addRequestPermissionResultListener].
     */
    fun requestPermission() {
        if (!isShizukuRunning()) return
        if (Shizuku.shouldShowRequestPermissionRationale()) return
        Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
    }

    /** Binds the privileged user service if permission is granted and not already bound. */
    fun bind() {
        if (service != null) return
        if (!hasPermission()) return
        try {
            Shizuku.bindUserService(userServiceArgs, connection)
        } catch (e: Exception) {
            service = null
        }
    }

    fun unbind() {
        if (service == null) return
        try {
            Shizuku.unbindUserService(userServiceArgs, connection, true)
        } catch (e: Exception) {
            // ignore
        }
        service = null
    }

    fun injectKey(keyCode: Int): Boolean = try {
        service?.injectKey(keyCode) ?: false
    } catch (e: Exception) {
        false
    }

    fun injectText(text: String): Boolean = try {
        service?.injectText(text) ?: false
    } catch (e: Exception) {
        false
    }

    /** Human-readable status for the UI. */
    fun status(context: Context): Status = when {
        !isShizukuInstalled(context) -> Status.NOT_INSTALLED
        !isShizukuRunning() -> Status.NOT_RUNNING
        !hasPermission() -> Status.NO_PERMISSION
        !isReady() -> Status.NOT_BOUND
        else -> Status.READY
    }

    enum class Status { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, NOT_BOUND, READY }
}
