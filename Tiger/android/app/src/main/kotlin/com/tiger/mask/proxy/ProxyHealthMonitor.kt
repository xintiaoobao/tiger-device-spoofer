package com.tiger.mask.proxy

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.tiger.mask.root.TigerdClient
import com.tiger.tigerd.proto.CmdType
import com.tiger.tigerd.proto.ExecSuRequest
import com.tiger.tigerd.proto.IptablesAddRequest
import com.tiger.tigerd.proto.ProxyType
import com.tiger.tigerd.proto.TigerdCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * ProxyHealthMonitor — Periodic health monitoring for upstream proxy servers.
 *
 * Monitors proxy reachability using tigerd's PROXY_STATUS command (SOCKS5 handshake
 * or HTTP CONNECT probe). Detects unreachable proxies within 10 seconds and implements
 * fail-closed mode: when a proxy is unreachable and failClosed=true, adds iptables DROP
 * rules for all target UIDs using that proxy, blocking traffic until the proxy recovers.
 *
 * Architecture:
 *   - Runs a coroutine-based polling loop with configurable interval (default: 5s)
 *   - Two consecutive failures within 10 seconds triggers fail-closed action
 *   - On recovery, removes DROP rules and restores REDIRECT rules
 *   - Notifies user via Android notification on state transitions
 *
 * Requirements: 13.7 (detect failure within 10s, notify user)
 *               13.8 (proxy authentication verification end-to-end)
 */
class ProxyHealthMonitor(
    private val context: Context,
    private val tigerdClient: TigerdClient
) {

    companion object {
        private const val TAG = "Tiger.ProxyHealth"

        /** Health check interval — 5 seconds ensures detection within 10s (2 checks) */
        const val CHECK_INTERVAL_MS = 5_000L

        /** Timeout per individual health check probe */
        const val PROBE_TIMEOUT_MS = 4_000

        /** Number of consecutive failures before triggering fail-closed */
        const val FAILURE_THRESHOLD = 2

        /** Notification channel ID for proxy status alerts */
        private const val NOTIFICATION_CHANNEL_ID = "tiger_proxy_health"

        /** Notification ID for proxy health alerts */
        private const val NOTIFICATION_ID = 3001
    }

    /**
     * Health state for a single proxy configuration.
     */
    data class ProxyHealthState(
        /** Whether the proxy is currently considered reachable */
        val reachable: Boolean = true,
        /** Number of consecutive failed health checks */
        val consecutiveFailures: Int = 0,
        /** Last measured latency in ms (-1 if unreachable) */
        val latencyMs: Int = -1,
        /** Whether fail-closed DROP rules are currently active */
        val failClosedActive: Boolean = false,
        /** Timestamp of last successful check (epoch ms) */
        val lastSuccessMs: Long = 0L,
        /** Last error message from failed probe */
        val lastError: String = ""
    )

    /**
     * Listener interface for proxy health state changes.
     */
    interface HealthListener {
        /** Called when a proxy transitions from reachable to unreachable */
        fun onProxyUnreachable(config: ProxyConfig, targetUids: Set<Int>, error: String)

        /** Called when a proxy recovers from unreachable state */
        fun onProxyRecovered(config: ProxyConfig, targetUids: Set<Int>, latencyMs: Int)

        /** Called when fail-closed mode is activated (DROP rules added) */
        fun onFailClosedActivated(config: ProxyConfig, targetUids: Set<Int>)

        /** Called when fail-closed mode is deactivated (DROP rules removed, REDIRECT restored) */
        fun onFailClosedDeactivated(config: ProxyConfig, targetUids: Set<Int>)
    }

    // ========================================================================
    // State
    // ========================================================================

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private val stateMutex = Mutex()

    /** Per-proxy health state, keyed by "${host}:${port}" */
    private val healthStates = mutableMapOf<String, ProxyHealthState>()

    /** Per-app proxy configurations: UID → ProxyConfig */
    private val perAppConfigs = mutableMapOf<Int, ProxyConfig>()

    /** Reverse mapping: proxy key → set of UIDs using that proxy */
    private val proxyToUids = mutableMapOf<String, MutableSet<Int>>()

    /** UIDs currently under fail-closed DROP rules */
    private val failClosedUids = mutableSetOf<Int>()

    /** Registered health listeners */
    private val listeners = mutableListOf<HealthListener>()

    /** Whether the monitor is currently running */
    @Volatile
    private var isMonitoring: Boolean = false

    private val notificationManager: NotificationManager by lazy {
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Register per-app proxy configurations for health monitoring.
     *
     * Each UID can have a different proxy configuration. The monitor will track
     * health for each unique proxy endpoint and apply fail-closed rules per-UID
     * when the associated proxy becomes unreachable.
     *
     * @param configs map of app UID to proxy configuration
     */
    suspend fun setPerAppConfigs(configs: Map<Int, ProxyConfig>) = stateMutex.withLock {
        perAppConfigs.clear()
        proxyToUids.clear()

        for ((uid, config) in configs) {
            perAppConfigs[uid] = config
            val key = proxyKey(config)
            proxyToUids.getOrPut(key) { mutableSetOf() }.add(uid)

            // Initialize health state if not already tracked
            if (key !in healthStates) {
                healthStates[key] = ProxyHealthState(lastSuccessMs = System.currentTimeMillis())
            }
        }

        Log.i(TAG, "Per-app configs updated: ${configs.size} UIDs, " +
                "${proxyToUids.size} unique proxies")
    }

    /**
     * Add a single per-app proxy configuration.
     *
     * @param uid target application UID
     * @param config proxy configuration for this app
     */
    suspend fun addPerAppConfig(uid: Int, config: ProxyConfig) = stateMutex.withLock {
        perAppConfigs[uid] = config
        val key = proxyKey(config)
        proxyToUids.getOrPut(key) { mutableSetOf() }.add(uid)

        if (key !in healthStates) {
            healthStates[key] = ProxyHealthState(lastSuccessMs = System.currentTimeMillis())
        }

        Log.d(TAG, "Added per-app config: UID=$uid → $config")
    }

    /**
     * Remove a per-app proxy configuration.
     *
     * If the UID was under fail-closed, removes the DROP rule.
     *
     * @param uid target application UID to remove
     */
    suspend fun removePerAppConfig(uid: Int) = stateMutex.withLock {
        val config = perAppConfigs.remove(uid) ?: return@withLock
        val key = proxyKey(config)

        proxyToUids[key]?.remove(uid)
        if (proxyToUids[key]?.isEmpty() == true) {
            proxyToUids.remove(key)
            healthStates.remove(key)
        }

        // Remove fail-closed DROP rule if active for this UID
        if (uid in failClosedUids) {
            removeDropRule(uid)
            failClosedUids.remove(uid)
        }

        Log.d(TAG, "Removed per-app config: UID=$uid")
    }

    /**
     * Start the health monitoring loop.
     *
     * Performs periodic health checks on all registered proxy endpoints.
     * Detection of unreachable proxy is guaranteed within 10 seconds
     * (2 checks × 5-second interval).
     */
    fun startMonitoring() {
        if (isMonitoring) {
            Log.d(TAG, "Health monitoring already running")
            return
        }

        createNotificationChannel()
        isMonitoring = true

        monitorJob = scope.launch {
            Log.i(TAG, "Proxy health monitoring started (interval=${CHECK_INTERVAL_MS}ms)")

            while (isActive) {
                try {
                    performHealthChecks()
                } catch (e: Exception) {
                    Log.e(TAG, "Error during health check cycle", e)
                }
                delay(CHECK_INTERVAL_MS)
            }
        }
    }

    /**
     * Stop the health monitoring loop.
     *
     * Does NOT remove fail-closed rules — call [clearFailClosed] explicitly if needed.
     */
    fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
        isMonitoring = false
        Log.i(TAG, "Proxy health monitoring stopped")
    }

    /**
     * Remove all fail-closed DROP rules and restore normal state.
     */
    suspend fun clearFailClosed() = stateMutex.withLock {
        for (uid in failClosedUids.toSet()) {
            removeDropRule(uid)
        }
        failClosedUids.clear()

        // Reset all health states
        for ((key, state) in healthStates) {
            healthStates[key] = state.copy(failClosedActive = false)
        }

        Log.i(TAG, "All fail-closed rules cleared")
    }

    /**
     * Get the current health state for a specific proxy.
     *
     * @param config proxy configuration to query
     * @return current health state, or null if not monitored
     */
    suspend fun getHealthState(config: ProxyConfig): ProxyHealthState? = stateMutex.withLock {
        healthStates[proxyKey(config)]
    }

    /**
     * Get all current health states.
     *
     * @return map of proxy key to health state
     */
    suspend fun getAllHealthStates(): Map<String, ProxyHealthState> = stateMutex.withLock {
        healthStates.toMap()
    }

    /**
     * Get the set of UIDs currently under fail-closed DROP rules.
     */
    suspend fun getFailClosedUids(): Set<Int> = stateMutex.withLock {
        failClosedUids.toSet()
    }

    /**
     * Register a listener for health state change events.
     */
    fun addListener(listener: HealthListener) {
        listeners.add(listener)
    }

    /**
     * Remove a previously registered listener.
     */
    fun removeListener(listener: HealthListener) {
        listeners.remove(listener)
    }

    /**
     * Check if the monitor is currently running.
     */
    fun isRunning(): Boolean = isMonitoring

    /**
     * Perform a single on-demand health check for a specific proxy config.
     * Useful for immediate verification (e.g., after user configures a new proxy).
     *
     * @param config proxy configuration to check
     * @return true if proxy is reachable, false otherwise
     */
    suspend fun checkNow(config: ProxyConfig): Boolean = withContext(Dispatchers.IO) {
        val result = tigerdClient.checkProxyStatus(
            host = config.host,
            port = config.port,
            proxyType = config.type.toProtoType(),
            timeoutMs = PROBE_TIMEOUT_MS,
            username = config.username ?: "",
            password = config.password ?: ""
        )
        result?.reachable == true
    }

    /**
     * Shutdown the monitor and release all resources.
     */
    fun shutdown() {
        stopMonitoring()
        scope.cancel()
        Log.i(TAG, "ProxyHealthMonitor shutdown")
    }

    // ========================================================================
    // Internal: Health Check Logic
    // ========================================================================

    /**
     * Perform health checks on all registered proxy endpoints.
     *
     * For each unique proxy, sends a PROXY_STATUS command via tigerd which performs
     * a SOCKS5 handshake or HTTP CONNECT probe. Updates health state and triggers
     * fail-closed actions when thresholds are exceeded.
     */
    private suspend fun performHealthChecks() = stateMutex.withLock {
        for ((key, uids) in proxyToUids) {
            if (uids.isEmpty()) continue

            // Get the config from any UID using this proxy (they all share the same endpoint)
            val config = perAppConfigs[uids.first()] ?: continue
            val currentState = healthStates[key] ?: continue

            // Perform the health check via tigerd PROXY_STATUS command
            val result = try {
                tigerdClient.checkProxyStatus(
                    host = config.host,
                    port = config.port,
                    proxyType = config.type.toProtoType(),
                    timeoutMs = PROBE_TIMEOUT_MS,
                    username = config.username ?: "",
                    password = config.password ?: ""
                )
            } catch (e: Exception) {
                Log.w(TAG, "Health check exception for $key: ${e.message}")
                null
            }

            val isReachable = result?.reachable == true
            val latency = result?.latencyMs ?: -1

            if (isReachable) {
                handleProxyReachable(key, config, uids, currentState, latency)
            } else {
                val error = result?.error ?: "Proxy unreachable (no response)"
                handleProxyUnreachable(key, config, uids, currentState, error)
            }
        }
    }

    /**
     * Handle a successful health check — proxy is reachable.
     *
     * If the proxy was previously in fail-closed state, removes DROP rules
     * and restores REDIRECT rules.
     */
    private suspend fun handleProxyReachable(
        key: String,
        config: ProxyConfig,
        uids: Set<Int>,
        currentState: ProxyHealthState,
        latencyMs: Int
    ) {
        val wasUnreachable = !currentState.reachable
        val wasFailClosed = currentState.failClosedActive

        // Update state to healthy
        healthStates[key] = currentState.copy(
            reachable = true,
            consecutiveFailures = 0,
            latencyMs = latencyMs,
            failClosedActive = false,
            lastSuccessMs = System.currentTimeMillis(),
            lastError = ""
        )

        // Recovery: remove DROP rules and restore REDIRECT if was in fail-closed
        if (wasFailClosed) {
            for (uid in uids) {
                if (uid in failClosedUids) {
                    removeDropRule(uid)
                    failClosedUids.remove(uid)
                    // Restore REDIRECT rule for this UID
                    restoreRedirectRule(uid, config)
                }
            }

            notifyUserProxyRecovered(config)
            listeners.forEach { it.onFailClosedDeactivated(config, uids) }
            Log.i(TAG, "Proxy recovered, fail-closed deactivated: $key")
        }

        if (wasUnreachable) {
            listeners.forEach { it.onProxyRecovered(config, uids, latencyMs) }
            Log.i(TAG, "Proxy recovered: $key (latency=${latencyMs}ms)")
        }
    }

    /**
     * Handle a failed health check — proxy is unreachable.
     *
     * After FAILURE_THRESHOLD consecutive failures (within 10 seconds),
     * activates fail-closed mode if configured: adds iptables DROP rules
     * for all target UIDs using this proxy.
     */
    private suspend fun handleProxyUnreachable(
        key: String,
        config: ProxyConfig,
        uids: Set<Int>,
        currentState: ProxyHealthState,
        error: String
    ) {
        val newFailures = currentState.consecutiveFailures + 1

        healthStates[key] = currentState.copy(
            reachable = false,
            consecutiveFailures = newFailures,
            latencyMs = -1,
            lastError = error
        )

        Log.w(TAG, "Proxy unreachable: $key (failures=$newFailures, error=$error)")

        // Check if we've hit the failure threshold for fail-closed activation
        if (newFailures >= FAILURE_THRESHOLD && config.failClosed && !currentState.failClosedActive) {
            activateFailClosed(key, config, uids)
        }

        // Notify listeners on first failure detection
        if (currentState.reachable) {
            listeners.forEach { it.onProxyUnreachable(config, uids, error) }
        }
    }

    /**
     * Activate fail-closed mode for a proxy.
     *
     * Adds iptables DROP rules for all target UIDs using this proxy,
     * blocking all outbound traffic from those apps until the proxy recovers.
     */
    private suspend fun activateFailClosed(
        key: String,
        config: ProxyConfig,
        uids: Set<Int>
    ) {
        Log.w(TAG, "Activating fail-closed for proxy $key (${uids.size} UIDs)")

        for (uid in uids) {
            val success = addDropRule(uid)
            if (success) {
                failClosedUids.add(uid)
            } else {
                Log.e(TAG, "Failed to add DROP rule for UID $uid")
            }
        }

        // Update state
        healthStates[key] = healthStates[key]!!.copy(failClosedActive = true)

        // Notify user via Android notification
        notifyUserProxyDown(config, uids)

        // Notify listeners
        listeners.forEach { it.onFailClosedActivated(config, uids) }
    }

    // ========================================================================
    // Internal: iptables DROP/REDIRECT Rule Management
    // ========================================================================

    /**
     * Add an iptables OUTPUT DROP rule for a target UID.
     * This blocks ALL outbound traffic from the specified app.
     *
     * Rule: iptables -A OUTPUT -m owner --uid-owner {uid} -j DROP
     */
    private fun addDropRule(uid: Int): Boolean {
        return try {
            val cmd = ExecSuRequest.newBuilder()
                .setCommand("iptables -A OUTPUT -m owner --uid-owner $uid -j DROP")
                .setTimeoutMs(3000)
                .build()

            val command = TigerdCommand.newBuilder()
                .setType(CmdType.EXEC_SU)
                .setExecSu(cmd)
                .build()

            val response = tigerdClient.send(command)
            if (response.success) {
                Log.d(TAG, "DROP rule added for UID $uid")
            } else {
                Log.w(TAG, "Failed to add DROP rule for UID $uid: ${response.errorMsg}")
            }
            response.success
        } catch (e: Exception) {
            Log.e(TAG, "Exception adding DROP rule for UID $uid", e)
            false
        }
    }

    /**
     * Remove the iptables OUTPUT DROP rule for a target UID.
     *
     * Rule: iptables -D OUTPUT -m owner --uid-owner {uid} -j DROP
     */
    private fun removeDropRule(uid: Int): Boolean {
        return try {
            val cmd = ExecSuRequest.newBuilder()
                .setCommand("iptables -D OUTPUT -m owner --uid-owner $uid -j DROP")
                .setTimeoutMs(3000)
                .build()

            val command = TigerdCommand.newBuilder()
                .setType(CmdType.EXEC_SU)
                .setExecSu(cmd)
                .build()

            val response = tigerdClient.send(command)
            if (response.success) {
                Log.d(TAG, "DROP rule removed for UID $uid")
            } else {
                Log.w(TAG, "Failed to remove DROP rule for UID $uid: ${response.errorMsg}")
            }
            response.success
        } catch (e: Exception) {
            Log.e(TAG, "Exception removing DROP rule for UID $uid", e)
            false
        }
    }

    /**
     * Restore the iptables REDIRECT rule for a UID after fail-closed recovery.
     * Re-adds the nat/OUTPUT REDIRECT rule pointing to the local ipt2socks port.
     */
    private fun restoreRedirectRule(uid: Int, config: ProxyConfig): Boolean {
        return try {
            val proxyType = when (config.type) {
                ProxyMode.SOCKS5 -> ProxyType.PROXY_SOCKS5
                ProxyMode.HTTP -> ProxyType.PROXY_HTTP
            }

            val request = IptablesAddRequest.newBuilder()
                .setUid(uid)
                .setProxyHost("127.0.0.1")
                .setProxyPort(ProxyEngine.DEFAULT_LOCAL_PORT)
                .setProxyType(proxyType)
                .setFailClosed(config.failClosed)
                .build()

            val command = TigerdCommand.newBuilder()
                .setType(CmdType.IPTABLES_ADD)
                .setIptablesAdd(request)
                .build()

            val response = tigerdClient.send(command)
            if (response.success) {
                Log.d(TAG, "REDIRECT rule restored for UID $uid")
            } else {
                Log.w(TAG, "Failed to restore REDIRECT rule for UID $uid: ${response.errorMsg}")
            }
            response.success
        } catch (e: Exception) {
            Log.e(TAG, "Exception restoring REDIRECT rule for UID $uid", e)
            false
        }
    }

    // ========================================================================
    // Internal: Notifications
    // ========================================================================

    /**
     * Create the notification channel for proxy health alerts.
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Proxy Health",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when proxy becomes unreachable or recovers"
                setShowBadge(true)
                enableVibration(true)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    /**
     * Notify the user that a proxy is unreachable and fail-closed is active.
     */
    private fun notifyUserProxyDown(config: ProxyConfig, affectedUids: Set<Int>) {
        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("⚠️ Proxy Unreachable")
            .setContentText("${config.type.name} proxy ${config.host}:${config.port} is down. " +
                    "Traffic blocked for ${affectedUids.size} app(s).")
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setAutoCancel(false)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()

        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    /**
     * Notify the user that a proxy has recovered.
     */
    private fun notifyUserProxyRecovered(config: ProxyConfig) {
        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("✓ Proxy Recovered")
            .setContentText("${config.type.name} proxy ${config.host}:${config.port} is reachable again. " +
                    "Traffic restored.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    // ========================================================================
    // Internal: Utility
    // ========================================================================

    /**
     * Generate a unique key for a proxy configuration based on host:port.
     */
    private fun proxyKey(config: ProxyConfig): String = "${config.host}:${config.port}"

    /**
     * Convert ProxyMode to protobuf ProxyType.
     */
    private fun ProxyMode.toProtoType(): ProxyType = when (this) {
        ProxyMode.SOCKS5 -> ProxyType.PROXY_SOCKS5
        ProxyMode.HTTP -> ProxyType.PROXY_HTTP
    }
}
