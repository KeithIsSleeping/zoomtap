package com.precisionbuttons.app

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.precisionbuttons.app.data.KeyStore
import com.precisionbuttons.app.databinding.ActivitySettingsBinding

/**
 * In-app settings. Each option is persisted immediately via [KeyStore] so the running overlay picks
 * it up on its next use (e.g. haptics is read per tap). Add new options as further rows in
 * activity_settings.xml and wire them here.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.settingsRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.settingsToolbar.setNavigationOnClickListener { finish() }

        binding.hapticsSwitch.isChecked = KeyStore.isHapticsEnabled(this)
        binding.hapticsSwitch.setOnCheckedChangeListener { _, checked ->
            KeyStore.setHapticsEnabled(this, checked)
        }

        binding.longPressEditSwitch.isChecked = KeyStore.isLongPressEditEnabled(this)
        binding.longPressEditSwitch.setOnCheckedChangeListener { _, checked ->
            KeyStore.setLongPressEditEnabled(this, checked)
        }

        binding.hideOnHomeSwitch.isChecked = KeyStore.isHideOnHomeEnabled(this)
        binding.hideOnHomeSwitch.setOnCheckedChangeListener { _, checked ->
            KeyStore.setHideOnHomeEnabled(this, checked)
        }

        binding.magnifyModeSwitch.isChecked = KeyStore.isMagnifyModeEnabled(this)
        binding.magnifyModeSwitch.setOnCheckedChangeListener { _, checked ->
            KeyStore.setMagnifyModeEnabled(this, checked)
            // Re-render the running overlay so zones switch between magnifier and plain button.
            if (com.precisionbuttons.app.service.OverlayService.isRunning) {
                com.precisionbuttons.app.service.OverlayService.refresh(this)
            }
        }
    }
}
