package com.tiger.tigerd.handlers

import com.tiger.tigerd.ShellExecutor
import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*

/**
 * IptablesHandler — Manages per-UID iptables proxy rules.
 *
 * Creates a dedicated TIGER_PROXY chain for clean rule management.
 * Supports SOCKS5 (via ipt2socks), HTTP/HTTPS (via REDIRECT), DNS redirect,
 * fail-closed mode, proxy chains, and bypass lists.
 *
 * Chain structure:
 *   OUTPUT → TIGER_PROXY → per-UID sub-chains (TIGER_UID_{uid})
 *
 * Requirements: 7.1, 7.2, 7.3, 7.4, 7.5, 7.6, 7.9
 */
object IptablesHandler {

    private const val TAG = "IptablesHandler"
    private const val CHAIN_MAIN = "TIGER_PROXY"
    private const val IPT2SOCKS_BIN = "/data/adb/tiger/ipt2socks"
    private const val IPT2SOCKS_PID_DIR = "/data/adb/tiger/run"

    // Local ports allocated for ipt2socks instances (per-UID)
    private const val LOCAL_PORT_BASE = 10800

    // Track active proxy configurations
    private val activeProxies = mutableMapOf<Int, ProxyState>()

    private data class ProxyState(
        val uid: Int,
        val proxyType: ProxyType,
        val localPort: Int,
        val ipt2socksProcess: Process? = null
    )

    /**
     * Initialize the TIGER_PROXY chain if not already present.
     */
    private fun ensureChainExists() {
        // Create main chain if it doesn't exist
        ShellExecutor.iptables("-N $CHAIN_MAIN 2>/dev/null")
        // Ensure OUTPUT jumps to our chain (idempotent check)
        val check = ShellExecutor.iptables("-C OUTPUT -j $CHAIN_MAIN 2>/dev/null")
        if (!check.success) {
            ShellExecutor.iptables("-I OUTPUT -j $CHAIN_MAIN")
        }
        // Same for nat table
        ShellExecutor.iptables("-t nat -N $CHAIN_MAIN 2>/dev/null")
        val natCheck = ShellExecutor.iptables("-t nat -C OUTPUT -j $CHAIN_MAIN 2>/dev/null")
        if (!natCheck.success) {
            ShellExecutor.iptables("-t nat -I OUTPUT -j $CHAIN_MAIN")
        }
    }

    /**
     * Add proxy rules for a specific UID.
     */
    fun add(request: IptablesAddRequest): TigerdResponse {
        val uid = request.uid
        if (uid <= 0) {
            return TigerdMain.errorResponse("Invalid UID: $uid")
        }

        TigerdMain.log("$TAG: Adding proxy rules for UID=$uid, type=${request.proxyType}")

        ensureChainExists()

        // Remove existing rules for this UID first (clean slate)
        removeRulesForUid(uid)

        val uidChain = "TIGER_UID_$uid"
        val localPort = LOCAL_PORT_BASE + (uid % 1000)

        // Create per-UID chain
        ShellExecutor.iptables("-t nat -N $uidChain 2>/dev/null")

        // Add bypass rules first (traffic to these CIDRs skips proxy)
        for (cidr in request.bypassCidrsList) {
            ShellExecutor.iptables("-t nat -A $uidChain -d $cidr -j RETURN")
        }

        return when (request.proxyType) {
            ProxyType.PROXY_SOCKS5 -> addSocks5Proxy(request, uid, uidChain, localPort)
            ProxyType.PROXY_HTTP, ProxyType.PROXY_HTTPS -> addHttpProxy(request, uid, uidChain, localPort)
            else -> TigerdMain.errorResponse("Unsupported proxy type: ${request.proxyType}")
        }
    }

    /**
     * SOCKS5 proxy: start ipt2socks, redirect UID traffic to local port.
     */
    private fun addSocks5Proxy(
        request: IptablesAddRequest,
        uid: Int,
        uidChain: String,
        localPort: Int
    ): TigerdResponse {
        // Ensure ipt2socks binary exists
        if (!ShellExecutor.binaryExists(IPT2SOCKS_BIN) &&
            !java.io.File(IPT2SOCKS_BIN).exists()) {
            return TigerdMain.errorResponse("ipt2socks binary not found at $IPT2SOCKS_BIN")
        }

        // Create PID directory
        ShellExecutor.exec("mkdir -p $IPT2SOCKS_PID_DIR")

        // Start ipt2socks process for this UID
        val ipt2socksCmd = buildString {
            append("$IPT2SOCKS_BIN")
            append(" -s ${request.proxyHost}")
            append(" -p ${request.proxyPort}")
            append(" -l $localPort")
            append(" -R") // TCP redirect mode
            // Handle proxy chain (use first entry as upstream for ipt2socks)
            if (request.proxyChainCount > 0) {
                val first = request.proxyChainList[0]
                append(" -s ${first.host} -p ${first.port}")
            }
        }

        val process = try {
            ProcessBuilder("sh", "-c", "$ipt2socksCmd &")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            return TigerdMain.errorResponse("Failed to start ipt2socks: ${e.message}")
        }

        // Wait briefly for ipt2socks to bind
        Thread.sleep(200)

        // Redirect TCP traffic from this UID to ipt2socks local port
        ShellExecutor.iptables(
            "-t nat -A $uidChain -m owner --uid-owner $uid -p tcp -j REDIRECT --to-ports $localPort"
        )

        // Add DNS redirect if configured
        if (request.dnsServer.isNotEmpty()) {
            addDnsRedirect(uid, uidChain, request.dnsServer)
        }

        // Add fail-closed rule: REJECT all direct connections from this UID
        if (request.failClosed) {
            addFailClosed(uid, uidChain)
        }

        // Jump from main chain to per-UID chain
        ShellExecutor.iptables("-t nat -A $CHAIN_MAIN -m owner --uid-owner $uid -j $uidChain")

        // Store state
        activeProxies[uid] = ProxyState(uid, ProxyType.PROXY_SOCKS5, localPort, process)

        TigerdMain.log("$TAG: SOCKS5 proxy active for UID=$uid → ${request.proxyHost}:${request.proxyPort}")
        return TigerdMain.successResponse()
    }

    /**
     * HTTP/HTTPS proxy: iptables REDIRECT for ports 80/443 to local proxy port.
     */
    private fun addHttpProxy(
        request: IptablesAddRequest,
        uid: Int,
        uidChain: String,
        localPort: Int
    ): TigerdResponse {
        // Redirect HTTP (port 80) traffic
        ShellExecutor.iptables(
            "-t nat -A $uidChain -m owner --uid-owner $uid -p tcp --dport 80 -j REDIRECT --to-ports $localPort"
        )

        // Redirect HTTPS (port 443) traffic
        ShellExecutor.iptables(
            "-t nat -A $uidChain -m owner --uid-owner $uid -p tcp --dport 443 -j REDIRECT --to-ports $localPort"
        )

        // Add DNS redirect if configured
        if (request.dnsServer.isNotEmpty()) {
            addDnsRedirect(uid, uidChain, request.dnsServer)
        }

        // Add fail-closed rule
        if (request.failClosed) {
            addFailClosed(uid, uidChain)
        }

        // Jump from main chain to per-UID chain
        ShellExecutor.iptables("-t nat -A $CHAIN_MAIN -m owner --uid-owner $uid -j $uidChain")

        activeProxies[uid] = ProxyState(uid, request.proxyType, localPort)

        TigerdMain.log("$TAG: HTTP proxy active for UID=$uid → ${request.proxyHost}:${request.proxyPort}")
        return TigerdMain.successResponse()
    }

    /**
     * Redirect DNS queries (UDP/53) to a custom DNS server.
     */
    private fun addDnsRedirect(uid: Int, uidChain: String, dnsServer: String) {
        // DNAT UDP/53 to custom DNS
        ShellExecutor.iptables(
            "-t nat -A $uidChain -m owner --uid-owner $uid -p udp --dport 53 -j DNAT --to-destination $dnsServer:53"
        )
        // Also handle TCP/53 (DoT fallback)
        ShellExecutor.iptables(
            "-t nat -A $uidChain -m owner --uid-owner $uid -p tcp --dport 53 -j DNAT --to-destination $dnsServer:53"
        )
    }

    /**
     * Fail-closed: REJECT all direct TCP connections from this UID
     * that are NOT going through the proxy (i.e., not to localhost).
     * This ensures traffic is blocked if the proxy goes down.
     */
    private fun addFailClosed(uid: Int, uidChain: String) {
        // In the filter table, reject outgoing TCP from this UID that isn't to loopback
        val filterChain = "TIGER_FILTER_$uid"
        ShellExecutor.iptables("-N $filterChain 2>/dev/null")
        // Allow loopback (proxy traffic)
        ShellExecutor.iptables("-A $filterChain -o lo -j ACCEPT")
        // Allow established connections
        ShellExecutor.iptables("-A $filterChain -m state --state ESTABLISHED,RELATED -j ACCEPT")
        // Reject everything else from this UID
        ShellExecutor.iptables("-A $filterChain -m owner --uid-owner $uid -p tcp -j REJECT --reject-with tcp-reset")
        ShellExecutor.iptables("-A $filterChain -m owner --uid-owner $uid -p udp -j REJECT --reject-with icmp-port-unreachable")
        // Insert into OUTPUT
        ShellExecutor.iptables("-I $CHAIN_MAIN -m owner --uid-owner $uid -j $filterChain")
    }

    /**
     * Delete all proxy rules for a specific UID.
     */
    fun delete(request: IptablesDelRequest): TigerdResponse {
        val uid = request.uid
        if (uid <= 0) {
            return TigerdMain.errorResponse("Invalid UID: $uid")
        }

        TigerdMain.log("$TAG: Removing proxy rules for UID=$uid")
        removeRulesForUid(uid)
        return TigerdMain.successResponse()
    }

    private fun removeRulesForUid(uid: Int) {
        val uidChain = "TIGER_UID_$uid"
        val filterChain = "TIGER_FILTER_$uid"

        // Kill ipt2socks process if running
        activeProxies[uid]?.ipt2socksProcess?.destroyForcibly()
        // Also kill by PID file
        ShellExecutor.exec("pkill -f 'ipt2socks.*-l ${LOCAL_PORT_BASE + (uid % 1000)}' 2>/dev/null")

        // Remove jump rules from main chain
        ShellExecutor.iptables("-t nat -D $CHAIN_MAIN -m owner --uid-owner $uid -j $uidChain 2>/dev/null")
        ShellExecutor.iptables("-D $CHAIN_MAIN -m owner --uid-owner $uid -j $filterChain 2>/dev/null")

        // Flush and delete per-UID nat chain
        ShellExecutor.iptables("-t nat -F $uidChain 2>/dev/null")
        ShellExecutor.iptables("-t nat -X $uidChain 2>/dev/null")

        // Flush and delete per-UID filter chain
        ShellExecutor.iptables("-F $filterChain 2>/dev/null")
        ShellExecutor.iptables("-X $filterChain 2>/dev/null")

        activeProxies.remove(uid)
    }
}
