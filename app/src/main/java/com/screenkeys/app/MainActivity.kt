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
import com.screenkeys.app.service.KeyAccessibilityService
import com.screenkeys.app.ui.KeyAdapter
import com.screenkeys.app.ui.KeyEditorDialog

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: KeyAdapter

    private var primaryAction: () -> Unit = {}

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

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
        binding.primaryButton.setOnClickListener { primaryAction() }
        binding.addButton.setOnClickListener { addKey() }
        binding.editModeButton.setOnClickListener { toggleEditMode() }

        requestNotificationPermission()
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        val canOverlay = Settings.canDrawOverlays(this)
        val accEnabled = KeyAccessibilityService.isEnabled(this)
        val running = OverlayService.isRunning

        binding.serviceButton.text = if (running) "Stop overlay" else "Start overlay"
        binding.serviceButton.isEnabled = canOverlay
        binding.editModeButton.isEnabled = running

        val keys = KeyStore.load(this)
        adapter.submit(keys)
        binding.emptyText.visibility =
            if (keys.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE

        val allReady = accEnabled && canOverlay

        // Hide the whole setup card once everything is in place; it reappears automatically
        // whenever a step regresses (e.g. accessibility gets turned off).
        binding.setupCard.visibility =
            if (allReady) android.view.View.GONE else android.view.View.VISIBLE

        if (!allReady) {
            fun mark(done: Boolean) = if (done) "\u2705" else "\u2B1C"
            binding.setupStepsText.text = listOf(
                "${mark(accEnabled)}  1. Enable the ScreenKeys accessibility service",
                "${mark(canOverlay)}  2. Allow display over other apps"
            ).joinToString("\n")

            when {
                !accEnabled -> setPrimary("Enable ScreenKeys access") { openAccessibilitySettings() }
                !canOverlay -> setPrimary("Allow display over other apps") { requestOverlayPermission() }
            }

            binding.hintText.visibility = android.view.View.VISIBLE
            binding.hintText.text =
                "\u2139\uFE0F ScreenKeys uses the accessibility service to tap the screen for you " +
                    "and type your saved text. No setup repeats after a restart \u2014 enable it once."
        }

        binding.statusText.text = when {
            allReady && running -> "\u2705 Ready \u00B7 ${keys.count { it.enabled }} key(s) active"
            allReady -> "\u2705 Ready \u00B7 tap Start overlay to show your keys"
            else -> "\u26A0\uFE0F Setup needed \u2014 follow the steps below"
        }
    }

    private fun setPrimary(label: String, enabled: Boolean = true, action: () -> Unit) {
        binding.primaryButton.text = label
        binding.primaryButton.isEnabled = enabled
        primaryAction = action
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            Toast.makeText(this, "Open Settings > Accessibility > ScreenKeys", Toast.LENGTH_LONG).show()
        }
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
        val existing = KeyStore.load(this)
        val newKey = KeyConfig(
            label = "Key ${existing.size + 1}",
            backgroundColor = KeyConfig.nextColor(existing)
        )
        KeyEditorDialog.show(
            context = this,
            original = newKey,
            onRecordTarget = { saved ->
                KeyStore.upsert(this, saved)
                refreshServiceIfRunning()
                OverlayService.record(this, saved.id)
                refreshUi()
            },
            onSave = { saved ->
                KeyStore.upsert(this, saved)
                refreshServiceIfRunning()
                refreshUi()
            }
        )
    }

    private fun editKey(key: KeyConfig) {
        val startedForEdit = !OverlayService.isRunning && Settings.canDrawOverlays(this)
        var recording = false
        OverlayService.beginEdit(this, key)
        KeyEditorDialog.show(
            context = this,
            original = key,
            onPreview = { preview -> OverlayService.preview(preview) },
            onCancel = { OverlayService.preview(key) },
            onClose = {
                OverlayService.endEdit(key)
                if (startedForEdit && !recording) OverlayService.stop(this)
            },
            onRecordTarget = { saved ->
                recording = true
                val current = KeyStore.load(this).firstOrNull { it.id == saved.id }
                val merged = if (current != null)
                    saved.copy(x = current.x, y = current.y, width = current.width, height = current.height) else saved
                KeyStore.upsert(this, merged)
                refreshServiceIfRunning()
                OverlayService.record(this, merged.id)
                refreshUi()
            },
            onSave = { saved ->
                val current = KeyStore.load(this).firstOrNull { it.id == saved.id }
                val merged = if (current != null)
                    saved.copy(x = current.x, y = current.y, width = current.width, height = current.height) else saved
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
