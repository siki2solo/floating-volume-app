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
    private var transportClient: DaemonTransportClient? = null
    private var timeoutRunnable: Runnable? = null

    @Volatile
    private var discoveredHost: String = LocalAdbEngine.LOOPBACK_HOST

    @Volatile
    private var discoveredPort: Int = 0

    @Volatile
    private var isKeepaliveMode: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        ensureKeepaliveChannel()
        val prefs = FloatingVolumeService.openCanonicalPrefs(this)
        val engine = LocalAdbEngine(this, prefs)
        localAdbEngine = engine
        transportClient = DaemonTransportClient(this, prefs) { localAdbEngine }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_PAIRING_SEARCH -> {
                isKeepaliveMode = false
                startPairingSearch()
            }
            ACTION_SUBMIT_PAIRING_CODE -> handleRemoteInputCode(intent)
            ACTION_CANCEL_PAIRING -> finishAndStop("Pairing cancelled")
            ACTION_START_CONNECT_DISCOVERY -> startConnectPortDiscovery()
            ACTION_START_KEEPALIVE -> startKeepaliveForeground(
                intent.getStringExtra(EXTRA_STATUS_MESSAGE).orEmpty().ifBlank { "Detached Daemon · UID 2000 active" }
            )
            ACTION_KEEPALIVE_RECONNECT -> handleKeepaliveReconnect()
            ACTION_KEEPALIVE_STOP -> handleKeepaliveStop()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelTimeout()
        localAdbEngine?.stopAllDiscovery()
        // Never kill an intentionally detached daemon on service teardown — only ACTION_KEEPALIVE_STOP kills it.
        localAdbEngine?.disconnect()
        localAdbEngine = null
        runCatching { transportClient?.detach() }
        transportClient = null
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
        val started = startForegroundSafe(NOTIFICATION_ID, initialNotif)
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

    private fun startConnectPortDiscovery() {
        isKeepaliveMode = true
        val notif = buildKeepaliveNotification("Listening for Wireless Debugging port (mDNS)…")
        val hasNotifPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (hasNotifPerm) {
            startForegroundSafe(NOTIFICATION_KEEPALIVE_ID, notif)
        }
        scheduleTimeout(CONNECT_DISCOVERY_TIMEOUT_MS, "Connect port discovery timed out.")
        localAdbEngine?.startConnectDiscovery { svc ->
            discoveredHost = LocalAdbEngine.LOOPBACK_HOST
            discoveredPort = svc.port
            val prefs = FloatingVolumeService.openCanonicalPrefs(this)
            prefs.edit()
                .putString(LocalAdbEngine.PREF_LAST_HOST, LocalAdbEngine.LOOPBACK_HOST)
                .putInt(LocalAdbEngine.PREF_LAST_PORT, svc.port)
                .apply()
            broadcastConnectPortFound(LocalAdbEngine.LOOPBACK_HOST, svc.port)
            broadcastStatus("Detected Wireless Debugging connect port ${svc.port}.", isError = false)
            if (hasNotifPerm) {
                updateKeepaliveNotification("Wireless Debugging ready on port ${svc.port}. Tap Start Daemon in Ferrite.")
            }
            cancelTimeout()
            if (localAdbEngine?.hasPairedIdentity() == true && transportClient?.isDetachedModeEnabled() == true) {
                localAdbEngine?.connectManual(LocalAdbEngine.LOOPBACK_HOST, svc.port) { connRes ->
                    if (connRes is LocalAdbEngine.ConnectResult.Connected) {
                        transportClient?.startDaemonBlocking(localAdbEngine!!)?.onSuccess { st ->
                            broadcastStatus("Detached Daemon running (PID ${st.daemonPid}).", isError = false)
                            if (hasNotifPerm) {
                                updateKeepaliveNotification("Detached Daemon · UID 2000 · PID ${st.daemonPid}")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun startKeepaliveForeground(statusText: String) {
        isKeepaliveMode = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        startForegroundSafe(NOTIFICATION_KEEPALIVE_ID, buildKeepaliveNotification(statusText))
    }

    private fun handleKeepaliveReconnect() {
        val engine = localAdbEngine ?: return
        val client = transportClient ?: return
        updateKeepaliveNotification("Probing Detached Daemon / Wireless ADB…")
        client.probeSessionOnStartup { status ->
            if (status.mode == DaemonTransportClient.TransportMode.DETACHED_DAEMON) {
                broadcastStatus("Re-attached to Detached Daemon (PID ${status.daemonPid}).", isError = false)
                updateKeepaliveNotification("Detached Daemon · UID 2000 · PID ${status.daemonPid}")
                return@probeSessionOnStartup
            }
            if (!engine.hasPairedIdentity()) {
                broadcastStatus("Pair Wireless Debugging first.", isError = true)
                updateKeepaliveNotification("Stopped — pair Wireless Debugging in Ferrite.")
                return@probeSessionOnStartup
            }
            engine.connect { res ->
                when (res) {
                    is LocalAdbEngine.ConnectResult.Connected -> {
                        if (client.isDetachedModeEnabled()) {
                            client.startDaemonBlocking(engine).onSuccess { st ->
                                broadcastStatus("Detached Daemon restarted (PID ${st.daemonPid}).", isError = false)
                                updateKeepaliveNotification("Detached Daemon · UID 2000 · PID ${st.daemonPid}")
                            }.onFailure { err ->
                                broadcastStatus("Wireless ADB connected (${err.message ?: "daemon error"}).", isError = true)
                                updateKeepaliveNotification("Wireless ADB · UID 2000 (${res.endpoint})")
                            }
                        } else {
                            broadcastStatus("Reconnected Wireless ADB (${res.endpoint}).", isError = false)
                            updateKeepaliveNotification("Wireless ADB · UID 2000 (${res.endpoint})")
                        }
                    }
                    is LocalAdbEngine.ConnectResult.Error -> {
                        broadcastStatus(res.message, isError = true)
                        updateKeepaliveNotification("Reconnect failed — open Wireless Debugging.")
                    }
                }
            }
        }
    }

    private fun handleKeepaliveStop() {
        cancelTimeout()
        localAdbEngine?.stopAllDiscovery()
        transportClient?.stopDaemonBlocking(disconnectAdb = true)
        broadcastStatus("Stopped UID 2000 daemon and disconnected Wireless ADB.", isError = false)
        stopForegroundCompat()
        stopSelf()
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

    private fun startForegroundSafe(notificationId: Int, notification: Notification): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(notificationId, notification)
            }
        }.isSuccess
    }

    private fun scheduleTimeout(delayMs: Long = PAIRING_TIMEOUT_MS, message: String = "Pairing timed out after 2 minutes.") {
        cancelTimeout()
        val r = Runnable { finishAndStop(message) }
        timeoutRunnable = r
        mainHandler.postDelayed(r, delayMs)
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

    private fun ensureKeepaliveChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                KEEPALIVE_CHANNEL_ID,
                "UID 2000 Daemon Status",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Low-noise status controls to reconnect or stop Ferrite's UID 2000 daemon"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildKeepaliveNotification(body: String): Notification {
        val reconnectIntent = Intent(this, AdbPairingService::class.java).apply {
            action = ACTION_KEEPALIVE_RECONNECT
        }
        val reconnectPending = PendingIntent.getService(
            this,
            REQ_RECONNECT,
            reconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, AdbPairingService::class.java).apply {
            action = ACTION_KEEPALIVE_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            REQ_STOP_KEEPALIVE,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, KEEPALIVE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle("Ferrite UID 2000")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Reconnect", reconnectPending)
            .addAction(0, "Stop", stopPending)
            .build()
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

    private fun updateKeepaliveNotification(body: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_KEEPALIVE_ID, buildKeepaliveNotification(body)) }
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

    private fun broadcastConnectPortFound(host: String, port: Int) {
        val intent = Intent(ACTION_CONNECT_PORT_FOUND).apply {
            setPackage(packageName)
            putExtra(EXTRA_HOST, host)
            putExtra(EXTRA_PORT, port)
        }
        runCatching { sendBroadcast(intent) }
    }

    companion object {
        const val CHANNEL_ID = "ferrite_adb_pairing"
        const val KEEPALIVE_CHANNEL_ID = "ferrite_adb_keepalive"
        const val NOTIFICATION_ID = 4650
        const val NOTIFICATION_DONE_ID = 4651
        const val NOTIFICATION_KEEPALIVE_ID = 4652
        const val KEY_REMOTE_INPUT_CODE = "adb_pairing_code"

        const val ACTION_START_PAIRING_SEARCH = "com.example.floatingvolume.action.ADB_START_PAIRING_SEARCH"
        const val ACTION_SUBMIT_PAIRING_CODE = "com.example.floatingvolume.action.ADB_SUBMIT_PAIRING_CODE"
        const val ACTION_CANCEL_PAIRING = "com.example.floatingvolume.action.ADB_CANCEL_PAIRING"
        const val ACTION_PAIRING_STATUS = "com.example.floatingvolume.action.ADB_PAIRING_STATUS"
        const val ACTION_START_CONNECT_DISCOVERY = "com.example.floatingvolume.action.ADB_START_CONNECT_DISCOVERY"
        const val ACTION_CONNECT_PORT_FOUND = "com.example.floatingvolume.action.ADB_CONNECT_PORT_FOUND"
        const val ACTION_START_KEEPALIVE = "com.example.floatingvolume.action.ADB_START_KEEPALIVE"
        const val ACTION_KEEPALIVE_RECONNECT = "com.example.floatingvolume.action.ADB_KEEPALIVE_RECONNECT"
        const val ACTION_KEEPALIVE_STOP = "com.example.floatingvolume.action.ADB_KEEPALIVE_STOP"

        const val EXTRA_HOST = "extra_host"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_STATUS_MESSAGE = "extra_status_message"
        const val EXTRA_IS_ERROR = "extra_is_error"

        private const val REQ_CANCEL = 1
        private const val REQ_REPLY = 2
        private const val REQ_RECONNECT = 3
        private const val REQ_STOP_KEEPALIVE = 4
        private const val PAIRING_TIMEOUT_MS = 120_000L
        private const val CONNECT_DISCOVERY_TIMEOUT_MS = 90_000L

        fun startPairingSearch(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START_PAIRING_SEARCH
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startConnectDiscovery(context: Context) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START_CONNECT_DISCOVERY
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { runCatching { context.startService(intent) } }
        }

        fun startKeepalive(context: Context, statusText: String) {
            val intent = Intent(context, AdbPairingService::class.java).apply {
                action = ACTION_START_KEEPALIVE
                putExtra(EXTRA_STATUS_MESSAGE, statusText)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }
    }
}
