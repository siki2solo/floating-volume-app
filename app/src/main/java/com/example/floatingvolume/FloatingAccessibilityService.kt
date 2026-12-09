package com.example.floatingvolume

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent

class FloatingAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        lastConnectedAtMs = System.currentTimeMillis()
        lastErrorCode = 0
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: FloatingAccessibilityService? = null

        @Volatile
        var lastConnectedAtMs: Long = 0L

        @Volatile
        var lastErrorCode: Int = 0

        fun isConnected(): Boolean = instance != null

        fun captureScreenBitmap(onResult: (Bitmap?) -> Unit): Boolean {
            return captureScreenBitmapWithStatus { bmp, _ -> onResult(bmp) }
        }

        fun captureScreenBitmapWithStatus(onResult: (Bitmap?, Int) -> Unit): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            val svc = instance ?: return false
            return try {
                svc.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    svc.mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBmp = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                val softBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                                hwBmp?.recycle()
                                screenshot.hardwareBuffer.close()
                                if (softBmp != null) {
                                    lastErrorCode = 0
                                    onResult(softBmp, 0)
                                } else {
                                    lastErrorCode = -1
                                    onResult(null, -1)
                                }
                            } catch (_: Exception) {
                                try {
                                    screenshot.hardwareBuffer.close()
                                } catch (_: Exception) {}
                                lastErrorCode = -1
                                onResult(null, -1)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            lastErrorCode = errorCode
                            onResult(null, errorCode)
                        }
                    }
                )
                true
            } catch (_: Exception) {
                lastErrorCode = -1
                false
            }
        }

        @Suppress("DEPRECATION")
        fun performNavAction(context: Context, actionId: String): Boolean {
            val svc = instance ?: return false
            val globalAction = when (actionId) {
                FloatingVolumeService.ACTION_ID_BACK -> GLOBAL_ACTION_BACK
                FloatingVolumeService.ACTION_ID_HOME -> GLOBAL_ACTION_HOME
                FloatingVolumeService.ACTION_ID_RECENTS -> GLOBAL_ACTION_RECENTS
                FloatingVolumeService.ACTION_ID_SPLIT_SCREEN -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
                FloatingVolumeService.ACTION_ID_LOCK_SCREEN -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        GLOBAL_ACTION_LOCK_SCREEN
                    } else {
                        return false
                    }
                }
                FloatingVolumeService.ACTION_ID_SCREENSHOT -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        GLOBAL_ACTION_TAKE_SCREENSHOT
                    } else {
                        return false
                    }
                }
                else -> return false
            }
            return try {
                svc.performGlobalAction(globalAction)
            } catch (_: Exception) {
                false
            }
        }
    }
}
