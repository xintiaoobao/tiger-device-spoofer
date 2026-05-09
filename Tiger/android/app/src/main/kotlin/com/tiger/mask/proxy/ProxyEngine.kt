package com.tiger.mask.proxy

import android.content.Context
import android.util.Log
import com.tiger.mask.root.TigerdClient
import com.tiger.mask.root.TigerdException
import com.tiger.tigerd.proto.CmdType
import com.tiger.tigerd.proto.ExecSuRequest
import com.tiger.tigerd.proto.IptablesAddRequest
import com.tiger.tigerd.proto.IptablesDelRequest
import com.tiger.tigerd.proto.ProxyType
import com.tiger.tigerd.proto.TigerdCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

/**
 * ProxyEngine — Manages ipt2socks lifecycle and iptables REDIRECT rules for
 * transparent SOCKS5/HTTP proxy routing of target app traffic.
 *
 * Architecture:
 *   Target App traffic (UID-based)
 *     → iptables nat/OUTPUT REDIRECT (--uid-owner target_uid, -j REDIRECT --to-port 1088)
 *     → ipt2socks (local :1088, running as root via tigerd)
 *     → Upstream Proxy (SOCKS5 or HTTP, with optional auth)
 *
 * The ipt2socks binary is bundled as an arm64 asset and deployed to Tiger's
 * private data directory on first run or version update. It is launched via
 * tigerd's EXEC_SU command with root privileges.
 *
 * Tiger 2.0 additions:
 * - Per-app proxy routing: different ProxyConfig per target app UID (Map<Int, ProxyConfig>)
 * - Health monitoring via [ProxyHealthMonitor]: periodic checks, fail-closed mode
 * - Proxy authentication: SOCKS5 RFC 1929 username/password, HTTP Basic/Digest
 *
 * Requirements: 13.1, 13.2, 13.3, 13.4, 13.5, 13.6, 13.7, 13.8
 */
class ProxyEngine(
    private val context: Context,
    private val tigerdClient: TigerdClient
) {

    companion object {
        private const val TAG = "Tiger.ProxyEngine"

        /** Asset path for the ipt2socks arm64 binary */
        private const val IPT2SOCKS_ASSET = "bin/ipt2socks"

        /** Deployed binary filename */
        private const val IPT2SOCKS_BINARY = "ipt2socks"

        /** Subdirectory within app's filesDir for binaries */
        private const val BIN_DIR = "bin"

        /** Default local port for ipt2socks to listen on */
        const val DEFAULT_LOCAL_PORT = 1088

        /** Timeout for stopping proxy (iptables cleanup + process kill): 3 seconds */
        private const val STOP_TIMEOUT_MS = 3_000L

        /** Version marker file to track deployed binary version */
        private const val VERSION_MARKER = ".ipt2socks_version"
    }

    /** Current local port ipt2socks is bound to */
    private var localPort: Int = DEFAULT_LOCAL_PORT

    /** Track whether ipt2socks is currently running */
    @Volatile
    private var isRunning: Boolean = false

    /** Currently active target UIDs with proxy rules */
    private val activeUids = mutableSetOf<Int>()

    // ========================================================================
    // Tiger 2.0: Per-App Proxy Routing (Requirement 13.6)
    // ========================================================================

    /**
     * Per-app proxy configurations: UID → ProxyConfig.
     * Allows different target apps to use different proxy servers or bypass proxy entirely.
     */
    private val perAppConfigs = mutableMapOf<Int, ProxyConfig>()

    /**
     * Per-app local port assignments for ipt2socks instances.
     * Each unique proxy endpoint gets its own ipt2socks instance on a distinct port.
     * Key: proxy key ("host:port"), Value: local port number.
     */
    private val proxyPortAssignments = mutableMapOf<String, Int>()

    /** Next available local port for new ipt2socks instances */
    private var nextAvailablePort: Int = DEFAULT_LOCAL_PORT

    /**
     * Health monitor for periodic proxy reachability checks.
     * Initialized lazily on first use of per-app routing or explicit health monitoring.
     */
    val healthMonitor: ProxyHealthMonitor by lazy {
        ProxyHealthMonitor(context, tigerdClient)
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Deploy the ipt2socks binary from assets to Tiger's private data directory.
     *
     * Extracts the arm64 binary from APK assets to `{filesDir}/bin/ipt2socks`,
     * sets executable permission, and marks the deployed version. Skips extraction
     * if the binary already exists and matches the current app version.
     *
     * This method is safe to call multiple times — it's idempotent.
     *
     * @return the absolute path to the deployed binary
     * @throws ProxyEngineException if extraction or permission setting fails
     */
    suspend fun deployIpt2socksBinary(): String = withContext(Dispatchers.IO) {
        val binDir = File(context.filesDir, BIN_DIR)
        val targetFile = File(binDir, IPT2SOCKS_BINARY)
        val versionFile = File(binDir, VERSION_MARKER)

        val currentVersion = getAppVersionCode()

        // Skip if already deployed and version matches
        if (targetFile.exists() && targetFile.canExecute() && isVersionCurrent(versionFile, currentVersion)) {
            Log.d(TAG, "ipt2socks binary already deployed (version $currentVersion)")
            return@withContext targetFile.absolutePath
        }

        Log.i(TAG, "Deploying ipt2socks binary to ${targetFile.absolutePath}")

        try {
            // Ensure bin directory exists
            if (!binDir.exists()) {
                binDir.mkdirs()
            }

            // Extract binary from assets
            context.assets.open(IPT2SOCKS_ASSET).use { input ->
                targetFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            // Set executable permission
            if (!targetFile.setExecutable(true, false)) {
                throw ProxyEngineException("Failed to set executable permission on ipt2socks")
            }

            // Write version marker
            versionFile.writeText(currentVersion.toString())

            Log.i(TAG, "ipt2socks binary deployed successfully (${targetFile.length()} bytes)")
            targetFile.absolutePath
        } catch (e: ProxyEngineException) {
            throw e
        } catch (e: Exception) {
            throw ProxyEngineException("Failed to deploy ipt2socks binary: ${e.message}", e)
        }
    }

    /**
     * Start the transparent proxy for specified target app UIDs.
     *
     * 1. Deploys ipt2socks binary if needed
     * 2. Launches ipt2socks via tigerd with root privileges, binding to local port 1088
     * 3. Adds iptables nat/OUTPUT REDIRECT rules per target UID to redirect traffic to ipt2socks
     *
     * @param config proxy configuration (host, port, type, auth)
     * @param targetUids list of target application UIDs to redirect
     * @param port local port for ipt2socks to listen on (default: 1088)
     * @throws ProxyEngineException if any step fails
     */
    suspend fun startProxy(
        config: ProxyConfig,
        targetUids: List<Int>,
        port: Int = DEFAULT_LOCAL_PORT
    ): Unit = withContext(Dispatchers.IO) {
        require(targetUids.isNotEmpty()) { "targetUids must not be empty" }
        require(config.host.isNotBlank()) { "proxy host must not be blank" }
        require(config.port in 1..65535) { "proxy port must be in range 1-65535" }

        localPort = port
        Log.i(TAG, "Starting proxy: ${config.type} → ${config.host}:${config.port}, " +
                "local port=$localPort, targets=${targetUids.size} UIDs")

        // 1. Deploy ipt2socks binary
        val binaryPath = deployIpt2socksBinary()

        // 2. Launch ipt2socks via tigerd (EXEC_SU with root)
        val ipt2socksCmd = buildIpt2socksCommand(config, binaryPath)
        Log.d(TAG, "ipt2socks command: $ipt2socksCmd")

        val launchRequest = ExecSuRequest.newBuilder()
            .setCommand(ipt2socksCmd)
            .setWorkingDir(File(binaryPath).parent ?: "/data/local/tmp")
            .setTimeoutMs(0) // No timeout — long-running daemon process
            .build()

        val launchCommand = TigerdCommand.newBuilder()
            .setType(CmdType.EXEC_SU)
            .setExecSu(launchRequest)
            .build()

        try {
            val response = tigerdClient.send(launchCommand)
            if (!response.success) {
                throw ProxyEngineException(
                    "Failed to launch ipt2socks: ${response.errorMsg}"
                )
            }
        } catch (e: TigerdException) {
            throw ProxyEngineException("tigerd communication failed while launching ipt2socks", e)
        }

        isRunning = true

        // 3. Add iptables REDIRECT rules for each target UID
        val failedUids = mutableListOf<Int>()
        for (uid in targetUids) {
            try {
                val success = addIptablesRule(uid, config)
                if (success) {
                    activeUids.add(uid)
                } else {
                    failedUids.add(uid)
                    Log.w(TAG, "Failed to add iptables rule for UID $uid")
                }
            } catch (e: Exception) {
                failedUids.add(uid)
                Log.e(TAG, "Exception adding iptables rule for UID $uid", e)
            }
        }

        if (failedUids.size == targetUids.size) {
            // All rules failed — stop ipt2socks and report failure
            killIpt2socks()
            isRunning = false
            throw ProxyEngineException(
                "Failed to add iptables rules for all target UIDs: $failedUids"
            )
        }

        if (failedUids.isNotEmpty()) {
            Log.w(TAG, "Proxy started with partial failures. Failed UIDs: $failedUids")
        }

        Log.i(TAG, "Proxy started successfully. Active UIDs: $activeUids")
    }

    /**
     * Stop the transparent proxy — remove all iptables REDIRECT rules and kill
     * the ipt2socks process within 3 seconds.
     *
     * @param targetUids optional list of UIDs to remove rules for. If null, removes all active rules.
     * @throws ProxyEngineException if cleanup exceeds the 3-second timeout
     */
    suspend fun stopProxy(targetUids: List<Int>? = null): Unit = withContext(Dispatchers.IO) {
        Log.i(TAG, "Stopping proxy...")

        try {
            withTimeout(STOP_TIMEOUT_MS) {
                val uidsToRemove = targetUids ?: activeUids.toList()

                // 1. Remove iptables REDIRECT rules for each target UID
                for (uid in uidsToRemove) {
                    try {
                        removeIptablesRule(uid)
                        activeUids.remove(uid)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to remove iptables rule for UID $uid: ${e.message}")
                        // Continue removing other rules even if one fails
                    }
                }

                // 2. Kill ipt2socks process if no more active UIDs
                if (activeUids.isEmpty()) {
                    killIpt2socks()
                    isRunning = false
                }

                Log.i(TAG, "Proxy stopped. Remaining active UIDs: $activeUids")
            }
        } catch (e: TimeoutCancellationException) {
            // Force kill on timeout
            Log.w(TAG, "Proxy stop timed out after ${STOP_TIMEOUT_MS}ms, force killing...")
            forceKillIpt2socks()
            activeUids.clear()
            isRunning = false
            throw ProxyEngineException("Proxy stop exceeded 3-second timeout, force killed")
        }
    }

    /**
     * Check if the proxy engine is currently running.
     */
    fun isProxyRunning(): Boolean = isRunning

    /**
     * Get the set of currently active (proxied) UIDs.
     */
    fun getActiveUids(): Set<Int> = activeUids.toSet()

    // ========================================================================
    // Tiger 2.0: Per-App Proxy Routing API (Requirement 13.6)
    // ========================================================================

    /**
     * Start per-app proxy routing with different proxy configurations per target app.
     *
     * Each UID can have a different upstream proxy. The engine will:
     * 1. Group UIDs by their proxy endpoint
     * 2. Launch a separate ipt2socks instance per unique proxy endpoint
     * 3. Add iptables REDIRECT rules per UID pointing to the correct local port
     * 4. Start health monitoring for all configured proxies
     *
     * This is the Tiger 2.0 enhanced version of [startProxy] that supports
     * heterogeneous proxy configurations across target apps.
     *
     * @param configs map of app UID to proxy configuration
     * @param enableHealthMonitoring whether to start periodic health checks (default: true)
     * @throws ProxyEngineException if all proxy launches fail
     */
    suspend fun startPerAppProxy(
        configs: Map<Int, ProxyConfig>,
        enableHealthMonitoring: Boolean = true
    ): Unit = withContext(Dispatchers.IO) {
        require(configs.isNotEmpty()) { "configs must not be empty" }

        Log.i(TAG, "Starting per-app proxy routing: ${configs.size} UIDs, " +
                "${configs.values.distinctBy { "${it.host}:${it.port}" }.size} unique proxies")

        // Deploy ipt2socks binary
        val binaryPath = deployIpt2socksBinary()

        // Group UIDs by proxy endpoint
        val proxyGroups = configs.entries.groupBy { (_, config) -> proxyKey(config) }

        val failedProxies = mutableListOf<String>()

        for ((key, entries) in proxyGroups) {
            val config = entries.first().value
            val uids = entries.map { it.key }

            // Assign a local port for this proxy endpoint
            val assignedPort = assignLocalPort(key)

            // Launch ipt2socks instance for this proxy endpoint
            try {
                launchIpt2socksInstance(config, binaryPath, assignedPort)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch ipt2socks for proxy $key: ${e.message}")
                failedProxies.add(key)
                continue
            }

            // Add iptables REDIRECT rules for each UID in this group
            for (uid in uids) {
                try {
                    val success = addIptablesRuleForPort(uid, config, assignedPort)
                    if (success) {
                        activeUids.add(uid)
                        perAppConfigs[uid] = config
                    } else {
                        Log.w(TAG, "Failed to add iptables rule for UID $uid (proxy $key)")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Exception adding iptables rule for UID $uid", e)
                }
            }
        }

        if (failedProxies.size == proxyGroups.size) {
            throw ProxyEngineException(
                "Failed to launch ipt2socks for all proxy endpoints: $failedProxies"
            )
        }

        isRunning = true

        // Start health monitoring
        if (enableHealthMonitoring) {
            healthMonitor.setPerAppConfigs(configs)
            healthMonitor.startMonitoring()
        }

        Log.i(TAG, "Per-app proxy routing started. Active UIDs: ${activeUids.size}, " +
                "Failed proxies: ${failedProxies.size}")
    }

    /**
     * Update the proxy configuration for a specific app UID.
     *
     * Removes the old iptables rule and adds a new one pointing to the correct
     * ipt2socks instance for the new proxy configuration.
     *
     * @param uid target application UID
     * @param newConfig new proxy configuration for this app
     */
    suspend fun updatePerAppConfig(uid: Int, newConfig: ProxyConfig): Unit = withContext(Dispatchers.IO) {
        Log.d(TAG, "Updating per-app config for UID $uid → $newConfig")

        // Remove existing rule if active
        if (uid in activeUids) {
            try {
                removeIptablesRule(uid)
                activeUids.remove(uid)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove old rule for UID $uid: ${e.message}")
            }
        }

        val binaryPath = getIpt2socksPath()
        val key = proxyKey(newConfig)
        val assignedPort = assignLocalPort(key)

        // Ensure ipt2socks instance is running for this proxy endpoint
        if (key !in proxyPortAssignments || !isIpt2socksRunningOnPort(assignedPort)) {
            try {
                launchIpt2socksInstance(newConfig, binaryPath, assignedPort)
            } catch (e: Exception) {
                throw ProxyEngineException(
                    "Failed to launch ipt2socks for proxy $key: ${e.message}", e
                )
            }
        }

        // Add new iptables rule
        val success = addIptablesRuleForPort(uid, newConfig, assignedPort)
        if (success) {
            activeUids.add(uid)
            perAppConfigs[uid] = newConfig
            healthMonitor.addPerAppConfig(uid, newConfig)
            Log.d(TAG, "Per-app config updated for UID $uid")
        } else {
            throw ProxyEngineException("Failed to add iptables rule for UID $uid")
        }
    }

    /**
     * Remove proxy routing for a specific app UID.
     *
     * Removes the iptables REDIRECT rule and health monitoring for this UID.
     * If no more UIDs use the same proxy endpoint, the ipt2socks instance is stopped.
     *
     * @param uid target application UID to remove from proxy routing
     */
    suspend fun removePerAppProxy(uid: Int): Unit = withContext(Dispatchers.IO) {
        Log.d(TAG, "Removing per-app proxy for UID $uid")

        if (uid in activeUids) {
            try {
                removeIptablesRule(uid)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove iptables rule for UID $uid: ${e.message}")
            }
            activeUids.remove(uid)
        }

        val config = perAppConfigs.remove(uid)
        healthMonitor.removePerAppConfig(uid)

        // Check if any other UIDs still use this proxy endpoint
        if (config != null) {
            val key = proxyKey(config)
            val stillUsed = perAppConfigs.values.any { proxyKey(it) == key }
            if (!stillUsed) {
                // No more UIDs use this proxy — kill the ipt2socks instance
                val port = proxyPortAssignments.remove(key)
                if (port != null) {
                    killIpt2socksOnPort(port)
                }
            }
        }

        // If no more active UIDs at all, mark engine as stopped
        if (activeUids.isEmpty()) {
            isRunning = false
            healthMonitor.stopMonitoring()
        }

        Log.d(TAG, "Per-app proxy removed for UID $uid. Remaining: ${activeUids.size}")
    }

    /**
     * Get the per-app proxy configuration for a specific UID.
     *
     * @param uid target application UID
     * @return proxy configuration for this UID, or null if not configured
     */
    fun getPerAppConfig(uid: Int): ProxyConfig? = perAppConfigs[uid]

    /**
     * Get all per-app proxy configurations.
     *
     * @return map of UID to proxy configuration
     */
    fun getAllPerAppConfigs(): Map<Int, ProxyConfig> = perAppConfigs.toMap()

    /**
     * Stop all per-app proxy routing and health monitoring.
     *
     * Removes all iptables rules, kills all ipt2socks instances, and stops
     * health monitoring. Clears all fail-closed DROP rules.
     */
    suspend fun stopAllPerAppProxies(): Unit = withContext(Dispatchers.IO) {
        Log.i(TAG, "Stopping all per-app proxies...")

        try {
            withTimeout(STOP_TIMEOUT_MS) {
                // Remove all iptables REDIRECT rules
                for (uid in activeUids.toList()) {
                    try {
                        removeIptablesRule(uid)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to remove rule for UID $uid: ${e.message}")
                    }
                }
                activeUids.clear()
                perAppConfigs.clear()

                // Kill all ipt2socks instances
                killAllIpt2socks()
                proxyPortAssignments.clear()
                nextAvailablePort = DEFAULT_LOCAL_PORT

                // Stop health monitoring and clear fail-closed rules
                healthMonitor.clearFailClosed()
                healthMonitor.stopMonitoring()

                isRunning = false
                Log.i(TAG, "All per-app proxies stopped")
            }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "Per-app proxy stop timed out, force killing...")
            forceKillIpt2socks()
            activeUids.clear()
            perAppConfigs.clear()
            proxyPortAssignments.clear()
            isRunning = false
        }
    }

    // ========================================================================
    // Command Building
    // ========================================================================

    /**
     * Build the ipt2socks command line for launching the relay process.
     *
     * Constructs arguments for:
     * - SOCKS5 mode: `-s host -p port -l localPort -R` (with optional `-u user -k pass` for auth)
     * - HTTP mode: `-s host -p port -l localPort -R -H`
     *
     * The command is formatted as a single shell command string suitable for
     * execution via tigerd's EXEC_SU handler.
     *
     * @param config proxy configuration
     * @param binaryPath absolute path to the ipt2socks binary
     * @return complete shell command string
     */
    internal fun buildIpt2socksCommand(config: ProxyConfig, binaryPath: String): String {
        val args = mutableListOf(
            binaryPath,
            "-s", config.host,
            "-p", config.port.toString(),
            "-l", localPort.toString(),
            "-R" // Enable TCP redirect mode (required for iptables REDIRECT)
        )

        when (config.type) {
            ProxyMode.SOCKS5 -> {
                // SOCKS5 mode (default for ipt2socks, no extra flag needed for basic SOCKS5)
                if (!config.username.isNullOrEmpty()) {
                    // SOCKS5 authentication (RFC 1929)
                    args.addAll(listOf("-u", config.username, "-k", config.password ?: ""))
                }
            }
            ProxyMode.HTTP -> {
                // HTTP proxy mode
                args.add("-H")
                if (!config.username.isNullOrEmpty()) {
                    // HTTP Basic auth credentials
                    args.addAll(listOf("-u", config.username, "-k", config.password ?: ""))
                }
            }
        }

        // Run in background (nohup + &) so tigerd doesn't block
        return "nohup ${args.joinToString(" ")} > /dev/null 2>&1 &"
    }

    // ========================================================================
    // iptables Rule Management
    // ========================================================================

    /**
     * Add an iptables nat/OUTPUT REDIRECT rule for a target UID.
     * Redirects all TCP traffic from the specified UID to the local ipt2socks port.
     */
    private fun addIptablesRule(uid: Int, config: ProxyConfig): Boolean {
        val proxyType = when (config.type) {
            ProxyMode.SOCKS5 -> ProxyType.PROXY_SOCKS5
            ProxyMode.HTTP -> ProxyType.PROXY_HTTP
        }

        val request = IptablesAddRequest.newBuilder()
            .setUid(uid)
            .setProxyHost("127.0.0.1")
            .setProxyPort(localPort)
            .setProxyType(proxyType)
            .setFailClosed(config.failClosed)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.IPTABLES_ADD)
            .setIptablesAdd(request)
            .build()

        val response = tigerdClient.send(command)
        return response.success
    }

    /**
     * Remove all iptables proxy rules for a given UID.
     */
    private fun removeIptablesRule(uid: Int): Boolean {
        val request = IptablesDelRequest.newBuilder()
            .setUid(uid)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.IPTABLES_DEL)
            .setIptablesDel(request)
            .build()

        val response = tigerdClient.send(command)
        return response.success
    }

    // ========================================================================
    // ipt2socks Process Management
    // ========================================================================

    /**
     * Kill the ipt2socks process gracefully via tigerd.
     * Sends SIGTERM first, then SIGKILL if the process doesn't exit.
     */
    private fun killIpt2socks() {
        try {
            val killCmd = ExecSuRequest.newBuilder()
                .setCommand("pkill -f ipt2socks; sleep 0.5; pkill -9 -f ipt2socks 2>/dev/null; true")
                .setTimeoutMs(2000)
                .build()

            val command = TigerdCommand.newBuilder()
                .setType(CmdType.EXEC_SU)
                .setExecSu(killCmd)
                .build()

            tigerdClient.send(command)
            Log.d(TAG, "ipt2socks kill command sent")
        } catch (e: Exception) {
            Log.w(TAG, "Error killing ipt2socks: ${e.message}")
        }
    }

    /**
     * Force kill ipt2socks immediately with SIGKILL.
     * Used when the graceful stop times out.
     */
    private fun forceKillIpt2socks() {
        try {
            val killCmd = ExecSuRequest.newBuilder()
                .setCommand("pkill -9 -f ipt2socks 2>/dev/null; true")
                .setTimeoutMs(1000)
                .build()

            val command = TigerdCommand.newBuilder()
                .setType(CmdType.EXEC_SU)
                .setExecSu(killCmd)
                .build()

            tigerdClient.send(command)
            Log.d(TAG, "ipt2socks force kill sent")
        } catch (e: Exception) {
            Log.w(TAG, "Error force killing ipt2socks: ${e.message}")
        }
    }

    // ========================================================================
    // Per-App Routing Internals
    // ========================================================================

    /**
     * Launch an ipt2socks instance for a specific proxy endpoint on a given local port.
     */
    private fun launchIpt2socksInstance(config: ProxyConfig, binaryPath: String, port: Int) {
        val ipt2socksCmd = buildIpt2socksCommandForPort(config, binaryPath, port)
        Log.d(TAG, "Launching ipt2socks on port $port: $ipt2socksCmd")

        val launchRequest = ExecSuRequest.newBuilder()
            .setCommand(ipt2socksCmd)
            .setWorkingDir(File(binaryPath).parent ?: "/data/local/tmp")
            .setTimeoutMs(0)
            .build()

        val launchCommand = TigerdCommand.newBuilder()
            .setType(CmdType.EXEC_SU)
            .setExecSu(launchRequest)
            .build()

        val response = tigerdClient.send(launchCommand)
        if (!response.success) {
            throw ProxyEngineException(
                "Failed to launch ipt2socks on port $port: ${response.errorMsg}"
            )
        }
    }

    /**
     * Build ipt2socks command for a specific local port.
     * Supports SOCKS5 RFC 1929 auth and HTTP Basic/Digest auth.
     */
    private fun buildIpt2socksCommandForPort(config: ProxyConfig, binaryPath: String, port: Int): String {
        val args = mutableListOf(
            binaryPath,
            "-s", config.host,
            "-p", config.port.toString(),
            "-l", port.toString(),
            "-R"
        )

        when (config.type) {
            ProxyMode.SOCKS5 -> {
                // SOCKS5 authentication (RFC 1929 username/password)
                if (config.hasAuth) {
                    args.addAll(listOf("-u", config.username!!, "-k", config.password ?: ""))
                }
            }
            ProxyMode.HTTP -> {
                args.add("-H")
                // HTTP Basic/Digest authentication
                if (config.hasAuth) {
                    args.addAll(listOf("-u", config.username!!, "-k", config.password ?: ""))
                }
            }
        }

        return "nohup ${args.joinToString(" ")} > /dev/null 2>&1 &"
    }

    /**
     * Add an iptables REDIRECT rule for a UID pointing to a specific local port.
     */
    private fun addIptablesRuleForPort(uid: Int, config: ProxyConfig, port: Int): Boolean {
        val proxyType = when (config.type) {
            ProxyMode.SOCKS5 -> ProxyType.PROXY_SOCKS5
            ProxyMode.HTTP -> ProxyType.PROXY_HTTP
        }

        val request = IptablesAddRequest.newBuilder()
            .setUid(uid)
            .setProxyHost("127.0.0.1")
            .setProxyPort(port)
            .setProxyType(proxyType)
            .setFailClosed(config.failClosed)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.IPTABLES_ADD)
            .setIptablesAdd(request)
            .build()

        val response = tigerdClient.send(command)
        return response.success
    }

    /**
     * Assign a local port for a proxy endpoint.
     * Returns existing assignment if the proxy is already known, otherwise allocates a new port.
     */
    private fun assignLocalPort(proxyKey: String): Int {
        return proxyPortAssignments.getOrPut(proxyKey) {
            val port = nextAvailablePort
            nextAvailablePort++
            port
        }
    }

    /**
     * Generate a unique key for a proxy configuration based on host:port.
     */
    private fun proxyKey(config: ProxyConfig): String = "${config.host}:${config.port}"

    /**
     * Check if an ipt2socks instance is running on a specific port.
     * Uses `ss` or `netstat` to check if the port is in LISTEN state.
     */
    private fun isIpt2socksRunningOnPort(port: Int): Boolean {
        return try {
            val cmd = ExecSuRequest.newBuilder()
                .setCommand("ss -tlnp | grep ':$port ' | grep -q ipt2socks")
                .setTimeoutMs(2000)
                .build()

            val command = TigerdCommand.newBuilder()
                .setType(CmdType.EXEC_SU)
                .setExecSu(cmd)
                .build()

            val response = tigerdClient.send(command)
            response.success
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Kill an ipt2socks instance running on a specific port.
     */
    private fun killIpt2socksOnPort(port: Int) {
        try {
            val cmd = ExecSuRequest.newBuilder()
                .setCommand("pkill -f 'ipt2socks.*-l $port'; sleep 0.3; pkill -9 -f 'ipt2socks.*-l $port' 2>/dev/null; true")
                .setTimeoutMs(2000)
                .build()

            val command = TigerdCommand.newBuilder()
                .setType(CmdType.EXEC_SU)
                .setExecSu(cmd)
                .build()

            tigerdClient.send(command)
            Log.d(TAG, "ipt2socks on port $port killed")
        } catch (e: Exception) {
            Log.w(TAG, "Error killing ipt2socks on port $port: ${e.message}")
        }
    }

    /**
     * Kill all ipt2socks instances.
     */
    private fun killAllIpt2socks() {
        try {
            val cmd = ExecSuRequest.newBuilder()
                .setCommand("pkill -f ipt2socks; sleep 0.5; pkill -9 -f ipt2socks 2>/dev/null; true")
                .setTimeoutMs(2000)
                .build()

            val command = TigerdCommand.newBuilder()
                .setType(CmdType.EXEC_SU)
                .setExecSu(cmd)
                .build()

            tigerdClient.send(command)
            Log.d(TAG, "All ipt2socks instances killed")
        } catch (e: Exception) {
            Log.w(TAG, "Error killing all ipt2socks: ${e.message}")
        }
    }

    // ========================================================================
    // Utility
    // ========================================================================

    /**
     * Get the absolute path to the deployed ipt2socks binary.
     */
    fun getIpt2socksPath(): String {
        return File(File(context.filesDir, BIN_DIR), IPT2SOCKS_BINARY).absolutePath
    }

    /**
     * Check if the deployed binary version matches the current app version.
     */
    private fun isVersionCurrent(versionFile: File, currentVersion: Long): Boolean {
        if (!versionFile.exists()) return false
        return try {
            versionFile.readText().trim().toLong() == currentVersion
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Get the current app version code for binary versioning.
     */
    private fun getAppVersionCode(): Long {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                packageInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                packageInfo.versionCode.toLong()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get app version code", e)
            0L
        }
    }
}
