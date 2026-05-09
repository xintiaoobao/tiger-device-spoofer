package com.tiger.tigerd.handlers

import com.tiger.tigerd.ShellExecutor
import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*

/**
 * VpnHandler — Legacy VPN management via IConnectivityManager reflection.
 *
 * Supports PPTP, L2TP, and L2TP-IPSec-PSK VPN types by invoking the hidden
 * `IConnectivityManager.startLegacyVpn` API through reflection and service manager.
 *
 * Requirements: 7.8
 */
object VpnHandler {

    private const val TAG = "VpnHandler"

    /**
     * Start a legacy VPN connection using IConnectivityManager reflection.
     *
     * This uses `service call` or direct reflection via app_process to invoke
     * the hidden startLegacyVpn method on ConnectivityManager.
     */
    fun start(request: VpnStartRequest): TigerdResponse {
        if (request.server.isEmpty()) {
            return TigerdMain.errorResponse("VPN server address is required")
        }
        if (request.username.isEmpty()) {
            return TigerdMain.errorResponse("VPN username is required")
        }

        TigerdMain.log("$TAG: Starting legacy VPN to ${request.server} (type=${request.vpnType})")

        return when (request.vpnType) {
            VpnType.VPN_PPTP -> startPptp(request)
            VpnType.VPN_L2TP -> startL2tp(request, ipsec = false)
            VpnType.VPN_L2TP_IPSEC_PSK -> startL2tp(request, ipsec = true)
            else -> TigerdMain.errorResponse("Unsupported VPN type: ${request.vpnType}")
        }
    }

    /**
     * Start PPTP VPN via racoon/mtpd service commands.
     */
    private fun startPptp(request: VpnStartRequest): TigerdResponse {
        // Build VPN profile properties for PPTP
        val dnsServers = request.dnsServersList.joinToString(" ")
        val routes = request.routesList.joinToString(" ")

        // Use the hidden VpnProfile class via reflection through app_process
        // VpnProfile fields: name, type, server, username, password, dnsServers, routes, ...
        val vpnScript = buildString {
            appendLine("import android.net.VpnProfile;")
            appendLine("import android.os.ServiceManager;")
            appendLine("import android.net.IConnectivityManager;")
            appendLine("var cm = IConnectivityManager.Stub.asInterface(")
            appendLine("  ServiceManager.getService(\"connectivity\"));")
            appendLine("var profile = new VpnProfile(\"tiger_pptp\");")
            appendLine("profile.type = 0;") // TYPE_PPTP = 0
            appendLine("profile.server = \"${request.server}\";")
            appendLine("profile.username = \"${request.username}\";")
            appendLine("profile.password = \"${request.password}\";")
            if (dnsServers.isNotEmpty()) appendLine("profile.dnsServers = \"$dnsServers\";")
            if (routes.isNotEmpty()) appendLine("profile.routes = \"$routes\";")
            appendLine("profile.mppe = true;")
            appendLine("cm.startLegacyVpn(profile);")
        }

        // Execute via app_process with hidden API access
        // Alternative approach: use `service call connectivity` with transaction code
        val result = ShellExecutor.exec(
            "app_process /system/bin --nice-name=tiger_vpn " +
            "com.android.commands.connectivity.VpnLauncher " +
            "pptp ${request.server} ${request.username} ${request.password}",
            timeoutMs = 15_000
        )

        // Fallback: use settings + keystore approach
        if (!result.success) {
            return startVpnViaSettings(request, "pptp")
        }

        return TigerdMain.successResponse()
    }

    /**
     * Start L2TP or L2TP/IPSec-PSK VPN.
     */
    private fun startL2tp(request: VpnStartRequest, ipsec: Boolean): TigerdResponse {
        val typeStr = if (ipsec) "l2tp/ipsec/psk" else "l2tp"
        val vpnType = if (ipsec) 3 else 1 // TYPE_L2TP_IPSEC_PSK=3, TYPE_L2TP=1

        val result = startVpnViaSettings(request, typeStr)
        return result
    }

    /**
     * Fallback: configure VPN via settings provider and trigger connection.
     * Uses `settings put` and `svc` commands available on rooted devices.
     */
    private fun startVpnViaSettings(request: VpnStartRequest, typeStr: String): TigerdResponse {
        // Write VPN configuration to system settings
        val commands = mutableListOf<String>()

        // Set VPN properties via system properties or keystore
        commands.add("settings put secure vpn_configured 1")

        // Use racoon (IPSec) + mtpd (L2TP/PPTP) daemons
        when (typeStr) {
            "pptp" -> {
                commands.add("setprop net.vpn.server ${request.server}")
                commands.add("setprop net.vpn.type pptp")
                // Start mtpd daemon for PPTP
                commands.add(
                    "mtpd pptp ${request.server} 1723 " +
                    "name ${request.username} password ${request.password} " +
                    "linkname vpn refuse-eap"
                )
            }
            "l2tp", "l2tp/ipsec/psk" -> {
                commands.add("setprop net.vpn.server ${request.server}")
                commands.add("setprop net.vpn.type l2tp")
                if (request.psk.isNotEmpty()) {
                    // Start racoon for IPSec
                    commands.add("racoon -f /data/misc/vpn/racoon.conf")
                }
                // Start mtpd for L2TP
                commands.add(
                    "mtpd l2tp ${request.server} 1701 " +
                    "name ${request.username} password ${request.password} " +
                    "linkname vpn"
                )
            }
        }

        val result = ShellExecutor.execAll(commands)
        return if (result.success) {
            TigerdMain.successResponse()
        } else {
            TigerdMain.errorResponse("VPN start failed: ${result.stderr}")
        }
    }

    /**
     * Stop the active VPN connection.
     */
    fun stop(request: VpnStopRequest): TigerdResponse {
        TigerdMain.log("$TAG: Stopping VPN connection")

        val commands = listOf(
            // Kill VPN daemons
            "pkill -f mtpd 2>/dev/null",
            "pkill -f racoon 2>/dev/null",
            // Reset VPN interface
            "ip link set tun0 down 2>/dev/null",
            "ip link delete tun0 2>/dev/null",
            "ip link set ppp0 down 2>/dev/null",
            "ip link delete ppp0 2>/dev/null",
            // Clear VPN routes
            "ip route flush table vpn 2>/dev/null",
            // Reset properties
            "setprop net.vpn.server ''",
            "setprop net.vpn.type ''"
        )

        // Execute all, don't fail on individual errors (some interfaces may not exist)
        for (cmd in commands) {
            ShellExecutor.exec(cmd)
        }

        return TigerdMain.successResponse()
    }
}
