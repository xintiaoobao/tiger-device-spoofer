package com.tiger.mask.bridge

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.Log
import com.tiger.mask.config.MmkvConfigStore
import com.tiger.mask.proxy.ProxyEngine
import com.tiger.mask.root.TigerdClient
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Flutter ↔ Kotlin MethodChannel handler for the Network Proxy page.
 *
 * Handles the `com.tiger.mask/proxy` channel used by [NetworkProxyPage] in Flutter.
 * Bridges Flutter proxy UI operations to [ProxyEngine], [ProxyHealthMonitor], and
 * [TigerdClient] for:
 * - Listing installed apps with UIDs for per-app routing
 * - Managing per-app routing rules (save/load)
 * - Proxy configuration persistence
 * - Connection status queries
 * - Latency measurement to upstream proxy
 *
 * Requirements: 13.1, 13.4, 13.5, 13.7
 */
class ProxyMethodChannel(
    private val messenger: BinaryMessenger,
    private val context: Context,
    private val proxyEngine: ProxyEngine,
    private val tigerdClient: TigerdClient
) : MethodChannel.MethodCallHandler {

    companion object {
        const val CHANNEL_NAME = "com.tiger.mask/proxy"
        private const val TAG = "Tiger.ProxyChannel"

        /** MMKV keys for proxy config persistence */
        private const val KEY_PROXY_CONFIG = "proxy_config_json"
        private const val KEY_ROUTING_RULES = "proxy_routing_rules_json"
    }

    private val channel = MethodChannel(messenger, CHANNEL_NAME)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * Register this handler with the MethodChannel.
     * Call this during Flutter engine initialization alongside TigerMethodChannel.
     */
    fun register() {
        channel.setMethodCallHandler(this)
        Log.i(TAG, "ProxyMethodChannel registered on $CHANNEL_NAME")
    }

    /**
     * Unregister the handler. Call during cleanup/dispose.
     */
    fun unregister() {
        channel.setMethodCallHandler(null)
    }

    // ========================================================================
    // MethodChannel.MethodCallHandler
    // ========================================================================

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getInstalledApps" -> handleGetInstalledApps(result)
            "getRoutingRules" -> handleGetRoutingRules(result)
            "getProxyConfig" -> handleGetProxyConfig(result)
            "saveProxyConfig" -> handleSaveProxyConfig(call, result)
            "measureLatency" -> handleMeasureLatency(call, result)
            "getProxyStatus" -> handleGetProxyStatus(result)
            else -> result.notImplemented()
        }
    }

    // ========================================================================
    // Handler Implementations
    // ========================================================================

    /**
     * Get list of installed apps with package name, app name, UID, and icon.
     *
     * Returns a list of maps with keys: packageName, appName, uid, icon (ByteArray).
     * Filters out system apps (unless they have a launcher intent) and Tiger itself.
     */
    private fun handleGetInstalledApps(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val pm = context.packageManager
                val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledApplications(
                        PackageManager.ApplicationInfoFlags.of(0)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledApplications(0)
                }

                val appList = apps
                    .filter { appInfo ->
                        // Include user apps and system apps with launcher intent
                        val isUserApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0
                        val hasLauncher = pm.getLaunchIntentForPackage(appInfo.packageName) != null
                        (isUserApp || hasLauncher) && appInfo.packageName != context.packageName
                    }
                    .map { appInfo ->
                        val appName = pm.getApplicationLabel(appInfo).toString()
                        val iconBytes = try {
                            val drawable = pm.getApplicationIcon(appInfo)
                            drawableToBytes(drawable)
                        } catch (e: Exception) {
                            null
                        }

                        mapOf(
                            "packageName" to appInfo.packageName,
                            "appName" to appName,
                            "uid" to appInfo.uid,
                            "icon" to iconBytes
                        )
                    }
                    .sortedBy { (it["appName"] as String).lowercase() }

                withContext(Dispatchers.Main) {
                    result.success(appList)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get installed apps", e)
                withContext(Dispatchers.Main) {
                    result.error("GET_APPS_FAILED", e.message, null)
                }
            }
        }
    }

    /**
     * Get saved per-app routing rules from MMKV storage.
     *
     * Returns a list of maps with keys: packageName, appName, uid, proxyType, enabled.
     */
    private fun handleGetRoutingRules(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val mainStore = MmkvConfigStore.getMainStore()
                val rulesJson = mainStore.getString(KEY_ROUTING_RULES, null)
                val rules: List<Map<String, Any?>> = if (rulesJson != null) {
                    parseRoutingRulesJson(rulesJson)
                } else {
                    emptyList()
                }

                withContext(Dispatchers.Main) {
                    result.success(rules)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get routing rules", e)
                withContext(Dispatchers.Main) {
                    result.error("GET_RULES_FAILED", e.message, null)
                }
            }
        }
    }

    /**
     * Get saved proxy server configuration from MMKV storage.
     *
     * Returns a map with keys: type, host, port, username, password.
     * Returns null if no config is saved.
     */
    private fun handleGetProxyConfig(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val mainStore = MmkvConfigStore.getMainStore()
                val configJson = mainStore.getString(KEY_PROXY_CONFIG, null)
                val configMap: Map<String, Any?>? = if (configJson != null) {
                    parseProxyConfigJson(configJson)
                } else {
                    null
                }

                withContext(Dispatchers.Main) {
                    result.success(configMap)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get proxy config", e)
                withContext(Dispatchers.Main) {
                    result.error("GET_CONFIG_FAILED", e.message, null)
                }
            }
        }
    }

    /**
     * Save proxy configuration and routing rules to MMKV storage.
     *
     * Expects arguments:
     * - type: String (socks5/http/direct)
     * - host: String
     * - port: Int
     * - username: String (optional)
     * - password: String (optional)
     * - rules: List<Map> with packageName, appName, uid, proxyType, enabled
     */
    private fun handleSaveProxyConfig(call: MethodCall, result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val type = call.argument<String>("type") ?: "socks5"
                val host = call.argument<String>("host") ?: ""
                val port = call.argument<Int>("port") ?: 1080
                val username = call.argument<String>("username") ?: ""
                val password = call.argument<String>("password") ?: ""
                val rules = call.argument<List<Map<String, Any?>>>("rules")

                val mainStore = MmkvConfigStore.getMainStore()

                // Save proxy config
                val configJson = buildProxyConfigJson(type, host, port, username, password)
                mainStore.putString(KEY_PROXY_CONFIG, configJson)

                // Save routing rules
                if (rules != null) {
                    val rulesJson = buildRoutingRulesJson(rules)
                    mainStore.putString(KEY_ROUTING_RULES, rulesJson)
                }

                Log.d(TAG, "Proxy config saved: $type → $host:$port, rules=${rules?.size ?: 0}")

                withContext(Dispatchers.Main) {
                    result.success(true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save proxy config", e)
                withContext(Dispatchers.Main) {
                    result.error("SAVE_CONFIG_FAILED", e.message, null)
                }
            }
        }
    }

    /**
     * Measure TCP connection latency to the proxy server.
     *
     * Expects arguments:
     * - host: String
     * - port: Int
     *
     * Returns latency in milliseconds, or -1 if unreachable.
     */
    private fun handleMeasureLatency(call: MethodCall, result: MethodChannel.Result) {
        val host = call.argument<String>("host")
        val port = call.argument<Int>("port")

        if (host == null || port == null) {
            result.error("INVALID_ARGS", "host and port are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val latencyMs = measureTcpLatency(host, port)
                withContext(Dispatchers.Main) {
                    result.success(latencyMs)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Latency measurement failed: ${e.message}")
                withContext(Dispatchers.Main) {
                    result.success(-1)
                }
            }
        }
    }

    /**
     * Get current proxy connection status.
     *
     * Returns a map with:
     * - active: Boolean (whether proxy is currently running)
     * - latencyMs: Int (last measured latency, -1 if unknown)
     * - activeUids: List<Int> (UIDs currently being proxied)
     */
    private fun handleGetProxyStatus(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val isActive = proxyEngine.isProxyRunning()
                val activeUids = proxyEngine.getActiveUids().toList()

                // Get latest health state for latency info
                val latencyMs = if (isActive) {
                    val healthStates = proxyEngine.healthMonitor.getAllHealthStates()
                    healthStates.values.firstOrNull { it.reachable }?.latencyMs ?: -1
                } else {
                    -1
                }

                val statusMap = mapOf(
                    "active" to isActive,
                    "latencyMs" to latencyMs,
                    "activeUids" to activeUids
                )

                withContext(Dispatchers.Main) {
                    result.success(statusMap)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get proxy status", e)
                withContext(Dispatchers.Main) {
                    result.success(mapOf(
                        "active" to false,
                        "latencyMs" to -1,
                        "activeUids" to emptyList<Int>()
                    ))
                }
            }
        }
    }

    // ========================================================================
    // Utility Methods
    // ========================================================================

    /**
     * Measure TCP connection latency to a host:port.
     * Returns latency in milliseconds, or -1 if connection fails.
     */
    private fun measureTcpLatency(host: String, port: Int): Int {
        return try {
            val startTime = System.currentTimeMillis()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 5000)
            }
            val elapsed = (System.currentTimeMillis() - startTime).toInt()
            elapsed
        } catch (e: Exception) {
            -1
        }
    }

    /**
     * Convert a Drawable to PNG byte array for sending to Flutter.
     */
    private fun drawableToBytes(drawable: Drawable): ByteArray? {
        val bitmap = when (drawable) {
            is BitmapDrawable -> drawable.bitmap
            else -> {
                val width = drawable.intrinsicWidth.coerceAtLeast(1)
                val height = drawable.intrinsicHeight.coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(
                    width.coerceAtMost(48),
                    height.coerceAtMost(48),
                    Bitmap.Config.ARGB_8888
                )
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                bmp
            }
        }

        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 80, stream)
        return stream.toByteArray()
    }

    // ========================================================================
    // JSON Serialization Helpers (lightweight, no external dependency)
    // ========================================================================

    private fun buildProxyConfigJson(
        type: String,
        host: String,
        port: Int,
        username: String,
        password: String
    ): String {
        return buildString {
            append("{")
            append("\"type\":\"${escapeJson(type)}\",")
            append("\"host\":\"${escapeJson(host)}\",")
            append("\"port\":$port,")
            append("\"username\":\"${escapeJson(username)}\",")
            append("\"password\":\"${escapeJson(password)}\"")
            append("}")
        }
    }

    private fun parseProxyConfigJson(json: String): Map<String, Any?> {
        // Simple JSON parsing for flat config object
        val map = mutableMapOf<String, Any?>()
        try {
            val trimmed = json.trim().removeSurrounding("{", "}")
            val pairs = splitJsonPairs(trimmed)
            for (pair in pairs) {
                val colonIdx = pair.indexOf(':')
                if (colonIdx < 0) continue
                val key = pair.substring(0, colonIdx).trim().removeSurrounding("\"")
                val value = pair.substring(colonIdx + 1).trim()
                map[key] = parseJsonValue(value)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse proxy config JSON: ${e.message}")
        }
        return map
    }

    private fun buildRoutingRulesJson(rules: List<Map<String, Any?>>): String {
        return buildString {
            append("[")
            rules.forEachIndexed { index, rule ->
                if (index > 0) append(",")
                append("{")
                append("\"packageName\":\"${escapeJson(rule["packageName"]?.toString() ?: "")}\",")
                append("\"appName\":\"${escapeJson(rule["appName"]?.toString() ?: "")}\",")
                append("\"uid\":${(rule["uid"] as? Number)?.toInt() ?: 0},")
                append("\"proxyType\":\"${escapeJson(rule["proxyType"]?.toString() ?: "socks5")}\",")
                append("\"enabled\":${rule["enabled"] as? Boolean ?: true}")
                append("}")
            }
            append("]")
        }
    }

    private fun parseRoutingRulesJson(json: String): List<Map<String, Any?>> {
        val rules = mutableListOf<Map<String, Any?>>()
        try {
            val trimmed = json.trim().removeSurrounding("[", "]")
            if (trimmed.isBlank()) return rules

            // Split by top-level objects
            val objects = splitJsonObjects(trimmed)
            for (obj in objects) {
                val map = mutableMapOf<String, Any?>()
                val inner = obj.trim().removeSurrounding("{", "}")
                val pairs = splitJsonPairs(inner)
                for (pair in pairs) {
                    val colonIdx = pair.indexOf(':')
                    if (colonIdx < 0) continue
                    val key = pair.substring(0, colonIdx).trim().removeSurrounding("\"")
                    val value = pair.substring(colonIdx + 1).trim()
                    map[key] = parseJsonValue(value)
                }
                rules.add(map)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse routing rules JSON: ${e.message}")
        }
        return rules
    }

    private fun splitJsonPairs(content: String): List<String> {
        val pairs = mutableListOf<String>()
        var depth = 0
        var inString = false
        var start = 0
        for (i in content.indices) {
            val c = content[i]
            when {
                c == '"' && (i == 0 || content[i - 1] != '\\') -> inString = !inString
                !inString && (c == '{' || c == '[') -> depth++
                !inString && (c == '}' || c == ']') -> depth--
                !inString && c == ',' && depth == 0 -> {
                    pairs.add(content.substring(start, i))
                    start = i + 1
                }
            }
        }
        if (start < content.length) {
            pairs.add(content.substring(start))
        }
        return pairs
    }

    private fun splitJsonObjects(content: String): List<String> {
        val objects = mutableListOf<String>()
        var depth = 0
        var start = -1
        for (i in content.indices) {
            when (content[i]) {
                '{' -> {
                    if (depth == 0) start = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0 && start >= 0) {
                        objects.add(content.substring(start, i + 1))
                        start = -1
                    }
                }
            }
        }
        return objects
    }

    private fun parseJsonValue(value: String): Any? {
        val trimmed = value.trim()
        return when {
            trimmed == "null" -> null
            trimmed == "true" -> true
            trimmed == "false" -> false
            trimmed.startsWith("\"") -> trimmed.removeSurrounding("\"").unescapeJson()
            trimmed.contains('.') -> trimmed.toDoubleOrNull() ?: trimmed
            else -> trimmed.toIntOrNull() ?: trimmed.toLongOrNull() ?: trimmed
        }
    }

    private fun escapeJson(s: String): String {
        return s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
    }

    private fun String.unescapeJson(): String {
        return this.replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
            .replace("\\t", "\t")
    }
}
