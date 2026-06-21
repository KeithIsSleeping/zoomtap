package com.screenkeys.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.screenkeys.app.data.KeyStore
import com.screenkeys.app.databinding.ActivityMainBinding
import com.screenkeys.app.model.KeyConfig
import com.screenkeys.app.service.OverlayService
import com.screenkeys.app.service.InputInjector
import com.screenkeys.app.ui.KeyAdapter
import com.screenkeys.app.ui.KeyEditorDialog
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: KeyAdapter

    private var primaryAction: () -> Unit = {}

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == InputInjector.PERMISSION_REQUEST_CODE) {
                if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    InputInjector.bind()
                }
                refreshUi()
            }
        }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshUi() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshUi() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val basePad = (16 * resources.displayMetrics.density).toInt()
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                bars.left + basePad,
                bars.top + basePad,
                bars.right + basePad,
                bars.bottom + basePad
            )
            insets
        }

        adapter = KeyAdapter(
            onEdit = { editKey(it) },
            onDelete = { confirmDelete(it) },
            onToggleEnabled = { key, enabled ->
                key.enabled = enabled
                KeyStore.upsert(this, key)
                refreshServiceIfRunning()
            }
        )
        binding.keyList.layoutManager = LinearLayoutManager(this)
        binding.keyList.adapter = adapter

        binding.serviceButton.setOnClickListener { toggleService() }
        binding.shizukuButton.setOnClickListener { primaryAction() }
        binding.addButton.setOnClickListener { addKey() }
        binding.editModeButton.setOnClickListener { toggleEditMode() }

        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)

        requestNotificationPermission()
    }

    override fun onDestroy() {
        InputInjector.onStateChanged = null
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Auto-refresh the moment the privileged service connects/disconnects, so the user
        // never has to tap to move past "Connecting to Shizuku…".
        InputInjector.onStateChanged = { runOnUiThread { refreshUi() } }
        refreshUi()
    }

    override fun onPause() {
        InputInjector.onStateChanged = null
        super.onPause()
    }

    private fun refreshUi() {
        val canOverlay = Settings.canDrawOverlays(this)
        val running = OverlayService.isRunning

        binding.serviceButton.text = if (running) "Stop overlay" else "Start overlay"
        binding.serviceButton.isEnabled = canOverlay
        binding.editModeButton.isEnabled = running

        val keys = KeyStore.load(this)
        adapter.submit(keys)
        binding.emptyText.visibility =
            if (keys.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE

        InputInjector.bind()

        val installed = InputInjector.isShizukuInstalled(this)
        val shizukuRunning = InputInjector.isShizukuRunning()
        val authorized = InputInjector.hasPermission()
        val bound = InputInjector.isReady()
        val allReady = bound && canOverlay

        // Hide the whole setup card once everything is in place; it reappears automatically
        // whenever a step regresses (e.g. Shizuku stops after a reboot).
        binding.setupCard.visibility =
            if (allReady) android.view.View.GONE else android.view.View.VISIBLE

        if (!allReady) {
            // Live checklist
            fun mark(done: Boolean) = if (done) "\u2705" else "\u2B1C"
            binding.setupStepsText.text = listOf(
                "${mark(installed)}  1. Install Shizuku",
                "${mark(shizukuRunning)}  2. Start Shizuku service",
                "${mark(authorized && bound)}  3. Authorize ScreenKeys",
                "${mark(canOverlay)}  4. Allow display over other apps"
            ).joinToString("\n")

            // Primary call-to-action drives whatever step is next
            when {
                !installed -> setPrimary("Install Shizuku") { openInstallShizuku() }
                !shizukuRunning -> setPrimary("Start Shizuku") { openShizukuApp() }
                !authorized -> setPrimary("Authorize ScreenKeys") { InputInjector.requestPermission() }
                !bound -> setPrimary("Connecting to Shizuku\u2026", enabled = false) {}
                !canOverlay -> setPrimary("Allow display over other apps") { requestOverlayPermission() }
            }

            // Reboot guidance — only relevant once Shizuku is installed
            binding.rebootHintText.visibility =
                if (installed) android.view.View.VISIBLE else android.view.View.GONE
            binding.rebootHintText.text = if (!shizukuRunning && installed) {
                "\u26A0\uFE0F Shizuku isn't running. It stops every time you restart your phone. " +
                    "Tap \u201CStart Shizuku\u201D, then in Shizuku tap Start (via wireless debugging) \u2014 " +
                    "about 15 seconds, no computer needed."
            } else {
                "\u2139\uFE0F Heads up: Shizuku turns off when you restart your phone. If your keys stop " +
                    "working afterward, reopen ScreenKeys and tap \u201CStart Shizuku\u201D."
            }
        }

        binding.statusText.text = when {
            allReady && running -> "\u2705 Ready \u00B7 ${keys.count { it.enabled }} key(s) active"
            allReady -> "\u2705 Ready \u00B7 tap Start overlay to show your keys"
            else -> "\u26A0\uFE0F Setup needed \u2014 follow the steps below"
        }
    }

    private fun setPrimary(label: String, enabled: Boolean = true, action: () -> Unit) {
        binding.shizukuButton.text = label
        binding.shizukuButton.isEnabled = enabled
        primaryAction = action
    }

    private fun openShizukuApp() {
        val intent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (intent != null) {
            startActivity(intent)
        } else {
            openInstallShizuku()
        }
    }

    private fun openInstallShizuku() {
        AlertDialog.Builder(this)
            .setTitle("Install Shizuku")
            .setMessage(
                "ScreenKeys sends key presses to other apps through Shizuku, which grants " +
                    "shell-level access without rooting your phone.\n\n" +
                    "1. Install Shizuku (free) from the Play Store.\n" +
                    "2. Open Shizuku and start it via wireless debugging \u2014 no PC needed on " +
                    "Android 11+.\n" +
                    "3. Return here; ScreenKeys will walk you through the rest."
            )
            .setPositiveButton("Open Play Store") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("market://details?id=moe.shizuku.privileged.api")
                        )
                    )
                }.onFailure {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api")
                        )
                    )
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun toggleService() {
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        if (OverlayService.isRunning) {
            OverlayService.stop(this)
        } else {
            OverlayService.start(this)
        }
        binding.serviceButton.postDelayed({ refreshUi() }, 300)
    }

    private fun toggleEditMode() {
        if (!OverlayService.isRunning) {
            Toast.makeText(this, "Start the overlay first.", Toast.LENGTH_SHORT).show()
            return
        }
        startService(
            Intent(this, OverlayService::class.java)
                .setAction(OverlayService.ACTION_TOGGLE_EDIT)
        )
    }

    private fun addKey() {
        val newKey = KeyConfig(label = "Key ${KeyStore.load(this).size + 1}")
        KeyEditorDialog.show(this, newKey) { saved ->
            KeyStore.upsert(this, saved)
            refreshServiceIfRunning()
            refreshUi()
        }
    }

    private fun editKey(key: KeyConfig) {
        val startedForEdit = !OverlayService.isRunning && Settings.canDrawOverlays(this)
        OverlayService.beginEdit(this, key)
        KeyEditorDialog.show(
            context = this,
            original = key,
            onPreview = { preview -> OverlayService.preview(preview) },
            onCancel = { OverlayService.preview(key) },
            onClose = {
                OverlayService.endEdit(key)
                if (startedForEdit) OverlayService.stop(this)
            },
            onSave = { saved ->
                val current = KeyStore.load(this).firstOrNull { it.id == saved.id }
                val merged = if (current != null)
                    saved.copy(x = current.x, y = current.y, size = current.size) else saved
                KeyStore.upsert(this, merged)
                refreshServiceIfRunning()
                refreshUi()
            }
        )
    }

    private fun confirmDelete(key: KeyConfig) {
        AlertDialog.Builder(this)
            .setTitle("Delete key")
            .setMessage("Delete \"${key.label}\"?")
            .setPositiveButton("Delete") { _, _ ->
                KeyStore.delete(this, key.id)
                refreshServiceIfRunning()
                refreshUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshServiceIfRunning() {
        if (OverlayService.isRunning) OverlayService.refresh(this)
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
