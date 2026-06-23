package com.screenkeys.app

import android.content.Intent
import android.graphics.drawable.GradientDrawable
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
            fun mark(done: Boolean) = if (done) "\u2713" else "\u2022"
            binding.setupStepsText.text = listOf(
                "${mark(accEnabled)}  Accessibility service enabled",
                "${mark(canOverlay)}  Display over other apps allowed"
            ).joinToString("\n")

            when {
                !accEnabled -> setPrimary("Enable accessibility service") { openAccessibilitySettings() }
                !canOverlay -> setPrimary("Allow display over other apps") { requestOverlayPermission() }
            }

            binding.hintText.visibility = android.view.View.VISIBLE
            binding.hintText.text =
                "You only need to do this once \u2014 it won't repeat after a restart."
        }

        val activeCount = keys.count { it.enabled }
        val (dotColor, status) = when {
            allReady && running ->
                0xFF4CAF50.toInt() to if (activeCount == 1) "1 key active" else "$activeCount keys active"
            allReady -> 0xFF4CAF50.toInt() to "Ready \u2014 tap Start overlay"
            else -> 0xFFFF9800.toInt() to "Setup required"
        }
        binding.statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        binding.statusText.text = status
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
            label = KeyConfig.nextLabel(existing),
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
