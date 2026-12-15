package com.example.floatingvolume

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = FloatingVolumeService.openCanonicalPrefs(context)
        val autoStart = prefs.getBoolean(FloatingVolumeService.KEY_AUTO_BOOT, false)

        if (autoStart && Settings.canDrawOverlays(context)) {
            val serviceIntent = Intent(context, FloatingVolumeService::class.java)
            try {
                ContextCompat.startForegroundService(context, serviceIntent)
            } catch (e: SecurityException) {
                prefs.edit().putLong("last_boot_fgs_blocked_ms", System.currentTimeMillis()).apply()
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                    prefs.edit().putLong("last_boot_fgs_blocked_ms", System.currentTimeMillis()).apply()
                }
            }
        }
    }
}
