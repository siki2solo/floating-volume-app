package com.example.floatingvolume

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class ScreenCaptureConsentActivity : ComponentActivity() {

    private var requestedMode: String = SmartScreenshotController.MODE_RECT

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val serviceIntent = Intent(this, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_MEDIA_PROJECTION_RESULT
            putExtra(EXTRA_RESULT_CODE, result.resultCode)
            putExtra(EXTRA_CAPTURE_MODE, requestedMode)
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                putExtra(EXTRA_RESULT_DATA, result.data)
            }
        }
        try {
            ContextCompat.startForegroundService(this, serviceIntent)
        } catch (_: Exception) {
            try {
                startService(serviceIntent)
            } catch (_: Exception) {}
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedMode = intent?.getStringExtra(EXTRA_CAPTURE_MODE)
            ?: SmartScreenshotController.MODE_RECT
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm == null) {
            finish()
            return
        }
        try {
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (_: Exception) {
            finish()
        }
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_mp_result_code"
        const val EXTRA_RESULT_DATA = "extra_mp_result_data"
        const val EXTRA_CAPTURE_MODE = "extra_mp_capture_mode"
    }
}
