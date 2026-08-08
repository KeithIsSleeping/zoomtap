package com.precisionbuttons.app

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.precisionbuttons.app.service.OverlayService

/**
 * Invisible activity whose only job is to show the system MediaProjection consent dialog ("Start
 * recording?") — which can only be requested from an Activity — and hand the granted token to
 * [OverlayService] for live magnification. Finishes immediately either way.
 */
class ProjectionRequestActivity : AppCompatActivity() {

    private val launcher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            OverlayService.deliverProjection(this, result.resultCode, data)
        } else {
            OverlayService.deliverProjectionDenied(this)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only launch consent on a fresh create. If the activity is recreated (e.g. config change
        // while the system dialog is up), the original launcher is restored and re-launching would
        // stack a second "Start recording?" prompt and race/waste the single-use projection token.
        if (savedInstanceState != null) return
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm == null) {
            OverlayService.deliverProjectionDenied(this)
            finish()
            return
        }
        // Force ENTIRE-SCREEN capture on Android 14+. Otherwise the system consent dialog defaults
        // to "A single app", and single-app capture is stopped by the OS the moment that app is
        // hidden or backgrounded — which would force a fresh consent prompt every time the user
        // hides/shows the zones. Entire-screen capture persists across hide/show/background (and is
        // what a magnifier needs, since zones can point anywhere on screen).
        val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        runCatching { launcher.launch(captureIntent) }
            .onFailure { OverlayService.deliverProjectionDenied(this); finish() }
    }

    companion object {
        /** Launches the consent flow as a new task (callable from the service). */
        fun request(context: Context) {
            val i = Intent(context, ProjectionRequestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        }
    }
}
