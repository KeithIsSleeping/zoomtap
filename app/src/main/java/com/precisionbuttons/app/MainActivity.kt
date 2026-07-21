package com.precisionbuttons.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.precisionbuttons.app.data.KeyStore
import com.precisionbuttons.app.databinding.ActivityMainBinding
import com.precisionbuttons.app.model.Profile
import com.precisionbuttons.app.service.KeyAccessibilityService
import com.precisionbuttons.app.service.OverlayService
import com.precisionbuttons.app.ui.ProfileAdapter
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability

/**
 * Profile manager: the app's home is a list of saved key presets ("profiles"). Tap one to make it
 * active (the overlay always renders the active profile). Per-button editing happens on the overlay
 * itself; from here you activate, edit, rename, duplicate or delete whole profiles.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: ProfileAdapter

    private var primaryAction: () -> Unit = {}

    private lateinit var appUpdateManager: AppUpdateManager
    private var pendingUpdateInfo: AppUpdateInfo? = null
    private var updateDownloaded = false

    // Result of the Play update consent dialog; if the user backs out we keep the card for retry.
    private val updateLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) {
            Toast.makeText(this, "Update not started", Toast.LENGTH_SHORT).show()
        }
    }

    // Flexible updates download in the background; swap the card to a "Restart" prompt when ready.
    private val installListener = InstallStateUpdatedListener { state ->
        when (state.installStatus()) {
            InstallStatus.DOWNLOADED -> {
                updateDownloaded = true
                showUpdateDownloadedUi()
            }
            InstallStatus.INSTALLED -> hideUpdateUi()
            else -> {}
        }
    }

    // Android 13+ requires the POST_NOTIFICATIONS runtime permission before the foreground-service
    // notification (with its Stop/Edit/Hide controls) will show in the shade. Without it the service
    // still runs — so the screen-capture indicator appears — but pulling down reveals nothing.
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // If granted while the overlay is already up, re-post so the notification appears now.
        if (granted && OverlayService.isRunning) OverlayService.refresh(this)
        if (!granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            // Permanently denied: point the user at the one toggle that re-enables the controls.
            Toast.makeText(
                this,
                "Enable notifications for Precision Buttons to see the overlay controls",
                Toast.LENGTH_LONG
            ).show()
        }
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

        adapter = ProfileAdapter(
            activeIdProvider = { KeyStore.activeProfileId(this) },
            onActivate = { activateProfile(it) },
            onMenu = { profile, anchor -> showProfileMenu(profile, anchor) }
        )
        binding.profileList.layoutManager = LinearLayoutManager(this)
        binding.profileList.adapter = adapter

        binding.serviceButton.setOnClickListener { toggleService() }
        binding.primaryButton.setOnClickListener { primaryAction() }
        binding.newProfileButton.setOnClickListener { newProfile() }
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        appUpdateManager = AppUpdateManagerFactory.create(this)
        appUpdateManager.registerListener(installListener)
        binding.updateButton.setOnClickListener { onUpdateButtonClicked() }
    }

    override fun onDestroy() {
        appUpdateManager.unregisterListener(installListener)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        checkForUpdate()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The overlay can create/switch profiles while this screen is still visible beneath it;
        // regaining window focus (e.g. after the overlay dialog closes) is our cue to re-read them.
        if (hasFocus) refreshUi()
    }

    // --- In-app updates -------------------------------------------------------

    /**
     * Asks Play whether a newer version is available (or already downloaded) and surfaces the
     * in-app update card accordingly. Uses a flexible update so the download runs in the background
     * and the user chooses when to restart to install. Only works for builds installed from Play.
     */
    private fun checkForUpdate() {
        if (!::appUpdateManager.isInitialized) return
        appUpdateManager.appUpdateInfo
            .addOnSuccessListener { info ->
                when {
                    // A download that finished earlier (e.g. before the app was backgrounded).
                    info.installStatus() == InstallStatus.DOWNLOADED -> {
                        updateDownloaded = true
                        showUpdateDownloadedUi()
                    }
                    info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                        info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) -> {
                        pendingUpdateInfo = info
                        updateDownloaded = false
                        showUpdateAvailableUi()
                    }
                    else -> hideUpdateUi()
                }
            }
            .addOnFailureListener { hideUpdateUi() }
    }

    private fun onUpdateButtonClicked() {
        if (updateDownloaded) {
            // Second tap: install the already-downloaded update (this restarts the app).
            appUpdateManager.completeUpdate()
            return
        }
        val info = pendingUpdateInfo ?: return
        runCatching {
            appUpdateManager.startUpdateFlowForResult(
                info,
                updateLauncher,
                AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build()
            )
        }.onFailure {
            Toast.makeText(this, "Couldn't start the update", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showUpdateAvailableUi() {
        binding.updateTitle.text = "Update available"
        binding.updateSubtitle.text = "A new version of Precision Buttons is ready"
        binding.updateButton.text = "Update"
        binding.updateCard.visibility = View.VISIBLE
    }

    private fun showUpdateDownloadedUi() {
        binding.updateTitle.text = "Update ready"
        binding.updateSubtitle.text = "Restart to finish installing"
        binding.updateButton.text = "Restart"
        binding.updateCard.visibility = View.VISIBLE
    }

    private fun hideUpdateUi() {
        binding.updateCard.visibility = View.GONE
    }

    private fun refreshUi() {
        val canOverlay = Settings.canDrawOverlays(this)
        val accEnabled = KeyAccessibilityService.isEnabled(this)
        val running = OverlayService.isRunning

        // Both permissions are required for taps to actually fire, so don't let the user start
        // the overlay (and hit silent tap failures) until accessibility is also enabled.
        val serviceEnabled = canOverlay && accEnabled
        binding.serviceButton.isEnabled = serviceEnabled
        styleServiceButton(running, serviceEnabled)

        adapter.submit(KeyStore.loadProfiles(this))

        val allReady = accEnabled && canOverlay

        binding.setupCard.visibility = if (allReady) View.GONE else View.VISIBLE

        if (!allReady) {
            binding.setupStepsText.text = buildSetupChecklist(accEnabled, canOverlay)

            when {
                !accEnabled -> setPrimary("Enable accessibility service") { showAccessibilityDisclosure() }
                !canOverlay -> setPrimary("Allow display over other apps") { requestOverlayPermission() }
            }

            binding.hintText.visibility = View.VISIBLE
            binding.hintText.text =
                "You only need to do this once \u2014 it won't repeat after a restart."
        }

        val active = KeyStore.activeProfile(this)
        val count = active.keys.size
        val noun = if (count == 1) "button" else "buttons"
        val cyan = 0xFF00E5FF.toInt()
        val green = 0xFF4CAF50.toInt()
        val amber = 0xFFFFB300.toInt()
        val (accent, status) = when {
            allReady && running -> green to "${active.name} active \u2014 $count $noun"
            allReady -> cyan to "Ready \u2014 tap Start overlay"
            else -> amber to "Setup required"
        }
        binding.statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accent)
        }
        binding.statusText.setTextColor(accent)
        binding.statusText.text = status
        // Tinted pill behind the status chip (12% of the accent over the surface).
        binding.statusChip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 100f
            setColor((accent and 0x00FFFFFF) or 0x22000000)
        }
    }

    /**
     * Renders the two setup requirements as a clear checklist: a green check for done, a hollow
     * amber circle for still-to-do, so the state is never mistaken for a status claim.
     */
    private fun buildSetupChecklist(accEnabled: Boolean, canOverlay: Boolean): CharSequence {
        val done = 0xFF4CAF50.toInt()
        val todo = 0xFFFFB300.toInt()
        val sb = SpannableStringBuilder()

        fun row(complete: Boolean, label: String, last: Boolean) {
            val start = sb.length
            val glyph = if (complete) "\u2713" else "\u25CB"
            val state = if (complete) "Done" else "Needed"
            sb.append("$glyph  $label \u2014 $state")
            val color = if (complete) done else todo
            sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(android.graphics.Typeface.BOLD), start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (!last) sb.append("\n")
        }

        row(accEnabled, "Accessibility service", last = false)
        row(canOverlay, "Display over other apps", last = true)
        return sb
    }

    /** Start = cyan (calm/ready), Stop = magenta (active/attention). Dimmed grey when disabled. */
    private fun styleServiceButton(running: Boolean, enabled: Boolean) {
        val btn = binding.serviceButton
        when {
            !enabled -> {
                // Setup incomplete: read as clearly non-actionable so it isn't tapped in vain.
                btn.text = "Start overlay"
                btn.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF2C2C3D.toInt())
                btn.setTextColor(0xFF6C6C7A.toInt())
                btn.setIconResource(R.drawable.ic_target)
                btn.iconTint = android.content.res.ColorStateList.valueOf(0xFF6C6C7A.toInt())
            }
            running -> {
                btn.text = "Stop overlay"
                btn.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFFFF2266.toInt())
                btn.setTextColor(0xFFFFFFFF.toInt())
                btn.setIconResource(R.drawable.ic_stop)
                btn.iconTint = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            }
            else -> {
                btn.text = "Start overlay"
                btn.backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF00E5FF.toInt())
                btn.setTextColor(0xFF001F26.toInt())
                btn.setIconResource(R.drawable.ic_target)
                btn.iconTint = android.content.res.ColorStateList.valueOf(0xFF001F26.toInt())
            }
        }
    }

    private fun setPrimary(label: String, enabled: Boolean = true, action: () -> Unit) {
        binding.primaryButton.text = label
        binding.primaryButton.isEnabled = enabled
        primaryAction = action
    }

    // --- Profile actions ------------------------------------------------------

    private fun activateProfile(profile: Profile) {
        KeyStore.setActiveProfile(this, profile.id)
        refreshServiceIfRunning()
        refreshUi()
        Toast.makeText(this, "\u201C${profile.name}\u201D activated", Toast.LENGTH_SHORT).show()
    }

    private fun editButtons(profile: Profile) {
        KeyStore.setActiveProfile(this, profile.id)
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        OverlayService.enterEdit(this)
        Toast.makeText(
            this,
            "Editing \u201C${profile.name}\u201D \u2014 drag to move, long-press a button for options",
            Toast.LENGTH_LONG
        ).show()
        moveTaskToBack(true)
    }

    private fun showProfileMenu(profile: Profile, anchor: View) {
        val canDelete = KeyStore.loadProfiles(this).size > 1
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "Edit buttons")
            menu.add(0, 2, 1, "Rename")
            menu.add(0, 3, 2, "Duplicate")
            menu.add(0, 4, 3, "Delete").isEnabled = canDelete
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> editButtons(profile)
                    2 -> renameProfile(profile)
                    3 -> duplicateProfile(profile)
                    4 -> confirmDeleteProfile(profile)
                }
                true
            }
            show()
        }
    }

    private fun newProfile() {
        val suggested = Profile.nextName(KeyStore.loadProfiles(this))
        promptName("New profile", suggested) { name ->
            val profile = KeyStore.createProfile(this, name.ifBlank { suggested })
            refreshServiceIfRunning()
            refreshUi()
            Toast.makeText(this, "\u201C${profile.name}\u201D created & activated", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renameProfile(profile: Profile) {
        promptName("Rename profile", profile.name) { name ->
            if (name.isNotBlank()) {
                KeyStore.renameProfile(this, profile.id, name)
                refreshUi()
            }
        }
    }

    private fun duplicateProfile(profile: Profile) {
        KeyStore.duplicateProfile(this, profile.id)
        refreshUi()
        Toast.makeText(this, "Duplicated \u201C${profile.name}\u201D", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDeleteProfile(profile: Profile) {
        AlertDialog.Builder(this)
            .setTitle("Delete profile")
            .setMessage("Delete \u201C${profile.name}\u201D and its ${profile.keys.size} button(s)?")
            .setPositiveButton("Delete") { _, _ ->
                KeyStore.deleteProfile(this, profile.id)
                refreshServiceIfRunning()
                refreshUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptName(title: String, initial: String, onConfirm: (String) -> Unit) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            setText(initial)
            setSelection(text.length)
            setSingleLine()
        }
        val container = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(container)
            .setPositiveButton("OK") { _, _ -> onConfirm(input.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- Permissions / service ------------------------------------------------

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            Toast.makeText(this, "Open Settings > Accessibility > Precision Buttons", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Prominent disclosure required by Google Play before an AccessibilityService can be enabled:
     * explain in-app what the service does and require an affirmative tap before sending the user
     * to system Accessibility settings.
     */
    private fun showAccessibilityDisclosure() {
        AlertDialog.Builder(this)
            .setTitle(R.string.accessibility_disclosure_title)
            .setMessage(R.string.accessibility_disclosure_message)
            .setPositiveButton(R.string.action_allow) { _, _ -> openAccessibilitySettings() }
            .setNegativeButton(R.string.action_no_thanks, null)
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
            ensureNotificationPermission()
            OverlayService.start(this)
        }
        binding.serviceButton.postDelayed({ refreshUi() }, 300)
    }

    /**
     * Requests POST_NOTIFICATIONS (Android 13+) if not already granted, so the overlay's
     * foreground-service notification and its Stop/Edit/Hide controls are visible in the shade.
     * The overlay runs regardless of the outcome; this only affects whether the controls appear.
     */
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun refreshServiceIfRunning() {
        if (OverlayService.isRunning) OverlayService.refresh(this)
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(
                this,
                "Open Settings > Apps > Precision Buttons > Display over other apps",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
