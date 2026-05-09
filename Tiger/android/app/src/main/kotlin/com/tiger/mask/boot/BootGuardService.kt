package com.tiger.mask.boot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import com.tiger.mask.config.MmkvConfigStore
import com.tiger.mask.crash.CrashReporter
import com.tiger.mask.oaid.OAIDService
import com.tiger.mask.root.TigerdClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * BootGuardService — Foreground service with watchdog for Tiger 2.0 boot persistence.
 *
 * Runs in the `:boot` process. Responsible for:
 * 1. Launching tigerd root daemon via app_process on boot
 * 2. Starting and binding to OAIDService
 * 3. Running a watchdog thread (5-second interval) that monitors:
 *    - tigerd health via socket ping
 *    - OAID service binding status
 * 4. Maintaining a persistent notification showing daemon status and active Profile name
 * 5. Responding to boot, connectivity, power, and package-replaced broadcasts
 *
 * Notification channel: "tiger_daemon_status"
 * Foreground service type: dataSync (Android 14+ compliance)
 *
 * Requirements: 5.1, 5.2, 5.3, 5.4, 5.5, 5.6, 5.7
 */
class BootGuardService : Service() {

    companion object {
        private const val TAG = "Tiger.BootGuard"

        /** Notification channel ID for daemon status */
        const val CHANNEL_ID = "tiger_daemon_status"

        /** Foreground notification ID */
        const val NOTIFICATION_ID = 1001

        /** Watchdog health check interval: 5 seconds (Requirement 5.4) */
        private const val WATCHDOG_INTERVAL_MS = 5_000L

        /** Extra key for the triggering broadcast action */
        const val EXTRA_TRIGGER_ACTION = "trigger_action"

        /**
         * tigerd launch command via app_process with root.
         * Uses su -c to execute app_process in the system bin directory,
         * loading the Tiger daemon main class from the APK's classpath.
         */
        private const val TIGERD_LAUNCH_CMD =
            "su -c app_process /system/bin com.tiger.mask.daemon.TigerdMain"

        /** Backoff parameters for repeated kills (Requirement 5.8) */
        private const val BACKOFF_WINDOW_MS = 60_000L       // 60-second sliding window
        private const val BACKOFF_THRESHOLD = 3             // kills before backoff activates
        private const val BACKOFF_INITIAL_MS = 10_000L      // 10 seconds initial delay
        private const val BACKOFF_MAX_MS = 300_000L         // 5 minutes maximum delay
    }

    // ========================================================================
    // State
    // ========================================================================

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tigerdClient = TigerdClient()

    private lateinit var watchdogThread: HandlerThread
    private lateinit var watchdogHandler: Handler
    private lateinit var notificationManager: NotificationManager

    /** Current daemon status for notification display */
    @Volatile
    private var daemonStatus: DaemonStatus = DaemonStatus.INITIALIZING

    /** Whether OAID service is currently bound */
    @Volatile
    private var oaidBound = false

    /** Kill tracking for exponential backoff */
    @Volatile
    private var killCount = 0

    @Volatile
    private var lastKillTime = 0L

    @Volatile
    private var currentBackoffDelay = BACKOFF_INITIAL_MS

    /** Whether the service is actively running */
    @Volatile
    private var isRunning = false

    /** OAID service connection for binding health check */
    private val oaidConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.d(TAG, "OAID service connected")
            oaidBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "OAID service disconnected")
            oaidBound = false
        }
    }

    // ========================================================================
    // Service Lifecycle
    // ========================================================================

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "BootGuardService created (PID: ${android.os.Process.myPid()})")

        // Initialize Crash Reporter early so all subsequent crashes are captured
        // This sets up Bugly SDK with native crash monitoring (libtiger_core.so)
        // and installs the TigerUncaughtExceptionHandler for Xposed hook exceptions
        CrashReporter.initialize(this, isDebug = false)

        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()

        // Initialize watchdog thread
        watchdogThread = HandlerThread("TigerWatchdog").apply { start() }
        watchdogHandler = Handler(watchdogThread.looper)

        isRunning = true
    }

    /**
     * Handle incoming intents from BootReceiver or system broadcasts.
     *
     * On boot events: launch tigerd, start OAID service, start watchdog.
     * On connectivity/power/package-replaced: ensure services are running.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Promote to foreground immediately to avoid ANR on Android 12+
        startForegroundWithNotification()

        val triggerAction = intent?.getStringExtra(EXTRA_TRIGGER_ACTION) ?: "UNKNOWN"
        Log.i(TAG, "onStartCommand trigger: $triggerAction")

        when (triggerAction) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                // Full boot sequence: launch everything
                serviceScope.launch {
                    launchTigerd()
                    startOaidService()
                    startWatchdog()
                }
            }

            @Suppress("DEPRECATION")
            "android.net.conn.CONNECTIVITY_CHANGE",
            Intent.ACTION_POWER_CONNECTED,
            Intent.ACTION_POWER_DISCONNECTED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Additional triggers: ensure services are running
                serviceScope.launch {
                    ensureServicesRunning()
                }
            }

            else -> {
                // Unknown or first start — treat as boot
                serviceScope.launch {
                    launchTigerd()
                    startOaidService()
                    startWatchdog()
                }
            }
        }

        // START_STICKY: system will restart service if killed
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "BootGuardService destroyed")
        isRunning = false
        watchdogHandler.removeCallbacksAndMessages(null)
        watchdogThread.quitSafely()
        serviceScope.cancel()
        tigerdClient.close()

        // Unbind OAID service
        try {
            if (oaidBound) {
                unbindService(oaidConnection)
                oaidBound = false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error unbinding OAID service", e)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Service continues running because android:stopWithTask="false"
        Log.i(TAG, "Task removed — BootGuardService persists in :boot process")
    }

    // ========================================================================
    // tigerd Management
    // ========================================================================

    /**
     * Launch tigerd daemon via app_process with root privileges.
     *
     * Executes: su -c app_process /system/bin com.tiger.mask.daemon.TigerdMain
     *
     * The daemon runs as a separate process with root, communicating via
     * Unix domain socket. This method does not block waiting for the daemon
     * to fully initialize — the watchdog will verify health on the next cycle.
     */
    private fun launchTigerd() {
        Log.i(TAG, "Launching tigerd...")
        daemonStatus = DaemonStatus.STARTING
        updateNotification()

        try {
            val process = Runtime.getRuntime().exec(
                arrayOf("sh", "-c", "$TIGERD_LAUNCH_CMD &")
            )
            // Don't wait — tigerd is a long-running daemon
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
            Log.i(TAG, "tigerd launch command issued")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch tigerd", e)
            daemonStatus = DaemonStatus.STOPPED
            updateNotification()
        }
    }

    /**
     * Start and bind to the OAIDService.
     *
     * The OAID service runs in the same :boot process and provides spoofed
     * OAID values to target apps via AIDL binders. Starting it explicitly
     * ensures it's alive before any target app attempts to bind.
     */
    private fun startOaidService() {
        Log.i(TAG, "Starting OAID service...")
        try {
            val oaidIntent = Intent(this, OAIDService::class.java)

            // Start the service explicitly
            startService(oaidIntent)

            // Bind to monitor its lifecycle
            bindService(oaidIntent, oaidConnection, Context.BIND_AUTO_CREATE)
            Log.i(TAG, "OAID service start and bind requested")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start OAID service", e)
        }
    }

    /**
     * Ensure both tigerd and OAID service are running.
     * Called on connectivity/power/package-replaced events as additional restart triggers.
     */
    private fun ensureServicesRunning() {
        // Check tigerd
        if (!tigerdClient.isAlive()) {
            Log.w(TAG, "tigerd not alive on trigger event, restarting...")
            launchTigerd()
        }

        // Check OAID service binding
        if (!oaidBound) {
            Log.w(TAG, "OAID service not bound on trigger event, rebinding...")
            startOaidService()
        }

        // Ensure watchdog is running
        startWatchdog()
    }

    // ========================================================================
    // Watchdog Thread (5-second interval)
    // ========================================================================

    /**
     * Start the watchdog thread that monitors tigerd and OAID service health.
     *
     * Runs every 5 seconds (Requirement 5.4):
     * - Pings tigerd via socket to verify it's responsive
     * - Checks OAID service binding status
     * - Updates the persistent notification with current status
     * - Applies exponential backoff if repeated kills are detected
     */
    private fun startWatchdog() {
        // Remove any existing callbacks to avoid duplicates
        watchdogHandler.removeCallbacksAndMessages(null)

        watchdogHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!isRunning) return

                performHealthCheck()

                // Schedule next check
                watchdogHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }, WATCHDOG_INTERVAL_MS)

        Log.i(TAG, "Watchdog started (interval: ${WATCHDOG_INTERVAL_MS}ms)")
    }

    /**
     * Perform a single health check cycle.
     * Checks tigerd via socket ping and OAID service via binding status.
     */
    private fun performHealthCheck() {
        // --- Check tigerd health via socket ping ---
        val tigerdAlive = tigerdClient.isAlive()

        if (tigerdAlive) {
            // Healthy — reset backoff state
            if (daemonStatus != DaemonStatus.RUNNING) {
                daemonStatus = DaemonStatus.RUNNING
                resetBackoff()
                updateNotification()
            }
        } else {
            // tigerd is dead — attempt restart with backoff logic
            handleTigerdDeath()
        }

        // --- Check OAID service binding ---
        if (!oaidBound) {
            Log.w(TAG, "OAID service not bound, attempting rebind...")
            startOaidService()
        }
    }

    /**
     * Handle tigerd death detection.
     * Tracks kill count within a 60-second window and applies exponential backoff
     * if kills exceed the threshold (Requirement 5.8).
     */
    private fun handleTigerdDeath() {
        val now = System.currentTimeMillis()

        // Track kills within the sliding window
        if (now - lastKillTime < BACKOFF_WINDOW_MS) {
            killCount++
        } else {
            killCount = 1
        }
        lastKillTime = now

        if (killCount > BACKOFF_THRESHOLD) {
            // Exponential backoff: delay restart
            daemonStatus = DaemonStatus.RESTARTING
            updateNotification()

            Log.w(TAG, "tigerd killed $killCount times in 60s, backing off ${currentBackoffDelay}ms")
            watchdogHandler.postDelayed({
                launchTigerd()
            }, currentBackoffDelay)

            // Grow backoff exponentially, capped at max
            currentBackoffDelay = (currentBackoffDelay * 2).coerceAtMost(BACKOFF_MAX_MS)
        } else {
            // Normal restart — immediate
            daemonStatus = DaemonStatus.RESTARTING
            updateNotification()
            launchTigerd()
        }
    }

    /**
     * Reset backoff state after a successful health check.
     */
    private fun resetBackoff() {
        killCount = 0
        currentBackoffDelay = BACKOFF_INITIAL_MS
    }

    // ========================================================================
    // Foreground Notification
    // ========================================================================

    /**
     * Create the notification channel "tiger_daemon_status".
     * Low importance to avoid sound/vibration but remain persistent.
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Tiger Daemon Status",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent notification showing Tiger daemon and OAID service status"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    /**
     * Start as foreground service with the current status notification.
     * Uses dataSync foreground service type on Android 14+ (Requirement 10.5).
     */
    private fun startForegroundWithNotification() {
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * Update the persistent notification with current daemon status and profile name.
     */
    private fun updateNotification() {
        try {
            val notification = buildNotification()
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update notification", e)
        }
    }

    /**
     * Build the persistent notification showing:
     * - Daemon status (running/stopped/restarting/initializing)
     * - Active Profile name from MmkvConfigStore
     */
    private fun buildNotification(): Notification {
        val profileName = getActiveProfileName()
        val statusText = buildStatusText(profileName)

        // PendingIntent to open the main Tiger app
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = if (launchIntent != null) {
            PendingIntent.getActivity(
                this, 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("Tiger Device Spoofer")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .setShowWhen(false)
            .apply { if (pendingIntent != null) setContentIntent(pendingIntent) }
            .build()
    }

    /**
     * Build the notification status text from daemon status and profile name.
     */
    private fun buildStatusText(profileName: String?): String {
        val statusLabel = when (daemonStatus) {
            DaemonStatus.INITIALIZING -> "Initializing"
            DaemonStatus.STARTING -> "Starting"
            DaemonStatus.RUNNING -> "Running"
            DaemonStatus.STOPPED -> "Stopped"
            DaemonStatus.RESTARTING -> "Restarting"
        }

        return if (profileName != null) {
            "Daemon: $statusLabel | Profile: $profileName"
        } else {
            "Daemon: $statusLabel | No active profile"
        }
    }

    /**
     * Get the active profile name from MmkvConfigStore.
     * Returns null if no profile is active or if MMKV is not initialized.
     */
    private fun getActiveProfileName(): String? {
        return try {
            if (!MmkvConfigStore.isInitialized()) return null
            val profileJson = MmkvConfigStore.getActiveProfileJson() ?: return null
            // Extract "name" field from JSON without full deserialization
            // Simple regex extraction for performance in notification updates
            val nameRegex = """"name"\s*:\s*"([^"]+)"""".toRegex()
            nameRegex.find(profileJson)?.groupValues?.getOrNull(1)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get active profile name", e)
            null
        }
    }

    // ========================================================================
    // Daemon Status Enum
    // ========================================================================

    /**
     * Represents the current state of the tigerd daemon for notification display.
     */
    enum class DaemonStatus {
        /** Service just started, not yet checked */
        INITIALIZING,
        /** tigerd launch command issued, waiting for response */
        STARTING,
        /** tigerd is alive and responding to socket pings */
        RUNNING,
        /** tigerd is not responding and restart has not been attempted */
        STOPPED,
        /** tigerd died and is being restarted (possibly with backoff) */
        RESTARTING
    }
}
