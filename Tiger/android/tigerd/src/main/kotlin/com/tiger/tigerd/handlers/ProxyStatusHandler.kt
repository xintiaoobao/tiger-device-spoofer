package com.tiger.tigerd.handlers

import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * ProxyStatusHandler — Performs proxy health checks to verify upstream proxy
 * reachability and measure connection latency.
 *
 * Supports both SOCKS5 and HTTP proxy protocols:
 * - SOCKS5: Performs a SOCKS5 handshake (RFC 1928) to verify the proxy accepts connections
 * - HTTP: Sends an HTTP CONNECT probe to verify the proxy responds
 *
 * Used by the ProxyEngine to detect proxy failures within 10 seconds and
 * notify the user when the upstream proxy becomes unreachable.
 *
 * Requirements: 13.7
 */
object ProxyStatusHandler {

    private const val TAG = "ProxyStatusHandler"

    /** Default timeout if not specified in the request */
    private const val DEFAULT_TIMEOUT_MS = 5000

    /** SOCKS5 protocol version byte */
    private const val SOCKS5_VERSION: Byte = 0x05

    /** SOCKS5 no authentication method */
    private const val SOCKS5_AUTH_NONE: Byte = 0x00

    /** SOCKS5 username/password authentication method */
    private const val SOCKS5_AUTH_USERPASS: Byte = 0x02

    /**
     * Check the health/reachability of an upstream proxy.
     */
    fun check(request: ProxyStatusRequest): TigerdResponse {
        val host = request.proxyHost
        val port = request.proxyPort
        val timeoutMs = if (request.timeoutMs > 0) request.timeoutMs else DEFAULT_TIMEOUT_MS

        if (host.isEmpty()) {
            return TigerdMain.errorResponse("proxy_host is required")
        }
        if (port <= 0 || port > 65535) {
            return TigerdMain.errorResponse("Invalid proxy_port: $port")
        }

        TigerdMain.log("$TAG: Checking proxy $host:$port (timeout=${timeoutMs}ms)")

        val startTime = System.currentTimeMillis()

        return try {
            val result = when (request.proxyType) {
                ProxyType.PROXY_SOCKS5 -> checkSocks5(
                    host, port, timeoutMs,
                    request.username, request.password
                )
                ProxyType.PROXY_HTTP, ProxyType.PROXY_HTTPS -> checkHttp(
                    host, port, timeoutMs,
                    request.username, request.password
                )
                else -> checkTcpConnect(host, port, timeoutMs)
            }

            val latencyMs = (System.currentTimeMillis() - startTime).toInt()

            val statusResult = ProxyStatusResult.newBuilder()
                .setReachable(result.reachable)
                .setLatencyMs(if (result.reachable) latencyMs else -1)
                .setError(result.error)
                .setProtocolVersion(result.protocolVersion)
                .setAuthOk(result.authOk)
                .build()

            TigerdResponse.newBuilder()
                .setSuccess(true)
                .setProxyStatusResult(statusResult)
                .build()
        } catch (e: Exception) {
            val latencyMs = (System.currentTimeMillis() - startTime).toInt()

            val statusResult = ProxyStatusResult.newBuilder()
                .setReachable(false)
                .setLatencyMs(-1)
                .setError(e.message ?: "Unknown error")
                .setProtocolVersion("")
                .setAuthOk(false)
                .build()

            TigerdResponse.newBuilder()
                .setSuccess(true) // Command succeeded, proxy is just unreachable
                .setProxyStatusResult(statusResult)
                .build()
        }
    }

    // ========================================================================
    // Protocol-Specific Health Checks
    // ========================================================================

    /**
     * SOCKS5 health check: TCP connect + SOCKS5 handshake (RFC 1928).
     *
     * Sends a method negotiation request and verifies the proxy responds
     * with a valid SOCKS5 method selection.
     */
    private fun checkSocks5(
        host: String,
        port: Int,
        timeoutMs: Int,
        username: String,
        password: String
    ): ProxyCheckResult {
        val socket = Socket()
        try {
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(host, port), timeoutMs)

            val output = socket.getOutputStream()
            val input = socket.getInputStream()

            // SOCKS5 greeting: version(1) + nmethods(1) + methods(n)
            val hasAuth = username.isNotEmpty()
            val greeting = if (hasAuth) {
                byteArrayOf(SOCKS5_VERSION, 0x02, SOCKS5_AUTH_NONE, SOCKS5_AUTH_USERPASS)
            } else {
                byteArrayOf(SOCKS5_VERSION, 0x01, SOCKS5_AUTH_NONE)
            }
            output.write(greeting)
            output.flush()

            // Read server response: version(1) + selected_method(1)
            val response = ByteArray(2)
            val bytesRead = input.read(response)
            if (bytesRead != 2) {
                return ProxyCheckResult(
                    reachable = false,
                    error = "Invalid SOCKS5 response: expected 2 bytes, got $bytesRead"
                )
            }

            if (response[0] != SOCKS5_VERSION) {
                return ProxyCheckResult(
                    reachable = false,
                    error = "Not a SOCKS5 proxy: version byte = ${response[0]}"
                )
            }

            val selectedMethod = response[1]

            // If server selected username/password auth, perform auth handshake
            var authOk = true
            if (selectedMethod == SOCKS5_AUTH_USERPASS && hasAuth) {
                authOk = performSocks5Auth(output, input, username, password)
            } else if (selectedMethod == SOCKS5_AUTH_USERPASS && !hasAuth) {
                return ProxyCheckResult(
                    reachable = true,
                    protocolVersion = "SOCKS5",
                    authOk = false,
                    error = "Proxy requires authentication but no credentials provided"
                )
            } else if (selectedMethod == 0xFF.toByte()) {
                return ProxyCheckResult(
                    reachable = true,
                    protocolVersion = "SOCKS5",
                    authOk = false,
                    error = "No acceptable authentication method"
                )
            }

            return ProxyCheckResult(
                reachable = true,
                protocolVersion = "SOCKS5",
                authOk = authOk
            )
        } catch (e: IOException) {
            return ProxyCheckResult(
                reachable = false,
                error = "Connection failed: ${e.message}"
            )
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /**
     * Perform SOCKS5 username/password authentication (RFC 1929).
     */
    private fun performSocks5Auth(
        output: java.io.OutputStream,
        input: java.io.InputStream,
        username: String,
        password: String
    ): Boolean {
        // Auth request: version(1) + ulen(1) + username(ulen) + plen(1) + password(plen)
        val usernameBytes = username.toByteArray(Charsets.UTF_8)
        val passwordBytes = password.toByteArray(Charsets.UTF_8)
        val authRequest = ByteArray(3 + usernameBytes.size + passwordBytes.size)
        authRequest[0] = 0x01 // Auth sub-negotiation version
        authRequest[1] = usernameBytes.size.toByte()
        System.arraycopy(usernameBytes, 0, authRequest, 2, usernameBytes.size)
        authRequest[2 + usernameBytes.size] = passwordBytes.size.toByte()
        System.arraycopy(passwordBytes, 0, authRequest, 3 + usernameBytes.size, passwordBytes.size)

        output.write(authRequest)
        output.flush()

        // Auth response: version(1) + status(1)
        val authResponse = ByteArray(2)
        val bytesRead = input.read(authResponse)
        if (bytesRead != 2) return false

        // Status 0x00 = success
        return authResponse[1] == 0x00.toByte()
    }

    /**
     * HTTP proxy health check: TCP connect + HTTP CONNECT method probe.
     *
     * Sends a minimal HTTP CONNECT request and checks for a valid HTTP response.
     */
    private fun checkHttp(
        host: String,
        port: Int,
        timeoutMs: Int,
        username: String,
        password: String
    ): ProxyCheckResult {
        val socket = Socket()
        try {
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress(host, port), timeoutMs)

            val output = socket.getOutputStream()
            val input = socket.getInputStream()

            // Send a minimal HTTP request to probe the proxy
            val probeRequest = buildString {
                append("CONNECT 1.1.1.1:443 HTTP/1.1\r\n")
                append("Host: 1.1.1.1:443\r\n")
                if (username.isNotEmpty()) {
                    val credentials = android.util.Base64.encodeToString(
                        "$username:$password".toByteArray(Charsets.UTF_8),
                        android.util.Base64.NO_WRAP
                    )
                    append("Proxy-Authorization: Basic $credentials\r\n")
                }
                append("\r\n")
            }

            output.write(probeRequest.toByteArray(Charsets.UTF_8))
            output.flush()

            // Read the HTTP response status line
            val responseBuffer = ByteArray(1024)
            val bytesRead = input.read(responseBuffer)
            if (bytesRead <= 0) {
                return ProxyCheckResult(
                    reachable = false,
                    error = "No response from HTTP proxy"
                )
            }

            val responseLine = String(responseBuffer, 0, bytesRead, Charsets.UTF_8)
            val firstLine = responseLine.lines().firstOrNull() ?: ""

            // Parse HTTP status line (e.g., "HTTP/1.1 200 Connection established")
            val httpVersionMatch = Regex("^(HTTP/\\d\\.\\d)\\s+(\\d+)").find(firstLine)
            if (httpVersionMatch == null) {
                return ProxyCheckResult(
                    reachable = true, // Connected but not HTTP
                    protocolVersion = "Unknown",
                    error = "Non-HTTP response: ${firstLine.take(50)}"
                )
            }

            val httpVersion = httpVersionMatch.groupValues[1]
            val statusCode = httpVersionMatch.groupValues[2].toIntOrNull() ?: 0

            val authOk = when (statusCode) {
                200 -> true
                407 -> false // Proxy Authentication Required
                else -> statusCode in 200..299
            }

            return ProxyCheckResult(
                reachable = true,
                protocolVersion = httpVersion,
                authOk = authOk,
                error = if (!authOk && statusCode == 407) "Proxy authentication required" else ""
            )
        } catch (e: IOException) {
            return ProxyCheckResult(
                reachable = false,
                error = "Connection failed: ${e.message}"
            )
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /**
     * Basic TCP connectivity check (fallback when proxy type is unspecified).
     */
    private fun checkTcpConnect(host: String, port: Int, timeoutMs: Int): ProxyCheckResult {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            ProxyCheckResult(
                reachable = true,
                protocolVersion = "TCP",
                authOk = true
            )
        } catch (e: IOException) {
            ProxyCheckResult(
                reachable = false,
                error = "TCP connect failed: ${e.message}"
            )
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    // ========================================================================
    // Internal Data Classes
    // ========================================================================

    private data class ProxyCheckResult(
        val reachable: Boolean,
        val protocolVersion: String = "",
        val authOk: Boolean = false,
        val error: String = ""
    )
}
