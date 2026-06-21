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

        binding.permissionButton.setOnClickListener { requestOverlayPermission() }
        binding.serviceButton.setOnClickListener { toggleService() }
        binding.shizukuButton.setOnClickListener { onShizukuButton() }
        binding.addButton.setOnClickListener { addKey() }
        binding.editModeButton.setOnClickListener { toggleEditMode() }

        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)

        requestNotificationPermission()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        val canOverlay = Settings.canDrawOverlays(this)
        binding.permissionButton.visibility = if (canOverlay) android.view.View.GONE
            else android.view.View.VISIBLE

        binding.serviceButton.text =
            if (OverlayService.isRunning) "Stop overlay" else "Start overlay"

        val running = OverlayService.isRunning
        binding.editModeButton.isEnabled = running

        val keys = KeyStore.load(this)
        adapter.submit(keys)
        binding.emptyText.visibility =
            if (keys.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE

        InputInjector.bind()
        val injectStatus = InputInjector.status(this)
        binding.shizukuButton.text = when (injectStatus) {
            InputInjector.Status.NOT_INSTALLED -> "Install Shizuku (required for keys)"
            InputInjector.Status.NOT_RUNNING -> "Start Shizuku service"
            InputInjector.Status.NO_PERMISSION -> "Grant Shizuku permission"
            InputInjector.Status.NOT_BOUND -> "Connecting to Shizuku\u2026"
            InputInjector.Status.READY -> "Key injection ready \u2713"
        }

        binding.statusText.text = when {
            !canOverlay -> "Overlay permission required."
            injectStatus != InputInjector.Status.READY ->
                "Set up Shizuku so keys can be sent to games."
            running -> "Overlay running \u00B7 ${keys.count { it.enabled }} key(s) \u00B7 injection ready"
            else -> "Ready. Start the overlay to show your keys."
        }
    }

    private fun onShizukuButton() {
        when (InputInjector.status(this)) {
            InputInjector.Status.NOT_INSTALLED -> openShizukuHelp()
            InputInjector.Status.NOT_RUNNING -> openShizukuApp()
            InputInjector.Status.NO_PERMISSION -> InputInjector.requestPermission()
            InputInjector.Status.NOT_BOUND -> InputInjector.bind()
            InputInjector.Status.READY ->
                Toast.makeText(this, "Key injection is ready.", Toast.LENGTH_SHORT).show()
        }
        binding.shizukuButton.postDelayed({ refreshUi() }, 300)
    }

    private fun openShizukuApp() {
        val intent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (intent != null) {
            startActivity(intent)
        } else {
            openShizukuHelp()
        }
    }

    private fun openShizukuHelp() {
        AlertDialog.Builder(this)
            .setTitle("Shizuku required")
            .setMessage(
                "ScreenKeys sends key presses to other apps through Shizuku, which grants " +
                    "shell-level permission without rooting.\n\n" +
                    "1. Install Shizuku from the Play Store.\n" +
                    "2. Start it via wireless debugging (no PC needed on Android 11+).\n" +
                    "3. Come back and grant ScreenKeys permission."
            )
            .setPositiveButton("Open Play Store") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("market://details?id=moe.shizuku.privileged.api")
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
        KeyEditorDialog.show(this, key) { saved ->
            KeyStore.upsert(this, saved)
            refreshServiceIfRunning()
            refreshUi()
        }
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
