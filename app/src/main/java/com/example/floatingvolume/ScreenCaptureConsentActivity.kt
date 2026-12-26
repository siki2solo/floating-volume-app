package com.example.floatingvolume

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class ScreenCaptureConsentActivity : ComponentActivity() {

    private var requestedMode: String = SmartScreenshotController.MODE_RECT
    private var resultDispatched: Boolean = false

    private fun dispatchResultToService(resultCode: Int, data: Intent?) {
        if (resultDispatched) return
        resultDispatched = true
        val serviceIntent = Intent(this, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_MEDIA_PROJECTION_RESULT
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_CAPTURE_MODE, requestedMode)
            if (resultCode == Activity.RESULT_OK && data != null) {
                putExtra(EXTRA_RESULT_DATA, data)
            }
        }
        try {
            ContextCompat.startForegroundService(this, serviceIntent)
        } catch (_: Exception) {
            try {
                startService(serviceIntent)
            } catch (_: Exception) {}
        }
    }

    private fun finishSilent() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            finishAndRemoveTask()
        } else {
            finish()
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        dispatchResultToService(
            result.resultCode,
            if (result.resultCode == Activity.RESULT_OK) result.data else null
        )
        finishSilent()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.filterTouchesWhenObscured = true
        SmartScreenshotController.consentActivityOpened = true
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(SmartScreenshotController.CAPTURE_NOTIFICATION_ID)
        } catch (_: Exception) {}

        requestedMode = intent?.getStringExtra(EXTRA_CAPTURE_MODE)
            ?: SmartScreenshotController.MODE_RECT
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm == null) {
            dispatchResultToService(Activity.RESULT_CANCELED, null)
            finishSilent()
            return
        }
        try {
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mpm.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            } else {
                mpm.createScreenCaptureIntent()
            }
            projectionLauncher.launch(captureIntent)
        } catch (_: Exception) {
            dispatchResultToService(Activity.RESULT_CANCELED, null)
            finishSilent()
        }
    }

    override fun onDestroy() {
        if (!resultDispatched) {
            dispatchResultToService(Activity.RESULT_CANCELED, null)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_mp_result_code"
        const val EXTRA_RESULT_DATA = "extra_mp_result_data"
        const val EXTRA_CAPTURE_MODE = "extra_mp_capture_mode"
    }
}
