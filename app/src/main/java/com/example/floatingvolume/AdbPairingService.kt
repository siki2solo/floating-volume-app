package com.example.floatingvolume

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat

/**
 * Foreground notification service for entering Android's 6-digit Wireless Debugging pairing code
 * directly via RemoteInput while Android's Pair dialog stays visible on screen.
 *
 * Security & API 34–36 invariants:
 * - android:exported="false" and foregroundServiceType="specialUse"
 * - Explicit Intent targeting AdbPairingService + PendingIntent.FLAG_MUTABLE for RemoteInput
 * - Graceful no-crash fallback if POST_NOTIFICATIONS is denied on API 33+
 * - Automatically stops foreground on success, error, cancel, or 2-minute timeout
 */
class AdbPairingService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var localAdbEngine: LocalAdbEngine? = null
    private var timeoutRunnable: Runnable? = null

    @Volatile
    private var discoveredHost: String = LocalAdbEngine.LOOPBACK_HOST

    @Volatile
    private var discoveredPort: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val prefs = FloatingVolumeService.openCanonicalPrefs(this)
        localAdbEngine = LocalAdbEngine(this, prefs)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_PAIRING_SEARCH -> startPairingSearch()
            ACTION_SUBMIT_PAIRING_CODE -> handleRemoteInputCode(intent)
            ACTION_CANCEL_PAIRING -> finishAndStop("Pairing cancelled")
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelTimeout()
        localAdbEngine?.stopAllDiscovery()
        localAdbEngine?.disconnect()
        localAdbEngine = null
        super.onDestroy()
    }

    private fun startPairingSearch() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            broadcastStatus("Notification permission needed for pairing bar — use Manual Pair in app.", isError = true)
            stopSelf()
            return
        }

        val initialNotif = buildStatusNotification("Searching for Wireless Debugging pairing code…", allowInput = false)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, initialNotif)
            }
        }.isSuccess
        if (!started) {
            broadcastStatus("Could not start pairing notification — use Manual Pair in app.", isError = true)
            stopSelf()
            return
        }

        scheduleTimeout()
        localAdbEngine?.startPairingDiscovery { svc ->
            discoveredHost = LocalAdbEngine.LOOPBACK_HOST
            discoveredPort = svc.port
            updateNotification(
                buildStatusNotification(
                    "Pairing service found on port ${svc.port}. Enter the 6-digit code.",
                    allowInput = true
                )
            )
            broadcastStatus("Pairing service found on port ${svc.port}.", isError = false)
        }
    }

    private fun handleRemoteInputCode(intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_REMOTE_INPUT_CODE)
            ?.toString()
            ?.trim()
            .orEmpty()

        val targetPort = if (discoveredPort in 1..65535) discoveredPort else intent.getIntExtra(EXTRA_PORT, 0)
        val targetHost = intent.getStringExtra(EXTRA_HOST)?.takeIf { it.isNotBlank() } ?: discoveredHost

        if (!code.matches(Regex("^\\d{6}$"))) {
            updateNotification(buildStatusNotification("Code must be exactly 6 digits. Try again.", allowInput = true))
            return
        }
        if (targetPort !in 1..65535) {
            updateNotification(buildStatusNotification("Waiting for pairing port… keep Pair dialog open.", allowInput = true))
            return
        }

        cancelTimeout()
        updateNotification(buildStatusNotification("Verifying pairing code…", allowInput = false))
        localAdbEngine?.pairManual(targetHost, targetPort, code) { result ->
            mainHandler.post {
                when (result) {
                    is LocalAdbEngine.PairingResult.Success -> {
                        postCompletionNotification("Paired with Wireless Debugging (${result.keyFingerprint}).")
                        broadcastStatus("Paired successfully (${result.endpoint}).", isError = false)
                        stopForegroundCompat()
                        stopSelf()
                    }
                    is LocalAdbEngine.PairingResult.Error -> {
                        broadcastStatus(result.message, isError = true)
                        updateNotification(buildStatusNotification(result.message, allowInput = true))
                        scheduleTimeout()
                    }
                }
            }
        }
    }

    private fun scheduleTimeout() {
        cancelTimeout()
        val r = Runnable { finishAndStop("Pairing timed out after 2 minutes.") }
        timeoutRunnable = r
        mainHandler.postDelayed(r, PAIRING_TIMEOUT_MS)
    }

    private fun cancelTimeout() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    private fun finishAndStop(message: String) {
        cancelTimeout()
        localAdbEngine?.stopAllDiscovery()
        broadcastStatus(message, isError = false)
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Wireless Debugging Pairing",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Enter Android's 6-digit Wireless Debugging pairing code without leaving Settings"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildStatusNotification(body: String, allowInput: Boolean): Notification {
        val cancelIntent = Intent(this, AdbPairingService::class.java).apply { action = ACTION_CANCEL_PAIRING }
        val cancelPending = PendingIntent.getService(
            this,
            REQ_CANCEL,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("Ferrite Wireless Pairing")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "Cancel", cancelPending)

        if (allowInput) {
            val remoteInput = RemoteInput.Builder(KEY_REMOTE_INPUT_CODE)
                .setLabel("6-digit pairing code")
                .build()
            val replyIntent = Intent(this, AdbPairingService::class.java).apply {
                action = ACTION_SUBMIT_PAIRING_CODE
                putExtra(EXTRA_HOST, discoveredHost)
                putExtra(EXTRA_PORT, discoveredPort)
            }
            val replyFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val replyPending = PendingIntent.getService(this, REQ_REPLY, replyIntent, replyFlags)
            val replyAction = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                "Enter Code",
                replyPending
            ).addRemoteInput(remoteInput).build()
            builder.addAction(replyAction)
        }
        return builder.build()
    }

    private fun updateNotification(notification: Notification) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }

    private fun postCompletionNotification(body: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Ferrite Wireless Pairing")
            .setContentText(body)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching { nm.notify(NOTIFICATION_DONE_ID, notif) }
    }

    private fun broadcastStatus(message: String, isError: Boolean) {
        val intent = Intent(ACTION_PAIRING_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS_MESSAGE, message)
            putExtra(EXTRA_IS_ERROR, isError)
        }
        runCatching { sendBroadcast(intent) }
    }

    companion object {
        const val CHANNEL_ID = "ferrite_adb_pairing"
        const val NOTIFICATION_ID = 4650
        const val NOTIFICATION_DONE_ID = 4651
        const val KEY_REMOTE_INPUT_CODE = "adb_pairing_code"

        const val ACTION_START_PAIRING_SEARCH = "com.example.floatingvolume.action.ADB_START_PAIRING_SEARCH"
        const val ACTION_SUBMIT_PAIRING_CODE = "com.example.floatingvolume.action.ADB_SUBMIT_PAIRING_CODE"
        const val ACTION_CANCEL_PAIRING = "com.example.floatingvolume.action.ADB_CANCEL_PAIRING"
        const val ACTION_PAIRING_STATUS = "com.example.floatingvolume.action.ADB_PAIRING_STATUS"

        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_STATUS_MESSAGE = "extra_status_message"
        const val EXTRA_IS_ERROR = "extra_is_error"

        private const val REQ_CANCEL = 1
        private const val REQ_REPLY = 2
        private const val PAIRING_TIMEOUT_MS = 120_000L

        fun startPairingSearch(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START_PAIRING_SEARCH
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
