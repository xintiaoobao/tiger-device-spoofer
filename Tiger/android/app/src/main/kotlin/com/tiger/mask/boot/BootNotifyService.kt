package com.tiger.mask.boot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import com.tiger.mask.data.ProfileRepository
import com.tiger.mask.data.db.ProfileDatabase
import com.tiger.mask.root.TigerdClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Foreground service running in the :boot process.
 *
 * Responsibilities:
 * - Display persistent notification with active Profile name + status
 * - Health-check tigerd every 30 seconds, auto-restart on crash
 * - Log boot events to a ring buffer (max 1000 entries)
 * - Survive task kill via android:stopWithTask="false"
 *
 * Service type: dataSync (Android 14+ foreground service type requirement)
 *
 * Requirements: 22.1, 22.2, 22.3, 22.4, 22.5, 22.6
 */
class BootNotifyService : Service() {

    companion object {
        private const val TAG = "Tiger.BootNotifyService"

        /** Extra key for the triggering broadcast action */
        const val EXTRA_TRIGGER_ACTION = "trigger_action"

        /** Notification channel ID */
        private const val CHANNEL_ID = "tiger_boot_channel"

        /** Foreground notification ID */
        private const val NOTIFICATION_ID = 1001

        /** Health check interval in milliseconds (30 seconds) */
        private const val HEALTH_CHECK_INTERVAL_MS = 30_000L

        /** Maximum entries in the event ring buffer */
        private const val MAX_EVENT_BUFFER_SIZE = 1000

        /** tigerd binary launch command via app_process */
        private const val TIGERD_LAUNCH_CMD =
            "app_process -Djava.class.path=/data/app/com.tiger.mask*/base.apk " +
                "/system/bin com.tiger.tigerd.Main"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tigerdClient = TigerdClient()

    private lateinit var healthCheckThread: HandlerThread
    private lateinit var healthCheckHandler: Handler
    private lateinit var notificationManager: NotificationManager

    /** Ring buffer for boot event logging (thread-safe, bounded) */
    private val eventBuffer = ConcurrentLinkedDeque<BootEvent>()

    /** Whether the service is currently running */
    @Volatile
    private var isRunning = false

    // ========================================================================
    // Service Lifecycle
    // ========================================================================

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "BootNotifyService created")

        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()

        // Start health check background thread
        healthCheckThread = HandlerThread("TigerHealthCheck").apply { start() }
        healthCheckHandler = Handler(healthCheckThread.looper)

        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Promote to foreground immediately to avoid ANR on Android 12+
        startForegroundWithNotification("Initializing...")

        val triggerAction = intent?.getStringExtra(EXTRA_TRIGGER_ACTION) ?: "UNKNOWN"
        logEvent(BootEvent.Type.BROADCAST_RECEIVED, "Trigger: $triggerAction")

        // Launch tigerd and start health monitoring
        serviceScope.launch {
            ensureTigerdRunning()
            scheduleHealthCheck()
            updateNotificationWithProfile()
        }

        // START_STICKY: restart service if killed by system
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "BootNotifyService destroyed")
        isRunning = false
        healthCheckHandler.removeCallbacksAndMessages(null)
        healthCheckThread.quitSafely()
        serviceScope.cancel()
        tigerdClient.close()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Service continues running because android:stopWithTask="false"
        logEvent(BootEvent.Type.TASK_REMOVED, "Task removed, service persists")
        Log.i(TAG, "Task removed — service continues in :boot process")
    }

    // ========================================================================
    // Foreground Notification
    // ========================================================================

    /**
     * Start as foreground service with the given status text.
     * Uses dataSync foreground service type on Android 14+.
     */
    private fun startForegroundWithNotification(statusText: String) {
        val notification = buildNotification(statusText)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Android 14+ requires explicit foreground service type
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        // PendingIntent to open the main Tiger app when notification is tapped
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

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Tiger Boot Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent notification for Tiger device spoofing service"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    /**
     * Update the notification to show the currently active profile name.
     */
    private suspend fun updateNotificationWithProfile() {
        try {
            val database = ProfileDatabase.getInstance(this)
            val profileDao = database.profileDao()
            val activeProfile = profileDao.getActive()

            val statusText = if (activeProfile != null) {
                "Profile: ${activeProfile.name} | Active"
            } else {
                "No active profile"
            }

            val notification = buildNotification(statusText)
            notificationManager.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update notification with profile", e)
        }
    }

    // ========================================================================
    // tigerd Health Check & Auto-Restart
    // ========================================================================

    /**
     * Ensure tigerd daemon is running. If not alive, launch it via su.
     */
    private fun ensureTigerdRunning() {
        if (tigerdClient.isAlive()) {
            logEvent(BootEvent.Type.TIGERD_STATUS, "tigerd is alive")
            return
        }

        logEvent(BootEvent.Type.TIGERD_STATUS, "tigerd not responding, launching...")
        launchTigerd()

        // Wait briefly and verify
        Thread.sleep(2000)
        if (tigerdClient.isAlive()) {
            logEvent(BootEvent.Type.TIGERD_STARTED, "tigerd launched successfully")
        } else {
            logEvent(BootEvent.Type.TIGERD_FAILED, "tigerd failed to start")
            Log.e(TAG, "tigerd failed to start after launch attempt")
        }
    }

    /**
     * Launch tigerd via the detected root framework's su binary.
     * Uses app_process to start the daemon in its own process.
     */
    private fun launchTigerd() {
        try {
            val process = Runtime.getRuntime().exec(
                arrayOf("su", "-c", TIGERD_LAUNCH_CMD + " &")
            )
            // Don't wait for the process — it's a daemon that runs indefinitely
            process.inputStream.close()
            process.errorStream.close()
            process.outputStream.close()
            Log.i(TAG, "tigerd launch command issued")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch tigerd", e)
            logEvent(BootEvent.Type.TIGERD_FAILED, "Launch exception: ${e.message}")
        }
    }

    /**
     * Schedule periodic health checks for tigerd.
     * Runs every [HEALTH_CHECK_INTERVAL_MS] (30 seconds).
     * If tigerd is found dead, attempts auto-restart.
     */
    private fun scheduleHealthCheck() {
        healthCheckHandler.removeCallbacksAndMessages(null)
        healthCheckHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!isRunning) return

                if (!tigerdClient.isAlive()) {
                    logEvent(BootEvent.Type.TIGERD_CRASHED, "tigerd crashed, restarting...")
                    Log.w(TAG, "tigerd health check failed — restarting")
                    launchTigerd()
                }

                // Schedule next check
                healthCheckHandler.postDelayed(this, HEALTH_CHECK_INTERVAL_MS)
            }
        }, HEALTH_CHECK_INTERVAL_MS)
    }

    // ========================================================================
    // Event Ring Buffer (max 1000 entries)
    // ========================================================================

    /**
     * Log a boot event to the ring buffer.
     * If the buffer exceeds [MAX_EVENT_BUFFER_SIZE], the oldest entry is evicted.
     */
    private fun logEvent(type: BootEvent.Type, message: String) {
        val event = BootEvent(
            timestamp = System.currentTimeMillis(),
            type = type,
            message = message
        )

        eventBuffer.addLast(event)

        // Evict oldest entries if buffer exceeds max size
        while (eventBuffer.size > MAX_EVENT_BUFFER_SIZE) {
            eventBuffer.pollFirst()
        }

        Log.d(TAG, "[${type.name}] $message")
    }

    /**
     * Get all events in the ring buffer (for UI display).
     * Returns a snapshot — safe to iterate without synchronization.
     */
    fun getEvents(): List<BootEvent> = eventBuffer.toList()

    /**
     * Get the number of events currently in the buffer.
     */
    fun getEventCount(): Int = eventBuffer.size
}

// ============================================================================
// Data Classes
// ============================================================================

/**
 * Represents a single boot/lifecycle event logged by [BootNotifyService].
 */
data class BootEvent(
    val timestamp: Long,
    val type: Type,
    val message: String
) {
    enum class Type {
        BROADCAST_RECEIVED,
        TIGERD_STATUS,
        TIGERD_STARTED,
        TIGERD_CRASHED,
        TIGERD_FAILED,
        TASK_REMOVED,
        SERVICE_STARTED,
        SERVICE_STOPPED
    }

    /**
     * Format timestamp as human-readable string for UI display.
     */
    fun formattedTime(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return sdf.format(Date(timestamp))
    }
}
