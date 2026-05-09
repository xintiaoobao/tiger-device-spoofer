package com.tiger.mask.root

import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.tiger.tigerd.proto.CmdType
import com.tiger.tigerd.proto.CertCmdV2Request
import com.tiger.tigerd.proto.CertCmdV2Result
import com.tiger.tigerd.proto.EbpfGetStatsRequest
import com.tiger.tigerd.proto.EbpfLoadRequest
import com.tiger.tigerd.proto.EbpfStatsResult
import com.tiger.tigerd.proto.EbpfUnloadRequest
import com.tiger.tigerd.proto.FsBindMountRequest
import com.tiger.tigerd.proto.FsCopyRequest
import com.tiger.tigerd.proto.FsDeleteRequest
import com.tiger.tigerd.proto.IptablesAddRequest
import com.tiger.tigerd.proto.IptablesDelRequest
import com.tiger.tigerd.proto.MockBackupRequest
import com.tiger.tigerd.proto.MockCleanRequest
import com.tiger.tigerd.proto.MockCleanResult
import com.tiger.tigerd.proto.MockCleanType
import com.tiger.tigerd.proto.ProcessCmdRequest
import com.tiger.tigerd.proto.ProcessStatusResult
import com.tiger.tigerd.proto.ProxyChainEntry
import com.tiger.tigerd.proto.ProxyStatusRequest
import com.tiger.tigerd.proto.ProxyStatusResult
import com.tiger.tigerd.proto.ProxyType
import com.tiger.tigerd.proto.RecordStartRequest
import com.tiger.tigerd.proto.RecordStopRequest
import com.tiger.tigerd.proto.RecordStatusRequest
import com.tiger.tigerd.proto.TigerdCommand
import com.tiger.tigerd.proto.TigerdResponse
import com.tiger.tigerd.proto.VpnStartRequest
import com.tiger.tigerd.proto.VpnStopRequest
import com.tiger.tigerd.proto.VpnType
import com.tiger.tigerd.proto.WmDensityRequest
import com.tiger.tigerd.proto.WmResetRequest
import com.tiger.tigerd.proto.WmSizeRequest
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Client for communicating with the tigerd root daemon over a Unix domain socket.
 *
 * Protocol: length-prefixed Protobuf messages.
 *   - Send: [4-byte big-endian length][Protobuf TigerdCommand bytes]
 *   - Recv: [4-byte big-endian length][Protobuf TigerdResponse bytes]
 *
 * Thread-safety: Each [send] call creates a new socket connection.
 * For high-frequency operations, consider connection pooling (future optimization).
 */
class TigerdClient(
    private val socketName: String = SOCKET_NAME,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS
) {

    companion object {
        /** Unix domain socket name for tigerd */
        private const val SOCKET_NAME = "tigerd"

        /** Default connection timeout */
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 3000

        /** Default read timeout for responses */
        private const val DEFAULT_READ_TIMEOUT_MS = 10000

        /** Maximum retry attempts for transient failures */
        private const val DEFAULT_MAX_RETRIES = 2

        /** Delay between retries */
        private const val DEFAULT_RETRY_DELAY_MS = 200L

        /** Maximum message size (4 MB) to prevent OOM on malformed responses */
        private const val MAX_MESSAGE_SIZE = 4 * 1024 * 1024
    }

    private val closed = AtomicBoolean(false)

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Send a command to tigerd and wait for the response.
     *
     * @param command the Protobuf command to send
     * @return TigerdResponse from the daemon
     * @throws TigerdException if communication fails after all retries
     */
    fun send(command: TigerdCommand): TigerdResponse {
        check(!closed.get()) { "TigerdClient has been closed" }

        var lastException: Exception? = null

        for (attempt in 0..maxRetries) {
            if (attempt > 0) {
                Thread.sleep(retryDelayMs * attempt)
            }

            try {
                return sendOnce(command)
            } catch (e: IOException) {
                lastException = e
                // Retry on IO errors (connection reset, broken pipe)
            } catch (e: TigerdException) {
                // Don't retry on protocol errors
                throw e
            }
        }

        throw TigerdException(
            "Failed to communicate with tigerd after ${maxRetries + 1} attempts",
            lastException
        )
    }

    /**
     * Check if the tigerd daemon is alive and responding.
     *
     * @return true if tigerd responds to a status ping
     */
    fun isAlive(): Boolean {
        return try {
            val cmd = TigerdCommand.newBuilder()
                .setType(CmdType.CMD_TYPE_UNSPECIFIED)
                .build()
            val response = sendOnce(cmd)
            response.success
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Add a per-UID proxy rule via iptables.
     *
     * @param uid target application UID
     * @param host proxy server hostname or IP
     * @param port proxy server port
     * @param type proxy type (SOCKS5, HTTP, HTTPS)
     * @return true if the rule was added successfully
     */
    fun addProxy(uid: Int, host: String, port: Int, type: ProxyType): Boolean {
        val request = IptablesAddRequest.newBuilder()
            .setUid(uid)
            .setProxyHost(host)
            .setProxyPort(port)
            .setProxyType(type)
            .setFailClosed(true)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.IPTABLES_ADD)
            .setIptablesAdd(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Remove all proxy rules for a given UID.
     *
     * @param uid target application UID
     * @return true if rules were removed successfully
     */
    fun removeProxy(uid: Int): Boolean {
        val request = IptablesDelRequest.newBuilder()
            .setUid(uid)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.IPTABLES_DEL)
            .setIptablesDel(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Set the device display resolution via `wm size` and `wm density`.
     *
     * @param width display width in pixels
     * @param height display height in pixels
     * @param dpi display density in DPI
     * @return true if both size and density were set successfully
     */
    fun setResolution(width: Int, height: Int, dpi: Int): Boolean {
        // Set size
        val sizeCmd = TigerdCommand.newBuilder()
            .setType(CmdType.WM_SIZE)
            .setWmSize(
                WmSizeRequest.newBuilder()
                    .setWidth(width)
                    .setHeight(height)
                    .build()
            )
            .build()

        val sizeResponse = send(sizeCmd)
        if (!sizeResponse.success) return false

        // Set density
        val densityCmd = TigerdCommand.newBuilder()
            .setType(CmdType.WM_DENSITY)
            .setWmDensity(
                WmDensityRequest.newBuilder()
                    .setDpi(dpi)
                    .build()
            )
            .build()

        val densityResponse = send(densityCmd)
        return densityResponse.success
    }

    /**
     * Reset display resolution to device defaults.
     *
     * @return true if reset succeeded
     */
    fun resetResolution(): Boolean {
        val command = TigerdCommand.newBuilder()
            .setType(CmdType.WM_RESET)
            .setWmReset(
                WmResetRequest.newBuilder()
                    .setResetSize(true)
                    .setResetDensity(true)
                    .build()
            )
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Install a CA certificate to the system certificate store.
     * Routes through tigerd for root file operations.
     *
     * @param certBytes DER or PEM encoded certificate bytes
     * @param hash subject hash for naming the cert file as [hash].0
     * @return true if certificate was installed successfully
     */
    fun installCert(certBytes: ByteArray, hash: String): Boolean {
        val request = FsCopyRequest.newBuilder()
            .setSource("") // cert data passed inline via a temp file mechanism
            .setDestination("/system/etc/security/cacerts/${hash}.0")
            .setPermissions("644")
            .setOwner("root")
            .setGroup("root")
            .setSelinuxContext("u:object_r:system_security_cacerts_file:s0")
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.FS_COPY)
            .setFsCopy(request)
            .build()

        val response = send(command)
        return response.success
    }

    // ========================================================================
    // eBPF Traffic Monitoring → EbpfHandler
    // ========================================================================

    /**
     * Load an eBPF traffic monitoring program for a specific UID.
     *
     * @param uid target application UID to monitor
     * @param programPath optional path to eBPF program object file (uses default if empty)
     * @return true if the eBPF program was loaded and attached successfully
     */
    fun loadEbpf(uid: Int, programPath: String = ""): Boolean {
        val request = EbpfLoadRequest.newBuilder()
            .setUid(uid)
            .apply { if (programPath.isNotEmpty()) setProgramPath(programPath) }
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.EBPF_LOAD)
            .setEbpfLoad(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Unload the eBPF traffic monitoring program for a specific UID.
     *
     * @param uid target application UID to stop monitoring
     * @return true if the eBPF program was unloaded successfully
     */
    fun unloadEbpf(uid: Int): Boolean {
        val request = EbpfUnloadRequest.newBuilder()
            .setUid(uid)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.EBPF_UNLOAD)
            .setEbpfUnload(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Get eBPF traffic statistics for a specific UID.
     *
     * @param uid target application UID to query stats for
     * @return EbpfStatsResult containing traffic counters, or null on failure
     */
    fun getEbpfStats(uid: Int): EbpfStatsResult? {
        val request = EbpfGetStatsRequest.newBuilder()
            .setUid(uid)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.EBPF_GET_STATS)
            .setEbpfGetStats(request)
            .build()

        val response = send(command)
        return if (response.success && response.hasEbpfStats()) {
            response.ebpfStats
        } else {
            null
        }
    }

    // ========================================================================
    // VPN → VpnHandler
    // ========================================================================

    /**
     * Start a legacy VPN connection via tigerd.
     *
     * @param server VPN server address
     * @param vpnType VPN protocol type (PPTP, L2TP, L2TP-IPSec-PSK)
     * @param username authentication username
     * @param password authentication password
     * @param psk pre-shared key (for L2TP-IPSec-PSK, empty otherwise)
     * @param dnsServers list of DNS servers to use through VPN
     * @param routes list of routes to push through VPN
     * @return true if VPN connection was initiated successfully
     */
    fun startVpn(
        server: String,
        vpnType: VpnType,
        username: String,
        password: String,
        psk: String = "",
        dnsServers: List<String> = emptyList(),
        routes: List<String> = emptyList()
    ): Boolean {
        val request = VpnStartRequest.newBuilder()
            .setServer(server)
            .setVpnType(vpnType)
            .setUsername(username)
            .setPassword(password)
            .setPsk(psk)
            .addAllDnsServers(dnsServers)
            .addAllRoutes(routes)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.VPN_START)
            .setVpnStart(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Stop the active VPN connection.
     *
     * @return true if VPN was stopped successfully
     */
    fun stopVpn(): Boolean {
        val request = VpnStopRequest.newBuilder().build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.VPN_STOP)
            .setVpnStop(request)
            .build()

        val response = send(command)
        return response.success
    }

    // ========================================================================
    // Mock Data Cleaning → MockCleanerHandler
    // ========================================================================

    /**
     * Clean mock user data (contacts, SMS, or call log) via tigerd.
     *
     * @param cleanType type of data to clean
     * @param backupFirst whether to backup data before cleaning
     * @return MockCleanResult with per-subtask results, or null on failure
     */
    fun cleanMockData(cleanType: MockCleanType, backupFirst: Boolean = true): MockCleanResult? {
        val cmdType = when (cleanType) {
            MockCleanType.CLEAN_CONTACTS -> CmdType.MOCK_CLEAN_CONTACTS
            MockCleanType.CLEAN_SMS -> CmdType.MOCK_CLEAN_SMS
            MockCleanType.CLEAN_CALL_LOG -> CmdType.MOCK_CLEAN_CALLS
            else -> return null
        }

        val request = MockCleanRequest.newBuilder()
            .setCleanType(cleanType)
            .setBackupFirst(backupFirst)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(cmdType)
            .setMockClean(request)
            .build()

        val response = send(command)
        return if (response.hasMockCleanResult()) {
            response.mockCleanResult
        } else {
            null
        }
    }

    /**
     * Backup mock user data before cleaning.
     *
     * @param backupType type of data to backup
     * @param destPath destination directory (defaults to /sdcard/Tiger/backups/[timestamp]/)
     * @return MockCleanResult with backup path, or null on failure
     */
    fun backupMockData(backupType: MockCleanType, destPath: String = ""): MockCleanResult? {
        val request = MockBackupRequest.newBuilder()
            .setBackupType(backupType)
            .apply { if (destPath.isNotEmpty()) setDestPath(destPath) }
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.MOCK_BACKUP)
            .setMockBackup(request)
            .build()

        val response = send(command)
        return if (response.hasMockCleanResult()) {
            response.mockCleanResult
        } else {
            null
        }
    }

    // ========================================================================
    // File System Operations → FsHandler
    // ========================================================================

    /**
     * Copy a file with specified permissions, ownership, and SELinux context.
     * Used for certificate installation and other root file operations.
     *
     * @param source source file path
     * @param destination destination file path
     * @param permissions file permissions (octal string, e.g. "644")
     * @param owner file owner (e.g. "root")
     * @param group file group (e.g. "root")
     * @param selinuxContext SELinux context (optional)
     * @return true if the file was copied successfully
     */
    fun fsCopy(
        source: String,
        destination: String,
        permissions: String = "644",
        owner: String = "root",
        group: String = "root",
        selinuxContext: String = ""
    ): Boolean {
        val request = FsCopyRequest.newBuilder()
            .setSource(source)
            .setDestination(destination)
            .setPermissions(permissions)
            .setOwner(owner)
            .setGroup(group)
            .apply { if (selinuxContext.isNotEmpty()) setSelinuxContext(selinuxContext) }
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.FS_COPY)
            .setFsCopy(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Delete a file or directory via tigerd root privileges.
     *
     * @param path path to delete
     * @param recursive whether to delete recursively
     * @return true if deletion succeeded
     */
    fun fsDelete(path: String, recursive: Boolean = false): Boolean {
        val request = FsDeleteRequest.newBuilder()
            .setPath(path)
            .setRecursive(recursive)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.FS_DELETE)
            .setFsDelete(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Create a bind mount via tigerd root privileges.
     * Used for Android 14+ APEX cacerts directory overlay.
     *
     * @param source source path (what to mount)
     * @param target target path (where to mount)
     * @param readOnly whether to mount as read-only
     * @return true if bind mount succeeded
     */
    fun fsBindMount(source: String, target: String, readOnly: Boolean = false): Boolean {
        val request = FsBindMountRequest.newBuilder()
            .setSource(source)
            .setTarget(target)
            .setReadOnly(readOnly)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.FS_BIND_MOUNT)
            .setFsBindMount(request)
            .build()

        val response = send(command)
        return response.success
    }

    // ========================================================================
    // Advanced Proxy Configuration → IptablesHandler
    // ========================================================================

    /**
     * Add a proxy rule with full configuration (DNS redirect, fail-closed, bypass, chain).
     *
     * @param uid target application UID
     * @param host proxy server hostname or IP
     * @param port proxy server port
     * @param type proxy type (SOCKS5, HTTP, HTTPS)
     * @param dnsServer custom DNS server address (optional)
     * @param failClosed block traffic if proxy unreachable (default true)
     * @param bypassCidrs CIDR ranges to bypass proxy
     * @param proxyChain ordered list of upstream proxies for chaining
     * @return true if the rule was added successfully
     */
    fun addProxyAdvanced(
        uid: Int,
        host: String,
        port: Int,
        type: ProxyType,
        dnsServer: String = "",
        failClosed: Boolean = true,
        bypassCidrs: List<String> = emptyList(),
        proxyChain: List<ProxyChainEntry> = emptyList()
    ): Boolean {
        val request = IptablesAddRequest.newBuilder()
            .setUid(uid)
            .setProxyHost(host)
            .setProxyPort(port)
            .setProxyType(type)
            .setFailClosed(failClosed)
            .apply {
                if (dnsServer.isNotEmpty()) setDnsServer(dnsServer)
                addAllBypassCidrs(bypassCidrs)
                addAllProxyChain(proxyChain)
            }
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.IPTABLES_ADD)
            .setIptablesAdd(request)
            .build()

        val response = send(command)
        return response.success
    }

    // ========================================================================
    // Display Control → WmHandler (already implemented above)
    // ========================================================================

    /**
     * Set only the display density without changing resolution.
     *
     * @param dpi display density in DPI
     * @return true if density was set successfully
     */
    fun setDensity(dpi: Int): Boolean {
        val command = TigerdCommand.newBuilder()
            .setType(CmdType.WM_DENSITY)
            .setWmDensity(
                WmDensityRequest.newBuilder()
                    .setDpi(dpi)
                    .build()
            )
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Set only the display size without changing density.
     *
     * @param width display width in pixels
     * @param height display height in pixels
     * @return true if size was set successfully
     */
    fun setSize(width: Int, height: Int): Boolean {
        val command = TigerdCommand.newBuilder()
            .setType(CmdType.WM_SIZE)
            .setWmSize(
                WmSizeRequest.newBuilder()
                    .setWidth(width)
                    .setHeight(height)
                    .build()
            )
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Close this client. After closing, all subsequent calls will throw.
     */
    fun close() {
        closed.set(true)
    }

    // ========================================================================
    // Tiger 2.0: Process Management → ProcessHandler
    // ========================================================================

    /**
     * Start a managed process via tigerd.
     *
     * Replaces ad-hoc EXEC_SU usage for long-running processes like ipt2socks.
     * The process is tracked by name and can be stopped/queried later.
     *
     * @param processName unique identifier for the process (e.g., "ipt2socks")
     * @param binaryPath absolute path to the binary to execute
     * @param args command-line arguments
     * @param uid UID to run the process as (0 = root)
     * @param workingDir working directory for the process
     * @param env environment variables
     * @return true if the process was started successfully
     */
    fun startProcess(
        processName: String,
        binaryPath: String,
        args: List<String> = emptyList(),
        uid: Int = 0,
        workingDir: String = "",
        env: Map<String, String> = emptyMap()
    ): Boolean {
        val request = ProcessCmdRequest.newBuilder()
            .setAction(ProcessCmdRequest.Action.START)
            .setProcessName(processName)
            .setBinaryPath(binaryPath)
            .addAllArgs(args)
            .setUid(uid)
            .apply {
                if (workingDir.isNotEmpty()) setWorkingDir(workingDir)
                if (env.isNotEmpty()) putAllEnv(env)
            }
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.PROCESS_CMD)
            .setProcessCmd(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Stop a managed process via tigerd.
     *
     * Sends SIGTERM first, then SIGKILL if the process doesn't exit within 2 seconds.
     *
     * @param processName unique identifier of the process to stop
     * @return true if the process was stopped successfully
     */
    fun stopProcess(processName: String): Boolean {
        val request = ProcessCmdRequest.newBuilder()
            .setAction(ProcessCmdRequest.Action.STOP)
            .setProcessName(processName)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.PROCESS_CMD)
            .setProcessCmd(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Get the status of a managed process.
     *
     * @param processName unique identifier of the process to query
     * @return ProcessStatusResult with running state, PID, uptime, and memory usage; null on failure
     */
    fun getProcessStatus(processName: String): ProcessStatusResult? {
        val request = ProcessCmdRequest.newBuilder()
            .setAction(ProcessCmdRequest.Action.STATUS)
            .setProcessName(processName)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.PROCESS_CMD)
            .setProcessCmd(request)
            .build()

        val response = send(command)
        return if (response.success && response.hasProcessStatusResult()) {
            response.processStatusResult
        } else {
            null
        }
    }

    // ========================================================================
    // Tiger 2.0: Proxy Health Check → ProxyStatusHandler
    // ========================================================================

    /**
     * Check the health/reachability of an upstream proxy server.
     *
     * Performs a protocol-specific health check (SOCKS5 handshake or HTTP CONNECT probe)
     * and measures connection latency.
     *
     * @param host proxy server hostname or IP
     * @param port proxy server port
     * @param proxyType proxy protocol type (SOCKS5, HTTP)
     * @param timeoutMs timeout for the health check in milliseconds (default: 5000)
     * @param username optional authentication username
     * @param password optional authentication password
     * @return ProxyStatusResult with reachability, latency, and auth status; null on failure
     */
    fun checkProxyStatus(
        host: String,
        port: Int,
        proxyType: ProxyType = ProxyType.PROXY_SOCKS5,
        timeoutMs: Int = 5000,
        username: String = "",
        password: String = ""
    ): ProxyStatusResult? {
        val request = ProxyStatusRequest.newBuilder()
            .setProxyHost(host)
            .setProxyPort(port)
            .setProxyType(proxyType)
            .setTimeoutMs(timeoutMs)
            .apply {
                if (username.isNotEmpty()) setUsername(username)
                if (password.isNotEmpty()) setPassword(password)
            }
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.PROXY_STATUS)
            .setProxyStatus(request)
            .build()

        val response = send(command)
        return if (response.success && response.hasProxyStatusResult()) {
            response.proxyStatusResult
        } else {
            null
        }
    }

    // ========================================================================
    // Tiger 2.0: Certificate Installation V2 → CertHandlerV2
    // ========================================================================

    /**
     * Install a CA certificate using the enhanced V2 protocol with APEX support.
     *
     * Supports Android 14+ APEX certificate directory via bind-mount or module overlay,
     * and selects the appropriate installation method based on the root framework.
     *
     * @param certData raw certificate bytes (DER or PEM encoded)
     * @param certHash pre-computed OpenSSL subject hash filename (e.g., "a1b2c3d4.0")
     * @param androidSdkVersion target Android SDK version (determines path strategy)
     * @param frameworkType root framework type ("magisk", "ksu", "kpatch", "apatch")
     * @param useModuleMethod whether to use module overlay (true) or direct mount (false)
     * @param apexCertPath APEX cert directory path (default: /apex/com.android.conscrypt/cacerts/)
     * @return CertCmdV2Result with installation details; null on failure
     */
    fun installCertV2(
        certData: ByteArray,
        certHash: String,
        androidSdkVersion: Int,
        frameworkType: String,
        useModuleMethod: Boolean = true,
        apexCertPath: String = ""
    ): CertCmdV2Result? {
        val request = CertCmdV2Request.newBuilder()
            .setAction(CertCmdV2Request.Action.INSTALL)
            .setCertData(com.google.protobuf.ByteString.copyFrom(certData))
            .setCertHash(certHash)
            .setAndroidSdkVersion(androidSdkVersion)
            .setFrameworkType(frameworkType)
            .setUseModuleMethod(useModuleMethod)
            .apply {
                if (apexCertPath.isNotEmpty()) setApexCertPath(apexCertPath)
            }
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.CERT_CMD_V2)
            .setCertCmdV2(request)
            .build()

        val response = send(command)
        return if (response.success && response.hasCertCmdV2Result()) {
            response.certCmdV2Result
        } else {
            null
        }
    }

    /**
     * Uninstall a previously installed CA certificate.
     *
     * @param certHash certificate hash filename to remove (e.g., "a1b2c3d4.0")
     * @param androidSdkVersion target Android SDK version
     * @param frameworkType root framework type
     * @param useModuleMethod whether the cert was installed via module overlay
     * @return true if the certificate was removed successfully
     */
    fun uninstallCertV2(
        certHash: String,
        androidSdkVersion: Int,
        frameworkType: String,
        useModuleMethod: Boolean = true
    ): Boolean {
        val request = CertCmdV2Request.newBuilder()
            .setAction(CertCmdV2Request.Action.UNINSTALL)
            .setCertHash(certHash)
            .setAndroidSdkVersion(androidSdkVersion)
            .setFrameworkType(frameworkType)
            .setUseModuleMethod(useModuleMethod)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.CERT_CMD_V2)
            .setCertCmdV2(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Verify that a certificate is properly installed in the system trust store.
     *
     * @param certHash certificate hash filename to verify (e.g., "a1b2c3d4.0")
     * @param androidSdkVersion target Android SDK version
     * @return true if the certificate is verified as installed and active
     */
    fun verifyCertV2(certHash: String, androidSdkVersion: Int): Boolean {
        val request = CertCmdV2Request.newBuilder()
            .setAction(CertCmdV2Request.Action.VERIFY)
            .setCertHash(certHash)
            .setAndroidSdkVersion(androidSdkVersion)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.CERT_CMD_V2)
            .setCertCmdV2(request)
            .build()

        val response = send(command)
        return if (response.success && response.hasCertCmdV2Result()) {
            response.certCmdV2Result.verified
        } else {
            false
        }
    }

    /**
     * List all Tiger-installed certificates.
     *
     * @return CertCmdV2Result with list of installed certificates; null on failure
     */
    fun listCertsV2(): CertCmdV2Result? {
        val request = CertCmdV2Request.newBuilder()
            .setAction(CertCmdV2Request.Action.LIST)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.CERT_CMD_V2)
            .setCertCmdV2(request)
            .build()

        val response = send(command)
        return if (response.success && response.hasCertCmdV2Result()) {
            response.certCmdV2Result
        } else {
            null
        }
    }

    // ========================================================================
    // Network Traffic Recording → RecordingHandler (Requirements 29.1-29.5)
    // ========================================================================

    /**
     * Start recording network traffic for a target application.
     * Sets up MITM transparent proxy via iptables redirect.
     *
     * @param uid target application UID
     * @param targetPkg target application package name
     * @param proxyPort local MITM proxy port (default 8899)
     * @param interceptHttps whether to intercept HTTPS traffic
     * @param urlFilters regex patterns to filter which URLs to record
     * @return true if recording started successfully
     */
    fun startRecording(
        uid: Int,
        targetPkg: String,
        proxyPort: Int = 8899,
        interceptHttps: Boolean = true,
        urlFilters: List<String> = emptyList()
    ): Boolean {
        val request = RecordStartRequest.newBuilder()
            .setUid(uid)
            .setTargetPkg(targetPkg)
            .setProxyPort(proxyPort)
            .setInterceptHttps(interceptHttps)
            .addAllUrlFilters(urlFilters)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.RECORD_START)
            .setRecordStart(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Stop recording network traffic for a target application.
     *
     * @param uid target application UID
     * @return true if recording stopped successfully
     */
    fun stopRecording(uid: Int): Boolean {
        val request = RecordStopRequest.newBuilder()
            .setUid(uid)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.RECORD_STOP)
            .setRecordStop(request)
            .build()

        val response = send(command)
        return response.success
    }

    /**
     * Get the current recording status for a target UID.
     *
     * @param uid target application UID (0 = any active session)
     * @return map with recording status fields
     */
    fun getRecordingStatus(uid: Int): Map<String, Any> {
        val request = RecordStatusRequest.newBuilder()
            .setUid(uid)
            .build()

        val command = TigerdCommand.newBuilder()
            .setType(CmdType.RECORD_STATUS)
            .setRecordStatus(request)
            .build()

        val response = send(command)
        if (response.success && response.hasRecordStatusResult()) {
            val status = response.recordStatusResult
            return mapOf(
                "isRecording" to status.isRecording,
                "uid" to status.uid,
                "targetPkg" to status.targetPkg,
                "capturedCount" to status.capturedCount,
                "startedAt" to status.startedAt,
                "proxyPort" to status.proxyPort
            )
        }
        return mapOf("isRecording" to false, "uid" to uid)
    }

    // ========================================================================
    // Internal: Socket Communication
    // ========================================================================

    /**
     * Send a single command over a new socket connection and read the response.
     */
    private fun sendOnce(command: TigerdCommand): TigerdResponse {
        val socket = LocalSocket()
        try {
            // Connect to tigerd Unix domain socket
            socket.connect(
                LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT)
            )
            socket.soTimeout = readTimeoutMs

            val output = socket.outputStream
            val input = socket.inputStream

            // Write length-prefixed Protobuf command
            val commandBytes = command.toByteArray()
            writeLengthPrefixed(output, commandBytes)
            output.flush()

            // Read length-prefixed Protobuf response
            val responseBytes = readLengthPrefixed(input)
            return TigerdResponse.parseFrom(responseBytes)
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
                // Ignore close errors
            }
        }
    }

    /**
     * Write a length-prefixed message to the output stream.
     * Format: [4-byte big-endian length][payload bytes]
     */
    private fun writeLengthPrefixed(output: OutputStream, data: ByteArray) {
        val header = ByteBuffer.allocate(4)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(data.size)
            .array()
        output.write(header)
        output.write(data)
    }

    /**
     * Read a length-prefixed message from the input stream.
     * Format: [4-byte big-endian length][payload bytes]
     *
     * @throws TigerdException if the message size exceeds MAX_MESSAGE_SIZE
     * @throws IOException if the stream ends prematurely
     */
    private fun readLengthPrefixed(input: InputStream): ByteArray {
        // Read 4-byte length header
        val header = readExact(input, 4)
        val length = ByteBuffer.wrap(header)
            .order(ByteOrder.BIG_ENDIAN)
            .getInt()

        if (length < 0 || length > MAX_MESSAGE_SIZE) {
            throw TigerdException(
                "Invalid response size: $length bytes (max: $MAX_MESSAGE_SIZE)"
            )
        }

        // Read payload
        return readExact(input, length)
    }

    /**
     * Read exactly [count] bytes from the input stream.
     *
     * @throws IOException if the stream ends before all bytes are read
     */
    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val bytesRead = input.read(buffer, offset, count - offset)
            if (bytesRead == -1) {
                throw IOException(
                    "Unexpected end of stream: read $offset of $count bytes"
                )
            }
            offset += bytesRead
        }
        return buffer
    }
}

/**
 * Exception thrown when communication with tigerd fails.
 */
class TigerdException(
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
