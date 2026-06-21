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
import com.screenkeys.app.ui.KeyAdapter
import com.screenkeys.app.ui.KeyEditorDialog

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: KeyAdapter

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

        binding.permissionButton.setOnClickListener { requestOverlayPermission() }
        binding.serviceButton.setOnClickListener { toggleService() }
        binding.accessibilityButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.addButton.setOnClickListener { addKey() }
        binding.editModeButton.setOnClickListener { toggleEditMode() }

        requestNotificationPermission()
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

        val typingOn = com.screenkeys.app.service.TypingAccessibilityService.isEnabled(this)
        binding.accessibilityButton.text =
            if (typingOn) "Typing enabled \u2713 (tap to manage)"
            else "Enable typing (accessibility)"

        binding.statusText.text = when {
            !canOverlay -> "Overlay permission required."
            running -> "Overlay running \u00B7 ${keys.count { it.enabled }} key(s) \u00B7 " +
                if (typingOn) "typing on" else "typing off"
            else -> "Overlay is stopped." + if (!typingOn) " Enable typing to type into apps." else ""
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
