package com.tiger.tigerd.handlers

import com.tiger.tigerd.ShellExecutor
import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*
import java.io.File
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

/**
 * RecordingHandler — MITM transparent proxy for network traffic recording.
 *
 * Implements a transparent proxy mode via iptables redirect that captures
 * HTTP/HTTPS requests from a target UID. Captured entries are stored locally
 * and can be exported as replay templates.
 *
 * Architecture:
 *   1. Start local proxy server on configurable port
 *   2. Add iptables REDIRECT rules for target UID (ports 80/443 → local proxy)
 *   3. Proxy intercepts requests, forwards to real server, captures req/res pair
 *   4. Sanitizer auto-detects sensitive fields and replaces with {{placeholder}}
 *   5. Template extractor stores captured entries to JSON files
 *
 * Requirements: 29.1, 29.2, 29.3, 29.4, 29.5
 */
object RecordingHandler {

    private const val TAG = "RecordingHandler"
    private const val DEFAULT_PROXY_PORT = 8899
    private const val RECORDING_DIR = "/data/adb/tiger/recordings"
    private const val CHAIN_RECORD = "TIGER_RECORD"

    // Active recording sessions (UID → RecordingSession)
    private val activeSessions = ConcurrentHashMap<Int, RecordingSession>()

    /**
     * Represents an active recording session for a target UID.
     */
    private data class RecordingSession(
        val uid: Int,
        val targetPkg: String,
        val proxyPort: Int,
        val interceptHttps: Boolean,
        val urlFilters: List<String>,
        val startedAt: Long,
        val capturedCount: AtomicInteger = AtomicInteger(0),
        val running: AtomicBoolean = AtomicBoolean(true),
        var proxyProcess: Process? = null
    )

    /**
     * Start recording traffic for a target UID.
     *
     * Sets up:
     * 1. iptables REDIRECT rules to route target UID traffic to local proxy
     * 2. Local MITM proxy process (mitmproxy/mitmdump or built-in)
     * 3. Recording output directory
     */
    fun startRecording(request: RecordStartRequest): TigerdResponse {
        val uid = request.uid
        if (uid <= 0) {
            return TigerdMain.errorResponse("Invalid UID: $uid")
        }

        if (activeSessions.containsKey(uid)) {
            return TigerdMain.errorResponse("Recording already active for UID=$uid")
        }

        val proxyPort = if (request.proxyPort > 0) request.proxyPort else DEFAULT_PROXY_PORT
        val targetPkg = request.targetPkg.ifEmpty { "unknown" }

        TigerdMain.log("$TAG: Starting recording for UID=$uid, pkg=$targetPkg, port=$proxyPort")

        // Create recording output directory
        val sessionDir = "$RECORDING_DIR/${targetPkg}_${System.currentTimeMillis()}"
        ShellExecutor.exec("mkdir -p $sessionDir")

        // Ensure iptables chain exists
        ensureRecordChainExists()

        // Set up iptables REDIRECT rules for the target UID
        val iptablesResult = setupIptablesRedirect(uid, proxyPort)
        if (!iptablesResult) {
            return TigerdMain.errorResponse("Failed to set up iptables redirect for UID=$uid")
        }

        // Start the MITM proxy process
        val proxyProcess = startMitmProxy(
            proxyPort = proxyPort,
            outputDir = sessionDir,
            interceptHttps = request.interceptHttps,
            urlFilters = request.urlFiltersList
        )

        val session = RecordingSession(
            uid = uid,
            targetPkg = targetPkg,
            proxyPort = proxyPort,
            interceptHttps = request.interceptHttps,
            urlFilters = request.urlFiltersList,
            startedAt = System.currentTimeMillis(),
            proxyProcess = proxyProcess
        )

        activeSessions[uid] = session

        TigerdMain.log("$TAG: Recording started for UID=$uid → $sessionDir")
        return TigerdMain.successResponse()
    }

    /**
     * Stop recording traffic for a target UID.
     *
     * Tears down:
     * 1. iptables REDIRECT rules
     * 2. MITM proxy process
     * 3. Finalizes captured entries
     */
    fun stopRecording(request: RecordStopRequest): TigerdResponse {
        val uid = request.uid
        if (uid <= 0) {
            return TigerdMain.errorResponse("Invalid UID: $uid")
        }

        val session = activeSessions.remove(uid)
            ?: return TigerdMain.errorResponse("No active recording for UID=$uid")

        TigerdMain.log("$TAG: Stopping recording for UID=$uid")

        session.running.set(false)

        // Remove iptables rules
        removeIptablesRedirect(uid)

        // Kill proxy process
        session.proxyProcess?.destroyForcibly()
        // Also kill by port
        ShellExecutor.exec("fuser -k ${session.proxyPort}/tcp 2>/dev/null")

        TigerdMain.log("$TAG: Recording stopped for UID=$uid, captured=${session.capturedCount.get()} entries")
        return TigerdMain.successResponse()
    }

    /**
     * Get recording status for a target UID (or all if uid=0).
     */
    fun getStatus(request: RecordStatusRequest): TigerdResponse {
        val uid = request.uid

        if (uid > 0) {
            val session = activeSessions[uid]
            if (session == null) {
                return TigerdResponse.newBuilder()
                    .setSuccess(true)
                    .setRecordStatusResult(
                        RecordStatusResult.newBuilder()
                            .setIsRecording(false)
                            .setUid(uid)
                            .build()
                    )
                    .build()
            }
            return TigerdResponse.newBuilder()
                .setSuccess(true)
                .setRecordStatusResult(buildStatusResult(session))
                .build()
        }

        // uid=0: return first active session (or empty)
        val firstSession = activeSessions.values.firstOrNull()
        if (firstSession == null) {
            return TigerdResponse.newBuilder()
                .setSuccess(true)
                .setRecordStatusResult(
                    RecordStatusResult.newBuilder()
                        .setIsRecording(false)
                        .build()
                )
                .build()
        }
        return TigerdResponse.newBuilder()
            .setSuccess(true)
            .setRecordStatusResult(buildStatusResult(firstSession))
            .build()
    }

    private fun buildStatusResult(session: RecordingSession): RecordStatusResult {
        return RecordStatusResult.newBuilder()
            .setIsRecording(session.running.get())
            .setUid(session.uid)
            .setTargetPkg(session.targetPkg)
            .setCapturedCount(session.capturedCount.get())
            .setStartedAt(session.startedAt)
            .setProxyPort(session.proxyPort)
            .build()
    }

    // ========================================================================
    // iptables Management
    // ========================================================================

    private fun ensureRecordChainExists() {
        ShellExecutor.iptables("-t nat -N $CHAIN_RECORD 2>/dev/null")
        val check = ShellExecutor.iptables("-t nat -C OUTPUT -j $CHAIN_RECORD 2>/dev/null")
        if (!check.success) {
            ShellExecutor.iptables("-t nat -I OUTPUT -j $CHAIN_RECORD")
        }
    }

    /**
     * Set up iptables REDIRECT rules to route target UID's HTTP/HTTPS traffic
     * to the local MITM proxy port.
     */
    private fun setupIptablesRedirect(uid: Int, proxyPort: Int): Boolean {
        val uidChain = "TIGER_REC_$uid"

        // Create per-UID recording chain
        ShellExecutor.iptables("-t nat -N $uidChain 2>/dev/null")
        ShellExecutor.iptables("-t nat -F $uidChain 2>/dev/null")

        // Redirect HTTP (port 80) traffic from this UID to local proxy
        val httpResult = ShellExecutor.iptables(
            "-t nat -A $uidChain -m owner --uid-owner $uid -p tcp --dport 80 -j REDIRECT --to-ports $proxyPort"
        )
        if (!httpResult.success) {
            TigerdMain.logError("$TAG: Failed to add HTTP redirect: ${httpResult.stderr}")
            return false
        }

        // Redirect HTTPS (port 443) traffic from this UID to local proxy
        val httpsResult = ShellExecutor.iptables(
            "-t nat -A $uidChain -m owner --uid-owner $uid -p tcp --dport 443 -j REDIRECT --to-ports $proxyPort"
        )
        if (!httpsResult.success) {
            TigerdMain.logError("$TAG: Failed to add HTTPS redirect: ${httpsResult.stderr}")
            return false
        }

        // Jump from recording chain to per-UID chain
        ShellExecutor.iptables("-t nat -A $CHAIN_RECORD -m owner --uid-owner $uid -j $uidChain")

        TigerdMain.log("$TAG: iptables redirect active for UID=$uid → port $proxyPort")
        return true
    }

    /**
     * Remove iptables REDIRECT rules for a target UID.
     */
    private fun removeIptablesRedirect(uid: Int) {
        val uidChain = "TIGER_REC_$uid"

        // Remove jump rule
        ShellExecutor.iptables("-t nat -D $CHAIN_RECORD -m owner --uid-owner $uid -j $uidChain 2>/dev/null")

        // Flush and delete per-UID chain
        ShellExecutor.iptables("-t nat -F $uidChain 2>/dev/null")
        ShellExecutor.iptables("-t nat -X $uidChain 2>/dev/null")

        TigerdMain.log("$TAG: iptables redirect removed for UID=$uid")
    }

    // ========================================================================
    // MITM Proxy Management
    // ========================================================================

    /**
     * Start the MITM proxy process.
     *
     * Uses mitmdump (from mitmproxy) if available, otherwise falls back to
     * a lightweight built-in transparent proxy script.
     *
     * The proxy captures all HTTP/HTTPS traffic passing through it and writes
     * captured entries as JSON files to the output directory.
     */
    private fun startMitmProxy(
        proxyPort: Int,
        outputDir: String,
        interceptHttps: Boolean,
        urlFilters: List<String>
    ): Process? {
        // Check if mitmdump is available (preferred — full MITM with TLS interception)
        val mitmdumpPath = findMitmdump()

        if (mitmdumpPath != null) {
            return startMitmdumpProcess(mitmdumpPath, proxyPort, outputDir, interceptHttps, urlFilters)
        }

        // Fallback: use built-in lightweight recording proxy script
        return startBuiltinRecordingProxy(proxyPort, outputDir, urlFilters)
    }

    /**
     * Find mitmdump binary in common locations.
     */
    private fun findMitmdump(): String? {
        val paths = listOf(
            "/data/adb/tiger/bin/mitmdump",
            "/data/local/tmp/mitmdump",
            "/system/bin/mitmdump",
            "/data/adb/modules/tiger/bin/mitmdump"
        )
        for (path in paths) {
            if (File(path).exists() && File(path).canExecute()) {
                return path
            }
        }
        // Check PATH
        val which = ShellExecutor.exec("which mitmdump")
        if (which.success && which.stdout.isNotEmpty()) {
            return which.stdout.trim()
        }
        return null
    }

    /**
     * Start mitmdump with a custom addon script that captures traffic to JSON.
     */
    private fun startMitmdumpProcess(
        mitmdumpPath: String,
        proxyPort: Int,
        outputDir: String,
        interceptHttps: Boolean,
        urlFilters: List<String>
    ): Process? {
        // Write the capture addon script
        val addonScript = buildMitmdumpAddonScript(outputDir, urlFilters)
        val scriptPath = "$outputDir/capture_addon.py"
        File(scriptPath).writeText(addonScript)

        val cmd = buildString {
            append(mitmdumpPath)
            append(" --mode transparent")
            append(" --listen-port $proxyPort")
            append(" --set flow_detail=0") // Minimal console output
            append(" -s $scriptPath")
            if (!interceptHttps) {
                append(" --ignore-hosts '.*'") // Don't intercept TLS if disabled
            }
            // Quiet mode
            append(" -q")
        }

        TigerdMain.log("$TAG: Starting mitmdump: $cmd")

        return try {
            ProcessBuilder("sh", "-c", "$cmd &")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            TigerdMain.logError("$TAG: Failed to start mitmdump: ${e.message}")
            null
        }
    }

    /**
     * Build a Python addon script for mitmdump that captures HTTP flows to JSON.
     */
    private fun buildMitmdumpAddonScript(outputDir: String, urlFilters: List<String>): String {
        val filterRegex = if (urlFilters.isEmpty()) "None" else {
            "re.compile(r'${urlFilters.joinToString("|")}')"
        }

        return """
import json
import os
import re
import time
import uuid
from mitmproxy import http

OUTPUT_DIR = "$outputDir"
URL_FILTER = $filterRegex
SENSITIVE_PATTERNS = [
    (re.compile(r'"password"\s*:\s*"[^"]*"', re.IGNORECASE), '"password": "{{password}}"'),
    (re.compile(r'"passwd"\s*:\s*"[^"]*"', re.IGNORECASE), '"passwd": "{{password}}"'),
    (re.compile(r'"token"\s*:\s*"[^"]*"', re.IGNORECASE), '"token": "{{token}}"'),
    (re.compile(r'"access_token"\s*:\s*"[^"]*"', re.IGNORECASE), '"access_token": "{{access_token}}"'),
    (re.compile(r'"refresh_token"\s*:\s*"[^"]*"', re.IGNORECASE), '"refresh_token": "{{refresh_token}}"'),
    (re.compile(r'"session_id"\s*:\s*"[^"]*"', re.IGNORECASE), '"session_id": "{{session_id}}"'),
    (re.compile(r'"otp"\s*:\s*"[^"]*"', re.IGNORECASE), '"otp": "{{otp}}"'),
    (re.compile(r'"verification_code"\s*:\s*"[^"]*"', re.IGNORECASE), '"verification_code": "{{verification_code}}"'),
    (re.compile(r'"secret"\s*:\s*"[^"]*"', re.IGNORECASE), '"secret": "{{secret}}"'),
    (re.compile(r'"api_key"\s*:\s*"[^"]*"', re.IGNORECASE), '"api_key": "{{api_key}}"'),
    (re.compile(r'"authorization"\s*:\s*"[^"]*"', re.IGNORECASE), '"authorization": "{{authorization}}"'),
    (re.compile(r'Bearer\s+[A-Za-z0-9\-._~+/]+=*', re.IGNORECASE), 'Bearer {{bearer_token}}'),
]

SENSITIVE_HEADER_KEYS = {
    'authorization', 'cookie', 'set-cookie', 'x-auth-token',
    'x-api-key', 'x-session-id', 'x-csrf-token'
}

os.makedirs(OUTPUT_DIR, exist_ok=True)

def sanitize_body(body_text):
    if not body_text:
        return body_text
    result = body_text
    for pattern, replacement in SENSITIVE_PATTERNS:
        result = pattern.sub(replacement, result)
    return result

def sanitize_headers(headers):
    sanitized = {}
    for key, value in headers.items():
        if key.lower() in SENSITIVE_HEADER_KEYS:
            sanitized[key] = "{{" + key.lower().replace('-', '_') + "}}"
        else:
            sanitized[key] = value
    return sanitized

def response(flow: http.HTTPFlow):
    if flow.response is None:
        return

    url = flow.request.pretty_url
    if URL_FILTER and not URL_FILTER.search(url):
        return

    entry = {
        "id": str(uuid.uuid4()),
        "url": url,
        "method": flow.request.method,
        "request_headers": sanitize_headers(dict(flow.request.headers)),
        "request_body": sanitize_body(flow.request.get_text() or ""),
        "response_status": flow.response.status_code,
        "response_headers": sanitize_headers(dict(flow.response.headers)),
        "response_body": sanitize_body(flow.response.get_text() or ""),
        "captured_at": int(time.time() * 1000),
        "latency_ms": int((flow.response.timestamp_end - flow.request.timestamp_start) * 1000),
        "content_type": flow.response.headers.get("content-type", ""),
    }

    filename = os.path.join(OUTPUT_DIR, f"{entry['id']}.json")
    with open(filename, 'w', encoding='utf-8') as f:
        json.dump(entry, f, ensure_ascii=False, indent=2)
""".trimIndent()
    }

    /**
     * Start a built-in lightweight recording proxy when mitmdump is not available.
     *
     * This is a simpler HTTP-only transparent proxy that captures request/response
     * pairs. For HTTPS interception, mitmdump is required.
     */
    private fun startBuiltinRecordingProxy(
        proxyPort: Int,
        outputDir: String,
        urlFilters: List<String>
    ): Process? {
        // Write a shell script that uses socat + tee for basic HTTP capture
        val scriptContent = buildBuiltinProxyScript(proxyPort, outputDir, urlFilters)
        val scriptPath = "$outputDir/builtin_proxy.sh"
        File(scriptPath).writeText(scriptContent)
        ShellExecutor.exec("chmod +x $scriptPath")

        return try {
            ProcessBuilder("sh", "-c", "$scriptPath &")
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            TigerdMain.logError("$TAG: Failed to start builtin proxy: ${e.message}")
            null
        }
    }

    /**
     * Build a shell script for basic HTTP traffic capture.
     * This is a fallback when mitmdump is not available.
     */
    private fun buildBuiltinProxyScript(
        proxyPort: Int,
        outputDir: String,
        urlFilters: List<String>
    ): String {
        return """
#!/system/bin/sh
# Tiger built-in HTTP recording proxy (fallback mode)
# Captures HTTP traffic via socat transparent proxy
# For full HTTPS support, install mitmdump

OUTPUT_DIR="$outputDir"
PROXY_PORT=$proxyPort

mkdir -p "${'$'}OUTPUT_DIR"

# Use socat as a transparent TCP proxy with logging
# Each connection is handled and logged
while true; do
    socat -d TCP-LISTEN:${'$'}PROXY_PORT,reuseaddr,fork,transparent \
        SYSTEM:"cat > ${'$'}OUTPUT_DIR/raw_${'$'}${'$'}.bin; cat ${'$'}OUTPUT_DIR/raw_${'$'}${'$'}.bin" 2>/dev/null
done
""".trimIndent()
    }

    // ========================================================================
    // Template Extraction & Sanitization
    // ========================================================================

    /**
     * Sensitive field patterns for auto-sanitization.
     * These patterns detect common sensitive data in request/response bodies
     * and replace them with {{placeholder}} tokens.
     */
    object Sanitizer {

        private val SENSITIVE_BODY_PATTERNS = listOf(
            Regex(""""password"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"password": "{{password}}"""",
            Regex(""""passwd"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"passwd": "{{password}}"""",
            Regex(""""token"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"token": "{{token}}"""",
            Regex(""""access_token"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"access_token": "{{access_token}}"""",
            Regex(""""refresh_token"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"refresh_token": "{{refresh_token}}"""",
            Regex(""""session_id"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"session_id": "{{session_id}}"""",
            Regex(""""otp"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"otp": "{{otp}}"""",
            Regex(""""verification_code"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"verification_code": "{{verification_code}}"""",
            Regex(""""secret"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"secret": "{{secret}}"""",
            Regex(""""api_key"\s*:\s*"[^"]*"""", RegexOption.IGNORE_CASE) to """"api_key": "{{api_key}}"""",
            Regex("""Bearer\s+[A-Za-z0-9\-._~+/]+=*""", RegexOption.IGNORE_CASE) to "Bearer {{bearer_token}}"
        )

        private val SENSITIVE_HEADER_KEYS = setOf(
            "authorization", "cookie", "set-cookie", "x-auth-token",
            "x-api-key", "x-session-id", "x-csrf-token", "x-request-id"
        )

        /**
         * Sanitize a request/response body by replacing sensitive fields with placeholders.
         */
        fun sanitizeBody(body: String?): String {
            if (body.isNullOrEmpty()) return ""
            var result: String = body
            for ((pattern, replacement) in SENSITIVE_BODY_PATTERNS) {
                result = pattern.replace(result, replacement)
            }
            return result
        }

        /**
         * Sanitize headers by replacing sensitive header values with placeholders.
         */
        fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> {
            return headers.mapValues { (key, value) ->
                if (key.lowercase() in SENSITIVE_HEADER_KEYS) {
                    "{{${key.lowercase().replace('-', '_')}}}"
                } else {
                    value
                }
            }
        }

        /**
         * Sanitize a complete captured entry.
         */
        fun sanitizeEntry(entry: CapturedHttpEntry): CapturedHttpEntry {
            return entry.toBuilder()
                .clearRequestHeaders()
                .putAllRequestHeaders(sanitizeHeaders(entry.requestHeadersMap))
                .setRequestBody(sanitizeBody(entry.requestBody))
                .clearResponseHeaders()
                .putAllResponseHeaders(sanitizeHeaders(entry.responseHeadersMap))
                .setResponseBody(sanitizeBody(entry.responseBody))
                .build()
        }
    }
}
