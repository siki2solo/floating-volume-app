package com.example.floatingvolume

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class FloatingAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    companion object {
        @Volatile
        var instance: FloatingAccessibilityService? = null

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
